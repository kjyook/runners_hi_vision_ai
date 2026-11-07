// One module serves as the page launcher and dedicated worker entrypoint.
// Node imports only its small lifecycle helpers for fixture tests.
import {preprocessRasterRgba, sha256} from '../web-vision-classifiers-v6/web/common.mjs';
import {cropRgba} from '../web-vision-classifiers-v8/web/decisions.mjs';
import {variants} from '../web-vision-classifiers-v15/web/decisions.mjs';
import {combineCapture, fusionInput, postprocess} from './runtime.mjs';

const clock = () => performance.now();
function check(condition, message) { if (!condition) throw new Error(message); }
export function resources() {
  return {tensorsCreated: 0, tensorsDisposed: 0, bitmapsOpened: 0, bitmapsClosed: 0,
    sessionsCreated: 0, sessionsReleased: 0, liveSessions: 0, maxLiveSessions: 0,
    sessionRunsAttempted: 0, sessionRunsRejected: 0, gpuDevicesCreated: 0, gpuDevicesDestroyed: 0,
    gpuQueueDrained: false, gpuDeviceLoss: null, gpuUncapturedErrors: [], cleanupErrors: []};
}

function numericLimits(limits) {
  if (!limits) return {};
  const keys = new Set([...Object.keys(limits), ...Object.getOwnPropertyNames(Object.getPrototypeOf(limits) ?? {})]);
  return Object.fromEntries([...keys].filter(key => typeof limits[key] === 'number' && Number.isFinite(limits[key]))
    .map(key => [key, limits[key]]));
}

export async function detectProvider(provider, browserNavigator) {
  check(['wasm', 'webgpu'].includes(provider), 'Unknown requested provider');
  const report = {status: 'not-requested', reason: 'webgpu_not_requested', navigatorGpu: null,
    requestAdapterAttempted: false, adapterReturned: false, requestAdapterMs: 0};
  if (provider === 'wasm') return {report, adapter: null};
  const gpu = browserNavigator?.gpu;
  report.navigatorGpu = !!gpu;
  if (!gpu || typeof gpu.requestAdapter !== 'function') return {adapter: null, report: {...report,
    status: 'not-supported', reason: !gpu ? 'navigator_gpu_missing' : 'request_adapter_unavailable'}};
  const requestAdapterOptions = {forceFallbackAdapter: false}, started = clock();
  let adapter;
  report.requestAdapterAttempted = true; report.requestAdapterOptions = requestAdapterOptions;
  try { adapter = await gpu.requestAdapter(requestAdapterOptions); }
  catch (error) { return {adapter: null, report: {...report, status: 'failed', reason: 'request_adapter_rejected',
    requestAdapterMs: clock()-started, error: String(error)}}; }
  report.requestAdapterMs = clock()-started;
  if (!adapter) return {adapter: null, report: {...report, status: 'not-supported', reason: 'request_adapter_returned_null'}};
  let adapterInfo = null, infoError = null;
  try {
    const info = adapter.info ?? (typeof adapter.requestAdapterInfo === 'function' ? await adapter.requestAdapterInfo() : null);
    if (info) adapterInfo = Object.fromEntries(['vendor', 'architecture', 'device', 'description']
      .filter(key => typeof info[key] === 'string').map(key => [key, info[key]]));
  } catch (error) { infoError = String(error); }
  return {adapter, report: {...report, status: 'supported', reason: null, adapterReturned: true, adapterInfo, infoError,
    isFallbackAdapter: typeof adapter.isFallbackAdapter === 'boolean' ? adapter.isFallbackAdapter : null,
    features: Array.from(adapter.features ?? []).sort(), limits: numericLimits(adapter.limits),
    interpretation: 'WebGPU API support; adapter may be software, not proof of hardware acceleration or model support'}};
}

export function sessionConfiguration(provider = 'wasm', device = null) {
  check(['wasm', 'webgpu'].includes(provider), 'Unknown requested provider');
  if (provider === 'wasm') {
    check(device === null, 'WASM must not receive a GPU device');
    return {executionProviders: ['wasm'], graphOptimizationLevel: 'all'};
  }
  check(device, 'WebGPU requires the explicitly acquired device');
  // This key is supported by the pinned ORT JSEP binary. Unsupported graph
  // nodes fail session creation; they must not silently execute on CPU/WASM.
  return {executionProviders: [{name: 'webgpu', device}], graphOptimizationLevel: 'all',
    extra: {session: {disable_cpu_ep_fallback: '1'}}};
}

