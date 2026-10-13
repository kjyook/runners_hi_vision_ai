import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { mkdtemp, readFile, writeFile, rm, symlink, link, stat } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { VISION_PROFILE, VISION_RUN_STATUSES, axisRecord, observed, estimated, unavailable } from "@runners-high/contracts";
import { EvaluationInputError, summarizeVisionExperiment, renderVisionEvaluationMarkdown } from "./evaluation.ts";

const device = { browser: "test-browser", platform: "test-platform", hardwareConcurrency: 4, deviceMemoryGB: estimated(8, "coarse_hint"), webgpu: { status: "available", features: ["shader-f16"], limits: { maxBufferSize: 2 ** 30 } } };
const baseRuntime = { name: "synthetic-runtime", version: "1", device: "webgpu", dtype: "q4f16" };
const assets = { fileBytesEstimate: estimated(10, "reference_only"), downloadBytes: observed(10), cacheState: "empty", requestedFiles: [{ id: "weights.onnx", bytes: observed(10), source: "network" }] };
const memory = { javascriptHeapBytes: unavailable("not_measured"), gpuBytes: unavailable("not_measured") };
const sha = (value) => createHash("sha256").update(String(value)).digest("hex");
function sample(index, truth = "yes", patch = {}) {
  return { sampleId: `sample-${index}`, groupId: `group-${index}`, sha256: sha(index), split: "evaluation", width: 640, height: 480, inputStatus: "ok", groundTruth: { ...axisRecord("unknown"), person_visible: truth }, labelSource: "provided", labelAvailability: { ...axisRecord(false), person_visible: true }, labelProvenance: { ...axisRecord(null), person_visible: "provided_public_reference" }, ...patch };
}
function run(index, sampleId, prediction = "yes", patch = {}) {
  const status = patch.runStatus ?? "ok";
  return { schemaVersion: "1.0.0", profileVersion: VISION_PROFILE.version, promptHash: VISION_PROFILE.promptHash, runId: `run-${index}`, sampleId, repetitionIndex: 1, phase: "evaluation", startedAt: "2026-10-11T01:00:00.000Z", source: "actual", adapterId: "small-vlm", modelRevision: "test-pinned-revision", runtime: baseRuntime, deviceProfile: device, runStatus: status, observations: status === "ok" ? { ...axisRecord("unknown"), person_visible: prediction } : null, reasonCode: status === "ok" ? null : status, reasonCodes: axisRecord(null), evidence: axisRecord(null), capabilities: axisRecord(true), inputPolicy: "test-fixed-input-policy", timings: { prepareMs: observed(1), preprocessMs: observed(1), inferenceMs: observed(10), postprocessMs: observed(1), endToEndMs: observed(12) }, assetMetrics: assets, memoryMetrics: memory, ...patch };
}
function batch(index, samples, runs, patch = {}) {
  const repetitionN = patch.repetitionN ?? 1;
  return { id: `batch-${index}`, adapterId: runs[0]?.adapterId ?? "small-vlm", source: runs[0]?.source ?? "actual", phase: runs[0]?.phase ?? "evaluation", repetitionN, sampleIds: samples.map((item) => item.sampleId), startedAt: "2026-10-11T01:00:00.000Z", runIds: runs.map((item) => item.runId), state: runs.length === samples.length * repetitionN ? "complete" : "interrupted", prepareAttemptId: null, prepareLinkReason: "not_recorded", sampleN: samples.length, plannedRunN: samples.length * repetitionN, attemptN: runs.length, notAttemptedN: samples.length * repetitionN - runs.length, ...patch };
}
function prep(index, patch = {}) {
  return { id: `prepare-${index}`, adapterId: "small-vlm", source: "actual", startedAt: "2026-10-11T00:59:00.000Z", prepareMs: 32, status: "ok", reasonCode: null, cacheRequested: true, assetSource: "local-mirror", deviceProfile: device, profileVersion: VISION_PROFILE.version, promptHash: VISION_PROFILE.promptHash, preparation: { modelRevision: "test-pinned-revision", runtime: baseRuntime, capabilities: axisRecord(true), assetMetrics: assets, memoryMetrics: memory, inputPolicy: "test-fixed-input-policy" }, ...patch };
}
function experiment(samples = [], runs = [], batches = [batch(1, samples, runs)], preparations = []) { return { exportVersion: "1.0.0", note: "synthetic_contract_fixture", context: { deviceProfile: device, preparationState: "ready", currentPreparation: null, storageEstimate: null }, samples, runs, batches, preparations }; }
const person = (summary, batchIndex = 0, roundIndex = 0) => summary.batches[batchIndex].rounds[roundIndex].quality.axes.person_visible;
const totalStatus = (counts) => Object.values(counts).reduce((total, n) => total + n, 0);

