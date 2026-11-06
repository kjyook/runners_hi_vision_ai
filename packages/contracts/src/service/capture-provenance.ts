import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceValidation,
} from "./identity.js";

/** Claims only: the server must verify current account, device, session revision and writer. */
export interface CaptureStreamIssueRequest {
  readonly schemaVersion: 1;
  readonly requestId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly sessionId: string;
  readonly sessionRevision: number;
  readonly clientInstanceId: string;
}

/** Immutable server-issued receipt, never a credential or proof of physical camera placement. */
export interface CaptureStreamBinding {
  readonly schemaVersion: 1;
  readonly captureStreamId: string;
  readonly bindingRevision: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly sessionId: string;
  readonly sessionRevision: number;
  readonly clientInstanceId: string;
  readonly issuedAt: string;
  /** Exclusive end; reconnecting or renewing a device must not extend this receipt. */
  readonly validUntil: string;
}

export type CaptureStreamConflictReason = "idempotency_conflict" | "session_conflict" | "revision_conflict"
  | "writer_conflict" | "session_inactive";
export type CaptureStreamIssueResult =
  | { readonly status: "issued" | "duplicate"; readonly requestId: string; readonly binding: CaptureStreamBinding;
      readonly observedAt: string; readonly usable: boolean }
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" | "device_denied" }
  | { readonly status: "conflict"; readonly reason: CaptureStreamConflictReason }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" };

const requestKeys = ["schemaVersion", "requestId", "facilityId", "studentId", "deviceId", "sessionId", "sessionRevision", "clientInstanceId"] as const;
const bindingKeys = ["schemaVersion", "captureStreamId", "bindingRevision", "facilityId", "studentId", "deviceId", "sessionId", "sessionRevision", "clientInstanceId", "issuedAt", "validUntil"] as const;
const ownerKeys = ["facilityId", "studentId", "deviceId", "sessionId", "clientInstanceId"] as const;
const conflictReasons: readonly string[] = ["idempotency_conflict", "session_conflict", "revision_conflict", "writer_conflict", "session_inactive"];
const member = (x: unknown, values: readonly string[]): x is string => typeof x === "string" && values.includes(x);
const positiveCount = (x: unknown): x is number => typeof x === "number" && Number.isSafeInteger(x) && x > 0;
const version = (x: unknown): x is string => typeof x === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(x);
function keys(x: unknown, names: readonly string[]): x is Record<string, unknown> {
  return isServiceRecord(x) && hasServiceKeys(x, names) && Reflect.ownKeys(x).length === names.length;
}
function invalid<T>(): ServiceValidation<T> {
  return { ok: false, issues: [{ code: "invalid_shape", path: "captureStream" }] };
}
function owner(x: Record<string, unknown>): boolean { return ownerKeys.every((key) => isServiceId(x[key])); }

export function validateCaptureStreamIssueRequest(x: unknown): ServiceValidation<CaptureStreamIssueRequest> {
  if (!keys(x, requestKeys) || x.schemaVersion !== 1 || !isServiceId(x.requestId)
    || !owner(x) || !positiveCount(x.sessionRevision)) return invalid();
  return { ok: true, value: { ...x } as unknown as CaptureStreamIssueRequest };
}

export function validateCaptureStreamBinding(x: unknown): ServiceValidation<CaptureStreamBinding> {
  if (!keys(x, bindingKeys) || x.schemaVersion !== 1 || !isServiceId(x.captureStreamId) || !version(x.bindingRevision)
    || !owner(x) || !positiveCount(x.sessionRevision) || !isServiceInstant(x.issuedAt)
    || !isServiceInstant(x.validUntil) || x.validUntil <= x.issuedAt) return invalid();
  return { ok: true, value: { ...x } as unknown as CaptureStreamBinding };
}

export function validateCaptureStreamIssueResult(x: unknown): ServiceValidation<CaptureStreamIssueResult> {
  if (!isServiceRecord(x)) return invalid();
  if (hasServiceKeys(x, ["status", "reason"]) && Reflect.ownKeys(x).length === 2) {
    if (x.status === "rejected" && member(x.reason, ["invalid_payload", "unauthorized", "device_denied"]))
      return { ok: true, value: { status: "rejected", reason: x.reason as "invalid_payload" | "unauthorized" | "device_denied" } };
    if (x.status === "conflict" && member(x.reason, conflictReasons))
      return { ok: true, value: { status: "conflict", reason: x.reason as CaptureStreamConflictReason } };
    if (x.status === "retryable_error" && x.reason === "dependency_failure")
      return { ok: true, value: { status: "retryable_error", reason: "dependency_failure" } };
    return invalid();
  }
  if (!keys(x, ["status", "requestId", "binding", "observedAt", "usable"])
    || !member(x.status, ["issued", "duplicate"]) || !isServiceId(x.requestId)
    || !isServiceInstant(x.observedAt) || typeof x.usable !== "boolean") return invalid();
  const binding = validateCaptureStreamBinding(x.binding);
  if (!binding.ok || x.observedAt < binding.value.issuedAt || (x.usable && x.observedAt >= binding.value.validUntil)
    || (x.status === "issued" && !x.usable)) return invalid();
  // A duplicate may be unusable before expiry, e.g. the current session was paused.
  return { ok: true, value: { status: x.status as "issued" | "duplicate", requestId: x.requestId,
    binding: binding.value, observedAt: x.observedAt, usable: x.usable } };
}
