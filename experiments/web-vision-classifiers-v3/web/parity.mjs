import { AXES, requireCondition } from './common.mjs';

export function validateParityCriteria(criteria) {
  requireCondition(criteria?.frozenBeforeEvaluation === true && Number.isFinite(criteria.atol) && criteria.atol >= 0
    && Number.isFinite(criteria.rtol) && criteria.rtol >= 0 && typeof criteria.requireIdenticalDecisions === 'boolean'
    && /^[a-f0-9]{64}$/.test(criteria.protocolSha256 ?? ''), 'Frozen parity protocol and finite atol/rtol are required');
  requireCondition(criteria.precision === undefined || criteria.precision === 'fp32', 'This parity protocol supports FP32 only');
  return criteria;
}
const keyFor = row => `${row.sampleId}\u0000${row.repetition}`;
export function compareProviderBatches({ cpu, webgpu, criteria = cpu?.preparation?.model?.parity ?? null }) {
  const reasons = [];
  if (cpu?.provider !== 'wasm' || webgpu?.provider !== 'webgpu') reasons.push('WASM and WebGPU batches must be explicitly identified');
  for (const [name, batch] of [['cpu', cpu], ['webgpu', webgpu]]) {
    if (batch?.experimentVersion !== 'vision-classifiers-v3' || batch.status !== 'completed' || !batch.sourceUnchanged
      || !/^[a-f0-9]{64}$/.test(batch.source?.aggregateSha256 ?? '')
      || !/^[a-f0-9]{64}$/.test(batch.dataset?.originalManifest?.sha256 ?? '')
      || !/^[a-f0-9]{64}$/.test(batch.modelManifest?.originalManifest?.sha256 ?? '')
      || !/^[a-f0-9]{64}$/.test(batch.preparation?.model?.onnx?.sha256 ?? '')
      || batch.source.aggregateSha256 !== batch.sourceAtEnd?.aggregateSha256
      || !batch.preparation?.runtime?.version || JSON.stringify(batch.preparation.runtime.executionProviders) !== JSON.stringify([batch.provider])
      || (batch.provider === 'wasm' && batch.preparation.runtime.wasmThreads !== 1)
      || !Array.isArray(batch.records) || batch.records.length === 0
      || batch.records.some(row => row.runStatus !== 'ok' || !Number.isSafeInteger(row.repetition) || row.repetition < 1
        || typeof row.sampleId !== 'string' || AXES.some(axis => !['yes', 'no', 'unknown'].includes(row.observations?.[axis])))) {
      reasons.push(`${name} needs a completed nonempty frozen-source batch without row errors`);
    }
  }
  if (reasons.length) return { status: 'incomparable', reasons, qualityExcluded: true };
  if (cpu.modelId !== webgpu.modelId || cpu.preparation.model.onnx.sha256 !== webgpu.preparation.model.onnx.sha256) reasons.push('Model byte SHA differs');
  if (cpu.source.aggregateSha256 !== webgpu.source.aggregateSha256) reasons.push('Runner source SHA differs');
  if (cpu.dataset.originalManifest.sha256 !== webgpu.dataset.originalManifest.sha256) reasons.push('Dataset manifest SHA differs');
  if (cpu.modelManifest.originalManifest.sha256 !== webgpu.modelManifest.originalManifest.sha256) reasons.push('Model manifest SHA differs');
  if (cpu.preparation.runtime.version !== webgpu.preparation.runtime.version) reasons.push('ORT version differs');
  if (cpu.phase !== webgpu.phase || ['preprocess', 'thresholds', 'calibration', 'abstention', 'abstentionProtocol'].some(key =>
    JSON.stringify(cpu.preparation.model[key] ?? null) !== JSON.stringify(webgpu.preparation.model[key] ?? null))) reasons.push('Phase or preprocessing/decision contract differs');
  if (JSON.stringify(cpu.preparation.model.parity ?? null) !== JSON.stringify(webgpu.preparation.model.parity ?? null)) reasons.push('Declared parity protocol differs');
  const cpuRows = new Map(), gpuRows = new Map();
  for (const [name, rows, map] of [['cpu', cpu.records, cpuRows], ['webgpu', webgpu.records, gpuRows]]) {
    for (const row of rows) {
      const key = keyFor(row); if (map.has(key)) reasons.push(`${name} duplicate sample/repetition`);
      map.set(key, row);
    }
  }
  if (cpuRows.size !== gpuRows.size || [...cpuRows.keys()].some(key => !gpuRows.has(key))) reasons.push('Sample/repetition coverage differs');
  if (reasons.length) return { status: 'incomparable', reasons, qualityExcluded: true };
  if (criteria) validateParityCriteria(criteria);
  const rows = [];
  for (const [key, reference] of cpuRows) {
    const observed = gpuRows.get(key);
    if (reference.modelSha256 !== cpu.preparation.model.onnx.sha256 || observed.modelSha256 !== webgpu.preparation.model.onnx.sha256
      || reference.provider !== 'wasm' || observed.provider !== 'webgpu' || reference.phase !== observed.phase
      || reference.sampleSha256 !== observed.sampleSha256 || reference.inputSha256 !== observed.inputSha256
      || !/^[a-f0-9]{64}$/.test(reference.inputSha256 ?? '')) reasons.push(`Input bytes/tensor SHA differs: ${reference.sampleId}/${reference.repetition}`);
    if (reference.logits?.length !== 4 || observed.logits?.length !== 4
      || [...reference.logits, ...observed.logits].some(value => !Number.isFinite(value))) {
      reasons.push(`Invalid four-logit result: ${reference.sampleId}/${reference.repetition}`); continue;
    }
    const axes = AXES.map((axis, index) => {
      const absoluteDifference = Math.abs(reference.logits[index] - observed.logits[index]);
      const tolerance = criteria ? criteria.atol + criteria.rtol * Math.abs(reference.logits[index]) : null;
      return { axis, cpuLogit: reference.logits[index], webgpuLogit: observed.logits[index], absoluteDifference,
        relativeDifference: reference.logits[index] === 0 ? null : absoluteDifference / Math.abs(reference.logits[index]), tolerance,
        withinTolerance: criteria ? absoluteDifference <= tolerance : null,
        decisionsIdentical: reference.observations?.[axis] === observed.observations?.[axis] };
    });
    rows.push({ sampleId: reference.sampleId, repetition: reference.repetition, phase: reference.phase, sampleSha256: reference.sampleSha256,
      inputSha256: reference.inputSha256, axes });
  }
  if (reasons.length) return { status: 'incomparable', reasons, qualityExcluded: true };
  const flat = rows.flatMap(row => row.axes), decisionDifferences = flat.filter(axis => !axis.decisionsIdentical).length;
  const outsideTolerance = criteria ? flat.filter(axis => !axis.withinTolerance).length : null;
  const uniqueInputs = new Map();
  for (const row of rows) if (!uniqueInputs.has(row.inputSha256)) uniqueInputs.set(row.inputSha256, row);
  const variation = provider => {
    const keys = [...uniqueInputs.values()], field = provider === 'cpu' ? 'cpuLogit' : 'webgpuLogit';
    const axisRanges = Object.fromEntries(AXES.map((axis, index) => {
      const values = keys.map(row => row.axes[index][field]);
      return [axis, Math.max(...values) - Math.min(...values)];
    }));
    return { uniqueInputs: keys.length, nonconstant: keys.length >= 2 && Object.values(axisRanges).some(range => range > 0), axisRanges };
  };
  const nonconstant = { cpu: variation('cpu'), webgpu: variation('webgpu') };
  if (criteria?.requireNonconstantAcrossDifferentImages && uniqueInputs.size < 2) {
    return { status: 'incomparable', reasons: ['Nonconstant check requires at least two different input tensors'], qualityExcluded: true, nonconstant };
  }
  const constantViolation = Boolean(criteria?.requireNonconstantAcrossDifferentImages && (!nonconstant.cpu.nonconstant || !nonconstant.webgpu.nonconstant));
  return { schemaVersion: 1, status: !criteria ? 'criteria_missing' : outsideTolerance || constantViolation || (criteria.requireIdenticalDecisions && decisionDifferences) ? 'mismatch' : 'pass',
    qualityExcluded: true, criteria, rule: 'abs(cpu-webgpu) <= atol + rtol*abs(cpu)', modelId: cpu.modelId,
    modelSha256: cpu.preparation.model.onnx.sha256, sourceSha256: cpu.source.aggregateSha256,
    cpuRunId: cpu.runId, webgpuRunId: webgpu.runId, pairedRuns: rows.length, uniquePhotos: new Set(rows.map(row => row.sampleId)).size,
    maxAbsLogitDifference: Math.max(...flat.map(axis => axis.absoluteDifference)), outsideTolerance,
    decisionDifferences, nonconstant, rows, limits: ['Provider parity is not behavior accuracy', 'One batch per provider is not an independent speed comparison',
      'Requested WebGPU provider does not prove per-operator GPU placement'] };
}