test("availability=false is missing truth, while an available unknown has a separate abstention denominator", () => {
  const samples = [sample(1), sample(2, "unknown", { labelAvailability: axisRecord(false) }), sample(3, "unknown")];
  const runs = [run(1, "sample-1"), run(2, "sample-2", "unknown"), run(3, "sample-3", "unknown")];
  const summary = summarizeVisionExperiment(experiment(samples, runs));
  const axis = person(summary);
  assert.deepEqual(axis.truthN, { yes: 1, no: 0, unknown: 1 });
  assert.equal(axis.missingLabelN, 1);
  assert.equal(axis.confusion.unknown.unknown, 1);
  assert.equal(axis.overallAgreement.denominator, 1);
  assert.equal(axis.overallAgreement.value, 1);
  assert.equal(axis.unknownTruthAbstentionAgreement.value, 1);
  assert.equal(summary.dataset.labelMetadata.fourAxisHumanReview, "incomplete_or_unverified");
  assert.equal(summary.dataset.labelMetadata.studentQuality, "not_measured");
  assert.equal(summary.dataset.labelMetadata.availableLabelN, 2);
  assert.equal(summary.dataset.labelMetadata.totalLabelSlots, 12);
  assert.equal(summary.dataset.labelMetadata.fullyLabelledSampleN, 0);
  assert.equal(summary.batches[0].rounds[0].labelMetadata.axes.person_visible.availableN, 2);
  assert.equal(summary.batches[0].rounds[0].labelMetadata.axes.head_down.availableN, 0);
  assert.equal(summary.batches[0].rounds[0].executionComplete, true);
});

test("completed inference without any available truth is not evaluated and cannot look like completed quality", () => {
  const samples = [sample(1, "unknown", { labelSource: "unlabelled", labelAvailability: axisRecord(false), labelProvenance: axisRecord(null) })];
  const runs = [run(1, "sample-1")];
  const summary = summarizeVisionExperiment(experiment(samples, runs, [batch(1, samples, runs, { repetitionN: 2 })]));
  const rounds = summary.batches[0].rounds;
  assert.deepEqual(rounds.map((round) => [round.executionComplete, round.attemptN, round.notAttemptedN, round.quality.status, round.quality.reason]), [[true, 1, 0, "not_evaluated", "no_available_ground_truth"], [false, 0, 1, "not_evaluated", "no_available_ground_truth"]]);
  for (const labels of [summary.dataset.labelMetadata, summary.batches[0].labelMetadata, ...rounds.map((round) => round.labelMetadata)]) {
    assert.equal(labels.availableLabelN, 0); assert.equal(labels.totalLabelSlots, 4);
    assert.equal(labels.fullyLabelledSampleN, 0); assert.equal(labels.fullHumanBeforeOutputN, 0);
  }
  for (const round of rounds) for (const axis of Object.values(round.quality.axes)) {
    assert.deepEqual(axis.truthN, { yes: 0, no: 0, unknown: 0 });
    for (const key of ["coverage", "overallAgreement", "conditionalAgreement", "precision", "recall", "f1", "unknownTruthAbstentionAgreement"]) {
      assert.equal(axis[key].value, null); assert.equal(axis[key].reason, "no_available_ground_truth");
    }
  }
  assert.equal(renderVisionEvaluationMarkdown(summary).includes("출력 전 사람의 네 축 검토 0장"), true);
});

