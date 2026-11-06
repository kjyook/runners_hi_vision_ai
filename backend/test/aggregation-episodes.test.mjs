import assert from "node:assert/strict";
import test from "node:test";
import { createObservationInputFixtures } from "@runners-high/contracts";
import { analyzeEpisodes } from "../dist/aggregation/episodes.js";

const minute = 60_000;
const start = Date.parse("2026-11-03T00:00:00.000Z");
const at = (minutes) => new Date(start + minutes * minute).toISOString();
const fixture = createObservationInputFixtures().success;

// Every threshold in this suite is an explicit fictional test policy, never an operating default.
function policy() {
  return { version: "fixture-aggregate-v1", scope: "window", mode: "research", modelQuality: "research_validated",
    qualityEvidenceRef: "fixture-quality", periodMinutes: 30, maxExpectedSlots: 1000,
    quality: { minPresenceObservations: 2, minReceivedCoverage: 0.5, minPresenceCoverage: 0.5, minDistinctPeriods: 1 },
    focus: { version: "fixture-focus", scoreDefinitionVersion: "fixture-score", absencePolicyVersion: "fixture-absence",
      calibrationVersion: "fixture-calibration", labelSchemaVersion: "fixture-label", compatibleModelKeys: [],
      minScoredObservations: 1, minScoreCoverage: 0.5, graceMs: 900000, minReturnObservations: 2, minReturnSpanMs: minute },
    attention: { version: "fixture-attention", stableMinJointObservations: 2, stableMinJointRatio: 0.9, stableMinPresenceRatio: 0.9,
      rules: {
        absence_observed: { minObservations: 2, minSpanMs: 15 * minute, prolongedSpanMs: 15 * minute, minEpisodesForRepeat: 2, minPeriodsForRepeat: 2 },
        phone_interaction_observed: { minObservations: 2, minSpanMs: 5 * minute, prolongedSpanMs: 10 * minute, minEpisodesForRepeat: 2, minPeriodsForRepeat: 2 },
        desk_resting_observed: { minObservations: 2, minSpanMs: 5 * minute, prolongedSpanMs: 10 * minute, minEpisodesForRepeat: 2, minPeriodsForRepeat: 2 },
      } } };
}

function row(minutes, person = "no", overrides = {}) {
  const captureId = `fixture-capture-${minutes}`;
  const factors = { person_visible: person, phone_interaction: "no", head_down: "no",
    reading_or_writing: person === "yes" ? "yes" : "no", desk_resting: "no", ...overrides.factors };
  const capture = { ...fixture.capture, receivedAt: at(minutes), submission: { ...fixture.capture.submission,
    captureId, capturedAt: at(minutes), sessionId: "fixture-session", analysisSlotId: `fixture-slot:${minutes}`,
    imageRef: { evidenceId: `fixture-evidence-${minutes}`, contentHash: "c".repeat(64) } } };
  const revision = { ...fixture.observation, receivedAt: at(minutes), submission: { ...fixture.observation.submission,
    captureId, observationId: `fixture-observation-${minutes}`, analyzedAt: at(minutes), factors } };
  return { key: captureId, kind: "observation", at: at(minutes), capture, revision, hasReceivedObservation: true,
    status: "eligible", inWindow: true, withinDay: true, operatingDayKey: "2026-11-03", targetEligible: true,
    exclusionReasons: [], expectedSlotId: `fixture-slot:${minutes}`, continuityKey: "fixture-session:active",
    contiguousToPrevious: minutes !== 0, historyOriginKnown: minutes === 0, samplingPolicyVersion: "fixture-sampling-v1",
    authorizedPhoneStudy: false, ...overrides, factors };
}

