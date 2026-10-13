import { AutoProcessor, Idefics3ForConditionalGeneration, RawImage, Tensor, type PreTrainedModel, type Processor } from "@huggingface/transformers";
import { axisRecord, observed } from "@runners-high/contracts";
import { VisionAdapterError, type AdapterAnalysis, type AdapterPreparation, type AnalyzeContext, type PrepareContext, type VisionAdapter } from "../adapter";
import { VlmAssetTracker, classifyVlmFailure, configureVlm, failedVlmAnalysis, vlmMemory, vlmVocabularySize } from "../vlm-support";
import { decodeSmallVlmContinuation, interpretSmallVlmOutput, isSmallVlmProfile } from "./small-vlm-output";
import { JsonGenerationError, prepareVisionJsonGeneration, type PreparedVisionJsonGeneration } from "../json-generation";

const MODEL_ID = "HuggingFaceTB/SmolVLM-500M-Instruct";
const MODEL_REVISION = "a7da5b986cb59b408707209984f360a5f4ad7e47";
const INPUT_POLICY = "SmolVLM-500M pinned Idefics3Processor; one Blob image, fresh user turn [image,text], tokenizer chat template/add_generation_prompt=true; RGB, longest edge 2048, Lanczos, normalize mean/std 0.5, do_image_splitting=true, 512px patches + global image, image_seq_len=64; max_new_tokens=192, do_sample=false, return_dict_in_generate=false; no prior chat/KV input, no output repair/retry; createImageBitmap/OffscreenCanvas local decode with explicit bitmap.close; generated tokens only, strict four-axis JSON";

class SmallVlmAdapter implements VisionAdapter {
  readonly id = "small-vlm" as const;
  private model: PreTrainedModel | null = null;
  private processor: Processor | null = null;
  private jsonGeneration: PreparedVisionJsonGeneration | null = null;
  private onProgress: PrepareContext["onProgress"] | null = null;

  async prepare(context: PrepareContext): Promise<AdapterPreparation> {
    if (!isSmallVlmProfile(context.profile)) throw new VisionAdapterError("load_error", "small_vlm_profile_mismatch");
    await this.dispose();
    configureVlm(context, MODEL_REVISION);
    if (typeof OffscreenCanvas === "undefined" || typeof createImageBitmap === "undefined") {
      throw new VisionAdapterError("unsupported", "small_vlm_image_decode_api_unavailable");
    }
    const assets = new VlmAssetTracker(context, MODEL_ID, MODEL_REVISION, 391_001_572);
    await assets.inspectCache();
    this.onProgress = context.onProgress;
    try {
      this.processor = await AutoProcessor.from_pretrained(MODEL_ID, {
        revision: MODEL_REVISION,
        progress_callback: assets.progress,
      });
      this.model = await Idefics3ForConditionalGeneration.from_pretrained(MODEL_ID, {
        revision: MODEL_REVISION,
        device: "webgpu",
        dtype: "q4f16",
        progress_callback: assets.progress,
      });
      this.jsonGeneration = await prepareVisionJsonGeneration(this.processor.tokenizer, this.model.generation_config?.eos_token_id, context.profile.maxNewTokens, vlmVocabularySize(this.model.config));
      context.onProgress({ stage: "load", message: "SmolVLM 이미지 WebGPU 세션 준비 완료" });
      return {
        modelRevision: MODEL_REVISION,
        runtime: { name: "Transformers.js / ONNX Runtime Web", version: "4.3.1 / 1.31.0-dev.20260914-8d85527a0", device: "webgpu", dtype: "q4f16" },
        capabilities: axisRecord(true),
        assetMetrics: assets.metrics(),
        memoryMetrics: vlmMemory(),
        inputPolicy: INPUT_POLICY + "; same two-VLM JSON grammar, token-greedy values, original allowed logits: " + JSON.stringify(this.jsonGeneration.metadata),
      };
    } catch (error) {
      try { await this.dispose(); } catch { /* The controller terminates this worker after a preparation error. */ }
      throw error instanceof JsonGenerationError ? new VisionAdapterError("load_error", error.reasonCode) : classifyVlmFailure(error, true);
    }
  }

