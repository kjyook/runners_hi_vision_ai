import test from 'node:test';
import assert from 'node:assert/strict';
import { PROFILE, MODEL_ASSETS, letterboxGeometry, rgbaToChw, restoreBox, outputLayout, decodeOutput,
  classAwareNms, deriveObservations, validateGraphMetadata, createYoloAdapter } from './yolo.mjs';

const geometry = letterboxGeometry(640, 640);
const tensor = (rows, task = 'detect') => ({ type: 'float32', dims: [1, rows.length, task === 'detect' ? 6 : 57],
  data: new Float32Array(rows.flat()), dispose() {} });
const poseRow = (score = 0.8) => [10, 20, 300, 500, score, 0,
  ...Array.from({ length: 17 }, (_, index) => [100 + index, 150 + index, 0.7]).flat()];
const hasCode = code => error => error.code === code;

test('Tablet framing letterbox retains 4:3 field and restores clipped original coordinates', () => {
  const g = letterboxGeometry(1448, 1086);
  assert.equal(g.resizedWidth, 640);
  assert.equal(g.resizedHeight, 480);
  assert.equal(g.padTop, 80);
  assert.deepEqual(restoreBox([0, 80, 640, 560], g), [0, 0, 1448, 1086]);
  assert.deepEqual(restoreBox([-20, 50, 660, 600], g), [0, 0, 1448, 1086]);
  assert.throws(() => letterboxGeometry(0, 100), hasCode('input_error'));
  assert.throws(() => restoreBox([100, 200, 50, 300], g), hasCode('invalid_output'));
});

test('Rounded non-square resize uses actual per-axis inverse scale', () => {
  const g = letterboxGeometry(901, 1351);
  assert.deepEqual(restoreBox([g.padLeft, g.padTop, g.padLeft + g.resizedWidth, g.padTop + g.resizedHeight], g), [0, 0, 901, 1351]);
});

test('RGBA preprocessing emits normalized RGB planes and excludes alpha', () => {
  const data = rgbaToChw(new Uint8ClampedArray([255, 0, 0, 0, 0, 255, 0, 255, 0, 0, 255, 255, 114, 114, 114, 255]), 2);
  assert.deepEqual(Array.from(data.slice(0, 3)), [1, 0, 0]);
  assert.deepEqual(Array.from(data.slice(4, 7)), [0, 1, 0]);
  assert.deepEqual(Array.from(data.slice(8, 11)), [0, 0, 1]);
  assert.ok(Math.abs(data[3] - 114 / 255) < 1e-7);
  assert.throws(() => rgbaToChw(new Uint8Array(3), 2), hasCode('input_error'));
});

test('E2E xyxy decoder uses exact COCO person/phone/book classes without a second NMS', () => {
  const output = decodeOutput(tensor([[10, 20, 100, 200, 0.9, 0], [20, 30, 110, 210, 0.8, 67],
    [40, 50, 200, 300, 0.7, 73], [10, 20, 100, 200, 0.6, 0]]), 'detect', geometry);
  assert.equal(output.nmsApplied, false);
  assert.deepEqual(output.instances.map(row => row.className), ['person', 'cell phone', 'book', 'person']);
  assert.deepEqual(output.instances[0].bbox, [10, 20, 100, 200]);
  assert.equal(output.instances.length, 4);
});

test('Pose decoder retains exactly 17 named keypoints, source confidence and coordinate transforms', () => {
  const output = decodeOutput(tensor([poseRow()], 'pose'), 'pose', geometry);
  assert.equal(output.instances[0].keypoints.length, 17);
  assert.equal(output.instances[0].keypoints[0].name, 'nose');
  assert.equal(output.instances[0].keypoints[10].name, 'right_wrist');
  assert.equal(output.instances[0].keypoints[16].name, 'right_ankle');
  assert.equal(output.instances[0].keypoints[0].x, 100);
  assert.equal(output.instances[0].keypoints[0].confidence, Math.fround(0.7));
});

test('Phone/book presence and raw pose do not assert unsupported behaviors or person absence', () => {
  const phone = { classId: 67 }, book = { classId: 73 };
  const result = deriveObservations([phone, book], []);
  assert.deepEqual(result.observations, { person_visible: 'unknown', head_down: 'unknown', phone_interaction: 'unknown', reading_or_writing: 'unknown' });
  assert.deepEqual(result.capabilities, { person_visible: true, head_down: false, phone_interaction: false, reading_or_writing: false });
  assert.equal(deriveObservations([], [{ classId: 0 }]).observations.person_visible, 'yes');
  assert.equal(deriveObservations([], []).reasons.person_visible, 'no_detection_not_evidence_of_absence');
});

test('Threshold includes exactly 0.25, drops below threshold and boxes outside the source field', () => {
  const output = decodeOutput(tensor([[0, 0, 100, 100, 0.25, 0], [0, 0, 100, 100, 0.249, 67],
    [-100, 0, -10, 100, 0.9, 73]]), 'detect', geometry);
  assert.equal(output.instances.length, 1);
  assert.equal(output.instances[0].classId, 0);
});

