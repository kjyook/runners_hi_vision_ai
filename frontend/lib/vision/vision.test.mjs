import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import { readFile } from "node:fs/promises";
import { runInNewContext } from "node:vm";
import ts from "typescript";
import { CANONICAL_VISION_PROMPT, VISION_PROFILE, axisRecord, exportVisionRun, isVisionMetric, isVisionRunResult, observed, parseVisionObservations, unavailable } from "@runners-high/contracts";
import { VisionController, VisionUiSelection } from "./controller.ts";
import { createFixtureAdapter } from "./fixtures.ts";
import { exportVisionExperiment, visionRunsCsv } from "./export.ts";
import * as visionContracts from "@runners-high/contracts";
import * as sampleModule from "./samples.ts";
import * as evaluationModule from "./evaluation.ts";
import { VisionSampleInputLifecycle, applySampleHistory, canChangeSampleSplit, canEditSampleGroundTruth, getSampleHistory, markSampleAnalysisStart, markSampleHistory, parseVisionSampleHistory, serializeVisionSampleHistory } from "./samples.ts";

const device = { browser: "test-browser", platform: "test-platform", hardwareConcurrency: 4, deviceMemoryGB: unavailable("test_not_measured"), webgpu: { status: "available", features: ["shader-f16"], limits: { maxBufferSize: 2 ** 30 } } };
const image = new globalThis.Blob(["fixture input"], { type: "image/png" });
const runOptions = { sampleId: "sample-001", phase: "evaluation", repetitionIndex: 1 };
const analysis = { runStatus: "ok", observations: axisRecord("unknown"), reasonCode: null, reasonCodes: axisRecord("unclear_visual_evidence"), evidence: axisRecord(null), timings: { preprocessMs: observed(1), inferenceMs: observed(2), postprocessMs: observed(1) }, rawOutput: "PRIVATE ORIGINAL FILENAME should never be exported" };

class FakeWorker {
  onmessage = null;
  onerror = null;
  terminated = false;
  commands = [];
  constructor(preparation, respondAnalyze = true) { this.preparation = preparation; this.respondAnalyze = respondAnalyze; }
  postMessage(command) {
    assert.equal(this.terminated, false);
    this.commands.push(command);
    if (command.type === "prepare") Promise.resolve().then(() => this.emit({ type: "prepared", requestId: command.requestId, preparation: this.preparation }));
    if (command.type === "analyze" && this.respondAnalyze) Promise.resolve().then(() => this.emit({ type: "analyzed", requestId: command.requestId, analysis }));
    if (command.type === "dispose") Promise.resolve().then(() => this.emit({ type: "disposed", requestId: command.requestId }));
  }
  emit(data) { this.onmessage?.({ data }); }
  terminate() { this.terminated = true; }
}
async function fixturePreparation() {
  return createFixtureAdapter("small-vlm").prepare({ profile: VISION_PROFILE, deviceProfile: device, useBrowserCache: true, onProgress() {} });
}
async function harness(options = {}) {
  const preparation = await fixturePreparation();
  const workers = [];
  const controller = new VisionController(() => { const worker = new FakeWorker(preparation, options.respondAnalyze ?? true); workers.push(worker); return worker; }, { ...VISION_PROFILE, inferenceTimeoutMs: options.timeoutMs ?? 120_000 });
  await controller.prepare("small-vlm", { deviceProfile: device, fixtureId: "ok" });
  return { controller, workers };
}

test("both VLMs share a stable prompt hash and generation profile", () => {
  assert.equal(VISION_PROFILE.promptHash, createHash("sha256").update(CANONICAL_VISION_PROMPT).digest("hex"));
  assert.equal(VISION_PROFILE.maxNewTokens, 192);
  assert.equal(VISION_PROFILE.doSample, false);
  assert.equal(VISION_PROFILE.enableThinking, false);
});

test("strict output parser preserves unknown and rejects partial/prose/extra/duplicate keys", () => {
  const valid = '{"person_visible":"yes","head_down":"unknown","phone_interaction":"no","reading_or_writing":"unknown"}';
  assert.equal(parseVisionObservations(valid)?.head_down, "unknown");
  assert.equal(parseVisionObservations(`Here is the result: ${valid}`), null);
  assert.equal(parseVisionObservations('```json\n' + valid + '\n```'), null);
  assert.equal(parseVisionObservations('{"person_visible":"no"}'), null);
  assert.equal(parseVisionObservations(valid.replace('"yes"', 'true')), null);
  assert.equal(parseVisionObservations(valid.replace('}', ',"confidence":0.9}')), null);
  assert.equal(parseVisionObservations(valid.replace('}', ',"person_visible":"no"}')), null);
});

test("unavailable measurements cannot masquerade as observed zero", () => {
  assert.equal(isVisionMetric(unavailable("gpu_not_measured")), true);
  assert.equal(isVisionMetric({ value: 0, status: "unavailable", reason: "gpu_not_measured" }), false);
  assert.equal(isVisionMetric({ value: null, status: "observed", reason: null }), false);
  assert.throws(() => observed(Number.NaN), RangeError);
});

test("valid all-unknown run is ok and raw text is omitted from export", async () => {
  const { controller } = await harness();
  const result = await controller.analyze(image, runOptions);
  assert.equal(result.runStatus, "ok");
  assert.equal(isVisionRunResult(result), true);
  const exported = exportVisionRun({ ...result, rawOutput: "private", filename: "Student Name.png" });
  assert.equal(JSON.stringify(exported).includes("private"), false);
  assert.equal(JSON.stringify(exported).includes("Student Name"), false);
  assert.equal(result.source, "fixture");
  assert.equal(result.timings.inferenceMs.value, 2);
  await controller.dispose();
});

test("failed runs have no observations and unsupported axes must remain unknown", async () => {
  const { controller } = await harness();
  const result = await controller.analyze(image, runOptions);
  assert.equal(isVisionRunResult({ ...result, runStatus: "runtime_error", reasonCode: "failed" }), false);
  assert.equal(isVisionRunResult({ ...result, capabilities: { ...result.capabilities, head_down: false } }), false);
  assert.equal(isVisionRunResult({ ...result, capabilities: { ...result.capabilities, head_down: false }, reasonCodes: { ...result.reasonCodes, head_down: "unsupported_observation" } }), true);
  await controller.dispose();
});

test("broken common input records input_error rather than absent person", async () => {
  const { controller } = await harness();
  const result = await controller.analyze(new globalThis.Blob([], { type: "image/png" }), runOptions);
  assert.equal(result.runStatus, "input_error");
  assert.equal(result.observations, null);
  assert.equal(isVisionRunResult(result), true);
  await controller.dispose();
});

