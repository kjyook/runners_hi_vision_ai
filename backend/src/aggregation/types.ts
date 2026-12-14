import type {
  AttentionEpisode, DayFacts, EvidencePointer, FiveFactorObservation, FocusSummary,
  ManagementReason, ObservationRatio, ObservationRevision, RecordedSessionEvent,
  RosterSnapshot, StoredCapture, StudyPeriod,
} from "@runners-high/contracts";
import type { ScopedObservation } from "../observations/intake.js";

/** Internal server read inputs, not an authenticated public endpoint or a database implementation. */
export interface CapturePlan {
  readonly planId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly sessionId: string;
  readonly captureStreamId: string;
  readonly samplingPolicyVersion: string;
  readonly analysisScheduleVersion: string;
  readonly receivedAt: string;
  readonly start: string;
  readonly end: string;
  readonly anchorAt: string;
  readonly cadenceMs: number;
  /** Producer slot ID is `${slotIdPrefix}_${ordinal}`. These are real plan events, not representative buckets. */
  readonly slotIdPrefix: string;
}
export interface SessionCatalog {
  readonly status: "available" | "unavailable";
  readonly receivedAt: string;
  /** Complete event history from this instant; null means continuity cannot be established. */
  readonly completeFrom: string | null;
  readonly events: readonly RecordedSessionEvent[];
  /** Server-confirmed active continuity. A photo alone never supplies this evidence. */
  readonly activeConfirmations: readonly { readonly sessionId: string; readonly through: string; readonly receivedAt: string }[];
}
export interface ContextExclusion {
  readonly exclusionId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly sessionId: string;
  readonly start: string;
  readonly end: string;
  readonly receivedAt: string;
  readonly reason: "authorized_break" | "authorized_phone_study";
  readonly revision: number;
}
export interface AggregationQualityPolicy {
  readonly minPresenceObservations: number;
  readonly minReceivedCoverage: number;
  readonly minPresenceCoverage: number;
  readonly minDistinctPeriods: number;
}
export interface FocusAggregationPolicy {
  readonly version: string;
  readonly scoreDefinitionVersion: string;
  readonly absencePolicyVersion: string;
  readonly calibrationVersion: string;
  readonly labelSchemaVersion: string;
  /** Each key includes artifact/preprocessing/decision hashes, not merely a display model name. */
  readonly compatibleModelKeys: readonly string[];
  readonly minScoredObservations: number;
  readonly minScoreCoverage: number;
  readonly graceMs: 900000;
  readonly minReturnObservations: number;
  readonly minReturnSpanMs: number;
}
export interface AttentionReasonPolicy {
  readonly minObservations: number;
  readonly minSpanMs: number;
  readonly prolongedSpanMs: number;
  readonly minEpisodesForRepeat: number;
  readonly minPeriodsForRepeat: number;
}
export interface AttentionAggregationPolicy {
  readonly version: string;
  readonly rules: Readonly<Record<ManagementReason, AttentionReasonPolicy>>;
  readonly stableMinJointObservations: number;
  readonly stableMinJointRatio: number;
  readonly stableMinPresenceRatio: number;
}
/** All thresholds must be supplied. Research settings never silently become operational defaults. */
export interface AggregationPolicy {
  readonly version: string;
  readonly scope: "day" | "window";
  readonly mode: "research" | "validated";
  readonly modelQuality: "unverified" | "research_validated" | "field_validated";
  readonly qualityEvidenceRef: string | null;
  readonly periodMinutes: number;
  readonly maxExpectedSlots: number;
  readonly quality: AggregationQualityPolicy;
  readonly focus: FocusAggregationPolicy | null;
  readonly attention: AttentionAggregationPolicy | null;
}
export interface AggregationInput {
  readonly period: StudyPeriod;
  readonly window: { readonly start: string; readonly end: string };
  readonly dataCutoff: string;
  readonly rosterPages: readonly unknown[];
  readonly sessions: SessionCatalog;
  readonly plans: readonly CapturePlan[] | null;
  readonly captures: readonly StoredCapture[];
  readonly observations: readonly ScopedObservation[];
  readonly context: readonly ContextExclusion[];
  readonly policy: AggregationPolicy;
}
export type PreparedStatus = "eligible" | "unknown" | "inconsistent" | "failed" | "skipped" | "pending" | "excluded" | "missing";
export interface PreparedObservation {
  readonly key: string;
  readonly kind: "observation" | "missing";
  /** For missing rows this is a scheduled instant, never an inferred capture or behavior. */
  readonly at: string;
  readonly capture: StoredCapture | null;
  readonly revision: ObservationRevision | null;
  readonly hasReceivedObservation: boolean;
  readonly status: PreparedStatus;
  readonly factors: FiveFactorObservation | null;
  readonly inWindow: boolean;
  readonly withinDay: boolean;
  readonly operatingDayKey: string;
  readonly targetEligible: boolean;
  readonly exclusionReasons: readonly string[];
  readonly expectedSlotId: string | null;
  readonly continuityKey: string | null;
  /** Requires adjacent actual plan events, no missing/ambiguous mapping or clock/session gap. */
  readonly contiguousToPrevious: boolean;
  /** Only the beginning of complete trusted history; window/day/plan switches cannot set this. */
  readonly historyOriginKnown: boolean;
  readonly samplingPolicyVersion: string | null;
  readonly cadenceMs: number | null;
  readonly authorizedPhoneStudy: boolean;
}
export interface PreparedStudent {
  readonly studentId: string;
  readonly period: StudyPeriod;
  readonly window: AggregationInput["window"];
  readonly dataCutoff: string;
  readonly policy: AggregationPolicy;
  readonly rows: readonly PreparedObservation[];
  readonly sessionState: DayFacts["sessionState"];
  readonly limitations: readonly string[];
  readonly expectedObservations: number | null;
  /** Unique, unambiguous expected events with an eligible capture; never capped to hide extras. */
  readonly expectedCapturedObservations: number;
  /** Scheduled instants inside the window, distinct from captures whose actual instants fall inside it. */
  readonly expectedSlotIdsInWindow: readonly string[];
  readonly samplingPolicyVersions: readonly string[];
  readonly duplicateCaptures: number;
  readonly duplicateObservations: number;
  readonly inputManifestHash: string;
}
export interface AbsenceDisposition {
  readonly captureId: string;
  readonly disposition: "grace" | "charged" | "unknown";
  readonly originObservedAt: string | null;
  readonly chainId: string | null;
}
export interface AggregateFinding {
  readonly findingId: string;
  readonly reason: ManagementReason | "stable_study_observation" | "limited_observation";
  readonly kind: "repeated_across_periods" | "single_prolonged" | "stable_study_observation" | "limited_observation";
  readonly episodeIds: readonly string[];
  readonly periodKeys: readonly string[];
  readonly evidenceRefs: readonly EvidencePointer[];
}
export interface EpisodeAnalysis {
  readonly absence: readonly AbsenceDisposition[];
  readonly episodes: readonly AttentionEpisode[];
  readonly findings: readonly AggregateFinding[];
  readonly limitations: readonly string[];
}
export interface AggregationCounts {
  readonly capturesReceived: number;
  readonly observationsReceived: number;
  readonly targetCaptures: number;
  readonly presenceKnown: number;
  readonly seated: number;
  readonly absent: number;
  readonly unknownPresence: number;
  readonly failed: number;
  readonly skipped: number;
  readonly pending: number;
  readonly missingExpected: number;
  readonly excluded: number;
  readonly inconsistent: number;
}
export interface PolicySegmentMetrics {
  readonly samplingPolicyVersion: string;
  readonly cadenceMs: number | null;
  readonly captureIds: readonly string[];
  readonly metrics: DayFacts["metrics"];
}
export interface StudentAggregate {
  readonly facts: DayFacts;
  readonly counts: AggregationCounts;
  readonly captureCoverage: ObservationRatio | null;
  readonly presenceCoverage: ObservationRatio | null;
  readonly absenceRatio: ObservationRatio;
  readonly jointStudyObservation: ObservationRatio;
  readonly headWithReading: ObservationRatio;
  readonly headWithResting: ObservationRatio;
  readonly factorUnknownCounts: Readonly<Record<keyof FiveFactorObservation, number>>;
  readonly policySegments: readonly PolicySegmentMetrics[];
  readonly periodMetrics: readonly { readonly periodKey: string; readonly metrics: DayFacts["metrics"]; readonly presenceKnown: number }[];
  readonly focus: FocusSummary;
  readonly absence: readonly AbsenceDisposition[];
  readonly findings: readonly AggregateFinding[];
  readonly exclusionCounts: Readonly<Record<string, number>>;
}
export type FacilityAggregate =
  | { readonly status: "invalid_input"; readonly issues: readonly string[] }
  | { readonly status: "roster_unavailable"; readonly roster: RosterSnapshot }
  | { readonly status: "available"; readonly roster: RosterSnapshot;
      readonly students: readonly ({ readonly status: "available"; readonly studentId: string; readonly aggregate: StudentAggregate }
        | { readonly status: "failed"; readonly studentId: string; readonly reason: "processing_failed" })[];
      readonly counts: { readonly rosterStudents: number; readonly managementStudents: number; readonly limitedStudents: number;
        readonly processingFailedStudents: number; readonly byReason: Readonly<Record<ManagementReason, number>> } };
