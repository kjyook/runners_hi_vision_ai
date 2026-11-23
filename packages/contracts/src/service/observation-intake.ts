import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceContractIssue, type ServiceContractIssueCode, type ServiceValidation,
} from "./identity.js";
import {
  validateObservationRevision, validateObservationSubmission, validateStoredCapture,
  type ObservationRevision, type ObservationSubmission, type StoredCapture,
} from "./observation.js";

/** Public metadata wire only; valid claims do not prove device, session, clock or model authority. */
export interface ObservationScope {
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
}
export interface ObservationEnvelope {
  readonly scope: ObservationScope;
  readonly submission: ObservationSubmission;
}
export interface ScopedObservation {
  readonly scope: ObservationScope;
  readonly revision: ObservationRevision;
  readonly captureLink: "pending_capture" | "linked" | "scope_conflict";
  readonly captureReceivedAt: string | null;
}
const rejectedReasons = [
  "invalid_payload", "unauthorized", "device_denied", "device_unverified", "device_scope_mismatch",
  "untrusted_context", "invalid_request", "stale_context", "unauthenticated", "session_not_started",
  "session_expired", "session_revoked", "account_disabled", "facility_unavailable", "forbidden", "student_inactive",
] as const;
type RejectedReason = typeof rejectedReasons[number];
export type IntakeWireFailure =
  | { readonly status: "rejected"; readonly reason: "invalid_payload"; readonly issues?: readonly ServiceContractIssue[] }
  | { readonly status: "rejected"; readonly reason: Exclude<RejectedReason, "invalid_payload"> }
  | { readonly status: "conflict"; readonly reason: "identity_conflict" | "content_conflict" | "sequence_conflict" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" };
export type IntakeWireResult<T> =
  | { readonly status: "accepted" | "duplicate"; readonly record: T }
  | IntakeWireFailure;
export type CaptureIntakeResult = IntakeWireResult<StoredCapture>;
export type ObservationIntakeResult = IntakeWireResult<ScopedObservation>;

const issueCodes: readonly ServiceContractIssueCode[] = [
  "invalid_shape", "invalid_id", "invalid_enum", "invalid_time", "invalid_period", "duplicate_id",
  "missing_reference", "scope_mismatch", "overlapping_binding", "snapshot_mismatch", "invalid_pagination", "duplicate_student",
];
const member = (value: unknown, values: readonly string[]): value is string => typeof value === "string" && values.includes(value);
const exact = (value: Record<string, unknown>, keys: readonly string[]) => hasServiceKeys(value, keys) && Reflect.ownKeys(value).length === keys.length;
function invalid<T>(): ServiceValidation<T> { return { ok: false, issues: [{ code: "invalid_shape", path: "intakeWire" }] }; }

/** Copy data descriptors only, so symbols, hidden private fields, cycles and JS-only values cannot disappear in serialization. */
function jsonSnapshot(value: unknown, ancestors = new Set<object>(), depth = 0): unknown {
  if (value === null || typeof value === "string" || typeof value === "boolean") return value;
  if (typeof value === "number") { if (!Number.isFinite(value)) throw new Error("invalid_wire"); return value; }
  if (typeof value !== "object" || depth > 64 || ancestors.has(value)) throw new Error("invalid_wire");
  const prototype = Object.getPrototypeOf(value);
  if (Array.isArray(value) ? prototype !== Array.prototype : prototype !== Object.prototype && prototype !== null) throw new Error("invalid_wire");
  ancestors.add(value);
  try {
    const keys = Reflect.ownKeys(value);
    if (Array.isArray(value)) {
      if (keys.length !== value.length + 1 || keys.some(key => key !== "length" && (typeof key !== "string" || !/^(0|[1-9][0-9]*)$/.test(key)))) throw new Error("invalid_wire");
      const result: unknown[] = [];
      for (let index = 0; index < value.length; index++) {
        const descriptor = Object.getOwnPropertyDescriptor(value, String(index));
        if (!descriptor?.enumerable || !("value" in descriptor)) throw new Error("invalid_wire");
        result.push(jsonSnapshot(descriptor.value, ancestors, depth + 1));
      }
      return Object.freeze(result);
    }
    const result: Record<string, unknown> = {};
    for (const key of keys) {
      if (typeof key !== "string") throw new Error("invalid_wire");
      const descriptor = Object.getOwnPropertyDescriptor(value, key);
      if (!descriptor?.enumerable || !("value" in descriptor)) throw new Error("invalid_wire");
      Object.defineProperty(result, key, { value: jsonSnapshot(descriptor.value, ancestors, depth + 1), enumerable: true });
    }
    return Object.freeze(result);
  } finally { ancestors.delete(value); }
}
function boundary<T>(input: unknown, parser: (input: unknown) => T | null): ServiceValidation<T> {
  try {
    const result = parser(jsonSnapshot(input));
    return result === null ? invalid() : { ok: true, value: jsonSnapshot(result) as T };
  } catch { return invalid(); }
}
function scope(input: unknown): ObservationScope | null {
  return isServiceRecord(input) && exact(input, ["facilityId", "studentId", "deviceId"])
    && [input.facilityId, input.studentId, input.deviceId].every(isServiceId)
    ? input as unknown as ObservationScope : null;
}
function envelope(input: unknown): ObservationEnvelope | null {
  if (!isServiceRecord(input) || !exact(input, ["scope", "submission"])) return null;
  const owner = scope(input.scope), submission = validateObservationSubmission(input.submission);
  return owner && submission.ok ? { scope: owner, submission: submission.value } : null;
}
function scoped(input: unknown): ScopedObservation | null {
  if (!isServiceRecord(input) || !exact(input, ["scope", "revision", "captureLink", "captureReceivedAt"]) || !scope(input.scope)
    || !member(input.captureLink, ["pending_capture", "linked", "scope_conflict"])
    || (input.captureLink === "linked" ? !isServiceInstant(input.captureReceivedAt) : input.captureReceivedAt !== null)) return null;
  const revision = validateObservationRevision(input.revision);
  return revision.ok ? { scope: scope(input.scope)!, revision: revision.value,
    captureLink: input.captureLink as ScopedObservation["captureLink"], captureReceivedAt: input.captureReceivedAt as string | null } : null;
}
function failure(input: Record<string, unknown>): IntakeWireFailure | null {
  if (input.status === "rejected" && member(input.reason, rejectedReasons)) {
    if (Object.hasOwn(input, "issues")) {
      if (input.reason !== "invalid_payload" || !exact(input, ["status", "reason", "issues"]) || !Array.isArray(input.issues)
        || input.issues.length < 1 || input.issues.length > 32) return null;
      const issues: ServiceContractIssue[] = [];
      for (const issue of input.issues) {
        if (!isServiceRecord(issue) || !exact(issue, ["code", "path"]) || !member(issue.code, issueCodes)
          || typeof issue.path !== "string" || issue.path.length < 1 || issue.path.length > 256
          || Array.from(issue.path).some(character => { const code = character.charCodeAt(0); return code <= 31 || (code >= 127 && code <= 159) || code === 0x2028 || code === 0x2029; })) return null;
        issues.push({ code: issue.code as ServiceContractIssueCode, path: issue.path });
      }
      return { status: "rejected", reason: "invalid_payload", issues };
    }
    return exact(input, ["status", "reason"]) ? { status: "rejected", reason: input.reason as RejectedReason } : null;
  }
  if (!exact(input, ["status", "reason"])) return null;
  if (input.status === "conflict" && member(input.reason, ["identity_conflict", "content_conflict", "sequence_conflict"]))
    return { status: "conflict", reason: input.reason as "identity_conflict" | "content_conflict" | "sequence_conflict" };
  return input.status === "retryable_error" && input.reason === "dependency_failure"
    ? { status: "retryable_error", reason: "dependency_failure" } : null;
}
function result<T>(input: unknown, record: (value: unknown) => T | null): IntakeWireResult<T> | null {
  if (!isServiceRecord(input)) return null;
  if (member(input.status, ["accepted", "duplicate"]) && exact(input, ["status", "record"])) {
    const value = record(input.record);
    return value ? { status: input.status as "accepted" | "duplicate", record: value } : null;
  }
  return failure(input);
}
export function validateObservationScope(input: unknown): ServiceValidation<ObservationScope> { return boundary(input, scope); }
export function validateObservationEnvelope(input: unknown): ServiceValidation<ObservationEnvelope> { return boundary(input, envelope); }
export function validateScopedObservation(input: unknown): ServiceValidation<ScopedObservation> { return boundary(input, scoped); }
export function validateCaptureIntakeResult(input: unknown): ServiceValidation<CaptureIntakeResult> {
  return boundary(input, value => result(value, record => { const checked = validateStoredCapture(record); return checked.ok ? checked.value : null; }));
}
export function validateObservationIntakeResult(input: unknown): ServiceValidation<ObservationIntakeResult> {
  return boundary(input, value => result(value, scoped));
}
