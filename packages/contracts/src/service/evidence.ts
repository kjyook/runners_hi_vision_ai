import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceContractIssueCode, type ServiceValidation,
} from "./identity.js";
import { isObservationHash, type StoredCapture } from "./observation.js";

/** Supported wire formats, not an operating allowlist or a default size policy. */
export type EvidenceImageMimeType = "image/jpeg" | "image/png" | "image/webp";
export interface EvidenceBinding {
  readonly facilityId: string;
  readonly studentId: string;
  readonly captureId: string;
  readonly deviceId: string;
  readonly evidenceId: string;
  readonly contentHash: string;
}
export type EvidenceTargetRef =
  | { readonly kind: "report"; readonly reportId: string; readonly revision: number }
  | { readonly kind: "episode"; readonly episodeId: string; readonly policyVersion: string };
export type EvidencePurpose = "report_evidence" | "attention_evidence" | "teacher_evidence";
/** Describes the requester only. This is never an authentication/authorization credential. */
export type EvidenceRequesterScope =
  | { readonly kind: "service_job"; readonly facilityId: string; readonly studentId: string; readonly jobId: string }
  | { readonly kind: "teacher"; readonly facilityId: string; readonly studentId: string; readonly accountId: string };
export interface EvidenceUsageRef {
  readonly purpose: EvidencePurpose;
  readonly targetRef: EvidenceTargetRef;
}
/** Request body contains selection identifiers, never a role/credential or a filesystem path. */
export interface EvidenceSelectionCommand {
  readonly requestKey: string;
  readonly binding: EvidenceBinding;
  readonly usage: EvidenceUsageRef;
}
/** Emitted only after private file persistence and the metadata transaction have both committed. */
export interface EvidenceStorageAck {
  readonly requestId: string;
  readonly assetId: string;
  readonly contentHash: string;
  readonly storedAt: string;
  readonly serverExpiresAt: string;
}
export type LocalEvidenceState = "pending" | "stored" | "permission_required" | "storage_error"
  | "missing" | "expired" | "deleting" | "deleted";
/** Fixed retention origin; an untrusted capture clock never determines local deletion. */
export type LocalRetentionAnchor =
  | { readonly startedAt: string; readonly basis: "verified_capture"; readonly reason: "verified_capture_time" }
  | { readonly startedAt: string; readonly basis: "device_storage";
      readonly reason: "unverified_capture_time" | "quarantined_capture_time" };
export interface LocalEvidenceRef extends EvidenceBinding {
  readonly schemaVersion: 1;
  readonly capturedAt: string;
  readonly captureTimeTrust: StoredCapture["timeTrust"];
  readonly retentionAnchor: LocalRetentionAnchor;
  readonly mimeType: EvidenceImageMimeType;
  readonly byteSize: number;
  /** Last confirmed device state, not proof that the device is online now. */
  readonly localState: LocalEvidenceState;
  readonly localExpiresAt: string;
  readonly lastConfirmedAt: string;
  readonly retentionPolicyVersion: string;
}
export type EvidenceFetchStatus = "requested" | "waiting_device" | "transferring" | "storing" | "ready" | "failed" | "expired";
export interface EvidenceFetchRequest extends Omit<EvidenceBinding, "contentHash">, EvidenceUsageRef {
  readonly schemaVersion: 1;
  readonly requestId: string;
  readonly expectedHash: string;
  readonly capturedAt: string;
  readonly captureTimeTrust: StoredCapture["timeTrust"];
  readonly mimeType: EvidenceImageMimeType;
  readonly byteSize: number;
  readonly requesterScope: EvidenceRequesterScope;
  readonly requestedAt: string;
  /** Immutable deadline for this request; retrying must not extend it. */
  readonly expiresAt: string;
  readonly status: EvidenceFetchStatus;
  /** Present only after verified durable storage. The service must verify the actual asset. */
  readonly assetId: string | null;
}
export type EvidenceStorageStatus = "pending" | "storing" | "available" | "failed" | "expired" | "deleted";
export interface EvidenceAsset extends EvidenceBinding {
  readonly schemaVersion: 1;
  readonly assetId: string;
  readonly capturedAt: string;
  readonly captureTimeTrust: StoredCapture["timeTrust"];
  readonly byteSize: number;
  readonly mimeType: EvidenceImageMimeType;
  readonly storedAt: string | null;
  /** Explicit server policy. Never inferred from the device's seven-day retention. */
  readonly serverExpiresAt: string;
  readonly serverRetentionPolicyVersion: string;
  readonly storageStatus: EvidenceStorageStatus;
  readonly usageRefs: readonly EvidenceUsageRef[];
}
export type LocalCleanupState = "pending" | "running" | "succeeded" | "failed";
/** Codes only: raw filesystem/OS errors may disclose paths or other private values. */
export type LocalCleanupError = "permission_required" | "delete_failed" | "index_conflict" | "storage_unavailable";
export interface LocalCleanupRecord extends EvidenceBinding {
  readonly schemaVersion: 1;
  readonly cleanupId: string;
  readonly state: LocalCleanupState;
  readonly requestedAt: string;
  readonly startedAt: string | null;
  readonly completedAt: string | null;
  readonly lastError: LocalCleanupError | null;
  readonly retentionPolicyVersion: string;
}

