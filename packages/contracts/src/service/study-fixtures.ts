import { createRosterFixturePages, createUnavailableRosterFixture, serviceFixtureNow } from "./fixtures.js";
import type { StoredCapture, ObservationRevision, FocusObservation, ModelProvenance } from "./observation.js";
import type { RecordedSessionEvent } from "./study-session.js";
import { createRosterSnapshot, observationRatio, type StudyPeriod, type DayFacts,
  type FacilityReportRevision, type DashboardSnapshot, type FocusSummary, type ReportRevision } from "./study-read-models.js";

/** Test-only, fictional inputs. These times and rule versions are NOT operating defaults. */
export function createStudyPeriodFixture(): StudyPeriod {
  return { facilityId: "facility-a", serviceDate: "2026-11-03", start: "2026-11-03T00:00:00.000Z",
    end: "2026-11-03T13:00:00.000Z", timezone: "Asia/Seoul", dayPolicyVersion: "fixture-day-v1" };
}
export function createNoDataFocusFixture(): FocusSummary {
  return { unit: "observation_reference_index", mode: "research", value: null, seatedMean: null,
    scoreDefinitionVersion: null, absencePolicyVersion: null, calibrationVersion: null,
    aggregationVersion: "fixture-aggregation-v1", samplingPolicyVersions: [], seatedEligibleObservations: 0,
    graceAbsenceObservations: 0, countedAbsenceObservations: 0, unknownObservations: 0,
    excludedObservations: 0, receivedObservations: 0, expectedObservations: null,
    withheldReasons: ["no_observations", "policy_unconfigured", "quality_unverified"] };
}
/** Missing photos never create absence metrics, a low score, or a positive daily finding. */
export function createStudyReadFixtures(): {
  readonly facts: readonly DayFacts[]; readonly reports: readonly ReportRevision[];
  readonly facility: FacilityReportRevision; readonly dashboards: readonly DashboardSnapshot[];
} {
  const period = createStudyPeriodFixture();
  const roster = createRosterSnapshot(createRosterFixturePages(), period);
  if (!roster.ok || roster.value.status !== "ready") throw new Error("invalid fictional roster");
  const facts: DayFacts[] = roster.value.students.map((student) => ({ studentId: student.studentId, period: { ...period },
    input: { dataCutoff: period.end, manifestHash: "0".repeat(64), selected: [], excluded: [] },
    sessionState: "unresolved", quality: "no_data", limitations: ["session_unresolved", "no_observations"],
    metrics: { person_visible: observationRatio(0, 0), phone_interaction: observationRatio(0, 0), head_down: observationRatio(0, 0),
      reading_or_writing: observationRatio(0, 0), desk_resting: observationRatio(0, 0) },
    focus: createNoDataFocusFixture(), episodes: [] }));
  const reports: ReportRevision[] = facts.map((fact) => ({ reportId: `fixture-report-${fact.studentId}`, revision: 1,
    facts: fact, generatedAt: period.end, publishedAt: period.end, ruleVersion: null,
    templateVersion: "fixture-template-v1", supersedes: null, findings: [], evidenceRefs: [],
    summary: "자료가 없고 학습 구간을 확인할 수 없어 하루 종합 판단을 유보합니다." }));
  return { facts, reports, facility: { facilityReportId: "fixture-facility-report", revision: 1,
    roster: roster.value, publicationSlot: "first_22", publicationState: "limited", dataCutoff: period.end,
    publishedAt: period.end, students: reports.map((report) => ({ status: "available", studentId: report.facts.studentId,
      reportId: report.reportId, revision: report.revision })) },
    dashboards: facts.map((fact) => ({ snapshotId: `fixture-dashboard-${fact.studentId}`, facilityId: period.facilityId,
      studentId: fact.studentId, windowMinutes: 30, windowStart: "2026-11-03T02:30:00.000Z", windowEnd: serviceFixtureNow,
      dataCutoff: serviceFixtureNow, latestObservation: null, focus: createNoDataFocusFixture(), quality: "no_data", episodes: [] })) };
}