test("available four-axis labels distinguish provided references from recorded human review without claiming student quality", () => {
  const reviewed = sample(1, "unknown", { labelSource: "human", labelAvailability: axisRecord(true), labelProvenance: axisRecord("human_visual_label_before_output") });
  const provided = sample(2, "unknown", { labelAvailability: axisRecord(true), labelProvenance: axisRecord("provided_public_reference") });
  const partial = sample(3, "unknown", { labelSource: "human", labelProvenance: { ...axisRecord(null), person_visible: "human_visual_label_before_output" } });
  const samples = [reviewed, provided, partial]; const runs = samples.map((item, index) => run(index + 1, item.sampleId, "unknown"));
  const summary = summarizeVisionExperiment(experiment(samples, runs)); const round = summary.batches[0].rounds[0];
  assert.equal(round.quality.status, "complete");
  assert.equal(round.quality.scope, "provided_sample_observations_only");
  assert.equal(round.labelMetadata.availableLabelN, 9); assert.equal(round.labelMetadata.totalLabelSlots, 12);
  assert.equal(round.labelMetadata.fullyLabelledSampleN, 2); assert.equal(round.labelMetadata.fullHumanBeforeOutputN, 1);
  assert.equal(round.labelMetadata.fourAxisHumanReview, "incomplete_or_unverified");
  assert.equal(round.labelMetadata.studentQuality, "not_measured");
  const single = summarizeVisionExperiment(experiment([reviewed], [runs[0]]));
  assert.equal(single.dataset.labelMetadata.fourAxisHumanReview, "recorded_before_output");
  assert.equal(single.dataset.labelMetadata.fullHumanBeforeOutputN, 1);
  assert.equal(single.dataset.labelMetadata.studentQuality, "not_measured");
  assert.equal(person(single).unknownTruthAbstentionAgreement.value, 1);
  assert.equal(person(single).overallAgreement.value, null);
});

test("abstention, unsupported axes, errors and cancellations remain in quality and recall denominators", () => {
  const truths = ["yes", "yes", "yes", "no", "no", "no", "unknown", "unknown"];
  const samples = truths.map((truth, index) => sample(index + 1, truth));
  const predictions = ["yes", "unknown", null, "no", "yes", "unknown", "unknown", null];
  const runs = predictions.map((prediction, index) => run(index + 1, samples[index].sampleId, prediction, index === 2 ? { runStatus: "cancelled" } : index === 7 ? { runStatus: "invalid_output" } : index === 1 ? { capabilities: { ...axisRecord(true), person_visible: false }, reasonCodes: { ...axisRecord(null), person_visible: "unsupported_observation" } } : {}));
  const summary = summarizeVisionExperiment(experiment(samples, runs)); const axis = person(summary);
  assert.equal(summary.batches[0].attemptN, 8);
  assert.equal(totalStatus(summary.batches[0].statusCounts), 8);
  assert.equal(axis.coverage.value, 3 / 6);
  assert.equal(axis.overallAgreement.value, 2 / 6);
  assert.equal(axis.conditionalAgreement.value, 2 / 3);
  assert.equal(axis.precision.value, 1 / 2);
  assert.equal(axis.recall.value, 1 / 3);
  assert.equal(axis.f1.value, 2 / 5);
  assert.equal(axis.falseNegativeN, 2);
  assert.equal(axis.unknownTruthAbstentionAgreement.value, 1 / 2);
  assert.equal(axis.errorAttemptN, 2);
  assert.equal(axis.unknownAttemptN, 3);
  assert.equal(axis.unsupportedAttemptN, 1);
  assert.equal(axis.confusion.yes.error, 1);
});

test("partially and wholly unstarted rounds are incomplete and cannot publish final quality scores", () => {
  const samples = [sample(1), sample(2, "no")]; const runs = [run(1, "sample-1")];
  const summary = summarizeVisionExperiment(experiment(samples, runs, [batch(1, samples, runs, { repetitionN: 2 })]));
  assert.deepEqual(summary.batches[0].rounds.map((round) => [round.attemptN, round.notAttemptedN, round.quality.status]), [[1, 1, "incomplete"], [0, 2, "incomplete"]]);
  for (const round of summary.batches[0].rounds) {
    for (const key of ["coverage", "overallAgreement", "conditionalAgreement", "precision", "recall", "f1", "unknownTruthAbstentionAgreement"]) {
      assert.equal(round.quality.axes.person_visible[key].value, null);
      assert.equal(round.quality.axes.person_visible[key].reason, "incomplete_round");
    }
    assert.equal(totalStatus(round.statusCounts), round.attemptN);
  }
  assert.deepEqual(person(summary).notAttemptedByTruth, { yes: 0, no: 1, unknown: 0 });
});

