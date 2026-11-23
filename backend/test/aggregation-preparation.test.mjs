import test from "node:test";
import assert from "node:assert/strict";
import { validateFocusSummary, createUnavailableRosterFixture } from "@runners-high/contracts";
import { validateAggregationInput } from "../dist/aggregation/validation.js";
import { prepareStudent } from "../dist/aggregation/preparation.js";
import { aggregateFacility } from "../dist/aggregation/aggregate.js";
import { aggregationFixture, at } from "./support/aggregation-fixtures.mjs";
const { structuredClone } = globalThis;

const prepare = (input) => { const result = validateAggregationInput(input); assert.equal(result.ok, true, JSON.stringify(result)); return prepareStudent(result.value, "student-a"); };
const resultA = (input) => { const result = aggregateFacility(input); assert.equal(result.status, "available", JSON.stringify(result));
  const student = result.students.find((s) => s.studentId === "student-a"); assert.equal(student.status, "available"); return student.aggregate; };

test("all roster students remain, manual per-factor denominators and focus partitions", () => {
  const input = aggregationFixture();
  const result = aggregateFacility(input);
  assert.equal(result.status, "available"); assert.equal(result.students.length, 2);
  const a = resultA(input);
  assert.deepEqual(a.facts.metrics.person_visible, { numerator: 2, denominator: 3, value: 2 / 3 });
  assert.equal(a.facts.metrics.reading_or_writing.denominator, 2);
  assert.equal(a.counts.capturesReceived, 4); assert.equal(a.focus.expectedObservations, 4);
  assert.equal(validateFocusSummary(a.focus).ok, true);
  assert.equal(result.students[1].aggregate.facts.sessionState, "not_started");
  assert.equal(result.students[1].aggregate.focus.value, null);
});

test("input order, retransmission, and same pixels at distinct captures never reweight observations", () => {
  const input = aggregationFixture(Array(5).fill("yes"));
  const original = resultA(input);
  input.captures.push(structuredClone(input.captures[1])); input.observations.push(structuredClone(input.observations[1]));
  input.captures.reverse(); input.observations.reverse(); input.sessions.events.reverse();
  const prepared = prepare(input);
  assert.equal(prepared.duplicateCaptures, 1); assert.equal(prepared.duplicateObservations, 1);
  const repeated = resultA(input);
  assert.equal(repeated.counts.capturesReceived, 5); assert.equal(repeated.focus.value, original.focus.value);
  assert.equal(repeated.facts.input.manifestHash, original.facts.input.manifestHash);
});

test("all unique captures counted despite same schedule slot, ambiguity cannot inflate coverage", () => {
  const input = aggregationFixture(["yes", "yes"]);
  const capture = structuredClone(input.captures[0]); capture.submission.captureId = "extra"; capture.submission.capturedAt = at(0.5);
  capture.receivedAt = at(0.51); capture.submission.captureSequence = 99;
  const observation = structuredClone(input.observations[0]); observation.revision.submission.captureId = "extra";
  observation.revision.submission.focus.captureId = "extra"; observation.revision.submission.observationId = "extra-o";
  observation.captureReceivedAt = capture.receivedAt; observation.revision.receivedAt = at(0.52);
  input.captures.push(capture); input.observations.push(observation);
  const prepared = prepare(input); const result = resultA(input);
  assert.equal(prepared.expectedCapturedObservations, 1); assert.equal(result.counts.capturesReceived, 3);
  assert.equal(result.facts.metrics.person_visible.denominator, 3);
  assert(prepared.limitations.includes("ambiguous_schedule_mapping"));
});

test("future conflicts and future link payloads do not rewrite an earlier cutoff", () => {
  const input = aggregationFixture(["yes", "yes"]); const original = resultA(input);
  const capture = structuredClone(input.captures[0]); capture.receivedAt = at(10); capture.submission.studentId = "student-b";
  const observation = structuredClone(input.observations[0]); observation.revision.receivedAt = at(10);
  observation.revision.submission.factors.person_visible = "no";
  input.captures.push(capture); input.observations.push(observation);
  const after = resultA(input); assert.deepEqual(after, original);
});

