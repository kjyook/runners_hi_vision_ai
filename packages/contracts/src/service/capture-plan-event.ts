import { isServiceId, isServiceInstant, type ServiceValidation } from "./identity.js";

export type CapturePlanEventKind = "start" | "stop";

export interface CapturePlanEventReading {
  /** Original sample from the journal. It is not a server-verified occurrence. */
  readonly capturedAt: string;
  readonly generation: string;
  readonly observedMonotonicMs: number;
  readonly clockSyncId: string | null;
  readonly clockUncertaintyMs: number | null;
}

interface CapturePlanEventScope {
  readonly schemaVersion: 1;
  readonly planId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly sessionId: string;
  readonly sessionRevision: number;
  readonly clientInstanceId: string;
  readonly captureStreamId: string;
  readonly bindingRevision: string;
  readonly settingsVersion: string;
  readonly policyReceiptId: string | null;
  readonly policyHash: string | null;
  readonly samplingPolicyVersion: string;
  readonly analysisScheduleVersion: string;
  readonly cadenceMs: number;
}

/** Account comes from the authenticated session; local ownership is checked before enqueue. */
export type CapturePlanEventSubmission = CapturePlanEventScope & (
  | { readonly kind: "start"; readonly reading: CapturePlanEventReading }
  | { readonly kind: "stop"; readonly reading: CapturePlanEventReading | null; readonly reason: string; readonly captureEnabled: boolean }
);

interface CapturePlanEventReceiptKey {
  readonly schemaVersion: 1;
  readonly receiptId: string;
  readonly planId: string;
  readonly kind: CapturePlanEventKind;
  /** Set once at first successful intake and never changed by retry or counterpart arrival. */
  readonly receivedAt: string;
}

export type CapturePlanEventReceipt = CapturePlanEventReceiptKey & (
  | { readonly verification: "verified"; readonly occurredAt: string }
  | { readonly verification: "unverified"; readonly occurredAt: null }
);

export type CapturePlanEventResult =
  | { readonly status: "accepted" | "duplicate"; readonly receipt: CapturePlanEventReceipt }
  | { readonly status: "conflict"; readonly reason: "idempotency_conflict" | "identity_conflict" }
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" | "device_denied" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" | "capacity_exceeded" };

const ids = ["planId", "facilityId", "studentId", "deviceId", "sessionId", "clientInstanceId", "captureStreamId", "bindingRevision"];
const versions = ["settingsVersion", "samplingPolicyVersion", "analysisScheduleVersion"];
const common = ["schemaVersion", "kind", ...ids, "sessionRevision", ...versions, "policyReceiptId", "policyHash", "cadenceMs", "reading"];
const version = (v: unknown): v is string => typeof v === "string" && v.length <= 128 && /^[A-Za-z0-9][A-Za-z0-9._:-]*$/.test(v) && !/[^A-Za-z0-9._:-]/.test(v);
const count = (v: unknown): v is number => typeof v === "number" && Number.isSafeInteger(v) && v > 0;
const mono = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v) && v >= 0 && v <= Number.MAX_SAFE_INTEGER;
const member = (v: unknown, choices: readonly string[]): boolean => typeof v === "string" && choices.includes(v);
const kind = (v: unknown): v is CapturePlanEventKind => member(v, ["start", "stop"]);

/** Accept only detached JSON data. The wire has at most two nested objects. */
function snapshot(input: unknown, depth = 0): unknown {
  if (input === null || typeof input === "string" || typeof input === "boolean" || (typeof input === "number" && Number.isFinite(input))) return input;
  if (typeof input !== "object" || depth > 2 || Array.isArray(input)) throw new Error("invalid_capture_plan_event");
  const proto = Object.getPrototypeOf(input);
  if (proto !== Object.prototype && proto !== null) throw new Error("invalid_capture_plan_event");
  const result: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
  const fields = Reflect.ownKeys(input);
  if (fields.length > 24) throw new Error("invalid_capture_plan_event");
  for (const field of fields) {
    const descriptor = Object.getOwnPropertyDescriptor(input, field);
    if (typeof field !== "string" || !descriptor?.enumerable || !("value" in descriptor)) throw new Error("invalid_capture_plan_event");
    result[field] = snapshot(descriptor.value, depth + 1);
  }
  return Object.freeze({ ...result });
}

function exact(input: unknown, names: readonly string[]): input is Record<string, unknown> {
  return typeof input === "object" && input !== null && Object.keys(input).length === names.length
    && names.every(name => Object.hasOwn(input, name));
}

function reading(value: unknown): boolean {
  return exact(value, ["capturedAt", "generation", "observedMonotonicMs", "clockSyncId", "clockUncertaintyMs"])
    && isServiceInstant(value.capturedAt) && isServiceId(value.generation) && mono(value.observedMonotonicMs)
    && (value.clockSyncId === null ? value.clockUncertaintyMs === null
      : isServiceId(value.clockSyncId) && mono(value.clockUncertaintyMs));
}

function event(value: unknown): boolean {
  const isStop = exact(value, [...common, "reason", "captureEnabled"]) && value.kind === "stop";
  if (!isStop && !(exact(value, common) && value.kind === "start")) return false;
  const row = value as Record<string, unknown>;
  return row.schemaVersion === 1 && ids.every(key => isServiceId(row[key])) && versions.every(key => version(row[key]))
    && count(row.sessionRevision) && count(row.cadenceMs)
    && (row.policyReceiptId === null ? row.policyHash === null
      : isServiceId(row.policyReceiptId) && typeof row.policyHash === "string" && row.policyHash.length === 64 && /^[a-f0-9]+$/.test(row.policyHash))
    && (reading(row.reading) || (isStop && row.reading === null))
    && (!isStop || (isServiceId(row.reason) && typeof row.captureEnabled === "boolean"));
}

function receipt(value: unknown): boolean {
  return exact(value, ["schemaVersion", "receiptId", "planId", "kind", "receivedAt", "verification", "occurredAt"])
    && value.schemaVersion === 1 && isServiceId(value.receiptId) && isServiceId(value.planId) && kind(value.kind)
    && isServiceInstant(value.receivedAt)
    && (value.verification === "verified" ? isServiceInstant(value.occurredAt) && value.occurredAt <= value.receivedAt
      : value.verification === "unverified" && value.occurredAt === null);
}

function result(value: unknown): boolean {
  if (exact(value, ["status", "receipt"])) return member(value.status, ["accepted", "duplicate"]) && receipt(value.receipt);
  if (!exact(value, ["status", "reason"])) return false;
  return value.status === "conflict" && member(value.reason, ["idempotency_conflict", "identity_conflict"])
    || value.status === "rejected" && member(value.reason, ["invalid_payload", "unauthorized", "device_denied"])
    || value.status === "retryable_error" && member(value.reason, ["dependency_failure", "capacity_exceeded"]);
}

function validate<T>(input: unknown, check: (input: unknown) => boolean): ServiceValidation<T> {
  try { const value = snapshot(input); if (check(value)) return { ok: true, value: value as T }; }
  catch { /* The response never contains the rejected value. */ }
  return { ok: false, issues: [{ code: "invalid_shape", path: "capturePlanEvent" }] };
}

export function validateCapturePlanEventSubmission(value: unknown): ServiceValidation<CapturePlanEventSubmission> {
  return validate(value, event);
}

export function validateCapturePlanEventResult(value: unknown): ServiceValidation<CapturePlanEventResult> {
  return validate(value, result);
}