function input(rows, overrides = {}) {
  return { studentId: "student-a",
    period: { facilityId: "facility-a", serviceDate: "2026-11-03", start: at(0), end: at(120), timezone: "Asia/Seoul", dayPolicyVersion: "fixture-day" },
    window: { start: at(0), end: at(120) }, dataCutoff: at(120), policy: policy(), rows,
    sessionState: "observed", limitations: [], expectedObservations: rows.length,
    expectedCapturedObservations: rows.filter((item) => item.capture).length, samplingPolicyVersions: ["fixture-sampling-v1"],
    expectedSlotIdsInWindow: rows.filter((item) => item.inWindow && item.withinDay && item.expectedSlotId !== null
      && !item.exclusionReasons.includes("not_analysis_target")).map((item) => item.expectedSlotId),
    duplicateCaptures: 0, duplicateObservations: 0, inputManifestHash: "a".repeat(64), ...overrides };
}

function states(result) { return result.absence.map(({ disposition }) => disposition); }

for (const [purpose, eligibility] of [["general", "ineligible"], ["cctv", "ineligible"],
  ["manual", "ineligible"], ["study_analysis", "ineligible"]]) {
  test(`known nonanalysis ${purpose}/${eligibility} capture does not interrupt 21 absence observations`, () => {
    const rows = Array.from({ length: 21 }, (_, index) => row(index));
    const baseline = analyzeEpisodes(input(rows));
    const extra = row(0.5, "yes", { status: "excluded", targetEligible: false,
      exclusionReasons: ["not_analysis_target"], expectedSlotId: null, continuityKey: null,
      contiguousToPrevious: false, historyOriginKnown: false });
    extra.capture.submission.capturePurpose = purpose;
    extra.capture.submission.analysisEligibility = eligibility;
    const result = analyzeEpisodes(input([rows[0], extra, ...rows.slice(1)]));
    assert.deepEqual(result, baseline);
    assert.equal(result.absence.filter((item) => item.disposition === "grace").length, 16);
    assert.equal(result.absence.filter((item) => item.disposition === "charged").length, 5);
    assert.equal(result.episodes.length, 1);
    assert.equal(result.episodes[0].captureIds.length, 21);
  });
}

test("initial nonanalysis capture does not hide the first known analysis-history origin", () => {
  const extra = row(-1, "yes", { status: "excluded", targetEligible: false, inWindow: false, withinDay: false,
    exclusionReasons: ["not_analysis_target"], expectedSlotId: null, continuityKey: null,
    contiguousToPrevious: false, historyOriginKnown: false });
  extra.capture.submission.capturePurpose = "general";
  extra.capture.submission.analysisEligibility = "ineligible";
  const rows = [row(0), row(15), row(20)];
  assert.deepEqual(analyzeEpisodes(input([extra, ...rows])), analyzeEpisodes(input(rows)));
});

test("excluded analysis capture with an untrusted clock still breaks temporal continuity", () => {
  const excluded = row(10, "no", { status: "excluded", targetEligible: false,
    exclusionReasons: ["unverified_capture_time"], continuityKey: null, contiguousToPrevious: false });
  const result = analyzeEpisodes(input([row(0), row(5), excluded, row(20)]));
  assert.deepEqual(states(result), ["grace", "grace", "unknown"]);
  assert.equal(result.episodes.length, 2);
  assert.deepEqual(result.findings, []);
});

test("15-minute grace counts only observations strictly after the boundary", () => {
  const result = analyzeEpisodes(input([0, 5, 10, 15, 20].map((n) => row(n))));
  assert.deepEqual(states(result), ["grace", "grace", "grace", "grace", "charged"]);
  assert.ok(result.absence.every((item) => item.originObservedAt === at(0)));
  assert.equal(new Set(result.absence.map((item) => item.chainId)).size, 1);
  assert.equal(result.findings[0].kind, "single_prolonged");
  assert.equal(result.episodes[0].maxObservedGapMs, 5 * minute);
  assert.equal(result.episodes[0].captureIds.length, 5);
});

