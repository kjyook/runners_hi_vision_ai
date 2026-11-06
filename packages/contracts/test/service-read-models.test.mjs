import assert from "node:assert/strict";
import test from "node:test";
import { createRosterFixturePages, createEmptyRosterFixture, createUnavailableRosterFixture } from "../dist/service/fixtures.js";
import { createRosterSnapshot, observationRatio, validateStudyPeriod, validateFocusSummary } from "../dist/service/study-read-models.js";
import { createStudyPeriodFixture, createNoDataFocusFixture, createStudyReadFixtures,
  createObservationInputFixtures, createStudyReadScenarioFixtures } from "../dist/service/study-fixtures.js";
import { validateStoredCapture, validateObservationRevision } from "../dist/service/observation.js";
import { replayStudySession } from "../dist/service/study-session.js";

test("period requires supplied valid UTC boundaries, date and KST policy", () => {
  const period = createStudyPeriodFixture();
  assert.equal(validateStudyPeriod(period).ok, true);
  for (const change of [{ end: period.start }, { timezone: "UTC" }, { serviceDate: "2026-02-30" }, { dayPolicyVersion: "" }, { captureTime: period.start }])
    assert.equal(validateStudyPeriod({ ...period, ...change }).ok, false);
});
test("roster snapshot retains every registered student without photos", () => {
  const data = createStudyReadFixtures();
  assert.deepEqual(data.facility.students.map((s) => s.studentId), ["student-a", "student-b"]);
  for (const fact of data.facts) {
    assert.equal(fact.quality, "no_data");
    assert.equal(fact.sessionState, "unresolved");
    assert.equal(fact.metrics.person_visible.value, null);
    assert.equal(fact.focus.value, null);
    assert.deepEqual(fact.episodes, []);
    assert.equal(validateFocusSummary(fact.focus).ok, true);
  }
  assert.ok(data.reports.every((r) => r.findings.length === 0));
  assert.ok(data.dashboards.every((d) => d.latestObservation === null));
});
test("empty, unavailable, partial, mismatched roster remain different", () => {
  const p = createStudyPeriodFixture();
  assert.equal(createRosterSnapshot([createEmptyRosterFixture()], p).value.students.length, 0);
  assert.equal(createRosterSnapshot([createUnavailableRosterFixture()], p).value.reason, "provider_error");
  assert.equal(createRosterSnapshot(createRosterFixturePages().slice(0, 1), p).value.reason, "incomplete");
  assert.equal(createRosterSnapshot([], p).value.status, "unavailable");
  assert.equal(createRosterSnapshot(createRosterFixturePages(), { ...p, facilityId: "facility-b" }).ok, false);
});
test("observation ratios preserve denominators and reject impossible arithmetic", () => {
  assert.deepEqual(observationRatio(0, 0), { numerator: 0, denominator: 0, value: null });
  assert.equal(observationRatio(2, 5).value, 0.4);
  for (const values of [[1, 0], [-1, 5], [1.5, 2], [0, Infinity], [NaN, 2]])
    assert.throws(() => observationRatio(...values), RangeError);
});
test("focus summary distinguishes no data, zero score, and grace observations", () => {
  const summary = { ...createNoDataFocusFixture(), value: 0, seatedMean: 0, scoreDefinitionVersion: "fixture-score-v1",
    absencePolicyVersion: "fixture-grace-v1", calibrationVersion: "fixture-cal-v1", samplingPolicyVersions: ["sample-v1"],
    seatedEligibleObservations: 1, graceAbsenceObservations: 3, countedAbsenceObservations: 1,
    receivedObservations: 5, withheldReasons: [] };
  assert.equal(validateFocusSummary(summary).ok, true);
  assert.equal(validateFocusSummary({ ...summary, receivedObservations: 4 }).ok, false);
  assert.equal(validateFocusSummary({ ...summary, calibrationVersion: null }).ok, false);
  assert.equal(validateFocusSummary({ ...summary, seatedMean: null }).ok, false);
  assert.equal(validateFocusSummary({ ...summary, value: null }).ok, false);
  assert.equal(validateFocusSummary({ ...summary, value: NaN }).ok, false);
});
test("mixed sampling withholds a single score and preserves received counts", () => {
  const summary = { ...createNoDataFocusFixture(), samplingPolicyVersions: ["sampling-v1", "sampling-v2"],
    withheldReasons: ["mixed_sampling_policy"], unknownObservations: 4, receivedObservations: 4 };
  assert.equal(validateFocusSummary(summary).ok, true);
  assert.equal(validateFocusSummary({ ...summary, withheldReasons: ["quality_unverified"] }).ok, false);
  assert.equal(validateFocusSummary({ ...summary, value: 90, withheldReasons: [] }).ok, false);
});