const bindingKeys = ["facilityId", "studentId", "captureId", "deviceId", "evidenceId", "contentHash"] as const;
const localKeys = [...bindingKeys, "schemaVersion", "capturedAt", "captureTimeTrust", "retentionAnchor", "mimeType", "byteSize", "localState", "localExpiresAt",
  "lastConfirmedAt", "retentionPolicyVersion"] as const;
const requestKeys = ["facilityId", "studentId", "captureId", "deviceId", "evidenceId", "schemaVersion", "requestId",
  "expectedHash", "capturedAt", "captureTimeTrust", "mimeType", "byteSize", "purpose", "targetRef", "requesterScope", "requestedAt", "expiresAt", "status", "assetId"] as const;
const assetKeys = [...bindingKeys, "schemaVersion", "assetId", "capturedAt", "captureTimeTrust", "mimeType", "byteSize", "storedAt",
  "serverExpiresAt", "serverRetentionPolicyVersion", "storageStatus", "usageRefs"] as const;
const cleanupKeys = [...bindingKeys, "schemaVersion", "cleanupId", "state", "requestedAt", "startedAt", "completedAt", "lastError", "retentionPolicyVersion"] as const;
const localStates: readonly string[] = ["pending", "stored", "permission_required", "storage_error", "missing", "expired", "deleting", "deleted"];
const requestStates: readonly string[] = ["requested", "waiting_device", "transferring", "storing", "ready", "failed", "expired"];
const storageStates: readonly string[] = ["pending", "storing", "available", "failed", "expired", "deleted"];
const cleanupStates: readonly string[] = ["pending", "running", "succeeded", "failed"];
const cleanupErrors: readonly string[] = ["permission_required", "delete_failed", "index_conflict", "storage_unavailable"];
const purposes: readonly string[] = ["report_evidence", "attention_evidence", "teacher_evidence"];
const captureTimeTrusts: readonly string[] = ["verified", "unverified", "quarantined"];
const member = (value: unknown, choices: readonly string[]): value is string => typeof value === "string" && choices.includes(value);
const version = (value: unknown): value is string => typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value);
const positiveInteger = (value: unknown): value is number => typeof value === "number" && Number.isSafeInteger(value) && value > 0;
const nullableInstant = (value: unknown): value is string | null => value === null || isServiceInstant(value);
const mime = (value: unknown): value is EvidenceImageMimeType => member(value, ["image/jpeg", "image/png", "image/webp"]);
/** Reject hidden/symbol properties too; wire DTOs contain only the named JSON fields. */
function hasEvidenceKeys(value: Record<string, unknown>, keys: readonly string[]): boolean {
  return hasServiceKeys(value, keys) && Reflect.ownKeys(value).length === keys.length;
}
function invalid<T>(path: string, code: ServiceContractIssueCode = "invalid_shape"): ServiceValidation<T> {
  return { ok: false, issues: [{ code, path }] };
}
function hasIdentity(value: Record<string, unknown>): boolean {
  return [value.facilityId, value.studentId, value.captureId, value.deviceId, value.evidenceId].every(isServiceId);
}
function hasBinding(value: Record<string, unknown>): boolean {
  return hasIdentity(value) && isObservationHash(value.contentHash);
}
function cloneBinding(value: EvidenceBinding): EvidenceBinding {
  return { facilityId: value.facilityId, studentId: value.studentId, captureId: value.captureId,
    deviceId: value.deviceId, evidenceId: value.evidenceId, contentHash: value.contentHash };
}
export function validateEvidenceBinding(value: unknown): ServiceValidation<EvidenceBinding> {
  if (!isServiceRecord(value) || !hasEvidenceKeys(value, bindingKeys)) return invalid("binding");
  if (!hasIdentity(value)) return invalid("binding.identity", "invalid_id");
  if (!isObservationHash(value.contentHash)) return invalid("binding.contentHash");
  return { ok: true, value: cloneBinding(value as unknown as EvidenceBinding) };
}
/** Compare already validated bindings. Equality is not proof of current access rights. */
export function evidenceBindingsMatch(left: EvidenceBinding | EvidenceFetchRequest, right: EvidenceBinding | EvidenceFetchRequest): boolean {
  return left.facilityId === right.facilityId && left.studentId === right.studentId && left.captureId === right.captureId
    && left.deviceId === right.deviceId && left.evidenceId === right.evidenceId
    && ("expectedHash" in left ? left.expectedHash : left.contentHash) === ("expectedHash" in right ? right.expectedHash : right.contentHash);
}
export function validateEvidenceTargetRef(value: unknown): ServiceValidation<EvidenceTargetRef> {
  if (!isServiceRecord(value)) return invalid("targetRef");
  if (value.kind === "report" && hasEvidenceKeys(value, ["kind", "reportId", "revision"])
    && isServiceId(value.reportId) && positiveInteger(value.revision))
    return { ok: true, value: { kind: "report", reportId: value.reportId, revision: value.revision } };
  if (value.kind === "episode" && hasEvidenceKeys(value, ["kind", "episodeId", "policyVersion"])
    && isServiceId(value.episodeId) && version(value.policyVersion))
    return { ok: true, value: { kind: "episode", episodeId: value.episodeId, policyVersion: value.policyVersion } };
  return invalid("targetRef");
}
export function validateEvidenceRequesterScope(value: unknown): ServiceValidation<EvidenceRequesterScope> {
  if (!isServiceRecord(value) || !isServiceId(value.facilityId) || !isServiceId(value.studentId)) return invalid("requesterScope");
  if (value.kind === "service_job" && hasEvidenceKeys(value, ["kind", "facilityId", "studentId", "jobId"]) && isServiceId(value.jobId))
    return { ok: true, value: { kind: "service_job", facilityId: value.facilityId, studentId: value.studentId, jobId: value.jobId } };
  if (value.kind === "teacher" && hasEvidenceKeys(value, ["kind", "facilityId", "studentId", "accountId"]) && isServiceId(value.accountId))
    return { ok: true, value: { kind: "teacher", facilityId: value.facilityId, studentId: value.studentId, accountId: value.accountId } };
  return invalid("requesterScope");
}
function purposeMatchesTarget(purpose: EvidencePurpose, target: EvidenceTargetRef): boolean {
  return purpose === "teacher_evidence" || (purpose === "report_evidence" ? target.kind === "report" : target.kind === "episode");
}
export function validateEvidenceUsageRef(value: unknown): ServiceValidation<EvidenceUsageRef> {
  if (!isServiceRecord(value) || !hasEvidenceKeys(value, ["purpose", "targetRef"]) || !member(value.purpose, purposes)) return invalid("usageRef");
  const target = validateEvidenceTargetRef(value.targetRef);
  if (!target.ok) return target;
  const purpose = value.purpose as EvidencePurpose;
  if (!purposeMatchesTarget(purpose, target.value)) return invalid("usageRef.targetRef", "scope_mismatch");
  return { ok: true, value: { purpose, targetRef: target.value } };
}
export function validateLocalEvidenceRef(value: unknown): ServiceValidation<LocalEvidenceRef> {
  if (!isServiceRecord(value) || !hasEvidenceKeys(value, localKeys) || value.schemaVersion !== 1) return invalid("localEvidence");
  if (!hasBinding(value)) return invalid("localEvidence.binding");
  if (!mime(value.mimeType) || !positiveInteger(value.byteSize) || !version(value.retentionPolicyVersion)) return invalid("localEvidence.metadata");
  if (!member(value.localState, localStates)) return invalid("localEvidence.localState", "invalid_enum");
  if (!member(value.captureTimeTrust, captureTimeTrusts)) return invalid("localEvidence.captureTimeTrust", "invalid_enum");
  if (!isServiceInstant(value.capturedAt) || !isServiceInstant(value.localExpiresAt) || !isServiceInstant(value.lastConfirmedAt))
    return invalid("localEvidence.time", "invalid_time");
  const anchor = value.retentionAnchor;
  if (!isServiceRecord(anchor) || !hasEvidenceKeys(anchor, ["startedAt", "basis", "reason"])) return invalid("localEvidence.retentionAnchor");
  if (!isServiceInstant(anchor.startedAt)) return invalid("localEvidence.retentionAnchor.startedAt", "invalid_time");
  if (value.captureTimeTrust === "verified"
    ? anchor.basis !== "verified_capture" || anchor.reason !== "verified_capture_time" || anchor.startedAt !== value.capturedAt
    : anchor.basis !== "device_storage" || anchor.reason !== `${value.captureTimeTrust}_capture_time`)
    return invalid("localEvidence.retentionAnchor");
  if (value.localExpiresAt <= anchor.startedAt || value.lastConfirmedAt < anchor.startedAt
    || (value.localState === "expired" && value.lastConfirmedAt < value.localExpiresAt))
    return invalid("localEvidence.time", "invalid_period");
  return { ok: true, value: { ...value, retentionAnchor: { startedAt: anchor.startedAt, basis: anchor.basis, reason: anchor.reason } } as unknown as LocalEvidenceRef };
}
export function validateEvidenceFetchRequest(value: unknown): ServiceValidation<EvidenceFetchRequest> {
  if (!isServiceRecord(value) || !hasEvidenceKeys(value, requestKeys) || value.schemaVersion !== 1) return invalid("request");
  if (!hasIdentity(value) || !isServiceId(value.requestId)) return invalid("request.identity", "invalid_id");
  if (!isObservationHash(value.expectedHash) || !mime(value.mimeType) || !positiveInteger(value.byteSize)) return invalid("request.metadata");
  if (!member(value.status, requestStates)) return invalid("request.status", "invalid_enum");
  if (!member(value.captureTimeTrust, captureTimeTrusts)) return invalid("request.captureTimeTrust", "invalid_enum");
  if (value.status === "ready" ? !isServiceId(value.assetId) : value.assetId !== null) return invalid("request.assetId");
  if (!isServiceInstant(value.capturedAt) || !isServiceInstant(value.requestedAt) || !isServiceInstant(value.expiresAt))
    return invalid("request.time", "invalid_time");
  if ((value.captureTimeTrust === "verified" && value.requestedAt < value.capturedAt) || value.expiresAt <= value.requestedAt)
    return invalid("request.time", "invalid_period");
  const usage = validateEvidenceUsageRef({ purpose: value.purpose, targetRef: value.targetRef });
  if (!usage.ok) return usage;
  const scope = validateEvidenceRequesterScope(value.requesterScope);
  if (!scope.ok) return scope;
  if (scope.value.facilityId !== value.facilityId || scope.value.studentId !== value.studentId
    || (usage.value.purpose === "teacher_evidence") !== (scope.value.kind === "teacher"))
    return invalid("request.requesterScope", "scope_mismatch");
  return { ok: true, value: { ...value, purpose: usage.value.purpose, targetRef: usage.value.targetRef,
    requesterScope: scope.value } as unknown as EvidenceFetchRequest };
}
export function validateEvidenceAsset(value: unknown): ServiceValidation<EvidenceAsset> {
  if (!isServiceRecord(value) || !hasEvidenceKeys(value, assetKeys) || value.schemaVersion !== 1) return invalid("asset");
  if (!hasBinding(value) || !isServiceId(value.assetId)) return invalid("asset.binding");
  if (!mime(value.mimeType) || !positiveInteger(value.byteSize) || !version(value.serverRetentionPolicyVersion)) return invalid("asset.metadata");
  if (!member(value.storageStatus, storageStates)) return invalid("asset.storageStatus", "invalid_enum");
  if (!member(value.captureTimeTrust, captureTimeTrusts)) return invalid("asset.captureTimeTrust", "invalid_enum");
  if (!isServiceInstant(value.capturedAt) || !isServiceInstant(value.serverExpiresAt) || !nullableInstant(value.storedAt))
    return invalid("asset.time", "invalid_time");
  const persisted = ["available", "expired", "deleted"].includes(value.storageStatus);
  if (persisted ? value.storedAt === null : value.storedAt !== null) return invalid("asset.storedAt");
  if ((value.captureTimeTrust === "verified" && value.serverExpiresAt <= value.capturedAt) || (value.storedAt !== null
    && ((value.captureTimeTrust === "verified" && value.storedAt < value.capturedAt) || value.storedAt >= value.serverExpiresAt)))
    return invalid("asset.time", "invalid_period");
  if (!Array.isArray(value.usageRefs) || value.usageRefs.length === 0) return invalid("asset.usageRefs");
  const usageRefs: EvidenceUsageRef[] = [];
  const seen = new Set<string>();
  for (const [index, raw] of value.usageRefs.entries()) {
    const usage = validateEvidenceUsageRef(raw);
    if (!usage.ok) return invalid(`asset.usageRefs[${index}]`);
    const key = JSON.stringify(usage.value);
    if (seen.has(key)) return invalid(`asset.usageRefs[${index}]`, "duplicate_id");
    seen.add(key);
    usageRefs.push(usage.value);
  }
  return { ok: true, value: { ...value, usageRefs } as unknown as EvidenceAsset };
}
export function validateLocalCleanupRecord(value: unknown): ServiceValidation<LocalCleanupRecord> {
  if (!isServiceRecord(value) || !hasEvidenceKeys(value, cleanupKeys) || value.schemaVersion !== 1) return invalid("cleanup");
  if (!hasBinding(value) || !isServiceId(value.cleanupId) || !version(value.retentionPolicyVersion)) return invalid("cleanup.binding");
  if (!member(value.state, cleanupStates)) return invalid("cleanup.state", "invalid_enum");
  if (!isServiceInstant(value.requestedAt) || !nullableInstant(value.startedAt) || !nullableInstant(value.completedAt))
    return invalid("cleanup.time", "invalid_time");
  if ((value.startedAt !== null && value.startedAt < value.requestedAt)
    || (value.completedAt !== null && (value.startedAt === null || value.completedAt < value.startedAt)))
    return invalid("cleanup.time", "invalid_period");
  if ((value.state === "pending" && (value.startedAt !== null || value.completedAt !== null || value.lastError !== null))
    || (value.state === "running" && (value.startedAt === null || value.completedAt !== null || value.lastError !== null))
    || (value.state === "succeeded" && (value.startedAt === null || value.completedAt === null || value.lastError !== null))
    || (value.state === "failed" && (value.startedAt === null || value.completedAt === null || !member(value.lastError, cleanupErrors))))
    return invalid("cleanup.stateFields");
  return { ok: true, value: { ...value } as unknown as LocalCleanupRecord };
}


