import test from 'node:test';
import assert from 'node:assert/strict';
import { AXES, PREPROCESS, bilinearLetterboxRgba, classifyLogits, letterboxGeometry, preprocessRasterRgba, rgbaToNormalizedChw, summarize, validateModel } from './common.mjs';
const model = () => ({ modelId: 'fixture', inputKind: 'image', inputName: 'images', outputName: 'logits', inputShape: [1, 3, 224, 224], axes: AXES,
  preprocess: PREPROCESS, onnx: { url: '/models/fixture.onnx', bytes: 1, sha256: 'a'.repeat(64) },
  calibration: { split: 'validation' }, thresholds: Object.fromEntries(AXES.map(axis => [axis, .5])) });
test('letterbox preserves full rectangular image and uses half-up sizing/center floor', () => {
  assert.deepEqual(letterboxGeometry(3, 2, 4), { width: 3, height: 2, size: 4, resizedWidth: 4, resizedHeight: 3, padLeft: 0, padTop: 0, scaleX: 4 / 3, scaleY: 3 / 2 });
  const rgba = Uint8ClampedArray.from([255, 0, 0, 255, 0, 0, 255, 255]);
  const result = bilinearLetterboxRgba(rgba, 2, 1, { ...PREPROCESS, size: 4 });
  assert.deepEqual(Array.from(result.rgba.slice(0, 4)), [114, 114, 114, 255]);
  assert.deepEqual(Array.from(result.rgba.slice(4 * 4, 4 * 4 + 16)), [255, 0, 0, 255, 191, 0, 64, 255, 64, 0, 191, 255, 0, 0, 255, 255]);
});
test('NCHW RGB normalization is independent per channel', () => {
  const data = rgbaToNormalizedChw(Uint8Array.from([255, 0, 114, 255]), { ...PREPROCESS, size: 1 });
  assert.ok(Math.abs(data[0] - (1 - .485) / .229) < 1e-6);
  assert.ok(Math.abs(data[1] - (0 - .456) / .224) < 1e-6);
  assert.ok(Math.abs(data[2] - (114 / 255 - .406) / .225) < 1e-6);
});
test('TinyCLIP explicit channel statistics preserve 224 letterbox and do not change ImageNet default', () => {
  const clip = { ...PREPROCESS, mean: [.48145466, .4578275, .40821073], std: [.26862954, .26130258, .27577711] };
  const fixture = model(); fixture.preprocess = clip; assert.equal(validateModel(fixture), fixture);
  const image = Uint8Array.from([255, 0, 114, 255]);
  const clipValues = rgbaToNormalizedChw(image, { ...clip, size: 1 });
  assert.ok(Math.abs(clipValues[0] - (1 - clip.mean[0]) / clip.std[0]) < 1e-6);
  assert.ok(Math.abs(clipValues[1] - (0 - clip.mean[1]) / clip.std[1]) < 1e-6);
  assert.ok(Math.abs(clipValues[2] - (114 / 255 - clip.mean[2]) / clip.std[2]) < 1e-6);
  const defaults = rgbaToNormalizedChw(image, { ...PREPROCESS, size: 1 });
  assert.ok(Math.abs(defaults[0] - (1 - .485) / .229) < 1e-6); assert.notEqual(defaults[0], clipValues[0]);
});
test('four axes use independent sigmoid, frozen per-axis thresholds and optional calibrated abstention', () => {
  const fixture = model(); fixture.abstention = { head_down: { low: .4, high: .6 } };
  assert.deepEqual(classifyLogits([8, 0, -8, 2], fixture).observations, { person_visible: 'yes', head_down: 'unknown', phone_interaction: 'no', reading_or_writing: 'yes' });
  assert.throws(() => classifyLogits([Infinity, 0, 0, 0], fixture), /Nonfinite/);
  assert.throws(() => classifyLogits([0, 0, 0], fixture), /four/);
});
test('evaluation-derived thresholds and incompatible preprocessing are rejected', () => {
  assert.equal(validateModel(model()).modelId, 'fixture');
  const leaked = model(); leaked.calibration.split = 'evaluation'; assert.throws(() => validateModel(leaked), /validation-only/);
  const cropped = model(); cropped.preprocess = { ...PREPROCESS, resize: 'center-crop' }; assert.throws(() => validateModel(cropped), /Preprocess/);
});
test('zero-shot preset is accepted only with explicit no-fitting provenance and cannot disguise evaluation tuning', () => {
  const preset = model(); preset.calibration = { split: null, fitting: false, method: 'pre-fixed-zero-shot-threshold' };
  assert.equal(validateModel(preset), preset);
  for (const calibration of [
    { split: null, method: 'pre-fixed-zero-shot-threshold' },
    { split: null, fitting: true, method: 'pre-fixed-zero-shot-threshold' },
    { split: 'evaluation', fitting: false, method: 'pre-fixed-zero-shot-threshold' },
    { split: null, fitting: false, method: 'after-viewing-evaluation-output' },
  ]) {
    const invalid = model(); invalid.calibration = calibration;
    assert.throws(() => validateModel(invalid), /validation-only or explicitly pre-fixed/);
  }
});
test('unique photographs, repeat runs, unknown GT, prediction abstention and warmups remain distinct', () => {
  const labels = { person_visible: 'yes', head_down: 'unknown', phone_interaction: 'no', reading_or_writing: 'yes' };
  const row = { phase: 'evaluation', sampleId: 'one', repetition: 1, runStatus: 'ok', labels, observations: { ...labels, reading_or_writing: 'unknown' } };
  const summary = summarize([row, { ...row, repetition: 2 }, { ...row, phase: 'warmup', sampleId: 'warm' }]);
  assert.equal(summary.uniquePhotos, 1); assert.equal(summary.evaluationRuns, 2);
  assert.equal(summary.axes.person_visible.matches, 2); assert.equal(summary.axes.person_visible.uniquePhotos, 1);
  assert.equal(summary.axes.head_down.groundTruthUnknown, 2); assert.equal(summary.axes.head_down.uniquePhotos, 0);
  assert.equal(summary.axes.reading_or_writing.abstained, 2);
  const diagnostic = { ...row, phase: 'diagnostic', sampleId: 'old-image' };
  assert.equal(summarize([row, diagnostic]).uniquePhotos, 1);
  const separate = summarize([row, diagnostic], { phase: 'diagnostic' });
  assert.equal(separate.uniquePhotos, 1); assert.equal(separate.qualityExcluded, true);
});
test('two views use full original plus floor(H*.35) crop and pack view-major RGB NCHW without browser scaling', () => {
  const rgba = Uint8ClampedArray.from([10, 0, 0, 255, 10, 0, 0, 255, 20, 0, 0, 255, 20, 0, 0, 255, 30, 0, 0, 255, 30, 0, 0, 255]);
  const profile = { ...PREPROCESS, size: 3, mean: [0, 0, 0], std: [1, 1, 1],
    views: [{ kind: 'full' }, { kind: 'crop', left: 0, top: .35, right: 1, bottom: 1, rounding: 'floor' }] };
  const result = preprocessRasterRgba(rgba, 2, 3, profile);
  assert.equal(result.data.length, 54); assert.equal(result.geometry.viewCount, 2);
  assert.deepEqual(result.geometry.views[1].crop, { left: 0, top: 1, width: 2, height: 2 });
  const firstRed = [10, 10, 114, 20, 20, 114, 30, 30, 114], secondRed = [20, 20, 20, 25, 25, 25, 30, 30, 30];
  firstRed.forEach((value, i) => assert.ok(Math.abs(result.data[i] - value / 255) < 1e-7));
  secondRed.forEach((value, i) => assert.ok(Math.abs(result.data[27 + i] - value / 255) < 1e-7));
  assert.deepEqual(Array.from(result.data.slice(36)), Array(18).fill(0));
  const one = preprocessRasterRgba(rgba, 2, 3, { ...profile, views: [{ kind: 'full' }] });
  assert.deepEqual(one.data, result.data.slice(0, 27));
});
test('view count/graph names/crop and optional abstention require the frozen v3 contracts', () => {
  const two = model(); two.preprocess = { ...PREPROCESS, views: [{ kind: 'full' }, { kind: 'crop', left: 0, top: .35, right: 1, bottom: 1, rounding: 'floor' }] };
  two.inputShape = [2, 3, 224, 224]; assert.equal(validateModel(two), two);
  const wrongShape = structuredClone(two); wrongShape.inputShape[0] = 1; assert.throws(() => validateModel(wrongShape), /input shape/);
  const wrongCrop = structuredClone(two); wrongCrop.preprocess.views[1].top = .5; assert.throws(() => validateModel(wrongCrop), /Desk crop/);
  const wrongName = model(); wrongName.inputName = 'pixel_values'; assert.throws(() => validateModel(wrongName), /graph names/);
  const baseline = model(); baseline.preprocess = { ...PREPROCESS }; delete baseline.preprocess.views;
  assert.equal(validateModel(baseline), baseline);
  baseline.inputShape[0] = 2; assert.throws(() => validateModel(baseline), /input shape/);
  const abstaining = model(); abstaining.abstention = { head_down: { low: .4, high: .6 } };
  assert.throws(() => validateModel(abstaining), /Invalid abstention/);
  abstaining.abstentionProtocol = { frozenBeforeEvaluation: true, selectionSplit: 'validation', sha256: 'a'.repeat(64) };
  assert.equal(validateModel(abstaining), abstaining);
});
