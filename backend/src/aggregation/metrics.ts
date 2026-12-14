import { createHash } from "node:crypto";
import {
  observationRatio, studyFactorKeys,
  type DayFacts, type EvidencePointer, type FiveFactorObservation, type FocusSummary,
  type FocusWithheldReason, type ModelProvenance, type ObservationRatio,
} from "@runners-high/contracts";
import type {
  AggregateFinding, AggregationCounts, EpisodeAnalysis, PreparedObservation, PreparedStudent, StudentAggregate,
} from "./types.js";

type ValidRow = PreparedObservation & { readonly factors: FiveFactorObservation };
const known = (value: string) => value === "yes" || value === "no";
const sortedUnique = (values: readonly string[]) => [...new Set(values)].sort();
const isValid = (row: PreparedObservation): row is ValidRow => row.targetEligible
  && row.status === "eligible" && row.factors !== null && row.hasReceivedObservation
  && row.revision?.compatibility === "compatible" && row.revision.submission.inferenceStatus === "success";
const modelKey = (model: ModelProvenance) => JSON.stringify([
  model.modelId, model.modelArtifactSha256, model.preprocessVersion, model.decisionPolicyHash,
]);
const periodKey = (input: PreparedStudent, row: PreparedObservation) => `${input.period.serviceDate}:period:${
  Math.floor((Date.parse(row.at) - Date.parse(input.period.start)) / (input.policy.periodMinutes * 60_000))}`;

function metrics(rows: readonly PreparedObservation[]): DayFacts["metrics"] {
  const valid = rows.filter(isValid);
  const presence = valid.filter((row) => known(row.factors.person_visible));
  const seated = presence.filter((row) => row.factors.person_visible === "yes");
  const behavior = (factor: keyof FiveFactorObservation): ObservationRatio => {
    const readable = seated.filter((row) => known(row.factors[factor]));
    return observationRatio(readable.filter((row) => row.factors[factor] === "yes").length, readable.length);
  };
  return { person_visible: observationRatio(seated.length, presence.length),
    phone_interaction: behavior("phone_interaction"), head_down: behavior("head_down"),
    reading_or_writing: behavior("reading_or_writing"), desk_resting: behavior("desk_resting") };
}

function jointRatio(rows: readonly ValidRow[], factors: readonly (keyof FiveFactorObservation)[],
  positive: (row: ValidRow) => boolean): ObservationRatio {
  const readable = rows.filter((row) => factors.every((key) => known(row.factors[key])));
  return observationRatio(readable.filter(positive).length, readable.length);
}

function evidence(rows: readonly PreparedObservation[]): EvidencePointer[] {
  const values = new Map<string, EvidencePointer>();
  for (const row of rows) {
    const ref = row.capture?.submission.imageRef;
    if (ref) values.set(JSON.stringify([ref.evidenceId, ref.contentHash]), { ...ref });
  }
  return [...values.entries()].sort(([a], [b]) => a.localeCompare(b)).map(([, value]) => value);
}

function finding(input: PreparedStudent, reason: "stable_study_observation" | "limited_observation",
  rows: readonly PreparedObservation[]): AggregateFinding {
  const digest = createHash("sha256").update(JSON.stringify([input.period.facilityId, input.studentId,
    input.window, input.inputManifestHash, input.policy.version, reason])).digest("hex");
  return { findingId: `finding-${digest}`, reason, kind: reason, episodeIds: [],
    periodKeys: sortedUnique(rows.map((row) => periodKey(input, row))), evidenceRefs: evidence(rows) };
}

function qualityApproved(input: PreparedStudent): boolean {
  return input.policy.qualityEvidenceRef !== null && input.policy.qualityEvidenceRef.length > 0
    && (input.policy.modelQuality === "field_validated"
      || input.policy.mode === "research" && input.policy.modelQuality === "research_validated");
}