test("capture identity conflicts retain every cutoff-visible variant and the current diagnostic row", () => {
  for (const offset of [-100, 5.5]) for (const foreignScope of [false, true]) {
    const input = aggregationFixture(Array(5).fill("yes"));
    const conflict = structuredClone(input.captures[0]);
    conflict.submission.capturedAt = at(offset); conflict.submission.sessionId = "other-session";
    conflict.receivedAt = at(5.6);
    if (foreignScope) { conflict.submission.facilityId = "facility-b"; conflict.submission.studentId = "student-b"; }
    input.captures.push(conflict);
    const a = resultA(input);
    assert.equal(a.counts.capturesReceived, 5); assert.equal(a.counts.seated, 4);
    assert.equal(a.counts.excluded, 1); assert.equal(a.counts.missingExpected, 1);
    assert.equal(a.exclusionCounts.conflicting_capture, 1);
    assert(a.facts.limitations.includes("conflicting_capture")); assert.equal(a.focus.value, null);
    assert.equal(a.findings.some((f) => f.reason === "stable_study_observation"), false);
    input.captures.reverse(); assert.deepEqual(resultA(input), a);
  }
});

test("out-of-window unrelated capture IDs and after-cutoff conflicts remain irrelevant", () => {
  const input = aggregationFixture(Array(5).fill("yes")); const original = resultA(input);
  for (const offset of [-100, 5.5]) {
    const unrelated = structuredClone(input.captures[0]);
    Object.assign(unrelated.submission, { captureId: `unrelated-${Math.abs(offset) * 10}`, capturedAt: at(offset), sessionId: "other-session" });
    input.captures.push(unrelated);
    const future = structuredClone(unrelated); future.submission.captureId = "capture-0"; future.receivedAt = at(7);
    input.captures.push(future);
  }
  assert.deepEqual(resultA(input), original);
});

test("conflicting required absence history cannot establish a fresh grace or charge current observations", () => {
  const input = aggregationFixture(Array(25).fill("no"));
  input.policy.scope = "window"; input.window.start = at(20);
  const conflict = structuredClone(input.captures[5]);
  conflict.submission.capturedAt = at(-100); conflict.submission.sessionId = "other-session";
  input.captures.push(conflict);
  const a = resultA(input);
  assert.equal(a.counts.absent, 5); assert.equal(a.focus.countedAbsenceObservations, 0);
  assert.equal(a.focus.graceAbsenceObservations, 0); assert.equal(a.focus.value, null);
  assert(a.facts.limitations.includes("conflicting_capture"));
  assert(a.absence.every((entry) => entry.disposition === "unknown"));
});

test("latest failed revision remains failed and never falls back to earlier success", () => {
  const input = aggregationFixture(["yes"]); const failure = structuredClone(input.observations[0]);
  Object.assign(failure.revision.submission, { observationId: "failed-v2", analysisRevision: 2, inferenceStatus: "failed", factors: null, failureReason: "model_error", focus: null });
  input.observations.push(failure); const a = resultA(input);
  assert.equal(a.counts.failed, 1); assert.equal(a.facts.metrics.person_visible.denominator, 0);
  assert.equal(a.focus.value, null); assert.equal(a.focus.unknownObservations, 1);
});

test("15 minute exact boundary is grace and only later observations count as absence penalty", () => {
  const a = resultA(aggregationFixture(Array(21).fill("no")));
  assert.equal(a.counts.absent, 21); assert.equal(a.focus.graceAbsenceObservations, 16);
  assert.equal(a.focus.countedAbsenceObservations, 5); assert.equal(a.focus.value, 0);
});

test("missing photo is neither absence nor a new grace, later chain stays uncertain", () => {
  const states = Array(25).fill("no"); states[5] = "missing";
  const input = aggregationFixture(states); const prepared = prepare(input); const a = resultA(input);
  assert.equal(prepared.rows.filter((r) => r.kind === "missing").length, 1);
  assert.equal(a.counts.absent, 24); assert.equal(a.counts.missingExpected, 1);
  assert.equal(a.focus.countedAbsenceObservations, 0);
  assert.equal(a.absence.find((x) => x.captureId === "capture-24").disposition, "unknown");
});