test("cancel terminates running worker and late responses cannot replace cancellation", async () => {
  const { controller, workers } = await harness({ respondAnalyze: false });
  const old = workers[0];
  const pending = controller.analyze(image, runOptions);
  const command = old.commands.at(-1);
  controller.cancel();
  old.emit({ type: "analyzed", requestId: command.requestId, analysis });
  const result = await pending;
  assert.equal(old.terminated, true);
  assert.equal(result.runStatus, "cancelled");
  assert.equal(result.observations, null);
  assert.equal(controller.getSnapshot().preparation, null);
  assert.equal(controller.getSnapshot().state, "idle");
});

test("inference timeout is separate from prepare and forces reprepare", async () => {
  const { controller, workers } = await harness({ respondAnalyze: false, timeoutMs: 10 });
  const result = await controller.analyze(image, runOptions);
  assert.equal(result.runStatus, "timeout");
  assert.equal(workers[0].terminated, true);
  assert.equal(controller.getSnapshot().state, "error");
  assert.equal(controller.getSnapshot().preparation, null);
});

test("hidden tab blocks new runs and repeated visibility events resume the waiter once", async () => {
  const { controller, workers } = await harness();
  controller.setVisible(false);
  await assert.rejects(controller.analyze(image, runOptions), (error) => error.reasonCode === "tab_hidden_new_run_paused");
  let resumed = 0;
  const wait = controller.waitUntilVisible().then(() => resumed++);
  await delay(2);
  assert.equal(resumed, 0);
  controller.setVisible(true); controller.setVisible(true);
  await wait;
  assert.equal(resumed, 1);
  const result = await controller.analyze(image, runOptions);
  assert.equal(result.runStatus, "ok");
  assert.equal(workers[0].commands.filter((command) => command.type === "analyze").length, 1);
  await controller.dispose();
});

test("switching model terminates old worker before creating its replacement", async () => {
  const { controller, workers } = await harness();
  await controller.prepare("gemma", { deviceProfile: device, fixtureId: "ok" });
  assert.equal(workers.length, 2);
  assert.equal(workers[0].terminated, true);
  assert.equal(workers[1].terminated, false);
  assert.equal(controller.getSnapshot().adapterId, "gemma");
  await controller.dispose();
  assert.equal(workers[1].terminated, true);
});

test("malformed adapter output becomes invalid_output with no synthetic observations", async () => {
  const { controller, workers } = await harness({ respondAnalyze: false });
  const pending = controller.analyze(image, runOptions);
  const command = workers[0].commands.at(-1);
  workers[0].emit({ type: "analyzed", requestId: command.requestId, analysis: { ...analysis, observations: { person_visible: "no" } } });
  const result = await pending;
  assert.equal(result.runStatus, "invalid_output");
  assert.equal(result.observations, null);
  assert.equal(isVisionRunResult(result), true);
  await controller.dispose();
});

test("malformed preparation cannot be exposed as ready", async () => {
  const preparation = await fixturePreparation();
  const worker = new FakeWorker({ ...preparation, assetMetrics: { ...preparation.assetMetrics, downloadBytes: { value: 0, status: "unavailable", reason: "not_measured" } } });
  const controller = new VisionController(() => worker);
  await assert.rejects(controller.prepare("small-vlm", { deviceProfile: device, fixtureId: "ok" }), (error) => error.status === "load_error" && error.reasonCode === "preparation_contract_invalid");
  assert.equal(controller.getSnapshot().state, "error");
  assert.equal(worker.terminated, true);
});

test("unsupported fixture axis is unknown with a capability reason", async () => {
  const adapter = createFixtureAdapter("lightweight", "unsupported_axis");
  const preparation = await adapter.prepare({ profile: VISION_PROFILE, deviceProfile: device, useBrowserCache: true, onProgress() {} });
  const result = await adapter.analyze(image, { ...runOptions, profile: VISION_PROFILE });
  assert.equal(preparation.capabilities.reading_or_writing, false);
  assert.equal(result.observations.reading_or_writing, "unknown");
  assert.equal(result.reasonCodes.reading_or_writing, "unsupported_observation");
  await adapter.dispose();
});

test("export preserves unique samples, repeated attempts, failures and missing ground truth", async () => {
  const { controller } = await harness();
  const result = await controller.analyze(image, runOptions);
  const sample = { id: "sample-001", groupId: "group-001", split: "evaluation", sha256: "a".repeat(64), width: 100, height: 100, inputError: null, image, previewUrl: "blob:private", groundTruth: axisRecord("unknown"), labelSource: "provided", labelAvailability: axisRecord(false), labelProvenance: axisRecord(null) };
  const batch = { id: "batch-001", adapterId: "small-vlm", source: "fixture", phase: "evaluation", repetitionN: 3, sampleIds: ["sample-001"], startedAt: result.startedAt, runIds: [result.runId], state: "interrupted" };
  const exported = exportVisionExperiment([sample], [result], [batch]);
  assert.equal(exported.batches[0].sampleN, 1);
  assert.equal(exported.batches[0].plannedRunN, 3);
  assert.equal(exported.batches[0].attemptN, 1);
  assert.equal(exported.batches[0].notAttemptedN, 2);
  assert.equal(exported.samples[0].labelAvailability.head_down, false);
  assert.equal(JSON.stringify(exported).includes("blob:private"), false);
  assert.equal(JSON.stringify(exported).includes("rawOutput"), false);
  assert.equal(visionRunsCsv(exported).split("\r\n").length, 5);
  await controller.dispose();
});

test("dispose continuation cannot terminate or overwrite a newly prepared Worker", async () => {
  const { controller, workers } = await harness();
  const oldWorker = workers[0];
  const release = controller.dispose();
  const prepare = controller.prepare("gemma", { deviceProfile: device, fixtureId: "ok" });
  await Promise.all([release, prepare]);
  assert.equal(oldWorker.terminated, true);
  assert.equal(workers[1].terminated, false);
  assert.equal(controller.getSnapshot().state, "ready");
  assert.equal(controller.getSnapshot().adapterId, "gemma");
  const result = await controller.analyze(image, runOptions);
  assert.equal(result.runStatus, "ok");
  assert.equal(result.adapterId, "gemma");
  await controller.dispose();
});

