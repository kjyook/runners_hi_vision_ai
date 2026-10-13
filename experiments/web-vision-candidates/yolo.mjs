export const MODEL_ASSETS = Object.freeze([
  Object.freeze({ task: 'detect', filename: 'yolo26n.onnx', assetId: 398736502, bytes: 9941957,
    sha256: '2e947b787d9e787b93a16772a5f55b1d4d8c4d86f53146149c5d6a642442d6f7',
    url: 'https://github.com/ultralytics/assets/releases/download/v8.4.0/yolo26n.onnx' }),
  Object.freeze({ task: 'pose', filename: 'yolo26n-pose.onnx', assetId: 398736620, bytes: 12125856,
    sha256: '93fc5e1d6b7690f33b4e1d60d6e9aec1cea14bdbc361bfae11778969be662078',
    url: 'https://github.com/ultralytics/assets/releases/download/v8.4.0/yolo26n-pose.onnx' }),
]);

export const PROFILE = Object.freeze({
  id: 'yolo26n-det-pose-web-v1', version: 'yolo26n-det-pose-web-v1', adapterId: 'yolo26n',
  revision: 'ultralytics/assets:v8.4.0', executionProvider: 'webgpu', inputSize: 640,
  dtype: 'float32', layout: 'NCHW', channels: 'RGB', normalization: 'divide_by_255',
  resize: 'centered_letterbox_canvas', paddingValue: 114, confidenceThreshold: 0.25,
  nmsIoU: 0.7, maxDetections: 300, wasmThreads: 1,
  runtimeVersion: '1.31.0-dev.20260914-8d85527a0',
  personClass: 0, phoneClass: 67, bookClass: 73,
  capabilities: Object.freeze({ person_visible: true, head_down: false, phone_interaction: false, reading_or_writing: false }),
  modelAssets: MODEL_ASSETS,
  outputFormat: 'e2e_xyxy', exporterVersion: '8.4.38', onnxOpset: 20,
  resizeRounding: 'round', inverseScale: 'actual_rounded_axis_scale',
  interpolation: 'canvas_high', personAbsence: 'unknown', unsupportedBehavior: 'unknown',
});

const AXES = Object.freeze(['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing']);
const COCO_NAMES = Object.freeze(['person', 'bicycle', 'car', 'motorcycle', 'airplane', 'bus', 'train', 'truck', 'boat',
  'traffic light', 'fire hydrant', 'stop sign', 'parking meter', 'bench', 'bird', 'cat', 'dog', 'horse', 'sheep', 'cow',
  'elephant', 'bear', 'zebra', 'giraffe', 'backpack', 'umbrella', 'handbag', 'tie', 'suitcase', 'frisbee', 'skis',
  'snowboard', 'sports ball', 'kite', 'baseball bat', 'baseball glove', 'skateboard', 'surfboard', 'tennis racket',
  'bottle', 'wine glass', 'cup', 'fork', 'knife', 'spoon', 'bowl', 'banana', 'apple', 'sandwich', 'orange', 'broccoli',
  'carrot', 'hot dog', 'pizza', 'donut', 'cake', 'chair', 'couch', 'potted plant', 'bed', 'dining table', 'toilet', 'tv',
  'laptop', 'mouse', 'remote', 'keyboard', 'cell phone', 'microwave', 'oven', 'toaster', 'sink', 'refrigerator', 'book',
  'clock', 'vase', 'scissors', 'teddy bear', 'hair drier', 'toothbrush']);
const KEYPOINT_NAMES = Object.freeze(['nose', 'left_eye', 'right_eye', 'left_ear', 'right_ear', 'left_shoulder',
  'right_shoulder', 'left_elbow', 'right_elbow', 'left_wrist', 'right_wrist', 'left_hip', 'right_hip', 'left_knee',
  'right_knee', 'left_ankle', 'right_ankle']);

function modelError(code, message, details = null) {
  const error = new Error(message);
  error.code = code;
  error.runStatus = code;
  error.details = details;
  return error;
}

function requireFinite(value, name) {
  if (!Number.isFinite(value)) throw modelError('invalid_output', `Nonfinite ${name}`, { value: String(value) });
  return value;
}