test('Unsupported shape, wrong type, length mismatch and even low-score NaN are invalid outputs', () => {
  assert.throws(() => outputLayout([2, 300, 6], 'detect'), hasCode('invalid_output'));
  assert.throws(() => outputLayout([1, 84, 84], 'detect'), hasCode('invalid_output'));
  assert.throws(() => decodeOutput({ ...tensor([[0, 0, 100, 100, 0.1, 0]]), type: 'float16' }, 'detect', geometry), hasCode('invalid_output'));
  assert.throws(() => decodeOutput({ type: 'float32', dims: [1, 300, 6], data: new Float32Array(6) }, 'detect', geometry), hasCode('invalid_output'));
  assert.throws(() => decodeOutput(tensor([[NaN, 0, 100, 100, 0.1, 0]]), 'detect', geometry), hasCode('invalid_output'));
  assert.throws(() => decodeOutput(tensor([[0, 0, 100, 100, 1.1, 0]]), 'detect', geometry), hasCode('invalid_output'));
  assert.throws(() => decodeOutput(tensor([[0, 0, 100, 100, 0.9, 67.5]]), 'detect', geometry), hasCode('invalid_output'));
  const badPose = poseRow(); badPose[8] = Infinity;
  assert.throws(() => decodeOutput(tensor([badPose], 'pose'), 'pose', geometry), hasCode('invalid_output'));
});

test('Raw xywh channel-first decoding applies class-aware IoU0.7 NMS and retains a different class', () => {
  const data = new Float32Array(84 * 3);
  for (let row = 0; row < 3; row++) {
    data[row] = 100; data[3 + row] = 100; data[6 + row] = 100; data[9 + row] = 100;
  }
  data[4 * 3] = 0.9; data[4 * 3 + 1] = 0.8; data[(4 + 67) * 3 + 2] = 0.7;
  const output = decodeOutput({ type: 'float32', dims: [1, 84, 3], data }, 'detect', geometry);
  assert.equal(output.nmsApplied, true);
  assert.deepEqual(output.instances.map(row => row.classId), [0, 67]);
  assert.deepEqual(output.instances[0].bbox, [50, 50, 150, 150]);
});

test('NMS ordering is deterministic for tied scores and limits selected instances', () => {
  const candidate = index => ({ score: 0.9, classId: 0, modelBox: [index * 20, 0, index * 20 + 10, 10], sourceIndex: index });
  assert.deepEqual(classAwareNms([candidate(2), candidate(0), candidate(1)], 0.7, 2).map(row => row.sourceIndex), [0, 1]);
});

function fakeSession(task, events, options = {}) {
  const width = task === 'detect' ? 6 : 57;
  return { inputNames: ['images'], outputNames: ['output0'],
    inputMetadata: [{ name: 'images', isTensor: true, type: 'float32', shape: [1, 3, 640, 640] }],
    outputMetadata: [{ name: 'output0', isTensor: true, type: 'float32', shape: [1, 300, width] }],
    async run(feeds) {
      events.push(`run:${task}`); assert.deepEqual(feeds.images.dims, [1, 3, 640, 640]);
      if (options.run) return options.run();
      const data = new Float32Array(300 * width);
      data.set(task === 'detect' ? [10, 20, 100, 200, 0.8, 0] : poseRow());
      return { output0: { type: 'float32', dims: [1, 300, width], data, dispose() { events.push(`tensor:${task}:dispose`); } } };
    },
    release() { events.push(`release:${task}`); if (options.releaseError) throw new Error('Fixture release failure'); } };
}

function fixtureAdapter({ detOptions = {}, poseOptions = {}, changeSession = () => {}, supports = true } = {}) {
  const events = [];
  const sessions = MODEL_ASSETS.map(asset => fakeSession(asset.task, events, asset.task === 'detect' ? detOptions : poseOptions));
  sessions.forEach(changeSession);
  let count = 0;
  let tick = 0;
  const runtime = { env: { wasm: {} }, Tensor: class {
    constructor(type, data, dims) { Object.assign(this, { type, data, dims }); }
    dispose() { events.push('tensor:input:dispose'); }
  }, InferenceSession: { async create(_buffer, settings) {
    assert.deepEqual(settings.executionProviders, ['webgpu']); events.push(`create:${count}`); return sessions[count++];
  } } };
  const adapter = createYoloAdapter({ importRuntime: async () => runtime,
    loadAsset: async asset => ({ buffer: new ArrayBuffer(1), metadata: { ...asset, fixture: true } }),
    preprocess: async () => ({ data: new Float32Array(3 * 640 * 640), geometry }),
    clock: () => ++tick, supportsWebGPU: () => supports });
  return { adapter, events, runtime };
}

test('Prepare verifies fixed graph metadata and disallows a changed image input layout', () => {
  const session = fakeSession('detect', []);
  assert.deepEqual(validateGraphMetadata(session, 'detect').output.shape, [1, 300, 6]);
  session.inputMetadata[0].shape = [1, 640, 640, 3];
  assert.throws(() => validateGraphMetadata(session, 'detect'), hasCode('load_error'));
});