  async analyze(image: Blob, context: AnalyzeContext): Promise<AdapterAnalysis> {
    const model = this.model;
    const processor = this.processor;
    const jsonGeneration = this.jsonGeneration;
    if (!model || !processor || !jsonGeneration) return failedVlmAnalysis(new VisionAdapterError("runtime_error", "small_vlm_not_prepared"));
    if (!isSmallVlmProfile(context.profile)) return failedVlmAnalysis(new VisionAdapterError("runtime_error", "small_vlm_profile_mismatch"));
    const inputTensors = new Set<Tensor>();
    let sequences: Tensor | null = null;
    let bitmap: ImageBitmap | null = null;
    let canvas: OffscreenCanvas | null = null;
    try {
      this.onProgress?.({ stage: "analyze", message: "SmolVLM에서 현재 사진의 관찰 생성 중" });
      const start = performance.now();
      if (!(image instanceof Blob) || image.size === 0) throw new VisionAdapterError("input_error", "small_vlm_image_empty");
      try { bitmap = await createImageBitmap(image); }
      catch { throw new VisionAdapterError("input_error", "small_vlm_image_decode_failed"); }
      canvas = new OffscreenCanvas(bitmap.width, bitmap.height);
      const drawing = canvas.getContext("2d");
      if (!drawing) throw new VisionAdapterError("unsupported", "small_vlm_offscreen_canvas_unavailable");
      drawing.drawImage(bitmap, 0, 0);
      const rawImage = RawImage.fromCanvas(canvas);
      bitmap.close();
      bitmap = null;
      canvas.width = 1;
      canvas.height = 1;
      canvas = null;

      const prompt = processor.apply_chat_template([
        { role: "user", content: [{ type: "image" }, { type: "text", text: context.profile.prompt }] },
      ], { tokenize: false, add_generation_prompt: true });
      if (typeof prompt !== "string") throw new VisionAdapterError("runtime_error", "small_vlm_chat_template_invalid");
      const processed = await processor._call(prompt, rawImage, { do_image_splitting: true, return_row_col_info: true }) as Record<string, unknown>;
      for (const value of Object.values(processed)) if (value instanceof Tensor) inputTensors.add(value);
      const inputIds = processed.input_ids;
      if (!(processed.pixel_values instanceof Tensor)) throw new VisionAdapterError("runtime_error", "small_vlm_image_processor_contract_invalid");
      if (!(inputIds instanceof Tensor) || inputIds.dims.length !== 2 || inputIds.dims[0] !== 1) {
        throw new VisionAdapterError("runtime_error", "small_vlm_processor_input_invalid");
      }
      const promptTokenN = inputIds.dims[1];
      if (typeof promptTokenN !== "number" || !Number.isInteger(promptTokenN) || promptTokenN < 1) {
        throw new VisionAdapterError("runtime_error", "small_vlm_processor_input_invalid");
      }
      const preprocessMs = performance.now() - start;
      const inferenceStart = performance.now();
      const output = await model.generate({
        ...processed,
        max_new_tokens: context.profile.maxNewTokens,
        do_sample: context.profile.doSample,
        return_dict_in_generate: false,
        logits_processor: jsonGeneration.createProcessors(promptTokenN),
      });
      if (!(output instanceof Tensor)) throw new VisionAdapterError("runtime_error", "small_vlm_generation_output_unexpected");
      sequences = output;
      const inferenceMs = performance.now() - inferenceStart;
      const postprocessStart = performance.now();
      const rawOutput = decodeSmallVlmContinuation(sequences, promptTokenN, tokens => processor.batch_decode(tokens, { skip_special_tokens: true, clean_up_tokenization_spaces: false }));
      const analysis = interpretSmallVlmOutput(rawOutput, { preprocessMs, inferenceMs, postprocessMs: performance.now() - postprocessStart });
      if (analysis.runStatus === "invalid_output") {
        this.onProgress?.({ stage: "analyze", message: "출력 형식 진단 (로컬): " + rawOutput.slice(0, 800) });
      }
      return { ...analysis, timings: { ...analysis.timings, postprocessMs: observed(performance.now() - postprocessStart) } };
    } catch (error) {
      return failedVlmAnalysis(error instanceof JsonGenerationError ? new VisionAdapterError("runtime_error", error.reasonCode) : error);
    } finally {
      bitmap?.close();
      if (canvas) { canvas.width = 1; canvas.height = 1; }
      sequences?.dispose();
      for (const tensor of inputTensors) tensor.dispose();
    }
  }

  async dispose(): Promise<void> {
    const model = this.model;
    this.model = null;
    this.processor = null;
    this.jsonGeneration = null;
    this.onProgress = null;
    await model?.dispose();
  }
}

export function createAdapter(): VisionAdapter {
  return new SmallVlmAdapter();
}
