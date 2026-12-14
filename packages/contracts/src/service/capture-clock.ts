import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceValidation,
} from "./identity.js";

/** Public claims only. Valid shapes do not prove ownership, nonce freshness or clock trust. */
export interface CaptureClockProbeRequest {
  readonly schemaVersion: 1;
  readonly requestId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly captureStreamId: string;
  readonly clientClockGeneration: string;
  readonly clientSentWallAt: string;
  readonly clientSentMonoMs: number;
}
export interface CaptureClockChallenge {
  readonly schemaVersion: 1;
  readonly requestId: string;
  readonly challengeId: string;
  readonly captureStreamId: string;
  readonly clientClockGeneration: string;
  readonly serverReceivedAt: string;
  readonly serverSentAt: string;
  readonly expiresAt: string;
  readonly nonce: string;
}
export interface CaptureClockCommitRequest {
  readonly schemaVersion: 1;
  readonly requestId: string;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
  readonly captureStreamId: string;
  readonly challengeId: string;
  readonly nonce: string;
  readonly clientClockGeneration: string;
  readonly clientReceivedWallAt: string;
  readonly clientReceivedMonoMs: number;
}
export interface CaptureClockMeasurement {
  readonly schemaVersion: 1;
  readonly clockSyncId: string;
  readonly captureStreamId: string;
  readonly clientClockGeneration: string;
  readonly clientReceivedMonoMs: number;
  readonly estimatedServerAtClientReceive: string;
  readonly uncertaintyMs: number;
  readonly validFrom: string;
  readonly validUntil: string;
  readonly policyVersion: string;
  readonly maxDriftPpm: number;
}
export type CaptureClockFailure =
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" | "device_denied" | "invalid_measurement" }
  | { readonly status: "conflict"; readonly reason: "idempotency_conflict" | "identity_conflict" | "stream_inactive" | "challenge_consumed" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" };
export type CaptureClockProbeResult =
  | { readonly status: "issued" | "duplicate"; readonly challenge: CaptureClockChallenge; readonly observedAt: string; readonly usable: boolean }
  | CaptureClockFailure;
export type CaptureClockCommitResult =
  | { readonly status: "recorded" | "duplicate"; readonly requestId: string; readonly measurement: CaptureClockMeasurement; readonly observedAt: string; readonly usable: boolean }
  | CaptureClockFailure;

const probeKeys = ["schemaVersion", "requestId", "facilityId", "studentId", "deviceId", "captureStreamId", "clientClockGeneration", "clientSentWallAt", "clientSentMonoMs"] as const;
const challengeKeys = ["schemaVersion", "requestId", "challengeId", "captureStreamId", "clientClockGeneration", "serverReceivedAt", "serverSentAt", "expiresAt", "nonce"] as const;
const commitKeys = ["schemaVersion", "requestId", "facilityId", "studentId", "deviceId", "captureStreamId", "challengeId", "nonce", "clientClockGeneration", "clientReceivedWallAt", "clientReceivedMonoMs"] as const;
const measurementKeys = ["schemaVersion", "clockSyncId", "captureStreamId", "clientClockGeneration", "clientReceivedMonoMs", "estimatedServerAtClientReceive", "uncertaintyMs", "validFrom", "validUntil", "policyVersion", "maxDriftPpm"] as const;
const mono = (x: unknown): x is number => typeof x === "number" && Number.isFinite(x) && x >= 0 && x <= Number.MAX_SAFE_INTEGER;
const uncertainty = (x: unknown): x is number => typeof x === "number" && Number.isSafeInteger(x) && x > 0;
const drift = (x: unknown): x is number => typeof x === "number" && Number.isFinite(x) && x >= 0 && x < 1_000_000;
const version = (x: unknown): x is string => typeof x === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(x);
// Exactly 32 bytes, unpadded base64url; final character must have canonical zero tail bits.
const nonce = (x: unknown): x is string => typeof x === "string" && x.length === 43 && /^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$/.test(x);
const member = (x: unknown, values: readonly string[]): x is string => typeof x === "string" && values.includes(x);
function keys(x: unknown, names: readonly string[]): x is Record<string, unknown> {
  return isServiceRecord(x) && hasServiceKeys(x, names) && Reflect.ownKeys(x).length === names.length;
}
function ids(x: Record<string, unknown>, names: readonly string[]): boolean { return names.every(name => isServiceId(x[name])); }
function invalid<T>(): ServiceValidation<T> { return { ok: false, issues: [{ code: "invalid_shape", path: "captureClock" }] }; }

export function validateCaptureClockProbeRequest(x: unknown): ServiceValidation<CaptureClockProbeRequest> {
  if (!keys(x, probeKeys) || x.schemaVersion !== 1
    || !ids(x, ["requestId", "facilityId", "studentId", "deviceId", "captureStreamId", "clientClockGeneration"])
    || !isServiceInstant(x.clientSentWallAt) || !mono(x.clientSentMonoMs)) return invalid();
  return { ok: true, value: { ...x } as unknown as CaptureClockProbeRequest };
}
export function validateCaptureClockChallenge(x: unknown): ServiceValidation<CaptureClockChallenge> {
  if (!keys(x, challengeKeys) || x.schemaVersion !== 1
    || !ids(x, ["requestId", "challengeId", "captureStreamId", "clientClockGeneration"])
    || !nonce(x.nonce) || !isServiceInstant(x.serverReceivedAt) || !isServiceInstant(x.serverSentAt)
    || !isServiceInstant(x.expiresAt) || x.serverReceivedAt > x.serverSentAt || x.serverSentAt >= x.expiresAt) return invalid();
  return { ok: true, value: { ...x } as unknown as CaptureClockChallenge };
}
export function validateCaptureClockCommitRequest(x: unknown): ServiceValidation<CaptureClockCommitRequest> {
  if (!keys(x, commitKeys) || x.schemaVersion !== 1
    || !ids(x, ["requestId", "facilityId", "studentId", "deviceId", "captureStreamId", "challengeId", "clientClockGeneration"])
    || !nonce(x.nonce) || !isServiceInstant(x.clientReceivedWallAt) || !mono(x.clientReceivedMonoMs)) return invalid();
  return { ok: true, value: { ...x } as unknown as CaptureClockCommitRequest };
}
export function validateCaptureClockMeasurement(x: unknown): ServiceValidation<CaptureClockMeasurement> {
  if (!keys(x, measurementKeys) || x.schemaVersion !== 1
    || !ids(x, ["clockSyncId", "captureStreamId", "clientClockGeneration"])
    || !mono(x.clientReceivedMonoMs) || !uncertainty(x.uncertaintyMs) || !drift(x.maxDriftPpm) || !version(x.policyVersion)
    || !isServiceInstant(x.estimatedServerAtClientReceive) || !isServiceInstant(x.validFrom) || !isServiceInstant(x.validUntil)
    || x.estimatedServerAtClientReceive > x.validFrom || x.validFrom >= x.validUntil
    || Date.parse(x.validFrom) - Date.parse(x.estimatedServerAtClientReceive) > x.uncertaintyMs) return invalid();
  return { ok: true, value: { ...x } as unknown as CaptureClockMeasurement };
}
function failure(x: Record<string, unknown>): CaptureClockFailure | null {
  if (!hasServiceKeys(x, ["status", "reason"]) || Reflect.ownKeys(x).length !== 2) return null;
  if (x.status === "rejected" && member(x.reason, ["invalid_payload", "unauthorized", "device_denied", "invalid_measurement"]))
    return { status: "rejected", reason: x.reason as "invalid_payload" | "unauthorized" | "device_denied" | "invalid_measurement" };
  if (x.status === "conflict" && member(x.reason, ["idempotency_conflict", "identity_conflict", "stream_inactive", "challenge_consumed"]))
    return { status: "conflict", reason: x.reason as "idempotency_conflict" | "identity_conflict" | "stream_inactive" | "challenge_consumed" };
  return x.status === "retryable_error" && x.reason === "dependency_failure"
    ? { status: "retryable_error", reason: "dependency_failure" } : null;
}
export function validateCaptureClockProbeResult(x: unknown): ServiceValidation<CaptureClockProbeResult> {
  if (!isServiceRecord(x)) return invalid();
  const failed = failure(x); if (failed) return { ok: true, value: failed };
  if (!keys(x, ["status", "challenge", "observedAt", "usable"]) || !member(x.status, ["issued", "duplicate"])
    || !isServiceInstant(x.observedAt) || typeof x.usable !== "boolean") return invalid();
  const challenge = validateCaptureClockChallenge(x.challenge);
  if (!challenge.ok || x.observedAt < challenge.value.serverSentAt || (x.usable && x.observedAt >= challenge.value.expiresAt)
    || (x.status === "issued" && !x.usable)) return invalid();
  return { ok: true, value: { status: x.status as "issued" | "duplicate", challenge: challenge.value, observedAt: x.observedAt, usable: x.usable } };
}
export function validateCaptureClockCommitResult(x: unknown): ServiceValidation<CaptureClockCommitResult> {
  if (!isServiceRecord(x)) return invalid();
  const failed = failure(x); if (failed) return { ok: true, value: failed };
  if (!keys(x, ["status", "requestId", "measurement", "observedAt", "usable"]) || !member(x.status, ["recorded", "duplicate"])
    || !isServiceId(x.requestId) || !isServiceInstant(x.observedAt) || typeof x.usable !== "boolean") return invalid();
  const measurement = validateCaptureClockMeasurement(x.measurement);
  if (!measurement.ok || x.observedAt < measurement.value.validFrom || (x.usable && x.observedAt >= measurement.value.validUntil)
    || (x.status === "recorded" && !x.usable)) return invalid();
  return { ok: true, value: { status: x.status as "recorded" | "duplicate", requestId: x.requestId,
    measurement: measurement.value, observedAt: x.observedAt, usable: x.usable } };
}
