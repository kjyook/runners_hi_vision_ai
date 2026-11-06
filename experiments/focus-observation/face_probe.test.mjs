import test from 'node:test';
import assert from 'node:assert/strict';
import {validateResult} from './face_probe.mjs';

const manifest = {token: 'one-run-only', source: {model: 'hash'}, samples: [{sampleId: 'one', sha256: 'image-hash'}]};
const valid = () => ({token: manifest.token, source: manifest.source,
  rows: [{sampleId: 'one', sha256: 'image-hash', width: 200, height: 100,
    status: 'ok', milliseconds: 0, faces: []}]});

test('no face is valid evidence of no detection, not an error or a gaze prediction', () => {
  assert.doesNotThrow(() => validateResult(valid(), manifest));
});
test('rejects stale model/source, run token, row order, identity and missing rows', () => {
  for (const mutate of [d => d.token = 'old', d => d.source = {}, d => d.rows = [],
    d => d.rows[0].sampleId = 'other', d => d.rows[0].sha256 = 'changed']) {
    const data = valid(); mutate(data); assert.throws(() => validateResult(data, manifest));
  }
});
test('rejects invalid face coordinates, transform, dimensions and timing', () => {
  const face = () => ({landmarks: Array.from({length: 478}, () => [.5, .5, 0]),
    transform: {rows: 4, columns: 4, data: Array(16).fill(0)}});
  const good = valid(); good.rows[0].faces = [face()];
  assert.doesNotThrow(() => validateResult(good, manifest));
  for (const mutate of [d => d.rows[0].faces[0].landmarks.pop(),
    d => d.rows[0].faces[0].landmarks[0][0] = NaN,
    d => d.rows[0].faces[0].transform.data = null,
    d => d.rows[0].faces[0].transform.data[0] = Infinity,
    d => d.rows[0].width = 0, d => d.rows[0].milliseconds = -1,
    d => d.rows[0].faces = Array.from({length: 5}, face)]) {
    const data = structuredClone(good); mutate(data);
    assert.throws(() => validateResult(data, manifest));
  }
});
test('failed inference cannot retain a previous image face result', () => {
  const data = valid(); data.rows[0].status = 'failed';
  assert.doesNotThrow(() => validateResult(data, manifest));
  data.rows[0].faces = [{landmarks: []}];
  assert.throws(() => validateResult(data, manifest), /Failed inference has faces/);
});
