import { createObservationInputFixtures, createRosterFixturePages } from "@runners-high/contracts";
const { structuredClone } = globalThis;

// Fictional explicit policies; none of these minima activate an operating policy.
export const at = (minutes) => new Date(Date.parse("2026-11-03T00:00:00.000Z") + minutes * 60000).toISOString();
export function aggregationFixture(states = ["yes", "yes", "no", "unknown"]) {
  const base = createObservationInputFixtures().success;
  const duration = Math.max(states.length, 1);
  const model = base.observation.submission.focus.model;
  const reason = { minObservations: 2, minSpanMs: 60000, prolongedSpanMs: 120000, minEpisodesForRepeat: 2, minPeriodsForRepeat: 2 };
  const input = {
    period: { facilityId: "facility-a", serviceDate: "2026-11-03", start: at(0), end: at(duration), timezone: "Asia/Seoul", dayPolicyVersion: "test-day-v1" },
    window: { start: at(0), end: at(duration) }, dataCutoff: at(duration + 1),
    rosterPages: createRosterFixturePages().map((p) => ({ ...p, effectiveAt: at(0), generatedAt: at(0) })),
    sessions: { status: "available", receivedAt: at(duration), completeFrom: at(-1), activeConfirmations: [],
      events: ["start", "end"].map((kind, index) => ({ schemaVersion: 1, eventId: `event-${index}`, sessionId: "fixture-study-a",
        facilityId: "facility-a", studentId: "student-a", deviceId: "fixture-device-a", sequence: index + 1, eventRevision: 1,
        kind, occurredAt: at(index * duration), reason: { origin: "manual", code: null }, clockSyncId: "fixture-clock-a",
        clockUncertaintyMs: 0, receivedAt: at(index * duration), timeTrust: "verified" })) },
    plans: [{ planId: "plan-a", facilityId: "facility-a", studentId: "student-a", deviceId: "fixture-device-a",
      sessionId: "fixture-study-a", captureStreamId: "fixture-stream-a", samplingPolicyVersion: "fixture-sampling-v1",
      analysisScheduleVersion: "fixture-schedule-v1", receivedAt: at(0), start: at(0), end: at(duration), anchorAt: at(0), cadenceMs: 60000, slotIdPrefix: "slot" }],
    captures: [], observations: [], context: [], policy: {
      version: "test-aggregate-v1", scope: "day", mode: "research", modelQuality: "research_validated", qualityEvidenceRef: "test-quality-evidence",
      periodMinutes: 10, maxExpectedSlots: 10000,
      quality: { minPresenceObservations: 1, minReceivedCoverage: 0.5, minPresenceCoverage: 0.5, minDistinctPeriods: 1 },
      focus: { version: "test-focus-v1", scoreDefinitionVersion: "test-score-v1", absencePolicyVersion: "test-absence-v1",
        calibrationVersion: "fixture-calibration-v1", labelSchemaVersion: "fixture-focus-v1",
        compatibleModelKeys: [JSON.stringify([model.modelId, model.modelArtifactSha256, model.preprocessVersion, model.decisionPolicyHash])],
        minScoredObservations: 1, minScoreCoverage: 0.5, graceMs: 900000, minReturnObservations: 2, minReturnSpanMs: 60000 },
      attention: { version: "test-attention-v1", rules: { absence_observed: { ...reason, minSpanMs: 900000, prolongedSpanMs: 900000 },
        phone_interaction_observed: { ...reason }, desk_resting_observed: { ...reason } },
        stableMinJointObservations: 2, stableMinJointRatio: 0.8, stableMinPresenceRatio: 0.8 },
    },
  };
  states.forEach((state, index) => {
    if (state === "missing") return;
    const captureId = `capture-${index}`;
    const capture = { ...structuredClone(base.capture), receivedAt: at(index + 0.01), submission: { ...structuredClone(base.capture.submission),
      captureId, captureSequence: index, capturedAt: at(index), analysisSlotId: `slot_${index}`,
      imageRef: { evidenceId: `evidence-${index}`, contentHash: "c".repeat(64) } } };
    input.captures.push(capture);
    const factors = state === "yes" ? { ...base.observation.submission.factors }
      : Object.fromEntries(Object.keys(base.observation.submission.factors).map((key) => [key, state === "no" ? "no" : "unknown"]));
    input.observations.push({ scope: { facilityId: "facility-a", studentId: "student-a", deviceId: "fixture-device-a" },
      captureLink: "linked", captureReceivedAt: capture.receivedAt,
      revision: { ...structuredClone(base.observation), receivedAt: at(index + 0.02), submission: { ...structuredClone(base.observation.submission),
        captureId, observationId: `observation-${index}`, analyzedAt: at(index + 0.01), factors,
        focus: { ...structuredClone(base.observation.submission.focus), captureId } } } });
  });
  return input;
}
