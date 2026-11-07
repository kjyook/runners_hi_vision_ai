// Isolated browser parity experiment. Importing this module does not start a server.
import {createServer} from 'node:http';
import {spawn} from 'node:child_process';
import {createHash, randomUUID} from 'node:crypto';
import {existsSync, readFileSync, readdirSync, realpathSync, mkdirSync, writeFileSync, linkSync, unlinkSync} from 'node:fs';
import {dirname, resolve, relative, isAbsolute, extname} from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {isDeepStrictEqual} from 'node:util';
import {A_AXES, CLASS_ORDER} from './runtime.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '../..');
const BASE = resolve(ROOT, '.local/focus-observation-v1');
export const ATOL = .001, RTOL = .001;
const read = path => JSON.parse(readFileSync(path, 'utf8'));
const hash = path => createHash('sha256').update(readFileSync(path)).digest('hex');
const repoPath = path => resolve(ROOT, path);
const write = (path, value) => writeFileSync(path, JSON.stringify(value, null, 2), {flag: 'wx'});
function requireValue(condition, message) { if (!condition) throw new Error(message); }
function finite(values, size) { return Array.isArray(values) && values.length === size && values.every(Number.isFinite); }
function timing(value) { return Number.isFinite(value) && value >= 0; }

export function bPreprocessing(contract) {
  if (!Object.hasOwn(contract, 'bInputProfile')) return undefined; // Historical A-feature B.
  const profile = contract.bInputProfile;
  const expected = {size: 224, paddingValue: 114, resize: 'letterbox', interpolation: 'bilinear',
    mean: [0.48145466, 0.4578275, 0.40821073], std: [0.26862954, 0.26130258, 0.27577711], views: [{kind: 'full'}]};
  requireValue(contract.bEncoderKind === 'tinyclip-full-roi-v1' && isDeepStrictEqual(profile, expected),
    'Unsupported B image preprocessing contract');
  return structuredClone(profile);
}

// Same configuration projection as the read-only v15/web/serve.py.
export function legacyConfig(p) {
  const gate = (value, fields) => Object.fromEntries(Object.entries(value).map(([axis, rule]) =>
    [axis, Object.fromEntries(fields.map(field => [field, rule[field]]))]));
  const v11 = {behavior: gate(p[11].behavior, ['alpha']), gate: gate(p[11].gate, ['mode', 'threshold']),
    v10: {behaviorAlpha: p[10].behaviorAlpha, reader: {low: p[10].reader.low, high: p[10].reader.high}, gateThresholds: p[10].gateThresholds},
    v9GateThresholds: p[9].gateThresholds};
  const v12 = {desk: {alpha: p[12].desk.alpha}, gate: gate(p[12].gate, ['mode', 'threshold']), prior: v11};
  const v13 = {gate: gate(p[13].gate, ['candidate', 'mode', 'threshold']), prior: v12};
  const v14 = {gate: gate(p[14].gate, ['candidate', 'mode', 'threshold']), prior: v13};
  return {phone: {mode: p[15].phone.mode, threshold: p[15].phone.threshold}, reading: {alpha: p[15].reading.alpha},
    readingBaseAlpha: p[11].behavior.reading_or_writing.alpha, prior: v14};
}

export function compareNumbers(actual, reference) {
  requireValue(Array.isArray(reference) && reference.length > 0 && finite(reference, reference.length)
    && finite(actual, reference.length), 'Invalid numeric output shape or nonfinite value');
  const errors = actual.map((value, i) => Math.abs(value-reference[i]));
  const ratios = errors.map((error, i) => error/(ATOL+RTOL*Math.abs(reference[i])));
  return {passed: ratios.every(v => v <= 1), comparedElements: errors.length,
    mismatchedElements: ratios.filter(v => v > 1).length, maxAbsoluteError: Math.max(...errors),
    maxToleranceRatio: Math.max(...ratios), atol: ATOL, rtol: RTOL};
}

function canonicalFuture(path) {
  if (existsSync(path)) return realpathSync(path);
  const parent = dirname(path);
  requireValue(parent !== path, 'Cannot canonicalize output path');
  return resolve(canonicalFuture(parent), relative(parent, path));
}

export function newOutput(path, root = resolve(BASE, 'browser')) {
  const canonical = canonicalFuture(resolve(path)), allowed = canonicalFuture(resolve(root));
  const rel = relative(allowed, canonical);
  requireValue(rel && !rel.startsWith('..') && !isAbsolute(rel), 'Output must be a new child of .local/focus-observation-v1/browser/');
  requireValue(!existsSync(canonical), 'Refusing to overwrite browser evidence');
  return canonical;
}

