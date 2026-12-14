import type { DayFacts, ManagementReason, ObservationRatio, ReportRevision } from "./study-read-models.js";

/** Extra structured inputs used by the wording; persisted with the immutable document. */
export interface ReportSupportingFacts {
  readonly periodMinutes: number;
  readonly counts: Readonly<Record<"capturesReceived" | "observationsReceived" | "missingExpected" | "pending"
    | "failed" | "skipped" | "unknownPresence" | "excluded" | "inconsistent", number>>;
  readonly absenceRatio: ObservationRatio;
  readonly undeterminedAbsenceObservations: number;
  readonly captureCoverage: ObservationRatio | null;
  readonly presenceCoverage: ObservationRatio | null;
  readonly periodMetrics: readonly {
    readonly periodKey: string;
    readonly start: string;
    readonly end: string;
    readonly metrics: DayFacts["metrics"];
  }[];
  readonly findings: readonly {
    readonly findingId: string;
    readonly reason: ManagementReason | "stable_study_observation" | "limited_observation";
    readonly kind: ReportRevision["findings"][number]["kind"];
    readonly periodKeys: readonly string[];
    readonly episodeIds: readonly string[];
    readonly evidenceRefs: ReportRevision["evidenceRefs"];
  }[];
}

/** A deterministic sentence with references to the facts that support it. No free-form model verdict. */
export interface ReportSentence {
  readonly kind: "summary" | "finding" | "metric" | "timeline" | "focus" | "action" | "quality";
  readonly text: string;
  /** Paths are relative to the complete stored StudentReportDocument. */
  readonly factPaths: readonly string[];
  readonly findingIds: readonly string[];
  readonly episodeIds: readonly string[];
}
export interface RenderedStudentReport {
  readonly templateVersion: string;
  readonly supportingFacts: ReportSupportingFacts;
  readonly summary: string;
  /** All findings remain available even when only three are highlighted. */
  readonly findings: ReportRevision["findings"];
  readonly highlightedFindingIds: readonly string[];
  readonly sentences: readonly ReportSentence[];
  readonly evidenceRefs: ReportRevision["evidenceRefs"];
  readonly priority: "repeated_across_periods" | "single_prolonged" | "limited_observation" | "stable_study_observation" | "observation_only";
}
/** Immutable content. Asset availability and teacher confirmations are queried separately. */
export interface StudentReportDocument extends ReportRevision {
  readonly content: RenderedStudentReport;
  readonly timeline?: StudentReportTimeline;
}

export type StudentTimelineEntry =
  | Readonly<{
      kind: "study_start" | "study_pause" | "study_resume" | "study_end";
      at: string;
      sessionId: string;
      eventId: string;
      eventRevision: number;
    }>
  | Readonly<{
      kind: "capture_start" | "capture_stop" | "capture_cancelled" | "capture_end_unknown";
      at: string;
      sessionId: string;
      planId: string;
    }>
  | Readonly<{
      kind: "scheduled_capture_missing";
      at: string;
      sessionId: string;
      planId: string;
      slotId: string;
    }>
  | Readonly<{
      kind: "observation" | "empty_seat";
      at: string;
      sessionId: string;
      captureId: string;
      observationId: string;
      analysisRevision: number;
      factors: Readonly<Record<"person_visible" | "phone_interaction" | "head_down"
        | "reading_or_writing" | "desk_resting", "yes" | "no" | "unknown">>;
    }>
  | Readonly<{
      kind: "analysis_failed" | "analysis_withheld" | "analysis_not_received";
      at: string;
      sessionId: string;
      captureId: string;
      observationId: string | null;
      analysisRevision: number | null;
      factors: null;
    }>;

export type StudentReportTimeline =
  | Readonly<{ schemaVersion: 1; status: "not_stored" }>
  | Readonly<{ schemaVersion: 1; status: "expired" }>
  | Readonly<{
      schemaVersion: 1;
      status: "available";
      sessionStatus: "no_study_start_record" | "session_record_unavailable" | "session_end_unknown" | "recorded";
      entries: readonly StudentTimelineEntry[];
    }>;
