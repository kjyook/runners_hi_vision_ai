import { createHash, randomUUID } from "node:crypto";
import {
  authorizeServiceAccess, evidenceBindingsMatch, hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  validateEvidenceBinding, validateEvidenceUsageRef, validateLocalEvidenceRef, validateStoredCapture,
  type EvidenceBinding, type EvidenceFetchRequest, type EvidenceImageMimeType, type EvidenceRequesterScope,
  type EvidenceUsageRef, type LocalEvidenceRef,
  type EvidenceSelectionCommand, type EvidenceStorageAck,
  type StoredCapture,
} from "@runners-high/contracts";
import type { DeviceAuthorization, ObservationScope } from "../observations/intake.js";
import { EvidenceBlobError, type EvidenceBlobDescriptor, type EvidenceBlobStore } from "./file-store.js";
import { EvidenceTransactionAbort, type EvidenceRepository, type EvidenceTransaction, type StoredEvidenceAsset, type StoredEvidenceRequest } from "./repository.js";

export interface EvidencePolicy {
  readonly localRetentionPolicyVersion: string;
  readonly serverRetentionPolicyVersion: string;
  readonly serverRetentionMs: number;
  readonly requestTtlMs: number;
  readonly maxBytesPerFile: number;
  readonly allowedMimeTypes: readonly EvidenceImageMimeType[];
}
export interface EvidenceServicePorts {
  readonly clock: { now(): string };
  /** Verify the credential and reload the current directory/session on EVERY invocation. Never use request.body identities. */
  readonly access: { resolve(credential: unknown, checkedAt: string): Promise<unknown> };
  readonly devices: DeviceAuthorization;
  readonly captures: { get(captureId: string): Promise<unknown> };
  /** Must check this exact photo is selected in the actual report revision/episode, not just that the target exists. */
  readonly selections: { contains(binding: EvidenceBinding, usage: EvidenceUsageRef, checkedAt: string): Promise<boolean> };
  /** Server-only scheduler credential. No public HTTP route may mint it from a requesterScope DTO. */
  readonly jobs: { authorize(credential: unknown, jobId: string, command: EvidenceSelectionCommand, checkedAt: string): Promise<boolean> };
  readonly repository: EvidenceRepository;
  readonly blobs: EvidenceBlobStore;
  readonly policy: EvidencePolicy;
}
export type EvidenceFailure = {
  readonly status: "rejected" | "conflict" | "unavailable" | "retryable_error";
  readonly reason: string;
};
export type EvidenceResult<T> = { readonly status: "ok"; readonly value: T } | EvidenceFailure;
class EvidenceFault extends EvidenceTransactionAbort {
  constructor(readonly result: EvidenceFailure) { super(); }
}
const fail = (status: EvidenceFailure["status"], reason: string): never => { throw new EvidenceFault({ status, reason }); };
const ok = <T>(value: T): EvidenceResult<T> => ({ status: "ok", value });
function exact(value: unknown, keys: readonly string[]): value is Record<string, unknown> {
  return isServiceRecord(value) && hasServiceKeys(value, keys) && Reflect.ownKeys(value).length === keys.length;
}
function stable(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(stable).join(",")}]`;
  if (isServiceRecord(value)) return `{${Object.keys(value).sort().map((key) => `${JSON.stringify(key)}:${stable(value[key])}`).join(",")}}`;
  return JSON.stringify(value);
}
function frozen<T>(value: T): T {
  if (value !== null && typeof value === "object") { Object.values(value).forEach(frozen); Object.freeze(value); }
  return value;
}
const digest = (value: unknown): string => createHash("sha256").update(stable(value)).digest("hex");
function bindingOf(value: EvidenceBinding | EvidenceFetchRequest): EvidenceBinding {
  return { facilityId: value.facilityId, studentId: value.studentId, deviceId: value.deviceId, captureId: value.captureId,
    evidenceId: value.evidenceId, contentHash: "expectedHash" in value ? value.expectedHash : value.contentHash };
}
function scopeOf(value: ObservationScope): ObservationScope {
  return { facilityId: value.facilityId, studentId: value.studentId, deviceId: value.deviceId };
}
const sameScope = (left: ObservationScope, right: ObservationScope): boolean => stable(scopeOf(left)) === stable(scopeOf(right));
const usageOf = (request: EvidenceFetchRequest): EvidenceUsageRef => ({ purpose: request.purpose, targetRef: request.targetRef });
function scopeInput(input: unknown): ObservationScope {
  if (!exact(input, ["facilityId", "studentId", "deviceId"]) || !Object.values(input).every(isServiceId)) fail("rejected", "invalid_scope");
  return frozen(scopeOf(input as unknown as ObservationScope));
}
function commandInput(input: unknown): EvidenceSelectionCommand {
  if (!exact(input, ["requestKey", "binding", "usage"]) || !isServiceId(input.requestKey)) return fail("rejected", "invalid_command");
  const binding = validateEvidenceBinding(input.binding), usage = validateEvidenceUsageRef(input.usage);
  if (!binding.ok || !usage.ok) return fail("rejected", "invalid_command");
  return frozen({ requestKey: input.requestKey, binding: binding.value, usage: usage.value });
}
function deadline(now: string, duration: number): string {
  const result = new Date(Date.parse(now) + duration).toISOString();
  if (!isServiceInstant(result)) throw new Error("Invalid evidence deadline");
  return result;
}
function isAvailable(record: StoredEvidenceAsset, now: string): boolean {
  return record.asset.storageStatus === "available" && record.asset.storedAt !== null && record.asset.serverExpiresAt > now;
}
function ack(record: StoredEvidenceRequest, asset: StoredEvidenceAsset): EvidenceStorageAck {
  if (record.request.status !== "ready" || record.request.assetId !== asset.asset.assetId || asset.asset.storedAt === null
    || !evidenceBindingsMatch(record.request, asset.asset) || record.request.byteSize !== asset.asset.byteSize
    || record.request.mimeType !== asset.asset.mimeType || record.request.capturedAt !== asset.asset.capturedAt
    || record.request.captureTimeTrust !== asset.asset.captureTimeTrust)
    throw new Error("Invalid storage acknowledgement");
  return { requestId: record.request.requestId, assetId: asset.asset.assetId, contentHash: asset.asset.contentHash,
    storedAt: asset.asset.storedAt, serverExpiresAt: asset.asset.serverExpiresAt };
}

/** Selected-photo service. Does not upload originals during observation intake or modify published report facts. */
export class EvidenceService {
  private readonly policy: EvidencePolicy;
  constructor(private readonly ports: EvidenceServicePorts) {
    const policy = ports.policy;
    const version = (value: unknown): boolean => typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value);
    if (!exact(policy, ["localRetentionPolicyVersion", "serverRetentionPolicyVersion", "serverRetentionMs", "requestTtlMs", "maxBytesPerFile", "allowedMimeTypes"])
      || !version(policy.localRetentionPolicyVersion) || !version(policy.serverRetentionPolicyVersion)
      || ![policy.serverRetentionMs, policy.requestTtlMs, policy.maxBytesPerFile].every((v) => Number.isSafeInteger(v) && v > 0)
      || !Array.isArray(policy.allowedMimeTypes) || policy.allowedMimeTypes.length === 0
      || new Set(policy.allowedMimeTypes).size !== policy.allowedMimeTypes.length
      || policy.allowedMimeTypes.some((v) => !["image/jpeg", "image/png", "image/webp"].includes(v)))
      throw new Error("Explicit valid evidence policy required");
    this.policy = frozen(structuredClone(policy));
  }
  private now(): string {
    const now = this.ports.clock.now();
    if (!isServiceInstant(now)) throw new Error("Invalid evidence clock");
    return now;
  }
  private async run<T>(operation: () => Promise<T>): Promise<EvidenceResult<T>> {
    try { return ok(await operation()); }
    catch (error) {
      if (error instanceof EvidenceFault) return error.result;
      if (error instanceof EvidenceBlobError) return ["invalid_body", "size_mismatch", "hash_mismatch", "mime_mismatch"].includes(error.code)
        ? { status: "rejected", reason: `invalid_image_${error.code}` } : { status: "retryable_error", reason: "blob_unavailable" };
      return { status: "retryable_error", reason: "dependency_failure" };
    }
  }
  private async access(credential: unknown, scope: Pick<ObservationScope, "facilityId" | "studentId">,
    action: "observation.write" | "evidence.read", now: string): Promise<string> {
    const context = await this.ports.access.resolve(credential, now);
    const decision = authorizeServiceAccess(context, { action, facilityId: scope.facilityId, studentId: scope.studentId }, now);
    if (!decision.allowed) return fail("rejected", decision.reason);
    return decision.accountId;
  }
  private async device(credential: unknown, scope: ObservationScope, now: string): Promise<void> {
    const accountId = await this.access(credential, scope, "observation.write", now);
    const request = frozen({ ...scopeOf(scope), accountId, checkedAt: now });
    const answer = await this.ports.devices.authorize(request);
    if (!exact(answer, ["status", "binding"]) || answer.status !== "verified" || stable(answer.binding) !== stable(request))
      fail("rejected", "device_not_authorized");
  }
  private async capture(binding: EvidenceBinding): Promise<{ capturedAt: string; captureTimeTrust: StoredCapture["timeTrust"] }> {
    const checked = validateStoredCapture(await this.ports.captures.get(binding.captureId));
    if (!checked.ok) return fail("unavailable", "capture_unavailable");
    const capture = checked.value, source = capture.submission;
    if (capture.associationStatus !== "matched" || source.captureId !== binding.captureId || !sameScope(source, binding)
      || source.imageRef?.evidenceId !== binding.evidenceId || source.imageRef.contentHash !== binding.contentHash)
      return fail("conflict", "capture_binding_mismatch");
    return { capturedAt: source.capturedAt, captureTimeTrust: capture.timeTrust };
  }
  private async selected(binding: EvidenceBinding, usage: EvidenceUsageRef, now: string): Promise<void> {
    if (await this.ports.selections.contains(frozen(bindingOf(binding)), frozen(structuredClone(usage)), now) !== true)
      fail("rejected", "evidence_not_selected");
  }
  private findUsable(tx: EvidenceTransaction, binding: EvidenceBinding, now: string): StoredEvidenceAsset | undefined {
    return tx.listAssets(binding).filter((item) => evidenceBindingsMatch(item.asset, binding) && isAvailable(item, now))
      .sort((a, b) => a.asset.assetId.localeCompare(b.asset.assetId))[0];
  }
  private complete(tx: EvidenceTransaction, record: StoredEvidenceRequest, source: StoredEvidenceAsset): StoredEvidenceRequest {
    if (!evidenceBindingsMatch(record.request, source.asset) || record.request.byteSize !== source.asset.byteSize
      || record.request.mimeType !== source.asset.mimeType || record.request.capturedAt !== source.asset.capturedAt
      || record.request.captureTimeTrust !== source.asset.captureTimeTrust)
      return fail("conflict", "asset_metadata_conflict");
    const usage = usageOf(record.request);
    const usageRefs = source.asset.usageRefs.some((item) => stable(item) === stable(usage))
      ? source.asset.usageRefs : [...source.asset.usageRefs, usage];
    tx.putAsset({ ...source, asset: { ...source.asset, usageRefs } });
    const ready: StoredEvidenceRequest = { ...record, request: { ...record.request, status: "ready", assetId: source.asset.assetId } };
    tx.putRequest(ready);
    return ready;
  }
  private async verifiedBlob(record: StoredEvidenceAsset): Promise<Uint8Array> {
    const bytes = await this.ports.blobs.read(record.blob);
    if (bytes === null) return fail("unavailable", "asset_missing");
    return bytes;
  }

  registerLocal(input: unknown, credential: unknown): Promise<EvidenceResult<LocalEvidenceRef>> {
    return this.run(async () => {
      const checked = validateLocalEvidenceRef(input);
      if (!checked.ok) return fail("rejected", "invalid_local_reference");
      const record = frozen(checked.value), now = this.now();
      await this.device(credential, record, now);
      const capture = await this.capture(record);
      if (capture.capturedAt !== record.capturedAt || capture.captureTimeTrust !== record.captureTimeTrust
        || record.lastConfirmedAt > now || record.byteSize > this.policy.maxBytesPerFile
        || !this.policy.allowedMimeTypes.includes(record.mimeType)
        || record.retentionPolicyVersion !== this.policy.localRetentionPolicyVersion
        || record.localExpiresAt !== deadline(record.retentionAnchor.startedAt, 7 * 24 * 60 * 60 * 1000))
        return fail("rejected", "local_policy_mismatch");
      return this.ports.repository.transaction((tx) => {
        const prior = tx.getLocal(bindingOf(record));
        if (prior) {
          const immutable = (ref: LocalEvidenceRef) => ({ ...ref, localState: undefined, lastConfirmedAt: undefined });
          if (stable(immutable(prior)) !== stable(immutable(record))) return fail("conflict", "local_metadata_conflict");
          if (prior.lastConfirmedAt > record.lastConfirmedAt) return prior;
          if (prior.lastConfirmedAt === record.lastConfirmedAt && prior.localState !== record.localState)
            return fail("conflict", "local_state_conflict");
          if (["expired", "deleting", "deleted"].includes(prior.localState) && !["expired", "deleting", "deleted"].includes(record.localState))
            return fail("conflict", "local_state_regression");
        }
        tx.putLocal(record);
        return record;
      });
    });
  }

  createForTeacher(input: unknown, credential: unknown): Promise<EvidenceResult<EvidenceFetchRequest>> {
    return this.run(async () => {
      const command = commandInput(input);
      if (command.usage.purpose !== "teacher_evidence") return fail("rejected", "invalid_purpose");
      const authorize = async (now: string): Promise<EvidenceRequesterScope> => ({ kind: "teacher", facilityId: command.binding.facilityId,
        studentId: command.binding.studentId, accountId: await this.access(credential, command.binding, "evidence.read", now) });
      return this.create(command, authorize);
    });
  }
  /** Internal job entry point; authorization is performed again, not inferred from a jobId string. */
  createForJob(input: unknown, jobId: string, credential: unknown): Promise<EvidenceResult<EvidenceFetchRequest>> {
    return this.run(async () => {
      const command = commandInput(input);
      if (!isServiceId(jobId) || command.usage.purpose === "teacher_evidence") return fail("rejected", "invalid_job");
      const authorize = async (now: string): Promise<EvidenceRequesterScope> => {
        if (await this.ports.jobs.authorize(credential, jobId, command, now) !== true) return fail("rejected", "job_not_authorized");
        return { kind: "service_job", facilityId: command.binding.facilityId, studentId: command.binding.studentId, jobId };
      };
      return this.create(command, authorize);
    });
  }
  private async create(command: EvidenceSelectionCommand, authorize: (now: string) => Promise<EvidenceRequesterScope>): Promise<EvidenceFetchRequest> {
    let now = this.now();
    const requesterScope = await authorize(now);
    const { capturedAt, captureTimeTrust } = await this.capture(command.binding);
    await this.selected(command.binding, command.usage, now);
    const deduplicationKey = digest({ requesterScope, requestKey: command.requestKey });
    let record = await this.ports.repository.transaction((tx) => {
      now = this.now();
      const prior = tx.findRequest(deduplicationKey);
      if (prior) {
        if (!evidenceBindingsMatch(prior.request, command.binding) || stable(usageOf(prior.request)) !== stable(command.usage))
          return fail("conflict", "request_key_conflict");
        return prior;
      }
      const local = tx.getLocal(command.binding);
      if (!local) return fail("unavailable", "local_metadata_missing");
      if (local.capturedAt !== capturedAt || local.captureTimeTrust !== captureTimeTrust
        || local.byteSize > this.policy.maxBytesPerFile || !this.policy.allowedMimeTypes.includes(local.mimeType))
        return fail("rejected", "local_policy_mismatch");
      const request: EvidenceFetchRequest = { schemaVersion: 1, requestId: randomUUID(), ...command.binding,
        expectedHash: command.binding.contentHash, capturedAt, captureTimeTrust, mimeType: local.mimeType, byteSize: local.byteSize,
        ...command.usage, requesterScope, requestedAt: now, expiresAt: deadline(now, this.policy.requestTtlMs), status: "requested", assetId: null };
      // Wire request uses expectedHash only.
      delete (request as unknown as Record<string, unknown>).contentHash;
      const next: StoredEvidenceRequest = { request, deduplicationKey,
        serverExpiresAt: deadline(now, this.policy.serverRetentionMs), serverRetentionPolicyVersion: this.policy.serverRetentionPolicyVersion };
      tx.putRequest(next);
      return next;
    });
    const asset = await this.ports.repository.transaction((tx) => record.request.assetId !== null
      ? tx.getAsset(record.request.assetId) : this.findUsable(tx, command.binding, this.now()) ?? null);
    if (asset && isAvailable(asset, this.now())) {
      await this.verifiedBlob(asset);
      now = this.now();
      if (stable(await authorize(now)) !== stable(requesterScope)) return fail("rejected", "requester_changed");
      await this.selected(command.binding, command.usage, now);
      record = await this.ports.repository.transaction((tx) => {
        now = this.now();
        const current = tx.getRequest(record.request.requestId), fresh = tx.getAsset(asset.asset.assetId);
        if (!current || !fresh || !isAvailable(fresh, now)) return fail("unavailable", "asset_unavailable");
        if (current.request.status !== "ready" && (current.request.expiresAt <= now || current.serverExpiresAt <= now)) {
          const expired: StoredEvidenceRequest = { ...current, request: { ...current.request, status: "expired", assetId: null } };
          tx.putRequest(expired); return expired;
        }
        return this.complete(tx, current, fresh);
      });
      if (record.request.status === "ready" && asset.asset.serverExpiresAt <= this.now()) return fail("unavailable", "asset_unavailable");
    } else if (record.request.status === "ready") return fail("unavailable", "asset_unavailable");
    else if (record.request.expiresAt <= this.now() || record.serverExpiresAt <= this.now()) {
      record = await this.ports.repository.transaction((tx) => {
        const current = tx.getRequest(record.request.requestId);
        if (!current) return fail("unavailable", "request_unavailable");
        const expired: StoredEvidenceRequest = { ...current, request: { ...current.request, status: "expired", assetId: null } };
        tx.putRequest(expired); return expired;
      });
    }
    return record.request;
  }

  poll(input: unknown, credential: unknown): Promise<EvidenceResult<readonly EvidenceFetchRequest[]>> {
    return this.run(async () => {
      const scope = scopeInput(input), now = this.now();
      await this.device(credential, scope, now);
      const candidates = await this.ports.repository.transaction((tx) => tx.listRequests(scope));
      const result: { request: EvidenceFetchRequest; localExpiresAt: string; serverExpiresAt: string }[] = [];
      const scheduled = new Set<string>();
      for (const candidate of [...candidates].sort((a, b) => a.request.requestedAt.localeCompare(b.request.requestedAt)
        || a.request.requestId.localeCompare(b.request.requestId))) {
        if (["ready", "expired"].includes(candidate.request.status)) continue;
        const binding = bindingOf(candidate.request);
        const photoKey = digest(binding);
        if (scheduled.has(photoKey)) continue;
        await this.capture(binding);
        if (await this.ports.selections.contains(binding, usageOf(candidate.request), now) !== true) continue;
        const stored = await this.ports.repository.transaction((tx) => this.findUsable(tx, binding, this.now()));
        if (stored) {
          await this.verifiedBlob(stored);
          await this.device(credential, scope, this.now());
          await this.selected(binding, usageOf(candidate.request), this.now());
          await this.ports.repository.transaction((tx) => {
            const checkedAt = this.now(), request = tx.getRequest(candidate.request.requestId), asset = tx.getAsset(stored.asset.assetId);
            if (!request || !sameScope(request.request, scope) || !asset || !isAvailable(asset, checkedAt))
              return fail("unavailable", "asset_unavailable");
            if (request.request.status !== "ready" && (request.request.expiresAt <= checkedAt || request.serverExpiresAt <= checkedAt)) {
              tx.putRequest({ ...request, request: { ...request.request, status: "expired", assetId: null } }); return;
            }
            this.complete(tx, request, asset);
          });
          continue;
        }
        const current = await this.ports.repository.transaction((tx) => {
          const checkedAt = this.now();
          const record = tx.getRequest(candidate.request.requestId);
          if (!record || !sameScope(record.request, scope) || ["ready", "expired"].includes(record.request.status)) return null;
          const expired = record.request.expiresAt <= checkedAt || record.serverExpiresAt <= checkedAt;
          const local = tx.getLocal(binding);
          const available = local?.localState === "stored" && local.localExpiresAt > checkedAt;
          const next: StoredEvidenceRequest = { ...record, request: { ...record.request,
            status: expired ? "expired" : available ? "waiting_device" : "failed", assetId: null } };
          tx.putRequest(next);
          return expired || !available || !local ? null
            : { request: next.request, localExpiresAt: local.localExpiresAt, serverExpiresAt: next.serverExpiresAt };
        });
        if (current) { result.push(current); scheduled.add(photoKey); }
      }
      const responseAt = this.now();
      return result.filter((item) => item.request.expiresAt > responseAt && item.localExpiresAt > responseAt && item.serverExpiresAt > responseAt)
        .map((item) => item.request);
    });
  }

  upload(scopeValue: unknown, requestId: string, body: Uint8Array | AsyncIterable<Uint8Array>, credential: unknown): Promise<EvidenceResult<EvidenceStorageAck>> {
    return this.run(async () => {
      const scope = scopeInput(scopeValue);
      if (!isServiceId(requestId)) return fail("rejected", "invalid_request_id");
      let now = this.now();
      await this.device(credential, scope, now);
      const record = await this.ports.repository.transaction((tx) => tx.getRequest(requestId));
      if (!record || !sameScope(record.request, scope)) return fail("unavailable", "request_unavailable");
      const binding = bindingOf(record.request), usage = usageOf(record.request);
      await this.capture(binding); await this.selected(binding, usage, now);
      now = this.now();
      // Coalesce different report selections too: an available photo never needs a second body.
      const reusable = await this.ports.repository.transaction((tx) => record.request.assetId !== null
        ? tx.getAsset(record.request.assetId) : this.findUsable(tx, binding, this.now()) ?? null);
      if (reusable && isAvailable(reusable, this.now())) {
        const asset = reusable;
        await this.verifiedBlob(asset);
        now = this.now(); await this.device(credential, scope, now); await this.selected(binding, usage, now);
        const result = await this.ports.repository.transaction((tx) => {
          now = this.now();
          const current = tx.getRequest(requestId), fresh = tx.getAsset(asset.asset.assetId);
          if (!current || (current.request.status === "ready" && current.request.assetId !== asset.asset.assetId)
            || !sameScope(current.request, scope) || !evidenceBindingsMatch(current.request, binding)
            || !fresh || !isAvailable(fresh, now) || stable(fresh.blob) !== stable(asset.blob))
            return fail("unavailable", "asset_unavailable");
          if (current.request.status !== "ready" && (current.request.status === "expired" || current.request.expiresAt <= now || current.serverExpiresAt <= now))
            return fail("unavailable", "request_expired");
          return ack(this.complete(tx, current, fresh), fresh);
        });
        if (result.serverExpiresAt <= this.now()) return fail("unavailable", "asset_unavailable");
        return result;
      }
      if (record.request.status === "ready") return fail("unavailable", "asset_unavailable");
      now = this.now();
      if (record.request.status === "expired" || record.request.expiresAt <= now || record.serverExpiresAt <= now)
        return fail("unavailable", "request_expired");
      const local = await this.ports.repository.transaction((tx) => tx.getLocal(binding));
      now = this.now();
      if (record.request.expiresAt <= now || record.serverExpiresAt <= now) return fail("unavailable", "request_expired");
      if (!local || local.localState !== "stored" || local.localExpiresAt <= now) return fail("unavailable", "local_source_unavailable");
      const blob: EvidenceBlobDescriptor = { storageKey: digest(binding), contentHash: binding.contentHash,
        byteSize: record.request.byteSize, mimeType: record.request.mimeType };
      await this.ports.repository.transaction((tx) => {
        now = this.now();
        const current = tx.getRequest(requestId);
        if (!current) return fail("unavailable", "request_unavailable");
        if (current.request.status === "expired" || current.request.expiresAt <= now || current.serverExpiresAt <= now)
          return fail("unavailable", "request_expired");
        const freshLocal = tx.getLocal(binding);
        if (!freshLocal || freshLocal.localState !== "stored" || freshLocal.localExpiresAt <= now)
          return fail("unavailable", "local_source_unavailable");
        if (current.request.status !== "ready") tx.putRequest({ ...current, request: { ...current.request, status: "storing", assetId: null } });
      });
      now = this.now();
      if (record.request.expiresAt <= now || record.serverExpiresAt <= now) return fail("unavailable", "request_expired");
      if (local.localExpiresAt <= now) return fail("unavailable", "local_source_unavailable");
      try { await this.ports.blobs.put(blob, body); }
      catch (error) {
        await this.ports.repository.transaction((tx) => {
          const current = tx.getRequest(requestId);
          if (current && current.request.status !== "ready" && current.request.status !== "expired")
            tx.putRequest({ ...current, request: { ...current.request, status: "failed", assetId: null } });
        });
        throw error;
      }
      // File I/O occurs outside the DB transaction. Reload current permissions after it, before publication.
      now = this.now(); await this.device(credential, scope, now); await this.capture(binding); await this.selected(binding, usage, now);
      const result = await this.ports.repository.transaction((tx) => {
        now = this.now();
        const current = tx.getRequest(requestId);
        if (!current || !sameScope(current.request, scope)) return fail("unavailable", "request_unavailable");
        if (current.request.status !== "ready" && (current.request.status === "expired" || current.request.expiresAt <= now || current.serverExpiresAt <= now))
          return fail("unavailable", "request_expired");
        const existing = this.findUsable(tx, binding, now);
        const asset: StoredEvidenceAsset = existing ?? { blob, asset: { schemaVersion: 1, assetId: randomUUID(), ...binding,
          capturedAt: current.request.capturedAt, captureTimeTrust: current.request.captureTimeTrust,
          byteSize: blob.byteSize, mimeType: blob.mimeType, storedAt: now,
          serverExpiresAt: current.serverExpiresAt, serverRetentionPolicyVersion: current.serverRetentionPolicyVersion,
          storageStatus: "available", usageRefs: [usage] } };
        if (asset.blob.storageKey !== blob.storageKey || asset.asset.byteSize !== blob.byteSize || asset.asset.mimeType !== blob.mimeType)
          return fail("conflict", "asset_metadata_conflict");
        return ack(this.complete(tx, current, asset), asset);
      });
      if (result.serverExpiresAt <= this.now()) return fail("unavailable", "asset_unavailable");
      return result;
    });
  }

  read(input: unknown, assetId: string, credential: unknown): Promise<EvidenceResult<{
    readonly assetId: string; readonly mimeType: EvidenceImageMimeType; readonly byteSize: number;
    readonly serverExpiresAt: string; readonly body: Uint8Array;
  }>> {
    return this.run(async () => {
      if (!exact(input, ["binding", "usage"]) || !isServiceId(assetId)) return fail("rejected", "invalid_read");
      const command = commandInput({ requestKey: "read", binding: input.binding, usage: input.usage });
      let now = this.now();
      await this.access(credential, command.binding, "evidence.read", now);
      await this.selected(command.binding, command.usage, now);
      const record = await this.ports.repository.transaction((tx) => tx.getAsset(assetId));
      if (!record || !evidenceBindingsMatch(record.asset, command.binding) || !isAvailable(record, this.now())
        || !record.asset.usageRefs.some((usage) => stable(usage.targetRef) === stable(command.usage.targetRef)))
        return fail("unavailable", "asset_unavailable");
      const body = await this.verifiedBlob(record);
      now = this.now(); await this.access(credential, command.binding, "evidence.read", now); await this.selected(command.binding, command.usage, now);
      const fresh = await this.ports.repository.transaction((tx) => tx.getAsset(assetId));
      if (!fresh || !isAvailable(fresh, this.now()) || !evidenceBindingsMatch(fresh.asset, command.binding)) return fail("unavailable", "asset_unavailable");
      return { assetId, mimeType: fresh.asset.mimeType, byteSize: fresh.asset.byteSize, serverExpiresAt: fresh.asset.serverExpiresAt, body };
    });
  }
}
