// Fixture tests only: no Chrome, HTTP listener, real model, or training process.
import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync, mkdirSync, realpathSync, rmSync, symlinkSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {resolve} from 'node:path';
import {bindNativeRows, bPreprocessing, compareNumbers, legacyConfig, newOutput, parseArgs, sourceAfter, validateResult, validateSkipped} from './browser_probe.mjs';
import {captureCheck, detectProvider, destroyOwnedGpuDevice, resources, runTensors, sessionConfiguration, withBitmap, withSession} from './browser_probe_worker.mjs';
import {A_AXES, CLASS_ORDER, fusionInput, postprocess} from './runtime.mjs';

const correction = {classOrder: [...CLASS_ORDER], calibrationMode: 'identity', calibration: {method: 'identity'},
  threshold: .5, appliedInsideOnnx: false};
const copy = value => structuredClone(value);

function fixture() {
  const models = Object.fromEntries(['a', 'b', 'fusion'].map((name, i) => [name, {sha256: String(i+1).repeat(64)}]));
  const sample = {sampleId: 'fixture-image', sha256: 'f'.repeat(64), captureId: 'own-token:0'};
  const predictions = Object.fromEntries(A_AXES.map((axis, i) => [axis, CLASS_ORDER[i%3]]));
  const aLogits = Array.from({length: 68}, (_, i) => i/10), bLogits = [0, 2, -1], fusionLogits = [1, 0, 3];
  const nativeB = postprocess(bLogits, correction), nativeFusion = postprocess(fusionLogits, correction);
  const nativeValue = value => ({probabilities: value.probabilities, label: value.studyVisualSupport, q: value.studyGivenKnown});
  const imageFields = {fullInputSha256: '1'.repeat(64), roiInputSha256: '2'.repeat(64), fetchMs: 0, decodeMs: 1, preprocessMs: 2, inferenceMs: 3};
  const legacy = {captureId: sample.captureId, modelVersion: models.a.sha256, observations: predictions, logits: aLogits};
  const combined = (name, logits) => captureCheck(sample.captureId, legacy, {captureId: sample.captureId,
    modelVersion: models[name].sha256, status: 'ok', logits, postprocessing: correction});
  const row = {...sample, a: {...imageFields, logits: aLogits, predictions, capture: legacy},
    b: {...imageFields, logits: bLogits, postprocessing: nativeB, ...combined('b', bLogits)},
    fusion: {inferenceMs: 1, logits: fusionLogits, input: Array.from(fusionInput(predictions, bLogits)),
      postprocessing: nativeFusion, ...combined('fusion', fusionLogits)}};
  const reference = {rows: [{...sample, ...imageFields, aNativeDecisions: predictions,
    comparisons: {'a-unchanged': {nativeLogits: aLogits}, b: {nativeLogits: bLogits}, 'fusion-linked': {nativeLogits: fusionLogits}}}]};
  const manifest = {token: 'own-token', source: {'fixture-source': 'fixture-digest'}, models, samples: [sample], runtimeVersion: 'fixture-runtime', provider: 'wasm'};
  const native = new Map([[sample.sampleId, {b: nativeValue(nativeB), fusion: nativeValue(nativeFusion), bRaw: nativeValue(nativeB)}]]);
  const failureReason = 'forced_new_classifier_failure', mismatchReason = 'capture_identity_mismatch';
  const faultChecks = [{reason: failureReason, actualSessionRunRejected: true, ortError: 'fixture ORT shape rejection',
    injectedInputShape: [1,3,223,224], createdTensors: 2, disposedTensors: 2,
    ...captureCheck(sample.captureId, legacy, {captureId: sample.captureId, status: 'failed', reason: failureReason})},
  {reason: mismatchReason, newerCaptureId: 'older-capture',
    ...captureCheck(sample.captureId, legacy, {captureId: 'older-capture', status: 'ok', logits: bLogits,
      modelVersion: models.b.sha256, postprocessing: correction})}];
  const data = {status: 'completed', token: manifest.token, source: manifest.source, provider: 'wasm', requestedProvider: 'wasm', operationalReady: false,
    gpuSupport: {status: 'not-requested', requestAdapterAttempted: false}, deviceInfo: null,
    environment: {wasmThreads: 1, wasmProxy: false, userAgent: 'fixture HeadlessChrome', ortVersions: {web: 'fixture-runtime'}},
    transport: {workerTerminated: true}, totalMs: 20, ortImportMs: 1, warmups: 0,
    modelHashes: Object.fromEntries(Object.entries(models).map(([k, v]) => [k, v.sha256])), rows: [row], faultChecks,
    aRecovery: {...imageFields, ...sample, logits: aLogits, predictions, trigger: 'after_b_ort_input_error', replayedSameImage: true},
    resources: {...resources(), tensorsCreated: 13, tensorsDisposed: 13, bitmapsOpened: 3, bitmapsClosed: 3,
      sessionsCreated: 4, sessionsReleased: 4, maxLiveSessions: 1, sessionRunsAttempted: 5, sessionRunsRejected: 1},
    sessions: ['a', 'b', 'a-recovery', 'fusion'].map(name => ({name, created: true, released: true, fetchMs: 1, createMs: 2, releaseMs: 1,
      requestedProvider: 'wasm', actualProvider: 'wasm', executionProviders: ['wasm'], cpuFallbackDisabled: false, explicitGpuDevice: false}))};
  return {data, plan: {manifest, reference, native}};
}

