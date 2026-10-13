import test from 'node:test';
import assert from 'node:assert/strict';
import fsp from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { createExperimentServer } from './serve.mjs';
import { AXES, PREPROCESS } from './common.mjs';
const root = path.resolve('.local/vision-classifiers-v5/web/preparation-fixtures');
test('same-origin mapped dataset hides absolute paths; bytes/SHA, isolation, ranges and immutable result persistence work', async () => {
  await fsp.mkdir(root, { recursive: true }); const dir = await fsp.mkdtemp(path.join(root, 'server-'));
  const image = Buffer.from('fake-image-fixture'), model = Buffer.from('fake-model-fixture');
  const digest = value => crypto.createHash('sha256').update(value).digest('hex');
  await fsp.writeFile(path.join(dir, 'image.png'), image); await fsp.writeFile(path.join(dir, 'fixture.onnx'), model);
  await fsp.writeFile(path.join(dir, 'dataset.json'), JSON.stringify({ schemaVersion: 1, datasetId: 'fixture-only', samples: [
    { sampleId: 'one', split: 'evaluation', groupId: 'g1', path: path.join(dir, 'image.png'), labelSource: 'fixture', labels: Object.fromEntries(AXES.map(axis => [axis, 'unknown'])) },
  ] }));
  await fsp.writeFile(path.join(dir, 'models.json'), JSON.stringify({ schemaVersion: 1, models: [
    { modelId: 'fixture', inputKind: 'image', inputName: 'images', outputName: 'logits', inputShape: [1, 3, 224, 224], axes: AXES,
      preprocess: PREPROCESS, calibration: { split: 'validation' }, thresholds: Object.fromEntries(AXES.map(axis => [axis, .5])),
      onnx: { path: path.join(dir, 'fixture.onnx'), bytes: model.length, sha256: digest(model) } },
  ] }));
  const server = createExperimentServer({ datasetManifestPath: path.join(dir, 'dataset.json'), modelManifestPath: path.join(dir, 'models.json'), resultsRoot: path.join(dir, 'results') });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve)); const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const response = await fetch(`${base}/dataset/manifest.json`); assert.equal(response.status, 200);
    assert.equal(response.headers.get('Cross-Origin-Opener-Policy'), 'same-origin'); assert.equal(response.headers.get('Cross-Origin-Embedder-Policy'), 'require-corp');
    const manifest = await response.json(); assert.equal(manifest.samples[0].path, undefined); assert.equal(manifest.samples[0].sha256, digest(image));
    assert.equal(manifest.samples[0].bytes, image.length);
    const range = await fetch(`${base}/dataset/one`, { headers: { Range: 'bytes=0-3' } });
    assert.equal(range.status, 206); assert.equal(await range.text(), 'fake');
    const invalid = await fetch(`${base}/dataset/one`, { headers: { Range: 'bytes=900-901' } }); assert.equal(invalid.status, 416);
    assert.equal((await fetch(`${base}/%2e%2e%2fAGENTS.md`)).status, 404);
    const models = await (await fetch(`${base}/models/manifest.json`)).json(); assert.equal(models.models[0].onnx.path, undefined);
    assert.equal(models.models[0].onnx.url, '/models/fixture.onnx'); assert.equal(models.models[0].onnx.sha256, digest(model));
    const run = { schemaVersion: 1, experimentVersion: 'vision-classifiers-v5', runId: 'fixture-run', records: [] };
    const saved = await fetch(`${base}/results`, { method: 'POST', body: JSON.stringify(run) }); assert.equal(saved.status, 201);
    const receipt = await saved.json(); assert.equal(receipt.json.sha256, digest(await fsp.readFile(path.join(dir, 'results/fixture-run.json'))));
    assert.equal((await fetch(`${base}/results`, { method: 'POST', body: JSON.stringify(run) })).status, 409);
    const index = await (await fetch(`${base}/results/index.json`)).json(); assert.equal(index.entries.length, 1);
    assert.equal(index.entries[0].runId, run.runId); assert.equal(index.entries[0].sha256, receipt.json.sha256);
    assert.equal((await fetch(`${base}/results/fixture-run.json`)).status, 200);
    assert.equal((await fetch(`${base}/results`, { method: 'POST', body: JSON.stringify({ ...run, runId: 'wrong-version', experimentVersion: 'vision-classifiers-v1' }) })).status, 400);
    const source = await (await fetch(`${base}/experiment-manifest.json`)).json(); assert.equal(source.experimentVersion, 'vision-classifiers-v5');
    assert.ok(source.files.every(entry => entry.path.startsWith('experiments/web-vision-classifiers-v5/web/')));
  } finally { await new Promise(resolve => server.close(resolve)); }
});