function fixtureModel(name: string): ModelProvenance {
  return { modelId: `fixture-${name}`, modelArtifactSha256: "a".repeat(64),
    preprocessVersion: "fixture-preprocess-v1", decisionPolicyHash: "b".repeat(64) };
}
function unavailableFocus(captureId: string): FocusObservation {
  return { schemaVersion: 1, captureId, status: "incompatible", model: fixtureModel("b-incompatible"),
    labelSchemaVersion: "fixture-focus-v2", calibrationVersion: null, studyVisualSupport: null,
    rawScore: null, calibratedScore: null, knownProbability: null, headDirection: null, gazeDirection: null,
    visibility: null, reason: "incompatible_model" };
}
export interface ObservationContractFixture {
  readonly capture: StoredCapture;
  readonly observation: ObservationRevision;
}
/** Synthetic contracts, not generated model outputs, attested clocks, or real image assets. */
export function createObservationInputFixtures(): Readonly<Record<"success" | "unreadable" | "failed" | "incompatible", ObservationContractFixture>> {
  const make = (name: string, sequence: number): ObservationContractFixture => {
    const captureId = `fixture-capture-${name}`;
    const capturedAt = `2026-11-03T02:${50 + sequence}:00.000Z`;
    return { capture: { submission: { schemaVersion: 1, captureId, captureSequence: sequence,
      facilityId: "facility-a", studentId: "student-a", deviceId: "fixture-device-a", sessionId: "fixture-study-a",
      capturedAt, captureStreamId: "fixture-stream-a", capturePurpose: "study_analysis",
      samplingPolicyVersion: "fixture-sampling-v1", analysisScheduleVersion: "fixture-schedule-v1",
      analysisSlotId: `fixture-slot-${sequence}`, analysisEligibility: "eligible",
      clockSyncId: "fixture-clock-a", clockUncertaintyMs: 0, targetScope: "assigned_study_place",
      imageRef: { evidenceId: `fixture-evidence-${name}`, contentHash: "c".repeat(64) } },
      receivedAt: serviceFixtureNow, associationStatus: "matched", assignmentRevision: "fixture-assignment-v1", timeTrust: "verified" },
    observation: { receivedAt: serviceFixtureNow, compatibility: "compatible", submission: {
      schemaVersion: 1, observationId: `fixture-observation-${name}`, captureId, analysisRevision: 1,
      analyzedAt: capturedAt, inferenceStatus: "success", failureReason: null, model: fixtureModel("a"),
      factors: { person_visible: "yes", phone_interaction: "no", head_down: "yes", reading_or_writing: "yes", desk_resting: "no" },
      focus: { schemaVersion: 1, captureId, status: "success", model: fixtureModel("b"),
        labelSchemaVersion: "fixture-focus-v1", calibrationVersion: "fixture-calibration-v1", studyVisualSupport: "yes",
        rawScore: 0.7, calibratedScore: 0.8, knownProbability: 0.9,
        headDirection: { horizontal: "center", vertical: "down" }, gazeDirection: "unknown",
        visibility: { eyes: "occluded", face: "visible", hands: "visible", book: "visible" }, reason: null } } } };
  };
  const success = make("success", 0);
  const unreadableBase = make("unreadable", 1);
  const unreadable: ObservationContractFixture = { ...unreadableBase, observation: { ...unreadableBase.observation,
    submission: { ...unreadableBase.observation.submission,
      factors: { person_visible: "unknown", phone_interaction: "unknown", head_down: "unknown", reading_or_writing: "unknown", desk_resting: "unknown" },
      focus: { ...unreadableBase.observation.submission.focus!, studyVisualSupport: "unknown", rawScore: null,
        calibratedScore: null, knownProbability: null, headDirection: { horizontal: "unknown", vertical: "unknown" },
        visibility: { eyes: "occluded", face: "occluded", hands: "out_of_frame", book: "out_of_frame" }, reason: "insufficient_visibility" } } } };
  const failedBase = make("failed", 2);
  const failed: ObservationContractFixture = { ...failedBase, observation: { ...failedBase.observation,
    submission: { ...failedBase.observation.submission, inferenceStatus: "failed", factors: null, failureReason: "model_error", focus: null } } };
  const incompatibleBase = make("incompatible", 3);
  const incompatible: ObservationContractFixture = { ...incompatibleBase, observation: { ...incompatibleBase.observation,
    submission: { ...incompatibleBase.observation.submission, focus: unavailableFocus(incompatibleBase.capture.submission.captureId) } } };
  return { success, unreadable, failed, incompatible };
}

