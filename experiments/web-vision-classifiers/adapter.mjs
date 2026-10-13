import { AXES, PREPROCESS, classifyLogits, experimentError, preprocessImage, requireCondition, sha256, validateModel } from './common.mjs';
import { FEATURE_SCHEMA, extractFeatures } from './features.mjs';

export async function loadVerifiedAsset(asset, onProgress = null) {
  const started = performance.now();
  onProgress?.({ stage: 'download', asset: asset.url, bytes: asset.bytes });
  const response = await fetch(asset.url);
  requireCondition(response.ok, `Asset HTTP ${response.status}: ${asset.url}`, 'download_error');
  const buffer = await response.arrayBuffer();
  const digest = await sha256(buffer);
  requireCondition(buffer.byteLength === asset.bytes && digest === asset.sha256,
    `Asset bytes/SHA mismatch: ${asset.url}`, 'integrity_error');
  return { buffer, receipt: { url: asset.url, bytes: buffer.byteLength, sha256: digest, verified: true,
    readAndVerifyMs: performance.now() - started } };
}
function metadataShape(session, inputName, shape, outputName, outputShape) {
  const input = session.inputMetadata?.find(item => item.name === inputName);
  const output = session.outputMetadata?.find(item => item.name === outputName);
  requireCondition(session.inputNames?.length === 1 && session.inputNames[0] === inputName && input?.type === 'float32'
    && JSON.stringify(input.shape) === JSON.stringify(shape), 'Unexpected ONNX input metadata', 'load_error');
  requireCondition(session.outputNames?.length === 1 && session.outputNames[0] === outputName && output?.type === 'float32'
    && JSON.stringify(output.shape) === JSON.stringify(outputShape), 'Unexpected ONNX output metadata', 'load_error');
  return { input: { name: inputName, type: input.type, shape: input.shape },
    output: { name: outputName, type: output.type, shape: output.shape } };
}
export function createAdapter({
  importRuntime = () => import('/runtime/ort/ort.webgpu.bundle.min.mjs'),
  importYolo = () => import('/legacy/yolo.mjs'),
  loadAsset = loadVerifiedAsset, imagePreprocess = preprocessImage,
  clock = () => performance.now(), supportsWebGPU = () => Boolean(globalThis.navigator?.gpu),
} = {}) {
  let state = null, busy = false;
  const disposeTensors = async tensors => {
    const results = await Promise.allSettled(tensors.filter(Boolean).map(tensor => tensor.dispose?.()));
    if (results.some(result => result.status === 'rejected')) throw experimentError('runtime_error', 'Tensor disposal failed');
  };
  const releaseSessions = async sessions => {
    const results = await Promise.allSettled(sessions.filter(Boolean).map(session => session.release()));
    if (results.some(result => result.status === 'rejected')) throw experimentError('runtime_error', 'ONNX session release failed');
  };
  async function prepare({ model = null, mode = 'classification', provider = 'wasm', warmups = 2, onProgress } = {}) {
    requireCondition(!state && !busy, 'One active prepared model allowed', 'lifecycle_error');
    requireCondition(['wasm', 'webgpu'].includes(provider), 'Explicit WASM or WebGPU provider required');
    requireCondition(provider !== 'webgpu' || supportsWebGPU(), 'WebGPU unavailable; no silent substitution', 'unsupported');
    requireCondition(['classification', 'feature-extraction'].includes(mode), 'Invalid prepare mode');
    if (mode === 'classification') validateModel(model);
    requireCondition(Number.isSafeInteger(warmups) && warmups >= 0 && warmups <= 10, 'Invalid warmup count');
    busy = true;
    const started = clock(), sessions = [], receipts = [], warmupRecords = [];
    try {
      const ort = await importRuntime();
      ort.env.wasm.numThreads = 1; ort.env.wasm.proxy = false; ort.env.wasm.wasmPaths = '/runtime/ort/';
      const yoloNeeded = mode === 'feature-extraction' || model?.inputKind === 'features';
      let yolo = null, detector = null, pose = null, classifier = null;
      const graphs = {};
      if (yoloNeeded) {
        yolo = await importYolo();
        for (const asset of yolo.MODEL_ASSETS) {
          const loaded = await loadAsset({ ...asset, url: `/assets/models/yolo/${asset.filename}` }, onProgress);
          receipts.push(loaded.receipt);
          onProgress?.({ stage: 'load', task: asset.task, provider });
          const session = await ort.InferenceSession.create(loaded.buffer, { executionProviders: [provider] });
          sessions.push(session); graphs[asset.task] = yolo.validateGraphMetadata(session, asset.task);
          if (asset.task === 'detect') detector = session; else pose = session;
        }
      }
      if (model) {
        const loaded = await loadAsset(model.onnx, onProgress); receipts.push(loaded.receipt);
        onProgress?.({ stage: 'load', modelId: model.modelId, provider });
        classifier = await ort.InferenceSession.create(loaded.buffer, { executionProviders: [provider] });
        sessions.push(classifier);
        graphs.classifier = metadataShape(classifier, model.inputName, model.inputShape, model.outputName, [1, AXES.length]);
      }
      const prepared = { ort, yolo, detector, pose, classifier, model, mode, provider, graphs, sessions };
      for (let index = 0; index < warmups; index++) {
        const warmStart = clock();
        if (yoloNeeded) {
          const tensor = new ort.Tensor('float32', new Float32Array(3 * 640 * 640), [1, 3, 640, 640]);
          let outputs1, outputs2;
          try { outputs1 = await detector.run({ images: tensor }); outputs2 = await pose.run({ images: tensor }); }
          finally { await disposeTensors([tensor, ...Object.values(outputs1 ?? {}), ...Object.values(outputs2 ?? {})]); }
        }
        if (classifier) {
          const input = new ort.Tensor('float32', new Float32Array(model.inputShape.reduce((a, b) => a * b, 1)), model.inputShape);
          let outputs;
          try { outputs = await classifier.run({ [model.inputName]: input }); }
          finally { await disposeTensors([input, ...Object.values(outputs ?? {})]); }
        }
        warmupRecords.push({ phase: 'warmup', index, input: 'zero_tensor_smoke_only', qualityExcluded: true, elapsedMs: clock() - warmStart });
      }
      state = prepared;
      return { mode, modelId: model?.modelId ?? 'yolo26-det-pose-features', model: model ?? null,
        runtime: { name: 'onnxruntime-web', version: ort.env.versions?.web ?? null,
          executionProviders: [provider], wasmThreads: 1, wasmProxy: false, fallback: false },
        graphs, assets: receipts, featureSchema: yoloNeeded ? FEATURE_SCHEMA : null, warmups: warmupRecords,
        timings: { prepareMs: clock() - started }, qualityExcluded: true };
    } catch (error) {
      try { await releaseSessions(sessions); } catch (cleanup) { error.cleanupError = cleanup.message; }
      throw error.code ? error : experimentError('load_error', error.message);
    } finally { busy = false; }
  }
  async function extract(stateSnapshot, imageBlob) {
    const { yolo, ort, detector, pose } = stateSnapshot;
    const started = clock(), prepared = await yolo.preprocessImage(imageBlob), preprocessed = clock();
    let input, detectionOutputs, poseOutputs;
    try {
      input = new ort.Tensor('float32', prepared.data, [1, 3, 640, 640]);
      detectionOutputs = await detector.run({ images: input }); const detected = clock();
      poseOutputs = await pose.run({ images: input }); const posed = clock();
      const detections = yolo.decodeOutput(detectionOutputs.output0, 'detect', prepared.geometry).instances;
      const poses = yolo.decodeOutput(poseOutputs.output0, 'pose', prepared.geometry).instances;
      const features = extractFeatures({ detections, poses, width: prepared.geometry.originalWidth, height: prepared.geometry.originalHeight });
      return { ...features, geometry: prepared.geometry,
        timings: { preprocessMs: preprocessed - started, detectionMs: detected - preprocessed,
          poseMs: posed - detected, featureExtractionMs: clock() - posed, yoloInferenceMs: posed - preprocessed,
          frontEndPipelineMs: clock() - started } };
    } finally { await disposeTensors([input, ...Object.values(detectionOutputs ?? {}), ...Object.values(poseOutputs ?? {})]); }
  }
  async function analyze({ imageBlob } = {}) {
    requireCondition(state && !busy, 'Model unprepared or active inference', 'lifecycle_error');
    busy = true;
    const snapshot = state, started = clock();
    let input, outputs, result;
    try {
      let prepared, features;
      if (snapshot.yolo) {
        features = await extract(snapshot, imageBlob);
        if (snapshot.mode === 'feature-extraction') return { runStatus: 'ok', ...features,
          observations: null, probabilities: null, logits: null,
          timings: { ...features.timings, inferenceMs: features.timings.yoloInferenceMs, pipelineMs: clock() - started },
          interpretation: 'Numeric input features only; behavior classification not run' };
        prepared = { data: Float32Array.from(features.features), geometry: features.geometry };
      } else prepared = await imagePreprocess(imageBlob, snapshot.model.preprocess ?? PREPROCESS);
      const preprocessed = clock();
      input = new snapshot.ort.Tensor('float32', prepared.data, snapshot.model.inputShape);
      outputs = await snapshot.classifier.run({ [snapshot.model.inputName]: input });
      const inferred = clock(), tensor = outputs[snapshot.model.outputName];
      requireCondition(tensor?.type === 'float32' && JSON.stringify(tensor.dims) === JSON.stringify([1, AXES.length]), 'Unexpected logits tensor', 'invalid_output');
      const logits = Array.from(tensor.data);
      const classified = classifyLogits(logits, snapshot.model);
      result = { runStatus: 'ok', ...classified, logits, features: features?.features ?? null,
        featureVersion: features?.featureVersion ?? null, selected: features?.selected ?? null,
        geometry: prepared.geometry, inputSha256: prepared.inputSha256 ?? await sha256(prepared.data.buffer),
        timings: { ...features?.timings, preprocessMs: preprocessed - started,
          classifierInferenceMs: inferred - preprocessed,
          inferenceMs: inferred - preprocessed + (features?.timings.yoloInferenceMs ?? 0),
          postprocessMs: clock() - inferred, pipelineMs: clock() - started } };
      return result;
    } catch (error) { throw error.code ? error : experimentError('runtime_error', error.message); }
    finally {
      const cleanupStart = clock();
      try { await disposeTensors([input, ...Object.values(outputs ?? {})]); }
      finally { busy = false; }
      if (result) { result.timings.cleanupMs = clock() - cleanupStart; result.timings.pipelineMs = clock() - started; }
    }
  }
  async function dispose() {
    requireCondition(!busy, 'Wait for active call before release', 'lifecycle_error');
    const snapshot = state; state = null;
    await releaseSessions(snapshot?.sessions ?? []);
    return { status: 'released', releasedSessions: snapshot?.sessions.length ?? 0 };
  }
  return { prepare, analyze, dispose };
}
