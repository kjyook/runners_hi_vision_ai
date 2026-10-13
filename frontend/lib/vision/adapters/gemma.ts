import { AutoProcessor, Gemma4ForConditionalGeneration, RawImage, Tensor } from "@huggingface/transformers";
import { axisRecord, type VisionProfile } from "@runners-high/contracts";
import { VisionAdapterError, type PrepareContext, type VisionAdapter } from "../adapter";
import { VlmAssetTracker, classifyVlmFailure, configureVlm, failedVlmAnalysis, vlmMemory, vlmVocabularySize } from "../vlm-support";
import { matchesGemmaProfile, runGemmaImage } from "./gemma-flow";
import { JsonGenerationError, prepareVisionJsonGeneration, type PreparedVisionJsonGeneration } from "../json-generation";

export const GEMMA_MODEL_ID = "onnx-community/gemma-4-E2B-it-ONNX";
export const GEMMA_REVISION = "7c6d3d1d4092253ea241428e88312ab34bfa9c26";
export const GEMMA_ESTIMATED_ASSET_BYTES = 3_430_421_730;

// The image processor is pinned with the model revision; the default model loader includes audio.
const INPUT_POLICY = JSON.stringify({
  version: "gemma-image-v1", image: { processor: "Gemma4ImageProcessor", aspectRatio: "preserved", crop: "none", resize: "bicubic", rgb: true, rescale: "1/255", patchSize: 16, poolingKernelSize: 3, maxSoftTokens: 280 },
  chat: { imagesPerRun: 1, previousConversation: false, imageBeforeText: true, enableThinking: false, addGenerationPrompt: true, addSpecialTokens: false },
  sessions: ["decoder_model_merged", "embed_tokens", "vision_encoder", "audio_encoder"],
});

/** Runs only the pinned multimodal q4f16/WebGPU model, within its single owner Worker. */
export function createAdapter(): VisionAdapter {
  let model: Awaited<ReturnType<typeof Gemma4ForConditionalGeneration.from_pretrained>> | null = null;
  let processor: Awaited<ReturnType<typeof AutoProcessor.from_pretrained>> | null = null;
  let preparedProfile: VisionProfile | null = null;
  let jsonGeneration: PreparedVisionJsonGeneration | null = null;
  let onProgress: PrepareContext["onProgress"] | null = null;

  async function dispose(): Promise<void> {
    const ownedModel = model;
    model = null;
    processor = null;
    preparedProfile = null;
    jsonGeneration = null;
    onProgress = null;
    await ownedModel?.dispose();
  }

  return {
    id: "gemma",
    async prepare(context) {
      if (!matchesGemmaProfile(context.profile)) throw new VisionAdapterError("unsupported", "gemma_profile_not_supported");
      await dispose();
      configureVlm(context, GEMMA_REVISION);
      const tracker = new VlmAssetTracker(context, GEMMA_MODEL_ID, GEMMA_REVISION, GEMMA_ESTIMATED_ASSET_BYTES);
      await tracker.inspectCache();
      try {
        processor = await AutoProcessor.from_pretrained(GEMMA_MODEL_ID, { revision: GEMMA_REVISION, progress_callback: tracker.progress });
        model = await Gemma4ForConditionalGeneration.from_pretrained(GEMMA_MODEL_ID, { revision: GEMMA_REVISION, dtype: "q4f16", device: "webgpu", progress_callback: tracker.progress });
        jsonGeneration = await prepareVisionJsonGeneration(processor.tokenizer, model.generation_config?.eos_token_id, context.profile.maxNewTokens, vlmVocabularySize(model.config));
        preparedProfile = { ...context.profile };
        onProgress = context.onProgress;
        return {
          modelRevision: GEMMA_REVISION,
          runtime: { name: "Transformers.js / ONNX Runtime Web", version: "4.3.1 / 1.31.0-dev.20260914-8d85527a0", device: "webgpu", dtype: "q4f16" },
          capabilities: axisRecord(true), assetMetrics: tracker.metrics(), memoryMetrics: vlmMemory(), inputPolicy: JSON.stringify({ ...JSON.parse(INPUT_POLICY), generation: jsonGeneration.metadata, generationSelection: "token-greedy; original allowed logits; same two-VLM JSON grammar" }),
        };
      } catch (error) {
        const failure = error instanceof JsonGenerationError ? new VisionAdapterError("load_error", error.reasonCode) : classifyVlmFailure(error, true);
        try { await dispose(); } catch { /* Parent terminates a failed preparation Worker. */ }
        throw failure;
      }
    },
    async analyze(image, context) {
      const activeModel = model;
      const activeProcessor = processor;
      const activeJsonGeneration = jsonGeneration;
      if (!activeModel || !activeProcessor || !preparedProfile || !activeJsonGeneration) return failedVlmAnalysis(new VisionAdapterError("load_error", "gemma_not_prepared"));
      if (!matchesGemmaProfile(context.profile)) return failedVlmAnalysis(new VisionAdapterError("runtime_error", "gemma_profile_changed_after_prepare"));
      if (!image.size) return failedVlmAnalysis(new VisionAdapterError("input_error", "image_empty"));
      try {
        onProgress?.({ stage: "analyze", message: "Gemma: 이미지 전처리 중" });
        return await runGemmaImage(image, context.profile, {
          async readImage(blob) {
            let bitmap: ImageBitmap | null = null;
            let canvas: OffscreenCanvas | null = null;
            try {
              bitmap = await createImageBitmap(blob);
              canvas = new OffscreenCanvas(bitmap.width, bitmap.height);
              const canvasContext = canvas.getContext("2d");
              if (!canvasContext) throw new VisionAdapterError("unsupported", "image_canvas_unavailable");
              canvasContext.drawImage(bitmap, 0, 0);
              return RawImage.fromCanvas(canvas);
            } catch (error) {
              if (error instanceof VisionAdapterError) throw error;
              throw new VisionAdapterError("input_error", "image_decode_failed");
            } finally {
              bitmap?.close();
              if (canvas) { canvas.width = 0; canvas.height = 0; }
            }
          },
          chat(messages, options) {
            const prompt = activeProcessor.apply_chat_template(messages, options);
            if (typeof prompt !== "string") throw new VisionAdapterError("load_error", "gemma_chat_template_invalid");
            return prompt;
          },
          async process(prompt, rawImage, audio, options) { return await activeProcessor(prompt, rawImage, audio, options) as Record<string, unknown>; },
          generate(inputs) {
            onProgress?.({ stage: "analyze", message: "Gemma: WebGPU 이미지 추론·관찰 JSON 생성 중" });
            const inputIds = inputs.input_ids as Tensor;
            const promptTokenN = inputIds.dims[1];
            if (typeof promptTokenN !== "number" || !Number.isInteger(promptTokenN) || promptTokenN < 1) {
              throw new VisionAdapterError("runtime_error", "gemma_processor_input_invalid");
            }
            return activeModel.generate({ ...inputs, logits_processor: activeJsonGeneration.createProcessors(promptTokenN) });
          },
          decode(tokens, options) {
            onProgress?.({ stage: "analyze", message: "Gemma: 생성 토큰 디코딩·출력 검증 중" });
            return activeProcessor.batch_decode(tokens as Tensor, options);
          },
          now: () => performance.now(),
        });
      } catch (error) { return failedVlmAnalysis(error instanceof JsonGenerationError ? new VisionAdapterError("runtime_error", error.reasonCode) : error); }
    },
    dispose,
  };
}