export async function destroyOwnedGpuDevice(device, ledger, timeoutMs = 5000) {
  if (!device) return;
  let error;
  try { await device.queue.onSubmittedWorkDone(); ledger.gpuQueueDrained = true; }
  catch (failure) { ledger.cleanupErrors.push(`GPU queue completion: ${failure}`); error = failure; }
  try { device.destroy(); ledger.gpuDevicesDestroyed++; }
  catch (failure) { ledger.cleanupErrors.push(`GPU device.destroy: ${failure}`); error ??= failure; }
  let timer;
  try {
    const lost = await Promise.race([device.lost, new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error('Owned GPU device loss confirmation timed out')), timeoutMs);
    })]);
    ledger.gpuDeviceLoss = {reason: lost?.reason ?? null, message: lost?.message ?? ''};
    check(lost?.reason === 'destroyed', 'GPU device was lost unexpectedly');
  } catch (failure) { ledger.cleanupErrors.push(`GPU device loss: ${failure}`); error ??= failure; }
  finally { clearTimeout(timer); }
  if (error) throw error;
}

async function verified(url, digest) {
  const response = await fetch(url);
  check(response.ok, `Fetch failed: ${url}/${response.status}`);
  const bytes = await response.arrayBuffer();
  check(await sha256(bytes) === digest, `Checksum mismatch: ${url}`);
  return bytes;
}

export async function withBitmap(bitmap, ledger, operation) {
  ledger.bitmapsOpened++;
  let result, error;
  try { result = await operation(bitmap); } catch (failure) { error = failure; }
  try { bitmap.close(); ledger.bitmapsClosed++; }
  catch (failure) { ledger.cleanupErrors.push(`bitmap.close: ${failure}`); error ??= failure; }
  if (error) throw error;
  return result;
}

export async function runTensors(ort, session, descriptors, width, ledger, observation = {}) {
  const owned = new Set(), feeds = {};
  let result, error;
  const track = tensor => { if (!owned.has(tensor)) { owned.add(tensor); ledger.tensorsCreated++; } return tensor; };
  try {
    for (const {name, data, dims} of descriptors) feeds[name] = track(new ort.Tensor('float32', data, dims));
    const started = clock(); let outputs;
    observation.attempted = true; ledger.sessionRunsAttempted++;
    try { outputs = await session.run(feeds); }
    catch (failure) {
      observation.rejected = true; observation.error = String(failure.stack ?? failure);
      ledger.sessionRunsRejected++; throw failure;
    }
    const inferenceMs = clock()-started;
    for (const tensor of Object.values(outputs)) track(tensor);
    const tensor = outputs.logits;
    check(tensor?.type === 'float32' && tensor.dims.length === 2 && tensor.dims[0] === 1 && tensor.dims[1] === width,
      'Unexpected logits tensor contract');
    const logits = Array.from(tensor.data);
    check(logits.length === width && logits.every(Number.isFinite), 'Nonfinite or wrong-width logits');
    result = {logits, inferenceMs};
  } catch (failure) { error = failure; }
  for (const tensor of owned) {
    try { await tensor.dispose(); ledger.tensorsDisposed++; }
    catch (failure) { ledger.cleanupErrors.push(`tensor.dispose: ${failure}`); error ??= failure; }
  }
  if (error) throw error;
  return result;
}

export async function withSession(ort, model, name, ledger, sessions, operation, load = verified,
  backend = {provider: 'wasm', device: null}) {
  const options = sessionConfiguration(backend.provider, backend.device);
  const record = {name, created: false, released: false, actualProvider: null, requestedProvider: backend.provider,
    executionProviders: options.executionProviders.map(ep => typeof ep === 'string' ? ep : ep.name),
    cpuFallbackDisabled: options.extra?.session?.disable_cpu_ep_fallback === '1',
    explicitGpuDevice: backend.provider === 'webgpu' && options.executionProviders[0].device === backend.device,
    providerSelectionEvidence: 'Successful single-EP session; WebGPU additionally disables CPU EP fallback'};
  sessions.push(record);
  let session, result, error;
  try {
    let started = clock();
    const bytes = await load(model.url, model.sha256); record.fetchMs = clock()-started;
    record.modelVerified = true; record.modelSha256 = model.sha256;
    started = clock();
    session = await ort.InferenceSession.create(bytes, options);
    record.createMs = clock()-started; record.created = true; record.actualProvider = backend.provider;
    ledger.sessionsCreated++; ledger.liveSessions++;
    ledger.maxLiveSessions = Math.max(ledger.maxLiveSessions, ledger.liveSessions);
    const expected = name === 'fusion' ? ['features'] : ['details', 'images'];
    check(JSON.stringify([...session.inputNames].sort()) === JSON.stringify(expected)
      && JSON.stringify([...session.outputNames]) === '["logits"]', 'Session input/output names mismatch');
    result = await operation(session);
  } catch (failure) { error = failure; }
  if (session) {
    const started = clock();
    try {
      await session.release(); record.released = true;
      ledger.sessionsReleased++; ledger.liveSessions--;
    } catch (failure) { ledger.cleanupErrors.push(`session.release(${name}): ${failure}`); error ??= failure; }
    record.releaseMs = clock()-started;
  }
  if (error) throw error;
  return result;
}

