import { VISION_ADAPTER_IDS, VISION_AXES, VISION_RUN_STATUSES, axisRecord, exportVisionRun, isVisionDeviceProfile, isVisionMetric, isVisionObservations, type ObservationValue, type VisionAxis, type VisionCapabilities, type VisionDeviceProfile, type VisionMetric, type VisionRunResult, type VisionRuntime } from "@runners-high/contracts";
import type { VisionExperimentExport } from "./export";

type Sample = VisionExperimentExport["samples"][number];
type Batch = VisionExperimentExport["batches"][number];
type Preparation = VisionExperimentExport["preparations"][number];
type Prediction = ObservationValue | "error";
type Counts = Record<typeof VISION_RUN_STATUSES[number], number>;
export interface EvaluationRatio { readonly value: number | null; readonly numerator: number; readonly denominator: number; readonly reason: string | null }
export interface EvaluationCondition {
  readonly adapterId: Batch["adapterId"]; readonly source: Batch["source"]; readonly phase: Batch["phase"];
  readonly profileVersion: string | null; readonly promptHash: string | null; readonly modelRevision: string | null;
  readonly runtime: VisionRuntime | null; readonly deviceProfile: VisionDeviceProfile | null; readonly inputPolicy: string | null;
}
export interface EvaluationQualityGate { readonly status: "complete" | "incomplete" | "not_evaluated" | "excluded" | "invalid"; readonly reason: string | null }
export interface EvaluationLabelMetadata {
  readonly sampleRecordN: number; readonly availableLabelN: number; readonly totalLabelSlots: number;
  readonly fullyLabelledSampleN: number; readonly fullHumanBeforeOutputN: number;
  readonly sourceCounts: Readonly<Record<Sample["labelSource"], number>>;
  readonly fourAxisHumanReview: "recorded_before_output" | "incomplete_or_unverified";
  readonly studentQuality: "not_measured";
  readonly axes: Readonly<Record<VisionAxis, { readonly availableN: number; readonly unavailableN: number; readonly unknownTruthN: number; readonly provenance: readonly string[] }>>;
}
const PHASES = ["evaluation", "preparation", "warmup"] as const;
const SOURCES = ["actual", "fixture"] as const;
const LATENCY_KEYS = ["preprocessMs", "inferenceMs", "postprocessMs", "endToEndMs"] as const;