function readCsv(text) {
  const rows = [];
  let row = []; let cell = ""; let quoted = false;
  for (let i = 0; i < text.length; i++) {
    const character = text[i];
    if (character === '"') { if (quoted && text[i + 1] === '"') { cell += '"'; i++; } else quoted = !quoted; }
    else if (character === "," && !quoted) { row.push(cell); cell = ""; }
    else if (character === "\r" && text[i + 1] === "\n" && !quoted) { row.push(cell); rows.push(row); row = []; cell = ""; i++; }
    else cell += character;
  }
  row.push(cell); rows.push(row);
  const [header, ...body] = rows;
  return body.map((values) => Object.fromEntries(header.map((name, index) => [name, values[index]])));
}

test("CSV round trip preserves all normalized conditions, zero-run failures and unstarted samples", async () => {
  const { controller } = await harness();
  const base = await controller.analyze(image, runOptions);
  const result = { ...base, capabilities: { ...base.capabilities, reading_or_writing: false }, reasonCodes: { ...base.reasonCodes, reading_or_writing: "unsupported_observation" }, timings: { ...base.timings, inferenceMs: unavailable("gpu_timestamp_unavailable") } };
  const sample = { id: "sample-001", groupId: "group-001", split: "evaluation", sha256: "a".repeat(64), width: 100, height: 100, inputError: null, image, previewUrl: "blob:private", groundTruth: axisRecord("unknown"), labelSource: "provided", labelAvailability: axisRecord(false), labelProvenance: axisRecord(null) };
  const unstarted = { ...sample, id: "sample-002", groupId: "group-002" };
  const failedPrepare = { id: "prepare-failed", adapterId: "gemma", source: "actual", startedAt: base.startedAt, prepareMs: 5, status: "load_error", reasonCode: "out_of_memory", cacheRequested: true, assetSource: "local-mirror", preparation: null, deviceProfile: device, profileVersion: VISION_PROFILE.version, promptHash: VISION_PROFILE.promptHash };
  const readyPrepare = { ...failedPrepare, id: "prepare-ready", adapterId: "small-vlm", status: "ok", reasonCode: null, preparation: await fixturePreparation(), source: "fixture" };
  const partialBatch = { id: "batch-partial", adapterId: "small-vlm", source: "fixture", phase: "evaluation", repetitionN: 3, sampleIds: [sample.id, unstarted.id], startedAt: base.startedAt, runIds: [result.runId], state: "interrupted", prepareAttemptId: "prepare-ready" };
  const zeroRunBatch = { ...partialBatch, id: "batch-zero", adapterId: "gemma", source: "actual", runIds: [], prepareAttemptId: "prepare-failed" };
  const exported = exportVisionExperiment([sample, unstarted], [result], [partialBatch, zeroRunBatch], [failedPrepare, readyPrepare], { deviceProfile: device, preparationState: "ready", currentPreparation: readyPrepare.preparation, storageEstimate: { usage: null, quota: null, reason: "storage_unavailable" } });
  const csv = visionRunsCsv(exported);
  const rows = readCsv(csv);
  const payload = (type) => rows.filter((row) => row.recordType === type).map((row) => JSON.parse(row.payloadJson));
  assert.deepEqual(payload("experiment"), [{ exportVersion: exported.exportVersion, note: exported.note, context: exported.context }]);
  assert.deepEqual(payload("sample"), exported.samples);
  assert.deepEqual(payload("batch"), exported.batches);
  assert.deepEqual(payload("preparation"), exported.preparations);
  assert.deepEqual(payload("run"), exported.runs);
  const batchRow = rows.find((row) => row.recordId === "batch-partial");
  assert.equal(batchRow.sampleN, "2"); assert.equal(batchRow.plannedRunN, "6"); assert.equal(batchRow.attemptN, "1"); assert.equal(batchRow.notAttemptedN, "5");
  const zero = rows.find((row) => row.recordId === "batch-zero");
  assert.equal(zero.attemptN, "0"); assert.equal(zero.notAttemptedN, "6");
  const run = rows.find((row) => row.recordType === "run");
  assert.deepEqual(JSON.parse(run.batchIds), ["batch-partial"]);
  assert.deepEqual(JSON.parse(run.prepareAttemptId), ["prepare-ready"]);
  assert.equal(JSON.parse(run.payloadJson).timings.inferenceMs.reason, "gpu_timestamp_unavailable");
  assert.equal(JSON.parse(run.payloadJson).deviceProfile.browser, device.browser);
  assert.equal(JSON.parse(run.payloadJson).capabilities.reading_or_writing, false);
  assert.equal(JSON.parse(run.payloadJson).reasonCodes.reading_or_writing, "unsupported_observation");
  const noRuns = { ...exported, runs: [], batches: [exported.batches[1]] };
  assert.equal(readCsv(visionRunsCsv(noRuns)).filter((row) => row.recordType === "preparation").length, 2);
  assert.equal(csv.includes("blob:private"), false); assert.equal(csv.includes("rawOutput"), false); assert.equal(csv.includes("PRIVATE ORIGINAL FILENAME"), false);
  await controller.dispose();
});

test("actual UI selection policy blocks operations before render and discards a stale choose continuation", async () => {
  const { controller, workers } = await harness();
  const selection = new VisionUiSelection("small-vlm");
  const observedSelections = [];
  const unsubscribe = selection.subscribe((state) => observedSelections.push({ ...state }));
  let releaseFirst;
  const gate = new Promise((resolve) => { releaseFirst = resolve; });
  const firstChoose = selection.transition("gemma", async () => { await controller.dispose(); await gate; });
  assert.equal(selection.getSnapshot().candidateId, "gemma");
  assert.equal(selection.getSnapshot().transitioning, true);
  assert.throws(() => selection.getPrepareAdapterId(), (error) => error.reasonCode === "model_selection_transitioning");
  assert.throws(() => selection.getReadyBinding(controller.getSnapshot()), (error) => error.reasonCode === "model_selection_transitioning");
  const latestChoose = selection.transition("lightweight", () => controller.dispose());
  assert.equal(await latestChoose, true);
  const readyId = selection.getPrepareAdapterId();
  assert.equal(readyId, "lightweight");
  await controller.prepare(readyId, { deviceProfile: device, fixtureId: "ok" });
  releaseFirst();
  assert.equal(await firstChoose, false);
  assert.equal(selection.getSnapshot().candidateId, "lightweight");
  assert.equal(selection.getSnapshot().transitioning, false);
  assert.equal(controller.getSnapshot().adapterId, "lightweight");
  assert.equal(controller.getSnapshot().state, "ready");
  assert.equal(workers.at(-1).terminated, false);
  const binding = selection.getReadyBinding(controller.getSnapshot());
  const result = await controller.analyze(image, runOptions);
  assert.equal(binding.adapterId, result.adapterId);
  assert.equal(binding.source, result.source);
  assert.equal(observedSelections[1].transitioning, true);
  assert.equal(observedSelections.at(-1).candidateId, "lightweight");
  unsubscribe(); await controller.dispose();
});

