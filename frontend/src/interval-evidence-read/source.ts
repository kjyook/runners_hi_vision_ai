import type { TeacherIntervalEvidenceRef } from "@runners-high/contracts";

export type IntervalEvidenceFailure = { readonly status: "forbidden" | "scope_changed" | "unavailable" | "expired" | "invalid_request" | "retryable_error" | "cancelled" };
export type IntervalEvidenceListResult<Target> = { readonly status: "available"; readonly target: Target;
  readonly directoryVersion: string; readonly refs: readonly TeacherIntervalEvidenceRef[] } | IntervalEvidenceFailure;
export type IntervalEvidenceImageResult = { readonly status: "available"; readonly blob: Blob } | IntervalEvidenceFailure;
/** Structural port for both current observations and an exact immutable report target. */
export interface IntervalEvidenceSource<Target> {
  list(target: Target, signal: AbortSignal): Promise<IntervalEvidenceListResult<Target>>;
  read(target: Target, ref: TeacherIntervalEvidenceRef, directoryVersion: string, signal: AbortSignal): Promise<IntervalEvidenceImageResult>;
  cancelPending(): void;
}
