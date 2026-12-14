import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceValidation,
} from "./identity.js";
import { assembleRosterPages, type RosterEntry, type RosterUnavailableReason } from "./roster.js";
import type { EvidencePointer, FiveFactorObservation } from "./observation.js";

/** A supplied, versioned half-open period. This does not choose an operating-day boundary. */
export interface StudyPeriod {
  readonly facilityId: string;
  readonly serviceDate: string;
  readonly start: string;
  readonly end: string;
  readonly timezone: "Asia/Seoul";
  readonly dayPolicyVersion: string;
}
export type RosterSnapshot =
  | { readonly status: "ready"; readonly period: StudyPeriod; readonly snapshotId: string;
      readonly rosterVersion: string; readonly scopeKey: string; readonly effectiveAt: string;
      readonly students: readonly RosterEntry[] }
  | { readonly status: "unavailable"; readonly period: StudyPeriod;
      readonly reason: RosterUnavailableReason | "incomplete" };

export function validateStudyPeriod(value: unknown): ServiceValidation<StudyPeriod> {
  if (!isServiceRecord(value) || !hasServiceKeys(value, ["facilityId", "serviceDate", "start", "end", "timezone", "dayPolicyVersion"])
    || !isServiceId(value.facilityId) || !isServiceId(value.dayPolicyVersion)
    || typeof value.serviceDate !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(value.serviceDate)
    || !isServiceInstant(`${value.serviceDate}T00:00:00.000Z`)
    || !isServiceInstant(value.start) || !isServiceInstant(value.end) || value.start >= value.end
    || value.timezone !== "Asia/Seoul")
    return { ok: false, issues: [{ code: "invalid_shape", path: "period" }] };
  return { ok: true, value: { facilityId: value.facilityId, serviceDate: value.serviceDate,
    start: value.start, end: value.end, timezone: value.timezone, dayPolicyVersion: value.dayPolicyVersion } };
}

/** Consumes the SPEC-006 roster; never creates a second student registry from photo senders. */
export function createRosterSnapshot(pages: readonly unknown[], periodInput: unknown): ServiceValidation<RosterSnapshot> {
  const period = validateStudyPeriod(periodInput);
  if (!period.ok) return period;
  const roster = assembleRosterPages(pages);
  if (roster.status === "invalid") return { ok: false, issues: roster.issues };
  if (roster.status === "incomplete") return { ok: true, value: { status: "unavailable", period: period.value, reason: "incomplete" } };
  if (roster.facilityId !== period.value.facilityId)
    return { ok: false, issues: [{ code: "scope_mismatch", path: "roster.facilityId" }] };
  if (roster.status === "unavailable") return { ok: true, value: { status: "unavailable", reason: roster.reason, period: period.value } };
  return { ok: true, value: { status: "ready", period: period.value, snapshotId: roster.snapshotId,
    rosterVersion: roster.rosterVersion, scopeKey: roster.scopeKey, effectiveAt: roster.effectiveAt, students: roster.students } };
}

export interface ObservationRatio {
  readonly numerator: number;
  readonly denominator: number;
  /** A photo-observation proportion, not a duration or mental-state probability. */
  readonly value: number | null;
}
export function observationRatio(numerator: number, denominator: number): ObservationRatio {
  if (!Number.isSafeInteger(numerator) || !Number.isSafeInteger(denominator)
    || numerator < 0 || denominator < 0 || numerator > denominator)
    throw new RangeError("invalid observation counts");
  return { numerator, denominator, value: denominator === 0 ? null : numerator / denominator };
}
export type FocusWithheldReason = "no_observations" | "no_eligible_observations" | "uncalibrated_model"
  | "policy_unconfigured" | "insufficient_coverage" | "mixed_sampling_policy" | "incompatible_models"
  | "session_unresolved" | "quality_unverified";
export interface FocusSummary {
  readonly unit: "observation_reference_index";
  readonly mode: "research" | "validated";
  readonly value: number | null;
  readonly seatedMean: number | null;
  readonly scoreDefinitionVersion: string | null;
  readonly absencePolicyVersion: string | null;
  readonly calibrationVersion: string | null;
  readonly aggregationVersion: string;
  readonly samplingPolicyVersions: readonly string[];
  readonly seatedEligibleObservations: number;
  readonly graceAbsenceObservations: number;
  readonly countedAbsenceObservations: number;
  readonly unknownObservations: number;
  readonly excludedObservations: number;
  readonly receivedObservations: number;
  readonly expectedObservations: number | null;
  readonly withheldReasons: readonly FocusWithheldReason[];
}
const focusSummaryKeys = ["unit", "mode", "value", "seatedMean", "scoreDefinitionVersion", "absencePolicyVersion",
  "calibrationVersion", "aggregationVersion", "samplingPolicyVersions", "seatedEligibleObservations",
  "graceAbsenceObservations", "countedAbsenceObservations", "unknownObservations", "excludedObservations",
  "receivedObservations", "expectedObservations", "withheldReasons"] as const;
const withheldReasons: readonly string[] = ["no_observations", "no_eligible_observations", "uncalibrated_model",
  "policy_unconfigured", "insufficient_coverage", "mixed_sampling_policy", "incompatible_models",
  "session_unresolved", "quality_unverified"];
