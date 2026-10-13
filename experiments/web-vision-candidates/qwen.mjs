// SPEC-002 v1 / WI-02: browser-local Qwen only. The parent owns its Worker.
import { AXES, VALUES } from "./contract.mjs";
export { AXES };
const MODEL_REVISION = "969350d5f4647ec9ac277110f8974c65d8c10e4b";
const CAPABILITIES = Object.freeze(Object.fromEntries(AXES.map(axis => [axis, true])));
export const PROFILE = Object.freeze({
  id: "qwen",
  profileVersion: "qwen-web-v2",
  modelId: "onnx-community/Qwen3.5-0.8B-ONNX-OPT",
  modelRevision: MODEL_REVISION,
  systemPrompt: `You are a visual-observation extractor.
Reply with exactly one raw JSON object and nothing else.
Every observation value MUST be a double-quoted string: "yes", "no", or "unknown".
Do not use JSON booleans true or false, numbers, or null.
Do not use Markdown, backticks, code fences, explanations, or additional keys.
Judge only visible evidence. Do not infer concentration, understanding, sleep, or intention.`,
  prompt: `Describe only observable evidence in this single image.
Return exactly one JSON object with these four keys:
"person_visible", "head_down", "phone_interaction", "reading_or_writing".
Each value must be "yes", "no", or "unknown".
person_visible: a person's body is visible.
head_down: the visible head or upper body is bent down toward the desk.
phone_interaction: visible hand or gaze interaction with an identifiable phone, not phone presence alone.
reading_or_writing: visible reading or writing behavior, not book presence alone.
Use "unknown" when the visual evidence is unclear, occluded, or outside the frame.
Do not infer concentration, understanding, sleep, or the purpose of phone use.
Do not add explanations, Markdown, or other keys.

MANDATORY OUTPUT FORMAT:
Use this layout and replace each ... with yes, no, or unknown inside the quotes:
{"person_visible":"...","head_down":"...","phone_interaction":"...","reading_or_writing":"..."}
An affirmative value is "yes", not true. A negative value is "no", not false.
An unclear observation is "unknown". All four values must be quoted strings.
Start the reply with { and end it with }. Never wrap the JSON in a code fence.`,
  dtype: Object.freeze({ embed_tokens: "q4", vision_encoder: "fp16", decoder_model_merged: "q4" }),
  imageWidth: 448,
  imageHeight: 448,
  resizePolicy: "square_stretch_no_crop_offscreen_canvas_browser_resampling",
  enableThinking: false,
  doSample: false,
  maxNewTokens: 192,
  constrainedGeneration: false,
  outputRepair: false,
  hiddenInferenceRetry: false,
  browserCache: false,
  expectedTransformersJs: "4.3.1",
  expectedOrtWeb: "1.31.0-dev.20260914-8d85527a0",
});

let library = null;
let model = null;
let processor = null;
let busy = false;

const axisValues = value => Object.fromEntries(AXES.map(axis => [axis, value]));
function errorWithCode(code, message) {
  const error = new Error(message);
  error.reasonCode = code;
  return error;
}

/** No fences, prefix extraction, JSON repair, duplicate keys or value coercion. */
export function parseObservationText(text) {
  if (typeof text !== "string") throw errorWithCode("qwen_json_not_string", "Generated text is not a string");
  let value;
  try { value = JSON.parse(text); }
  catch { throw errorWithCode("qwen_json_syntax", "Generated text is not one JSON object"); }
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw errorWithCode("qwen_json_object_required", "Generated JSON must be an object");
  }
  const keys = Object.keys(value);
  if (keys.length !== AXES.length || keys.some(key => !AXES.includes(key))) {
    throw errorWithCode("qwen_json_keys", "Generated JSON must contain exactly the four observation keys");
  }
  if (AXES.some(axis => !VALUES.includes(value[axis]))) {
    throw errorWithCode("qwen_json_value", "Generated observation is outside yes/no/unknown");
  }
  // At this point all values are simple enum strings, so every key colon is
  // unambiguously a key. JSON.parse alone would silently accept duplicates.
  if ([...text.matchAll(/"(?:[^"\\]|\\.)*"\s*:/g)].length !== AXES.length) {
    throw errorWithCode("qwen_json_duplicate_key", "Generated JSON has a duplicate key");
  }
  return Object.fromEntries(AXES.map(axis => [axis, value[axis]]));
}