test("30/60 windows and operating-day crossing preserve the same absence origin", () => {
  const input = aggregationFixture(Array(60).fill("no")); input.policy.scope = "window";
  const full = resultA(input);
  input.window = { start: at(30), end: at(60) }; const recent = resultA(input);
  assert.equal(recent.focus.graceAbsenceObservations, 0); assert.equal(recent.focus.countedAbsenceObservations, 30);
  assert.deepEqual(recent.absence, full.absence.filter((x) => Number(x.captureId.split("-")[1]) >= 30));
  input.period.start = at(30); input.policy.scope = "day";
  assert.equal(resultA(input).focus.countedAbsenceObservations, 30);
});

test("separate short absences receive their own grace, no cumulative short-break penalty", () => {
  const states = Array.from({ length: 3 }, () => [...Array(5).fill("yes"), ...Array(10).fill("no")]).flat();
  const a = resultA(aggregationFixture(states));
  assert.equal(a.counts.absent, 30); assert.equal(a.focus.graceAbsenceObservations, 30);
  assert.equal(a.focus.countedAbsenceObservations, 0);
  assert.equal(a.focus.seatedEligibleObservations, 15); assert(Math.abs(a.focus.value - 80) < 1e-10);
});

test("unavailable session catalog and metadata-only photos cannot establish learning", () => {
  const input = aggregationFixture(["yes", "no"]); input.sessions.status = "unavailable";
  let a = resultA(input); assert.equal(a.facts.sessionState, "unresolved"); assert.equal(a.counts.presenceKnown, 0); assert.equal(a.focus.value, null);
  input.sessions.status = "available"; input.observations = [];
  a = resultA(input); assert.equal(a.counts.pending, 2); assert.equal(a.focus.receivedObservations, 0); assert.equal(a.focus.value, null);
});

test("active session requires independent continuity, confirmed live window differs from end-unknown day", () => {
  const input = aggregationFixture(Array(5).fill("yes")); input.sessions.events.pop(); input.policy.scope = "window";
  let a = resultA(input); assert.equal(a.facts.sessionState, "end_unknown"); assert.equal(a.counts.presenceKnown, 0);
  input.sessions.activeConfirmations = [{ sessionId: "fixture-study-a", through: at(5), receivedAt: at(5) }];
  a = resultA(input); assert.equal(a.facts.sessionState, "observed"); assert.equal(a.counts.presenceKnown, 5);
  input.policy.scope = "day"; assert.equal(resultA(input).facts.sessionState, "end_unknown");
});

test("partial or unavailable schedules keep counts but cannot fabricate full-day coverage", () => {
  const input = aggregationFixture(Array(5).fill("yes")); input.plans[0].end = at(2);
  let prepared = prepare(input); assert.equal(prepared.expectedObservations, null); assert(prepared.limitations.includes("schedule_unavailable"));
  let a = resultA(input); assert.equal(a.counts.seated, 5); assert.equal(a.focus.value, null);
  input.plans = null; prepared = prepare(input); a = resultA(input);
  assert.equal(prepared.expectedObservations, null); assert.equal(a.captureCoverage, null);
});

test("authorized break reduces eligible scheduled observations and does not silently bridge absence", () => {
  const input = aggregationFixture(Array(25).fill("no")); input.context = [{ exclusionId: "break-a", facilityId: "facility-a",
    studentId: "student-a", sessionId: "fixture-study-a", start: at(5), end: at(10), receivedAt: at(0), reason: "authorized_break", revision: 1 }];
  const prepared = prepare(input); assert.equal(prepared.expectedObservations, 20);
  const a = resultA(input); assert.equal(a.counts.excluded, 5); assert.equal(a.focus.countedAbsenceObservations, 0);
});

