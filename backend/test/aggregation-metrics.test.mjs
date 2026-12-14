import assert from "node:assert/strict";
import test from "node:test";
import { createObservationInputFixtures, createStudyPeriodFixture, validateFocusSummary } from "@runners-high/contracts";
import { aggregateStudentMetrics } from "../dist/aggregation/metrics.js";

const epoch = Date.parse("2026-11-03T00:00:00.000Z");
const instant = (minutes) => new Date(epoch + minutes * 60_000).toISOString();
const model = createObservationInputFixtures().success.observation.submission.focus.model;
const modelKey = JSON.stringify([model.modelId, model.modelArtifactSha256, model.preprocessVersion, model.decisionPolicyHash]);

/** Deliberately permissive test thresholds. No value here is an operating default. */
function policy() {
  return { version: "test-aggregation-v1", scope: "window", mode: "research", modelQuality: "research_validated",
    qualityEvidenceRef: "test-only-not-field-evidence", periodMinutes: 30, maxExpectedSlots: 1000,
    quality: { minPresenceObservations: 1, minReceivedCoverage: 0, minPresenceCoverage: 0, minDistinctPeriods: 1 },
    focus: { version: "test-focus-policy", scoreDefinitionVersion: "test-score-v1", absencePolicyVersion: "test-grace-v1",
      calibrationVersion: "fixture-calibration-v1", labelSchemaVersion: "fixture-focus-v1", compatibleModelKeys: [modelKey],
      minScoredObservations: 1, minScoreCoverage: 0, graceMs: 900000, minReturnObservations: 2, minReturnSpanMs: 60000 },
    attention: { version: "test-attention-v1", rules: Object.fromEntries([
      "absence_observed", "phone_interaction_observed", "desk_resting_observed",
    ].map((reason) => [reason, { minObservations: 2, minSpanMs: 60000, prolongedSpanMs: 900000,
      minEpisodesForRepeat: 2, minPeriodsForRepeat: 2 }])), stableMinJointObservations: 2,
      stableMinJointRatio: 0.8, stableMinPresenceRatio: 0.8 } };
}

function row(minute, { factors = {}, focus = {}, ...overrides } = {}) {
  const fixture = createObservationInputFixtures().success;
  const captureId = `capture-${minute}`;
  const at = instant(minute);
  const values = factors === null ? null : { ...fixture.observation.submission.factors, ...factors };
  const revision = { ...fixture.observation, submission: { ...fixture.observation.submission,
    captureId, observationId: `observation-${minute}`, analyzedAt: at, factors: values,
    focus: focus === null ? null : { ...fixture.observation.submission.focus, captureId, ...focus } } };
  const capture = { ...fixture.capture, submission: { ...fixture.capture.submission, captureId, capturedAt: at,
    imageRef: { evidenceId: `evidence-${minute}`, contentHash: "a".repeat(64) } } };
  return { key: captureId, kind: "observation", at, capture, revision, hasReceivedObservation: true,
    status: "eligible", factors: values, inWindow: true, withinDay: true, operatingDayKey: "2026-11-03",
    targetEligible: true, exclusionReasons: [], expectedSlotId: `expected-${minute}`, continuityKey: "session-a",
    contiguousToPrevious: true, historyOriginKnown: false, samplingPolicyVersion: "test-sampling-v1",
    cadenceMs: 60_000, authorizedPhoneStudy: false, ...overrides };
}
function absent(minute, overrides = {}) {
  return row(minute, { factors: { person_visible: "no", phone_interaction: "no", head_down: "no",
    reading_or_writing: "no", desk_resting: "no" }, ...overrides });
}
function missing(minute) {
  return row(minute, { kind: "missing", capture: null, revision: null, factors: null,
    hasReceivedObservation: false, status: "missing" });
}
function failed(minute) {
  const value = row(minute, { status: "failed", factors: null });
  value.revision.submission.inferenceStatus = "failed";
  value.revision.submission.failureReason = "model_error";
  return value;
}
function prepared(rows, overrides = {}) {
  const current = rows.filter((item) => item.inWindow && item.targetEligible);
  return { studentId: "student-a", period: createStudyPeriodFixture(),
    window: { start: instant(0), end: instant(120) }, dataCutoff: instant(180), policy: policy(), rows,
    sessionState: "observed", limitations: [], expectedObservations: current.length,
    expectedCapturedObservations: new Set(current.filter((item) => item.capture !== null && item.expectedSlotId !== null)
      .map((item) => item.expectedSlotId)).size,
    expectedSlotIdsInWindow: [...new Set(current.flatMap((item) => item.expectedSlotId === null ? [] : [item.expectedSlotId]))],
    samplingPolicyVersions: [...new Set(current.flatMap((item) => item.samplingPolicyVersion ? [item.samplingPolicyVersion] : []))],
    duplicateCaptures: 0, duplicateObservations: 0, inputManifestHash: "0".repeat(64), ...overrides };
}
function analysis(absence = [], findings = []) {
  return { absence, findings, episodes: [], limitations: [] };
}
function disposition(minute, status) {
  return { captureId: `capture-${minute}`, disposition: status, originObservedAt: instant(0), chainId: "chain-a" };
}
function run(input, episodes = analysis()) {
  const result = aggregateStudentMetrics(input, episodes);
  assert.equal(validateFocusSummary(result.focus).ok, true, JSON.stringify(result.focus));
  assert.equal(result.focus.receivedObservations, result.focus.seatedEligibleObservations
    + result.focus.graceAbsenceObservations + result.focus.countedAbsenceObservations
    + result.focus.unknownObservations + result.focus.excludedObservations);
  return result;
}
const ratio = (numerator, denominator) => ({ numerator, denominator, value: denominator === 0 ? null : numerator / denominator });

