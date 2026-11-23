import { hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord, type ServiceValidation } from "./identity.js";
import { isObservationHash } from "./observation.js";
import { STUDY_INTERVAL_REASONS, type StudyIntervalCandidate } from "./study-interval.js";

export const INTERVAL_EVIDENCE_PATH = "/api/interval-evidence";
/** Technical lease budget; successful photo retention is independently fixed at seven days. */
export const INTERVAL_EVIDENCE_RESERVATION_MS = 120_000;
export interface IntervalEvidenceSource { readonly intervalId: string; readonly revision: number; readonly batchId: string; readonly contentHash: string }
export interface IntervalEvidenceScope { readonly facilityId: string; readonly studentId: string; readonly deviceId: string }
export interface IntervalEvidenceSelection { readonly schemaVersion: 1; readonly scope: IntervalEvidenceScope; readonly source: IntervalEvidenceSource; readonly evidenceId: string }
export interface IntervalEvidencePermit extends StudyIntervalCandidate, IntervalEvidenceScope {
  readonly schemaVersion: 1; readonly permitId: string; readonly fence: number; readonly source: IntervalEvidenceSource;
  readonly requestedAt: string; readonly expiresAt: string;
}
export interface IntervalEvidenceCommand { readonly schemaVersion: 1; readonly scope: IntervalEvidenceScope; readonly permitId: string; readonly fence: number }
export interface IntervalEvidenceAck { readonly permitId: string; readonly assetId: string; readonly evidenceId: string; readonly contentHash: string; readonly storedAt: string; readonly serverExpiresAt: string }
export type IntervalEvidenceResult = { readonly status: "permitted"; readonly permit: IntervalEvidencePermit }
  | { readonly status: "stored"; readonly ack: IntervalEvidenceAck }
  | { readonly status: "released" }
  | { readonly status: "unavailable"; readonly reason: "quota_full" | "episode_selected" | "candidate_unavailable" | "other_candidate_preferred" | "permit_expired" | "receipt_pending" | "source_unavailable" }
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" | "identity_conflict" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" };
const exact = (v: unknown, keys: readonly string[]): v is Record<string, unknown> => isServiceRecord(v) && hasServiceKeys(v, keys);
const integer = (v: unknown): v is number => Number.isSafeInteger(v) && (v as number) > 0;
const scope = (v: unknown): v is IntervalEvidenceScope => exact(v, ["facilityId", "studentId", "deviceId"]) && Object.values(v).every(isServiceId);
const source = (v: unknown): v is IntervalEvidenceSource => exact(v, ["intervalId", "revision", "batchId", "contentHash"]) && isServiceId(v.intervalId) && isServiceId(v.batchId) && integer(v.revision) && isObservationHash(v.contentHash);
function snapshot(input: unknown, depth = 0, budget = { nodes: 0 }): unknown {
  if (++budget.nodes > 512 || depth > 12) throw new Error("invalid_interval_evidence");
  if (input === null || typeof input === "boolean") return input;
  if (typeof input === "number" && Number.isFinite(input)) return input;
  if (typeof input === "string" && input.length <= 2_048) {
    for (let i = 0; i < input.length; i++) {
      const code = input.charCodeAt(i);
      if (code >= 0xd800 && code <= 0xdbff) {
        const low = input.charCodeAt(++i);
        if (!(low >= 0xdc00 && low <= 0xdfff)) throw new Error("invalid_interval_evidence");
      } else if (code >= 0xdc00 && code <= 0xdfff) throw new Error("invalid_interval_evidence");
    }
    return input;
  }
  if (typeof input !== "object" || input === null) throw new Error("invalid_interval_evidence");
  const proto = Object.getPrototypeOf(input);
  if (Array.isArray(input)) {
    if (proto !== Array.prototype || input.length > 32) throw new Error("invalid_interval_evidence");
    const names = Reflect.ownKeys(input);
    if (names.length !== input.length + 1 || !names.includes("length")) throw new Error("invalid_interval_evidence");
    const result: unknown[] = [];
    for (let i = 0; i < input.length; i++) {
      const d = Object.getOwnPropertyDescriptor(input, String(i));
      if (!d || !d.enumerable || !("value" in d)) throw new Error("invalid_interval_evidence");
      result.push(snapshot(d.value, depth + 1, budget));
    }
    return Object.freeze(result);
  }
  if (proto !== Object.prototype && proto !== null) throw new Error("invalid_interval_evidence");
  const names = Reflect.ownKeys(input);
  if (names.length > 64) throw new Error("invalid_interval_evidence");
  const out: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
  for (const name of names) {
    const d = Object.getOwnPropertyDescriptor(input, name);
    if (typeof name !== "string" || !d?.enumerable || !("value" in d)) throw new Error("invalid_interval_evidence");
    out[name] = snapshot(d.value, depth + 1, budget);
  }
  return Object.freeze({ ...out });
}

