import { axisRecord, estimated, observed, unavailable, type VisionAssetMetrics, type VisionMemoryMetrics } from "@runners-high/contracts";
import { env } from "@huggingface/transformers";
import { VisionAdapterError, type PrepareContext } from "./adapter";
let preparationDiagnostic: PrepareContext["onProgress"] | null = null;

/** Read only documented numeric vocabulary metadata; missing metadata fails closed. */
export function vlmVocabularySize(config: unknown): number {
  const record = typeof config === "object" && config !== null ? config as Record<string, unknown> : null;
  const nested = record?.text_config;
  const textConfig = typeof nested === "object" && nested !== null ? nested as Record<string, unknown> : null;
  const size = record?.vocab_size ?? textConfig?.vocab_size;
  if (typeof size !== "number" || !Number.isSafeInteger(size) || size < 1) {
    throw new VisionAdapterError("load_error", "vlm_vocabulary_metadata_unavailable");
  }
  return size;
}

/** Shared loader configuration; an adapter worker owns this environment exclusively. */
export function configureVlm(context: PrepareContext, revision: string): void {
  preparationDiagnostic = context.onProgress;
  if (context.deviceProfile.webgpu.status !== "available") throw new VisionAdapterError("unsupported", "webgpu_unavailable");
  if (!context.deviceProfile.webgpu.features.includes("shader-f16")) throw new VisionAdapterError("unsupported", "webgpu_shader_f16_unavailable");
  env.allowLocalModels = false;
  env.remoteHost = context.assetBaseUrl ? new URL("models/", context.assetBaseUrl).href : "https://huggingface.co/";
  // Transformers 4.3.1 tokenizer-existence probes omit revision options. Pin the
  // whole worker's path too, so those probes cannot silently consult main.
  env.remotePathTemplate = `{model}/resolve/${revision}/`;
  env.useBrowserCache = context.useBrowserCache;
  env.useFSCache = false;
  if (env.backends.onnx.wasm) {
    env.backends.onnx.wasm.numThreads = 1;
    env.backends.onnx.wasm.proxy = false;
    if (context.assetBaseUrl) env.backends.onnx.wasm.wasmPaths = new URL("runtime/ort/", context.assetBaseUrl).href;
  }
}