test("zero denominators stay null, including no samples and no positive/yes predictions", () => {
  const empty = summarizeVisionExperiment(experiment());
  assert.equal(empty.batches[0].rounds[0].quality.reason, "no_samples");
  assert.equal(empty.batches[0].rounds[0].executionComplete, false);
  const samples = [sample(1, "no")]; const runs = [run(1, "sample-1", "no")];
  const axis = person(summarizeVisionExperiment(experiment(samples, runs)));
  assert.equal(axis.precision.value, null); assert.equal(axis.precision.reason, "zero_denominator");
  assert.equal(axis.recall.value, null); assert.equal(axis.recall.reason, "zero_denominator");
  assert.equal(axis.f1.value, null); assert.equal(axis.f1.reason, "zero_denominator");
  assert.equal(axis.overallAgreement.value, 1);
});

test("three rounds retain two independent photos, one primary table and two supplementary tables", () => {
  const samples = [sample(1), sample(2, "no")];
  const runs = [run(1, "sample-1"), run(2, "sample-2", "no"), run(3, "sample-1", "unknown", { repetitionIndex: 2 }), run(4, "sample-2", null, { repetitionIndex: 2, runStatus: "timeout" }), run(5, "sample-1", "no", { repetitionIndex: 3 }), run(6, "sample-2", "no", { repetitionIndex: 3 })];
  const summary = summarizeVisionExperiment(experiment(samples, runs, [batch(1, samples, runs, { repetitionN: 3 })]));
  const result = summary.batches[0];
  assert.equal(result.sampleN, 2); assert.equal(result.plannedRunN, 6); assert.equal(result.attemptN, 6);
  assert.deepEqual(result.rounds.map((round) => round.role), ["primary", "supplementary", "supplementary"]);
  assert.deepEqual(result.rounds.map((round) => round.quality.axes.person_visible.overallAgreement.value), [1, 0, 1 / 2]);
  assert.equal(result.repeatability[0].changedStatusN, 1);
  assert.equal(result.repeatability[0].axes.person_visible.comparableSampleN, 1);
  assert.equal(result.repeatability[1].axes.person_visible.changedObservationN, 1);
  assert.equal(Object.hasOwn(result, "overallAgreement"), false);
});

test("source and phases are separated; warmup and fixture latency never enter actual success percentiles", () => {
  const samples = [sample(1), sample(2, "yes", { split: "preparation" }), sample(3, "yes", { split: "preparation" }), sample(4)];
  const runs = [run(1, "sample-1"), run(2, "sample-2", "yes", { phase: "preparation" }), run(3, "sample-3", "yes", { phase: "warmup" }), run(4, "sample-4", "yes", { source: "fixture", runtime: { ...baseRuntime, device: "fixture" } })];
  const batches = runs.map((item, index) => batch(index + 1, [samples[index]], [item]));
  const summary = summarizeVisionExperiment(experiment(samples, runs, batches));
  assert.equal(summary.batches[0].rounds[0].quality.status, "complete");
  assert.equal(summary.batches[1].rounds[0].quality.reason, "preparation_not_evaluation");
  assert.equal(summary.batches[2].rounds[0].quality.reason, "warmup_not_evaluation");
  assert.equal(summary.batches[3].rounds[0].quality.scope, "fixture_contract_only");
  assert.equal(summary.batches[3].rounds[0].quality.status, "excluded");
  assert.equal(summary.batches[3].rounds[0].quality.reason, "fixture_not_evaluation");
  assert.equal(summary.batches[2].latencyByCondition[0].timings.inferenceMs.n, 0);
  assert.equal(summary.batches[3].latencyByCondition[0].timings.inferenceMs.p50, null);
  assert.equal(summary.batches[3].latencyByCondition[0].timings.inferenceMs.reason, "fixture_or_warmup_excluded");
});