async function decode(sample, ledger, profile) {
  let started = clock();
  const bytes = await verified(sample.url, sample.sha256), fetchMs = clock()-started;
  started = clock();
  const bitmap = await createImageBitmap(new Blob([bytes], {type: 'image/png'}),
    {imageOrientation: 'from-image', premultiplyAlpha: 'none', colorSpaceConversion: 'default'});
  return withBitmap(bitmap, ledger, image => {
    const canvas = new OffscreenCanvas(image.width, image.height), context = canvas.getContext('2d', {willReadFrequently: true});
    check(context, '2D canvas unavailable');
    try {
      context.drawImage(image, 0, 0);
      const rgba = context.getImageData(0, 0, image.width, image.height).data;
      const decodeMs = clock()-started, preprocessStart = clock();
      const crop = cropRgba(rgba, image.width, image.height);
      const full = preprocessRasterRgba(rgba, image.width, image.height, profile).data;
      const roi = preprocessRasterRgba(crop.rgba, crop.width, crop.height, profile).data;
      return {full, roi, fetchMs, decodeMs, preprocessMs: clock()-preprocessStart, width: image.width, height: image.height};
    } finally { canvas.width = canvas.height = 0; }
  });
}

const imageFeeds = prepared => [
  {name: 'images', data: prepared.full, dims: [1,3,224,224]},
  {name: 'details', data: prepared.roi, dims: [1,3,224,224]},
];
async function imageInference(ort, session, sample, width, ledger, profile) {
  const prepared = await decode(sample, ledger, profile);
  const fullInputSha256 = await sha256(prepared.full.buffer), roiInputSha256 = await sha256(prepared.roi.buffer);
  const inference = await runTensors(ort, session, imageFeeds(prepared), width, ledger);
  return {prepared, public: {fullInputSha256, roiInputSha256, ...inference, width: prepared.width, height: prepared.height,
    fetchMs: prepared.fetchMs, decodeMs: prepared.decodeMs, preprocessMs: prepared.preprocessMs}};
}

export function captureCheck(captureId, legacy, newer) {
  const before = JSON.stringify(legacy), combined = combineCapture(captureId, legacy, newer);
  return {combined, legacyReferencePreserved: combined.legacy === legacy, legacyJsonUnchanged: JSON.stringify(legacy) === before};
}

async function injectOrtFailure(ort, session, prepared, sample, legacy, ledger) {
  const created = ledger.tensorsCreated, disposed = ledger.tensorsDisposed;
  const observation = {};
  try {
    // Deliberately incompatible with the frozen 224x224 B graph. This goes
    // through actual InferenceSession.run; no synthetic throw substitutes it.
    await runTensors(ort, session, [{name: 'images', data: prepared.full.subarray(0, 3*223*224), dims: [1,3,223,224]},
      {name: 'details', data: prepared.roi, dims: [1,3,224,224]}], 3, ledger, observation);
  } catch { /* Only a rejection observed inside session.run counts below. */ }
  check(observation.attempted === true && observation.rejected === true && ledger.cleanupErrors.length === 0,
    'Fault injection did not produce a cleanly disposed ORT session.run error');
  const reason = 'forced_new_classifier_failure';
  return {reason, actualSessionRunRejected: true, ortError: observation.error, injectedInputShape: [1,3,223,224],
    createdTensors: ledger.tensorsCreated-created, disposedTensors: ledger.tensorsDisposed-disposed,
    ...captureCheck(sample.captureId, legacy, {captureId: sample.captureId, status: 'failed', reason})};
}