/** Generated sequence must include the exact input prefix, in one batch. */
export function extractContinuation(sequence, inputTokens) {
  if ((!Array.isArray(sequence) && !ArrayBuffer.isView(sequence)) ||
      (!Array.isArray(inputTokens) && !ArrayBuffer.isView(inputTokens)) ||
      !inputTokens.length || sequence.length <= inputTokens.length) {
    throw errorWithCode("qwen_generation_empty", "No generated continuation after the input prefix");
  }
  const numbers = Array.from(sequence, token => Number(token));
  const prefix = Array.from(inputTokens, token => Number(token));
  if (numbers.some(token => !Number.isSafeInteger(token) || token < 0) ||
      prefix.some(token => !Number.isSafeInteger(token) || token < 0) ||
      prefix.some((token, index) => token !== numbers[index])) {
    throw errorWithCode("qwen_generation_prefix", "Generated sequence does not preserve the input prefix");
  }
  return numbers.slice(prefix.length);
}

export function profileMatches(profile) {
  if (!profile || typeof profile !== "object") return false;
  for (const [key, expected] of Object.entries(PROFILE)) {
    if (key === "dtype") {
      if (!profile.dtype || Object.entries(expected).some(([name, value]) => profile.dtype[name] !== value)) return false;
    } else if (profile[key] !== expected) return false;
  }
  return true;
}

export function buildConversation(profile = PROFILE) {
  if (!profileMatches(profile)) throw errorWithCode("qwen_profile_mismatch", "Unexpected Qwen profile");
  return [
    { role: "system", content: profile.systemPrompt },
    { role: "user", content: [{ type: "image" }, { type: "text", text: profile.prompt }] },
  ];
}

async function releaseModel() {
  const ownedModel = model;
  model = null;
  processor = null;
  await ownedModel?.dispose();
}

