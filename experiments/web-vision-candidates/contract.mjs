export const SCHEMA = 'candidate-comparison-v1';
export const AXES = Object.freeze(['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing']);
export const CANDIDATES = Object.freeze(['qwen', 'yolo']);
export const VALUES = Object.freeze(['yes', 'no', 'unknown']);

export function validateAnalysis(result) {
  if (!result || typeof result !== 'object') throw new Error('Missing analysis result');
  const status = result.runStatus ?? result.status ?? 'ok';
  if (!['ok', 'parse_error', 'runtime_error', 'input_error'].includes(status)) throw new Error(`Invalid run status: ${status}`);
  for (const axis of AXES) {
    if (typeof result.capabilities?.[axis] !== 'boolean') throw new Error(`Missing capability: ${axis}`);
    if (status === 'ok' && !VALUES.includes(result.observations?.[axis])) throw new Error(`Invalid observation: ${axis}`);
    if (status === 'ok' && !result.capabilities[axis] && result.observations[axis] !== 'unknown') throw new Error(`Unsupported axis asserted: ${axis}`);
  }
  if (status !== 'ok' && result.observations != null) throw new Error('Failed analysis must not supply observations');
  return { ...result, runStatus: status };
}

export function planRows(samples, repetitions) {
  if (!Number.isInteger(repetitions) || repetitions < 1 || repetitions > 3) throw new Error('Repetitions must be 1..3');
  return Array.from({ length: repetitions }, (_, r) => samples.map(sample => ({ sample, repetition: r + 1 }))).flat();
}

export function qualitySummary(rows, samples, candidateId, phase) {
  const first = rows.filter(r => r.candidateId === candidateId && r.phase === phase && r.repetition === 1);
  return Object.fromEntries(AXES.map(axis => {
    const v = { uniquePhotos: samples.length, referenceKnown: 0, referenceUnknown: 0, correct: 0, incorrect: 0, abstained: 0, failed: 0, notStarted: 0, unsupported: 0, knownPredictions: 0 };
    for (const sample of samples) {
      const truth = sample.reference?.[axis];
      const known = sample.referenceAvailability?.[axis] && (truth === 'yes' || truth === 'no');
      if (known) v.referenceKnown++; else v.referenceUnknown++;
      const row = first.find(r => r.sampleId === sample.sampleId);
      if (!row) { if (known) v.notStarted++; continue; }
      if (row.status !== 'ok') { if (known) v.failed++; continue; }
      if (!row.capabilities[axis]) v.unsupported++;
      if (!known) continue;
      const predicted = row.observations[axis];
      if (predicted === 'unknown') v.abstained++;
      else { v.knownPredictions++; if (predicted === truth) v.correct++; else v.incorrect++; }
    }
    return [axis, v];
  }));
}

export function percentile(values, p) {
  const sorted = values.filter(Number.isFinite).sort((a, b) => a - b);
  if (!sorted.length) return null;
  const i = (sorted.length - 1) * p;
  return sorted[Math.floor(i)] + (sorted[Math.ceil(i)] - sorted[Math.floor(i)]) * (i % 1);
}

export function toCsv(payload) {
  const columns = ['candidateId', 'phase', 'sampleId', 'repetition', 'status', ...AXES, ...AXES.map(a => `supported_${a}`), 'imageFetchMs', 'pipelineMs', 'timings_json', 'rawEvidence_json', 'localRawText', 'error'];
  const quote = v => '"' + String(v ?? '').replaceAll('"', '""') + '"';
  const lines = payload.rows.map(r => columns.map(k => {
    if (AXES.includes(k)) return r.observations?.[k] ?? '';
    if (k.startsWith('supported_')) return r.capabilities?.[k.slice(10)] ?? '';
    if (k === 'timings_json') return JSON.stringify(r.timings ?? {});
    if (k === 'rawEvidence_json') return JSON.stringify(r.rawEvidence ?? {});
    return r[k];
  }).map(quote).join(','));
  return columns.map(quote).join(',') + '\r\n' + lines.join('\r\n') + '\r\n';
}