test("contradictory absence plus affirmative activity is preserved but excluded from judgment", () => {
  const input = aggregationFixture(["no", "yes"]); input.observations[0].revision.submission.factors.reading_or_writing = "yes";
  const a = resultA(input); assert.equal(a.counts.inconsistent, 1); assert.equal(a.counts.absent, 0);
  assert.equal(a.facts.metrics.person_visible.denominator, 1);
});

test("roster unavailable is explicit; per-student planning failure retains the student row", () => {
  const input = aggregationFixture(); input.rosterPages = [createUnavailableRosterFixture()];
  assert.equal(aggregateFacility(input).status, "roster_unavailable");
  input.rosterPages = aggregationFixture().rosterPages; input.policy.maxExpectedSlots = 2;
  const result = aggregateFacility(input); assert.equal(result.status, "available"); assert.equal(result.students.length, 2);
  assert.equal(result.students[0].status, "failed"); assert.equal(result.students[1].status, "available");
  assert.equal(result.counts.processingFailedStudents, 1);
});

test("malformed policy and clocks fail closed without enabling guessed defaults", () => {
  const input = aggregationFixture(); input.policy.focus.graceMs = 300000;
  assert.equal(aggregateFacility(input).status, "invalid_input");
  input.policy.focus.graceMs = 900000; input.policy.attention.rules.absence_observed.minSpanMs = 300000;
  assert.equal(aggregateFacility(input).status, "invalid_input");
  input.policy.attention.rules.absence_observed.minSpanMs = 900000; input.window.end = at(100);
  assert.equal(aggregateFacility(input).status, "invalid_input");
});

test("context revision choice and plan retransmission are deterministic at cutoff", () => {
  const input = aggregationFixture(Array(4).fill("yes"));
  const context = { exclusionId: "break-a", facilityId: "facility-a", studentId: "student-a", sessionId: "fixture-study-a",
    start: at(0), end: at(1), receivedAt: at(1), reason: "authorized_break", revision: 1 };
  input.context = [context, { ...context, end: at(2) }, { ...context, start: at(10), end: at(11), revision: 2 }];
  const original = prepare(input);
  input.context.reverse(); input.plans.push({ ...input.plans[0], receivedAt: at(2) });
  assert.equal(prepare(input).inputManifestHash, original.inputManifestHash);
  assert.equal(resultA(input).counts.seated, 4);
});

test("sampling policy changes preserve segment counts and withhold a combined score", () => {
  const input = aggregationFixture(Array(6).fill("yes"));
  const second = { ...input.plans[0], planId: "plan-b", start: at(3), samplingPolicyVersion: "fixture-sampling-v2" };
  input.plans[0].end = at(3); input.plans.push(second);
  for (const c of input.captures.slice(3)) c.submission.samplingPolicyVersion = "fixture-sampling-v2";
  const a = resultA(input);
  assert.equal(a.counts.seated, 6); assert.deepEqual(a.policySegments.map((s) => s.captureIds.length), [3, 3]);
  assert.equal(a.focus.value, null); assert(a.focus.withheldReasons.includes("mixed_sampling_policy"));
});

test("overlapping sessions cannot double count expected learning or establish presence", () => {
  const input = aggregationFixture(["yes", "yes"]);
  input.sessions.events.push(...input.sessions.events.map((e) => ({ ...e, eventId: `${e.eventId}-b`, sessionId: "session-b" })));
  const a = resultA(input); assert.equal(a.counts.presenceKnown, 0); assert.equal(a.focus.expectedObservations, null);
  assert(a.facts.limitations.includes("overlapping_sessions"));
});

test("absence candidate minima are not reused as telephone/resting minima; versions use contract syntax", () => {
  const input = aggregationFixture(["yes", "yes"]); input.policy.version = "test.v1:research";
  assert.equal(validateAggregationInput(input).ok, true);
  assert.equal(input.policy.attention.rules.phone_interaction_observed.minSpanMs, 60000);
  assert.equal(input.policy.attention.rules.absence_observed.minSpanMs, 900000);
});