export async function executeProbe(manifest, progress = () => {}) {
  const started = clock(), ledger = resources(), sessions = [], rows = [], faultChecks = [];
  let ortImportMs = 0, environment, aRecovery, error, gpuSupport, gpuDevice = null, deviceInfo = null;
  const gpuError = event => ledger.gpuUncapturedErrors.push(String(event.error?.message ?? event.error ?? event));
  try {
    environment = {userAgent: navigator.userAgent, hardwareConcurrency: navigator.hardwareConcurrency,
      crossOriginIsolated: self.crossOriginIsolated, isSecureContext: self.isSecureContext,
      ortVersions: null, wasmThreads: null, wasmProxy: null};
    const support = await detectProvider(manifest.provider, navigator); gpuSupport = support.report;
    if (gpuSupport.status === 'not-supported') return {status: 'skipped', skipReason: 'not-supported',
      token: manifest.token, source: manifest.source, requestedProvider: manifest.provider, provider: null,
      gpuSupport, deviceInfo: null, environment, rows, sessions, faultChecks, resources: ledger,
      modelHashes: {}, ortImportMs: 0, totalMs: clock()-started, warmups: 0, operationalReady: false, parityPassed: false};
    check(gpuSupport.status !== 'failed', `WebGPU support request failed: ${gpuSupport.error}`);
    if (manifest.provider === 'webgpu') {
      gpuDevice = await support.adapter.requestDevice({label: 'focus-observation-isolated-probe'});
      ledger.gpuDevicesCreated++;
      gpuDevice.addEventListener('uncapturederror', gpuError);
      deviceInfo = {label: gpuDevice.label, features: Array.from(gpuDevice.features).sort(), limits: numericLimits(gpuDevice.limits),
        requiredFeatures: [], requiredLimits: {}, owner: 'this-probe', inferenceDevicePassedExplicitly: true};
    }
    const importStart = clock(), ort = await import('/ort/ort.webgpu.bundle.min.mjs');
    ortImportMs = clock()-importStart;
    ort.env.wasm.numThreads = 1; ort.env.wasm.proxy = false; ort.env.wasm.wasmPaths = '/ort/';
    if (manifest.provider === 'webgpu') ort.env.webgpu.adapter = support.adapter;
    environment = {...environment, ortVersions: {...ort.env.versions}, wasmThreads: ort.env.wasm.numThreads, wasmProxy: ort.env.wasm.proxy};
    const backend = {provider: manifest.provider, device: gpuDevice};
    await withSession(ort, manifest.models.a, 'a', ledger, sessions, async session => {
      for (const sample of manifest.samples) {
        const {public: actual} = await imageInference(ort, session, sample, 68, ledger);
        const predictions = Object.freeze(variants(actual.logits, manifest.legacyConfig)['v15-spatial-repair']);
        const capture = Object.freeze({captureId: sample.captureId, modelVersion: manifest.models.a.sha256,
          observations: predictions, logits: Object.freeze([...actual.logits])});
        rows.push({sampleId: sample.sampleId, sha256: sample.sha256, captureId: sample.captureId, a: {...actual, predictions, capture}});
        progress(`A ${rows.length}/${manifest.samples.length}`);
      }
    }, verified, backend);
    await withSession(ort, manifest.models.b, 'b', ledger, sessions, async session => {
      for (const [index, sample] of manifest.samples.entries()) {
        const {prepared, public: actual} = await imageInference(ort, session, sample, 3, ledger, manifest.bPreprocessing);
        const newer = {captureId: sample.captureId, modelVersion: manifest.models.b.sha256, status: 'ok',
          logits: actual.logits, postprocessing: manifest.postprocessing.b};
        rows[index].b = {...actual, postprocessing: postprocess(actual.logits, manifest.postprocessing.b),
          ...captureCheck(sample.captureId, rows[index].a.capture, newer)};
        if (index === 0) {
          faultChecks.push(await injectOrtFailure(ort, session, prepared, sample, rows[index].a.capture, ledger));
          const newerCaptureId = `${sample.captureId}:stale`;
          faultChecks.push({reason: 'capture_identity_mismatch', newerCaptureId,
            ...captureCheck(sample.captureId, rows[index].a.capture, {...newer, captureId: newerCaptureId})});
        }
        progress(`B ${index+1}/${manifest.samples.length}`);
      }
    }, verified, backend);
    // Re-open only A after the failing B session has been released. Maximum
    // live sessions remains one, including this explicit recovery inference.
    await withSession(ort, manifest.models.a, 'a-recovery', ledger, sessions, async session => {
      const sample = manifest.samples[0], {public: actual} = await imageInference(ort, session, sample, 68, ledger);
      aRecovery = {...actual, sampleId: sample.sampleId, sha256: sample.sha256, captureId: sample.captureId,
        predictions: variants(actual.logits, manifest.legacyConfig)['v15-spatial-repair'],
        trigger: 'after_b_ort_input_error', replayedSameImage: true};
    }, verified, backend);
    await withSession(ort, manifest.models.fusion, 'fusion', ledger, sessions, async session => {
      for (const row of rows) {
        const input = fusionInput(row.a.predictions, row.b.logits);
        const actual = await runTensors(ort, session, [{name: 'features', data: input, dims: [1,18]}], 3, ledger);
        const newer = {captureId: row.captureId, modelVersion: manifest.models.fusion.sha256, status: 'ok',
          logits: actual.logits, postprocessing: manifest.postprocessing.fusion};
        row.fusion = {...actual, input: Array.from(input), postprocessing: postprocess(actual.logits, manifest.postprocessing.fusion),
          ...captureCheck(row.captureId, row.a.capture, newer)};
      }
    }, verified, backend);
    check(ledger.cleanupErrors.length === 0 && ledger.liveSessions === 0 && ledger.sessionsCreated === ledger.sessionsReleased
      && ledger.tensorsCreated === ledger.tensorsDisposed && ledger.bitmapsOpened === ledger.bitmapsClosed, 'Owned worker resources remain live');
  } catch (failure) { error = String(failure.stack ?? failure); }
  finally {
    if (gpuDevice) {
      try { await destroyOwnedGpuDevice(gpuDevice, ledger); }
      catch (failure) { error ??= String(failure.stack ?? failure); }
      gpuDevice.removeEventListener('uncapturederror', gpuError);
    }
    if (ledger.gpuUncapturedErrors.length) error ??= `Uncaptured GPU errors: ${ledger.gpuUncapturedErrors.join('; ')}`;
  }
  // Every withSession/withBitmap/runTensors has completed cleanup before this
  // return and before the worker can post its result to the owning page.
  return {status: error ? 'failed' : 'completed', ...(error ? {error} : {}), token: manifest.token, source: manifest.source,
    requestedProvider: manifest.provider, provider: sessions.find(s => s.created)?.actualProvider ?? null,
    modelHashes: Object.fromEntries(Object.entries(manifest.models).filter(([, model]) => sessions.some(s => s.modelVerified && s.modelSha256 === model.sha256))
      .map(([name, model]) => [name, model.sha256])),
    rows, faultChecks, aRecovery, resources: ledger, sessions, environment, gpuSupport, deviceInfo, ortImportMs, totalMs: clock()-started,
    warmups: 0, operationalReady: false};
}