test('native/browser validator requires real rows, exact input binding and all cleanup before success', () => {
  const {data, plan} = fixture();
  const report = validateResult(data, plan);
  assert.equal(report.rows, 1); assert.equal(report.fullInputHashesCompared, 2);
  assert.equal(report.aRecovery.versusNative.passed, true);
  const corruptions = [
    d => { d.rows = []; },
    d => { d.rows[0].b.fullInputSha256 = '3'.repeat(64); },
    d => { d.rows[0].captureId = 'different-capture'; },
    d => { d.rows[0].a.predictions.person_visible = 'unknown'; },
    d => { d.resources.tensorsDisposed--; },
    d => { d.sessions[1].released = false; },
    d => { d.transport.workerTerminated = false; },
    d => { d.environment.wasmThreads = 4; },
    d => { d.modelHashes.b = 'changed'; },
    d => { d.source = {}; },
    d => { d.rows[0].b.logits[1] = NaN; },
    d => { d.rows[0].b.postprocessing.probabilities[0] += .0001; },
    d => { d.rows[0].fusion.postprocessing.studyGivenKnown = 0; },
    d => { d.rows[0].b.combined.legacy.modelVersion = 'overwritten'; },
    d => { d.faultChecks[0].actualSessionRunRejected = false; },
    d => { d.faultChecks[0].disposedTensors = 0; },
    d => { d.aRecovery.logits[0] += 1; },
    d => { d.aRecovery = null; },
  ];
  for (const corrupt of corruptions) { const changed = copy(data); corrupt(changed); assert.throws(() => validateResult(changed, plan)); }
});

test('numeric parity measures actual reference-relative errors and rejects missing/NaN data', () => {
  const equalBoundary = compareNumbers([.001, 100.101], [0, 100]);
  assert.equal(equalBoundary.passed, true);
  assert.equal(equalBoundary.comparedElements, 2);
  assert.ok(equalBoundary.maxAbsoluteError > .1);
  const failed = compareNumbers([.0011, 100], [0, 100]);
  assert.equal(failed.passed, false); assert.equal(failed.mismatchedElements, 1);
  assert.throws(() => compareNumbers([NaN], [1]));
  assert.throws(() => compareNumbers([], []));
  assert.throws(() => compareNumbers([1, 2], [1]));
});

test('TinyCLIP uses separately pinned normalization and separate B tensor hashes', () => {
  assert.equal(bPreprocessing({}), undefined);
  const profile = {size:224, paddingValue:114, resize:'letterbox', interpolation:'bilinear',
    mean:[0.48145466,0.4578275,0.40821073], std:[0.26862954,0.26130258,0.27577711], views:[{kind:'full'}]};
  assert.deepEqual(bPreprocessing({bEncoderKind:'tinyclip-full-roi-v1', bInputProfile:profile}), profile);
  for (const bad of [null, {...profile, mean:[.485,.456,.406]}, {...profile, size:112}]) {
    assert.throws(() => bPreprocessing({bEncoderKind:'tinyclip-full-roi-v1', bInputProfile:bad}));
  }
  const {data,plan} = fixture();plan.manifest.bPreprocessing = profile;
  plan.reference.rows[0].bInputHashes = {fullInputSha256:'b'.repeat(64), roiInputSha256:'c'.repeat(64)};
  Object.assign(data.rows[0].b, plan.reference.rows[0].bInputHashes);
  assert.equal(validateResult(data,plan).passed,true);
  data.rows[0].a.fullInputSha256 = 'b'.repeat(64);
  assert.throws(() => validateResult(data,plan),/checksum/);
});