test("UI batch binding rejects selected/prepared mismatch and uses verified ready identity", async () => {
  const { controller } = await harness();
  const selection = new VisionUiSelection("gemma");
  assert.throws(() => selection.getReadyBinding(controller.getSnapshot()), (error) => error.reasonCode === "selected_model_not_prepared");
  await selection.transition("small-vlm", async () => {});
  const binding = selection.getReadyBinding(controller.getSnapshot());
  assert.deepEqual(binding, { adapterId: "small-vlm", source: "fixture" });
  controller.cancel();
  assert.throws(() => selection.getReadyBinding(controller.getSnapshot()), (error) => error.reasonCode === "adapter_not_ready");
});

test("VLM runtime or device failure terminates its Worker and requires a fresh preparation", async () => {
  for (const [adapterId, status, responseType] of [["small-vlm", "runtime_error", "analyzed"], ["gemma", "runtime_error", "error"], ["gemma", "device_lost", "analyzed"]]) {
    const { controller, workers } = await harness({ respondAnalyze: false });
    if (adapterId !== "small-vlm") await controller.prepare(adapterId, { deviceProfile: device, fixtureId: "ok" });
    const worker = workers.at(-1);
    const pending = controller.analyze(image, runOptions);
    const command = worker.commands.at(-1);
    const failed = { ...analysis, runStatus: status, observations: null, reasonCode: "generation_failed", reasonCodes: axisRecord(null), evidence: axisRecord(null) };
    worker.emit(responseType === "error" ? { type: "error", requestId: command.requestId, status, reasonCode: "generation_failed" } : { type: "analyzed", requestId: command.requestId, analysis: failed });
    const result = await pending;
    assert.equal(result.runStatus, status);
    assert.equal(result.observations, null);
    assert.equal(worker.terminated, true);
    assert.equal(controller.getSnapshot().state, "error");
    assert.equal(controller.getSnapshot().preparation, null);
    assert.equal(controller.getSnapshot().progress, null);
    await assert.rejects(controller.analyze(image, runOptions), (error) => error.reasonCode === "adapter_not_ready");
    await controller.prepare(adapterId, { deviceProfile: device, fixtureId: "ok" });
    assert.equal(workers.at(-1).terminated, false);
    assert.equal(controller.getSnapshot().state, "ready");
    await controller.dispose();
  }
});

test("invalid VLM output keeps the completed-generation Worker ready", async () => {
  const { controller, workers } = await harness({ respondAnalyze: false });
  const pending = controller.analyze(image, runOptions);
  const worker = workers[0];
  const command = worker.commands.at(-1);
  worker.emit({ type: "analyzed", requestId: command.requestId, analysis: { ...analysis, runStatus: "invalid_output", observations: null, reasonCode: "observation_json_invalid", evidence: axisRecord(null), reasonCodes: axisRecord(null) } });
  const result = await pending;
  assert.equal(result.runStatus, "invalid_output");
  assert.equal(worker.terminated, false);
  assert.equal(controller.getSnapshot().state, "ready");
  await controller.dispose();
});

test("real Worker handler routes a retained prepare progress callback to the active analyze request", async () => {
  const preparation = await fixturePreparation();
  const source = await readFile(new globalThis.URL("./vision.worker.ts", import.meta.url), "utf8");
  const executable = ts.transpileModule(source, { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS } }).outputText;
  let handler;
  let retainedProgress;
  const responses = [];
  const commands = [];
  const adapter = {
    id: "small-vlm",
    async prepare(context) { retainedProgress = context.onProgress; retainedProgress({ stage: "load", message: "stub preparing" }); return preparation; },
    async analyze() { retainedProgress({ stage: "analyze", message: "stub active image generation" }); return analysis; },
    async dispose() {},
  };
  const worker = {
    onmessage: null, onerror: null,
    postMessage(command) { commands.push(command); void handler({ data: command }); },
    terminate() {},
  };
  runInNewContext(executable, {
    exports: {},
    require(name) {
      if (name === "./fixtures") return { createFixtureAdapter: () => adapter };
      if (name === "./registry") return { loadAdapter: async () => adapter };
      throw new Error(`unexpected_worker_dependency:${name}`);
    },
    addEventListener(type, listener) { assert.equal(type, "message"); handler = listener; },
    postMessage(data) { responses.push(data); worker.onmessage?.({ data }); },
  });
  const controller = new VisionController(() => worker);
  const snapshots = [];
  const unsubscribe = controller.subscribe((state) => snapshots.push(state));
  await controller.prepare("small-vlm", { deviceProfile: device, fixtureId: "ok" });
  const prepareRequestId = commands[0].requestId;
  const result = await controller.analyze(image, runOptions);
  const analyzeRequestId = commands[1].requestId;
  assert.equal(result.runStatus, "ok");
  assert.notEqual(prepareRequestId, analyzeRequestId);
  const progress = responses.find((response) => response.type === "progress" && response.progress.message === "stub active image generation");
  assert.equal(progress.requestId, analyzeRequestId);
  assert.equal(snapshots.some((state) => state.state === "running" && state.progress?.message === "stub active image generation"), true);
  const beforeIdleCallback = responses.length;
  retainedProgress({ stage: "analyze", message: "idle callback must be discarded" });
  assert.equal(responses.length, beforeIdleCallback);
  unsubscribe(); await controller.dispose();
});

test("cleared results and reload cannot unlock exposed photos, while a new hash remains editable", () => {
  const original = { id: "sample-001", sha256: "a".repeat(64), historyGroupHash: "a".repeat(64) };
  let history = markSampleAnalysisStart({}, original, "evaluation");
  history = markSampleHistory(history, original, { outputExposed: true });
  let resultRows = [{ sampleId: original.id, source: "fixture" }];
  assert.equal(resultRows.length, 1);
  resultRows = [];
  assert.equal(resultRows.length, 0);
  assert.equal(canEditSampleGroundTruth(original, history), false);
  const reloaded = parseVisionSampleHistory(serializeVisionSampleHistory(history));
  assert.equal(canEditSampleGroundTruth({ ...original, id: "sample-099" }, reloaded), false);
  const newPhoto = { ...original, sha256: "b".repeat(64), historyGroupHash: "b".repeat(64) };
  assert.equal(canEditSampleGroundTruth(newPhoto, reloaded), true);
});