test("all captures contribute once; presence, behavior and joint observations use their own denominators", () => {
  const rows = [row(0), row(1, { factors: { reading_or_writing: "no", phone_interaction: "yes", head_down: "unknown" },
    focus: { studyVisualSupport: "no", calibratedScore: 0.2 } }),
  row(2, { factors: { phone_interaction: "unknown" }, focus: { studyVisualSupport: "unknown", calibratedScore: 0.99 } }),
  absent(3), row(4, { status: "unknown", factors: { person_visible: "unknown", phone_interaction: "unknown",
    head_down: "unknown", reading_or_writing: "unknown", desk_resting: "unknown" } }), failed(5),
  row(6, { status: "pending", revision: null, factors: null, hasReceivedObservation: false }), missing(7)];
  const result = run(prepared(rows), analysis([disposition(3, "grace")]));
  assert.deepEqual(result.counts, { capturesReceived: 7, observationsReceived: 6, targetCaptures: 7,
    presenceKnown: 4, seated: 3, absent: 1, unknownPresence: 1, failed: 1, skipped: 0, pending: 1,
    missingExpected: 1, excluded: 0, inconsistent: 0 });
  assert.deepEqual(result.facts.metrics, { person_visible: ratio(3, 4), phone_interaction: ratio(1, 2),
    head_down: ratio(2, 2), reading_or_writing: ratio(2, 3), desk_resting: ratio(0, 3) });
  assert.deepEqual(result.jointStudyObservation, ratio(1, 2));
  assert.deepEqual(result.headWithReading, ratio(2, 2));
  assert.deepEqual(result.headWithResting, ratio(0, 2));
  assert.deepEqual(result.captureCoverage, ratio(7, 8));
  assert.deepEqual(result.presenceCoverage, ratio(4, 8));
  assert.equal(result.factorUnknownCounts.person_visible, 1);
  assert.equal(result.factorUnknownCounts.phone_interaction, 1);
  assert.equal(result.factorUnknownCounts.head_down, 1);
  assert.equal(result.focus.value, 50);
  assert.equal(result.focus.graceAbsenceObservations, 1);
  assert.equal(result.focus.unknownObservations, 3);
});

test("grace contributes no perfect score or denominator; only charged observations contribute zero", () => {
  const result = run(prepared([row(0), row(1, { focus: { calibratedScore: 0.2, studyVisualSupport: "no" } }), absent(2), absent(3)]),
    analysis([disposition(2, "grace"), disposition(3, "charged")]));
  assert.equal(result.focus.value, 100 / 3);
  assert.equal(result.focus.seatedMean, 0.5);
  assert.deepEqual(result.absenceRatio, ratio(2, 4));
  assert.equal(result.focus.seatedEligibleObservations, 2);
  assert.equal(result.focus.countedAbsenceObservations, 1);
});