test('disposes input and returned output tensors even when output validation fails', async () => {
  const events = [];
  class Tensor {
    constructor(type, data, dims) { this.type = type; this.data = data; this.dims = dims; }
    async dispose() { events.push('disposed'); }
  }
  const descriptors = [{name: 'images', data: new Float32Array(2), dims: [1,2]}];
  const ledger = resources();
  const session = {run: async () => ({logits: new Tensor('float32', new Float32Array([1, NaN, 3]), [1,3])})};
  await assert.rejects(runTensors({Tensor}, session, descriptors, 3, ledger), /Nonfinite/);
  assert.equal(ledger.tensorsCreated, 2); assert.equal(ledger.tensorsDisposed, 2);
  assert.equal(events.length, 2); assert.equal(ledger.sessionRunsRejected, 0);
});

test('records actual session.run rejection separately from constructor or output failures', async () => {
  const ledger = resources(), observation = {};
  class Tensor { async dispose() {} }
  await assert.rejects(runTensors({Tensor}, {run: async () => { throw new Error('ORT input shape error'); }},
    [{name: 'images', data: new Float32Array(2), dims: [1,2]}], 3, ledger, observation), /ORT input/);
  assert.equal(observation.attempted, true); assert.equal(observation.rejected, true);
  assert.equal(ledger.sessionRunsAttempted, 1); assert.equal(ledger.sessionRunsRejected, 1);
  assert.equal(ledger.tensorsCreated, ledger.tensorsDisposed);
  const beforeRun = {};
  class BadTensor { constructor() { throw new Error('constructor failed'); } }
  await assert.rejects(runTensors({Tensor: BadTensor}, {}, [{name: 'images'}], 3, resources(), beforeRun));
  assert.equal(beforeRun.attempted, undefined); assert.equal(beforeRun.rejected, undefined);
});

test('one disposal failure does not prevent releasing other owned tensors', async () => {
  let disposed = 0;
  class Tensor {
    constructor() { this.type = 'float32'; this.data = new Float32Array([1, 2, 3]); this.dims = [1,3]; }
    async dispose() { disposed++; if (disposed === 1) throw new Error('dispose error'); }
  }
  const ledger = resources(), session = {run: async () => ({logits: new Tensor()})};
  await assert.rejects(runTensors({Tensor}, session, [{name: 'features'}], 3, ledger), /dispose error/);
  assert.equal(disposed, 2); assert.equal(ledger.tensorsDisposed, 1); assert.equal(ledger.cleanupErrors.length, 1);
});

test('bitmap close finishes even when raster processing fails', async () => {
  const ledger = resources(); let closed = false;
  await assert.rejects(withBitmap({close() { closed = true; }}, ledger, async () => { throw new Error('bad raster'); }), /bad raster/);
  assert.equal(closed, true); assert.equal(ledger.bitmapsOpened, ledger.bitmapsClosed);
});

test('session release is awaited before returning or propagating inference failure', async () => {
  const events = [], ledger = resources(), sessions = [];
  const session = {inputNames: ['images', 'details'], outputNames: ['logits'],
    async release() { await Promise.resolve(); events.push('released'); }};
  const ort = {InferenceSession: {async create(_bytes, config) {
    assert.deepEqual(config.executionProviders, ['wasm']); events.push('created'); return session;
  }}};
  await assert.rejects(withSession(ort, {}, 'b', ledger, sessions, async () => {
    events.push('operation'); throw new Error('inference failed');
  }, async () => new ArrayBuffer(1)), /inference failed/);
  assert.deepEqual(events, ['created', 'operation', 'released']);
  assert.equal(ledger.liveSessions, 0); assert.equal(ledger.maxLiveSessions, 1);
  assert.equal(sessions[0].released, true);
});