test("preparation and warmup reserve the whole known group across result clearing and reload", () => {
  for (const phase of ["preparation", "warmup"]) {
    const first = { id: "sample-001", groupId: "group-one", sha256: "a".repeat(64), historyGroupHash: "c".repeat(64), split: "preparation" };
    const related = { ...first, id: "sample-002", sha256: "b".repeat(64), split: "evaluation" };
    // Reservation precedes a result and protects reload/cancellation in flight.
    const history = parseVisionSampleHistory(serializeVisionSampleHistory(markSampleAnalysisStart({}, first, phase)));
    assert.equal(getSampleHistory(first, history).outputExposed, false);
    assert.equal(canEditSampleGroundTruth(related, history), false);
    assert.equal(canChangeSampleSplit(related, "evaluation", history), false);
    assert.equal(applySampleHistory([related], history)[0].split, "preparation");
  }
});

test("persisted history contains only hashes/status and rejects malformed history", () => {
  const sample = { sha256: "a".repeat(64), historyGroupHash: "b".repeat(64) };
  const history = markSampleHistory({}, sample, { outputExposed: true });
  const key = `image:${sample.sha256}`;
  const serialized = serializeVisionSampleHistory({ ...history, [key]: { ...history[key], photo: "PRIVATE PHOTO", filename: "PRIVATE NAME", groundTruth: { person_visible: "yes" } } });
  assert.equal(serialized.includes("PRIVATE"), false);
  assert.equal(serialized.includes("groundTruth"), false);
  assert.deepEqual(Object.keys(JSON.parse(serialized).entries[key]), ["analysisStarted", "outputExposed", "preparationReserved"]);
  assert.throws(() => parseVisionSampleHistory("broken JSON"));
  assert.throws(() => parseVisionSampleHistory(JSON.stringify({ version: 1, entries: { [key]: { outputExposed: true } } })), /sample_history_invalid/);
  assert.throws(() => parseVisionSampleHistory(JSON.stringify({ version: 1, entries: { "sample-001": history[key] } })), /sample_history_invalid/);
});

test("input/batch ownership guards block pre-render overlap and discard an old dataset continuation", () => {
  const lifecycle = new VisionSampleInputLifecycle();
  const input = lifecycle.beginInput();
  assert.notEqual(input, null);
  assert.equal(lifecycle.beginInput(), null);
  assert.equal(lifecycle.beginBatch(), null);
  lifecycle.replaceDataset();
  assert.equal(lifecycle.finishInput(input), true);
  const oldBatch = lifecycle.beginBatch();
  assert.notEqual(oldBatch, null);
  assert.equal(lifecycle.beginInput(), null);
  lifecycle.invalidateBatch();
  const failedInput = lifecycle.beginInput();
  assert.notEqual(failedInput, null);
  assert.equal(lifecycle.isCurrentDataset(oldBatch), true);
  assert.equal(lifecycle.isCurrentBatch(oldBatch), false);
  assert.equal(lifecycle.finishInput(failedInput), true);
  assert.equal(lifecycle.isCurrentDataset(oldBatch), true);
  lifecycle.replaceDataset();
  assert.equal(lifecycle.isCurrentDataset(oldBatch), false);
  assert.equal(lifecycle.isCurrentBatch(oldBatch), false);
  const newBatch = lifecycle.beginBatch();
  lifecycle.finishBatch(oldBatch);
  assert.equal(lifecycle.isCurrentBatch(newBatch), true);
  lifecycle.finishBatch(newBatch);
  assert.notEqual(lifecycle.beginInput(), null);
});

// Execute the production component's handlers with a tiny hook/element host.
// It deliberately permits callbacks from the previous render to reproduce the
// gap between an asynchronous input start and React updating disabled buttons.
async function visionUiHarness({ store = new Map(), deferredInput = null, respondAnalyze = true, timeoutMs } = {}) {
  const { controller, workers } = await harness({ respondAnalyze, timeoutMs });
  await controller.prepare("lightweight", { deviceProfile: device, fixtureId: "ok" });
  const cells = [];
  const effects = [];
  let cursor = 0;
  let mounted = false;
  const react = {
    useState(initial) {
      const index = cursor++;
      if (!(index in cells)) cells[index] = typeof initial === "function" ? initial() : initial;
      return [cells[index], (next) => { cells[index] = typeof next === "function" ? next(cells[index]) : next; }];
    },
    useRef(initial) { const index = cursor++; if (!(index in cells)) cells[index] = { current: initial }; return cells[index]; },
    useMemo(factory) { return factory(); },
    useEffect(effect) { if (!mounted) effects.push(effect); },
  };
  const jsx = (type, props) => ({ type, props });
  const source = await readFile(new globalThis.URL("../../app/vision-lab/vision-lab.tsx", import.meta.url), "utf8");
  const executable = ts.transpileModule(source.replaceAll("import.meta.url", '"file:///vision-lab.tsx"'), { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX } }).outputText;
  const moduleExports = {};
  runInNewContext(executable, {
    exports: moduleExports,
    require(name) {
      if (name === "react") return react;
      if (name === "react/jsx-runtime") return { jsx, jsxs: jsx };
      if (name === "@runners-high/contracts") return visionContracts;
      if (name.endsWith("/controller")) return { VisionController: class { constructor() { return controller; } }, VisionUiSelection, ControllerFailure: class extends Error { constructor(status, reasonCode) { super(reasonCode); this.status = status; this.reasonCode = reasonCode; } } };
      if (name.endsWith("/browser")) return { probeVisionDevice: async () => device, inspectVisionStorage: async () => ({ usage: null, quota: null, reason: "test" }), clearVisionModelCache: async () => ({ state: "deleted", deleted: [] }) };
      if (name.endsWith("/registry")) return { VISION_CANDIDATES: ["lightweight", "small-vlm", "gemma"].map((id) => ({ id, title: id, referenceAssetBytes: 1 })) };
      if (name.endsWith("/fixtures")) return { FIXTURE_IDS: ["ok"] };
      if (name.endsWith("/export")) return { exportVisionExperiment, visionRunsCsv };
      if (name.endsWith("/evaluation")) return evaluationModule;
      // These tests execute input/run handlers, not the independent comparison
      // presentation component. Aggregation itself remains the real module.
      if (name === "./vision-comparison") return { default: () => null };
      if (name.endsWith("/samples")) return { ...sampleModule, async createVisionSample(blob, id) {
        if (deferredInput) await deferredInput(blob);
        const sha256 = createHash("sha256").update(new Uint8Array(await blob.arrayBuffer())).digest("hex");
        return { id, image: blob, previewUrl: "blob:test-photo", width: 2, height: 2, inputError: null, split: "evaluation", groupId: id, sha256, historyGroupHash: sha256, historySeed: {}, groundTruth: axisRecord("unknown"), labelSource: "provided", labelAvailability: axisRecord(false), labelProvenance: axisRecord(null) };
      } };
      if (name.endsWith(".module.css")) return { default: {} };
      throw new Error(`unexpected_ui_dependency:${name}`);
    },
    Blob: globalThis.Blob, URL: globalThis.URL, crypto: globalThis.crypto, performance: globalThis.performance, setTimeout: globalThis.setTimeout,
    localStorage: { getItem: (key) => store.get(key) ?? null, setItem: (key, value) => store.set(key, value) },
    document: { visibilityState: "visible", addEventListener() {}, removeEventListener() {} },
  });
  const render = () => { cursor = 0; return moduleExports.default(); };
  render(); mounted = true;
  const cleanups = effects.map((effect) => effect());
  await delay(0);
  const nodes = (tree) => {
    if (Array.isArray(tree)) return tree.flatMap(nodes);
    if (!tree || typeof tree !== "object" || !tree.props) return [];
    return [tree, ...nodes(tree.props.children)];
  };
  const text = (tree) => Array.isArray(tree) ? tree.map(text).join("") : typeof tree === "string" || typeof tree === "number" ? String(tree) : tree?.props ? text(tree.props.children) : "";
  return {
    controller, workers, store, render, nodes,
    button(tree, label) { const found = nodes(tree).find((node) => node.type === "button" && text(node) === label); assert.ok(found, `missing_button:${label}`); return found; },
    select(tree, label) { const parent = nodes(tree).find((node) => node.type === "label" && text(node).startsWith(label)); const found = nodes(parent).find((node) => node.type === "select"); assert.ok(found, `missing_select:${label}`); return found; },
    fileInput(tree) { return nodes(tree).find((node) => node.type === "input" && node.props.type === "file"); },
    exported(tree) { return JSON.parse(nodes(tree).find((node) => node.props["data-testid"] === "vision-export-json").props.value); },
    async dispose() { for (const cleanup of cleanups) cleanup?.(); await controller.dispose(); },
  };
}