async function launchPage() {
  const status = document.getElementById('status');
  const visibleAtStart = document.visibilityState;
  let worker, manifest, submitted = false;
  const submit = async result => {
    if (submitted) return; submitted = true;
    worker?.terminate();
    const response = await fetch('/result', {method: 'POST', headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({...result, transport: {workerTerminated: !!worker, visibleAtStart}})});
    status.textContent = response.ok ? result.status === 'skipped' ? 'WebGPU 미지원: 모델을 실행하지 않았습니다. 미실행 근거를 기록했습니다.'
      : '검증 결과 전달 완료. 자원 해제 근거를 기록했습니다.' : `검증 실패: ${await response.text()}`;
  };
  try {
    const response = await fetch('/manifest.json'); check(response.ok, 'Probe manifest unavailable'); manifest = await response.json();
    status.textContent = `${manifest.provider}: 지원 여부와 실행 환경을 확인합니다.`;
    worker = new Worker(new URL(import.meta.url), {type: 'module', name: 'focus-observation-isolated-probe'});
    worker.onmessage = ({data}) => {
      if (data.kind === 'progress') status.textContent = data.message;
      else if (data.kind === 'result') submit(data.result).catch(error => { status.textContent = String(error); });
    };
    worker.onerror = event => { submit({status: 'failed', token: manifest.token, source: manifest.source,
      error: event.message, operationalReady: false}).catch(error => { status.textContent = String(error); }); };
    worker.postMessage({kind: 'run', manifest});
  } catch (error) {
    worker?.terminate(); status.textContent = String(error);
    if (manifest) await submit({status: 'failed', token: manifest.token, source: manifest.source, error: String(error), operationalReady: false});
  }
}

if (typeof window !== 'undefined' && typeof document !== 'undefined') launchPage();
else if (typeof WorkerGlobalScope !== 'undefined' && self instanceof WorkerGlobalScope) {
  let started = false;
  self.onmessage = async ({data}) => {
    if (started || data.kind !== 'run') return; started = true;
    const result = await executeProbe(data.manifest, message => self.postMessage({kind: 'progress', message}));
    self.postMessage({kind: 'result', result});
  };
}
