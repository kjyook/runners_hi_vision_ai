import { FilesetResolver, ObjectDetector, PoseLandmarker, type PoseLandmarkerResult } from "@mediapipe/tasks-vision";
import { estimated, observed, unavailable, type VisionAssetMetrics } from "@runners-high/contracts";
import { VisionAdapterError, type AdapterAnalysis, type PrepareContext, type VisionAdapter } from "../adapter";
import { LIGHTWEIGHT_CAPABILITIES, LIGHTWEIGHT_RULES_VERSION, observeLightweight } from "./lightweight-rules";

const MODELS = [
  { id: "efficientdet_lite0.tflite", official: "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite", hash: "0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb" },
  { id: "pose_landmarker_lite.task", official: "https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task", hash: "59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a" },
] as const;

export function createAdapter(): VisionAdapter {
  let detector: ObjectDetector | null = null;
  let pose: PoseLandmarker | null = null;
  let detectorCanvas: OffscreenCanvas | null = null;
  let poseCanvas: OffscreenCanvas | null = null;
  return {
    id: "lightweight",
    async prepare(context: PrepareContext) {
      if (typeof OffscreenCanvas === "undefined" || typeof createImageBitmap !== "function") throw new VisionAdapterError("unsupported", "worker_image_canvas_unavailable");
      const start = performance.now();
      const cache = context.useBrowserCache && typeof caches !== "undefined" ? await caches.open("vision-model-mediapipe-v1").catch(() => null) : null;
      const files: VisionAssetMetrics["requestedFiles"][number][] = [];
      const buffers: Uint8Array[] = [];
      for (const model of MODELS) {
        const url = context.assetBaseUrl ? new URL(`mediapipe/${model.id}`, context.assetBaseUrl).href : model.official;
        let response = await cache?.match(url);
        const source = response ? "cache" : "network";
        if (!response) {
          context.onProgress({ stage: "download", message: `경량 모델 파일 읽기: ${model.id}` });
          try { response = await fetch(url); } catch { throw new VisionAdapterError("download_error", "mediapipe_asset_fetch_failed"); }
          if (!response.ok) throw new VisionAdapterError("download_error", "mediapipe_asset_http_failed");
          if (cache) await cache.put(url, response.clone()).catch(() => { /* Cache quota is not inference failure. */ });
        }
        const data = new Uint8Array(await response.arrayBuffer());
        const hash = [...new Uint8Array(await crypto.subtle.digest("SHA-256", data))].map(value => value.toString(16).padStart(2, "0")).join("");
        if (hash !== model.hash) throw new VisionAdapterError("load_error", "mediapipe_model_hash_mismatch");
        files.push({ id: model.id, bytes: observed(data.byteLength), source });
        buffers.push(data);
      }
      const wasmBase = context.assetBaseUrl ? new URL("runtime/mediapipe", context.assetBaseUrl).href : "https://cdn.jsdelivr.net/npm/@mediapipe/tasks-vision@1.1.0/wasm";
      try {
        context.onProgress({ stage: "load", message: "MediaPipe WASM·CPU delegate 두 세션 적재 중" });
        const wasm = await FilesetResolver.forVisionTasks(wasmBase);
        detectorCanvas = new OffscreenCanvas(1, 1); poseCanvas = new OffscreenCanvas(1, 1);
        detector = await ObjectDetector.createFromOptions(wasm, { baseOptions: { modelAssetBuffer: buffers[0], delegate: "CPU" }, canvas: detectorCanvas, runningMode: "IMAGE", scoreThreshold: 0.55, maxResults: 20 });
        pose = await PoseLandmarker.createFromOptions(wasm, { baseOptions: { modelAssetBuffer: buffers[1], delegate: "CPU" }, canvas: poseCanvas, runningMode: "IMAGE", numPoses: 1, minPoseDetectionConfidence: 0.5, minPosePresenceConfidence: 0.5, minTrackingConfidence: 0.5, outputSegmentationMasks: false });
      } catch (error) { await this.dispose(); throw error instanceof VisionAdapterError ? error : new VisionAdapterError("load_error", "mediapipe_wasm_session_failed"); }
      const resources = (performance.getEntriesByType("resource") as PerformanceResourceTiming[]).filter(item => item.startTime >= start && (item.name.startsWith(wasmBase + "/") || MODELS.some(model => item.name === (context.assetBaseUrl ? new URL(`mediapipe/${model.id}`, context.assetBaseUrl).href : model.official))));
      const wasmEntries = resources.filter(item => item.name.startsWith(wasmBase + "/"));
      for (const item of wasmEntries) files.push({ id: `runtime/mediapipe/${item.name.slice(wasmBase.length + 1)}`, bytes: item.encodedBodySize > 0 ? observed(item.encodedBodySize) : unavailable("runtime_resource_timing_unavailable"), source: item.transferSize > 0 ? "network" : "unknown" });
      const complete = wasmEntries.length >= 2 && wasmEntries.every(item => item.encodedBodySize > 0 && item.transferSize > 0) && files.filter(file => file.source === "network").every(file => resources.some(item => item.name.endsWith(file.id.replace("runtime/mediapipe/", "")) && item.encodedBodySize > 0));
      return {
        modelRevision: `mediapipe-int8-float16-v1:${LIGHTWEIGHT_RULES_VERSION}`,
        runtime: { name: "MediaPipe Tasks Vision", version: "1.1.0", device: "wasm", dtype: "EfficientDet int8; Pose float16; CPU delegate" },
        capabilities: LIGHTWEIGHT_CAPABILITIES,
        assetMetrics: { fileBytesEstimate: estimated(23_869_317, "pinned_model_runtime_sum_not_ram"), downloadBytes: complete ? observed(resources.reduce((sum, item) => sum + (item.transferSize > 0 ? item.encodedBodySize : 0), 0)) : unavailable("whole_asset_resource_timing_incomplete"), cacheState: cache ? files.slice(0,2).every(file => file.source === "cache") ? "present" : files.slice(0,2).some(file => file.source === "cache") ? "partial" : "empty" : "unavailable", requestedFiles: files },
        memoryMetrics: { javascriptHeapBytes: unavailable("worker_heap_api_unavailable_not_total_ram"), gpuBytes: unavailable("browser_gpu_memory_api_unavailable") },
        inputPolicy: "Original bitmap; IMAGE mode; CPU delegate with OffscreenCanvas image preprocessing. Objects>=0.55; pose detection/presence/tracking>=0.5; visible landmarks>=0.7; head nose-ear/shoulder width >=0.30 yes <=-0.10 no otherwise unknown; roll<=0.25; phone-hand box margin15%; single-person only; reading/writing unsupported; uncalibrated geometric proxies.",
      };
    },
    async analyze(image: Blob): Promise<AdapterAnalysis> {
      if (!detector || !pose) throw new VisionAdapterError("runtime_error", "mediapipe_not_prepared");
      const start = performance.now();
      let bitmap: ImageBitmap;
      try { bitmap = await createImageBitmap(image); } catch { throw new VisionAdapterError("input_error", "image_decode_failed"); }
      let poseResult: PoseLandmarkerResult | null = null;
      try {
        const before = performance.now();
        const objects = detector.detect(bitmap);
        poseResult = pose.detect(bitmap);
        const after = performance.now();
        const result = observeLightweight(objects.detections.flatMap(item => item.boundingBox && item.categories[0] ? [{ name: item.categories[0].categoryName, score: item.categories[0].score, box: { x: item.boundingBox.originX, y: item.boundingBox.originY, width: item.boundingBox.width, height: item.boundingBox.height } }] : []), poseResult.landmarks[0] ?? [], bitmap.width, bitmap.height);
        return { runStatus: "ok", ...result, reasonCode: null, timings: { preprocessMs: observed(before - start), inferenceMs: observed(after - before), postprocessMs: observed(performance.now() - after) } };
      } finally { poseResult?.close(); bitmap.close(); }
    },
    async dispose() {
      detector?.close(); pose?.close(); detector = null; pose = null;
      if (detectorCanvas) detectorCanvas.width = 0;
      if (poseCanvas) poseCanvas.width = 0;
      detectorCanvas = null; poseCanvas = null;
    },
  };
}