test('failed release leaves explicit unclosed evidence instead of fabricated completion', async () => {
  const ledger = resources(), sessions = [];
  const ort = {InferenceSession: {create: async () => ({inputNames: ['features'], outputNames: ['logits'],
    release: async () => { throw new Error('release failed'); }})}};
  await assert.rejects(withSession(ort, {}, 'fusion', ledger, sessions, async () => 1, async () => new ArrayBuffer(1)), /release failed/);
  assert.equal(sessions[0].released, false); assert.equal(ledger.liveSessions, 1);
  assert.equal(ledger.sessionsReleased, 0); assert.equal(ledger.cleanupErrors.length, 1);
});

test('native metadata binding rejects missing, duplicate, foreign image and malformed probabilities', () => {
  const exported = {variants: {b: {postprocessing: {calibrationMode: 'factorized'}}, 'a+b': {postprocessing: {calibrationMode: 'factorized'}}}};
  const sample = {sampleId: 'one', path: '/fixture.png'};
  const rows = ['b/factorized', 'a+b/factorized', 'b/identity'].map(variant => ({...sample, variant, probabilities: [.1,.8,.1], prediction: 'yes', q: 8/9}));
  assert.equal(bindNativeRows(rows, [sample], exported).get('one').b.label, 'yes');
  assert.throws(() => bindNativeRows(rows.slice(1), [sample], exported), /Missing/);
  assert.throws(() => bindNativeRows([...rows, rows[0]], [sample], exported), /duplicate/);
  assert.throws(() => bindNativeRows([{...rows[0], path: '/other.png'}, ...rows.slice(1)], [sample], exported), /identity/);
  assert.throws(() => bindNativeRows([{...rows[0], probabilities: [1,1,1]}, ...rows.slice(1)], [sample], exported), /probabilities/);
});

test('legacy projection preserves policy nesting and deliberately ignores unrelated training metadata', () => {
  const p = {9: {gateThresholds: {person_visible: .3}}, 10: {behaviorAlpha: {desk_resting: .25}, reader: {low: 0, high: .5, ignored: 'training'}, gateThresholds: {}},
    11: {behavior: {reading_or_writing: {alpha: .2}, desk_resting: {alpha: .4}}, gate: {}},
    12: {desk: {alpha: .6}, gate: {}}, 13: {gate: {}}, 14: {gate: {}},
    15: {phone: {mode: 'and', threshold: .7, checkpoint: 'not-a-policy'}, reading: {alpha: .8}}};
  const config = legacyConfig(p);
  assert.equal(config.readingBaseAlpha, .2); assert.deepEqual(config.phone, {mode: 'and', threshold: .7});
  assert.equal(config.prior.prior.prior.desk.alpha, .6);
  assert.deepEqual(config.prior.prior.prior.prior.v10.reader, {low: 0, high: .5});
});

test('new evidence path resolves symlinks and refuses existing outputs or original model trees', () => {
  const temporary = mkdtempSync(resolve(tmpdir(), 'focus-browser-fixture-'));
  try {
    const root = resolve(temporary, 'browser'), other = resolve(temporary, 'legacy'); mkdirSync(root); mkdirSync(other);
    symlinkSync(other, resolve(root, 'escape'));
    assert.equal(newOutput(resolve(root, 'new'), root), resolve(realpathSync(root), 'new'));
    assert.throws(() => newOutput(resolve(root, 'escape/new'), root));
    assert.throws(() => newOutput(root, root));
    assert.throws(() => newOutput(resolve(other, 'model.onnx'), root));
    mkdirSync(resolve(root, 'existing')); assert.throws(() => newOutput(resolve(root, 'existing'), root));
  } finally { rmSync(temporary, {recursive: true}); }
});

test('source mutation and missing files cannot be reported unchanged', () => {
  const temporary = mkdtempSync(resolve(tmpdir(), 'focus-source-fixture-'));
  try {
    const path = resolve(temporary, 'source'); writeFileSync(path, 'different bytes');
    const result = sourceAfter({[path]: 'old-digest', [resolve(temporary, 'missing')]: 'missing-digest'});
    assert.equal(result.unchanged, false); assert.equal(result.changed.length, 2);
    assert.equal(result.source[resolve(temporary, 'missing')], null);
  } finally { rmSync(temporary, {recursive: true}); }
});