test("production UI rejects a stale run/prepare/change handler while replacement files are decoding", async () => {
  let releaseDecode;
  let shouldDefer = false;
  const ui = await visionUiHarness({ deferredInput: async () => { if (shouldDefer) await new Promise((resolve) => { releaseDecode = resolve; }); } });
  const first = new globalThis.Blob(["old photo"], { type: "image/png" });
  ui.fileInput(ui.render()).props.onChange({ target: { files: [first] } });
  await delay(0);
  const oldTree = ui.render();
  const oldSha = ui.exported(oldTree).samples[0].sha256;
  const oldRun = ui.button(oldTree, "1장 실행");
  const oldPrepare = ui.button(oldTree, "선택 모델 준비");
  const oldRelease = ui.button(oldTree, "모델 해제");
  const commandN = ui.workers.flatMap((worker) => worker.commands).length;
  shouldDefer = true;
  ui.fileInput(oldTree).props.onChange({ target: { files: [new globalThis.Blob(["replacement photo"], { type: "image/png" })] } });
  oldRun.props.onClick(); oldPrepare.props.onClick(); oldRelease.props.onClick();
  await delay(0);
  assert.equal(ui.workers.flatMap((worker) => worker.commands).length, commandN);
  assert.equal(ui.button(ui.render(), "1장 실행").props.disabled, true);
  releaseDecode(); await delay(0);
  const replaced = ui.render();
  assert.notEqual(ui.exported(replaced).samples[0].sha256, oldSha);
  assert.equal(ui.exported(replaced).runs.length, 0);
  ui.button(replaced, "1장 실행").props.onClick();
  await delay(0);
  const result = ui.exported(ui.render());
  assert.equal(result.runs.length, 1);
  assert.deepEqual(result.batches[0].runIds, [result.runs[0].runId]);
  assert.equal(result.runs[0].sampleId, result.samples[0].sampleId);
  await ui.dispose();
});

test("production UI keeps provided unknown labels locked after fixture output, clear, reload and smoke reuse", async () => {
  const store = new Map();
  const photo = new globalThis.Blob(["same immutable photo"], { type: "image/png" });
  const ui = await visionUiHarness({ store });
  ui.fileInput(ui.render()).props.onChange({ target: { files: [photo] } }); await delay(0);
  let tree = ui.render();
  ui.select(tree, "표본 구간").props.onChange({ target: { value: "preparation" } });
  ui.select(tree, "실행 구간").props.onChange({ target: { value: "warmup" } });
  tree = ui.render(); ui.button(tree, "1장 실행").props.onClick(); await delay(0);
  tree = ui.render();
  assert.equal(ui.exported(tree).runs[0].source, "fixture");
  ui.button(tree, "실행 결과 비우기").props.onClick();
  tree = ui.render();
  assert.equal(ui.exported(tree).runs.length, 0);
  assert.equal(ui.select(tree, "사람 보임").props.disabled, true);
  ui.select(tree, "사람 보임").props.onChange({ target: { value: "yes" } });
  assert.equal(ui.exported(ui.render()).samples[0].groundTruth.person_visible, "unknown");
  assert.equal(ui.exported(ui.render()).samples[0].labelSource, "provided");
  await ui.dispose();
  const reloaded = await visionUiHarness({ store });
  reloaded.fileInput(reloaded.render()).props.onChange({ target: { files: [photo] } }); await delay(0);
  tree = reloaded.render();
  assert.equal(reloaded.exported(tree).samples[0].split, "preparation");
  assert.equal(reloaded.select(tree, "표본 구간").props.disabled, true);
  assert.equal(reloaded.select(tree, "사람 보임").props.disabled, true);
  reloaded.select(tree, "표본 구간").props.onChange({ target: { value: "evaluation" } });
  assert.equal(reloaded.exported(reloaded.render()).samples[0].split, "preparation");
  assert.equal(reloaded.fileInput(tree).props.disabled, false);
  reloaded.fileInput(tree).props.onChange({ target: { files: [new globalThis.Blob(["new photo"], { type: "image/png" })] } }); await delay(0);
  assert.equal(reloaded.select(reloaded.render(), "사람 보임").props.disabled, false);
  await reloaded.dispose();
});

test("production UI never overwrites unreadable history with a falsely empty store", async () => {
  const store = new Map([[sampleModule.VISION_SAMPLE_HISTORY_KEY, "broken JSON"]]);
  const ui = await visionUiHarness({ store });
  ui.fileInput(ui.render()).props.onChange({ target: { files: [image] } }); await delay(0);
  const tree = ui.render();
  assert.equal(store.get(sampleModule.VISION_SAMPLE_HISTORY_KEY), "broken JSON");
  assert.equal(ui.select(tree, "사람 보임").props.disabled, true);
  assert.equal(ui.fileInput(tree).props.disabled, false);
  assert.equal(ui.button(tree, "1장 실행").props.disabled, true);
  ui.button(tree, "1장 실행").props.onClick(); await delay(0);
  assert.equal(ui.exported(ui.render()).runs.length, 0);
  await ui.dispose();
});