test("exactly 15 minutes remains grace while one millisecond later is charged", () => {
  const result = analyzeEpisodes(input([row(0), row(15), row(15 + 1 / minute)]));
  assert.deepEqual(states(result), ["grace", "grace", "charged"]);
});

test("single absence and later wall-clock cutoff never invent missing absence observations", () => {
  const result = analyzeEpisodes(input([row(0)]));
  assert.equal(result.absence.length, 1);
  assert.deepEqual(states(result), ["grace"]);
  assert.equal(result.episodes[0].firstObservedAt, result.episodes[0].lastObservedAt);
  assert.deepEqual(result.findings, []);
});

test("history outside a query preserves grace and episode identity across 30/60-minute views", () => {
  const full = input([0, 5, 10, 15, 20, 25, 30].map((n) => row(n)));
  const result60 = analyzeEpisodes(full);
  const result30 = analyzeEpisodes({ ...full, window: { start: at(20), end: at(60) },
    rows: full.rows.map((item) => ({ ...item, inWindow: item.at >= at(20) })) });
  assert.deepEqual(states(result30), ["charged", "charged", "charged"]);
  assert.ok(result30.absence.every((item) => item.originObservedAt === at(0)));
  assert.equal(result30.episodes[0].episodeId, result60.episodes[0].episodeId);
  assert.deepEqual(result30.episodes[0].captureIds, [20, 25, 30].map((n) => `fixture-capture-${n}`));
  assert.equal(result30.episodes[0].firstObservedAt, at(20));
});

test("operating-day boundary breaks management episodes but does not grant another grace", () => {
  const rows = [0, 5, 10, 15, 20, 25, 30].map((n) => row(n, "no", {
    operatingDayKey: n < 20 ? "previous-day" : "current-day", inWindow: n >= 20, withinDay: n >= 20,
  }));
  const result = analyzeEpisodes(input(rows, { window: { start: at(20), end: at(60) } }));
  assert.deepEqual(states(result), ["charged", "charged", "charged"]);
  assert.equal(result.episodes.length, 1);
  assert.deepEqual(result.episodes[0].captureIds, [20, 25, 30].map((n) => `fixture-capture-${n}`));
  assert.ok(result.absence.every((item) => item.originObservedAt === at(0)));
});

test("missing expected observation breaks both management continuity and reliable grace history", () => {
  const missing = row(10, "unknown", { key: "missing-slot", kind: "missing", capture: null, revision: null,
    hasReceivedObservation: false, status: "missing", targetEligible: false });
  const result = analyzeEpisodes(input([row(0), row(5), missing, row(15), row(20)]));
  assert.deepEqual(states(result), ["grace", "grace", "unknown", "unknown"]);
  assert.equal(result.episodes.length, 2);
  assert.deepEqual(result.findings, []);
  assert.ok(result.limitations.includes("absence_continuity_unknown"));
  assert.equal(result.absence[2].chainId, null);
});

for (const status of ["unknown", "failed", "skipped", "pending", "inconsistent", "excluded"]) {
  test(`${status} between absent captures does not bridge or grant another grace`, () => {
    const result = analyzeEpisodes(input([row(0), row(5), row(10, "no", { status }), row(20)]));
    assert.deepEqual(states(result), ["grace", "grace", "unknown"]);
    assert.equal(result.episodes.length, 2);
    assert.deepEqual(result.findings, []);
  });
}

test("eligible unknown presence breaks history even when other factors are predicted", () => {
  const result = analyzeEpisodes(input([row(0), row(5, "unknown"), row(20)]));
  assert.deepEqual(states(result), ["grace", "unknown"]);
  assert.equal(result.episodes.length, 2);
});

test("one unconfirmed presence does not reset the original absence grace", () => {
  const result = analyzeEpisodes(input([row(0), row(5), row(10, "yes"), row(20)]));
  assert.deepEqual(states(result), ["grace", "grace", "charged"]);
  assert.equal(result.absence[2].originObservedAt, at(0));
  assert.equal(result.episodes.length, 2);
  assert.deepEqual(result.findings, []);
});