export async function prepare({ assetRoot = "/assets/", onProgress = () => {} } = {}) {
  if (busy) throw errorWithCode("qwen_busy", "Qwen is already preparing or analyzing");
  busy = true;
  const start = performance.now();
  const files = new Map();
  try {
    await releaseModel();
    if (!globalThis.navigator?.gpu) throw errorWithCode("qwen_webgpu_unavailable", "WebGPU is unavailable");
    if (typeof createImageBitmap !== "function" || typeof OffscreenCanvas !== "function") {
      throw errorWithCode("qwen_image_api_unavailable", "Worker image decoding is unavailable");
    }
    const adapter = await navigator.gpu.requestAdapter({ powerPreference: "high-performance" });
    if (!adapter || !adapter.features.has("shader-f16")) {
      throw errorWithCode("qwen_shader_f16_unavailable", "Selected Qwen vision encoder requires shader-f16");
    }
    const root = new URL(assetRoot, globalThis.location.href);
    if (root.origin !== globalThis.location.origin) throw errorWithCode("qwen_asset_origin", "Model assets must use the local experiment origin");
    library ??= await import("/runtime/transformers.web.js");
    if (library.env.version !== PROFILE.expectedTransformersJs) {
      throw errorWithCode("qwen_runtime_version", "Unexpected Transformers.js version");
    }
    const ortVersion = library.env.backends.onnx.versions?.web;
    if (ortVersion !== PROFILE.expectedOrtWeb) {
      throw errorWithCode("qwen_ort_version", "Unexpected ONNX Runtime Web version");
    }
    library.env.allowLocalModels = false;
    library.env.allowRemoteModels = true;
    library.env.remoteHost = new URL("models/qwen/", root).href;
    library.env.remotePathTemplate = "";
    library.env.useBrowserCache = PROFILE.browserCache;
    library.env.useFSCache = false;
    library.env.backends.onnx.wasm.numThreads = 1;
    library.env.backends.onnx.wasm.proxy = false;
    library.env.backends.onnx.wasm.wasmPaths = {
      mjs: new URL("/runtime/ort/ort-wasm-simd-threaded.asyncify.mjs", root).href,
      wasm: new URL("/runtime/ort/ort-wasm-simd-threaded.asyncify.wasm", root).href,
    };
    const progress = info => {
      if (info.file) files.set(info.file, { file: info.file, loadedBytes: info.loaded ?? null, totalBytes: info.total ?? null, status: info.status });
      onProgress({ stage: info.status, file: info.file ?? null, loadedBytes: info.loaded ?? null, totalBytes: info.total ?? null, message: "Qwen 모델 파일 읽기·WebGPU 준비" });
    };
    processor = await library.AutoProcessor.from_pretrained(PROFILE.modelId, { revision: MODEL_REVISION, progress_callback: progress });
    model = await library.Qwen3_5ForConditionalGeneration.from_pretrained(PROFILE.modelId, {
      revision: MODEL_REVISION,
      device: "webgpu",
      dtype: PROFILE.dtype,
      progress_callback: progress,
    });
    const metadata = {
      modelId: PROFILE.modelId, modelRevision: MODEL_REVISION,
      runtime: { name: "Transformers.js / ONNX Runtime Web", version: `${PROFILE.expectedTransformersJs} / ${PROFILE.expectedOrtWeb}`, device: "webgpu", dtype: PROFILE.dtype },
      profile: PROFILE,
      capabilities: { ...CAPABILITIES },
      prepareMs: performance.now() - start,
      modelFileBytesEstimate: 871365677,
      modelAndRepresentativeRuntimeBytesEstimate: 898280511,
      fileBytesEstimateReason: "pinned_public_file_sum_not_wire_or_ram",
      requestedFiles: [...files.values()],
      memoryMetrics: { ramBytes: null, gpuBytes: null, reason: "not_measured" },
    };
    onProgress({ stage: "ready", message: "Qwen 이미지 WebGPU 준비 완료" });
    return metadata;
  } catch (error) {
    await releaseModel().catch(() => {});
    throw error;
  } finally { busy = false; }
}