/** Hand-computed examples for parallel consumers. No aggregation or management policy is activated. */
export function createStudyReadScenarioFixtures() {
  const noData = createStudyReadFixtures();
  const period = createStudyPeriodFixture();
  const samples: ObservationContractFixture[] = [0, 1].map((index) => {
    const base = createObservationInputFixtures().success;
    const captureId = `fixture-phone-capture-${index}`;
    const capturedAt = `2026-11-03T02:${50 + index}:00.000Z`;
    const imageRef = { evidenceId: `fixture-phone-evidence-${index}`, contentHash: "d".repeat(64) };
    return { capture: { ...base.capture, submission: { ...base.capture.submission, captureId, capturedAt,
      captureSequence: index, analysisSlotId: `fixture-slot-${index}`, imageRef } },
    observation: { ...base.observation, submission: { ...base.observation.submission, captureId, analyzedAt: capturedAt,
      observationId: `fixture-phone-observation-${index}`,
      factors: { person_visible: "yes", phone_interaction: "yes", head_down: "yes", reading_or_writing: "no", desk_resting: "no" },
      focus: { ...base.observation.submission.focus!, captureId, studyVisualSupport: "no", rawScore: 0.2 + index * 0.2,
        calibratedScore: 0.2 + index * 0.2 } } } };
  });
  const evidenceRefs = samples.map((sample) => sample.capture.submission.imageRef!);
  const episode = { episodeId: "fixture-phone-episode", facilityId: "facility-a", studentId: "student-a",
    sessionId: "fixture-study-a", reason: "phone_interaction_observed" as const,
    firstObservedAt: samples[0]!.capture.submission.capturedAt, lastObservedAt: samples[1]!.capture.submission.capturedAt,
    captureIds: samples.map((sample) => sample.capture.submission.captureId), maxObservedGapMs: 60_000,
    policyVersion: "fixture-only-not-operational", status: "candidate" as const, evidenceRefs };
  const focus: FocusSummary = { ...createNoDataFocusFixture(), value: 30, seatedMean: 0.3,
    scoreDefinitionVersion: "fixture-score-v1", absencePolicyVersion: "fixture-grace-v1",
    calibrationVersion: "fixture-calibration-v1", samplingPolicyVersions: ["fixture-sampling-v1"],
    seatedEligibleObservations: 2, receivedObservations: 2, expectedObservations: 2, withheldReasons: [] };
  const fact: DayFacts = { ...noData.facts[0]!, sessionState: "observed", quality: "limited", limitations: ["fixture_policy_only"],
    input: { dataCutoff: period.end, manifestHash: "e".repeat(64), excluded: [],
      selected: samples.map(({ observation: { submission } }) => ({ captureId: submission.captureId,
        observationId: submission.observationId, analysisRevision: submission.analysisRevision })) },
    metrics: { person_visible: observationRatio(2, 2), phone_interaction: observationRatio(2, 2), head_down: observationRatio(2, 2),
      reading_or_writing: observationRatio(0, 2), desk_resting: observationRatio(0, 2) }, focus, episodes: [episode] };
  const report: ReportRevision = { ...noData.reports[0]!, facts: fact, ruleVersion: "fixture-only-not-operational",
    evidenceRefs, findings: [{ findingId: "fixture-finding-a", episodeIds: [episode.episodeId], kind: "limited_observation",
      text: "시험 정책 예시이므로 운영 판단을 유보합니다." }], summary: "사진 2장에서 휴대전화 상호작용이 관찰된 시험용 예시입니다." };
  const dashboard: DashboardSnapshot = { ...noData.dashboards[0]!, focus, quality: "limited", episodes: [episode],
    latestObservation: { captureId: samples[1]!.capture.submission.captureId, capturedAt: episode.lastObservedAt,
      factors: samples[1]!.observation.submission.factors } };
  const events: RecordedSessionEvent[] = (["start", "end"] as const).map((kind, index) => ({
    schemaVersion: 1, eventId: `fixture-event-${kind}`, sessionId: "fixture-study-a", facilityId: "facility-a",
    studentId: "student-a", deviceId: "fixture-device-a", sequence: index + 1, eventRevision: 1, kind,
    occurredAt: index === 0 ? "2026-11-03T02:45:00.000Z" : "2026-11-03T02:55:00.000Z",
    reason: { origin: "manual", code: null }, clockSyncId: "fixture-clock-a", clockUncertaintyMs: 0,
    receivedAt: serviceFixtureNow, timeTrust: "verified" }));
  const unavailable = createRosterSnapshot([createUnavailableRosterFixture()], period);
  if (!unavailable.ok) throw new Error("invalid fictional unavailable roster");
  const rosterUnavailable: FacilityReportRevision = { ...noData.facility, facilityReportId: "fixture-unavailable-roster",
    roster: unavailable.value, publicationState: "roster_unavailable", students: [] };
  const partialFailure: FacilityReportRevision = { ...noData.facility, facilityReportId: "fixture-partial-failure",
    students: [noData.facility.students[0]!, { status: "failed", studentId: "student-b", reason: "processing_failed" }] };
  return { noData, observed: { samples, events, fact, report, dashboard }, rosterUnavailable,
    partialFailure: { facility: partialFailure, reports: [report] } };
}
