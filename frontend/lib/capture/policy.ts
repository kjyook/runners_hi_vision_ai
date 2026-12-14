import { isServiceId, isServiceInstant, isServiceRecord, validateLocalEvidenceRef } from "@runners-high/contracts";
import type {
  CaptureOwner, CapturePolicy, CaptureRun, CaptureSessionBinding, CaptureStoragePolicy,
  LocalPhotoRecord,
} from "./types.ts";

export const dayMilliseconds = 86_400_000;
const maxTimerDelay = 2_147_483_647;
const failures = new Set(["unsupported", "permission_required", "storage_full", "capacity_unknown",
  "storage_error", "index_error", "index_conflict", "file_conflict", "missing", "expired", "cancelled",
  "unauthorized", "busy", "invalid_input", "request_expired", "transfer_failed"]);
const exact = (v: Record<string, unknown>, keys: readonly string[]) =>
  Reflect.ownKeys(v).length === keys.length && keys.every((key) => Object.hasOwn(v, key));
const count = (v: unknown): v is number => typeof v === "number" && Number.isSafeInteger(v) && v >= 0;
const positive = (v: unknown): v is number => count(v) && v > 0;
const version = (v: unknown): v is string => typeof v === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(v);
const mime = (v: unknown) => v === "image/jpeg" || v === "image/png" || v === "image/webp";

export function isCaptureOwner(value: unknown): value is CaptureOwner {
  return isServiceRecord(value) && exact(value, ["facilityId", "studentId", "deviceId"])
    && [value.facilityId, value.studentId, value.deviceId].every(isServiceId);
}
export function sameOwner(a: CaptureOwner | null, b: CaptureOwner | null): boolean {
  return !!a && !!b && a.facilityId === b.facilityId && a.studentId === b.studentId && a.deviceId === b.deviceId;
}
export function isCaptureBinding(value: unknown): value is CaptureSessionBinding {
  return isServiceRecord(value) && exact(value, ["facilityId", "studentId", "deviceId", "clientInstanceId", "sessionId", "sessionRevision"])
    && [value.facilityId, value.studentId, value.deviceId, value.clientInstanceId, value.sessionId].every(isServiceId)
    && positive(value.sessionRevision);
}
export function sameBinding(a: CaptureSessionBinding | null, b: CaptureSessionBinding | null): boolean {
  return sameOwner(a, b) && !!a && !!b && a.sessionId === b.sessionId
    && a.clientInstanceId === b.clientInstanceId && a.sessionRevision === b.sessionRevision;
}
export function isStoragePolicy(value: unknown): value is CaptureStoragePolicy {
  return isServiceRecord(value) && exact(value, ["version", "retentionDays", "maxLocalImageBytes", "minFreeBytes", "maxTransferGraceMs"])
    && version(value.version) && (value.retentionDays === 1 || value.retentionDays === 7)
    && positive(value.maxLocalImageBytes) && count(value.minFreeBytes)
    && count(value.maxTransferGraceMs) && value.maxTransferGraceMs <= maxTimerDelay;
}
export function isLocalPhotoRecord(value: unknown): value is LocalPhotoRecord {
  if (!isServiceRecord(value) || !exact(value, ["revision", "storedAt", "sessionId", "folderId", "fileName", "ref", "policy", "lastFailure"])
    || !positive(value.revision) || !isServiceId(value.sessionId) || !isServiceId(value.folderId)
    || typeof value.fileName !== "string" || !/^rhv-[a-f0-9]{64}\.(jpg|png|webp)$/.test(value.fileName)
    || !isStoragePolicy(value.policy) || !(value.lastFailure === null
      || typeof value.lastFailure === "string" && failures.has(value.lastFailure))) return false;
  const ref = validateLocalEvidenceRef(value.ref);
  if (!ref.ok) return false;
  if (value.storedAt !== null && (!isServiceInstant(value.storedAt)
    || value.storedAt < ref.value.retentionAnchor.startedAt || value.storedAt > ref.value.lastConfirmedAt)) return false;
  if (ref.value.localState === "stored" && value.storedAt === null) return false;
  const extension = { "image/jpeg": "jpg", "image/png": "png", "image/webp": "webp" }[ref.value.mimeType];
  return value.fileName.endsWith(`.${extension}`) && value.policy.version === ref.value.retentionPolicyVersion
    && Date.parse(ref.value.localExpiresAt) - Date.parse(ref.value.retentionAnchor.startedAt)
      === value.policy.retentionDays * dayMilliseconds;
}
export function isCapturePolicy(value: unknown): value is CapturePolicy {
  return isServiceRecord(value) && exact(value, ["version", "analysisScheduleVersion", "cadenceMs", "maxLatenessMs",
    "frameTimeoutMs", "processingTimeoutMs", "mimeType", "targetScope"])
    && version(value.version) && version(value.analysisScheduleVersion)
    && positive(value.cadenceMs) && value.cadenceMs <= maxTimerDelay
    && count(value.maxLatenessMs) && value.maxLatenessMs < value.cadenceMs
    && positive(value.frameTimeoutMs) && value.frameTimeoutMs <= maxTimerDelay
    && positive(value.processingTimeoutMs) && value.processingTimeoutMs <= maxTimerDelay
    && mime(value.mimeType) && (value.targetScope === "assigned_study_place" || value.targetScope === "unresolved");
}
export function isCaptureRun(value: unknown): value is CaptureRun {
  return isServiceRecord(value) && exact(value, ["binding", "captureStreamId", "slotIdPrefix", "policy", "folderId", "storagePolicy"])
    && isCaptureBinding(value.binding) && isServiceId(value.captureStreamId) && isServiceId(value.slotIdPrefix)
    && (value.slotIdPrefix as string).length <= 80 && isServiceId(value.folderId)
    && isCapturePolicy(value.policy) && isStoragePolicy(value.storagePolicy);
}