function requireScore(value, name) {
  requireFinite(value, name);
  if (value < 0 || value > 1) throw modelError('invalid_output', `Out-of-range ${name}`, { value });
  return value;
}

export function letterboxGeometry(width, height, size = PROFILE.inputSize) {
  if (![width, height, size].every(value => Number.isSafeInteger(value) && value > 0)) {
    throw modelError('input_error', 'Image and letterbox dimensions must be positive integers');
  }
  const nominalScale = Math.min(size / width, size / height);
  const resizedWidth = Math.max(1, Math.round(width * nominalScale));
  const resizedHeight = Math.max(1, Math.round(height * nominalScale));
  return { originalWidth: width, originalHeight: height, size, nominalScale, resizedWidth, resizedHeight,
    padLeft: Math.round((size - resizedWidth) / 2 - 0.1),
    padTop: Math.round((size - resizedHeight) / 2 - 0.1),
    scaleX: resizedWidth / width, scaleY: resizedHeight / height };
}

export function rgbaToChw(rgba, size = PROFILE.inputSize) {
  const pixels = size * size;
  if (!(rgba instanceof Uint8Array || rgba instanceof Uint8ClampedArray) || rgba.length !== pixels * 4) {
    throw modelError('input_error', 'Unexpected canvas RGBA byte count');
  }
  const output = new Float32Array(pixels * 3);
  for (let index = 0; index < pixels; index++) {
    output[index] = rgba[index * 4] / 255;
    output[pixels + index] = rgba[index * 4 + 1] / 255;
    output[pixels * 2 + index] = rgba[index * 4 + 2] / 255;
  }
  return output;
}

export async function preprocessImage(imageBlob) {
  if (!(imageBlob instanceof Blob) || imageBlob.size === 0) throw modelError('input_error', 'Empty or invalid image Blob');
  if (typeof createImageBitmap !== 'function' || typeof OffscreenCanvas !== 'function') {
    throw modelError('unsupported', 'Worker image bitmap/canvas unavailable');
  }
  let bitmap;
  try {
    bitmap = await createImageBitmap(imageBlob, { imageOrientation: 'from-image', premultiplyAlpha: 'none', colorSpaceConversion: 'default' });
    const geometry = letterboxGeometry(bitmap.width, bitmap.height);
    const canvas = new OffscreenCanvas(PROFILE.inputSize, PROFILE.inputSize);
    const context = canvas.getContext('2d', { willReadFrequently: true });
    if (!context) throw modelError('unsupported', 'Worker 2D canvas unavailable');
    context.fillStyle = `rgb(${PROFILE.paddingValue}, ${PROFILE.paddingValue}, ${PROFILE.paddingValue})`;
    context.fillRect(0, 0, geometry.size, geometry.size);
    context.imageSmoothingEnabled = true;
    context.imageSmoothingQuality = 'high';
    context.drawImage(bitmap, geometry.padLeft, geometry.padTop, geometry.resizedWidth, geometry.resizedHeight);
    return { data: rgbaToChw(context.getImageData(0, 0, geometry.size, geometry.size).data), geometry };
  } catch (error) {
    if (error.code) throw error;
    throw modelError('input_error', `Image decode/preprocess failed: ${error.message}`);
  } finally {
    bitmap?.close();
  }
}

function originalPoint(x, y, geometry) {
  const rawX = (requireFinite(x, 'point x') - geometry.padLeft) / geometry.scaleX;
  const rawY = (requireFinite(y, 'point y') - geometry.padTop) / geometry.scaleY;
  return { x: Math.max(0, Math.min(geometry.originalWidth, rawX)),
    y: Math.max(0, Math.min(geometry.originalHeight, rawY)),
    unclampedX: rawX, unclampedY: rawY,
    withinImage: rawX >= 0 && rawX <= geometry.originalWidth && rawY >= 0 && rawY <= geometry.originalHeight };
}

export function restoreBox(box, geometry) {
  if (!Array.isArray(box) || box.length !== 4) throw modelError('invalid_output', 'Invalid xyxy box shape');
  box.forEach((value, index) => requireFinite(value, `box coordinate ${index}`));
  if (box[2] < box[0] || box[3] < box[1]) throw modelError('invalid_output', 'Invalid xyxy box');
  const topLeft = originalPoint(box[0], box[1], geometry);
  const bottomRight = originalPoint(box[2], box[3], geometry);
  return [topLeft.x, topLeft.y, bottomRight.x, bottomRight.y];
}