export class VlmAssetTracker {
  private start = performance.now();
  private cached = new Set<string>();
  private files = new Map<string, { total: number | null; loaded: number; source: "cache" | "network" | "unknown" }>();
  private cacheAvailable = true;
  constructor(private readonly context: PrepareContext, private readonly repo: string, private readonly revision: string, private readonly estimateBytes: number) {}
  async inspectCache(): Promise<void> {
    if (!this.context.useBrowserCache) return;
    try {
      const cache = await caches.open("transformers-cache");
      const prefix = `${env.remoteHost}${this.repo}/resolve/${this.revision}/`;
      for (const key of await cache.keys()) if (key.url.startsWith(prefix)) this.cached.add(key.url.slice(prefix.length));
    } catch { this.cacheAvailable = false; }
  }
  progress = (info: { status: string; file?: string; loaded?: number; total?: number; progress?: number }): void => {
    if (info.file) {
      const old = this.files.get(info.file);
      this.files.set(info.file, { total: info.total ?? old?.total ?? null, loaded: info.loaded ?? old?.loaded ?? 0, source: this.cached.has(info.file) ? "cache" : "unknown" });
    }
    const files = [...this.files.values()];
    this.context.onProgress({ stage: info.status === "ready" ? "load" : "download", message: info.status === "ready" ? "WebGPU 세션 준비 완료" : "선택 모델의 파일 읽기·세션 적재 중", loadedBytes: files.reduce((sum, item) => sum + item.loaded, 0), totalBytes: files.every(item => item.total !== null) && files.length ? files.reduce((sum, item) => sum + (item.total ?? 0), 0) : undefined });
  };
  metrics(): VisionAssetMetrics {
    const entries = performance.getEntriesByType("resource").filter(entry => entry.startTime >= this.start) as PerformanceResourceTiming[];
    const base = `${env.remoteHost}${this.repo}/resolve/${this.revision}/`;
    const modelEntries = entries.filter(entry => entry.name.startsWith(base));
    const runtimeBase = this.context.assetBaseUrl ? new URL("runtime/ort/", this.context.assetBaseUrl).href : null;
    const runtimeEntries = runtimeBase ? entries.filter(entry => entry.name.startsWith(runtimeBase)) : [];
    const requestedFiles = [...this.files].map(([id, file]) => {
      const resource = modelEntries.find(entry => entry.name === base + id && entry.responseStatus < 400 && entry.encodedBodySize > 0);
      return { id, bytes: file.total === null ? unavailable("file_body_length_unavailable") : observed(file.total), source: resource && resource.transferSize > 0 ? "network" as const : file.source };
    });
    const allModelCache = requestedFiles.length > 0 && requestedFiles.every(file => file.source === "cache");
    for (const resource of runtimeEntries) requestedFiles.push({ id: `runtime/ort/${resource.name.slice(runtimeBase!.length)}`, bytes: resource.encodedBodySize > 0 ? observed(resource.encodedBodySize) : unavailable("runtime_body_length_unavailable"), source: resource.transferSize > 0 ? "network" : "unknown" });
    // Include the runtime; never report zero merely because model weights came from Cache API.
    const networkFiles = requestedFiles.filter(file => file.source !== "cache");
    const observedNetwork = runtimeEntries.length > 0 && networkFiles.every(file => file.id.startsWith("runtime/") ? file.bytes.status === "observed" && file.source === "network" : modelEntries.some(entry => entry.name === base + file.id && entry.encodedBodySize > 0 && entry.transferSize > 0));
    return {
      fileBytesEstimate: estimated(this.estimateBytes, "public_file_sum_reference_not_wire_or_ram"),
      downloadBytes: observedNetwork ? observed([...modelEntries, ...runtimeEntries].reduce((sum, entry) => sum + (entry.transferSize > 0 ? entry.encodedBodySize : 0), 0)) : unavailable("whole_asset_resource_timing_incomplete"),
      cacheState: !this.context.useBrowserCache || !this.cacheAvailable ? "unavailable" : allModelCache ? "present" : this.cached.size ? "partial" : "empty",
      requestedFiles,
    };
  }
}

export function vlmMemory(): VisionMemoryMetrics {
  return { javascriptHeapBytes: unavailable("worker_heap_api_unavailable_not_total_ram"), gpuBytes: unavailable("browser_gpu_memory_api_unavailable") };
}
export function classifyVlmFailure(error: unknown, preparing = false): VisionAdapterError {
  if (error instanceof VisionAdapterError) return error;
  const text = error instanceof Error ? error.message : String(error);
  console.error(preparing ? "Local VLM preparation diagnostic" : "Local VLM execution diagnostic", text);
  if (preparing) preparationDiagnostic?.({ stage: "load", message: `모델 파일 적재 진단 (로컬): ${text.slice(0, 600)}` });
  // Raw messages stay local; stable reason codes cannot leak input or generated text.
  if (/device.*lost|GPUDevice.*lost/i.test(text)) return new VisionAdapterError("device_lost", "webgpu_device_lost");
  if (/fetch|network|HTTP|download|404|403/i.test(text)) return new VisionAdapterError("download_error", "vlm_asset_fetch_failed");
  return new VisionAdapterError(preparing ? "load_error" : "runtime_error", preparing ? "vlm_session_load_failed" : "vlm_image_inference_failed");
}
export function failedVlmAnalysis(error: unknown) {
  const failure = classifyVlmFailure(error);
  return { runStatus: failure.status, observations: null, reasonCode: failure.reasonCode, reasonCodes: axisRecord(null), evidence: axisRecord(null), timings: { preprocessMs: unavailable("failed_run"), inferenceMs: unavailable("failed_run"), postprocessMs: unavailable("failed_run") } };
}
