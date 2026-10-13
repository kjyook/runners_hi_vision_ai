import test from 'node:test';
import assert from 'node:assert/strict';
import { createAdapter } from './adapter.mjs';
import { AXES, PREPROCESS } from './common.mjs';
import * as originalYolo from '../web-vision-candidates/yolo.mjs';
const profile = () => ({ modelId: 'fixture', inputKind: 'image', inputName: 'images', outputName: 'logits', inputShape: [1, 3, 224, 224], axes: AXES,
  preprocess: PREPROCESS, onnx: { url: '/models/fixture.onnx', bytes: 1, sha256: 'a'.repeat(64) }, calibration: { split: 'validation' },
  thresholds: Object.fromEntries(AXES.map(axis => [axis, .5])) });
function fixture() {
  const counters = { creates: 0, releases: 0, disposals: 0, runs: 0, options: null };
  const runtime = { env: { wasm: {}, versions: { web: 'fixture' } },
    Tensor: class { constructor(type, data, dims) { Object.assign(this, { type, data, dims }); } dispose() { counters.disposals++; } },
    InferenceSession: { async create(_buffer, options) {
      counters.creates++; counters.options = options;
      return { inputNames: ['images'], outputNames: ['logits'], inputMetadata: [{ name: 'images', type: 'float32', shape: [1, 3, 224, 224] }],
        outputMetadata: [{ name: 'logits', type: 'float32', shape: [1, 4] }],
        async run() { counters.runs++; return { logits: new runtime.Tensor('float32', Float32Array.from([2, -2, 1, -1]), [1, 4]) }; },
        async release() { counters.releases++; } };
    } } };
  const adapter = createAdapter({ importRuntime: async () => runtime, loadAsset: async () => ({ buffer: new ArrayBuffer(1), receipt: {} }),
    imagePreprocess: async () => ({ data: new Float32Array(3 * 224 * 224), geometry: {}, inputSha256: 'fixture-input' }), supportsWebGPU: () => false });
  return { adapter, runtime, counters };
}
test('mandatory WASM executes with exactly one thread; warmups excluded; four logits survive in raw result', async () => {
  const { adapter, runtime, counters } = fixture();
  const prepared = await adapter.prepare({ model: profile(), provider: 'wasm', warmups: 2 });
  assert.equal(runtime.env.wasm.numThreads, 1); assert.deepEqual(counters.options.executionProviders, ['wasm']);
  assert.equal(prepared.warmups.length, 2); assert.ok(prepared.warmups.every(row => row.qualityExcluded));
  const result = await adapter.analyze({ imageBlob: new Blob(['fixture']) });
  assert.deepEqual(result.logits, [2, -2, 1, -1]);
  assert.deepEqual(result.observations, { person_visible: 'yes', head_down: 'no', phone_interaction: 'yes', reading_or_writing: 'no' });
  assert.equal(counters.disposals, 6); await adapter.dispose(); assert.equal(counters.releases, 1);
});
test('WebGPU unsupported is explicit and never secretly replaced by WASM', async () => {
  const { adapter, counters } = fixture(); await assert.rejects(adapter.prepare({ model: profile(), provider: 'webgpu' }), /WebGPU unavailable/);
  assert.equal(counters.creates, 0);
});
test('only one prepared model is permitted and explicit release permits next prepare', async () => {
  const { adapter, counters } = fixture(); await adapter.prepare({ model: profile(), warmups: 0 });
  await assert.rejects(adapter.prepare({ model: profile(), warmups: 0 }), /One active/);
  await adapter.dispose(); await adapter.prepare({ model: profile(), warmups: 0 }); await adapter.dispose(); assert.equal(counters.releases, 2);
});
test('no classifier manifest is needed to extract actual-shape YOLO numeric features under WASM', async () => {
  let created = 0, released = 0;
  const runtime = { env: { wasm: {} },
    Tensor: class { constructor(type, data, dims) { Object.assign(this, { type, data, dims }); } dispose() {} },
    InferenceSession: { async create(_buffer, options) {
      assert.deepEqual(options.executionProviders, ['wasm']); const task = created++ === 0 ? 'detect' : 'pose';
      const shape = [1, 300, task === 'detect' ? 6 : 57];
      return { inputNames: ['images'], outputNames: ['output0'], inputMetadata: [{ name: 'images', isTensor: true, type: 'float32', shape: [1, 3, 640, 640] }],
        outputMetadata: [{ name: 'output0', isTensor: true, type: 'float32', shape }],
        async run() { return { output0: new runtime.Tensor('float32', new Float32Array(shape.reduce((a, b) => a * b)), shape) }; },
        async release() { released++; } };
    } } };
  const adapter = createAdapter({ importRuntime: async () => runtime,
    importYolo: async () => ({ ...originalYolo, preprocessImage: async () => ({ data: new Float32Array(3 * 640 * 640), geometry: originalYolo.letterboxGeometry(640, 480) }) }),
    loadAsset: async asset => ({ buffer: new ArrayBuffer(1), receipt: { bytes: asset.bytes, sha256: asset.sha256, verified: true } }) });
  const preparation = await adapter.prepare({ mode: 'feature-extraction', model: null, provider: 'wasm', warmups: 1 });
  assert.equal(preparation.model, null); assert.equal(preparation.featureSchema.length, 78);
  const result = await adapter.analyze({ imageBlob: new Blob(['fixture-only']) });
  assert.equal(result.features.length, 78); assert.ok(result.features.every(value => value === 0));
  assert.equal(result.logits, null); assert.equal(result.observations, null);
  await adapter.dispose(); assert.equal(created, 2); assert.equal(released, 2);
});