function intersectionOverUnion(a, b) {
  const intersection = Math.max(0, Math.min(a[2], b[2]) - Math.max(a[0], b[0]))
    * Math.max(0, Math.min(a[3], b[3]) - Math.max(a[1], b[1]));
  const areaA = Math.max(0, a[2] - a[0]) * Math.max(0, a[3] - a[1]);
  const areaB = Math.max(0, b[2] - b[0]) * Math.max(0, b[3] - b[1]);
  return intersection / Math.max(Number.EPSILON, areaA + areaB - intersection);
}

export function classAwareNms(candidates, threshold = PROFILE.nmsIoU, limit = PROFILE.maxDetections) {
  if (!Number.isFinite(threshold) || threshold < 0 || threshold > 1 || !Number.isInteger(limit) || limit < 1) {
    throw modelError('invalid_output', 'Invalid NMS settings');
  }
  const ordered = [...candidates].sort((a, b) => b.score - a.score || a.sourceIndex - b.sourceIndex);
  const selected = [];
  for (const candidate of ordered) {
    if (!selected.some(prior => prior.classId === candidate.classId
      && intersectionOverUnion(prior.modelBox, candidate.modelBox) > threshold)) selected.push(candidate);
    if (selected.length === limit) break;
  }
  return selected;
}

export function outputLayout(dims, task) {
  if (!['detect', 'pose'].includes(task) || !Array.isArray(dims) || dims.length !== 3
    || dims[0] !== 1 || !dims.every(value => Number.isInteger(value) && value > 0)) {
    throw modelError('invalid_output', 'Unsupported YOLO output shape', { task, dims });
  }
  const endToEndWidth = task === 'detect' ? 6 : 57;
  const rawWidth = task === 'detect' ? 84 : 56;
  if (dims[2] === endToEndWidth && dims[1] <= PROFILE.maxDetections) {
    return { mode: 'e2e_xyxy', rowCount: dims[1], rowWidth: endToEndWidth, channelsFirst: false };
  }
  if (dims[1] === rawWidth && dims[2] !== rawWidth) {
    return { mode: 'raw_xywh', rowCount: dims[2], rowWidth: rawWidth, channelsFirst: true };
  }
  if (dims[2] === rawWidth && dims[1] !== rawWidth) {
    return { mode: 'raw_xywh', rowCount: dims[1], rowWidth: rawWidth, channelsFirst: false };
  }
  throw modelError('invalid_output', 'Unsupported/ambiguous YOLO output shape', { task, dims });
}

