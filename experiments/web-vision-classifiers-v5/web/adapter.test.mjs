import test from 'node:test';
import assert from 'node:assert/strict';
import { createAdapter } from './adapter.mjs';
import { AXES, PREPROCESS } from './common.mjs';
function model(viewCount = 1) {
  return { modelId: 'fixture', inputKind: 'image', inputName: 'images', outputName: 'logits', inputShape: [viewCount, 3, 224, 224], axes: AXES,
    preprocess: { ...PREPROCESS, views: viewCount === 1 ? [{ kind: 'full' }] : [{ kind: 'full' }, { kind: 'crop', left: 0, top: .35, right: 1, bottom: 1, rounding: 'floor' }] },
    onnx: { url: '/models/fixture.onnx', bytes: 1, sha256: 'a'.repeat(64) }, calibration: { split: 'validation' }, thresholds: Object.fromEntries(AXES.map(axis => [axis, .5])) };
}
function fixture(viewCount = 1) {
  const count = { sessions: 0, releases: 0, tensorsDisposed: 0, runs: 0, inputShapes: [], options: null };
  const runtime = { env: { wasm: {}, versions: { web: 'fixture' } },
    Tensor: class { constructor(type, data, dims) { Object.assign(this, { type, data, dims }); } dispose() { count.tensorsDisposed++; } },
    InferenceSession: { async create(_bytes, options) {
      count.sessions++; count.options = options;
      return { inputNames: ['images'], outputNames: ['logits'], inputMetadata: [{ name: 'images', type: 'float32', shape: [viewCount, 3, 224, 224] }],
        outputMetadata: [{ name: 'logits', type: 'float32', shape: [1, 4] }],
        async run(inputs) { count.runs++; count.inputShapes.push(inputs.images.dims); return { logits: new runtime.Tensor('float32', Float32Array.from([2, -2, 1, -1]), [1, 4]) }; },
        async release() { count.releases++; } };
    } } };
  const adapter = createAdapter({ importRuntime: async () => runtime, supportsWebGPU: () => false,
    loadAsset: async () => ({ buffer: new ArrayBuffer(1), receipt: {} }),
    imagePreprocess: async () => ({ data: new Float32Array(viewCount * 3 * 224 * 224), geometry: { viewCount }, inputSha256: 'fixture-only' }) });
  return { count, runtime, adapter };
}
test('one and two view graphs receive exactly the frozen packed input shape, CPU one thread and one four-logit output', async () => {
  for (const views of [1, 2]) {
    const { adapter, runtime, count } = fixture(views);
    const prepare = await adapter.prepare({ model: model(views), provider: 'wasm', warmups: 2 });
    assert.equal(runtime.env.wasm.numThreads, 1); assert.equal(runtime.env.wasm.proxy, false);
    assert.deepEqual(count.options.executionProviders, ['wasm']); assert.ok(prepare.warmups.every(row => row.qualityExcluded));
    const result = await adapter.analyze({ imageBlob: new Blob(['fixture-only']) });
    assert.deepEqual(result.logits, [2, -2, 1, -1]); assert.equal(result.geometry.viewCount, views);
    assert.ok(count.inputShapes.every(shape => JSON.stringify(shape) === JSON.stringify([views, 3, 224, 224])));
    await adapter.dispose(); assert.equal(count.releases, 1); assert.equal(count.tensorsDisposed, 6);
  }
});
test('unsupported GPU is explicit with no CPU retry and a prepared model cannot be replaced without release', async () => {
  const { adapter, count } = fixture(); await assert.rejects(adapter.prepare({ model: model(), provider: 'webgpu' }), /WebGPU unavailable/);
  assert.equal(count.sessions, 0); await adapter.prepare({ model: model(), warmups: 0 });
  await assert.rejects(adapter.prepare({ model: model(), warmups: 0 }), /One active/);
  await adapter.dispose(); await adapter.prepare({ model: model(), warmups: 0 }); await adapter.dispose(); assert.equal(count.releases, 2);
});
