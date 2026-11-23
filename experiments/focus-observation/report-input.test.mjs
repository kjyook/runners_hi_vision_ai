import test from 'node:test';
import assert from 'node:assert/strict';
import { withResearchFocus } from './report-input.mjs';

const input = {
  dataCutoff: '2026-11-03T13:00:00.000Z',
  policy: { mode: 'research', scope: 'day', focus: {} },
  observations: [{ revision: { submission: {
    observationId: 'observation-1', captureId: 'capture-1', inferenceStatus: 'success',
    factors: { person_visible: 'yes', head_down: 'yes' }, focus: null,
  } } }],
};
const model = {
  provenance: { modelId: 'fixture-b' }, labelSchemaVersion: 'fixture-labels-v1', calibrationVersion: 'fixture-calibration-v1',
  postprocessing: {
    classOrder: ['no', 'yes', 'unknown'], appliedInsideOnnx: false,
    calibrationMode: 'joint-temperature', calibration: { temperature: 2 }, threshold: 0.5,
  },
};
const b = { observationId: 'observation-1', captureId: 'capture-1', status: 'ok', availableAt: '2026-11-03T13:00:00.000Z', logits: [0, 3, 0] };
const attach = (result, config = model) => withResearchFocus(input, { model: config, results: [result] }).observations[0].revision.submission;

test('calibrates the conditional study cue while preserving the original five-factor result', () => {
  const before = structuredClone(input);
  const submission = attach(b);
  assert.deepEqual(input, before);
  assert.deepEqual(submission.factors, before.observations[0].revision.submission.factors);
  assert.equal(submission.focus.studyVisualSupport, 'yes');
  assert.ok(Math.abs(submission.focus.rawScore - 1 / (1 + Math.exp(-3))) < 1e-12);
  assert.ok(Math.abs(submission.focus.calibratedScore - 1 / (1 + Math.exp(-1.5))) < 1e-12);
});

test('never converts unknown, failure, or an uncalibrated prediction into a score', () => {
  for (const [result, status] of [[{ ...b, logits: [0, 0, 10] }, 'success'],
    [{ ...b, status: 'failed' }, 'failed'], [{ ...b, logits: [0, null, 1] }, 'failed'], [{ ...b, status: 'unavailable' }, 'not_run']]) {
    const { focus } = attach(result);
    assert.equal(focus.status, status);
    assert.equal(focus.calibratedScore, null);
    assert.equal(focus.rawScore, null);
  }
  const { focus } = attach(b, { ...model, postprocessing: { ...model.postprocessing, calibrationMode: 'identity' } });
  assert.equal(focus.studyVisualSupport, 'yes');
  assert.equal(focus.calibrationVersion, null);
  assert.equal(focus.calibratedScore, null);
});

test('rejects mismatched or duplicate observations, conflicting data and non-research policies', () => {
  assert.throws(() => attach({ ...b, captureId: 'wrong-capture' }), /does not match/);
  assert.throws(() => attach({ ...b, observationId: 'wrong-observation' }), /no matching/);
  assert.throws(() => withResearchFocus(input, { model, results: [b, b] }), /duplicate/);
  assert.throws(() => withResearchFocus({ ...input, policy: { ...input.policy, mode: 'validated' } }, { model, results: [b] }), /research/);
  const alreadyScored = withResearchFocus(input, { model, results: [b] });
  assert.throws(() => withResearchFocus(alreadyScored, { model, results: [b] }), /does not match/);
});

test('an observation at the cutoff is included and a later B result leaves A in place', () => {
  assert.equal(attach(b).focus.studyVisualSupport, 'yes');
  assert.equal(attach({ ...b, availableAt: '2026-11-03T13:00:00.001Z' }).focus, null);
  assert.throws(() => attach({ ...b, availableAt: '2026-02-30T13:00:00.000Z' }), /invalid/i);
});

test('duplicate A deliveries of the same observation get the same focus result', () => {
  const original = input.observations[0];
  const duplicate = structuredClone(original);
  const joined = withResearchFocus({ ...input, observations: [original, duplicate] }, { model, results: [b] });
  const [first, second] = joined.observations;
  assert.deepEqual(first.revision.submission, second.revision.submission);
  assert.equal(first.revision.submission.focus.studyVisualSupport, 'yes');
  assert.equal(original.revision.submission.focus, null);
});

test('a matching not-run marker from the student pipeline can receive a research result', () => {
  const stored = structuredClone(input);
  const submission = stored.observations[0].revision.submission;
  submission.focus = { captureId: 'capture-1', status: 'not_run', reason: 'model_unavailable' };
  const joined = withResearchFocus(stored, { model, results: [b] });
  assert.equal(joined.observations[0].revision.submission.focus.studyVisualSupport, 'yes');
  assert.equal(submission.focus.status, 'not_run');
  submission.focus.status = 'failed';
  assert.throws(() => withResearchFocus(stored, { model, results: [b] }), /does not match/);
});

test('head and gaze require visible face and eyes respectively', () => {
  const headDirection = { horizontal: 'left', vertical: 'down' };
  const result = { ...b, headDirection, gazeDirection: 'down' };
  const { focus: missing } = attach(result);
  assert.equal(missing.gazeDirection, 'unknown');
  assert.deepEqual(missing.headDirection, { horizontal: 'unknown', vertical: 'unknown' });

  const { focus: occluded } = attach({ ...result, visibility: { face: 'visible', eyes: 'occluded' } });
  assert.equal(occluded.gazeDirection, 'unknown');
  assert.deepEqual(occluded.headDirection, headDirection);
  assert.deepEqual(occluded.visibility, { face: 'visible', eyes: 'occluded', hands: 'unknown', book: 'unknown' });
  assert.equal(attach({ ...result, visibility: { eyes: 'visible' } }).focus.gazeDirection, 'down');
});