export class EvaluationInputError extends Error {
  constructor(readonly code: string) { super(code); this.name = "EvaluationInputError"; }
}
function fail(code: string): never { throw new EvaluationInputError(code); }
function record(value: unknown): value is Record<string, unknown> { return typeof value === "object" && value !== null && !Array.isArray(value); }
function finite(value: unknown): value is number { return typeof value === "number" && Number.isFinite(value) && value >= 0; }
function member<T extends string>(value: unknown, choices: readonly T[]): value is T { return typeof value === "string" && choices.includes(value as T); }
function id(value: unknown, prefix: string): value is string { return typeof value === "string" && new RegExp(`^${prefix}-[a-zA-Z0-9-]+$`).test(value); }
function hash(value: unknown): value is string { return typeof value === "string" && /^[a-f0-9]{64}$/.test(value); }
function code(value: string | null): string | null { return value === null ? null : /^[a-zA-Z0-9_:-]{1,160}$/.test(value) ? value : "unstructured_reason_not_exported"; }
function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(",")}]`;
  if (record(value)) return `{${Object.keys(value).sort().map((key) => `${JSON.stringify(key)}:${canonical(value[key])}`).join(",")}}`;
  return JSON.stringify(value) ?? "null";
}
function statusCounts(runs: readonly VisionRunResult[]): Counts {
  const counts = Object.fromEntries(VISION_RUN_STATUSES.map((status) => [status, 0])) as Counts;
  for (const run of runs) counts[run.runStatus]++;
  return counts;
}
function ratio(numerator: number, denominator: number, blocked: string | null): EvaluationRatio {
  return { value: blocked || denominator === 0 ? null : numerator / denominator, numerator, denominator, reason: blocked ?? (denominator === 0 ? "zero_denominator" : null) };
}
function copyMetric(metric: VisionMetric): VisionMetric { return { value: metric.value, status: metric.status, reason: metric.reason }; }
function copyDevice(device: VisionDeviceProfile | null): VisionDeviceProfile | null {
  return device ? { browser: device.browser, platform: device.platform, hardwareConcurrency: device.hardwareConcurrency, deviceMemoryGB: copyMetric(device.deviceMemoryGB), webgpu: { status: device.webgpu.status, features: [...device.webgpu.features].sort(), limits: { ...device.webgpu.limits } } } : null;
}
function runtime(value: unknown): value is VisionRuntime { return record(value) && typeof value.name === "string" && typeof value.version === "string" && typeof value.dtype === "string" && member(value.device, ["webgpu", "wasm", "cpu", "fixture"]); }
function copyRuntime(value: VisionRuntime): VisionRuntime { return { name: value.name, version: value.version, device: value.device, dtype: value.dtype }; }
function normalizePreparation(value: unknown): Preparation {
  if (!record(value) || !id(value.id, "prepare") || !member(value.adapterId, VISION_ADAPTER_IDS) || !member(value.source, SOURCES) || !member(value.status, VISION_RUN_STATUSES) || !finite(value.prepareMs) || typeof value.cacheRequested !== "boolean" || !member(value.assetSource, ["official-remote", "local-mirror", "custom"]) || typeof value.startedAt !== "string" || !Number.isFinite(Date.parse(value.startedAt)) || !(value.reasonCode === null || typeof value.reasonCode === "string")) fail("invalid_preparation");
  if (value.deviceProfile != null && !isVisionDeviceProfile(value.deviceProfile)) fail("invalid_preparation_device");
  if (value.profileVersion != null && typeof value.profileVersion !== "string" || value.promptHash != null && !hash(value.promptHash)) fail("invalid_preparation_profile");
  if (value.status === "ok" ? value.reasonCode !== null : typeof value.reasonCode !== "string" || !value.reasonCode.length) fail("preparation_reason_status_mismatch");
  let preparation: Preparation["preparation"] = null;
  if (value.preparation !== null) {
    const item = value.preparation;
    if (!record(item) || typeof item.modelRevision !== "string" || !runtime(item.runtime) || typeof item.inputPolicy !== "string" || !record(item.capabilities) || !VISION_AXES.every((axis) => typeof item.capabilities === "object" && item.capabilities !== null && typeof (item.capabilities as Record<string, unknown>)[axis] === "boolean") || !record(item.assetMetrics) || !isVisionMetric(item.assetMetrics.fileBytesEstimate) || !isVisionMetric(item.assetMetrics.downloadBytes) || !member(item.assetMetrics.cacheState, ["not_checked", "empty", "partial", "present", "evicted", "deleted", "unavailable", "mixed"]) || !Array.isArray(item.assetMetrics.requestedFiles) || !record(item.memoryMetrics) || !isVisionMetric(item.memoryMetrics.javascriptHeapBytes) || !isVisionMetric(item.memoryMetrics.gpuBytes)) fail("invalid_preparation_payload");
    const files = item.assetMetrics.requestedFiles.map((file: unknown) => {
      if (!record(file) || typeof file.id !== "string" || !isVisionMetric(file.bytes) || !member(file.source, ["cache", "network", "unknown"])) fail("invalid_preparation_asset");
      return { id: file.id, bytes: copyMetric(file.bytes), source: file.source };
    });
    const capabilities = Object.fromEntries(VISION_AXES.map((axis) => [axis, (item.capabilities as Record<string, boolean>)[axis]])) as unknown as VisionCapabilities;
    preparation = { modelRevision: item.modelRevision, runtime: copyRuntime(item.runtime), inputPolicy: item.inputPolicy, capabilities, assetMetrics: { fileBytesEstimate: copyMetric(item.assetMetrics.fileBytesEstimate), downloadBytes: copyMetric(item.assetMetrics.downloadBytes), cacheState: item.assetMetrics.cacheState as NonNullable<Preparation["preparation"]>["assetMetrics"]["cacheState"], requestedFiles: files }, memoryMetrics: { javascriptHeapBytes: copyMetric(item.memoryMetrics.javascriptHeapBytes), gpuBytes: copyMetric(item.memoryMetrics.gpuBytes) } };
  }
  if (value.status === "ok" && preparation === null || value.status !== "ok" && preparation !== null) fail("preparation_status_payload_mismatch");
  return { id: value.id, adapterId: value.adapterId, source: value.source, status: value.status, prepareMs: value.prepareMs, reasonCode: code(value.reasonCode), cacheRequested: value.cacheRequested, assetSource: value.assetSource, startedAt: value.startedAt, preparation, deviceProfile: value.deviceProfile == null ? null : copyDevice(value.deviceProfile as VisionDeviceProfile), profileVersion: value.profileVersion == null ? null : value.profileVersion as string, promptHash: value.promptHash == null ? null : value.promptHash as string };
}
function normalizeExperiment(input: unknown): VisionExperimentExport {
  if (!record(input) || input.exportVersion !== "1.0.0" || !Array.isArray(input.samples) || !Array.isArray(input.runs) || !Array.isArray(input.batches) || !Array.isArray(input.preparations)) fail("invalid_experiment_export");
  const sampleIds = new Set<string>();
  const samples = input.samples.map((value: unknown): Sample => {
    if (!record(value) || !id(value.sampleId, "sample") || sampleIds.has(value.sampleId) || !hash(value.sha256) || typeof value.groupId !== "string" || !/^[a-zA-Z0-9-]+$/.test(value.groupId) || !member(value.split, ["preparation", "evaluation"]) || !isVisionObservations(value.groundTruth) || !member(value.labelSource, ["unlabelled", "human", "provided"]) || !(value.width === null || finite(value.width)) || !(value.height === null || finite(value.height)) || !member(value.inputStatus, ["ok", "input_error"])) fail("invalid_sample");
    sampleIds.add(value.sampleId);
    const available = axisRecord(false); const provenance = axisRecord<string | null>(null);
    for (const axis of VISION_AXES) {
      if (value.labelAvailability != null && (!record(value.labelAvailability) || typeof value.labelAvailability[axis] !== "boolean")) fail("invalid_label_availability");
      available[axis] = record(value.labelAvailability) && value.labelAvailability[axis] === true;
      if (record(value.labelProvenance) && typeof value.labelProvenance[axis] === "string") provenance[axis] = value.labelProvenance[axis];
    }
    return { sampleId: value.sampleId, groupId: value.groupId, split: value.split, sha256: value.sha256, width: value.width, height: value.height, inputStatus: value.inputStatus, groundTruth: { ...value.groundTruth }, labelSource: value.labelSource, labelAvailability: available, labelProvenance: provenance };
  });
  const runs = input.runs.map((value: unknown) => { if (!record(value)) fail("invalid_run"); try { return exportVisionRun(value as unknown as VisionRunResult); } catch { return fail("invalid_run"); } });
  const runMap = new Map(runs.map((run) => [run.runId, run]));
  if (runMap.size !== runs.length || runs.some((run) => !sampleIds.has(run.sampleId))) fail("duplicate_or_unresolved_run");
  const preparations = input.preparations.map(normalizePreparation);
  const prepMap = new Map(preparations.map((prep) => [prep.id, prep]));
  if (prepMap.size !== preparations.length) fail("duplicate_preparation");
  const claimed = new Set<string>(); const batchIds = new Set<string>();
  const batches = input.batches.map((value: unknown): Batch => {
    if (!record(value) || !id(value.id, "batch") || batchIds.has(value.id) || !member(value.adapterId, VISION_ADAPTER_IDS) || !member(value.source, SOURCES) || !member(value.phase, PHASES) || !finite(value.repetitionN) || !Number.isInteger(value.repetitionN) || value.repetitionN < 1 || value.repetitionN > 3 || !Array.isArray(value.sampleIds) || !Array.isArray(value.runIds) || !member(value.state, ["running", "complete", "interrupted"]) || typeof value.startedAt !== "string" || !Number.isFinite(Date.parse(value.startedAt))) fail("invalid_batch");
    batchIds.add(value.id);
    const ids = value.sampleIds as unknown[]; const references = value.runIds as unknown[];
    if (!ids.every((key): key is string => typeof key === "string" && sampleIds.has(key)) || new Set(ids).size !== ids.length || !references.every((key): key is string => typeof key === "string" && runMap.has(key)) || new Set(references).size !== references.length) fail("invalid_batch_references");
    const uniquePhotos = new Set(ids.map((key) => samples.find((sample) => sample.sampleId === key)!.sha256));
    if (uniquePhotos.size !== ids.length) fail("duplicate_photo_in_batch");
    const cells = new Set<string>();
    for (const key of references) {
      const run = runMap.get(key)!;
      if (claimed.has(key) || !ids.includes(run.sampleId) || run.repetitionIndex > value.repetitionN || run.source !== value.source || run.phase !== value.phase || run.adapterId !== value.adapterId) fail("batch_run_relation_mismatch");
      const cell = `${run.repetitionIndex}:${run.sampleId}`;
      if (cells.has(cell)) fail("duplicate_sample_round_attempt");
      cells.add(cell); claimed.add(key);
    }
    const planned = ids.length * value.repetitionN;
    for (const [key, expected] of Object.entries({ sampleN: ids.length, plannedRunN: planned, attemptN: references.length, notAttemptedN: planned - references.length })) if (value[key] !== expected) fail("batch_denominator_mismatch");
    const prepareAttemptId = value.prepareAttemptId == null ? null : value.prepareAttemptId;
    if (prepareAttemptId !== null && (typeof prepareAttemptId !== "string" || !prepMap.has(prepareAttemptId) || prepMap.get(prepareAttemptId)!.source !== value.source || prepMap.get(prepareAttemptId)!.adapterId !== value.adapterId)) fail("batch_preparation_relation_mismatch");
    return { id: value.id, adapterId: value.adapterId, source: value.source, phase: value.phase, repetitionN: value.repetitionN, sampleIds: [...ids], runIds: [...references], state: value.state, startedAt: value.startedAt, prepareAttemptId, prepareLinkReason: prepareAttemptId ? null : "not_recorded", sampleN: ids.length, plannedRunN: planned, attemptN: references.length, notAttemptedN: planned - references.length };
  });
  return { exportVersion: "1.0.0", note: "normalized_for_evaluation", context: { deviceProfile: null, preparationState: null, currentPreparation: null, storageEstimate: null }, samples, runs, batches, preparations };
}
function runCondition(run: VisionRunResult): EvaluationCondition { return { adapterId: run.adapterId, source: run.source, phase: run.phase, profileVersion: run.profileVersion, promptHash: run.promptHash, modelRevision: run.modelRevision, runtime: { ...run.runtime }, deviceProfile: copyDevice(run.deviceProfile), inputPolicy: run.inputPolicy }; }
function prepCondition(prep: Preparation | undefined, batch: Batch): EvaluationCondition { return { adapterId: batch.adapterId, source: batch.source, phase: batch.phase, profileVersion: prep?.profileVersion ?? null, promptHash: prep?.promptHash ?? null, modelRevision: prep?.preparation?.modelRevision ?? null, runtime: prep?.preparation?.runtime ?? null, deviceProfile: copyDevice(prep?.deviceProfile ?? null), inputPolicy: prep?.preparation?.inputPolicy ?? null }; }
function conditionsFor(runs: readonly VisionRunResult[], prep: Preparation | undefined, batch: Batch): EvaluationCondition[] {
  const unique = new Map(runs.map((run) => { const condition = runCondition(run); return [canonical(condition), condition]; }));
  const prepared = prepCondition(prep, batch);
  if (unique.size === 0 || Object.values(prepared).every((value) => value !== null)) unique.set(canonical(prepared), prepared);
  return [...unique.values()];
}
function axisEvaluation(axis: VisionAxis, samples: readonly Sample[], runs: readonly VisionRunResult[], gate: EvaluationQualityGate) {
  const matrix: Record<ObservationValue, Record<Prediction, number>> = { yes: { yes: 0, no: 0, unknown: 0, error: 0 }, no: { yes: 0, no: 0, unknown: 0, error: 0 }, unknown: { yes: 0, no: 0, unknown: 0, error: 0 } };
  const truthN = { yes: 0, no: 0, unknown: 0 }; const notAttemptedByTruth = { yes: 0, no: 0, unknown: 0 };
  const bySample = new Map(runs.map((run) => [run.sampleId, run]));
  let missingLabelN = 0; let attemptedWithMissingLabelN = 0;
  for (const sample of samples) {
    const run = bySample.get(sample.sampleId);
    if (!sample.labelAvailability[axis]) { missingLabelN++; if (run) attemptedWithMissingLabelN++; continue; }
    const truth = sample.groundTruth[axis]; truthN[truth]++;
    if (!run) { notAttemptedByTruth[truth]++; continue; }
    const prediction: Prediction = run.runStatus !== "ok" ? "error" : run.observations![axis];
    matrix[truth][prediction]++;
  }
  const decidableN = truthN.yes + truthN.no;
  const answeredN = matrix.yes.yes + matrix.yes.no + matrix.no.yes + matrix.no.no;
  const correctN = matrix.yes.yes + matrix.no.no;
  const tp = matrix.yes.yes; const fp = matrix.no.yes; const fn = truthN.yes - tp;
  const blocked = gate.status === "complete" ? null : gate.reason;
  return { axis, truthN, missingLabelN, attemptedWithMissingLabelN, confusion: matrix, notAttemptedByTruth,
    unknownAttemptN: runs.filter((run) => run.runStatus === "ok" && run.observations![axis] === "unknown").length,
    unsupportedAttemptN: runs.filter((run) => !run.capabilities[axis]).length, errorAttemptN: runs.filter((run) => run.runStatus !== "ok").length,
    truePositiveN: tp, falsePositiveN: fp, falseNegativeN: fn,
    coverage: ratio(answeredN, decidableN, blocked), overallAgreement: ratio(correctN, decidableN, blocked), conditionalAgreement: ratio(correctN, answeredN, blocked),
    precision: ratio(tp, tp + fp, blocked), recall: ratio(tp, truthN.yes, blocked), f1: ratio(2 * tp, 2 * tp + fp + fn, blocked),
    unknownTruthAbstentionAgreement: ratio(matrix.unknown.unknown, truthN.unknown, blocked) };
}
function percentiles(metrics: readonly VisionMetric[], unavailableReason: string) {
  const values = metrics.filter((metric) => metric.status === "observed" && metric.value !== null).map((metric) => metric.value!).sort((a, b) => a - b);
  const percentile = (p: number) => { if (!values.length) return null; const rank = (values.length - 1) * p; const lower = Math.floor(rank); const upper = Math.ceil(rank); return values[lower]! + (values[upper]! - values[lower]!) * (rank - lower); };
  const reasons: Record<string, number> = {};
  for (const metric of metrics) if (metric.reason) { const key = code(metric.reason)!; reasons[key] = (reasons[key] ?? 0) + 1; }
  return { n: values.length, eligibleRunN: metrics.length, estimatedExcludedN: metrics.filter((metric) => metric.status === "estimated").length, unavailableN: metrics.filter((metric) => metric.status === "unavailable").length, reasonCounts: reasons, p50: percentile(0.5), p95: percentile(0.95), reason: values.length ? null : metrics.length ? "no_observed_values" : unavailableReason, method: "linear_interpolation_(n-1)*p", unit: "ms" };
}
function latencyGroups(conditions: readonly EvaluationCondition[], runs: readonly VisionRunResult[], plannedRunN: number | null, repetitionIndices: readonly number[]) {
  return conditions.map((condition) => {
    const matching = runs.filter((run) => canonical(runCondition(run)) === canonical(condition));
    const counts = statusCounts(matching); const eligible = condition.source === "actual" && condition.phase !== "warmup";
    const success = eligible ? matching.filter((run) => run.runStatus === "ok") : [];
    const timings = Object.fromEntries(LATENCY_KEYS.map((key) => [key, percentiles(success.map((run) => run.timings[key]), eligible ? "no_actual_successful_runs" : "fixture_or_warmup_excluded")])) as Record<typeof LATENCY_KEYS[number], ReturnType<typeof percentiles>>;
    const plan = conditions.length === 1 ? plannedRunN : null;
    return { condition, repetitionIndices: [...repetitionIndices], uniqueAttemptedSampleN: new Set(matching.map((run) => run.sampleId)).size, plannedRunN: plan, attemptN: matching.length, notAttemptedN: plan === null ? null : plan - matching.length, planReason: plan === null ? "no_single_condition_plan" : null, statusCounts: counts, failureN: matching.length - counts.ok, timeoutN: counts.timeout, cancelledN: counts.cancelled, actualSuccessN: success.length, eligible, timings };
  });
}
function qualityGate(batch: Batch, sampleN: number, availableLabelN: number, attemptN: number, conditions: readonly EvaluationCondition[], leakage: boolean, preparationFailed: boolean): EvaluationQualityGate {
  if (batch.source === "fixture") return { status: "excluded", reason: "fixture_not_evaluation" };
  if (batch.phase !== "evaluation") return { status: "excluded", reason: batch.phase === "warmup" ? "warmup_not_evaluation" : "preparation_not_evaluation" };
  if (leakage) return { status: "invalid", reason: "dataset_split_or_preparation_leakage" };
  if (sampleN === 0) return { status: "not_evaluated", reason: "no_samples" };
  if (availableLabelN === 0) return { status: "not_evaluated", reason: "no_available_ground_truth" };
  if (attemptN === 0 && preparationFailed) return { status: "not_evaluated", reason: "preparation_failed_no_attempts" };
  if (attemptN < sampleN) return { status: "incomplete", reason: "incomplete_round" };
  if (conditions.length !== 1 || Object.values(conditions[0]!).some((value) => value === null)) return { status: "invalid", reason: "mixed_or_unrecorded_conditions" };
  return { status: "complete", reason: null };
}
function cacheClassification(prep: Preparation) {
  if (!prep.preparation) return { kind: "unknown", reason: "no_prepared_asset_record" };
  const files = prep.preparation.assetMetrics.requestedFiles.filter((file) => !file.id.startsWith("runtime/"));
  if (!files.length || files.some((file) => file.source === "unknown")) return { kind: "unknown", reason: "model_file_sources_unobserved" };
  const cache = files.filter((file) => file.source === "cache").length;
  return { kind: cache === files.length ? "warm" : cache === 0 ? "cold" : "mixed", reason: "model_file_request_sources_runtime_files_excluded" };
}
function labelMetadata(samples: readonly Sample[]): EvaluationLabelMetadata {
  const sourceCounts = { human: 0, provided: 0, unlabelled: 0 };
  const axes = axisRecord<EvaluationLabelMetadata["axes"][VisionAxis]>({ availableN: 0, unavailableN: 0, unknownTruthN: 0, provenance: [] });
  let availableLabelN = 0; let fullyLabelledSampleN = 0; let fullHumanBeforeOutputN = 0;
  for (const sample of samples) {
    sourceCounts[sample.labelSource]++;
    availableLabelN += VISION_AXES.filter((axis) => sample.labelAvailability[axis]).length;
    if (VISION_AXES.every((axis) => sample.labelAvailability[axis])) fullyLabelledSampleN++;
    if (sample.labelSource === "human" && VISION_AXES.every((axis) => sample.labelAvailability[axis] && sample.labelProvenance[axis] === "human_visual_label_before_output")) fullHumanBeforeOutputN++;
  }
  for (const axis of VISION_AXES) axes[axis] = { availableN: samples.filter((sample) => sample.labelAvailability[axis]).length, unavailableN: samples.filter((sample) => !sample.labelAvailability[axis]).length, unknownTruthN: samples.filter((sample) => sample.labelAvailability[axis] && sample.groundTruth[axis] === "unknown").length, provenance: [...new Set(samples.map((sample) => sample.labelProvenance[axis]).filter((value) => value !== null))] };
  return { sampleRecordN: samples.length, availableLabelN, totalLabelSlots: samples.length * VISION_AXES.length, fullyLabelledSampleN, sourceCounts, fullHumanBeforeOutputN, fourAxisHumanReview: samples.length > 0 && fullHumanBeforeOutputN === samples.length ? "recorded_before_output" : "incomplete_or_unverified", studentQuality: "not_measured", axes };
}

/** Pure, deterministic aggregation: quality is never pooled across rounds. */
export function summarizeVisionExperiment(input: unknown) {
  const experiment = normalizeExperiment(input);
  const sampleMap = new Map(experiment.samples.map((sample) => [sample.sampleId, sample]));
  const runMap = new Map(experiment.runs.map((run) => [run.runId, run]));
  const prepMap = new Map(experiment.preparations.map((prep) => [prep.id, prep]));
  const groupSplits = new Map<string, Set<string>>(); const photoSplits = new Map<string, Set<string>>();
  for (const sample of experiment.samples) { for (const [map, key] of [[groupSplits, sample.groupId], [photoSplits, sample.sha256]] as const) { const splits = map.get(key) ?? new Set<string>(); splits.add(sample.split); map.set(key, splits); } }
  const splitLeakage = [...groupSplits.values(), ...photoSplits.values()].some((splits) => splits.size > 1);
  const preparedGroups = new Set<string>(); const preparedHashes = new Set<string>();
  for (const run of experiment.runs) if (run.phase !== "evaluation") { const sample = sampleMap.get(run.sampleId)!; preparedGroups.add(sample.groupId); preparedHashes.add(sample.sha256); }
  const batches = experiment.batches.map((batch) => {
    const samples = batch.sampleIds.map((key) => sampleMap.get(key)!); const runs = batch.runIds.map((key) => runMap.get(key)!);
    const conditions = conditionsFor(runs, batch.prepareAttemptId ? prepMap.get(batch.prepareAttemptId) : undefined, batch);
    const labels = labelMetadata(samples);
    const preparationOverlap = batch.phase === "evaluation" && samples.some((sample) => sample.split !== "evaluation" || preparedGroups.has(sample.groupId) || preparedHashes.has(sample.sha256));
    const rounds = Array.from({ length: batch.repetitionN }, (_, index) => {
      const repetitionIndex = index + 1; const matching = runs.filter((run) => run.repetitionIndex === repetitionIndex);
      const gate = qualityGate(batch, samples.length, labels.availableLabelN, matching.length, conditions, splitLeakage || preparationOverlap, batch.prepareAttemptId !== null && prepMap.get(batch.prepareAttemptId)?.status !== "ok");
      return { repetitionIndex, role: batch.phase !== "evaluation" ? "excluded" : repetitionIndex === 1 ? "primary" : "supplementary", sampleN: samples.length, sampleIds: [...batch.sampleIds], plannedRunN: samples.length, attemptN: matching.length, notAttemptedN: samples.length - matching.length, executionComplete: samples.length > 0 && matching.length === samples.length, statusCounts: statusCounts(matching), labelMetadata: labels, quality: { ...gate, scope: batch.source === "fixture" ? "fixture_contract_only" : "provided_sample_observations_only", axes: Object.fromEntries(VISION_AXES.map((axis) => [axis, axisEvaluation(axis, samples, matching, gate)])) as Record<VisionAxis, ReturnType<typeof axisEvaluation>> }, latencyByCondition: latencyGroups(conditions, matching, samples.length, [repetitionIndex]) };
    });
    const first = new Map(runs.filter((run) => run.repetitionIndex === 1).map((run) => [run.sampleId, run]));
    const repeatability = rounds.slice(1).map((round) => {
      const paired = runs.filter((run) => run.repetitionIndex === round.repetitionIndex && first.has(run.sampleId));
      return { repetitionIndex: round.repetitionIndex, pairedSampleN: paired.length, unpairedSampleN: samples.length - paired.length, changedStatusN: paired.filter((run) => run.runStatus !== first.get(run.sampleId)!.runStatus).length, axes: Object.fromEntries(VISION_AXES.map((axis) => { const comparable = paired.filter((run) => run.runStatus === "ok" && first.get(run.sampleId)!.runStatus === "ok"); return [axis, { comparableSampleN: comparable.length, changedObservationN: comparable.filter((run) => run.observations![axis] !== first.get(run.sampleId)!.observations![axis]).length }]; })) };
    });
    return { batchId: batch.id, adapterId: batch.adapterId, source: batch.source, phase: batch.phase, state: batch.state, prepareAttemptId: batch.prepareAttemptId, prepareLinkReason: batch.prepareLinkReason, conditions, sampleN: samples.length, plannedRunN: batch.plannedRunN, attemptN: runs.length, notAttemptedN: batch.notAttemptedN, statusCounts: statusCounts(runs), labelMetadata: labels, preparationOverlap, rounds, repeatability, latencyByCondition: latencyGroups(conditions, runs, batch.plannedRunN, rounds.map((round) => round.repetitionIndex)) };
  });
  const preparations = experiment.preparations.map((prep) => {
    const linked = experiment.batches.filter((batch) => batch.prepareAttemptId === prep.id);
    const runN = linked.reduce((total, batch) => total + batch.attemptN, 0); const planned = linked.reduce((total, batch) => total + batch.plannedRunN, 0);
    return { prepareAttemptId: prep.id, adapterId: prep.adapterId, source: prep.source, profileVersion: prep.profileVersion, promptHash: prep.promptHash, modelRevision: prep.preparation?.modelRevision ?? null, runtime: prep.preparation?.runtime ?? null, deviceProfile: copyDevice(prep.deviceProfile), status: prep.status, reasonCode: prep.reasonCode, prepareMs: { value: prep.prepareMs, status: "observed", reason: null } as VisionMetric, cacheRequested: prep.cacheRequested, assetSource: prep.assetSource, cacheClassification: cacheClassification(prep), cacheState: prep.preparation?.assetMetrics.cacheState ?? null, downloadBytes: prep.preparation ? copyMetric(prep.preparation.assetMetrics.downloadBytes) : { value: null, status: "unavailable", reason: "preparation_failed_asset_measurement_not_recorded" } as VisionMetric, fileBytesEstimate: prep.preparation ? copyMetric(prep.preparation.assetMetrics.fileBytesEstimate) : null, memoryMetrics: prep.preparation ? { javascriptHeapBytes: copyMetric(prep.preparation.memoryMetrics.javascriptHeapBytes), gpuBytes: copyMetric(prep.preparation.memoryMetrics.gpuBytes) } : null, linkedBatchIds: linked.map((batch) => batch.id), attemptN: runN, zeroRun: runN === 0, plannedRunN: linked.length ? planned : null, notAttemptedN: linked.length ? planned - runN : null, planReason: linked.length ? null : "no_batch_plan" };
  });
  const assigned = new Set(experiment.batches.flatMap((batch) => batch.runIds)); const unassigned = experiment.runs.filter((run) => !assigned.has(run.runId));
  const unassignedConditions = [...new Map(unassigned.map((run) => { const condition = runCondition(run); return [canonical(condition), condition]; })).values()];
  return { summaryVersion: "1.0.0", inputExportVersion: experiment.exportVersion, dataset: { sampleN: new Set(experiment.samples.map((sample) => sample.sha256)).size, sampleRecordN: experiment.samples.length, preparationN: experiment.samples.filter((sample) => sample.split === "preparation").length, evaluationN: experiment.samples.filter((sample) => sample.split === "evaluation").length, splitLeakage, labelMetadata: labelMetadata(experiment.samples) }, batches, preparations, unassignedRuns: { attemptN: unassigned.length, statusCounts: statusCounts(unassigned), runIds: unassigned.map((run) => run.runId), quality: "not_evaluated", reason: unassigned.length ? "missing_batch_plan" : null, latencyByCondition: latencyGroups(unassignedConditions, unassigned, null, [...new Set(unassigned.map((run) => run.repetitionIndex))].sort((a, b) => a - b)) }, limitations: ["1회차 품질과 2·3회차 보조 품질을 합산하지 않음. 반복 실행은 독립 사진이 아님.", "labelAvailability=false는 사람의 unknown 정답으로 계산하지 않음.", "제공 출처 부분 라벨·사람 검토 미완료는 네 축 학생 서비스 품질 근거가 아님. 학생 표본·태블릿·발열·배터리는 미측정.", "fixture·preparation·warmup은 실제 고정 평가 품질과 구분. 성공 actual의 observed 지연만 p50/p95에 사용.", "p50/p95는 (n-1)*p 선형 보간이며 성공 측정 N 및 실패·취소·미시작 N과 함께 해석.", "cold/warm은 runtime 파일을 제외한 모델 파일 요청 출처이며 캐시 존재나 준비 시간만으로 RAM 상태를 추정하지 않음."] };
}
export type VisionEvaluationSummary = ReturnType<typeof summarizeVisionExperiment>;

/** Presentation text uses only normalized summary fields, never raw model text. */
export function renderVisionEvaluationMarkdown(summary: VisionEvaluationSummary): string {
  const cell = (value: unknown) => String(value ?? "N/A").replaceAll("|", "\\|").replace(/[\r\n]/g, " ").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
  const metric = (value: EvaluationRatio) => value.value === null ? `N/A (${cell(value.reason)})` : `${(value.value * 100).toFixed(1)}% (${value.numerator}/${value.denominator})`;
  const lines = ["# 웹 로컬 Vision 실험 요약", "", `고유 사진 ${summary.dataset.sampleN}장 / 입력 기록 ${summary.dataset.sampleRecordN}장. 학생 서비스 품질: 미측정.`, `제공된 축 정답 ${summary.dataset.labelMetadata.availableLabelN}/${summary.dataset.labelMetadata.totalLabelSlots}; 출력 전 사람의 네 축 검토 ${summary.dataset.labelMetadata.fullHumanBeforeOutputN}장.`, "", "| 후보 | source / phase | batch | 회차 | sampleN | planned | attempt | notAttempted | 실행 완료 | 참고 축 품질 상태 |", "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"];
  for (const batch of summary.batches) for (const round of batch.rounds) lines.push(`| ${cell(batch.adapterId)} | ${batch.source} / ${batch.phase} | ${cell(batch.batchId)} | ${round.repetitionIndex} (${round.role}) | ${round.sampleN} | ${round.plannedRunN} | ${round.attemptN} | ${round.notAttemptedN} | ${round.executionComplete} | ${round.quality.status} ${cell(round.quality.reason)} |`);
  for (const batch of summary.batches) {
    lines.push("", `## ${cell(batch.adapterId)} · ${cell(batch.batchId)}`, "", "조건: `" + cell(JSON.stringify(batch.conditions)) + "`", "", `정답 검토: ${batch.labelMetadata.fourAxisHumanReview}; provided ${batch.labelMetadata.sourceCounts.provided}장; 제공된 축 정답 ${batch.labelMetadata.availableLabelN}/${batch.labelMetadata.totalLabelSlots}; 출력 전 사람의 네 축 검토 ${batch.labelMetadata.fullHumanBeforeOutputN}장.`, "", "| 회차 | 축 | 정답 yes/no/unknown | 정답 없음 | coverage | 전체 일치 | 조건부 일치 | precision | recall | F1 | 보류 일치 |", "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |");
    for (const round of batch.rounds) for (const axis of VISION_AXES) { const result = round.quality.axes[axis]; lines.push(`| ${round.repetitionIndex} | ${axis} | ${result.truthN.yes}/${result.truthN.no}/${result.truthN.unknown} | ${result.missingLabelN} | ${metric(result.coverage)} | ${metric(result.overallAgreement)} | ${metric(result.conditionalAgreement)} | ${metric(result.precision)} | ${metric(result.recall)} | ${metric(result.f1)} | ${metric(result.unknownTruthAbstentionAgreement)} |`); }
    for (const round of batch.rounds) lines.push("", `회차 ${round.repetitionIndex} 상태/혼동표:`, "", "```json", JSON.stringify({ statusCounts: round.statusCounts, axes: Object.fromEntries(VISION_AXES.map((axis) => [axis, { confusion: round.quality.axes[axis].confusion, notAttemptedByTruth: round.quality.axes[axis].notAttemptedByTruth, unsupportedAttemptN: round.quality.axes[axis].unsupportedAttemptN, unknownAttemptN: round.quality.axes[axis].unknownAttemptN, errorAttemptN: round.quality.axes[axis].errorAttemptN }])) }, null, 2), "```");
    lines.push("", "| 지연 조건 source/phase | 회차 | 구간 | 성공 actual N | observed N | p50 ms | p95 ms | 실패 | 취소 | 미시작 |", "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |");
    for (const group of batch.latencyByCondition) for (const key of LATENCY_KEYS) { const stats = group.timings[key]; lines.push(`| ${group.condition.source}/${group.condition.phase} ${cell(group.condition.profileVersion)} | ${group.repetitionIndices.join(",")} | ${key} | ${group.actualSuccessN} | ${stats.n} | ${cell(stats.p50 ?? stats.reason)} | ${cell(stats.p95 ?? stats.reason)} | ${group.failureN} | ${group.cancelledN} | ${cell(group.notAttemptedN)} |`); }
  }
  lines.push("", "## 모델 준비", "", "| 후보 | source | 준비 ID | 프로파일 | 상태 | 캐시 | 준비 ms | 전송 bytes/status | 실행 N | 예정/미시작 | 사유 |", "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |");
  for (const prep of summary.preparations) lines.push(`| ${prep.adapterId} | ${prep.source} | ${cell(prep.prepareAttemptId)} | ${cell(prep.profileVersion)} | ${prep.status} | ${prep.cacheClassification.kind} | ${prep.prepareMs.value} | ${cell(prep.downloadBytes.value)}/${prep.downloadBytes.status} | ${prep.attemptN} | ${cell(prep.plannedRunN)}/${cell(prep.notAttemptedN)} | ${cell(prep.reasonCode ?? prep.planReason)} |`);
  lines.push("", `batch 계획 없는 시도: ${summary.unassignedRuns.attemptN}; 품질 미평가.`, "", ...summary.limitations.map((item) => `- ${item}`), "");
  return lines.join("\n");
}