export function bindNativeRows(rows, samples, exported) {
  const result = new Map();
  for (const sample of samples) {
    const methods = {};
    for (const [name, tag] of [['b', `b/${exported.variants.b.postprocessing.calibrationMode}`],
      ['fusion', `a+b/${exported.variants['a+b'].postprocessing.calibrationMode}`], ['bRaw', 'b/identity']]) {
      const candidates = rows.filter(row => row.sampleId === sample.sampleId && row.variant === tag);
      requireValue(candidates.length === 1, `Missing or duplicate native prediction: ${sample.sampleId}/${tag}`);
      const row = candidates[0];
      requireValue(repoPath(row.path) === repoPath(sample.path), 'Native prediction image identity mismatch');
      requireValue(finite(row.probabilities, 3) && row.probabilities.every(v => v >= 0 && v <= 1)
        && Math.abs(row.probabilities.reduce((a, b) => a+b, 0)-1) < 1e-6, 'Invalid native probabilities');
      requireValue(CLASS_ORDER.includes(row.prediction) && (row.prediction === 'unknown' ? row.q === null :
        Number.isFinite(row.q) && row.q >= 0 && row.q <= 1), 'Invalid native prediction/q');
      methods[name] = {probabilities: row.probabilities, label: row.prediction, q: row.q};
    }
    result.set(sample.sampleId, methods);
  }
  return result;
}