test("scheduled and actual capture window boundaries use an explicit coverage intersection", () => {
  const input = aggregationFixture(Array(31).fill("yes")); input.policy.scope = "window";
  input.window = { start: at(0.5), end: at(30.5) };
  input.captures[0].submission.capturedAt = at(0.6); input.captures[0].receivedAt = at(0.61);
  input.observations[0].captureReceivedAt = at(0.61); input.observations[0].revision.receivedAt = at(0.62);
  input.observations[0].revision.submission.analyzedAt = at(0.61);
  const prepared = prepare(input); assert.equal(prepared.expectedObservations, 30);
  assert.equal(prepared.expectedSlotIdsInWindow.length, 30);
  const a = resultA(input); assert.equal(a.counts.seated, 31);
  assert.deepEqual(a.presenceCoverage, { numerator: 30, denominator: 30, value: 1 });
  assert.equal(a.focus.seatedEligibleObservations, 31); assert(Math.abs(a.focus.value - 80) < 1e-10);
});

test("non-analysis photos remain excluded facts without breaking scheduled absence continuity", () => {
  const input = aggregationFixture(Array(21).fill("no")); const original = resultA(input);
  const capture = structuredClone(input.captures[0]); capture.submission.captureId = "general-capture";
  Object.assign(capture.submission, { capturedAt: at(0.5), capturePurpose: "general", analysisEligibility: "ineligible", analysisSlotId: null });
  capture.receivedAt = at(0.51);
  const observation = structuredClone(input.observations[0]); observation.revision.submission.captureId = "general-capture";
  observation.revision.submission.focus.captureId = "general-capture"; observation.revision.submission.observationId = "general-observation";
  observation.captureReceivedAt = at(0.51); observation.revision.receivedAt = at(0.52);
  input.captures.push(capture); input.observations.push(observation);
  const a = resultA(input); assert.equal(a.counts.capturesReceived, 22); assert.equal(a.counts.excluded, 1);
  assert.equal(a.focus.graceAbsenceObservations, 16); assert.equal(a.focus.countedAbsenceObservations, 5);
  assert.equal(a.focus.excludedObservations, 1); assert.deepEqual(a.absence, original.absence);
  assert.deepEqual(a.facts.episodes, original.facts.episodes);
});

test("excluded scheduled events still consume the bounded planning work allowance", () => {
  const input = aggregationFixture(Array(5).fill("yes")); input.policy.maxExpectedSlots = 2;
  input.context = [{ exclusionId: "break-all", facilityId: "facility-a", studentId: "student-a", sessionId: "fixture-study-a",
    start: at(0), end: at(5), receivedAt: at(0), reason: "authorized_break", revision: 1 }];
  const checked = validateAggregationInput(input); assert.equal(checked.ok, true);
  assert.throws(() => prepareStudent(checked.value, "student-a"), /expected_slot_limit/);
});

test("automatic and unknown pauses preserve restricted scope instead of declaring a stable day", () => {
  for (const origin of ["manual", "automatic", "unknown"]) {
    const input = aggregationFixture(Array(15).fill("yes")); const base = input.sessions.events[0];
    input.sessions.events = [["start", 0], ["pause", 3], ["resume", 10], ["end", 15]].map(([kind, time], index) => ({
      ...base, eventId: `event-${index}`, sequence: index + 1, kind, occurredAt: at(time), receivedAt: at(time),
      reason: { origin: kind === "pause" ? origin : "manual", code: null },
    }));
    const a = resultA(input); assert.equal(a.counts.seated, 8); assert.equal(a.counts.excluded, 7);
    if (origin === "manual") assert(a.findings.some((f) => f.kind === "stable_study_observation"));
    else {
      assert.equal(a.facts.quality, "limited"); assert.equal(a.focus.value, null);
      assert(!a.findings.some((f) => f.kind === "stable_study_observation"));
      assert(a.facts.limitations.includes(`${origin}_pause_observation_gap`));
    }
  }
});