test("known negative q is included and low focus alone creates no management finding", () => {
  const rows = [0, 1].map((minute) => row(minute, { factors: { reading_or_writing: "no" },
    focus: { studyVisualSupport: "no", calibratedScore: 0, rawScore: 0.99 } }));
  const result = run(prepared(rows));
  assert.equal(result.focus.value, 0);
  assert.equal(result.focus.seatedEligibleObservations, 2);
  assert.deepEqual(result.findings, []);
});

test("unknown B with diagnostic probability is not scored and can fail score coverage", () => {
  const input = prepared([row(0), row(1), row(2, { focus: { studyVisualSupport: "unknown", calibratedScore: 0.99 } })]);
  input.policy.focus.minScoreCoverage = 0.7;
  const result = run(input);
  assert.equal(result.focus.value, null);
  assert.equal(result.focus.seatedEligibleObservations, 2);
  assert.equal(result.focus.unknownObservations, 1);
  assert.ok(result.focus.withheldReasons.includes("insufficient_coverage"));
});

test("raw score never replaces missing calibration and provenance uses the full model tuple", () => {
  const raw = run(prepared([row(0, { focus: { calibratedScore: null, rawScore: 0.95 } })]));
  assert.equal(raw.focus.value, null);
  assert.equal(raw.focus.seatedEligibleObservations, 0);
  assert.ok(raw.focus.withheldReasons.includes("uncalibrated_model"));
  const incompatible = run(prepared([row(0, { focus: { model: { ...model, decisionPolicyHash: "d".repeat(64) } } })]));
  assert.equal(incompatible.focus.value, null);
  assert.ok(incompatible.focus.withheldReasons.includes("incompatible_models"));
});

test("failure, incompatible B and absent unknown history cannot become zero-scored observations", () => {
  const result = run(prepared([failed(0), row(1, { focus: { status: "incompatible" } }), absent(2)]),
    analysis([disposition(2, "unknown")]));
  assert.equal(result.focus.value, null);
  assert.equal(result.focus.unknownObservations, 3);
  assert.equal(result.focus.countedAbsenceObservations, 0);
  assert.equal(result.focus.seatedEligibleObservations, 0);
});

test("mixed sampling keeps all raw observations and separate metrics but withholds combined focus", () => {
  const result = run(prepared([row(0), row(1, { samplingPolicyVersion: "test-sampling-v2" })]));
  assert.equal(result.counts.seated, 2);
  assert.deepEqual(result.policySegments.map((segment) => segment.captureIds), [["capture-0"], ["capture-1"]]);
  assert.equal(result.focus.value, null);
  assert.ok(result.focus.withheldReasons.includes("mixed_sampling_policy"));
  assert.ok(!result.findings.some((item) => item.kind === "stable_study_observation"));
});

test("same sampling version with two actual cadences keeps separate segments and withholds combined focus", () => {
  const rows = [row(0), row(1), row(2), ...[3, 3.5, 4].map((minute) => row(minute, {
    cadenceMs: 30_000, factors: { reading_or_writing: "no" }, focus: { calibratedScore: 0.2, studyVisualSupport: "no" },
  }))];
  const result = run(prepared(rows, { limitations: ["mixed_sampling_cadence"] }));
  assert.equal(result.counts.capturesReceived, 6);
  assert.deepEqual(result.facts.metrics.person_visible, ratio(6, 6));
  assert.deepEqual(result.facts.metrics.reading_or_writing, ratio(3, 6));
  assert.deepEqual(result.focus.samplingPolicyVersions, ["test-sampling-v1"]);
  assert.equal(result.focus.seatedEligibleObservations, 6);
  assert.equal(result.focus.value, null);
  assert.ok(result.focus.withheldReasons.includes("mixed_sampling_policy"));
  assert.equal(result.policySegments.length, 2);
  const slow = result.policySegments.find((segment) => segment.cadenceMs === 60_000);
  const fast = result.policySegments.find((segment) => segment.cadenceMs === 30_000);
  assert.deepEqual(slow.captureIds, ["capture-0", "capture-1", "capture-2"]);
  assert.deepEqual(fast.captureIds, ["capture-3", "capture-3.5", "capture-4"]);
  assert.deepEqual(slow.metrics.reading_or_writing, ratio(3, 3));
  assert.deepEqual(fast.metrics.reading_or_writing, ratio(0, 3));
});

