import test from "node:test";
import assert from "node:assert/strict";
import { studyIntervalParts, buildStudyIntervalPart } from "./study-interval-builder.ts";
import { studyBase as base, studyOwner as owner, studyProduced, studyPlan, studyReady, studyModel, studyFactors, studyHash } from "./test-support/study-interval-fixture.mjs";
import { mergeStudyIntervals, selectStudyRecentStateSources, validateStudyIntervalBatch } from "@runners-high/contracts";
const at = offset => new Date(base + offset).toISOString();
const { structuredClone } = globalThis;
async function detail(ordinal, overrides = {}) {
  const p = await studyProduced(ordinal);
  return { key: `key-${ordinal}`, ownerKey: "owner", owner, ...p, slotOrdinal: ordinal, expectedModel: studyModel,
    analysis: { scope: { facilityId: "facility", studentId: "student", deviceId: "device" }, submission: { model: studyModel, inferenceStatus: "success", factors: studyFactors, failureReason: null } },
    unavailableReason: null, firstSavedAt: base, expiresAt: base + 604_800_000, ...overrides };
}
function plan() { return { owner, start: studyPlan(), stop: null, targetScope: "assigned_study_place" }; }
function batch(part, policy) { return buildStudyIntervalPart(plan(), policy, part, { intervalId: "interval", batchId: "batch", revision: 1, previousRevisionHash: null }); }
test("scheduled ordinal denominator includes misses independently of captureSequence and all captured observations", async () => {
  const { policy } = await studyReady(), parts = studyIntervalParts(plan(), [await detail(0), await detail(2), await detail(3)], policy, at(80_000), true);
  assert.equal(parts.length, 1); const value = batch(parts[0], policy);
  assert.equal(validateStudyIntervalBatch(value).ok, true);
  assert.equal(value.coverage.expectedObservations, 4); assert.equal(value.summary.counts.missingExpected, 1);
  assert.equal(value.summary.counts.seated, 3); assert.equal(value.summary.jointStudyObservation.denominator, 3);
  assert.deepEqual(parts[0].samples.map(row => row.slotOrdinal), [0, 1, 2, 3]);
});
test("contradictory A, unknown, pending, failure and explicit skipped remain distinct and never become absence", async () => {
  const { policy } = await studyReady(), conflict = await detail(0), unknown = await detail(1), failed = await detail(3), skipped = await detail(4);
  conflict.analysis.submission.factors = { ...studyFactors, person_visible: "no", phone_interaction: "yes" };
  unknown.analysis.submission.factors = { ...studyFactors, person_visible: "unknown" };
  failed.analysis.submission = { ...failed.analysis.submission, inferenceStatus: "failed", factors: null, failureReason: "model_error" };
  skipped.analysis.submission = { ...skipped.analysis.submission, inferenceStatus: "skipped", factors: null, failureReason: "not_requested" };
  const parts = studyIntervalParts(plan(), [conflict, unknown, await detail(2, { analysis: null }), failed, skipped], policy, at(100_000), true);
  const value = batch(parts[0], policy); assert.equal(validateStudyIntervalBatch(value).ok, true);
  assert.deepEqual(parts[0].samples.map(s => s.status), ["inconsistent", "unknown", "pending", "failed", "skipped"]);
  assert.equal(value.summary.counts.absent, 0); assert.equal(value.summary.counts.inconsistent, 1);
  assert.deepEqual(parts[0].samples[0].exclusionReasons, ["inconsistent_factors"]);
});
test("fixed operating-day buckets retain cadence across boundaries and unknown end never claims a known stop", async () => {
  const { policy } = await studyReady(), rows = [];
  for (let i = 0; i < 47; i++) rows.push(await detail(i));
  const parts = studyIntervalParts(plan(), rows, policy, at(940_000), false);
  assert.equal(parts.length, 2); assert.deepEqual(parts.map(p => p.window), [{ start: at(0), end: at(900_000) }, { start: at(900_000), end: at(940_000) }]);
  assert.equal(parts[1].samples[0].slotOrdinal, 45); assert.equal(parts[1].samples[0].contiguousToPrevious, true);
  for (const part of parts) { assert.equal(batch(part, policy).sessionState, "end_unknown"); assert.ok(part.limitations.includes("capture_end_unknown")); }
});
test("successor includes its old plan reference only in the first interval", async () => {
 const { policy } = await studyReady(), previousPlanStoppedAt = at(-1_000);
 const successor = plan();
 successor.start.renewal = { previousCaptureStreamId: "retired-stream", previousPlanId: "retired-plan", previousPlanStoppedAt };
 const rows = await Promise.all(Array.from({ length: 46 }, (_, index) => detail(index)));
 const parts = studyIntervalParts(successor, rows, policy, at(920_000), true);
 const results = parts.map((part, index) => buildStudyIntervalPart(successor, policy, part, {
  intervalId: "renewed-" + index, batchId: "renewed-batch-" + index, revision: 1, previousRevisionHash: null,
 }));
 assert.deepEqual(results[0].renewal, successor.start.renewal);
 assert.equal(Object.hasOwn(results[1], "renewal"), false);
 assert.equal(results.every(value => validateStudyIntervalBatch(value).ok), true);
});
test("clock/model changes split partial windows and do not silently mix compatibility", async () => {
  const { policy } = await studyReady(), first = await detail(0), second = await detail(1), third = await detail(2);
  second.capture.clockSyncId = "clock-2"; second.capture.clockUncertaintyMs = 2;
  third.capture.clockSyncId = "clock-2"; third.capture.clockUncertaintyMs = 2;
  third.expectedModel = { ...structuredClone(studyModel), modelId: "other-model" }; third.analysis.submission.model = third.expectedModel;
  const parts = studyIntervalParts(plan(), [first, second, third], policy, at(60_000), true);
  assert.equal(parts.length, 3);
  for (const part of parts) assert.equal(validateStudyIntervalBatch(batch(part, policy)).ok, true);
  assert.equal(parts[1].samples[0].contiguousToPrevious, true);
  assert.equal(parts[2].samples[0].contiguousToPrevious, false); assert.equal(parts[2].samples[0].status, "excluded");
});
test("ordinal alias/cadence changes fail closed instead of using capture sequence or row index", async () => {
  const { policy } = await studyReady(), row = await detail(0); row.slotOrdinal = 5;
  assert.throws(() => studyIntervalParts(plan(), [row], policy, at(60_000), true), /invalid_interval_source/);
});
test("uncertainty drift within one clock profile uses a conservative maximum without making per-photo intervals", async () => {
  const { policy } = await studyReady(), rows = [await detail(0), await detail(1), await detail(2)];
  rows[0].capture.clockUncertaintyMs = 1.5; rows[1].capture.clockUncertaintyMs = 1.8; rows[2].capture.clockUncertaintyMs = 2.1;
  const parts = studyIntervalParts(plan(), rows, policy, at(60_000), true);
  assert.equal(parts.length, 1); assert.equal(parts[0].clock.clockUncertaintyMs, 2.1); assert.equal(batch(parts[0], policy).runs.length, 1);
});
test("scheduled slot crossing an actual-time bucket does not create a duplicate missing ordinal", async () => {
  const { policy } = await studyReady(), source = plan(), row = await detail(44);
  source.start.reading.capturedAt = at(19_990);
  row.scheduledAt = at(899_990); row.capture.capturedAt = at(900_010);
  const parts = studyIntervalParts(source, [row], policy, at(920_010), true);
  assert.equal(parts[0].coverage.expectedObservations, 45); assert.equal(parts[0].coverage.expectedCapturedObservations, 0);
  assert.equal(parts[0].samples.some(sample => sample.slotOrdinal === 44), false);
  assert.equal(parts[1].samples[0].slotOrdinal, 44); assert.equal(parts[1].samples[0].captured, true);
  const ordinals = parts.flatMap(part => part.samples.map(sample => sample.slotOrdinal));
  assert.equal(new Set(ordinals).size, ordinals.length);
});
test("unresolved target preserves missing schedule counts without claiming assigned-place eligibility", async () => {
  const { policy } = await studyReady(), source = { ...plan(), targetScope: "unresolved" };
  const parts = studyIntervalParts(source, [], policy, at(60_000), true);
  assert.equal(parts[0].coverage.expectedObservations, 3); assert.ok(parts[0].samples.every(sample => !sample.targetEligible));
});
test("a thirteen-hour plan is bounded per 15-minute batch rather than by the day's raw observation count", async () => {
  const { policy } = await studyReady(), template = await detail(0);
  const rows = Array.from({ length: 2340 }, (_, ordinal) => ({ ...template, slotOrdinal: ordinal, scheduledAt: at(ordinal * 20_000),
    capture: { ...template.capture, captureId: `capture-${ordinal}`, capturedAt: at(ordinal * 20_000), analysisSlotId: `plan_${ordinal}` } }));
  const parts = studyIntervalParts(plan(), rows, policy, at(46_800_000), true);
  assert.equal(parts.length, 52); assert.equal(parts.reduce((n, part) => n + part.samples.length, 0), 2340);
  for (const part of parts) assert.equal(validateStudyIntervalBatch(batch(part, policy)).ok, true);
});
function batchesFor(source, parts, policy, prefix = "continuity") {
  return parts.map((part, i) => buildStudyIntervalPart(source, policy, part, { intervalId: `${prefix}-interval-${i}`, batchId: `${prefix}-batch-${i}`, revision: 1, previousRevisionHash: null }));
}
async function behaviorRows(count, factors) {
  const rows = [];
  for (let ordinal = 0; ordinal < count; ordinal++) {
    const row = await detail(ordinal);
    row.capture.clockSyncId = `clock-profile-${Math.floor(ordinal / 15)}`;
    row.analysis.submission.factors = factors;
    rows.push(row);
  }
  return rows;
}
test("twenty-minute absence across four five-minute clock profiles stays one episode and charges only observations beyond grace", async () => {
  const { policy } = await studyReady(), source = plan(); source.start.reading.clockSyncId = "clock-profile-0";
  const rows = await behaviorRows(60, { person_visible: "no", phone_interaction: "no", head_down: "no", reading_or_writing: "no", desk_resting: "no" });
  const parts = studyIntervalParts(source, rows, policy, at(1_200_000), true);
  assert.equal(parts.length, 4); assert.equal(new Set(parts.map(part => part.clock.clockSyncId)).size, 4);
  assert.ok(parts.slice(1).every(part => part.samples[0].contiguousToPrevious));
  const values = batchesFor(source, parts, policy), merged = mergeStudyIntervals(values, policy.recentAnalysisPolicy);
  assert.equal(merged.episodes.length, 1); assert.equal(merged.episodes[0].reason, "absence_observed");
  assert.equal(merged.episodes[0].observationCount, 60); assert.equal(merged.episodes[0].firstObservedAt, at(0));
  assert.equal(merged.episodes[0].lastObservedAt, at(1_180_000));
  assert.deepEqual(merged.absence, { grace: 46, charged: 14, unknown: 0 });
  assert.ok(parts.flatMap(part => part.samples).filter(sample => sample.at <= at(900_000)).length === merged.absence.grace);
});
test("normal clock renewal also preserves a phone episode while a missing scheduled capture breaks continuity", async () => {
  const { policy } = await studyReady(), source = plan(); source.start.reading.clockSyncId = "clock-profile-0";
  const rows = await behaviorRows(60, { ...studyFactors, phone_interaction: "yes" });
  let parts = studyIntervalParts(source, rows, policy, at(1_200_000), true);
  const merged = mergeStudyIntervals(batchesFor(source, parts, policy), policy.recentAnalysisPolicy);
  assert.equal(merged.episodes.length, 1); assert.equal(merged.episodes[0].reason, "phone_interaction_observed");
  const missing = rows.filter(row => row.slotOrdinal !== 15);
  parts = studyIntervalParts(source, missing, policy, at(1_200_000), true);
  const afterMiss = parts.flatMap(part => part.samples).find(sample => sample.slotOrdinal === 16);
  assert.equal(afterMiss.contiguousToPrevious, false);
  assert.equal(mergeStudyIntervals(batchesFor(source, parts, policy, "missing"), policy.recentAnalysisPolicy).episodes.length, 2);
});
test("clock renewal does not bridge a nonnormal actual capture time or a changed original tab binding", async () => {
  const { policy } = await studyReady(), source = plan(), rows = [await detail(0), await detail(1)];
  rows[1].capture.clockSyncId = "clock-renewed";
  rows[1].capture.capturedAt = at(24_000); // Beyond this fixture's 500ms lateness + 1000ms frame deadline.
  const parts = studyIntervalParts(source, rows, policy, at(40_000), true);
  assert.equal(parts.at(-1).samples[0].contiguousToPrevious, false);
  rows[1].run.binding = { ...rows[1].run.binding, clientInstanceId: "another-tab", sessionRevision: 2 };
  assert.throws(() => studyIntervalParts(source, rows, policy, at(40_000), true), /invalid_interval_source/);
});
test("a new plan/clock generation cannot bridge the previous plan's episode or absence grace", async () => {
  const { policy } = await studyReady(), first = plan(), second = structuredClone(plan());
  first.start.reading.clockSyncId = "clock-profile-0";
  second.start.planId = "next-plan"; second.start.reading.capturedAt = at(300_000); second.start.reading.generation = "next-generation";
  second.start.reading.observedMonotonicMs = 0; second.start.reading.clockSyncId = "clock-profile-next-generation";
  const factors = { person_visible: "no", phone_interaction: "no", head_down: "no", reading_or_writing: "no", desk_resting: "no" };
  const firstRows = await behaviorRows(15, factors), secondRows = await behaviorRows(15, factors);
  for (const row of secondRows) {
    row.run.slotIdPrefix = "next-plan"; row.capture.analysisSlotId = `next-plan_${row.slotOrdinal}`;
    row.capture.capturedAt = at(300_000 + row.slotOrdinal * 20_000); row.scheduledAt = row.capture.capturedAt;
    row.capture.clockSyncId = "clock-profile-next-generation";
  }
  const one = batchesFor(first, studyIntervalParts(first, firstRows, policy, at(300_000), true), policy, "old-plan");
  const twoParts = studyIntervalParts(second, secondRows, policy, at(600_000), true);
  assert.equal(twoParts[0].samples[0].contiguousToPrevious, false);
  const merged = mergeStudyIntervals([...one, ...batchesFor(second, twoParts, policy, "new-plan")], policy.recentAnalysisPolicy);
  assert.equal(merged.episodes.length, 2); assert.equal(merged.absence.charged, 0);
});
test("five-minute clock renewal over a thirteen-hour plan keeps all 156 parts while recent selector consumes full history and returns six", async () => {
  const { policy } = await studyReady(), source = plan(), template = await detail(0);
  source.start.reading.clockSyncId = "clock-profile-0";
  const rows = Array.from({ length: 2340 }, (_, ordinal) => ({ ...template, slotOrdinal: ordinal, scheduledAt: at(ordinal * 20_000),
    capture: { ...template.capture, captureId: `capture-${ordinal}`, capturedAt: at(ordinal * 20_000), analysisSlotId: `plan_${ordinal}`, clockSyncId: `clock-profile-${Math.floor(ordinal / 15)}` } }));
  const parts = studyIntervalParts(source, rows, policy, at(46_800_000), true), values = batchesFor(source, parts, policy, "long-clock");
  assert.equal(parts.length, 156); assert.equal(parts.reduce((n, part) => n + part.samples.length, 0), 2340);
  assert.ok(parts.slice(1).every(part => part.samples[0].contiguousToPrevious));
  const sources = await Promise.all(values.map(async batch => ({ batch, contentHash: await studyHash(batch) })));
  const selected = selectStudyRecentStateSources(sources, at(46_800_000));
  assert.equal(selected.length, 6); assert.equal(selected.reduce((n, s) => n + s.batch.summary.counts.capturesReceived, 0), 90);
  assert.equal(mergeStudyIntervals(values, policy.recentAnalysisPolicy).summary.counts.capturesReceived, 2340);
});
test("normal +100ms capture jitter aligns renewed profiles to scheduled slots without empty fragments or lost coverage", async () => {
  const { policy } = await studyReady(), source = plan(); source.start.reading.clockSyncId = "clock-profile-0";
  const rows = await behaviorRows(60, { person_visible: "no", phone_interaction: "no", head_down: "no", reading_or_writing: "no", desk_resting: "no" });
  for (const row of rows) row.capture.capturedAt = at(row.slotOrdinal * 20_000 + 100);
  const parts = studyIntervalParts(source, rows, policy, at(1_200_000), true);
  assert.equal(parts.length, 4);
  assert.deepEqual(parts.map(part => part.window), [
    { start: at(0), end: at(300_000) }, { start: at(300_000), end: at(600_000) },
    { start: at(600_000), end: at(900_000) }, { start: at(900_000), end: at(1_200_000) },
  ]);
  assert.ok(parts.every(part => part.samples.length === 15 && part.coverage.expectedObservations === 15
    && part.coverage.expectedCapturedObservations === 15 && part.coverage.coveredPresenceObservations === 15));
  const merged = mergeStudyIntervals(batchesFor(source, parts, policy, "profile-jitter"), policy.recentAnalysisPolicy);
  assert.equal(merged.summary.counts.capturesReceived, 60); assert.equal(merged.summary.captureCoverage.value, 1);
  assert.equal(merged.summary.presenceCoverage.value, 1); assert.equal(merged.episodes.length, 1);
  assert.deepEqual(merged.absence, { grace: 46, charged: 14, unknown: 0 });
  assert.equal(merged.limitations.includes("missing_interval_analysis"), false);
});
test("a renewed profile cannot be moved before a previous actual capture or claim continuity across that inversion", async () => {
  const { policy } = await studyReady(), source = plan(); source.start.reading.clockSyncId = "clock-profile-0";
  const rows = await behaviorRows(16, { ...studyFactors, phone_interaction: "yes" });
  rows[14].capture.capturedAt = at(300_050);
  rows[14].run = { ...rows[14].run, policy: { ...rows[14].run.policy, frameTimeoutMs: 30_000 } };
  rows[15].capture.capturedAt = at(300_100);
  const parts = studyIntervalParts(source, rows, policy, at(320_000), true);
  assert.equal(parts.at(-1).window.start, at(300_100));
  assert.equal(parts.at(-1).samples[0].slotOrdinal, 15); assert.equal(parts.at(-1).samples[0].contiguousToPrevious, false);
  for (const value of batchesFor(source, parts, policy, "unsafe-profile")) assert.equal(validateStudyIntervalBatch(value).ok, true);
});
async function baseCrossingScenario({ renew = false, missing = null, status = null } = {}) {
  const { policy } = await studyReady(), source = plan(), anchor = 899_900;
  source.start.reading.capturedAt = at(anchor); source.start.reading.clockSyncId = "clock-profile-0";
  const rows = await behaviorRows(60, { person_visible: "no", phone_interaction: "no", head_down: "no", reading_or_writing: "no", desk_resting: "no" });
  for (const row of rows) {
    row.scheduledAt = at(anchor + row.slotOrdinal * 20_000); row.capture.capturedAt = at(anchor + row.slotOrdinal * 20_000 + 200);
    if (!renew) row.capture.clockSyncId = "clock-profile-0";
    if (row.slotOrdinal === 45 && status === "unknown") row.analysis.submission.factors = { ...row.analysis.submission.factors, person_visible: "unknown" };
    if (row.slotOrdinal === 45 && status === "failed") row.analysis.submission = { ...row.analysis.submission, inferenceStatus: "failed", factors: null, failureReason: "model_error" };
    if (row.slotOrdinal === 45 && status === "pending") row.analysis = null;
  }
  const parts = studyIntervalParts(source, rows.filter(row => row.slotOrdinal !== missing), policy, at(anchor + 1_200_000), true);
  const values = batchesFor(source, parts, policy, `base-${renew}-${missing ?? status ?? "complete"}`);
  return { parts, values, merged: mergeStudyIntervals(values, policy.recentAnalysisPolicy) };
}
test("base-bucket crossing and combined clock renewal preserve complete whole-plan slot coverage and one absence episode", async () => {
  for (const renew of [false, true]) {
    const { parts, values, merged } = await baseCrossingScenario({ renew });
    assert.ok(parts.every(part => Number.isSafeInteger(part.coverage.expectedFirstSlotOrdinal)));
    assert.ok(parts.some(part => part.coverage.expectedObservations === 1 && part.samples.length === 0));
    for (const value of values) assert.equal(validateStudyIntervalBatch(value).ok, true);
    assert.equal(merged.summary.counts.capturesReceived, 60); assert.equal(merged.summary.counts.missingExpected, 0);
    assert.deepEqual(merged.summary.captureCoverage, { numerator: 60, denominator: 60, value: 1 });
    assert.deepEqual(merged.summary.presenceCoverage, { numerator: 60, denominator: 60, value: 1 });
    assert.equal(merged.episodes.length, 1); assert.deepEqual(merged.absence, { grace: 46, charged: 14, unknown: 0 });
    assert.equal(merged.limitations.includes("missing_interval_analysis"), false);
  }
});
test("actual missing capture across a base/profile boundary stays missing and cannot renew absence grace", async () => {
  const { merged } = await baseCrossingScenario({ renew: true, missing: 45 });
  assert.equal(merged.summary.counts.capturesReceived, 59); assert.equal(merged.summary.counts.missingExpected, 1);
  assert.deepEqual(merged.summary.captureCoverage, { numerator: 59, denominator: 60, value: 59 / 60 });
  assert.deepEqual(merged.summary.presenceCoverage, { numerator: 59, denominator: 60, value: 59 / 60 });
  assert.equal(merged.episodes.length, 2); assert.deepEqual(merged.absence, { grace: 45, charged: 0, unknown: 14 });
});
test("unknown, failed and pending captures fulfill only capture coverage across the bucket boundary", async () => {
  for (const status of ["unknown", "failed", "pending"]) {
    const { merged } = await baseCrossingScenario({ renew: true, status });
    assert.equal(merged.summary.counts.capturesReceived, 60); assert.equal(merged.summary.counts.missingExpected, 0);
    assert.deepEqual(merged.summary.captureCoverage, { numerator: 60, denominator: 60, value: 1 });
    assert.deepEqual(merged.summary.presenceCoverage, { numerator: 59, denominator: 60, value: 59 / 60 });
    assert.equal(merged.summary.counts.absent, 59); assert.equal(merged.episodes.length, 2);
    assert.deepEqual(merged.absence, { grace: 45, charged: 0, unknown: 14 });
    assert.equal(merged.summary.counts[status === "unknown" ? "unknownPresence" : status], 1);
  }
});