test("production UI retains started cancelled/timeout/model-transition attempts in their original batch", async () => {
  for (const stop of ["cancel", "timeout", "model-transition"]) {
    const ui = await visionUiHarness({ respondAnalyze: false, timeoutMs: stop === "timeout" ? 10 : 120_000 });
    ui.fileInput(ui.render()).props.onChange({ target: { files: [image] } }); await delay(0);
    ui.button(ui.render(), "1장 실행").props.onClick(); await delay(0);
    const running = ui.render();
    assert.equal(ui.workers.at(-1).commands.filter((command) => command.type === "analyze").length, 1);
    if (stop === "cancel") ui.button(running, "중지").props.onClick();
    if (stop === "model-transition") ui.nodes(running).find((node) => node.type === "button" && node.props["aria-pressed"] === false).props.onClick();
    await delay(stop === "timeout" ? 25 : 0);
    const exported = ui.exported(ui.render());
    assert.equal(exported.runs.length, 1, stop);
    assert.equal(exported.runs[0].runStatus, stop === "timeout" ? "timeout" : "cancelled", stop);
    assert.equal(exported.batches[0].attemptN, 1, stop);
    assert.equal(exported.batches[0].notAttemptedN, 0, stop);
    assert.deepEqual(exported.batches[0].runIds, [exported.runs[0].runId], stop);
    assert.equal(exported.batches[0].state, "interrupted", stop);
    await ui.dispose();
  }
});

test("production UI preserves a cancelled attempt when a replacement input starts before render and fails", async () => {
  let failReplacement;
  let rejectNextInput = false;
  const ui = await visionUiHarness({ respondAnalyze: false, deferredInput: async () => {
    if (rejectNextInput) await new Promise((resolve, reject) => { failReplacement = reject; });
  } });
  ui.fileInput(ui.render()).props.onChange({ target: { files: [image] } }); await delay(0);
  const readyTree = ui.render();
  const existingSha = ui.exported(readyTree).samples[0].sha256;
  const oldFileHandler = ui.fileInput(readyTree).props.onChange;
  ui.button(readyTree, "1장 실행").props.onClick(); await delay(0);
  assert.equal(ui.workers.at(-1).commands.filter((command) => command.type === "analyze").length, 1);
  // A stale ready-render input callback can run synchronously after cancellation
  // releases the execution lock and before the analyze continuation records it.
  ui.button(ui.render(), "중지").props.onClick();
  rejectNextInput = true;
  oldFileHandler({ target: { files: [new globalThis.Blob(["replacement cannot decode"], { type: "image/png" })] } });
  assert.equal(ui.fileInput(ui.render()).props.disabled, true);
  failReplacement(new Error("input_read_failed")); await delay(0);
  const exported = ui.exported(ui.render());
  assert.equal(exported.samples[0].sha256, existingSha);
  assert.equal(exported.runs.length, 1);
  assert.equal(exported.runs[0].runStatus, "cancelled");
  assert.equal(exported.batches[0].attemptN, 1);
  assert.equal(exported.batches[0].notAttemptedN, 0);
  assert.deepEqual(exported.batches[0].runIds, [exported.runs[0].runId]);
  assert.equal(exported.batches[0].state, "interrupted");
  assert.equal(ui.fileInput(ui.render()).props.disabled, false);
  await ui.dispose();
});

async function loadSampleManifest(entries) {
  const source = await readFile(new globalThis.URL("./samples.ts", import.meta.url), "utf8");
  const compiled = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const exports = {}; let bitmapClosedN = 0;
  class LocalUrl extends globalThis.URL {
    static createObjectURL() { return "blob:isolated-manifest-test"; }
    static revokeObjectURL() {}
  }
  runInNewContext(compiled, {
    exports,
    require(name) { assert.equal(name, "@runners-high/contracts"); return visionContracts; },
    URL: LocalUrl, Blob: globalThis.Blob, crypto: globalThis.crypto, TextEncoder: globalThis.TextEncoder,
    async fetch(url) {
      if (url.pathname === "/dataset/manifest.json") return { ok: true, async json() { return { samples: entries }; } };
      assert.match(url.pathname, /^\/dataset\/samples\/sample-[a-zA-Z0-9-]+\.jpg$/);
      return { ok: true, async blob() { return new globalThis.Blob([url.pathname], { type: "image/jpeg" }); } };
    },
    async createImageBitmap() { return { width: 640, height: 480, close() { bitmapClosedN++; } }; },
  });
  const samples = await exports.fetchVisionSamples("http://127.0.0.1:8765/");
  assert.equal(bitmapClosedN, entries.length);
  return { samples, release() { exports.releaseVisionSamples(samples); } };
}
function humanManifestSample(index, patch = {}) {
  return { sampleId: `sample-${index}`, groupId: `group-${index}`, split: "evaluation", groundTruth: { person_visible: "yes", head_down: "unknown", phone_interaction: "no", reading_or_writing: "yes" }, labelSource: "human", labelAvailability: axisRecord(true), labelProvenance: axisRecord("human_visual_label_before_output"), ...patch };
}

test("manifest preserves a complete explicit before-output human record and its original four observations", async () => {
  const entry = humanManifestSample(1); const loaded = await loadSampleManifest([entry]);
  try {
    const sample = loaded.samples[0];
    assert.equal(sample.labelSource, "human");
    assert.deepEqual(sample.groundTruth, entry.groundTruth);
    assert.equal(JSON.stringify(sample.labelAvailability), JSON.stringify(entry.labelAvailability));
    assert.equal(JSON.stringify(sample.labelProvenance), JSON.stringify(entry.labelProvenance));
    const exported = exportVisionExperiment(loaded.samples, [], []);
    assert.equal(exported.samples[0].labelSource, "human");
    assert.equal(Object.values(exported.samples[0].labelAvailability).every((value) => value === true), true);
    assert.equal(Object.values(exported.samples[0].labelProvenance).every((value) => value === "human_visual_label_before_output"), true);
    assert.equal(exported.samples[0].groundTruth.head_down, "unknown");
  } finally { loaded.release(); }
});