test("labelled evaluation fixtures retain execution counts but never publish observation quality scores", () => {
  const samples = [sample(1, "yes", { labelSource: "human", labelAvailability: axisRecord(true), labelProvenance: axisRecord("human_visual_label_before_output") })];
  const runs = [run(1, "sample-1", "yes", { source: "fixture", runtime: { ...baseRuntime, device: "fixture" } })];
  const summary = summarizeVisionExperiment(experiment(samples, runs)); const round = summary.batches[0].rounds[0];
  assert.equal(round.executionComplete, true); assert.equal(round.attemptN, 1); assert.equal(round.statusCounts.ok, 1);
  assert.equal(round.labelMetadata.fullHumanBeforeOutputN, 1); assert.equal(round.labelMetadata.availableLabelN, 4);
  assert.equal(round.quality.status, "excluded"); assert.equal(round.quality.reason, "fixture_not_evaluation");
  assert.equal(round.quality.scope, "fixture_contract_only");
  for (const axis of Object.values(round.quality.axes)) for (const key of ["coverage", "overallAgreement", "conditionalAgreement", "precision", "recall", "f1", "unknownTruthAbstentionAgreement"]) {
    assert.equal(axis[key].value, null); assert.equal(axis[key].reason, "fixture_not_evaluation");
  }
  assert.equal(person(summary).confusion.yes.yes, 1);
  assert.equal(summary.batches[0].latencyByCondition[0].timings.inferenceMs.n, 0);
});

test("different prompt/model/runtime/device conditions cannot share quality or a latency pool", () => {
  const samples = Array.from({ length: 5 }, (_, index) => sample(index + 1));
  const runs = [run(1, "sample-1"), run(2, "sample-2", "yes", { profileVersion: "another-profile", promptHash: sha("another-prompt") }), run(3, "sample-3", "yes", { modelRevision: "different-revision" }), run(4, "sample-4", "yes", { runtime: { ...baseRuntime, dtype: "q8" } }), run(5, "sample-5", "yes", { deviceProfile: { ...device, platform: "another-device" } })];
  const summary = summarizeVisionExperiment(experiment(samples, runs)); const result = summary.batches[0];
  assert.equal(result.conditions.length, 5);
  assert.equal(result.rounds[0].quality.reason, "mixed_or_unrecorded_conditions");
  assert.equal(person(summary).overallAgreement.value, null);
  assert.equal(result.latencyByCondition.length, 5);
  assert.equal(result.latencyByCondition.every((group) => group.timings.inferenceMs.n === 1 && group.plannedRunN === null), true);
});

test("successful observed actual latency excludes estimates, unavailable metrics and failure timings", () => {
  const samples = Array.from({ length: 6 }, (_, index) => sample(index + 1));
  const metrics = [observed(10), observed(20), observed(40), estimated(999, "estimate_only"), unavailable("not_available"), observed(5000)];
  const runs = metrics.map((inferenceMs, index) => run(index + 1, samples[index].sampleId, "yes", { ...(index === 5 ? { runStatus: "timeout", observations: null, reasonCode: "timeout" } : {}), timings: { prepareMs: observed(1), preprocessMs: observed(1), inferenceMs, postprocessMs: observed(1), endToEndMs: observed(12) } }));
  const summary = summarizeVisionExperiment(experiment(samples, runs)); const group = summary.batches[0].latencyByCondition[0];
  assert.equal(group.actualSuccessN, 5); assert.equal(group.failureN, 1); assert.equal(group.timeoutN, 1);
  assert.equal(group.timings.inferenceMs.n, 3);
  assert.equal(group.timings.inferenceMs.p50, 20);
  assert.equal(group.timings.inferenceMs.p95, 38);
  assert.equal(group.timings.inferenceMs.estimatedExcludedN, 1);
  assert.equal(group.timings.inferenceMs.unavailableN, 1);
  assert.equal(group.timings.inferenceMs.reasonCounts.estimate_only, 1);
});

test("cold, warm, mixed and failed zero-run preparations stay separate with their missing plan reasons", () => {
  const warmAssets = { ...assets, cacheState: "present", requestedFiles: [{ ...assets.requestedFiles[0], source: "cache" }, { id: "runtime/ort.wasm", bytes: observed(8), source: "network" }] };
  const mixedAssets = { ...assets, cacheState: "mixed", requestedFiles: [{ ...assets.requestedFiles[0], source: "cache" }, { id: "second.onnx", bytes: observed(8), source: "network" }] };
  const preparations = [prep(1), prep(2, { preparation: { ...prep(2).preparation, assetMetrics: warmAssets } }), prep(3, { preparation: { ...prep(3).preparation, assetMetrics: mixedAssets } }), prep(4, { status: "load_error", reasonCode: "load_error", preparation: null })];
  const samples = [sample(1)];
  const input = experiment(samples, [], [batch(1, samples, [], { prepareAttemptId: "prepare-4", prepareLinkReason: null })], preparations);
  const summary = summarizeVisionExperiment(input);
  assert.deepEqual(summary.preparations.map((entry) => entry.cacheClassification.kind), ["cold", "warm", "mixed", "unknown"]);
  assert.equal(summary.preparations[3].zeroRun, true);
  assert.equal(summary.preparations[3].plannedRunN, 1);
  assert.equal(summary.preparations[3].notAttemptedN, 1);
  assert.equal(summary.preparations[0].plannedRunN, null);
  assert.equal(summary.preparations[0].planReason, "no_batch_plan");
  assert.equal(summary.preparations[3].downloadBytes.value, null);
  assert.equal(summary.batches[0].rounds[0].quality.reason, "preparation_failed_no_attempts");
});