export function prepare({exportManifest, parity, nativeEvaluation, provider = 'wasm'}) {
  requireValue(['wasm', 'webgpu'].includes(provider), 'Provider must be wasm or webgpu');
  const source = {}, files = new Map();
  const pin = (path, expected = null) => {
    path = realpathSync(repoPath(path));
    const digest = hash(path);
    requireValue(expected === null || expected === digest, `Pinned source mismatch: ${path}`);
    requireValue(!Object.hasOwn(source, path) || source[path] === digest, `Source changed during preparation: ${path}`);
    source[path] = digest;
    return path;
  };
  const add = (url, path, expected = null) => { path = pin(path, expected); files.set(url, path); return path; };
  exportManifest = pin(exportManifest);
  const exported = read(exportManifest);
  const bProfile = bPreprocessing(exported.contract ?? {});
  requireValue(exported.status === 'parity-passed' && exported.operationalReady === false && exported.parity?.passed === true,
    'A successful research-only export manifest is required');
  requireValue(exported.variants?.b && exported.variants?.['a+b'], 'Export must contain B and the separate fusion head');
  requireValue(isDeepStrictEqual(exported.contract?.classOrder, CLASS_ORDER)
    && isDeepStrictEqual(exported.contract?.fusion?.axes, A_AXES), 'Export class/axis order mismatch');
  parity = pin(parity, exported.parityEvidence.sha256);
  requireValue(parity === realpathSync(repoPath(exported.parityEvidence.path)), 'Wrong export parity evidence path');
  const reference = read(parity);
  requireValue(reference.summary?.passed === true && Array.isArray(reference.rows) && reference.rows.length > 0
    && reference.rows.length === exported.parity.rows, 'Incomplete native export parity');
  for (const record of [exported.before, exported.after]) {
    const proof = read(pin(record.path, record.sha256));
    for (const [path, digest] of Object.entries(proof.sources)) pin(path, digest);
  }
  pin(exported.trainingResult.path, exported.trainingResult.sha256);
  for (const value of Object.values(exported.variants)) pin(value.checkpoint.path, value.checkpoint.sha256);
  const proofPath = pin(resolve(nativeEvaluation, 'before-inference.json'));
  const predictionsPath = pin(resolve(nativeEvaluation, 'predictions.json'));
  const nativeProof = read(proofPath);
  const nativeSources = new Map(Object.entries(nativeProof.sources).map(([path, digest]) => [realpathSync(repoPath(path)), digest]));
  for (const record of [exported.trainingResult, ...Object.values(exported.variants).map(v => v.checkpoint)]) {
    requireValue(nativeSources.get(realpathSync(repoPath(record.path))) === record.sha256, 'Native evaluation used a different checkpoint or training result');
  }
  for (const [path, digest] of nativeSources) pin(path, digest);
  const policies = {};
  for (let version = 9; version <= 15; version++) policies[version] = read(pin(resolve(ROOT,
    `.local/vision-classifiers-v${version}/training/run1/selection.json`)));
  const models = {
    a: {url: '/models/a.onnx', sha256: policies[15].onnx.sha256},
    b: {url: '/models/b.onnx', sha256: exported.variants.b.onnx.sha256},
    fusion: {url: '/models/fusion.onnx', sha256: exported.variants['a+b'].onnx.sha256},
  };
  add(models.a.url, policies[15].onnx.path, models.a.sha256);
  add(models.b.url, exported.variants.b.onnx.path, models.b.sha256);
  add(models.fusion.url, exported.variants['a+b'].onnx.path, models.fusion.sha256);
  add('/', resolve(HERE, 'browser_probe.html'));
  add('/focus-observation/browser_probe_worker.mjs', resolve(HERE, 'browser_probe_worker.mjs'));
  add('/focus-observation/runtime.mjs', resolve(HERE, 'runtime.mjs'));
  add('/web-vision-classifiers-v6/web/common.mjs', resolve(ROOT, 'experiments/web-vision-classifiers-v6/web/common.mjs'));
  add('/web-vision-classifiers-v8/web/decisions.mjs', resolve(ROOT, 'experiments/web-vision-classifiers-v8/web/decisions.mjs'));
  for (let version = 11; version <= 15; version++) add(`/web-vision-classifiers-v${version}/web/decisions.mjs`,
    resolve(ROOT, `experiments/web-vision-classifiers-v${version}/web/decisions.mjs`));
  for (const name of ['browser_probe.mjs', 'browser_probe.test.mjs']) pin(resolve(HERE, name));
  for (const name of ['worker.mjs', 'serve.py']) pin(resolve(ROOT, 'experiments/web-vision-classifiers-v15/web', name));
  const runtime = resolve(ROOT, '.local/vision-candidates-v1/runtime/ort');
  for (const entry of readdirSync(runtime, {withFileTypes: true})) {
    if (entry.isFile() && /\.(mjs|wasm)$/.test(entry.name)) add(`/ort/${entry.name}`, resolve(runtime, entry.name));
  }
  requireValue(files.has('/ort/ort.webgpu.bundle.min.mjs'), 'Pinned ORT bundle missing');
  const runtimeHeader = readFileSync(files.get('/ort/ort.webgpu.bundle.min.mjs'), 'utf8').slice(0, 300);
  const runtimeVersion = runtimeHeader.match(/ONNX Runtime Web v([^\s]+)/)?.[1];
  requireValue(runtimeVersion, 'ORT asset version not found');
  const token = randomUUID(), ids = new Set(), digests = new Set();
  const samples = reference.rows.map((row, index) => {
    requireValue(typeof row.sampleId === 'string' && !ids.has(row.sampleId) && !digests.has(row.sha256), 'Duplicate parity image');
    ids.add(row.sampleId); digests.add(row.sha256);
    for (const [method, width] of [['a-unchanged', 68], ['b', 3], ['fusion-linked', 3]]) {
      requireValue(finite(row.comparisons?.[method]?.nativeLogits, width), 'Missing native logit reference');
    }
    requireValue(A_AXES.every(axis => CLASS_ORDER.includes(row.aNativeDecisions?.[axis]))
      && /^[a-f0-9]{64}$/.test(row.fullInputSha256) && /^[a-f0-9]{64}$/.test(row.roiInputSha256), 'Missing native input/decision reference');
    const url = `/images/${index}.png`, path = add(url, row.path, row.sha256);
    requireValue(readFileSync(path).subarray(0, 8).equals(Buffer.from([137,80,78,71,13,10,26,10])), 'This probe requires PNG parity images');
    return {sampleId: row.sampleId, sha256: row.sha256, url, captureId: `${token}:${index}`, sourceKind: row.sourceKind ?? 'unspecified'};
  });
  const nativePredictions = read(predictionsPath);
  requireValue(isDeepStrictEqual(nativePredictions.classOrder, CLASS_ORDER), 'Native prediction class order mismatch');
  const native = bindNativeRows(nativePredictions.rows, reference.rows, exported);
  return {files, source, reference, native, exported, provenance: {exportManifest, parity, nativeProof: proofPath, nativePredictions: predictionsPath},
    manifest: {token, source, samples, models, runtimeVersion, legacyConfig: legacyConfig(policies), provider,
      ...(bProfile ? {bPreprocessing: bProfile} : {}),
      postprocessing: {b: exported.variants.b.postprocessing, fusion: exported.variants['a+b'].postprocessing},
      operationalReady: false}};
}