test("unplanned captures have a separate unknown-cadence segment instead of inheriting a known cadence", () => {
  const result = run(prepared([row(0), row(1), row(2, { cadenceMs: null, expectedSlotId: null })], {
    expectedObservations: 2, expectedCapturedObservations: 2, expectedSlotIdsInWindow: ["expected-0", "expected-1"],
    limitations: ["unplanned_capture"],
  }));
  assert.equal(result.counts.capturesReceived, 3);
  assert.equal(result.policySegments.length, 2);
  assert.deepEqual(result.policySegments.find((segment) => segment.cadenceMs === null).captureIds, ["capture-2"]);
  assert.deepEqual(result.policySegments.find((segment) => segment.cadenceMs === 60_000).captureIds, ["capture-0", "capture-1"]);
  assert.equal(result.focus.value, null);
});

test("cadence changes in prior history do not mix the current window's segments or score", () => {
  const result = run(prepared([row(0, { inWindow: false, cadenceMs: 30_000 }), row(31), row(32)], {
    window: { start: instant(30), end: instant(60) },
  }));
  assert.equal(result.policySegments.length, 1);
  assert.equal(result.policySegments[0].cadenceMs, 60_000);
  assert.deepEqual(result.policySegments[0].captureIds, ["capture-31", "capture-32"]);
  assert.equal(result.focus.value, 80);
  assert.ok(!result.focus.withheldReasons.includes("mixed_sampling_policy"));
});

test("high coverage and repeated positive model errors do not bypass unverified quality", () => {
  const input = prepared([row(0), row(31), row(61)]);
  input.policy.modelQuality = "unverified";
  input.policy.qualityEvidenceRef = null;
  const injected = { findingId: "test-finding", reason: "phone_interaction_observed", kind: "single_prolonged",
    episodeIds: ["test-episode"], periodKeys: [], evidenceRefs: [] };
  const result = run(input, analysis([], [injected]));
  assert.equal(result.captureCoverage.value, 1);
  assert.equal(result.jointStudyObservation.value, 1);
  assert.equal(result.focus.value, null);
  assert.ok(result.focus.withheldReasons.includes("quality_unverified"));
  assert.deepEqual(result.findings.map((item) => item.kind), ["limited_observation"]);
});

test("research validation is insufficient for validated operation", () => {
  const input = prepared([row(0), row(1)]);
  input.policy.mode = "validated";
  let result = run(input);
  assert.equal(result.focus.value, null);
  assert.ok(result.focus.withheldReasons.includes("quality_unverified"));
  input.policy.modelQuality = "field_validated";
  result = run(input);
  assert.equal(result.focus.value, 80);
});

test("authorized phone study remains in raw behavior but not focus or positive evidence", () => {
  const result = run(prepared([row(0), row(1, { authorizedPhoneStudy: true,
    factors: { phone_interaction: "yes", reading_or_writing: "no" }, focus: { studyVisualSupport: "no", calibratedScore: 0 } })]));
  assert.deepEqual(result.facts.metrics.phone_interaction, ratio(1, 2));
  assert.deepEqual(result.jointStudyObservation, ratio(1, 1));
  assert.equal(result.focus.value, 80);
  assert.equal(result.focus.excludedObservations, 1);
  assert.equal(result.exclusionCounts.focus_authorized_phone_study, 1);
  assert.ok(result.facts.input.excluded.some((item) => item.captureId === "capture-1" && item.reason === "focus_authorized_phone_study"));
  assert.ok(!result.findings.some((item) => item.kind === "stable_study_observation"));
});

test("unstarted or unresolved learning does not infer absence or stable study", () => {
  for (const sessionState of ["not_started", "unresolved", "end_unknown"]) {
    const result = run(prepared([row(0, { status: "excluded", targetEligible: false,
      exclusionReasons: ["outside_active_learning"] })], { sessionState }));
    assert.equal(result.facts.sessionState, sessionState);
    assert.equal(result.focus.value, null);
    assert.ok(result.focus.withheldReasons.includes("session_unresolved"));
    assert.equal(result.absenceRatio.value, null);
    assert.deepEqual(result.findings.map((item) => item.kind), ["limited_observation"]);
  }
});

test("empty and scheduled missing rows yield no data, not absence or zero focus", () => {
  for (const rows of [[], [missing(0), missing(1)]]) {
    const result = run(prepared(rows));
    assert.equal(result.facts.quality, "no_data");
    assert.equal(result.focus.value, null);
    assert.equal(result.absenceRatio.value, null);
    assert.equal(result.counts.absent, 0);
    assert.equal(result.counts.missingExpected, rows.length);
    assert.ok(result.focus.withheldReasons.includes("no_observations"));
  }
});