test("return must satisfy both number of observations and observed span", () => {
  const settings = policy();
  settings.focus.minReturnSpanMs = 2 * minute;
  const unresolved = analyzeEpisodes(input([row(0), row(10, "yes"), row(11, "yes"), row(20)], { policy: settings }));
  assert.equal(unresolved.absence[1].disposition, "charged");
  const confirmed = analyzeEpisodes(input([row(0), row(10, "yes"), row(12, "yes"), row(20)], { policy: settings }));
  assert.equal(confirmed.absence[1].disposition, "grace");
  assert.equal(confirmed.absence[1].originObservedAt, at(20));
  assert.notEqual(confirmed.absence[0].chainId, confirmed.absence[1].chainId);
});

test("5-minute study and 10-minute absence repeated do not accumulate short-absence charges", () => {
  const rows = [];
  for (let n = 0; n < 45; n += 1) rows.push(row(n, n % 15 < 5 ? "yes" : "no"));
  const result = analyzeEpisodes(input(rows));
  assert.equal(result.absence.length, 30);
  assert.ok(result.absence.every((item) => item.disposition === "grace"));
  assert.equal(new Set(result.absence.map((item) => item.chainId)).size, 3);
  assert.equal(result.episodes.length, 3);
  assert.deepEqual(result.findings, []);
});

test("unknown history needs a confirmed return before a fresh absence becomes eligible for grace", () => {
  const result = analyzeEpisodes(input([row(0, "no", { historyOriginKnown: false }), row(5),
    row(6, "yes"), row(7, "yes"), row(8), row(24)]));
  assert.deepEqual(states(result), ["unknown", "unknown", "grace", "charged"]);
  assert.equal(result.absence[2].originObservedAt, at(8));
});

test("session or plan discontinuity cannot be repaired by a later historyOriginKnown flag", () => {
  const result = analyzeEpisodes(input([row(0), row(15), row(20, "no", {
    continuityKey: "another-session", contiguousToPrevious: false, historyOriginKnown: true,
  }), row(40, "no", { continuityKey: "another-session" })]));
  assert.deepEqual(states(result), ["grace", "grace", "unknown", "unknown"]);
  assert.equal(result.episodes.length, 2);
});

test("repeated_across_periods requires separate qualifying episodes across distinct origin periods", () => {
  const result = analyzeEpisodes(input([row(0), row(15), row(16, "yes"), row(17, "yes"), row(35), row(50)]));
  assert.equal(result.episodes.length, 2);
  assert.equal(result.findings.length, 1);
  assert.equal(result.findings[0].kind, "repeated_across_periods");
  assert.equal(result.findings[0].episodeIds.length, 2);
  assert.deepEqual(result.findings[0].periodKeys, ["2026-11-03:period:0", "2026-11-03:period:1"]);
});

test("one long episode spanning many explanatory periods remains one single_prolonged finding", () => {
  const result = analyzeEpisodes(input([0, 15, 30, 45, 60, 75].map((n) => row(n))));
  assert.equal(result.episodes.length, 1);
  assert.equal(result.findings.length, 1);
  assert.equal(result.findings[0].kind, "single_prolonged");
  assert.equal(result.findings[0].episodeIds.length, 1);
  assert.deepEqual(result.findings[0].periodKeys, ["2026-11-03:period:0", "2026-11-03:period:1", "2026-11-03:period:2"]);
});

test("phone-study context suppresses phone management and breaks that episode only", () => {
  const phone = (n, authorizedPhoneStudy = false) => row(n, "yes", {
    factors: { phone_interaction: "yes", desk_resting: "yes" }, authorizedPhoneStudy,
  });
  const result = analyzeEpisodes(input([phone(0), phone(5), phone(10, true), phone(15), phone(20)]));
  assert.equal(result.episodes.filter((item) => item.reason === "phone_interaction_observed").length, 2);
  assert.equal(result.episodes.filter((item) => item.reason === "desk_resting_observed").length, 1);
  assert.deepEqual(result.findings.map((item) => item.reason), ["desk_resting_observed"]);
});