function checkedPostprocessing(actual, expected) {
  requireValue(actual?.operationalReady === false && isDeepStrictEqual(actual.classOrder, CLASS_ORDER), 'Invalid postprocessing metadata');
  requireValue(finite(actual.probabilities, 3) && actual.probabilities.every(p => p >= 0 && p <= 1)
    && Math.abs(actual.probabilities.reduce((a, b) => a+b, 0)-1) < 1e-6, 'Invalid corrected probability mass');
  const probabilities = compareNumbers(actual.probabilities, expected.probabilities);
  requireValue(actual.studyVisualSupport === expected.label, 'Calibrated label differs from native');
  const q = expected.q === null ? (requireValue(actual.studyGivenKnown === null, 'Unknown must retain null q'), null)
    : (requireValue(Number.isFinite(actual.studyGivenKnown) && actual.studyGivenKnown >= 0 && actual.studyGivenKnown <= 1,
      'Invalid conditional study probability'), compareNumbers([actual.studyGivenKnown], [expected.q]));
  return {probabilities, q};
}

export function validateResult(data, plan) {
  const {manifest, reference, native} = plan;
  requireValue(data?.status === 'completed' && data.token === manifest.token && isDeepStrictEqual(data.source, manifest.source), 'Browser result/source identity mismatch');
  requireValue(['wasm', 'webgpu'].includes(manifest.provider) && data.provider === manifest.provider
    && data.requestedProvider === manifest.provider && data.operationalReady === false && data.environment?.wasmThreads === 1
    && data.environment?.wasmProxy === false && data.environment?.ortVersions?.web === manifest.runtimeVersion
    && typeof data.environment?.userAgent === 'string' && /Chrome/.test(data.environment.userAgent), 'Runtime/provider identity mismatch');
  requireValue(data.transport?.workerTerminated === true, 'Owning page must terminate its completed worker before reporting');
  requireValue(timing(data.totalMs) && timing(data.ortImportMs) && data.warmups === 0, 'Invalid browser timing metadata');
  requireValue(isDeepStrictEqual(data.modelHashes, Object.fromEntries(Object.entries(manifest.models).map(([name, v]) => [name, v.sha256]))), 'Browser model checksum mismatch');
  requireValue(Array.isArray(data.rows) && data.rows.length === manifest.samples.length, 'Browser row count mismatch');
  const comparisons = [];
  data.rows.forEach((row, index) => {
    const sample = manifest.samples[index], ref = reference.rows[index], corrected = native.get(sample.sampleId);
    requireValue(row.sampleId === sample.sampleId && row.sha256 === sample.sha256 && row.captureId === sample.captureId, 'Image/capture identity mismatch');
    for (const name of ['a', 'b']) {
      const inputRef = name === 'b' && manifest.bPreprocessing ? ref.bInputHashes : ref;
      requireValue(inputRef && row[name]?.fullInputSha256 === inputRef.fullInputSha256 && row[name]?.roiInputSha256 === inputRef.roiInputSha256,
        `Decoded input checksum mismatch: ${name}/${sample.sampleId}`);
      requireValue(['fetchMs', 'decodeMs', 'preprocessMs', 'inferenceMs'].every(key => timing(row[name][key])), 'Invalid image inference timing');
    }
    requireValue(timing(row.fusion?.inferenceMs), 'Invalid fusion timing');
    requireValue(isDeepStrictEqual(row.a.predictions, ref.aNativeDecisions), 'Original five A decisions differ');
    const reports = {a: compareNumbers(row.a.logits, ref.comparisons['a-unchanged'].nativeLogits),
      b: compareNumbers(row.b.logits, ref.comparisons.b.nativeLogits),
      fusion: compareNumbers(row.fusion.logits, ref.comparisons['fusion-linked'].nativeLogits),
      bCalibration: checkedPostprocessing(row.b.postprocessing, corrected.b),
      fusionCalibration: checkedPostprocessing(row.fusion.postprocessing, corrected.fusion),
      bRawProbability: compareNumbers(row.b.postprocessing.rawProbabilities, corrected.bRaw.probabilities)};
    const expectedInput = [...corrected.bRaw.probabilities, ...A_AXES.flatMap(axis => CLASS_ORDER.map(c => Number(c === ref.aNativeDecisions[axis])))];
    reports.fusionInput = compareNumbers(row.fusion.input, expectedInput);
    requireValue(isDeepStrictEqual(row.fusion.input.slice(3), expectedInput.slice(3)), 'Fusion changed original A one-hot observations');
    const legacy = row.a.capture;
    requireValue(legacy?.captureId === sample.captureId && legacy.modelVersion === manifest.models.a.sha256
      && isDeepStrictEqual(legacy.observations, row.a.predictions) && isDeepStrictEqual(legacy.logits, row.a.logits), 'Legacy capture binding mismatch');
    for (const [name, config] of [['b', corrected.b], ['fusion', corrected.fusion]]) {
      const combined = row[name].combined;
      requireValue(row[name].legacyReferencePreserved === true && isDeepStrictEqual(combined?.legacy, legacy)
        && combined.captureId === sample.captureId && combined.focus?.captureId === sample.captureId
        && combined.focus.status === 'ok' && combined.focus.modelVersion === manifest.models[name].sha256, 'Combined capture overwrote A or capture identity');
      reports[`${name}Combined`] = checkedPostprocessing(combined.focus, config);
    }
    const leaves = Object.values(reports).flatMap(v => Object.hasOwn(v, 'passed') ? [v] : [v.probabilities, ...(v.q ? [v.q] : [])]);
    requireValue(leaves.every(v => v.passed), `Numeric native/browser parity failed: ${sample.sampleId}`);
    comparisons.push({sampleId: sample.sampleId, reports});
  });
  requireValue(Array.isArray(data.faultChecks) && data.faultChecks.length === 2, 'Missing actual worker fault checks');
  for (const [index, reason] of ['forced_new_classifier_failure', 'capture_identity_mismatch'].entries()) {
    const fault = data.faultChecks[index], first = data.rows[0];
    requireValue(fault.reason === reason && fault.legacyReferencePreserved === true && fault.legacyJsonUnchanged === true
      && fault.combined?.captureId === first.captureId && fault.combined?.focus?.captureId === first.captureId
      && fault.combined.focus.status === 'failed' && fault.combined.focus.reason === reason
      && !Object.hasOwn(fault.combined.focus, 'studyGivenKnown') && isDeepStrictEqual(fault.combined.legacy, first.a.capture), 'B failure/mismatch did not preserve A');
    requireValue(index === 0 ? fault.actualSessionRunRejected === true && typeof fault.ortError === 'string' && fault.ortError.length > 0
      && isDeepStrictEqual(fault.injectedInputShape, [1,3,223,224]) && fault.createdTensors === 2 && fault.disposedTensors === 2
      : fault.newerCaptureId !== first.captureId, 'Fault was not exercised through ORT or capture boundary');
  }
  const recovery = data.aRecovery, first = data.rows[0], firstRef = reference.rows[0];
  requireValue(recovery?.trigger === 'after_b_ort_input_error' && recovery.replayedSameImage === true
    && recovery.captureId === first.captureId && recovery.sampleId === first.sampleId && recovery.sha256 === first.sha256
    && recovery.fullInputSha256 === firstRef.fullInputSha256 && recovery.roiInputSha256 === firstRef.roiInputSha256
    && isDeepStrictEqual(recovery.predictions, firstRef.aNativeDecisions)
    && ['fetchMs', 'decodeMs', 'preprocessMs', 'inferenceMs'].every(k => timing(recovery[k])), 'A was not re-executed after the B failure');
  const aRecovery = {versusNative: compareNumbers(recovery.logits, firstRef.comparisons['a-unchanged'].nativeLogits),
    versusOriginalBrowserA: compareNumbers(recovery.logits, first.a.logits)};
  requireValue(aRecovery.versusNative.passed && aRecovery.versusOriginalBrowserA.passed, 'A changed after B ORT failure');
  const resources = data.resources, n = data.rows.length;
  requireValue(resources?.tensorsCreated === n*8+5 && resources.tensorsDisposed === n*8+5 && resources.bitmapsOpened === n*2+1
    && resources.bitmapsClosed === n*2+1 && resources.sessionsCreated === 4 && resources.sessionsReleased === 4
    && resources.sessionRunsAttempted === n*3+2 && resources.sessionRunsRejected === 1
    && resources.maxLiveSessions === 1 && resources.cleanupErrors?.length === 0 && resources.liveSessions === 0,
  'Result arrived with incomplete resource disposal/release');
  requireValue(Array.isArray(data.sessions) && isDeepStrictEqual(data.sessions.map(s => s.name), ['a', 'b', 'a-recovery', 'fusion'])
    && data.sessions.every(s => s.created === true && s.released === true && ['fetchMs', 'createMs', 'releaseMs'].every(k => timing(s[k]))), 'Missing session release evidence');
  const webgpu = manifest.provider === 'webgpu';
  requireValue(data.sessions.every(s => s.requestedProvider === manifest.provider && s.actualProvider === manifest.provider
    && isDeepStrictEqual(s.executionProviders, [manifest.provider]) && s.cpuFallbackDisabled === webgpu
    && s.explicitGpuDevice === webgpu), 'Session used a different provider, implicit GPU device, or allowed CPU fallback');
  requireValue(resources.gpuUncapturedErrors?.length === 0, 'Uncaptured GPU error');
  if (webgpu) {
    requireValue(data.gpuSupport?.status === 'supported' && data.gpuSupport.navigatorGpu === true
      && data.gpuSupport.requestAdapterAttempted === true && data.gpuSupport.adapterReturned === true
      && Array.isArray(data.gpuSupport.features) && typeof data.gpuSupport.limits === 'object'
      && data.deviceInfo?.owner === 'this-probe' && data.deviceInfo.inferenceDevicePassedExplicitly === true
      && resources.gpuDevicesCreated === 1 && resources.gpuDevicesDestroyed === 1 && resources.gpuQueueDrained === true
      && resources.gpuDeviceLoss?.reason === 'destroyed', 'Missing WebGPU support/device/cleanup evidence');
  } else requireValue(data.gpuSupport?.status === 'not-requested' && data.gpuSupport.requestAdapterAttempted === false
    && data.deviceInfo === null && resources.gpuDevicesCreated === 0 && resources.gpuDevicesDestroyed === 0,
  'WASM run must not acquire a GPU device');
  return {passed: true, rows: n, fullInputHashesCompared: n*2, roiInputHashesCompared: n*2,
    provider: manifest.provider, aDecisionRowsCompared: n, faultChecks: 2, aRecovery, atol: ATOL, rtol: RTOL, comparisons,
    scope: 'Native/browser numerical and lifecycle parity only; no observation accuracy claim'};
}