function checked<T>(input: unknown, validator: (v: unknown) => boolean): ServiceValidation<T> {
  try { const stable: unknown = snapshot(input); if (validator(stable)) return { ok: true, value: stable as T }; } catch { /* fail closed */ }
  return { ok: false, issues: [{ code: "invalid_shape", path: "intervalEvidence" }] };
}
export const validateIntervalEvidenceSelection = (v: unknown): ServiceValidation<IntervalEvidenceSelection> => checked(v, v => exact(v, ["schemaVersion", "scope", "source", "evidenceId"]) && v.schemaVersion === 1 && scope(v.scope) && source(v.source) && isServiceId(v.evidenceId));
export const validateIntervalEvidenceCommand = (v: unknown): ServiceValidation<IntervalEvidenceCommand> => checked(v, v => exact(v, ["schemaVersion", "scope", "permitId", "fence"]) && v.schemaVersion === 1 && scope(v.scope) && isServiceId(v.permitId) && integer(v.fence));
export function validateIntervalEvidencePermit(input: unknown): ServiceValidation<IntervalEvidencePermit> {
  return checked(input, v => exact(v, ["schemaVersion", "permitId", "fence", "source", "facilityId", "studentId", "deviceId", "captureId", "evidenceId", "contentHash", "capturedAt", "mimeType", "byteSize", "reason", "episodeKey", "requestedAt", "expiresAt"])
    && v.schemaVersion === 1 && [v.permitId, v.facilityId, v.studentId, v.deviceId, v.captureId, v.evidenceId].every(isServiceId)
    && integer(v.fence) && source(v.source) && isObservationHash(v.contentHash) && v.mimeType === "image/jpeg"
    && integer(v.byteSize) && v.byteSize <= 16_777_216 && STUDY_INTERVAL_REASONS.includes(v.reason as never)
    && typeof v.episodeKey === "string" && v.episodeKey.length > 0 && v.episodeKey.length <= 1024 && ![...v.episodeKey].some(c => c.charCodeAt(0) < 32 || c.charCodeAt(0) === 127)
    && isServiceInstant(v.capturedAt) && isServiceInstant(v.requestedAt) && isServiceInstant(v.expiresAt)
    && v.capturedAt <= v.requestedAt && Date.parse(v.expiresAt) - Date.parse(v.requestedAt) === INTERVAL_EVIDENCE_RESERVATION_MS);
}
export function validateIntervalEvidenceAck(input: unknown): ServiceValidation<IntervalEvidenceAck> {
  return checked(input, v => exact(v, ["permitId", "assetId", "evidenceId", "contentHash", "storedAt", "serverExpiresAt"])
    && [v.permitId, v.assetId, v.evidenceId].every(isServiceId) && isObservationHash(v.contentHash)
    && isServiceInstant(v.storedAt) && isServiceInstant(v.serverExpiresAt) && Date.parse(v.serverExpiresAt) - Date.parse(v.storedAt) === 604_800_000);
}
export function validateIntervalEvidenceResult(input: unknown): ServiceValidation<IntervalEvidenceResult> {
  return checked(input, v => {
    if (!isServiceRecord(v)) return false;
    if (v.status === "permitted") return exact(v, ["status", "permit"]) && validateIntervalEvidencePermit(v.permit).ok;
    if (v.status === "stored") return exact(v, ["status", "ack"]) && validateIntervalEvidenceAck(v.ack).ok;
    if (v.status === "released") return exact(v, ["status"]);
    if (!exact(v, ["status", "reason"])) return false;
    return v.status === "unavailable" && ["quota_full", "episode_selected", "candidate_unavailable", "other_candidate_preferred", "permit_expired", "receipt_pending", "source_unavailable"].includes(v.reason as string)
      || v.status === "rejected" && ["invalid_payload", "unauthorized", "identity_conflict"].includes(v.reason as string)
      || v.status === "retryable_error" && v.reason === "dependency_failure";
  });
}
