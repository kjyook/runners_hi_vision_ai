import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { postprocess } from './runtime.mjs';

function instant(value) {
  return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/.test(value)
    && Number.isFinite(Date.parse(value)) && new Date(value).toISOString() === value;
}

const unknownHeadDirection = Object.freeze({ horizontal: 'unknown', vertical: 'unknown' });
const visibilityValues = new Set(['visible', 'occluded', 'out_of_frame', 'unknown']);
const visibilityParts = ['eyes', 'face', 'hands', 'book'];

function direction(value, choices) {
  return choices.includes(value) ? value : 'unknown';
}

function focusObservation(result, model) {
  const observation = {
    schemaVersion: 1, captureId: result.captureId,
    model: model.provenance, labelSchemaVersion: model.labelSchemaVersion,
    status: 'failed', calibrationVersion: null, studyVisualSupport: null,
    rawScore: null, calibratedScore: null, knownProbability: null,
    headDirection: null, gazeDirection: null, visibility: null, reason: 'model_error',
  };
  if (result.status === 'failed') return observation;
  if (result.status === 'unavailable') return { ...observation, status: 'not_run', reason: 'model_unavailable' };
  if (result.status !== 'ok') throw new Error('Invalid Model B result status');

  if (!Array.isArray(result.logits) || result.logits.length !== 3 || !result.logits.every(Number.isFinite)) return observation;
  const prediction = postprocess(result.logits, model.postprocessing);
  const known = prediction.studyVisualSupport !== 'unknown';
  const [rawNo, rawYes] = prediction.rawProbabilities;
  const [no, yes] = prediction.probabilities;
  const visibility = Object.fromEntries(visibilityParts.map(part => {
    const value = result.visibility?.[part];
    return [part, visibilityValues.has(value) ? value : 'unknown'];
  }));
  const headDirection = visibility.face === 'visible' ? {
    horizontal: direction(result.headDirection?.horizontal, ['left', 'center', 'right']),
    vertical: direction(result.headDirection?.vertical, ['up', 'level', 'down']),
  } : unknownHeadDirection;
  const gazeDirection = visibility.eyes === 'visible'
    ? direction(result.gazeDirection, ['front', 'down', 'left', 'right', 'up']) : 'unknown';
  const calibrated = model.postprocessing.calibrationMode !== 'identity' && model.calibrationVersion !== null;
  return {
    ...observation, status: 'success', studyVisualSupport: prediction.studyVisualSupport,
    calibrationVersion: calibrated ? model.calibrationVersion : null,
    rawScore: known && rawNo + rawYes > 0 ? rawYes / (rawNo + rawYes) : null,
    calibratedScore: known && calibrated ? prediction.studyGivenKnown : null,
    knownProbability: Math.min(1, no + yes),
    headDirection, gazeDirection, visibility,
    reason: known ? null : prediction.reason === 'below_acceptance_threshold' ? 'ambiguous_activity' : 'insufficient_visibility',
  };
}

export function withResearchFocus(input, batch) {
  if (!instant(input.dataCutoff)) throw new Error('A valid report cutoff is required');
  if (input.policy?.mode !== 'research' || input.policy.scope !== 'day' || input.policy.focus == null) {
    throw new Error('A daily research focus policy is required');
  }
  const { model, results } = batch;
  if (typeof model?.provenance?.modelId !== 'string' || typeof model.labelSchemaVersion !== 'string'
      || !(model.calibrationVersion === null || typeof model.calibrationVersion === 'string') || !Array.isArray(results)) {
    throw new Error('Model B provenance and results are required');
  }
  postprocess([0, 0, 0], model.postprocessing);
  const byObservation = new Map();
  for (const result of results) {
    if (typeof result.observationId !== 'string' || typeof result.captureId !== 'string'
        || !instant(result.availableAt) || byObservation.has(result.observationId)) throw new Error('Invalid or duplicate Model B observation identity');
    byObservation.set(result.observationId, result);
  }

  const matched = new Set();
  const observations = input.observations.map(row => {
    const { submission } = row.revision;
    const result = byObservation.get(submission.observationId);
    if (!result) return row;
    const priorFocus = submission.focus;
    if (result.captureId !== submission.captureId || submission.inferenceStatus !== 'success'
        || (priorFocus != null && (priorFocus.status !== 'not_run' || priorFocus.captureId !== submission.captureId))) {
      throw new Error('Model B result does not match an unscored Model A observation');
    }
    matched.add(submission.observationId);
    if (result.availableAt > input.dataCutoff) return row;
    return {
      ...row,
      revision: { ...row.revision, submission: { ...submission, focus: focusObservation(result, model) } },
    };
  });
  if (matched.size !== byObservation.size) throw new Error('Model B result has no matching Model A observation');
  return { ...input, observations };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const [input, batch] = process.argv.slice(2);
  if (process.argv.length !== 4) throw new Error('Usage: node report-input.mjs AGGREGATION_INPUT.json MODEL_B_BATCH.json');
  const read = file => JSON.parse(readFileSync(file, 'utf8'));
  process.stdout.write(JSON.stringify(withResearchFocus(read(input), read(batch))) + '\n');
}