export function validateSkipped(data, plan) {
  const {manifest} = plan, support = data?.gpuSupport, r = data?.resources;
  requireValue(data?.status === 'skipped' && data.skipReason === 'not-supported' && manifest.provider === 'webgpu'
    && data.requestedProvider === 'webgpu' && data.provider === null && data.parityPassed === false && data.operationalReady === false
    && data.token === manifest.token && isDeepStrictEqual(data.source, manifest.source), 'Invalid unsupported-provider result');
  requireValue(support?.status === 'not-supported' && support.adapterReturned === false
    && ['navigator_gpu_missing', 'request_adapter_unavailable', 'request_adapter_returned_null'].includes(support.reason)
    && timing(support.requestAdapterMs), 'Skip requires an observed missing WebGPU API or null adapter');
  requireValue(support.reason === 'navigator_gpu_missing' ? support.navigatorGpu === false && support.requestAdapterAttempted === false
    : support.navigatorGpu === true && support.requestAdapterAttempted === (support.reason === 'request_adapter_returned_null'),
  'Unsupported-provider detection metadata is inconsistent');
  requireValue(data.transport?.workerTerminated === true && typeof data.environment?.userAgent === 'string'
    && /Chrome/.test(data.environment.userAgent) && data.environment.ortVersions === null
    && data.ortImportMs === 0 && timing(data.totalMs) && data.deviceInfo === null
    && isDeepStrictEqual(data.modelHashes, {}) && isDeepStrictEqual(data.rows, []) && isDeepStrictEqual(data.sessions, [])
    && isDeepStrictEqual(data.faultChecks, []) && !data.aRecovery && data.warmups === 0, 'Unsupported check must not claim model execution');
  requireValue(['tensorsCreated', 'tensorsDisposed', 'bitmapsOpened', 'bitmapsClosed', 'sessionsCreated', 'sessionsReleased',
    'liveSessions', 'maxLiveSessions', 'sessionRunsAttempted', 'sessionRunsRejected', 'gpuDevicesCreated', 'gpuDevicesDestroyed']
    .every(key => r?.[key] === 0) && r.cleanupErrors?.length === 0 && r.gpuUncapturedErrors?.length === 0
    && r.gpuQueueDrained === false && r.gpuDeviceLoss === null,
  'Unsupported check allocated model/GPU resources');
  return {passed: false, executed: false, status: 'not-supported', rows: 0, reason: support.reason};
}