/** Consumes prepared, deduplicated captures. It never selects a representative photo per time bucket. */
export function aggregateStudentMetrics(input: PreparedStudent, episodes: EpisodeAnalysis): StudentAggregate {
  const rows = input.rows.filter((row) => row.inWindow).sort((a, b) => a.at.localeCompare(b.at) || a.key.localeCompare(b.key));
  const captures = rows.filter((row) => row.capture !== null);
  const target = captures.filter((row) => row.targetEligible);
  const valid = rows.filter(isValid);
  const presence = valid.filter((row) => known(row.factors.person_visible));
  const seated = presence.filter((row) => row.factors.person_visible === "yes");
  const absent = presence.filter((row) => row.factors.person_visible === "no");
  const received = captures.filter((row) => row.hasReceivedObservation);
  const countStatus = (status: PreparedObservation["status"]) => captures.filter((row) => row.status === status).length;
  const counts: AggregationCounts = {
    capturesReceived: captures.length, observationsReceived: received.length, targetCaptures: target.length,
    presenceKnown: presence.length, seated: seated.length, absent: absent.length,
    unknownPresence: target.filter((row) => (row.status === "eligible" || row.status === "unknown")
      && row.factors?.person_visible === "unknown").length,
    failed: countStatus("failed"), skipped: countStatus("skipped"), pending: countStatus("pending"),
    missingExpected: rows.filter((row) => row.kind === "missing").length,
    excluded: countStatus("excluded"), inconsistent: countStatus("inconsistent"),
  };
  const exclusionCounts: Record<string, number> = {};
  const addExclusion = (reason: string) => { exclusionCounts[reason] = (exclusionCounts[reason] ?? 0) + 1; };
  for (const row of captures) for (const reason of new Set(row.exclusionReasons)) addExclusion(reason);

  const captureCoverage = input.expectedObservations === null ? null
    : observationRatio(input.expectedCapturedObservations, input.expectedObservations);
  // A capture may occur inside the window while its scheduled instant lies outside it.
  // All captures remain in raw metrics; coverage uses only events scheduled inside this window.
  const expectedSlots = new Set(input.expectedSlotIdsInWindow);
  const coveredPresence = new Set(presence.flatMap((row) => row.expectedSlotId !== null
    && expectedSlots.has(row.expectedSlotId) ? [row.expectedSlotId] : [])).size;
  const presenceCoverage = input.expectedObservations === null ? null
    : observationRatio(coveredPresence, input.expectedObservations);
  const overallMetrics = metrics(rows);
  const absenceRatio = observationRatio(absent.length, presence.length);
  const studyRows = seated.filter((row) => !row.authorizedPhoneStudy);
  const isPositive = (row: ValidRow) => row.factors.reading_or_writing === "yes"
    && row.factors.phone_interaction === "no" && row.factors.desk_resting === "no";
  const jointStudyObservation = jointRatio(studyRows, ["reading_or_writing", "phone_interaction", "desk_resting"], isPositive);
  const positiveRows = studyRows.filter(isPositive);
  const headWithReading = jointRatio(seated, ["head_down", "reading_or_writing"],
    (row) => row.factors.head_down === "yes" && row.factors.reading_or_writing === "yes");
  const headWithResting = jointRatio(seated, ["head_down", "desk_resting"],
    (row) => row.factors.head_down === "yes" && row.factors.desk_resting === "yes");
  const factorUnknownCounts = Object.fromEntries(studyFactorKeys.map((factor) => [factor,
    factor === "person_visible" ? counts.unknownPresence
      : seated.filter((row) => row.factors[factor] === "unknown").length])) as Record<keyof FiveFactorObservation, number>;

  const periods = new Map<string, PreparedObservation[]>();
  for (const row of rows.filter((item) => item.targetEligible)) {
    const key = periodKey(input, row);
    const group = periods.get(key);
    if (group) group.push(row); else periods.set(key, [row]);
  }
  const periodMetrics = [...periods.entries()].sort(([a], [b]) => {
    const ai = Number(a.slice(a.lastIndexOf(":") + 1));
    const bi = Number(b.slice(b.lastIndexOf(":") + 1));
    return ai - bi;
  }).map(([key, values]) => ({ periodKey: key, metrics: metrics(values),
    presenceKnown: values.filter((row) => isValid(row) && known(row.factors.person_visible)).length }));
  const versions = sortedUnique(input.samplingPolicyVersions);
  // A version label alone is not evidence of equal cadence. Keep unmatched cadence explicitly unknown.
  const segmentGroups = new Map<string, { samplingPolicyVersion: string; cadenceMs: number | null; rows: PreparedObservation[] }>();
  for (const row of rows) {
    if (!row.targetEligible || row.samplingPolicyVersion === null) continue;
    const key = JSON.stringify([row.samplingPolicyVersion, row.cadenceMs]);
    let group = segmentGroups.get(key);
    if (!group) {
      group = { samplingPolicyVersion: row.samplingPolicyVersion, cadenceMs: row.cadenceMs, rows: [] };
      segmentGroups.set(key, group);
    }
    group.rows.push(row);
  }
  for (const samplingPolicyVersion of versions) {
    if (![...segmentGroups.values()].some((group) => group.samplingPolicyVersion === samplingPolicyVersion))
      segmentGroups.set(JSON.stringify([samplingPolicyVersion, null]), { samplingPolicyVersion, cadenceMs: null, rows: [] });
  }
  const policySegments = [...segmentGroups.values()].sort((a, b) => a.samplingPolicyVersion.localeCompare(b.samplingPolicyVersion)
    || (a.cadenceMs === b.cadenceMs ? 0 : a.cadenceMs === null ? 1 : b.cadenceMs === null ? -1 : a.cadenceMs - b.cadenceMs))
    .map((group) => ({ samplingPolicyVersion: group.samplingPolicyVersion, cadenceMs: group.cadenceMs,
      captureIds: group.rows.flatMap((row) => row.capture === null ? [] : [row.capture.submission.captureId]), metrics: metrics(group.rows) }));

  const limitations = new Set([...input.limitations, ...episodes.limitations]);
  if (received.length === 0) limitations.add("no_observations");
  if (target.length === 0) limitations.add("no_target_captures");
  if (captureCoverage?.value === null || captureCoverage === null) limitations.add("unknown_capture_coverage");
  else if (captureCoverage.value < input.policy.quality.minReceivedCoverage) limitations.add("insufficient_capture_coverage");
  if (presenceCoverage?.value === null || presenceCoverage === null) limitations.add("unknown_presence_coverage");
  else if (presenceCoverage.value < input.policy.quality.minPresenceCoverage) limitations.add("insufficient_presence_coverage");
  if (presence.length < input.policy.quality.minPresenceObservations) limitations.add("insufficient_presence_observations");
  if (periodMetrics.filter((period) => period.presenceKnown > 0).length < input.policy.quality.minDistinctPeriods)
    limitations.add("insufficient_period_distribution");
  if (versions.length > 1) limitations.add("mixed_sampling_policy");
  if (input.sessionState !== "observed") limitations.add(input.sessionState === "not_started" ? "learning_not_started"
    : input.sessionState === "end_unknown" ? "session_end_unknown" : "session_unresolved");
  const approved = qualityApproved(input);
  if (!approved) limitations.add("quality_unverified");
  // Management-policy availability is independent of observation coverage and focus policy.
  const dataSufficient = [...limitations].every((reason) => reason === "attention_policy_unconfigured");
  const quality: DayFacts["quality"] = received.length === 0 ? "no_data" : dataSufficient ? "sufficient" : "limited";

  const focusPolicy = input.policy.focus;
  const dispositions = new Map(episodes.absence.map((item) => [item.captureId, item.disposition]));
  const scoreSlots = new Set<string>();
  const qValues: number[] = [];
  let grace = 0;
  let charged = 0;
  let unknown = 0;
  let excluded = 0;
  let incompatible = false;
  let uncalibrated = false;
  for (const row of received) {
    if (!row.targetEligible || row.status === "excluded" || row.status === "inconsistent" || row.authorizedPhoneStudy) {
      excluded++;
      if (row.authorizedPhoneStudy) addExclusion("focus_authorized_phone_study");
      continue;
    }
    if (!isValid(row) || !known(row.factors.person_visible)) { unknown++; continue; }
    if (row.factors.person_visible === "no") {
      const disposition = dispositions.get(row.capture!.submission.captureId);
      if (focusPolicy !== null && (disposition === "grace" || disposition === "charged")) {
        if (disposition === "grace") grace++; else charged++;
        if (row.expectedSlotId !== null && expectedSlots.has(row.expectedSlotId)) scoreSlots.add(row.expectedSlotId);
      } else unknown++;
      continue;
    }
    const focus = row.revision!.submission.focus;
    if (focusPolicy === null || focus === null || focus.status !== "success"
      || !known(focus.studyVisualSupport ?? "unknown")) {
      if (focusPolicy !== null && focus?.status === "incompatible") incompatible = true;
      unknown++;
      continue;
    }
    if (focus.model === null || !focusPolicy.compatibleModelKeys.includes(modelKey(focus.model))
      || focus.labelSchemaVersion !== focusPolicy.labelSchemaVersion) {
      incompatible = true; unknown++; addExclusion("focus_incompatible_model"); continue;
    }
    if (focus.calibrationVersion !== focusPolicy.calibrationVersion || focus.calibratedScore === null
      || !Number.isFinite(focus.calibratedScore) || focus.calibratedScore < 0 || focus.calibratedScore > 1) {
      uncalibrated = true; unknown++; addExclusion("focus_uncalibrated_model"); continue;
    }
    qValues.push(focus.calibratedScore);
    if (row.expectedSlotId !== null && expectedSlots.has(row.expectedSlotId)) scoreSlots.add(row.expectedSlotId);
  }
  const withheld = new Set<FocusWithheldReason>();
  if (received.length === 0) withheld.add("no_observations");
  if (qValues.length + charged === 0) withheld.add("no_eligible_observations");
  if (focusPolicy === null) withheld.add("policy_unconfigured");
  if (!approved) withheld.add("quality_unverified");
  if (input.sessionState !== "observed") withheld.add("session_unresolved");
  if (versions.length > 1 || limitations.has("mixed_sampling_cadence")) withheld.add("mixed_sampling_policy");
  if (!dataSufficient || versions.length !== 1) withheld.add("insufficient_coverage");
  if (incompatible) withheld.add("incompatible_models");
  if (uncalibrated) withheld.add("uncalibrated_model");
  // Grace is known coverage, but contributes neither numerator nor denominator to the score.
  if (focusPolicy !== null && (qValues.length + charged < focusPolicy.minScoredObservations
    || input.expectedObservations === null || input.expectedObservations === 0
    || scoreSlots.size / input.expectedObservations < focusPolicy.minScoreCoverage)) withheld.add("insufficient_coverage");
  const qSum = qValues.reduce((sum, value) => sum + value, 0);
  const focus: FocusSummary = {
    unit: "observation_reference_index", mode: input.policy.mode,
    value: withheld.size === 0 ? 100 * qSum / (qValues.length + charged) : null,
    seatedMean: qValues.length === 0 ? null : qSum / qValues.length,
    scoreDefinitionVersion: focusPolicy?.scoreDefinitionVersion ?? null,
    absencePolicyVersion: focusPolicy?.absencePolicyVersion ?? null,
    calibrationVersion: focusPolicy?.calibrationVersion ?? null,
    aggregationVersion: input.policy.version, samplingPolicyVersions: versions,
    seatedEligibleObservations: qValues.length, graceAbsenceObservations: grace, countedAbsenceObservations: charged,
    unknownObservations: unknown, excludedObservations: excluded, receivedObservations: received.length,
    expectedObservations: input.expectedObservations, withheldReasons: [...withheld].sort(),
  };

  const findings: AggregateFinding[] = approved && input.policy.attention !== null
    ? episodes.findings.filter((item) => item.reason !== "stable_study_observation" && item.reason !== "limited_observation")
      .map((item) => ({ ...item, episodeIds: [...item.episodeIds], periodKeys: [...item.periodKeys], evidenceRefs: [...item.evidenceRefs] })) : [];
  const attention = input.policy.attention;
  if (dataSufficient && approved && attention !== null && findings.length === 0
    && jointStudyObservation.numerator >= attention.stableMinJointObservations
    && jointStudyObservation.value !== null && jointStudyObservation.value >= attention.stableMinJointRatio
    && overallMetrics.person_visible.value !== null && overallMetrics.person_visible.value >= attention.stableMinPresenceRatio
    && new Set(positiveRows.map((row) => periodKey(input, row))).size >= input.policy.quality.minDistinctPeriods) {
    findings.push(finding(input, "stable_study_observation", positiveRows));
  }
  if (!dataSufficient) findings.push(finding(input, "limited_observation", []));
  if (input.policy.attention === null) limitations.add("attention_policy_unconfigured");
  const selected = captures.flatMap((row) => row.revision === null ? [] : [{
    captureId: row.capture!.submission.captureId,
    observationId: row.revision.submission.observationId,
    analysisRevision: row.revision.submission.analysisRevision,
  }]);
  const excludedManifest = captures.flatMap((row) => {
    const reasons = [...row.exclusionReasons];
    if (row.status !== "eligible") reasons.push(row.status);
    if (row.authorizedPhoneStudy) reasons.push("focus_authorized_phone_study");
    return sortedUnique(reasons).map((reason) => ({ captureId: row.capture!.submission.captureId, reason }));
  });
  const facts: DayFacts = { studentId: input.studentId, period: { ...input.period },
    input: { dataCutoff: input.dataCutoff, manifestHash: input.inputManifestHash, selected, excluded: excludedManifest },
    sessionState: input.sessionState, quality, limitations: [...limitations].sort(), metrics: overallMetrics,
    focus, episodes: [...episodes.episodes] };
  return { facts, counts, captureCoverage, presenceCoverage, absenceRatio, jointStudyObservation, headWithReading, headWithResting,
    factorUnknownCounts, policySegments, periodMetrics, focus, absence: [...episodes.absence], findings,
    exclusionCounts: Object.fromEntries(Object.entries(exclusionCounts).sort(([a], [b]) => a.localeCompare(b))) };
}