/** Data-only boundary for the two command/receipt interfaces; it is never an access capability. */
function evidenceCommandSnapshot(value: unknown, active = new Set<object>(), depth = 0): unknown {
  if (value === null || typeof value === "string" || typeof value === "boolean") return value;
  if (typeof value === "number") { if (!Number.isFinite(value)) throw new Error("invalid_evidence"); return value; }
  if (typeof value !== "object" || depth > 32 || active.has(value)) throw new Error("invalid_evidence");
  const prototype = Object.getPrototypeOf(value);
  if (Array.isArray(value) ? prototype !== Array.prototype : prototype !== Object.prototype && prototype !== null) throw new Error("invalid_evidence");
  active.add(value);
  try {
    const descriptors = Object.getOwnPropertyDescriptors(value), ownKeys = Reflect.ownKeys(value);
    if (Array.isArray(value)) {
      if (ownKeys.length !== value.length + 1) throw new Error("invalid_evidence");
      return Array.from({length:value.length}, (_, i) => {
        const item = descriptors[String(i)];
        if (!item || !item.enumerable || !("value" in item)) throw new Error("invalid_evidence");
        return evidenceCommandSnapshot(item.value, active, depth + 1);
      });
    }
    const copy: Record<string, unknown> = {};
    for (const key of ownKeys) {
      if (typeof key !== "string") throw new Error("invalid_evidence");
      const item = descriptors[key];
      if (!item || !item.enumerable || !("value" in item)) throw new Error("invalid_evidence");
      Object.defineProperty(copy,key,{value:evidenceCommandSnapshot(item.value,active,depth+1),enumerable:true,writable:true,configurable:true});
    }
    return copy;
  } finally { active.delete(value); }
}
export function validateEvidenceSelectionCommand(input: unknown): ServiceValidation<EvidenceSelectionCommand> {
  let value: unknown;
  try { value = evidenceCommandSnapshot(input); } catch { return invalid("selection"); }
  if (!isServiceRecord(value) || !hasEvidenceKeys(value, ["requestKey", "binding", "usage"])) return invalid("selection");
  if (!isServiceId(value.requestKey)) return invalid("selection.requestKey", "invalid_id");
  const binding = validateEvidenceBinding(value.binding); if (!binding.ok) return binding;
  const usage = validateEvidenceUsageRef(value.usage); if (!usage.ok) return usage;
  return {ok:true,value:{requestKey:value.requestKey,binding:binding.value,usage:usage.value}};
}
export function validateEvidenceStorageAck(input: unknown): ServiceValidation<EvidenceStorageAck> {
  let value: unknown;
  try { value = evidenceCommandSnapshot(input); } catch { return invalid("storageAck"); }
  if (!isServiceRecord(value) || !hasEvidenceKeys(value, ["requestId", "assetId", "contentHash", "storedAt", "serverExpiresAt"])) return invalid("storageAck");
  if (!isServiceId(value.requestId) || !isServiceId(value.assetId) || !isObservationHash(value.contentHash)) return invalid("storageAck.binding");
  if (!isServiceInstant(value.storedAt) || !isServiceInstant(value.serverExpiresAt)) return invalid("storageAck.time", "invalid_time");
  if (value.serverExpiresAt <= value.storedAt) return invalid("storageAck.time", "invalid_period");
  return {ok:true,value:{requestId:value.requestId,assetId:value.assetId,contentHash:value.contentHash,storedAt:value.storedAt,serverExpiresAt:value.serverExpiresAt}};
}
