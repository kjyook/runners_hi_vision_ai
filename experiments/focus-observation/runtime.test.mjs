import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {A_AXES, CLASS_ORDER, binaryTemperature, combineCapture, factorized, fusionInput, postprocess, softmax} from './runtime.mjs';

const identity = {classOrder: [...CLASS_ORDER], calibrationMode: 'identity', calibration: {}, threshold: .8, appliedInsideOnnx: false};
const calibration = {method: 'factorized-temperature-v1', classOrder: [...CLASS_ORDER], known: {temperature: 2}, studyGivenKnown: {temperature: .5}};

test('unknown and unsupported observations never become a zero score', () => {
  for (const logits of [[0, 0, 1000], [0, 0, 0], [1, 1, 0]]) {
    const result = postprocess(logits, identity);
    assert.equal(result.studyVisualSupport, 'unknown'); assert.equal(result.studyGivenKnown, null);
  }
  assert.equal(postprocess([0, 100, 0], {...identity, threshold: 1.01}).studyGivenKnown, null);
  assert.deepEqual(factorized([0, 0, 1], calibration), [0, 0, 1]);
});
test('rejects nonfinite logits, invalid probability mass, reversed classes, temperatures and double calibration', () => {
  assert.throws(() => softmax([0, NaN, 0]));
  assert.throws(() => factorized([.1, .1, .1], calibration));
  assert.throws(() => binaryTemperature(.5, 0));
  assert.throws(() => postprocess([1, 2, 3], {...identity, classOrder: ['yes', 'no', 'unknown']}));
  assert.throws(() => postprocess([1, 2, 3], {...identity, appliedInsideOnnx: true}));
  assert.throws(() => postprocess([1, 2, 3], {...identity, calibrationMode: 'joint-temperature'}));
  assert.deepEqual(softmax([1000, 1000, -1000]), [.5, .5, 0]);
});
test('fusion uses raw B probabilities then all five unmodified A three-state observations', () => {
  const a = Object.freeze(Object.fromEntries(A_AXES.map((axis, i) => [axis, CLASS_ORDER[i%3]])));
  const input = Array.from(fusionInput(a, [0, 0, 0]));
  assert.equal(input.length, 18);
  assert.ok(input.slice(0, 3).every(v => Math.abs(v-1/3) < 1e-7));
  assert.deepEqual(input.slice(3), [1,0,0, 0,1,0, 0,0,1, 1,0,0, 0,1,0]);
  assert.throws(() => fusionInput({}, [0, 0, 0]));
});
test('late, failed and malformed new outputs preserve original A and capture identity', () => {
  const a = Object.freeze({captureId: 'capture-2', modelVersion: 'existing-v15', observations: Object.freeze({person_visible: 'yes'})});
  for (const b of [{captureId: 'capture-1', status: 'ok'}, {captureId: 'capture-2', status: 'failed'},
    {captureId: 'capture-2', status: 'ok', logits: [NaN, 0, 0], postprocessing: identity, modelVersion: 'new'}]) {
    const combined = combineCapture('capture-2', a, b);
    assert.equal(combined.legacy, a); assert.equal(combined.focus.status, 'failed');
    assert.equal(combined.focus.captureId, 'capture-2'); assert.equal(combined.focus.studyGivenKnown, undefined);
  }
  assert.throws(() => combineCapture('capture-3', a, {}));
  const ok = combineCapture('capture-2', a, {captureId: 'capture-2', status: 'ok', logits: [0, 8, 0], postprocessing: identity, modelVersion: 'new-sha'});
  assert.equal(ok.focus.studyVisualSupport, 'yes'); assert.equal(ok.legacy, a);
});

test('matches independently executed Python calibration/gate fixtures', () => {
  const fixtures = JSON.parse(readFileSync(new URL('./runtime-fixtures.json', import.meta.url), 'utf8'));
  assert.equal(fixtures.origin, 'Python calibration.py and train.predictions; fixed synthetic numeric fixtures');
  for (const f of fixtures.cases) {
    const actual = postprocess(f.logits, f.config);
    actual.probabilities.forEach((p, i) => assert.ok(Math.abs(p-f.expected.probabilities[i]) < 1e-10, f.name));
    assert.equal(actual.studyVisualSupport, f.expected.label, f.name);
    if (f.expected.q === null) assert.equal(actual.studyGivenKnown, null, f.name);
    else assert.ok(Math.abs(actual.studyGivenKnown-f.expected.q) < 1e-10, f.name);
  }
});