test("unknown expected schedule keeps raw counts while withholding representative claims", () => {
  const result = run(prepared([row(0)], { expectedObservations: null, expectedCapturedObservations: 0 }));
  assert.equal(result.counts.seated, 1);
  assert.equal(result.captureCoverage, null);
  assert.equal(result.presenceCoverage, null);
  assert.equal(result.focus.value, null);
  assert.ok(result.focus.withheldReasons.includes("insufficient_coverage"));
});

test("extra captures count in raw metrics but cannot inflate scheduled coverage", () => {
  const result = run(prepared([row(0), row(1, { expectedSlotId: null, cadenceMs: null })], {
    expectedObservations: 1, expectedCapturedObservations: 1, limitations: ["unplanned_capture"],
  }));
  assert.deepEqual(result.facts.metrics.person_visible, ratio(2, 2));
  assert.deepEqual(result.captureCoverage, ratio(1, 1));
  assert.deepEqual(result.presenceCoverage, ratio(1, 1));
  assert.equal(result.focus.value, null);
  assert.equal(result.facts.quality, "limited");
});

test("a delayed capture from an earlier scheduled event stays in raw metrics without exceeding window coverage", () => {
  const scheduledInWindow = Array.from({ length: 30 }, (_, index) => `expected-${index + 1}`);
  const delayed = row(0.6, { expectedSlotId: "expected-0" });
  const input = prepared([delayed, ...Array.from({ length: 30 }, (_, index) => row(index + 1))], {
    window: { start: instant(0.5), end: instant(30.5) }, expectedObservations: 30,
    expectedCapturedObservations: 30, expectedSlotIdsInWindow: scheduledInWindow,
  });
  input.policy.focus.minScoreCoverage = 1;
  const result = run(input);
  assert.deepEqual(result.facts.metrics.person_visible, ratio(31, 31));
  assert.equal(result.counts.capturesReceived, 31);
  assert.deepEqual(result.captureCoverage, ratio(30, 30));
  assert.deepEqual(result.presenceCoverage, ratio(30, 30));
  assert.equal(result.focus.seatedEligibleObservations, 31);
  assert.ok(Math.abs(result.focus.value - 80) < 1e-10);
});

test("an earlier scheduled event cannot replace missing window coverage for seated, grace or charged observations", () => {
  const scheduledInWindow = Array.from({ length: 30 }, (_, index) => `expected-${index + 1}`);
  for (const kind of ["seated", "grace", "charged"]) {
    const delayed = kind === "seated" ? row(0.6, { expectedSlotId: "expected-0" })
      : absent(0.6, { expectedSlotId: "expected-0" });
    const input = prepared([delayed, ...Array.from({ length: 29 }, (_, index) => row(index + 1)), missing(30)], {
      window: { start: instant(0.5), end: instant(30.5) }, expectedObservations: 30,
      expectedCapturedObservations: 29, expectedSlotIdsInWindow: scheduledInWindow,
    });
    input.policy.focus.minScoreCoverage = 1;
    const result = run(input, analysis(kind === "seated" ? [] : [disposition(0.6, kind)]));
    assert.equal(result.counts.capturesReceived, 30, kind);
    assert.equal(result.counts.presenceKnown, 30, kind);
    assert.deepEqual(result.captureCoverage, ratio(29, 30), kind);
    assert.deepEqual(result.presenceCoverage, ratio(29, 30), kind);
    assert.equal(result.focus.seatedEligibleObservations, kind === "seated" ? 30 : 29, kind);
    assert.equal(result.focus.value, null, kind);
    assert.ok(result.focus.withheldReasons.includes("insufficient_coverage"), kind);
  }
});

test("limited overall coverage preserves a validated narrow episode finding with a limitation", () => {
  const input = prepared([row(0), row(1), missing(2), missing(3)]);
  input.policy.quality.minReceivedCoverage = 1;
  const candidate = { findingId: "fixture-finding", reason: "phone_interaction_observed", kind: "single_prolonged",
    episodeIds: ["fixture-episode"], periodKeys: ["2026-11-03:period:0"], evidenceRefs: [] };
  const result = run(input, analysis([], [candidate]));
  assert.equal(result.facts.quality, "limited");
  assert.deepEqual(result.findings.map((item) => item.kind), ["single_prolonged", "limited_observation"]);
});