test("unknown phone is not no; it breaks phone episode and cannot create absence or sleep claims", () => {
  const result = analyzeEpisodes(input([row(0, "yes", { factors: { phone_interaction: "yes" } }),
    row(5, "yes", { factors: { phone_interaction: "unknown" } }),
    row(10, "yes", { factors: { phone_interaction: "yes" } })]));
  assert.equal(result.episodes.length, 2);
  assert.deepEqual(result.absence, []);
  assert.deepEqual(result.findings, []);
});

test("head down and low B score alone never generate a management episode", () => {
  const result = analyzeEpisodes(input([0, 5, 10, 15].map((n) => row(n, "yes", {
    factors: { head_down: "yes", reading_or_writing: "no" },
  }))));
  assert.deepEqual(result.episodes, []);
  assert.deepEqual(result.findings, []);
});

test("missing policies return raw limited episodes and unknown absence dispositions", () => {
  const settings = policy();
  settings.focus = null;
  settings.attention = null;
  const result = analyzeEpisodes(input([row(0), row(20)], { policy: settings }));
  assert.deepEqual(states(result), ["unknown", "unknown"]);
  assert.equal(result.episodes[0].status, "limited");
  assert.equal(result.episodes[0].policyVersion, null);
  assert.deepEqual(result.findings, []);
  assert.deepEqual(result.limitations, ["attention_policy_unconfigured", "absence_policy_unconfigured"]);
});

for (const [mode, modelQuality, qualityEvidenceRef, expected] of [
  ["research", "unverified", "fixture-quality", 0],
  ["validated", "research_validated", "fixture-quality", 0],
  ["research", "research_validated", null, 0],
  ["validated", "field_validated", "fixture-quality", 1],
]) {
  test(`automatic findings quality gate: ${mode}/${modelQuality}/${qualityEvidenceRef}`, () => {
    const settings = { ...policy(), mode, modelQuality, qualityEvidenceRef };
    const result = analyzeEpisodes(input([row(0), row(20)], { policy: settings }));
    assert.equal(result.findings.length, expected);
    assert.equal(result.episodes[0].status, expected ? "candidate" : "limited");
  });
}

test("input order is deterministic and future rows cannot extend an earlier query", () => {
  const original = input([row(0), row(5), row(10), row(15), row(20)]);
  const baseline = analyzeEpisodes(original);
  assert.deepEqual(analyzeEpisodes({ ...original, rows: [...original.rows].reverse() }), baseline);
  const result = analyzeEpisodes({ ...original, window: { start: at(0), end: at(16) }, dataCutoff: at(16) });
  assert.equal(result.episodes[0].lastObservedAt, at(15));
  assert.equal(result.episodes[0].captureIds.length, 4);
  assert.deepEqual(states(result), ["grace", "grace", "grace", "grace"]);
});

test("evidence references are selected from actual captures, deduplicated, and never required for grouping", () => {
  const a = row(0);
  const b = row(10);
  b.capture.submission.imageRef = a.capture.submission.imageRef;
  const c = row(20);
  c.capture.submission.imageRef = null;
  const result = analyzeEpisodes(input([a, b, c]));
  assert.equal(result.episodes[0].captureIds.length, 3);
  assert.deepEqual(result.episodes[0].evidenceRefs, [a.capture.submission.imageRef]);
  assert.deepEqual(result.findings[0].evidenceRefs, [a.capture.submission.imageRef]);
});

test("analysis is pure and does not mutate rows, policies, or referenced images", () => {
  const original = input([row(0), row(20)]);
  const before = JSON.parse(JSON.stringify(original));
  analyzeEpisodes(original);
  assert.deepEqual(original, before);
});
