import { AXES, PREPROCESS, classifyLogits, experimentError, preprocessImage, requireCondition, sha256, validateModel } from './common.mjs';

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
    requireCondition(mode === 'classification', 'v5 supports image-view classification only');
    validateModel(model);
    requireCondition(Number.isSafeInteger(warmups) && warmups >= 0 && warmups <= 10, 'Invalid warmup count');
    busy = true;
    const started = clock(), sessions = [], receipts = [], warmupRecords = [];
    try {
      const ort = await importRuntime();
      ort.env.wasm.numThreads = 1; ort.env.wasm.proxy = false; ort.env.wasm.wasmPaths = '/runtime/ort/';
      let classifier = null;
      const graphs = {};
      if (model) {
        const loaded = await loadAsset(model.onnx, onProgress); receipts.push(loaded.receipt);
        onProgress?.({ stage: 'load', modelId: model.modelId, provider });
        classifier = await ort.InferenceSession.create(loaded.buffer, { executionProviders: [provider] });
        sessions.push(classifier);
        graphs.classifier = metadataShape(classifier, model.inputName, model.inputShape, model.outputName, [1, AXES.length]);
      }
      const prepared = { ort, classifier, model, mode, provider, graphs, sessions };
      for (let index = 0; index < warmups; index++) {
        const warmStart = clock();
        if (classifier) {
          const input = new ort.Tensor('float32', new Float32Array(model.inputShape.reduce((a, b) => a * b, 1)), model.inputShape);
          let outputs;
          try { outputs = await classifier.run({ [model.inputName]: input }); }
          finally { await disposeTensors([input, ...Object.values(outputs ?? {})]); }
        }
        warmupRecords.push({ phase: 'warmup', index, input: 'zero_tensor_smoke_only', qualityExcluded: true, elapsedMs: clock() - warmStart });
      }
      state = prepared;
      return { mode, modelId: model.modelId, model,
        runtime: { name: 'onnxruntime-web', version: ort.env.versions?.web ?? null,
          executionProviders: [provider], wasmThreads: 1, wasmProxy: false, fallback: false,
          fallbackMeaning: 'No automatic provider retry; per-operator placement is not profiled', operatorPlacement: 'unmeasured' },
        graphs, assets: receipts, warmups: warmupRecords,
        timings: { prepareMs: clock() - started }, qualityExcluded: true };
    } catch (error) {
      try { await releaseSessions(sessions); } catch (cleanup) { error.cleanupError = cleanup.message; }
      throw error.code ? error : experimentError('load_error', error.message);
    } finally { busy = false; }
  }
  async function analyze({ imageBlob } = {}) {
    requireCondition(state && !busy, 'Model unprepared or active inference', 'lifecycle_error');
    busy = true;
    const snapshot = state, started = clock();
    let input, outputs, result;
    try {
      const prepared = await imagePreprocess(imageBlob, snapshot.model.preprocess ?? PREPROCESS);
      requireCondition(prepared.data instanceof Float32Array && prepared.data.length === snapshot.model.inputShape.reduce((a, b) => a * b, 1),
        'Unexpected packed image-view input', 'input_error');
      const preprocessed = clock();
      input = new snapshot.ort.Tensor('float32', prepared.data, snapshot.model.inputShape);
      outputs = await snapshot.classifier.run({ [snapshot.model.inputName]: input });
      const inferred = clock(), tensor = outputs[snapshot.model.outputName];
      requireCondition(tensor?.type === 'float32' && JSON.stringify(tensor.dims) === JSON.stringify([1, AXES.length]), 'Unexpected logits tensor', 'invalid_output');
      const logits = Array.from(tensor.data);
      const classified = classifyLogits(logits, snapshot.model);
      result = { runStatus: 'ok', ...classified, logits, inputViews: prepared.inputViews ?? [],
        geometry: prepared.geometry, inputSha256: prepared.inputSha256 ?? await sha256(prepared.data.buffer),
        timings: { preprocessMs: preprocessed - started,
          classifierInferenceMs: inferred - preprocessed,
          inferenceMs: inferred - preprocessed,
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