test('Fixture adapter runs det then pose, keeps raw output and releases every tensor/session', async () => {
  const { adapter, events, runtime } = fixtureAdapter();
  const preparation = await adapter.prepare();
  assert.equal(preparation.runtime.fallback, false);
  assert.equal(runtime.env.wasm.proxy, false);
  const result = await adapter.analyze({ imageBlob: new Blob(['fixture']), sampleId: 'fixture-only' });
  assert.equal(result.runStatus, 'ok');
  assert.equal(result.observations.person_visible, 'yes');
  assert.equal(result.observations.reading_or_writing, 'unknown');
  assert.equal(result.rawEvidence.rawOutputs.pose.values.length, 17100);
  assert.deepEqual(events.filter(value => value.startsWith('run:')), ['run:detect', 'run:pose']);
  assert.equal(events.filter(value => value.startsWith('tensor:')).length, 3);
  assert.ok(result.timings.pipelineMs >= result.timings.inferenceMs);
  assert.deepEqual(await adapter.dispose(), { status: 'disposed', releasedSessions: 2 });
  assert.deepEqual(events.filter(value => value.startsWith('release:')), ['release:detect', 'release:pose']);
  await assert.rejects(adapter.analyze({}), hasCode('runtime_error'));
});

test('No WebGPU does not import/download or substitute WASM', async () => {
  const { adapter, events } = fixtureAdapter({ supports: false });
  await assert.rejects(adapter.prepare(), hasCode('unsupported'));
  assert.deepEqual(events, []);
});

test('A second invalid graph releases both sessions; preparation failure is not an observation', async () => {
  const { adapter, events } = fixtureAdapter({ changeSession: session => {
    if (session.outputMetadata[0].shape[2] === 57) session.outputMetadata[0].shape = [1, 56, 8400];
  } });
  await assert.rejects(adapter.prepare(), hasCode('load_error'));
  assert.deepEqual(events.filter(value => value.startsWith('release:')), ['release:detect', 'release:pose']);
});

test('Runtime failure releases input and rejects without behavior labels or a hidden retry', async () => {
  const { adapter, events } = fixtureAdapter({ detOptions: { run: async () => { throw new Error('Fixture GPU error'); } } });
  await adapter.prepare();
  await assert.rejects(adapter.analyze({ imageBlob: new Blob(['fixture']) }), hasCode('runtime_error'));
  assert.equal(events.filter(value => value === 'run:detect').length, 1);
  assert.equal(events.includes('run:pose'), false);
  assert.equal(events.includes('tensor:input:dispose'), true);
  await adapter.dispose();
});

test('Dispose during inflight detection rejects late output and prevents pose/concurrent execution', async () => {
  let resolveDetection;
  let started;
  const detectorStarted = new Promise(resolve => { started = resolve; });
  const { adapter, events } = fixtureAdapter({ detOptions: { run: () => { started(); return new Promise(resolve => { resolveDetection = resolve; }); } } });
  await adapter.prepare();
  const running = adapter.analyze({ imageBlob: new Blob(['fixture']) }).catch(error => error);
  await detectorStarted;
  await assert.rejects(adapter.analyze({}), hasCode('runtime_error'));
  const disposal = adapter.dispose();
  resolveDetection({ output0: tensor(Array.from({ length: 300 }, () => [0, 0, 0, 0, 0, 0])) });
  assert.equal((await running).code, 'cancelled');
  await disposal;
  assert.equal(events.includes('run:pose'), false);
  assert.equal(events.filter(value => value.startsWith('release:')).length, 2);
});

test('Session cleanup tries both sessions when one synchronous release fails', async () => {
  const { adapter, events } = fixtureAdapter({ detOptions: { releaseError: true } });
  await adapter.prepare();
  await assert.rejects(adapter.dispose(), hasCode('runtime_error'));
  assert.deepEqual(events.filter(value => value.startsWith('release:')), ['release:detect', 'release:pose']);
});

test('Changed profile is rejected before actual model runs', async () => {
  const { adapter, events } = fixtureAdapter();
  await adapter.prepare();
  await assert.rejects(adapter.analyze({ profile: { ...PROFILE, confidenceThreshold: 0.1 } }), hasCode('input_error'));
  assert.equal(events.some(value => value.startsWith('run:')), false);
  await adapter.dispose();
});

test('Reprepare remains blocked until both asynchronous session releases finish', async () => {
  let resolveRelease;
  const releaseStarted = new Promise(resolve => { resolveRelease = resolve; });
  let finishRelease;
  const pendingRelease = new Promise(resolve => { finishRelease = resolve; });
  const fixture = fixtureAdapter({ changeSession: session => {
    if (session.outputMetadata[0].shape[2] === 6) session.release = () => { resolveRelease(); return pendingRelease; };
  } });
  await fixture.adapter.prepare();
  const disposal = fixture.adapter.dispose();
  await releaseStarted;
  await assert.rejects(fixture.adapter.prepare(), hasCode('load_error'));
  finishRelease();
  assert.equal((await disposal).releasedSessions, 2);
});