export function decodeOutput(tensor, task, geometry) {
  if (tensor?.type !== 'float32' || !(tensor.data instanceof Float32Array)) {
    throw modelError('invalid_output', 'YOLO output must be a Float32 tensor');
  }
  const layout = outputLayout(Array.isArray(tensor.dims) ? [...tensor.dims] : null, task);
  if (tensor.data.length !== tensor.dims.reduce((total, dim) => total * dim, 1)) {
    throw modelError('invalid_output', 'Tensor shape/data length mismatch');
  }
  for (let index = 0; index < tensor.data.length; index++) requireFinite(tensor.data[index], `output[${index}]`);
  const get = (row, column) => tensor.data[layout.channelsFirst ? column * layout.rowCount + row : row * layout.rowWidth + column];
  const candidates = [];
  const classCount = task === 'detect' ? COCO_NAMES.length : 1;
  for (let row = 0; row < layout.rowCount; row++) {
    let score;
    let classId;
    let modelBox;
    let keypointOffset;
    if (layout.mode === 'e2e_xyxy') {
      score = requireScore(get(row, 4), 'detection confidence');
      classId = get(row, 5);
      if (!Number.isInteger(classId) || classId < 0 || classId >= classCount) {
        throw modelError('invalid_output', 'Invalid COCO class index', { task, classId, row });
      }
      modelBox = [get(row, 0), get(row, 1), get(row, 2), get(row, 3)];
      keypointOffset = 6;
    } else {
      classId = 0;
      score = -1;
      for (let category = 0; category < classCount; category++) {
        const confidence = requireScore(get(row, 4 + category), 'class confidence');
        if (confidence > score) { score = confidence; classId = category; }
      }
      const centerX = get(row, 0), centerY = get(row, 1), width = get(row, 2), height = get(row, 3);
      modelBox = [centerX - width / 2, centerY - height / 2, centerX + width / 2, centerY + height / 2];
      keypointOffset = 4 + classCount;
    }
    if (score < PROFILE.confidenceThreshold) continue;
    const bbox = restoreBox(modelBox, geometry);
    if (bbox[2] <= bbox[0] || bbox[3] <= bbox[1]) continue;
    const candidate = { sourceIndex: row, classId, className: task === 'detect' ? COCO_NAMES[classId] : 'person',
      score, modelBox, bbox, modelRow: Array.from({ length: layout.rowWidth }, (_, column) => get(row, column)) };
    if (task === 'pose') {
      candidate.keypoints = KEYPOINT_NAMES.map((name, index) => {
        const modelX = get(row, keypointOffset + index * 3);
        const modelY = get(row, keypointOffset + index * 3 + 1);
        const confidence = requireScore(get(row, keypointOffset + index * 3 + 2), 'keypoint confidence');
        return { index, name, ...originalPoint(modelX, modelY, geometry), confidence, modelX, modelY };
      });
    }
    candidates.push(candidate);
  }
  const selected = layout.mode === 'raw_xywh' ? classAwareNms(candidates) : candidates;
  return { layout, candidatesBeforeNms: candidates.length, nmsApplied: layout.mode === 'raw_xywh', instances: selected };
}

export function deriveObservations(detections, poses) {
  const person = detections.some(instance => instance.classId === PROFILE.personClass)
    || poses.some(instance => instance.classId === PROFILE.personClass);
  const observations = Object.fromEntries(AXES.map(axis => [axis, 'unknown']));
  observations.person_visible = person ? 'yes' : 'unknown';
  const reasons = Object.fromEntries(AXES.map(axis => [axis, 'unsupported_observation']));
  reasons.person_visible = person ? 'person_detection' : 'no_detection_not_evidence_of_absence';
  return { observations, reasons, capabilities: { ...PROFILE.capabilities } };
}

export function validateGraphMetadata(session, task) {
  const input = session.inputMetadata?.[0];
  const output = session.outputMetadata?.[0];
  const expectedOutput = [1, 300, task === 'detect' ? 6 : 57];
  if (session.inputNames?.length !== 1 || session.outputNames?.length !== 1
    || input?.name !== 'images' || input.isTensor !== true || input.type !== 'float32'
    || JSON.stringify(input.shape) !== JSON.stringify([1, 3, 640, 640])
    || output?.name !== 'output0' || output.isTensor !== true || output.type !== 'float32'
    || JSON.stringify(output.shape) !== JSON.stringify(expectedOutput)) {
    throw modelError('load_error', `Unexpected pinned ${task} graph metadata`, {
      inputs: session.inputMetadata, outputs: session.outputMetadata });
  }
  return { input: { name: input.name, type: input.type, shape: [...input.shape] },
    output: { name: output.name, type: output.type, shape: [...output.shape] },
    decoder: 'e2e_xyxy', exporterVersion: PROFILE.exporterVersion, onnxOpset: PROFILE.onnxOpset };
}

async function loadVerifiedAsset(asset, assetRoot, onProgress) {
  const url = `${assetRoot.replace(/\/+$/, '')}/models/yolo/${asset.filename}`;
  onProgress?.({ stage: 'download', task: asset.task, filename: asset.filename, loadedBytes: 0, totalBytes: asset.bytes });
  let response;
  try { response = await fetch(url); }
  catch (error) { throw modelError('download_error', `Model fetch failed: ${asset.filename}: ${error.message}`); }
  if (!response.ok) throw modelError('download_error', `Model HTTP ${response.status}: ${asset.filename}`);
  const buffer = await response.arrayBuffer();
  if (buffer.byteLength !== asset.bytes) throw modelError('download_error', `Unexpected bytes: ${asset.filename}`);
  const digest = await crypto.subtle.digest('SHA-256', buffer);
  const sha256 = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
  if (sha256 !== asset.sha256) throw modelError('download_error', `Model SHA mismatch: ${asset.filename}`);
  onProgress?.({ stage: 'download', task: asset.task, filename: asset.filename, loadedBytes: asset.bytes, totalBytes: asset.bytes });
  return { buffer, metadata: { ...asset, loadedUrl: url, verifiedBytes: buffer.byteLength, verifiedSha256: sha256 } };
}