test("separate photos cannot supply a joint positive observation", () => {
  const result = run(prepared([row(0, { factors: { reading_or_writing: "yes", phone_interaction: "yes" } }),
    row(1, { factors: { reading_or_writing: "no", phone_interaction: "no" } })]));
  assert.deepEqual(result.facts.metrics.reading_or_writing, ratio(1, 2));
  assert.deepEqual(result.facts.metrics.phone_interaction, ratio(1, 2));
  assert.deepEqual(result.jointStudyObservation, ratio(0, 2));
  assert.ok(!result.findings.some((item) => item.kind === "stable_study_observation"));
});

test("stable observation requires positive evidence distributed across explicit periods", () => {
  const input = prepared([row(0), row(1), row(31, { factors: { reading_or_writing: "no" } })]);
  input.policy.quality.minDistinctPeriods = 2;
  input.policy.attention.stableMinJointRatio = 0.5;
  let result = run(input);
  assert.equal(result.facts.quality, "sufficient");
  assert.ok(!result.findings.some((item) => item.kind === "stable_study_observation"));
  input.rows[2] = row(31);
  result = run(input);
  const stable = result.findings.find((item) => item.kind === "stable_study_observation");
  assert.deepEqual(stable.periodKeys, ["2026-11-03:period:0", "2026-11-03:period:1"]);
  assert.equal(stable.evidenceRefs.length, 3);
});

test("head down alone does not change q or produce an adverse finding", () => {
  const result = run(prepared([row(0, { factors: { head_down: "yes", reading_or_writing: "no" } }),
    row(1, { factors: { head_down: "yes", reading_or_writing: "no" } })]));
  assert.equal(result.facts.metrics.head_down.value, 1);
  assert.equal(result.focus.value, 80);
  assert.deepEqual(result.findings, []);
});

test("missing focus policy withholds scores; missing attention policy does not invent findings", () => {
  const input = prepared([row(0), row(1)]);
  input.policy.focus = null;
  input.policy.attention = null;
  const result = run(input);
  assert.equal(result.focus.value, null);
  assert.ok(result.focus.withheldReasons.includes("policy_unconfigured"));
  assert.equal(result.focus.unknownObservations, 2);
  assert.deepEqual(result.findings, []);
  assert.ok(result.facts.limitations.includes("attention_policy_unconfigured"));
});

test("missing management policy does not withhold an independently configured focus score", () => {
  const input = prepared([row(0), row(1)]);
  input.policy.attention = null;
  const result = run(input, { ...analysis(), limitations: ["attention_policy_unconfigured"] });
  assert.equal(result.focus.value, 80);
  assert.equal(result.facts.quality, "sufficient");
  assert.deepEqual(result.findings, []);
  assert.ok(result.facts.limitations.includes("attention_policy_unconfigured"));
});

test("input order and out-of-window history do not change window metrics or mutate inputs", () => {
  const input = prepared([row(31), row(0, { inWindow: false }), row(1)]);
  const before = globalThis.structuredClone(input);
  const episodes = analysis();
  const result = run(input, episodes);
  assert.deepEqual(input, before);
  assert.deepEqual(episodes, analysis());
  assert.equal(result.counts.capturesReceived, 2);
  assert.deepEqual(result.facts.input.selected.map((item) => item.captureId), ["capture-1", "capture-31"]);
  assert.deepEqual(result, run({ ...input, rows: [...input.rows].reverse() }));
});

test("inconsistent and non-target received observations remain traceable and partition as excluded", () => {
  const result = run(prepared([row(0), row(1, { status: "inconsistent", factors: { person_visible: "no" },
    exclusionReasons: ["inconsistent_observation"] }), row(2, { status: "excluded", targetEligible: false,
    exclusionReasons: ["outside_active_learning"] })]));
  assert.equal(result.counts.observationsReceived, 3);
  assert.equal(result.counts.inconsistent, 1);
  assert.equal(result.counts.excluded, 1);
  assert.equal(result.counts.presenceKnown, 1);
  assert.equal(result.focus.excludedObservations, 2);
  assert.equal(result.facts.input.selected.length, 3);
  assert.equal(result.exclusionCounts.inconsistent_observation, 1);
});