test('CLI requires explicit source artifacts and rejects duplicate options and relaxed resource arguments', () => {
  const args = ['--export-manifest', 'export.json', '--parity', 'parity.json', '--native-evaluation', 'native', '--out', 'new'];
  const actual = parseArgs(args); assert.equal(actual.timeoutMs, 120000);
  assert.equal(actual.provider, 'wasm');
  assert.equal(parseArgs([...args, '--provider', 'webgpu']).provider, 'webgpu');
  assert.throws(() => parseArgs([...args, '--provider', 'webgl']));
  assert.throws(() => parseArgs([...args, '--out', 'overwrite']));
  assert.throws(() => parseArgs([...args, '--threads', '4']));
  assert.throws(() => parseArgs([...args, '--timeout-ms', 'Infinity']));
  assert.throws(() => parseArgs(args.slice(0, -2)));
});

test('WebGPU detection distinguishes missing APIs, null adapter, rejected request, and actual support', async () => {
  const poison = {get gpu() { throw new Error('WASM must not probe WebGPU'); }};
  assert.equal((await detectProvider('wasm', poison)).report.status, 'not-requested');
  assert.equal((await detectProvider('webgpu', {})).report.reason, 'navigator_gpu_missing');
  assert.equal((await detectProvider('webgpu', {gpu: {}})).report.reason, 'request_adapter_unavailable');
  let calls = 0;
  const absent = await detectProvider('webgpu', {gpu: {requestAdapter: async options => {
    calls++; assert.deepEqual(options, {forceFallbackAdapter: false}); return null;
  }}});
  assert.equal(calls, 1); assert.equal(absent.report.reason, 'request_adapter_returned_null');
  assert.equal(absent.report.requestAdapterAttempted, true); assert.equal(absent.report.adapterReturned, false);
  const rejected = await detectProvider('webgpu', {gpu: {requestAdapter: async () => { throw new Error('request error'); }}});
  assert.equal(rejected.report.status, 'failed'); assert.match(rejected.report.error, /request error/);
  const adapter = {info: {vendor: 'fixture vendor', architecture: 'fixture'}, features: new Set(['shader-f16']),
    limits: {maxBufferSize: 1024}, isFallbackAdapter: true};
  const present = await detectProvider('webgpu', {gpu: {requestAdapter: async () => adapter}});
  assert.equal(present.adapter, adapter); assert.equal(present.report.status, 'supported');
  assert.deepEqual(present.report.features, ['shader-f16']); assert.equal(present.report.isFallbackAdapter, true);
  assert.equal(present.report.limits.maxBufferSize, 1024);
});

test('WebGPU session options select only the owned GPU device and disable CPU EP fallback', async () => {
  const device = {fixture: true}, options = sessionConfiguration('webgpu', device);
  assert.equal(options.executionProviders.length, 1);
  assert.equal(options.executionProviders[0].name, 'webgpu'); assert.equal(options.executionProviders[0].device, device);
  assert.equal(options.extra.session.disable_cpu_ep_fallback, '1');
  assert.throws(() => sessionConfiguration('webgpu'));
  assert.throws(() => sessionConfiguration('wasm', device));
  assert.throws(() => sessionConfiguration('automatic'));
  const sessions = [], ledger = resources(); let creates = 0;
  const ort = {InferenceSession: {create: async (_bytes, actual) => {
    creates++; assert.equal(actual.executionProviders[0].device, device);
    assert.equal(actual.extra.session.disable_cpu_ep_fallback, '1');
    return {inputNames: ['features'], outputNames: ['logits'], release: async () => {}};
  }}};
  await withSession(ort, {}, 'fusion', ledger, sessions, async () => 1, async () => new ArrayBuffer(1), {provider: 'webgpu', device});
  assert.equal(creates, 1); assert.equal(sessions[0].actualProvider, 'webgpu');
  assert.equal(sessions[0].explicitGpuDevice, true); assert.equal(sessions[0].cpuFallbackDisabled, true);
});

test('WebGPU session failure is not retried with WASM or reported as unsupported', async () => {
  const calls = [], sessions = [], ledger = resources();
  const ort = {InferenceSession: {create: async (_bytes, options) => {
    calls.push(options.executionProviders.map(p => p.name ?? p)); throw new Error('unsupported GPU graph operator');
  }}};
  await assert.rejects(withSession(ort, {}, 'b', ledger, sessions, async () => 1, async () => new ArrayBuffer(1),
    {provider: 'webgpu', device: {fixture: true}}), /unsupported GPU graph/);
  assert.deepEqual(calls, [['webgpu']]); assert.equal(sessions[0].actualProvider, null);
  assert.equal(ledger.sessionsCreated, 0);
});