const count = (value: unknown): value is number => typeof value === "number" && Number.isSafeInteger(value) && value >= 0;
const version = (value: unknown): value is string => typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value);
const nullableVersion = (value: unknown) => value === null || version(value);
const bounded = (value: unknown, max: number) => value === null || (typeof value === "number" && Number.isFinite(value) && value >= 0 && value <= max);
/** Output boundary validation; the actual aggregation formula belongs to SPEC-003-WI-02. */
export function validateFocusSummary(value: unknown): ServiceValidation<FocusSummary> {
  const bad = (): ServiceValidation<FocusSummary> => ({ ok: false, issues: [{ code: "invalid_shape", path: "focusSummary" }] });
  if (!isServiceRecord(value) || !hasServiceKeys(value, focusSummaryKeys)
    || value.unit !== "observation_reference_index" || (value.mode !== "research" && value.mode !== "validated")
    || !bounded(value.value, 100) || !bounded(value.seatedMean, 1)
    || !nullableVersion(value.scoreDefinitionVersion) || !nullableVersion(value.absencePolicyVersion)
    || !nullableVersion(value.calibrationVersion) || !version(value.aggregationVersion)
    || !Array.isArray(value.samplingPolicyVersions) || !Array.from(value.samplingPolicyVersions).every(version)
    || new Set(value.samplingPolicyVersions).size !== value.samplingPolicyVersions.length
    || !Array.isArray(value.withheldReasons) || !Array.from(value.withheldReasons).every((x) => typeof x === "string" && withheldReasons.includes(x))
    || new Set(value.withheldReasons).size !== value.withheldReasons.length) return bad();
  const counts = [value.seatedEligibleObservations, value.graceAbsenceObservations, value.countedAbsenceObservations,
    value.unknownObservations, value.excludedObservations];
  if (!counts.every(count) || !count(value.receivedObservations)
    || !(value.expectedObservations === null || count(value.expectedObservations))
    || counts.reduce((sum, n) => sum + n, 0) !== value.receivedObservations) return bad();
  if ((value.value === null) !== (value.withheldReasons.length > 0)) return bad();
  if (value.samplingPolicyVersions.length > 1
    && (value.value !== null || !value.withheldReasons.includes("mixed_sampling_policy"))) return bad();
  if (value.seatedEligibleObservations === 0 && value.seatedMean !== null) return bad();
  if (value.value !== null && (value.scoreDefinitionVersion === null || value.absencePolicyVersion === null
    || value.calibrationVersion === null || value.samplingPolicyVersions.length !== 1
    || (value.seatedEligibleObservations as number) + (value.countedAbsenceObservations as number) === 0
    || (value.seatedEligibleObservations as number) > 0 && value.seatedMean === null)) return bad();
  const summary = value as unknown as FocusSummary;
  return { ok: true, value: { ...summary, samplingPolicyVersions: [...summary.samplingPolicyVersions], withheldReasons: [...summary.withheldReasons] } };
}

/** Direct capture/revision references. Evidence selection must not reduce the aggregation sample. */
export interface ObservationInputManifest {
  readonly dataCutoff: string;
  readonly manifestHash: string;
  readonly selected: readonly { readonly captureId: string; readonly observationId: string; readonly analysisRevision: number }[];
  readonly excluded: readonly { readonly captureId: string; readonly reason: string }[];
}
export type ManagementReason = "absence_observed" | "phone_interaction_observed" | "desk_resting_observed";
export interface AttentionEpisode {
  readonly episodeId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly sessionId: string;
  readonly reason: ManagementReason;
  readonly firstObservedAt: string;
  readonly lastObservedAt: string;
  readonly captureIds: readonly string[];
  readonly maxObservedGapMs: number;
  readonly policyVersion: string | null;
  readonly status: "candidate" | "active" | "resolved" | "limited";
  readonly evidenceRefs: readonly EvidencePointer[];
}
export interface DayFacts {
  readonly studentId: string;
  readonly period: StudyPeriod;
  readonly input: ObservationInputManifest;
  readonly sessionState: "observed" | "not_started" | "unresolved" | "end_unknown";
  readonly quality: "sufficient" | "limited" | "no_data";
  readonly limitations: readonly string[];
  readonly metrics: Readonly<Record<keyof FiveFactorObservation, ObservationRatio>>;
  readonly focus: FocusSummary;
  readonly episodes: readonly AttentionEpisode[];
}
export interface ReportRevision {
  readonly reportId: string;
  readonly revision: number;
  readonly facts: DayFacts;
  readonly generatedAt: string;
  readonly publishedAt: string;
  readonly ruleVersion: string | null;
  readonly templateVersion: string;
  readonly supersedes: { readonly reportId: string; readonly revision: number } | null;
  readonly findings: readonly { readonly findingId: string; readonly episodeIds: readonly string[];
    readonly kind: "repeated_across_periods" | "single_prolonged" | "limited_observation" | "stable_study_observation";
    readonly text: string }[];
  readonly summary: string;
  /** Immutable IDs/hashes; current asset availability is a separate SPEC-008 query. */
  readonly evidenceRefs: readonly EvidencePointer[];
}
export interface FacilityReportRevision {
  readonly facilityReportId: string;
  readonly revision: number;
  readonly roster: RosterSnapshot;
  readonly publicationSlot: "first_22" | "supplement_02";
  readonly publicationState: "published" | "limited" | "roster_unavailable";
  readonly dataCutoff: string;
  readonly publishedAt: string;
  readonly students: readonly ({ readonly status: "available"; readonly studentId: string; readonly reportId: string; readonly revision: number }
    | { readonly status: "failed"; readonly studentId: string; readonly reason: "processing_failed" })[];
}
export interface DashboardSnapshot {
  readonly snapshotId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly windowMinutes: 30 | 60;
  readonly windowStart: string;
  readonly windowEnd: string;
  readonly dataCutoff: string;
  readonly latestObservation: { readonly captureId: string; readonly capturedAt: string; readonly factors: FiveFactorObservation | null } | null;
  readonly focus: FocusSummary;
  readonly quality: "sufficient" | "limited" | "no_data";
  readonly episodes: readonly AttentionEpisode[];
}