test("unrelated old session captures and unlinked revisions cannot poison current facts or manifest", () => {
  const input = aggregationFixture(Array(21).fill("no")); const original = resultA(input);
  const capture = structuredClone(input.captures[0]); Object.assign(capture.submission, {
    captureId: "unrelated-old", capturedAt: at(-30), sessionId: "unrelated-session", analysisSlotId: "old-slot",
  }); capture.receivedAt = at(0);
  const old = structuredClone(input.observations[0]); Object.assign(old.revision.submission, {
    captureId: "unrelated-old", observationId: "unrelated-old-result", analyzedAt: at(-29),
  }); old.revision.submission.focus.captureId = "unrelated-old"; old.captureReceivedAt = at(0); old.revision.receivedAt = at(0.1);
  input.captures.push(capture); input.observations.push(old);
  assert.deepEqual(resultA(input), original);
  input.captures.pop(); old.captureLink = "pending_capture"; old.captureReceivedAt = null;
  assert.deepEqual(resultA(input), original);
});

test("different actual cadences remain separated even if producer reuses the same version strings", () => {
  const input = aggregationFixture(Array(15).fill("yes")); input.period.end = at(10); input.window.end = at(10);
  input.dataCutoff = at(11); input.sessions.receivedAt = at(10);
  input.sessions.events[1].occurredAt = at(10); input.sessions.events[1].receivedAt = at(10);
  const second = { ...input.plans[0], planId: "plan-b", start: at(5), end: at(10), anchorAt: at(5), cadenceMs: 30000, slotIdPrefix: "slotb" };
  input.plans[0].end = at(5); input.plans.push(second);
  input.captures.forEach((c, index) => {
    const time = index < 5 ? index : 5 + (index - 5) / 2;
    c.submission.capturedAt = at(time); c.receivedAt = at(time + 0.01);
    c.submission.analysisSlotId = index < 5 ? `slot_${index}` : `slotb_${index - 5}`;
    const o = input.observations[index]; o.captureReceivedAt = c.receivedAt;
    o.revision.receivedAt = at(time + 0.02); o.revision.submission.analyzedAt = at(time + 0.01);
  });
  const a = resultA(input); assert.equal(a.counts.seated, 15); assert.equal(a.focus.value, null);
  assert(a.focus.withheldReasons.includes("mixed_sampling_policy")); assert(a.facts.limitations.includes("mixed_sampling_cadence"));
  assert.equal(a.policySegments.length, 2);
  assert.deepEqual(a.policySegments.map((s) => [s.cadenceMs, s.captureIds.length]).sort((a, b) => a[0] - b[0]), [[30000, 10], [60000, 5]]);
  // A later window entirely inside one cadence is independently interpretable.
  input.policy.scope = "window"; input.window.start = at(5);
  const recent = resultA(input); assert.equal(recent.counts.seated, 10);
  assert(!recent.facts.limitations.includes("mixed_sampling_cadence")); assert(Math.abs(recent.focus.value - 80) < 1e-10);
});

test("wholly past terminal session, plan and context conflicts cannot poison an unrelated current window", () => {
  const input = aggregationFixture(Array(5).fill("yes")); const original = resultA(input);
  const base = input.sessions.events[0];
  const start = { ...base, eventId: "old-start", sessionId: "old-session", occurredAt: at(-100), receivedAt: at(-100) };
  const end = { ...start, eventId: "old-end", sequence: 2, kind: "end", occurredAt: at(-90), receivedAt: at(-90) };
  input.sessions.events.push(start, end, { ...end, reason: { origin: "automatic", code: null } });
  assert.deepEqual(resultA(input), original);
  const plan = { ...input.plans[0], planId: "old-plan", sessionId: "old-session", start: at(-100), end: at(-90), anchorAt: at(-100), receivedAt: at(-100) };
  input.plans.push(plan, { ...plan, cadenceMs: 30000 });
  assert.deepEqual(resultA(input), original);
  const context = { exclusionId: "old-context", facilityId: "facility-a", studentId: "student-a", sessionId: "old-session",
    start: at(-100), end: at(-90), receivedAt: at(-90), reason: "authorized_break", revision: 1 };
  input.context.push(context, { ...context, reason: "authorized_phone_study" });
  assert.deepEqual(resultA(input), original);
});