test('owned GPU queue drains before destroy and loss confirmation; queue errors still destroy the device', async () => {
  const events = [], ledger = resources(); ledger.gpuDevicesCreated = 1;
  let lost;
  const device = {queue: {onSubmittedWorkDone: async () => { events.push('queue-drained'); }},
    lost: new Promise(resolve => { lost = resolve; }), destroy() { events.push('destroy'); lost({reason: 'destroyed', message: ''}); }};
  await destroyOwnedGpuDevice(device, ledger);
  assert.deepEqual(events, ['queue-drained', 'destroy']);
  assert.equal(ledger.gpuDevicesDestroyed, 1); assert.equal(ledger.gpuQueueDrained, true);
  assert.equal(ledger.gpuDeviceLoss.reason, 'destroyed');
  let destroyed = false;
  const failed = {queue: {onSubmittedWorkDone: async () => { throw new Error('device lost during work'); }},
    lost: Promise.resolve({reason: 'unknown', message: 'lost'}), destroy() { destroyed = true; }};
  const failures = resources();
  await assert.rejects(destroyOwnedGpuDevice(failed, failures), /device lost during work/);
  assert.equal(destroyed, true); assert.equal(failures.gpuDevicesDestroyed, 1);
  assert.equal(failures.gpuQueueDrained, false); assert.equal(failures.cleanupErrors.length, 2);
});

test('unsupported WebGPU returns explicit non-execution evidence and cannot pass the parity validator', async () => {
  const {data, plan} = fixture(); plan.manifest.provider = 'webgpu';
  Object.assign(data, {status: 'skipped', skipReason: 'not-supported', requestedProvider: 'webgpu', provider: null,
    parityPassed: false, gpuSupport: (await detectProvider('webgpu', {})).report,
    modelHashes: {}, rows: [], sessions: [], faultChecks: [], resources: resources(), ortImportMs: 0});
  data.environment.ortVersions = null; delete data.aRecovery;
  const result = validateSkipped(data, plan);
  assert.equal(result.passed, false); assert.equal(result.executed, false); assert.equal(result.rows, 0);
  assert.throws(() => validateResult(data, plan));
  for (const mutate of [d => { d.resources.gpuDevicesCreated = 1; }, d => { d.parityPassed = true; },
    d => { d.gpuSupport.status = 'failed'; }, d => { d.gpuSupport.reason = 'request_adapter_rejected'; },
    d => { d.provider = 'wasm'; }, d => { d.rows = [{fake: 'execution'}]; }]) {
    const invalid = copy(data); mutate(invalid); assert.throws(() => validateSkipped(invalid, plan));
  }
});

test('completed WebGPU requires matching session providers and complete device cleanup', () => {
  const {data, plan} = fixture(); plan.manifest.provider = 'webgpu'; data.provider = data.requestedProvider = 'webgpu';
  data.gpuSupport = {status: 'supported', navigatorGpu: true, requestAdapterAttempted: true, adapterReturned: true, features: [], limits: {maxBufferSize: 1024}};
  data.deviceInfo = {owner: 'this-probe', inferenceDevicePassedExplicitly: true};
  Object.assign(data.resources, {gpuDevicesCreated: 1, gpuDevicesDestroyed: 1, gpuQueueDrained: true, gpuDeviceLoss: {reason: 'destroyed'}});
  for (const session of data.sessions) Object.assign(session, {requestedProvider: 'webgpu', actualProvider: 'webgpu',
    executionProviders: ['webgpu'], cpuFallbackDisabled: true, explicitGpuDevice: true});
  assert.equal(validateResult(data, plan).provider, 'webgpu');
  for (const mutate of [d => { d.sessions[1].executionProviders.push('wasm'); }, d => { d.sessions[0].actualProvider = 'wasm'; },
    d => { d.sessions[0].cpuFallbackDisabled = false; }, d => { d.resources.gpuDevicesDestroyed = 0; },
    d => { d.resources.gpuDeviceLoss.reason = 'unknown'; }, d => { d.resources.gpuUncapturedErrors.push('uncaptured error'); }]) {
    const invalid = copy(data); mutate(invalid); assert.throws(() => validateResult(invalid, plan));
  }
});