export function sourceAfter(source) {
  const after = {}, changed = [];
  for (const [path, before] of Object.entries(source)) {
    try { after[path] = hash(path); } catch { after[path] = null; }
    if (after[path] !== before) changed.push(path);
  }
  return {source: after, changed, unchanged: changed.length === 0};
}

export async function stopOwnedBrowser(browser, exit) {
  if (!browser) return {ownBrowserStarted: false, ownBrowserExited: true, forcedKill: false};
  const wait = async milliseconds => {
    let timer;
    const done = await Promise.race([exit.then(() => true), new Promise(yes => { timer = setTimeout(() => yes(false), milliseconds); })]);
    clearTimeout(timer); return done;
  };
  const signalErrors = [];
  const signal = name => { try { browser.kill(name); } catch (error) { signalErrors.push(String(error)); } };
  if (browser.exitCode === null && browser.signalCode === null) signal('SIGTERM');
  let exited = await wait(5000), forcedKill = false;
  if (!exited) { forcedKill = true; signal('SIGKILL'); exited = await wait(5000); }
  return {ownBrowserStarted: true, ownBrowserPid: browser.pid ?? null, ownBrowserExited: exited, forcedKill, signalErrors};
}

export async function run(args) {
  const out = newOutput(args.out);
  mkdirSync(dirname(out), {recursive: true}); mkdirSync(out);
  const started = performance.now();
  let plan, server, browser, exit, timer, error, received, verification, origin, stderr = '', cleanup;
  try {
    plan = prepare(args);
    write(resolve(out, 'before.json'), {source: plan.source, provenance: plan.provenance, samples: plan.manifest.samples,
      runtimeVersion: plan.manifest.runtimeVersion, requestedProvider: plan.manifest.provider, wasmThreads: 1, operationalReady: false});
    let fulfill, reject;
    const complete = new Promise((yes, no) => { fulfill = yes; reject = no; });
    complete.catch(() => {});
    server = createServer(async (req, res) => {
      const send = (code, body, type = 'application/json') => {
        res.writeHead(code, {'Content-Type': type, 'Cache-Control': 'no-store', 'Cross-Origin-Opener-Policy': 'same-origin',
          'Cross-Origin-Embedder-Policy': 'require-corp', 'X-Content-Type-Options': 'nosniff',
          'Content-Security-Policy': "default-src 'self'; connect-src 'self'; script-src 'self' 'unsafe-eval' 'wasm-unsafe-eval'; worker-src 'self' blob:; img-src 'self' blob:"});
        res.end(body);
      };
      try {
        if (req.method === 'GET') {
          if (req.url === '/manifest.json') return send(200, JSON.stringify(plan.manifest));
          const path = plan.files.get(req.url); // Exact allowlist; no path concatenation.
          if (!path) return send(404, 'not found', 'text/plain');
          const bytes = readFileSync(path);
          requireValue(createHash('sha256').update(bytes).digest('hex') === plan.source[path], `Served source changed: ${path}`);
          const type = {'.mjs': 'text/javascript', '.html': 'text/html; charset=utf-8', '.wasm': 'application/wasm', '.png': 'image/png'}[extname(path)] ?? 'application/octet-stream';
          return send(200, bytes, type);
        }
        if (req.method !== 'POST' || req.url !== '/result' || req.headers.origin !== origin) return send(403, '{}');
        const chunks = []; let size = 0;
        for await (const chunk of req) { size += chunk.length; requireValue(size <= 8_000_000, 'Result body too large'); chunks.push(chunk); }
        const data = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        requireValue(data.token === plan.manifest.token, 'Probe token mismatch');
        requireValue(!received, 'Duplicate browser result'); received = data;
        write(resolve(out, 'received-result.json'), data);
        requireValue(['completed', 'skipped'].includes(data.status), `Worker failed: ${data.error ?? 'unknown failure'}`);
        verification = data.status === 'skipped' ? validateSkipped(data, plan) : validateResult(data, plan);
        send(200, '{}'); fulfill(data);
      } catch (failure) { send(400, JSON.stringify({error: String(failure)})); reject(failure); }
    });
    await new Promise((yes, no) => { server.once('error', no); server.listen(0, '127.0.0.1', yes); });
    origin = `http://127.0.0.1:${server.address().port}`;
    const profile = resolve(out, 'chrome-profile');
    browser = spawn(args.chrome, ['--headless=new', '--disable-background-networking', '--disable-component-update',
      '--disable-sync', '--disable-default-apps', '--no-first-run', '--no-default-browser-check', '--renderer-process-limit=1',
      `--user-data-dir=${profile}`, origin], {stdio: ['ignore', 'ignore', 'pipe']});
    exit = new Promise(yes => { browser.once('exit', yes); browser.once('error', yes); });
    browser.stderr.on('data', chunk => { stderr = (stderr+chunk.toString()).slice(-20000); });
    browser.on('error', reject);
    browser.on('exit', (code, signal) => reject(new Error(`Owned Chrome exited: ${code}/${signal}`)));
    timer = setTimeout(() => reject(new Error('Browser probe timeout')), args.timeoutMs);
    await complete;
  } catch (failure) { error = failure; }
  finally {
    clearTimeout(timer);
    const stopped = await stopOwnedBrowser(browser, exit);
    let serverClosed = true;
    if (server?.listening) {
      serverClosed = await new Promise(yes => {
        const deadline = setTimeout(() => yes(false), 5000);
        server.close(() => { clearTimeout(deadline); yes(true); });
        server.closeAllConnections();
      });
    }
    cleanup = {...stopped, serverClosed, origin: origin ?? null, unrelatedProcessesTouched: false};
    write(resolve(out, 'cleanup.json'), cleanup);
    writeFileSync(resolve(out, 'chrome.log'), stderr, {flag: 'wx'});
    if (!stopped.ownBrowserExited || stopped.forcedKill || !serverClosed) error ??= new Error('Owned browser/server cleanup incomplete or forced');
  }
  const after = plan ? sourceAfter(plan.source) : {source: {}, changed: [], unchanged: null};
  write(resolve(out, 'after.json'), after);
  if (after.unchanged !== true) error ??= new Error('Source hash preservation not established');
  if (error) {
    write(resolve(out, 'failure.json'), {status: 'failed', error: String(error.stack ?? error), cleanup,
      sourceHashesUnchanged: after.unchanged, changedSources: after.changed, receivedBrowserResult: !!received,
      requestedProvider: plan?.manifest.provider ?? args.provider ?? 'wasm', provider: received?.provider ?? null,
      gpuSupport: received?.gpuSupport ?? null,
      operationalReady: false, successManifestWritten: false});
    throw error;
  }
  const skipped = received.status === 'skipped';
  const report = {status: skipped ? 'browser-parity-skipped' : 'browser-parity-passed', completedAt: new Date().toISOString(), operationalReady: false,
    requestedProvider: plan.manifest.provider, provider: skipped ? null : received.provider, wasmThreads: 1,
    parityPassed: !skipped, verification, cleanup, sourceHashesUnchanged: true,
    totalProcessMs: performance.now()-started, provenance: plan.provenance,
    evidence: Object.fromEntries(['before.json', 'after.json', 'received-result.json', 'cleanup.json'].map(name => [name, hash(resolve(out, name))])),
    webgpu: plan.manifest.provider === 'wasm' ? {status: 'not-run', reason: 'WASM was explicitly selected'}
      : {status: skipped ? 'not-supported' : 'executed', support: received.gpuSupport, device: received.deviceInfo},
    limitations: ['Synthetic diagnostic images are not independent field quality evidence.',
      'No real student, tablet, attention, or operational-readiness claim.', 'Latency describes this run, without warmup or production load.']};
  if (skipped) write(resolve(out, 'skipped.json'), {...report, successManifestWritten: false});
  else {
    write(resolve(out, '.manifest.pending.json'), report);
    linkSync(resolve(out, '.manifest.pending.json'), resolve(out, 'manifest.json'));
    unlinkSync(resolve(out, '.manifest.pending.json'));
  }
  console.log(JSON.stringify({out, status: report.status, rows: verification.rows, totalProcessMs: report.totalProcessMs, operationalReady: false}));
  return report;
}