test("a cadence counts only in the triple intersection of plan, active interval and current window", () => {
  const input = aggregationFixture(Array(13).fill("yes")); input.period.end = at(15);
  input.window = { start: at(5), end: at(15) }; input.policy.scope = "window";
  input.dataCutoff = at(16); input.sessions.receivedAt = at(15); const base = input.sessions.events[0];
  input.sessions.events = [["start", 0], ["pause", 3], ["resume", 10], ["end", 15]].map(([kind, time], index) => ({
    ...base, eventId: `event-${index}`, sequence: index + 1, kind, occurredAt: at(time), receivedAt: at(time),
  }));
  const second = { ...input.plans[0], planId: "plan-b", start: at(8), end: at(15), anchorAt: at(8), cadenceMs: 30000, slotIdPrefix: "slotb" };
  input.plans[0].end = at(8); input.plans.push(second);
  input.captures.forEach((c, index) => {
    const time = index < 3 ? index : 10 + (index - 3) / 2;
    c.submission.capturedAt = at(time); c.receivedAt = at(time + 0.01);
    c.submission.analysisSlotId = index < 3 ? `slot_${index}` : `slotb_${index + 1}`;
    const o = input.observations[index]; o.captureReceivedAt = c.receivedAt;
    o.revision.receivedAt = at(time + 0.02); o.revision.submission.analyzedAt = at(time + 0.01);
  });
  const a = resultA(input); assert.equal(a.counts.seated, 10); assert.equal(a.focus.expectedObservations, 10);
  assert.deepEqual(a.policySegments.map((s) => s.cadenceMs), [30000]);
  assert(!a.facts.limitations.includes("mixed_sampling_cadence")); assert(Math.abs(a.focus.value - 80) < 1e-10);
});

test("current context/plan conflicts remain errors and a moved-out latest context never resurrects old exclusion", () => {
  const input = aggregationFixture(Array(5).fill("yes"));
  const context = { exclusionId: "context", facilityId: "facility-a", studentId: "student-a", sessionId: "fixture-study-a",
    start: at(1), end: at(2), receivedAt: at(0), reason: "authorized_break", revision: 1 };
  input.context = [context, { ...context, reason: "authorized_phone_study" }];
  assert.equal(aggregateFacility(input).students[0].status, "failed");
  input.context.push({ ...context, revision: 2, start: at(20), end: at(21) });
  assert.equal(resultA(input).counts.seated, 5);
  input.plans.push({ ...input.plans[0], cadenceMs: 30000 });
  assert.equal(aggregateFacility(input).students[0].status, "failed");
});

test("a session restart within supplied history cannot itself establish return and issue fresh absence grace", () => {
  const input = aggregationFixture(Array(21).fill("no")); const base = input.sessions.events[0];
  input.sessions.completeFrom = at(-100);
  input.sessions.events.push({ ...base, eventId: "prior-start", sessionId: "prior-session", occurredAt: at(-20), receivedAt: at(-20) },
    { ...base, eventId: "prior-end", sessionId: "prior-session", sequence: 2, kind: "end", occurredAt: at(-1), receivedAt: at(-1) });
  const a = resultA(input); assert.equal(a.focus.graceAbsenceObservations, 0); assert.equal(a.focus.countedAbsenceObservations, 0);
  assert.equal(a.focus.unknownObservations, 21);
});

test("relevance is selected by immutable plan ID, so past/future conflicting variants cannot hide a current conflict", () => {
  for (const [start, end] of [[-100, -90], [5, 10]]) {
    const input = aggregationFixture(Array(5).fill("yes")); const original = resultA(input);
    const variant = { ...input.plans[0], start: at(start), end: at(end), anchorAt: at(start) };
    input.plans.push(variant);
    assert.equal(aggregateFacility(input).students[0].status, "failed");
    variant.planId = "unrelated-plan";
    assert.deepEqual(resultA(input), original);
    variant.planId = "plan-a"; variant.receivedAt = at(7);
    assert.deepEqual(resultA(input), original);
  }
});