export function createYoloAdapter({
  importRuntime = () => import('/runtime/ort/ort.webgpu.bundle.min.mjs'),
  loadAsset = loadVerifiedAsset, preprocess = preprocessImage,
  clock = () => performance.now(), supportsWebGPU = () => Boolean(globalThis.navigator?.gpu),
} = {}) {
  let prepared = null;
  let prepareDone = null;
  let runDone = null;
  let disposeDone = null;
  let generation = 0;

  async function releaseSessions(sessions) {
    const outcomes = await Promise.allSettled(sessions.filter(Boolean).map(async session => session.release()));
    const failures = outcomes.filter(result => result.status === 'rejected');
    if (failures.length) throw modelError('runtime_error', 'Session release failed', { errors: failures.map(result => String(result.reason)) });
  }

  async function prepare({ assetRoot = '/assets/', onProgress } = {}) {
    if (prepared || prepareDone || runDone || disposeDone) throw modelError('load_error', 'YOLO already prepared/busy; dispose before prepare');
    if (!supportsWebGPU()) throw modelError('unsupported', 'WebGPU API unavailable; no automatic WASM substitution');
    const started = clock();
    const token = ++generation;
    const sessions = [];
    let finishPrepare;
    prepareDone = new Promise(resolve => { finishPrepare = resolve; });
    try {
      const ort = await importRuntime();
      ort.env.wasm.numThreads = PROFILE.wasmThreads;
      ort.env.wasm.wasmPaths = '/runtime/ort/';
      ort.env.wasm.proxy = false;
      const models = {};
      const assets = [];
      for (const asset of MODEL_ASSETS) {
        if (token !== generation) throw modelError('cancelled', 'YOLO prepare cancelled');
        const loaded = await loadAsset(asset, assetRoot, onProgress);
        onProgress?.({ stage: 'load', task: asset.task, filename: asset.filename });
        const session = await ort.InferenceSession.create(loaded.buffer, { executionProviders: ['webgpu'] });
        sessions.push(session);
        models[asset.task] = validateGraphMetadata(session, asset.task);
        assets.push(loaded.metadata);
      }
      if (token !== generation) throw modelError('cancelled', 'YOLO prepare cancelled');
      prepared = { ort, det: sessions[0], pose: sessions[1], models, token };
      return { adapterId: PROFILE.adapterId, profile: PROFILE, capabilities: { ...PROFILE.capabilities },
        models, assets, runtime: { name: 'onnxruntime-web', version: PROFILE.runtimeVersion,
          executionProviders: ['webgpu'], wasmThreads: PROFILE.wasmThreads, fallback: false },
        timings: { prepareMs: clock() - started } };
    } catch (error) {
      try { await releaseSessions(sessions); } catch (cleanup) { error.cleanupErrors = cleanup.details; }
      if (error.code) throw error;
      throw modelError('load_error', `YOLO WebGPU preparation failed: ${error.message}`);
    } finally {
      finishPrepare();
      prepareDone = null;
    }
  }

  async function analyze({ imageBlob, sampleId, profile = PROFILE } = {}) {
    if (!prepared) throw modelError('runtime_error', 'YOLO not prepared');
    if (runDone) throw modelError('runtime_error', 'YOLO already analyzing; concurrent inference rejected');
    if (profile.id !== PROFILE.id || JSON.stringify(profile) !== JSON.stringify(PROFILE)) {
      throw modelError('input_error', 'Requested YOLO profile differs from fixed profile');
    }
    const state = prepared;
    const started = clock();
    let finishRun;
    runDone = new Promise(resolve => { finishRun = resolve; });
    let input;
    let detOutputs;
    let poseOutputs;
    let result;
    let analysisFailure;
    try {
      const { data, geometry } = await preprocess(imageBlob);
      if (prepared !== state) throw modelError('cancelled', 'YOLO run cancelled');
      input = new state.ort.Tensor('float32', data, [1, 3, 640, 640]);
      const preprocessed = clock();
      detOutputs = await state.det.run({ images: input });
      const detected = clock();
      if (prepared !== state) throw modelError('cancelled', 'YOLO run cancelled');
      poseOutputs = await state.pose.run({ images: input });
      const posed = clock();
      if (prepared !== state) throw modelError('cancelled', 'YOLO run cancelled');
      const detectionTensor = detOutputs.output0;
      const poseTensor = poseOutputs.output0;
      for (const [tensor, task] of [[detectionTensor, 'detect'], [poseTensor, 'pose']]) {
        if (JSON.stringify(tensor?.dims) !== JSON.stringify(state.models[task].output.shape)) {
          throw modelError('invalid_output', `Runtime ${task} shape changed`, { dims: tensor?.dims });
        }
      }
      const detection = decodeOutput(detectionTensor, 'detect', geometry);
      const pose = decodeOutput(poseTensor, 'pose', geometry);
      const labels = deriveObservations(detection.instances, pose.instances);
      const rawEvidence = { sampleId, geometry, coordinateSpace: 'original_image_pixels', modelCoordinateSpace: '640_letterbox_pixels',
        confidenceThreshold: PROFILE.confidenceThreshold, nmsIoUIfRaw: PROFILE.nmsIoU,
        detections: detection.instances, poses: pose.instances,
        interestObjectCounts: Object.fromEntries([0, 67, 73].map(classId => [COCO_NAMES[classId],
          detection.instances.filter(instance => instance.classId === classId).length])),
        decoder: { detection: detection.layout, pose: pose.layout, detectionNmsApplied: detection.nmsApplied,
          poseNmsApplied: pose.nmsApplied },
        rawOutputs: { detection: { name: 'output0', type: detectionTensor.type, dims: [...detectionTensor.dims], values: Array.from(detectionTensor.data) },
          pose: { name: 'output0', type: poseTensor.type, dims: [...poseTensor.dims], values: Array.from(poseTensor.data) } },
        interpretation: 'Object presence and raw keypoints only; unsupported behavior axes stay unknown' };
      const postprocessed = clock();
      result = { runStatus: 'ok', ...labels, rawEvidence, localRawText: null,
        timings: { preprocessMs: preprocessed - started, detectionMs: detected - preprocessed,
          poseMs: posed - detected, inferenceMs: posed - preprocessed, postprocessMs: postprocessed - posed,
          pipelineMs: postprocessed - started } };
    } catch (error) {
      analysisFailure = error.code ? error : modelError('runtime_error', `YOLO inference failed: ${error.message}`);
      throw analysisFailure;
    } finally {
      const cleanupStart = clock();
      const cleanupErrors = [];
      try {
        for (const tensor of [input, ...Object.values(detOutputs ?? {}), ...Object.values(poseOutputs ?? {})]) {
          try { await tensor?.dispose?.(); } catch (error) { cleanupErrors.push(String(error)); }
        }
      } finally { finishRun(); runDone = null; }
      if (cleanupErrors.length) {
        if (analysisFailure) analysisFailure.cleanupErrors = cleanupErrors;
        else throw modelError('runtime_error', 'Tensor cleanup failed', { errors: cleanupErrors });
      }
      if (result) {
        result.timings.cleanupMs = clock() - cleanupStart;
        result.timings.pipelineMs = clock() - started;
        result.timings.allMs = result.timings.pipelineMs;
      }
    }
    return result;
  }

  async function dispose() {
    if (disposeDone) return disposeDone;
    const state = prepared;
    prepared = null;
    generation++;
    disposeDone = (async () => {
      await prepareDone;
      await runDone;
      await releaseSessions(state ? [state.det, state.pose] : []);
      return { status: 'disposed', releasedSessions: state ? 2 : 0 };
    })();
    try { return await disposeDone; } finally { disposeDone = null; }
  }
  return { prepare, analyze, dispose };
}

const adapter = createYoloAdapter();
export const prepare = options => adapter.prepare(options);
export const analyze = options => adapter.analyze(options);
export const dispose = () => adapter.dispose();