export function parseArgs(argv) {
  const allowed = new Set(['export-manifest', 'parity', 'native-evaluation', 'out', 'chrome', 'timeout-ms', 'provider']), values = {};
  for (let index = 0; index < argv.length; index += 2) {
    const name = argv[index]?.slice(2);
    requireValue(argv[index]?.startsWith('--') && allowed.has(name) && !Object.hasOwn(values, name)
      && argv[index+1] && !argv[index+1].startsWith('--'), 'Use unique --option value arguments');
    values[name] = argv[index+1];
  }
  for (const name of ['export-manifest', 'parity', 'native-evaluation', 'out']) requireValue(values[name], `Missing --${name}`);
  const timeoutMs = Number(values['timeout-ms'] ?? 120000);
  requireValue(Number.isInteger(timeoutMs) && timeoutMs >= 1000 && timeoutMs <= 600000, 'timeout-ms must be 1000..600000');
  const provider = values.provider ?? 'wasm';
  requireValue(['wasm', 'webgpu'].includes(provider), 'Provider must be wasm or webgpu');
  return {exportManifest: resolve(values['export-manifest']), parity: resolve(values.parity), nativeEvaluation: resolve(values['native-evaluation']),
    out: resolve(values.out), chrome: values.chrome ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', timeoutMs, provider};
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) await run(parseArgs(process.argv.slice(2)));