test("known preparation exposure and group/split leakage block evaluation scores", () => {
  const samples = [sample(1), sample(2, "yes", { groupId: "group-1" })];
  const runs = [run(1, "sample-1", "yes", { phase: "warmup" }), run(2, "sample-2")];
  const summary = summarizeVisionExperiment(experiment(samples, runs, [batch(1, [samples[0]], [runs[0]]), batch(2, [samples[1]], [runs[1]])]));
  assert.equal(summary.dataset.splitLeakage, false);
  assert.equal(summary.batches[1].preparationOverlap, true);
  assert.equal(person(summary, 1).overallAgreement.value, null);
  assert.equal(summary.batches[1].rounds[0].quality.reason, "dataset_split_or_preparation_leakage");
  const split = summarizeVisionExperiment(experiment([samples[0], { ...samples[1], split: "preparation" }], [runs[1]], [batch(1, [samples[1]], [runs[1]])]));
  assert.equal(split.dataset.splitLeakage, true);
});

test("unlinked runs remain visible with conditions and counts but cannot invent a batch plan or quality", () => {
  const samples = [sample(1)]; const runs = [run(1, "sample-1", null, { runStatus: "cancelled" })];
  const summary = summarizeVisionExperiment(experiment(samples, runs, []));
  assert.equal(summary.unassignedRuns.attemptN, 1);
  assert.equal(summary.unassignedRuns.statusCounts.cancelled, 1);
  assert.equal(summary.unassignedRuns.reason, "missing_batch_plan");
  assert.equal(summary.unassignedRuns.latencyByCondition[0].plannedRunN, null);
});

test("contradictory denominators, duplicate cells and invalid relations fail instead of silently changing N", () => {
  const samples = [sample(1)]; const runs = [run(1, "sample-1")];
  const input = experiment(samples, runs);
  assert.throws(() => summarizeVisionExperiment({ ...input, batches: [{ ...input.batches[0], attemptN: 0 }] }), (error) => error instanceof EvaluationInputError && error.code === "batch_denominator_mismatch");
  const duplicate = [runs[0], run(2, "sample-1")];
  assert.throws(() => summarizeVisionExperiment(experiment(samples, duplicate, [batch(1, samples, duplicate)])), /duplicate_sample_round_attempt/);
  assert.throws(() => summarizeVisionExperiment({ ...input, runs: [runs[0], runs[0]] }), /duplicate_or_unresolved_run/);
  assert.throws(() => summarizeVisionExperiment({ ...input, batches: [{ ...input.batches[0], phase: "preparation" }] }), /batch_run_relation_mismatch/);
  assert.throws(() => summarizeVisionExperiment(experiment([sample(1), sample(2, "yes", { sha256: sha(1) })], [])), /duplicate_photo_in_batch/);
});

test("summary is deterministic, does not mutate input and omits photo/name/raw-generation fields", () => {
  const samples = [{ ...sample(1), filename: "PRIVATE-STUDENT.png", image: "PRIVATE-PIXELS" }];
  const runs = [{ ...run(1, "sample-1"), rawOutput: "PRIVATE-GENERATION", filename: "PRIVATE-STUDENT.png" }];
  const preparation = prep(1, { filename: "PRIVATE-PREP-NAME", preparation: { ...prep(1).preparation, runtime: { ...baseRuntime, filename: "PRIVATE-RUNTIME-NAME" }, rawOutput: "PRIVATE-PREP-TEXT" } });
  const input = experiment(samples, runs, [batch(1, samples, runs, { prepareAttemptId: "prepare-1", prepareLinkReason: null })], [preparation]); const original = JSON.stringify(input);
  const summary = summarizeVisionExperiment(input);
  assert.deepEqual(summarizeVisionExperiment(input), summary);
  assert.equal(JSON.stringify(input), original);
  assert.equal(JSON.stringify(summary).includes("PRIVATE"), false);
  assert.equal(renderVisionEvaluationMarkdown(summary).includes("PRIVATE"), false);
  assert.equal(renderVisionEvaluationMarkdown(summary).includes("1회차"), true);
  assert.equal(totalStatus(summary.batches[0].rounds[0].statusCounts), 1);
  assert.deepEqual(Object.keys(summary.batches[0].statusCounts), [...VISION_RUN_STATUSES]);
});