test("remote review: scheduled-before/captured-after renewed clock has a stable first sealed prefix", async () => {
  const { policy } = await studyReady(), source = plan(), anchor = 19_900;
  source.start.reading.capturedAt = at(anchor); source.start.reading.clockSyncId = "initial-clock";
  const rows = await behaviorRows(90, { person_visible:"no",phone_interaction:"no",head_down:"no",reading_or_writing:"no",desk_resting:"no" });
  for(const row of rows){row.scheduledAt=at(anchor+row.slotOrdinal*20_000);row.capture.capturedAt=at(anchor+row.slotOrdinal*20_000+(row.slotOrdinal===44?200:0));row.capture.clockSyncId=row.slotOrdinal<44?"initial-clock":"renewed-clock";}
  const first=studyIntervalParts(source,rows,policy,at(900_000),true),second=studyIntervalParts(source,rows,policy,at(1_800_000),true);
  assert.deepEqual(first,second.filter(p=>p.window.end<=at(900_000)),"a known late frame's scheduled profile boundary must already be frozen by the first seal");
  assert.deepEqual(first.map(p=>p.window),[{start:at(anchor),end:at(899_900)},{start:at(899_900),end:at(900_000)}]);
  assert.equal(first.at(-1).clock.clockSyncId,"renewed-clock");assert.equal(first.at(-1).samples.length,0);
  const merged=mergeStudyIntervals(batchesFor(source,second,policy,"stable-prefix"),policy.recentAnalysisPolicy);
  assert.equal(merged.summary.counts.capturesReceived,90);assert.equal(merged.summary.counts.missingExpected,0);assert.equal(merged.summary.captureCoverage.value,1);assert.equal(merged.episodes.length,1);
});

