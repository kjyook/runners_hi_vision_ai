import test from 'node:test';
import assert from 'node:assert/strict';
import { FEATURE_NAMES, FEATURE_SCHEMA, extractFeatures } from './features.mjs';
test('78 fixed finite numeric inputs do not invent a behavior for missing detections', () => {
  assert.equal(FEATURE_NAMES.length, 78); assert.equal(new Set(FEATURE_NAMES).size, 78);
  const result = extractFeatures({ detections: [], poses: [], width: 100, height: 200 });
  assert.equal(result.features.length, FEATURE_SCHEMA.length); assert.ok(result.features.every(value => value === 0));
  assert.equal(result.observations, undefined);
});
test('features select largest pose deterministically and normalize original image coordinates', () => {
  const small = { classId: 0, score: .95, sourceIndex: 0, bbox: [0, 0, 10, 10], keypoints: [] };
  const large = { classId: 0, score: .8, sourceIndex: 1, bbox: [10, 20, 90, 180], keypoints: [
    { name: 'nose', x: 50, y: 40, confidence: .9, withinImage: true },
    { name: 'left_wrist', x: 50, y: 100, confidence: .9, withinImage: true },
    { name: 'right_wrist', x: 50, y: 100, confidence: .1, withinImage: true },
  ] };
  const phone = { classId: 67, score: .7, sourceIndex: 3, bbox: [40, 80, 60, 120] };
  const result = extractFeatures({ detections: [small, phone], poses: [small, large], width: 100, height: 200 });
  assert.deepEqual(result.features.slice(0, 3), [.5, .2, .9]);
  assert.deepEqual(result.features.slice(51, 56), [.1, .1, .9, .9, .8]);
  assert.deepEqual(result.features.slice(56, 65), [1, .4, .4, .6, .6, .7, 0, 1, 0]);
  assert.equal(result.selected.poseSourceIndex, 1);
  const reversed = extractFeatures({ detections: [phone, small], poses: [large, small], width: 100, height: 200 });
  assert.deepEqual(result.features, reversed.features);
});
test('nonfinite coordinates are clipped, low-confidence points stay masked and counts bounded', () => {
  const people = Array.from({ length: 20 }, (_, sourceIndex) => ({ classId: 0, score: .9, sourceIndex, bbox: [0, 0, 10, 10] }));
  const result = extractFeatures({ detections: people, poses: [], width: 100, height: 100 });
  assert.equal(result.features[75], 1); assert.ok(result.features.every(Number.isFinite));
  const masked = extractFeatures({ detections: [], poses: [{ classId: 0, score: .9, bbox: [0, 0, 10, 10],
    keypoints: [{ name: 'nose', x: NaN, y: Infinity, confidence: .9 }, { name: 'left_eye', x: 5, y: 5, confidence: .1 }] }], width: 100, height: 100 });
  assert.deepEqual(masked.features.slice(0, 6), [0, 0, .9, 0, 0, .1]); assert.ok(masked.features.every(Number.isFinite));
  assert.throws(() => extractFeatures({ detections: [], poses: [], width: 0, height: 100 }), /geometry/);
});