test("shared input examples distinguish successful unknown, inference failure and independent B incompatibility", () => {
  const inputs = createObservationInputFixtures();
  for (const { capture, observation } of Object.values(inputs)) {
    assert.equal(validateStoredCapture(capture).ok, true);
    assert.equal(validateObservationRevision(observation).ok, true);
    assert.equal(capture.submission.captureId, observation.submission.captureId);
    assert.equal("imageBytes" in capture.submission, false);
  }
  assert.equal(inputs.success.observation.submission.focus.calibratedScore, 0.8);
  assert.equal(inputs.unreadable.observation.submission.inferenceStatus, "success");
  assert.deepEqual(new Set(Object.values(inputs.unreadable.observation.submission.factors)), new Set(["unknown"]));
  assert.equal(inputs.failed.observation.submission.factors, null);
  assert.equal(inputs.failed.observation.submission.failureReason, "model_error");
  assert.equal(inputs.incompatible.observation.submission.inferenceStatus, "success");
  assert.equal(inputs.incompatible.observation.submission.focus.status, "incompatible");
  assert.equal(inputs.incompatible.observation.submission.focus.calibratedScore, null);
});

test("observed fixture keeps session, capture, revision, episode and report references consistent", () => {
  const { observed } = createStudyReadScenarioFixtures();
  const { samples, fact, report, dashboard, events } = observed;
  const replay = replayStudySession(events, { sessionId: "fixture-study-a", dataCutoff: fact.input.dataCutoff });
  assert.equal(replay.status, "resolved");
  assert.equal(replay.endStatus, "explicit_end");
  assert.equal(validateFocusSummary(fact.focus).ok, true);
  const selected = new Map(fact.input.selected.map((item) => [item.captureId, item]));
  for (const { capture, observation } of samples) {
    assert.equal(validateStoredCapture(capture).ok, true);
    assert.equal(validateObservationRevision(observation).ok, true);
    assert.equal(capture.submission.studentId, fact.studentId);
    assert.equal(capture.submission.sessionId, replay.sessionId);
    assert.ok(replay.intervals.some((interval) => interval.state === "active"
      && interval.start <= capture.submission.capturedAt && capture.submission.capturedAt < interval.end));
    assert.equal(selected.get(capture.submission.captureId).observationId, observation.submission.observationId);
    assert.equal(selected.get(capture.submission.captureId).analysisRevision, observation.submission.analysisRevision);
  }
  assert.deepEqual(fact.episodes[0].captureIds, [...selected.keys()]);
  assert.deepEqual(report.findings[0].episodeIds, [fact.episodes[0].episodeId]);
  assert.deepEqual(report.evidenceRefs, samples.map((sample) => sample.capture.submission.imageRef));
  assert.equal(dashboard.latestObservation.captureId, samples[1].capture.submission.captureId);
  assert.equal(dashboard.studentId, report.facts.studentId);
  // Independently hand-check two research q values (0.2 and 0.4); not model confidence or elapsed minutes.
  assert.equal(Math.round(100 * (0.2 + 0.4) / 2), fact.focus.value);
  assert.equal(fact.focus.mode, "research");
  assert.equal(fact.episodes[0].reason, "phone_interaction_observed");
  assert.equal(fact.episodes[0].policyVersion, "fixture-only-not-operational");
  assert.equal(report.publishedAt, "2026-11-03T13:00:00.000Z");
  assert.equal(report.facts.input.dataCutoff, report.publishedAt);
});

test("unavailable roster and one failed student remain explicit instead of disappearing from facility reports", () => {
  const { noData, rosterUnavailable, partialFailure } = createStudyReadScenarioFixtures();
  assert.equal(rosterUnavailable.roster.status, "unavailable");
  assert.equal(rosterUnavailable.publicationState, "roster_unavailable");
  assert.deepEqual(rosterUnavailable.students, []);
  assert.deepEqual(partialFailure.facility.students.map((item) => item.studentId), noData.facility.roster.students.map((item) => item.studentId));
  assert.deepEqual(partialFailure.facility.students[1], { status: "failed", studentId: "student-b", reason: "processing_failed" });
  assert.equal(partialFailure.reports.length, 1);
  assert.equal(partialFailure.reports[0].reportId, partialFailure.facility.students[0].reportId);
  assert.equal(partialFailure.facility.publicationState, "limited");
});