test("scheduled-before-cutoff model changes are fixed early while incompatible late pixels retain their actual time and quality",async()=>{
 const {policy}=await studyReady(),source=plan(),anchor=19_900;source.start.reading.capturedAt=at(anchor);
 const rows=await behaviorRows(46,{person_visible:"yes",phone_interaction:"no",head_down:"yes",reading_or_writing:"yes",desk_resting:"no"});
 const foreignModel={...policy.model,modelArtifactSha256:"d".repeat(64)};
 for(const row of rows){row.scheduledAt=at(anchor+row.slotOrdinal*20_000);row.capture.capturedAt=at(anchor+row.slotOrdinal*20_000+(row.slotOrdinal===44?200:0));row.capture.clockSyncId=source.start.reading.clockSyncId;if(row.slotOrdinal>=44)row.expectedModel=foreignModel;}
 const first=studyIntervalParts(source,rows,policy,at(900_000),true),next=studyIntervalParts(source,rows,policy,at(940_000),true);
 assert.deepEqual(first,next.filter(p=>p.window.end<=at(900_000)));assert.deepEqual(first.at(-1).model,foreignModel);assert.equal(first.at(-1).samples.length,0);
 const late=next.flatMap(p=>p.samples).find(s=>s.slotOrdinal===44);assert.equal(late.at,at(900_100));assert.equal(late.status,"excluded");assert.ok(late.exclusionReasons.includes("model_incompatible"));
 // A genuinely ambiguous late transition cannot be aligned to a scheduled time or make a future fragment in the closed prefix.
 rows[44].capture.capturedAt=at(908_000);rows[45].capture.capturedAt=at(928_000);
 const unsafe=studyIntervalParts(source,rows,policy,at(900_000),true),unsafeNext=studyIntervalParts(source,rows,policy,at(940_000),true);
 assert.deepEqual(unsafe.map(p=>p.window),[{start:at(anchor),end:at(900_000)}]);
 assert.equal(unsafeNext.flatMap(p=>p.samples).find(s=>s.slotOrdinal===44).contiguousToPrevious,false);
});
