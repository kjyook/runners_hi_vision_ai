import type { CaptureSubmission, ObservationEnvelope, CaptureIntakeResult, ObservationIntakeResult, CapturePlanEventSubmission, CapturePlanEventResult, StoredCapture } from "@runners-high/contracts";

export interface DeliveryOwner {
  readonly accountId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
}
export interface DeliveryGrant { readonly owner: DeliveryOwner; readonly epoch: string }
export type DeliveryKind = "capture" | "analysis" | "plan";
export type DeliveryBody = CaptureSubmission | ObservationEnvelope | CapturePlanEventSubmission;
export type DeliveryReceipt = CaptureIntakeResult | ObservationIntakeResult | CapturePlanEventResult;
export interface CaptureAcknowledgement {
  readonly kind: "capture";
  readonly grant: DeliveryGrant;
  readonly receipt: StoredCapture;
}
export type DeliveryState = "queued" | "sending" | "acknowledged" | "failed" | "expired";
/** Required settings; raw-photo retention is not a delivery TTL or retry budget. */
export interface DeliveryStorePolicy {
  readonly maxRecords: number;
  readonly maxPayloadBytes: number;
  readonly maxAttempts: number;
  readonly retryDelayMs: number;
  readonly entryTtlMs: number;
  readonly ackRetentionMs: number;
  readonly leaseMs: number;
}
export type DeliveryReason = "network_error" | "timeout" | "dependency_failure" | "invalid_response" | "aborted"
  | "unauthorized" | "device_denied" | "csrf_rejected" | "invalid_payload" | "identity_conflict" | "content_conflict"
  | "sequence_conflict" | "idempotency_conflict" | "device_unverified" | "device_scope_mismatch" | "forbidden" | "invalid_input"
  | "session_expired" | "temporarily_unavailable" | "attempts_exhausted" | "delivery_expired" | "untrusted_context"
  | "invalid_request" | "stale_context" | "unauthenticated" | "session_not_started" | "session_revoked"
  | "account_disabled" | "facility_unavailable" | "student_inactive";
export interface DeliveryEntry {
  readonly key: string;
  readonly kind: DeliveryKind;
  readonly owner: DeliveryOwner;
  readonly body: DeliveryBody;
  readonly revision: number;
  readonly createdAt: number;
  readonly updatedAt: number;
  readonly expiresAt: number;
  readonly payloadBytes: number;
  readonly attempts: number;
  readonly nextAttemptAt: number;
  readonly state: DeliveryState;
  readonly leaseToken: string | null;
  readonly leaseUntil: number | null;
  readonly lastError: DeliveryReason | null;
  readonly acknowledgedAt: number | null;
  readonly receipt: DeliveryReceipt | null;
}
export type DeliveryCompletion = { readonly kind: "acknowledged"; readonly receipt: unknown }
  | { readonly kind: "retry" | "failed"; readonly reason: DeliveryReason };
export interface DeliveryStore {
  enqueue(kind: DeliveryKind, owner: DeliveryOwner, body: unknown): Promise<{ readonly status: "enqueued" | "duplicate"; readonly entry: DeliveryEntry }>;
  claim(owner: DeliveryOwner, token: string): Promise<DeliveryEntry | null>;
  settle(key: string, revision: number, token: string, completion: DeliveryCompletion): Promise<boolean>;
  list(owner: DeliveryOwner): Promise<readonly DeliveryEntry[]>;
  pruneAcknowledged(owner: DeliveryOwner): Promise<number>;
  close(): void;
}
export interface DeliveryTimer {
  now(): number;
  set(callback: () => void, milliseconds: number): unknown;
  clear(handle: unknown): void;
}
export interface DeliveryDispatcherSnapshot {
  readonly phase: "idle" | "sending" | "waiting" | "blocked" | "stopped" | "error";
  readonly issue: string | null;
  readonly queued: number;
  readonly acknowledged: number;
  readonly failed: number;
  readonly expired: number;
}