test("CLI emits summary JSON and Markdown files, preserves input, and refuses in-place output", async () => {
  const directory = await mkdtemp(join(tmpdir(), "vision-evaluation-test-"));
  try {
    const samples = [sample(1)]; const runs = [run(1, "sample-1")];
    const input = join(directory, "input with spaces.json"); const output = join(directory, "result with spaces.md");
    const original = JSON.stringify(experiment(samples, runs)); await writeFile(input, original);
    const cli = fileURLToPath(new globalThis.URL("../../../scripts/vision/summarize.mjs", import.meta.url));
    const execute = promisify(execFile);
    const result = await execute(globalThis.process.execPath, ["--experimental-transform-types", cli, input]);
    assert.equal(JSON.parse(result.stdout).batches[0].attemptN, 1);
    await execute(globalThis.process.execPath, ["--experimental-transform-types", cli, input, "--format", "markdown", "--output", output]);
    assert.equal((await readFile(output, "utf8")).includes("웹 로컬 Vision 실험 요약"), true);
    assert.equal(await readFile(input, "utf8"), original);
    await assert.rejects(execute(globalThis.process.execPath, ["--experimental-transform-types", cli, input, "--output", input]), (error) => error.stderr.includes("input_output_must_differ"));
    await writeFile(join(directory, "broken.json"), "broken");
    await assert.rejects(execute(globalThis.process.execPath, ["--experimental-transform-types", cli, join(directory, "broken.json")]), (error) => error.stderr.includes("invalid_json") && !error.stderr.includes(directory));
  } finally { await rm(directory, { recursive: true, force: true }); }
});

test("CLI rejects physical input aliases before truncation while allowing independent new and existing outputs", async () => {
  const directory = await mkdtemp(join(tmpdir(), "vision-evaluation-alias-test-"));
  try {
    const samples = [sample(1)]; const runs = [run(1, "sample-1")];
    const input = join(directory, "raw input.json"); const original = JSON.stringify(experiment(samples, runs));
    await writeFile(input, original);
    const symlinkOutput = join(directory, "symlink output.json"); const hardlinkOutput = join(directory, "hardlink output.json");
    await symlink(input, symlinkOutput); await link(input, hardlinkOutput);
    const cli = fileURLToPath(new globalThis.URL("../../../scripts/vision/summarize.mjs", import.meta.url));
    const execute = promisify(execFile); const identity = await stat(input);
    for (const [source, output] of [[input, symlinkOutput], [input, hardlinkOutput], [symlinkOutput, input]]) {
      await assert.rejects(execute(globalThis.process.execPath, ["--experimental-transform-types", cli, source, "--output", output]), (error) => error.stderr.includes("input_output_must_differ"));
      assert.equal(await readFile(input, "utf8"), original);
      assert.equal(await readFile(output, "utf8"), original);
      assert.equal((await stat(input)).ino, identity.ino);
    }
    const freshOutput = join(directory, "nested", "fresh summary.json");
    await execute(globalThis.process.execPath, ["--experimental-transform-types", cli, input, "--output", freshOutput]);
    assert.equal(JSON.parse(await readFile(freshOutput, "utf8")).batches[0].attemptN, 1);
    const existingOutput = join(directory, "existing summary.json"); await writeFile(existingOutput, "old output should be replaced entirely");
    await execute(globalThis.process.execPath, ["--experimental-transform-types", cli, input, "--output", existingOutput]);
    assert.equal(JSON.parse(await readFile(existingOutput, "utf8")).summaryVersion, "1.0.0");
    assert.equal(await readFile(input, "utf8"), original);
    assert.notEqual((await stat(existingOutput)).ino, identity.ino);
  } finally { await rm(directory, { recursive: true, force: true }); }
});