test("partial or unspecified human manifest claims retain provided/unlabelled meaning without filling truth or availability", async () => {
  const entries = [
    humanManifestSample(1, { labelAvailability: { ...axisRecord(true), head_down: false } }),
    humanManifestSample(2, { labelProvenance: { ...axisRecord("human_visual_label_before_output"), phone_interaction: null } }),
    humanManifestSample(3, { labelSource: undefined }),
    humanManifestSample(4, { labelSource: "provided" }),
    humanManifestSample(5, { groundTruth: undefined }),
    humanManifestSample(6, { groundTruth: { person_visible: "yes" } }),
    humanManifestSample(7, { labelAvailability: undefined, labelProvenance: undefined }),
  ];
  const loaded = await loadSampleManifest(entries);
  try {
    assert.deepEqual(Array.from(loaded.samples, (sample) => sample.labelSource), ["provided", "provided", "provided", "provided", "unlabelled", "unlabelled", "provided"]);
    assert.equal(loaded.samples[0].labelAvailability.head_down, false);
    assert.equal(loaded.samples[1].labelProvenance.phone_interaction, null);
    for (const index of [4, 5]) {
      assert.deepEqual(loaded.samples[index].groundTruth, axisRecord("unknown"));
      assert.equal(Object.values(loaded.samples[index].labelAvailability).every((value) => value === false), true);
      assert.equal(Object.values(loaded.samples[index].labelProvenance).every((value) => value === null), true);
    }
    assert.equal(Object.values(loaded.samples[6].labelAvailability).every((value) => value === false), true);
    assert.equal(Object.values(loaded.samples[6].labelProvenance).every((value) => value === null), true);
    for (const index of [0, 1, 2, 3, 6]) assert.deepEqual(loaded.samples[index].groundTruth, entries[index].groundTruth);
  } finally { loaded.release(); }
});

test("missing or invalid manifest truth cannot become annotated unknown through export and evaluation", async () => {
  const entries = [
    humanManifestSample(1, { groundTruth: undefined }),
    humanManifestSample(2, { groundTruth: { person_visible: "yes" } }),
    humanManifestSample(3, { groundTruth: { ...axisRecord("unknown"), head_down: true } }),
    humanManifestSample(4, { groundTruth: undefined, labelSource: "unlabelled", labelAvailability: axisRecord(false), labelProvenance: axisRecord(null) }),
    humanManifestSample(5, { groundTruth: axisRecord("unknown") }),
    humanManifestSample(6, { labelSource: "provided", labelAvailability: { person_visible: true, head_down: false, phone_interaction: true, reading_or_writing: false }, labelProvenance: { person_visible: "provided_reference", head_down: null, phone_interaction: "provided_reference", reading_or_writing: null } }),
  ];
  const loaded = await loadSampleManifest(entries);
  try {
    const unlabelled = exportVisionExperiment(loaded.samples.slice(0, 4), [], []);
    for (const sample of unlabelled.samples) {
      assert.equal(sample.labelSource, "unlabelled");
      assert.deepEqual(sample.groundTruth, axisRecord("unknown"));
      assert.deepEqual(sample.labelAvailability, axisRecord(false));
      assert.deepEqual(sample.labelProvenance, axisRecord(null));
    }
    const noTruth = evaluationModule.summarizeVisionExperiment(unlabelled).dataset.labelMetadata;
    assert.equal(noTruth.availableLabelN, 0);
    assert.equal(noTruth.fullHumanBeforeOutputN, 0);
    for (const axis of visionContracts.VISION_AXES) {
      assert.equal(noTruth.axes[axis].availableN, 0);
      assert.equal(noTruth.axes[axis].unknownTruthN, 0);
      assert.deepEqual(noTruth.axes[axis].provenance, []);
    }
    const exported = exportVisionExperiment(loaded.samples, [], []);
    assert.equal(exported.samples[4].labelSource, "human");
    assert.equal(exported.samples[5].labelSource, "provided");
    assert.deepEqual(exported.samples[5].groundTruth, entries[5].groundTruth);
    assert.deepEqual({ ...exported.samples[5].labelAvailability }, entries[5].labelAvailability);
    assert.deepEqual({ ...exported.samples[5].labelProvenance }, entries[5].labelProvenance);
    const metadata = evaluationModule.summarizeVisionExperiment(exported).dataset.labelMetadata;
    assert.equal(metadata.sampleRecordN, 6);
    assert.equal(metadata.availableLabelN, 6);
    assert.equal(metadata.fullyLabelledSampleN, 1);
    assert.equal(metadata.fullHumanBeforeOutputN, 1);
    assert.deepEqual(metadata.sourceCounts, { human: 1, provided: 1, unlabelled: 4 });
    for (const axis of visionContracts.VISION_AXES) {
      assert.equal(metadata.axes[axis].unknownTruthN, 1);
      assert.equal(metadata.axes[axis].availableN, axis === "person_visible" || axis === "phone_interaction" ? 2 : 1);
    }
    assert.equal(metadata.studentQuality, "not_measured");
  } finally { loaded.release(); }
});

test("human manifest records never unlock seeded exposure or preparation group reservations after clear and reload", async () => {
  const entries = [humanManifestSample(1, { groupId: "group-shared", historySeed: { analysisStarted: true, outputExposed: true, preparationReserved: true } }), humanManifestSample(2, { groupId: "group-shared" })];
  const first = await loadSampleManifest(entries);
  const reloaded = await loadSampleManifest(entries.map((entry) => ({ ...entry, historySeed: {} })));
  const fresh = await loadSampleManifest([humanManifestSample(3)]);
  try {
    const history = first.samples.reduce((current, sample) => markSampleHistory(current, sample, sample.historySeed), {});
    const serialized = serializeVisionSampleHistory(history); const persisted = parseVisionSampleHistory(serialized);
    assert.equal(serialized.includes("human_visual"), false); assert.equal(serialized.includes("groundTruth"), false);
    assert.equal(serialized.includes("sample-1"), false);
    for (const sample of [...first.samples, ...reloaded.samples]) {
      assert.equal(sample.labelSource, "human");
      assert.equal(canEditSampleGroundTruth(sample, persisted), false);
      assert.equal(canChangeSampleSplit(sample, "evaluation", persisted), false);
      assert.equal(getSampleHistory(sample, persisted).outputExposed, true);
    }
    assert.equal(applySampleHistory(reloaded.samples, persisted).every((sample) => sample.split === "preparation"), true);
    assert.notEqual(fresh.samples[0].sha256, first.samples[0].sha256);
    assert.equal(canEditSampleGroundTruth(fresh.samples[0], persisted), true);
    assert.equal(canChangeSampleSplit(fresh.samples[0], "evaluation", persisted), true);
  } finally { first.release(); reloaded.release(); fresh.release(); }
});
