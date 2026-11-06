import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord, type ServiceValidation,
} from "./identity.js";
import { validateStudentCaptureSamplingSettings, type StudentCaptureSamplingSettings } from "./student-capture-settings.js";

/** A policy receipt identifies a server snapshot, not a public authorization capability. */
export interface CapturePlanPolicyRequest {
  readonly schemaVersion: 1;
  readonly requestId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly captureStreamId: string;
}
export interface CapturePlanPolicyReceipt {
  readonly schemaVersion: 1;
  readonly policyReceiptId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly sessionId: string;
  readonly sessionRevision: number;
  readonly clientInstanceId: string;
  readonly captureStreamId: string;
  readonly bindingRevision: string;
  readonly settingsVersion: string;
  readonly capture: StudentCaptureSamplingSettings;
  /** Syntax only at the wire boundary; the server verifies the canonical capture-policy hash. */
  readonly policyHash: string;
  readonly issuedAt: string;
  readonly validUntil: string;
}
export type CapturePlanPolicyResult =
  | { readonly status: "ready"; readonly requestId: string; readonly policy: CapturePlanPolicyReceipt; readonly observedAt: string; readonly usable: boolean }
  | { readonly status: "unavailable"; readonly requestId: string; readonly reason: "settings_not_configured" }
  | { readonly status: "conflict"; readonly requestId: string; readonly reason: "idempotency_conflict" }
  | { readonly status: "rejected"; readonly requestId: string; readonly reason: "stream_unavailable" }
  | { readonly status: "retryable_error"; readonly requestId: string; readonly reason: "dependency_failure" | "capacity_exceeded" };

const id = (input: unknown): input is string => isServiceId(input) && !/[^A-Za-z0-9_-]/.test(input);
const version = (input: unknown): input is string => typeof input === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(input) && !/[^A-Za-z0-9._:-]/.test(input);
const hash = (input: unknown): input is string => typeof input === "string" && /^[a-f0-9]{64}$/.test(input) && !/[^a-f0-9]/.test(input);
const exact = (input: unknown, keys: readonly string[]): input is Record<string, unknown> =>
  isServiceRecord(input) && hasServiceKeys(input, keys) && Reflect.ownKeys(input).length === keys.length;
const requestKeys = ["schemaVersion", "requestId", "facilityId", "studentId", "deviceId", "captureStreamId"];
const policyIds = ["policyReceiptId", "facilityId", "studentId", "deviceId", "sessionId", "clientInstanceId", "captureStreamId", "bindingRevision"];
const policyKeys = ["schemaVersion", ...policyIds, "sessionRevision", "settingsVersion", "capture", "policyHash", "issuedAt", "validUntil"];
function request(input: unknown): boolean {
  return exact(input, requestKeys) && input.schemaVersion === 1 && requestKeys.slice(1).every(key => id(input[key]));
}
function policy(input: unknown): input is CapturePlanPolicyReceipt {
  return exact(input, policyKeys) && input.schemaVersion === 1 && policyIds.every(key => id(input[key]))
    && typeof input.sessionRevision === "number" && Number.isSafeInteger(input.sessionRevision) && input.sessionRevision >= 1
    && version(input.settingsVersion) && validateStudentCaptureSamplingSettings(input.capture).ok && hash(input.policyHash)
    && isServiceInstant(input.issuedAt) && isServiceInstant(input.validUntil) && input.issuedAt < input.validUntil;
}
function result(input: unknown): boolean {
  if (exact(input, ["status", "requestId", "policy", "observedAt", "usable"])) {
    return input.status === "ready" && id(input.requestId) && policy(input.policy) && isServiceInstant(input.observedAt) && typeof input.usable === "boolean"
      && input.observedAt >= input.policy.issuedAt && (!input.usable || input.observedAt < input.policy.validUntil);
  }
  if (!exact(input, ["status", "requestId", "reason"]) || !id(input.requestId)) return false;
  return input.status === "unavailable" && input.reason === "settings_not_configured"
    || input.status === "conflict" && input.reason === "idempotency_conflict"
    || input.status === "rejected" && input.reason === "stream_unavailable"
    || input.status === "retryable_error" && (input.reason === "dependency_failure" || input.reason === "capacity_exceeded");
}
/** Copy data descriptors before validation so hidden/accessor/serialization fields cannot disappear. */
function snapshot(input: unknown, ancestors = new Set<object>(), depth = 0): unknown {
  if (input === null || typeof input === "string" || typeof input === "boolean") return input;
  if (typeof input === "number") { if (!Number.isFinite(input)) throw new Error("invalid_capture_plan_policy"); return input; }
  if (typeof input !== "object" || depth > 64 || ancestors.has(input)) throw new Error("invalid_capture_plan_policy");
  const prototype = Object.getPrototypeOf(input);
  if (Array.isArray(input) ? prototype !== Array.prototype : prototype !== Object.prototype && prototype !== null) throw new Error("invalid_capture_plan_policy");
  ancestors.add(input);
  try {
    const keys = Reflect.ownKeys(input);
    if (Array.isArray(input)) {
      if (keys.length !== input.length + 1 || keys.some(key => key !== "length" && (typeof key !== "string" || !/^(0|[1-9][0-9]*)$/.test(key)))) throw new Error("invalid_capture_plan_policy");
      const values: unknown[] = [];
      for (let index = 0; index < input.length; index++) {
        const descriptor = Object.getOwnPropertyDescriptor(input, String(index));
        if (!descriptor?.enumerable || !("value" in descriptor)) throw new Error("invalid_capture_plan_policy");
        values.push(snapshot(descriptor.value, ancestors, depth + 1));
      }
      return Object.freeze(values);
    }
    const value: Record<string, unknown> = {};
    for (const key of keys) {
      if (typeof key !== "string") throw new Error("invalid_capture_plan_policy");
      const descriptor = Object.getOwnPropertyDescriptor(input, key);
      if (!descriptor?.enumerable || !("value" in descriptor)) throw new Error("invalid_capture_plan_policy");
      Object.defineProperty(value, key, { enumerable: true, value: snapshot(descriptor.value, ancestors, depth + 1) });
    }
    return Object.freeze(value);
  } finally { ancestors.delete(input); }
}
function boundary<T>(input: unknown, valid: (value: unknown) => boolean): ServiceValidation<T> {
  try { const value = snapshot(input); if (valid(value)) return { ok: true, value: value as T }; } catch { /* Fixed issue; no rejected values in diagnostics. */ }
  return { ok: false, issues: [{ code: "invalid_shape", path: "capturePlanPolicy" }] };
}
export function validateCapturePlanPolicyRequest(input: unknown): ServiceValidation<CapturePlanPolicyRequest> { return boundary(input, request); }
export function validateCapturePlanPolicyReceipt(input: unknown): ServiceValidation<CapturePlanPolicyReceipt> { return boundary(input, policy); }
export function validateCapturePlanPolicyResult(input: unknown): ServiceValidation<CapturePlanPolicyResult> { return boundary(input, result); }