export async function analyze({ imageBlob, sampleId, profile = PROFILE } = {}) {
  const start = performance.now();
  const timings = { preprocessMs: null, inferenceMs: null, postprocessMs: null, pipelineMs: null };
  const tensors = new Set();
  let bitmap = null;
  let canvas = null;
  let generated = null;
  let localRawText = null;
  let rawEvidence = null;
  const result = (runStatus, observations, reasonCode) => ({
    runStatus, observations, sampleId: typeof sampleId === "string" ? sampleId : null,
    capabilities: { ...CAPABILITIES },
    reasons: observations ? Object.fromEntries(AXES.map(axis => [axis, observations[axis] === "unknown" ? "model_abstained" : null])) : axisValues(reasonCode),
    reasonCode, rawEvidence, localRawText,
    timings: { ...timings, pipelineMs: performance.now() - start },
  });
  if (busy) return result("runtime_error", null, "qwen_busy");
  if (!model || !processor || !library) return result("runtime_error", null, "qwen_not_prepared");
  if (!profileMatches(profile)) return result("input_error", null, "qwen_profile_mismatch");
  if (!(imageBlob instanceof Blob) || imageBlob.size === 0) return result("input_error", null, "qwen_image_empty");
  busy = true;
  try {
    const preprocessStart = performance.now();
    try { bitmap = await createImageBitmap(imageBlob); }
    catch { throw errorWithCode("qwen_image_decode", "Could not decode the selected image"); }
    const originalSize = { width: bitmap.width, height: bitmap.height };
    canvas = new OffscreenCanvas(PROFILE.imageWidth, PROFILE.imageHeight);
    const ctx = canvas.getContext("2d");
    if (!ctx) throw errorWithCode("qwen_canvas_unavailable", "Worker canvas context is unavailable");
    ctx.imageSmoothingEnabled = true;
    ctx.imageSmoothingQuality = "high";
    ctx.drawImage(bitmap, 0, 0, PROFILE.imageWidth, PROFILE.imageHeight);
    const image = library.RawImage.fromCanvas(canvas).rgb();
    bitmap.close(); bitmap = null;
    canvas.width = 1; canvas.height = 1; canvas = null;
    const text = processor.apply_chat_template(buildConversation(PROFILE),
      { tokenize: false, add_generation_prompt: true, enable_thinking: PROFILE.enableThinking });
    if (typeof text !== "string") throw errorWithCode("qwen_chat_template", "Chat template did not produce text");
    const inputs = await processor(text, image);
    for (const tensor of Object.values(inputs)) if (tensor instanceof library.Tensor) tensors.add(tensor);
    if (!(inputs.input_ids instanceof library.Tensor) || inputs.input_ids.dims.length !== 2 || inputs.input_ids.dims[0] !== 1 ||
        !(inputs.pixel_values instanceof library.Tensor) || !(inputs.image_grid_thw instanceof library.Tensor)) {
      throw errorWithCode("qwen_processor_contract", "Expected one image and one token batch");
    }
    const inputTokens = inputs.input_ids.tolist()[0];
    rawEvidence = { originalSize, processedSize: { width: PROFILE.imageWidth, height: PROFILE.imageHeight }, resizePolicy: PROFILE.resizePolicy,
      inputTokenCount: inputTokens.length, pixelValuesShape: inputs.pixel_values.dims, imageGridThw: inputs.image_grid_thw.tolist().map(row => row.map(Number)),
      chatTemplateRoles: ["system", "user"], enableThinking: PROFILE.enableThinking,
      constrainedGeneration: false, generationCalls: 1, decodedWithSpecialTokens: null, continuationTokenIds: null };
    timings.preprocessMs = performance.now() - preprocessStart;
    const inferenceStart = performance.now();
    generated = await model.generate({ ...inputs, max_new_tokens: PROFILE.maxNewTokens, do_sample: PROFILE.doSample, return_dict_in_generate: false });
    timings.inferenceMs = performance.now() - inferenceStart;
    const postprocessStart = performance.now();
    if (!(generated instanceof library.Tensor) || generated.dims.length !== 2 || generated.dims[0] !== 1) {
      throw errorWithCode("qwen_generation_tensor", "Expected one generated token tensor");
    }
    const continuation = extractContinuation(generated.tolist()[0], inputTokens);
    rawEvidence.continuationTokenIds = continuation;
    rawEvidence.decodedWithSpecialTokens = processor.batch_decode([continuation], { skip_special_tokens: false, clean_up_tokenization_spaces: false })[0];
    localRawText = processor.batch_decode([continuation], { skip_special_tokens: true, clean_up_tokenization_spaces: false })[0];
    let observations;
    try { observations = parseObservationText(localRawText); }
    catch (error) {
      timings.postprocessMs = performance.now() - postprocessStart;
      return result("parse_error", null, error.reasonCode ?? "qwen_json_invalid");
    }
    timings.postprocessMs = performance.now() - postprocessStart;
    return result("ok", observations, null);
  } catch (error) {
    rawEvidence = { ...(rawEvidence ?? {}), runtimeDiagnostic: String(error.message) };
    return result(error.reasonCode === "qwen_image_decode" ? "input_error" : "runtime_error", null, error.reasonCode ?? "qwen_image_inference_failed");
  } finally {
    bitmap?.close();
    if (canvas) { canvas.width = 1; canvas.height = 1; }
    generated?.dispose?.();
    for (const tensor of tensors) tensor.dispose();
    busy = false;
  }
}

export async function dispose() {
  if (busy) throw errorWithCode("qwen_busy", "Finish or terminate the in-flight Worker before disposal");
  await releaseModel();
  return { disposed: true, modelSessionCount: 0, physicalGpuMemoryMeasured: false };
}
