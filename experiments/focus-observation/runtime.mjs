// Research-only postprocessing. Model confidence is not mental concentration.
export const CLASS_ORDER = Object.freeze(['no', 'yes', 'unknown']);
export const A_AXES = Object.freeze(['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing', 'desk_resting']);

function finiteVector(values, count, name) {
  if ((!Array.isArray(values) && !ArrayBuffer.isView(values)) || values.length !== count ||
      !Array.from(values).every(Number.isFinite)) throw new Error(`Invalid ${name}`);
  return Array.from(values);
}

function temperature(value) {
  if (!Number.isFinite(value) || value <= 0) throw new Error('Invalid temperature');
  return value;
}

export function softmax(logits, t = 1) {
  const x = finiteVector(logits, 3, 'logits'); temperature(t);
  const max = Math.max(...x);
  const exp = x.map(v => Math.exp((v-max)/t));
  const sum = exp.reduce((a, b) => a+b, 0);
  return exp.map(v => v/sum);
}

export function binaryTemperature(p, t) {
  temperature(t);
  if (!Number.isFinite(p) || p < 0 || p > 1) throw new Error('Invalid probability');
  if (t === 1 || p === 0 || p === 1) return p;
  const bounded = Math.min(1-1e-15, Math.max(1e-15, p));
  const margin = (Math.log(bounded)-Math.log1p(-bounded))/t;
  return margin >= 0 ? 1/(1+Math.exp(-margin)) : Math.exp(margin)/(1+Math.exp(margin));
}

export function factorized(probabilities, calibration) {
  const p = finiteVector(probabilities, 3, 'probabilities');
  const total = p.reduce((a, b) => a+b, 0);
  if (p.some(v => v < 0 || v > 1) || Math.abs(total-1) > 1e-6) throw new Error('Invalid probability mass');
  if (calibration?.method !== 'factorized-temperature-v1' ||
      JSON.stringify(calibration.classOrder) !== JSON.stringify(CLASS_ORDER)) throw new Error('Invalid calibration contract');
  const normalized = p.map(v => v/total);
  const mass = normalized[0]+normalized[1];
  const known = binaryTemperature(mass, calibration.known?.temperature);
  const q = binaryTemperature(mass > 0 ? normalized[1]/mass : .5, calibration.studyGivenKnown?.temperature);
  return [known*(1-q), known*q, 1-known];
}

export function fusionInput(aPredictions, bRawLogits) {
  const values = softmax(bRawLogits);
  for (const axis of A_AXES) {
    const label = aPredictions?.[axis];
    if (!CLASS_ORDER.includes(label)) throw new Error(`Missing/invalid A observation: ${axis}`);
    values.push(...CLASS_ORDER.map(c => Number(c === label)));
  }
  return Float32Array.from(values);
}

export function postprocess(logits, config) {
  if (JSON.stringify(config?.classOrder) !== JSON.stringify(CLASS_ORDER) ||
      config.appliedInsideOnnx !== false) throw new Error('Invalid postprocessing contract');
  const threshold = config.threshold;
  if (!Number.isFinite(threshold) || threshold < 0 || threshold > 1.01) throw new Error('Invalid gate threshold');
  const raw = softmax(logits);
  let probabilities;
  if (config.calibrationMode === 'identity') probabilities = raw;
  else if (config.calibrationMode === 'joint-temperature') probabilities = softmax(logits, temperature(config.calibration?.temperature));
  else if (config.calibrationMode === 'factorized') probabilities = factorized(raw, config.calibration);
  else throw new Error('Unknown calibration mode');
  const confidence = Math.max(...probabilities);
  const winner = probabilities.indexOf(confidence); // numpy argmax: first tie wins
  const accepted = winner !== 2 && confidence >= threshold;
  const known = probabilities[0]+probabilities[1];
  return {classOrder: [...CLASS_ORDER], rawProbabilities: raw, probabilities,
    studyVisualSupport: accepted ? CLASS_ORDER[winner] : 'unknown',
    studyGivenKnown: accepted && known > 0 ? probabilities[1]/known : null,
    reason: accepted ? 'observation_supported' : winner === 2 ? 'insufficient_visual_information' : 'below_acceptance_threshold',
    operationalReady: false};
}

// A/B may finish at different times. Stale B output or a B failure must not
// replace A, attribute it to another capture, or manufacture a zero score.
export function combineCapture(captureId, legacy, newer) {
  if (typeof captureId !== 'string' || !captureId || legacy?.captureId !== captureId) {
    throw new Error('Legacy capture identity mismatch');
  }
  let focus;
  if (newer?.captureId !== captureId) focus = {status: 'failed', reason: 'capture_identity_mismatch'};
  else if (newer.status === 'failed' || newer.status === 'unavailable') {
    focus = {status: newer.status, reason: newer.reason || 'new_classifier_unavailable'};
  } else if (newer.status === 'ok') {
    try {
      if (typeof newer.modelVersion !== 'string' || !newer.modelVersion) throw new Error('Missing model version');
      focus = {status: 'ok', modelVersion: newer.modelVersion, ...postprocess(newer.logits, newer.postprocessing)};
    } catch { focus = {status: 'failed', reason: 'invalid_new_classifier_output'}; }
  } else focus = {status: 'failed', reason: 'invalid_new_classifier_status'};
  return {captureId, legacy, focus: {captureId, ...focus}};
}
