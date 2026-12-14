import {
  isObservationHash, isServiceInstant, isServiceId, validateCaptureSubmission, validateEvidenceFetchRequest,
  validateLocalEvidenceRef,
  type EvidenceFetchRequest, type LocalEvidenceRef, type LocalEvidenceState, type LocalPhotoRelayOffer, type LocalPhotoRelayImage,
} from "@runners-high/contracts";
import { isCaptureOwner, isLocalPhotoRecord, isStoragePolicy, sameOwner } from "./policy.ts";
import type {
  CaptureOwner, CleanupPhotoResult, ExclusiveLease, FindLocalPhotoResult, LocalFolderRecord, LocalPhotoFailure,
  LocalPhotoRecord, LocalPhotoSelection, LocalPhotoStore, LocalPhotoStorePorts, PhotoFileHandle,
  ReadLocalPhotoResult, SaveLocalPhoto, SaveLocalPhotoResult,
} from "./types.ts";

const DAY = 86_400_000;
const BUDGET_LOCK = "rhv-photo-budget";
const photoLock = (id: string) => `rhv-photo:${id}`;
const clone = <T>(value: T): T => structuredClone(value);
class StoreFailure extends Error {
  constructor(readonly reason: LocalPhotoFailure) { super(reason); }
}
function fail(reason: LocalPhotoFailure): never { throw new StoreFailure(reason); }
function reasonOf(error: unknown, fallback: LocalPhotoFailure = "storage_error"): LocalPhotoFailure {
  if (error instanceof StoreFailure) return error.reason;
  const name = error instanceof Error ? error.name : "";
  if (name === "NotAllowedError" || name === "SecurityError") return "permission_required";
  if (name === "QuotaExceededError") return "storage_full";
  if (name === "NotFoundError") return "missing";
  if (name === "AbortError") return "cancelled";
  if (name === "NotSupportedError") return "unsupported";
  if (name === "TypeMismatchError") return "file_conflict";
  return fallback;
}
function exactKeys(value: unknown, keys: readonly string[]): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value)
    && Reflect.ownKeys(value).length === keys.length
    && keys.every((key) => {
      const descriptor = Object.getOwnPropertyDescriptor(value, key);
      return descriptor?.enumerable === true && "value" in descriptor;
    });
}
function plainFields(value: unknown): boolean {
  if (typeof value !== "object" || value === null || Array.isArray(value)) return false;
  return exactKeys(value, Object.keys(value));
}
function instant(ms: number): string {
  if (!Number.isSafeInteger(ms) || ms < 0 || ms > 8_640_000_000_000_000) fail("storage_error");
  return new Date(ms).toISOString();
}
async function hash(bytes: Uint8Array): Promise<string> {
  if (!globalThis.crypto?.subtle) fail("unsupported");
  const result = await crypto.subtle.digest("SHA-256", new Uint8Array(bytes).buffer);
  return Array.from(new Uint8Array(result), (byte) => byte.toString(16).padStart(2, "0")).join("");
}
function validImage(bytes: Uint8Array, mime: string): boolean {
  if (mime === "image/jpeg") return bytes.length >= 4 && bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255;
  if (mime === "image/png") return [137, 80, 78, 71, 13, 10, 26, 10].every((byte, i) => bytes[i] === byte);
  return mime === "image/webp" && bytes.length >= 12
    && new TextDecoder().decode(bytes.subarray(0, 4)) === "RIFF"
    && new TextDecoder().decode(bytes.subarray(8, 12)) === "WEBP";
}
function copyInput(input: SaveLocalPhoto): SaveLocalPhoto {
  if (!exactKeys(input, ["capture", "evidenceId", "captureTimeTrust", "bytes", "mimeType", "folderId", "policy"])
    || !isServiceId(input.evidenceId) || !isServiceId(input.folderId) || !plainFields(input.policy) || !isStoragePolicy(input.policy)
    || !(input.bytes instanceof Uint8Array) || input.bytes.byteLength === 0
    || !["verified", "unverified", "quarantined"].includes(input.captureTimeTrust)
    || !validImage(input.bytes, input.mimeType)) fail("invalid_input");
  if (!plainFields(input.capture) || !plainFields(input.capture.imageRef)) fail("invalid_input");
  const capture = validateCaptureSubmission(input.capture);
  if (!capture.ok || capture.value.sessionId === null || capture.value.imageRef === null
    || !plainFields(capture.value.imageRef) || capture.value.imageRef.evidenceId !== input.evidenceId) fail("invalid_input");
  // No await before copying mutable caller data.
  return { ...input, capture: clone(capture.value), bytes: new Uint8Array(input.bytes), policy: clone(input.policy) };
}
function samePolicy(left: LocalPhotoRecord["policy"], right: LocalPhotoRecord["policy"]): boolean {
  return left.version === right.version && left.retentionDays === right.retentionDays
    && left.maxLocalImageBytes === right.maxLocalImageBytes && left.minFreeBytes === right.minFreeBytes
    && left.maxTransferGraceMs === right.maxTransferGraceMs;
}
function inputMatches(row: LocalPhotoRecord, input: SaveLocalPhoto, digest: string): boolean {
  return sameOwner(row.ref, input.capture) && row.ref.captureId === input.capture.captureId
    && row.ref.evidenceId === input.evidenceId && row.sessionId === input.capture.sessionId
    && row.folderId === input.folderId && row.ref.contentHash === digest
    && row.ref.capturedAt === input.capture.capturedAt && row.ref.captureTimeTrust === input.captureTimeTrust
    && row.ref.byteSize === input.bytes.byteLength && row.ref.mimeType === input.mimeType
    && samePolicy(row.policy, input.policy);
}

/**
 * File System Access closes a temporary writable before replacing a file. We acknowledge only after
 * close + readback + index commit. Its APIs have no atomic exclusive-create/conditional-unlink:
 * same-origin Web Locks prevent our tabs racing, but cannot lock out an external desktop editor.
 * Existing mismatched files are never overwritten or removed; only opaque indexed names are used.
 */
export function createLocalPhotoStore(ports: LocalPhotoStorePorts): LocalPhotoStore {
  const currentTime = () => { const value = ports.clock.now(); instant(value); return value; };
  function owned(owner: CaptureOwner, signal?: AbortSignal): void {
    if (signal?.aborted) fail("cancelled");
    const active = ports.currentOwner();
    if (!isCaptureOwner(active) || !sameOwner(active, owner)) fail("unauthorized");
  }
  async function get(id: string): Promise<LocalPhotoRecord | null> {
    try {
      const row = await ports.index.get(id);
      if (row === null) return null;
      if (!isLocalPhotoRecord(row) || row.ref.evidenceId !== id) fail("index_error");
      return clone(row);
    } catch { return fail("index_error"); }
  }
  async function list(): Promise<readonly LocalPhotoRecord[]> {
    try {
      const rows = await ports.index.list();
      if (!Array.isArray(rows) || !rows.every(isLocalPhotoRecord)
        || new Set(rows.map((row) => row.ref.evidenceId)).size !== rows.length) fail("index_error");
      return clone(rows);
    } catch { return fail("index_error"); }
  }
  async function put(row: LocalPhotoRecord, expected: number | null, mode?: "rotate-quota-reservation"): Promise<LocalPhotoRecord> {
    if (!isLocalPhotoRecord(row)) fail("index_error");
    let saved: boolean;
    try { saved = await ports.index.put(clone(row), expected, mode); } catch { return fail("index_error"); }
    if (!saved) fail("index_conflict");
    return clone(row);
  }
  async function change(row: LocalPhotoRecord, state: LocalEvidenceState, failure: LocalPhotoFailure | null): Promise<LocalPhotoRecord> {
    const at = instant(currentTime());
    if (at < row.ref.lastConfirmedAt) fail("storage_error");
    return put({ ...row, revision: row.revision + 1, lastFailure: failure,
      storedAt: state === "stored" && row.storedAt === null ? at : row.storedAt,
      ref: { ...row.ref, localState: state, lastConfirmedAt: at } }, row.revision);
  }
  async function folder(id: string, owner: CaptureOwner): Promise<LocalFolderRecord> {
    let value: LocalFolderRecord | null;
    try { value = await ports.index.getFolder(id); } catch { return fail("index_error"); }
    if (value === null) fail("permission_required");
    if (value.folderId !== id || !isCaptureOwner(value.owner) || !sameOwner(value.owner, owner)
      || value.handle?.kind !== "directory" || typeof value.handle.queryPermission !== "function"
      || typeof value.handle.getFileHandle !== "function" || typeof value.handle.removeEntry !== "function") fail("index_error");
    return value;
  }
  async function permission(value: LocalFolderRecord): Promise<void> {
    if (await value.handle.queryPermission({ mode: "readwrite" }) !== "granted") fail("permission_required");
  }
  async function file(value: LocalFolderRecord, name: string): Promise<PhotoFileHandle | null> {
    try {
      const result = await value.handle.getFileHandle(name);
      if (result.kind !== "file") fail("file_conflict");
      return result;
    } catch (error) {
      if (error instanceof Error && error.name === "NotFoundError") return null;
      throw error;
    }
  }
  async function checkedBytes(handle: PhotoFileHandle, ref: LocalEvidenceRef, guard?: () => void): Promise<Uint8Array<ArrayBuffer>> {
    guard?.();
    const value = await handle.getFile();
    guard?.();
    if (value.size !== ref.byteSize || (value.type !== "" && value.type !== ref.mimeType)) fail("file_conflict");
    const bytes = new Uint8Array(await value.arrayBuffer());
    guard?.();
    if (bytes.byteLength !== ref.byteSize) fail("file_conflict");
    const digest = await hash(bytes);
    guard?.();
    if (digest !== ref.contentHash || !validImage(bytes, ref.mimeType)) fail("file_conflict");
    return bytes;
  }
  async function rememberFailure(row: LocalPhotoRecord, reason: LocalPhotoFailure): Promise<LocalPhotoRecord> {
    if (row.ref.localState === "deleted") return row;
    // Keep deletion intent for crash recovery, but persist failures discovered after that
    // intent. A detected file conflict must survive restart and matching-byte restoration.
    if (row.ref.localState === "deleting") return change(row, "deleting", reason);
    const state: LocalEvidenceState = reason === "permission_required" ? "permission_required"
      : reason === "missing" ? "missing" : reason === "expired" ? "expired" : "storage_error";
    return change(row, state, reason);
  }
  async function acquire(key: string, signal?: AbortSignal): Promise<ExclusiveLease> {
    if (signal?.aborted) fail("cancelled");
    const lease = await ports.locks.tryAcquire(key, signal);
    if (lease === null) fail("busy");
    if (signal?.aborted) { lease.release(); fail("cancelled"); }
    return lease;
  }

  async function cleanup(signal?: AbortSignal): Promise<readonly CleanupPhotoResult[]> {
    // Pin one owner for the whole scan: switching accounts cannot adopt the remaining rows.
    const active = ports.currentOwner();
    if (!isCaptureOwner(active)) fail("unauthorized");
    const owner = clone(active);
    const current = () => owned(owner, signal);
    current();
    const candidates = await list();
    current();
    const results: CleanupPhotoResult[] = [];
    for (const candidate of candidates) {
      if (signal?.aborted) break;
      if (candidate.ref.localState === "deleted" || currentTime() < Date.parse(candidate.ref.localExpiresAt)) continue;
      let lease: ExclusiveLease | null = null;
      let row: LocalPhotoRecord | null = null;
      const scoped = () => { current(); owned(candidate.ref, signal); if (row !== null) owned(row.ref, signal); };
      try {
        scoped();
        lease = await acquire(photoLock(candidate.ref.evidenceId), signal);
        scoped();
        row = await get(candidate.ref.evidenceId);
        scoped();
        if (row === null || row.ref.localState === "deleted" || currentTime() < Date.parse(row.ref.localExpiresAt)) continue;
        // A known filename collision or manual modification requires explicit recovery. Restoring
        // matching bytes later does not retroactively prove that this app created that entry.
        if (row.lastFailure === "file_conflict") fail("file_conflict");
        const directory = await folder(row.folderId, row.ref);
        scoped();
        await permission(directory);
        scoped();
        const handle = await file(directory, row.fileName);
        scoped();
        if (handle === null) {
          const deleted = row.ref.localState === "deleting";
          row = await change(row, deleted ? "deleted" : "missing", deleted ? null : "missing");
          scoped();
          results.push({ evidenceId: row.ref.evidenceId, status: deleted ? "deleted" : "missing", reason: deleted ? null : "missing" });
          continue;
        }
        await checkedBytes(handle, row.ref, scoped);
        scoped();
        row = await change(row, "deleting", null);
        scoped();
        // Check once more after persisting intent. No recursive remove and no caller path.
        await checkedBytes(handle, row.ref, scoped);
        scoped();
        // Native removal cannot be recalled once issued. Retain its lock until it settles;
        // a revoked scan leaves deleting intent for the next authorized recovery, not an ACK.
        await directory.handle.removeEntry(row.fileName);
        scoped();
        const remaining = await file(directory, row.fileName);
        scoped();
        if (remaining !== null) fail("file_conflict");
        row = await change(row, "deleted", null);
        scoped();
        results.push({ evidenceId: row.ref.evidenceId, status: "deleted", reason: null });
      } catch (error) {
        let reason = reasonOf(error);
        // A failed native operation may settle after logout. Recheck authority even on errors,
        // and never persist a failure to a different owner's row or after cancellation.
        try { scoped(); } catch (lost) { reason = reasonOf(lost); }
        if (row !== null && !["busy", "cancelled", "unauthorized"].includes(reason)) {
          try { scoped(); row = await rememberFailure(row, reason); scoped(); }
          catch (failure) { reason = ["unauthorized", "cancelled"].includes(reasonOf(failure)) ? reasonOf(failure) : "index_error"; }
        }
        results.push({ evidenceId: candidate.ref.evidenceId,
          status: ["busy", "cancelled", "unauthorized"].includes(reason) ? "skipped" : "failed", reason });
      } finally { lease?.release(); }
    }
    return results;
  }

  async function rotateQuotaReservation(directory: LocalFolderRecord, row: LocalPhotoRecord, signal?: AbortSignal): Promise<LocalPhotoRecord | null> {
    const current = () => owned(row.ref, signal);
    current();
    const { facilityId, studentId, deviceId, captureId, evidenceId, contentHash } = row.ref;
    // The same evidence identity gets one alternate reservation, even across reloads.
    const key = JSON.stringify(["quota-recovery-v1", facilityId, studentId, deviceId, captureId, evidenceId, contentHash]);
    const fileName = `rhv-${await hash(new TextEncoder().encode(key))}${row.fileName.slice(row.fileName.lastIndexOf("."))}`;
    current();
    if (fileName === row.fileName) return null;
    const latest = await folder(row.folderId, row.ref);
    current();
    if (latest.handle !== directory.handle && !await latest.handle.isSameEntry?.(directory.handle)) return null;
    current();
    await permission(latest);
    current();
    if (await file(latest, fileName) !== null) return null;
    current();
    const at = instant(currentTime());
    if (at < row.ref.lastConfirmedAt) return null;
    // Leave the old path untouched. It never became a verified original and a concurrent
    // editor may have written it during the failed attempt.
    return put({ ...row, fileName, revision: row.revision + 1, lastFailure: "storage_full",
      ref: { ...row.ref, localState: "storage_error", lastConfirmedAt: at } }, row.revision, "rotate-quota-reservation");
  }

  async function save(raw: SaveLocalPhoto, signal?: AbortSignal): Promise<SaveLocalPhotoResult> {
    let row: LocalPhotoRecord | null = null;
    let budgetLease: ExclusiveLease | null = null;
    let lease: ExclusiveLease | null = null;
    let writable: Awaited<ReturnType<PhotoFileHandle["createWritable"]>> | null = null;
    const abortWritable = async () => {
      const writer = writable;
      writable = null;
      if (writer !== null) await writer.abort();
    };
    let createdIndex = false;
    try {
      const input = copyInput(raw);
      owned(input.capture, signal);
      const digest = await hash(input.bytes);
      owned(input.capture, signal);
      if (digest !== input.capture.imageRef?.contentHash) fail("invalid_input");
      budgetLease = await acquire(BUDGET_LOCK, signal);
      owned(input.capture, signal);
      lease = await acquire(photoLock(input.evidenceId), signal);
      owned(input.capture, signal);
      const directory = await folder(input.folderId, input.capture);
      owned(input.capture, signal);
      row = await get(input.evidenceId);
      owned(input.capture, signal);
      if (row !== null && !inputMatches(row, input, digest)) { row = null; fail("index_conflict"); }
      if (row === null) {
        const now = instant(currentTime());
        const anchor = input.captureTimeTrust === "verified" ? input.capture.capturedAt : now;
        if (anchor > now) fail("invalid_input");
        const extension = input.mimeType === "image/jpeg" ? "jpg" : input.mimeType === "image/png" ? "png" : "webp";
        const fileName = `rhv-${await hash(new TextEncoder().encode(crypto.randomUUID()))}.${extension}`;
        owned(input.capture, signal);
        const ref: LocalEvidenceRef = {
          schemaVersion: 1, facilityId: input.capture.facilityId, studentId: input.capture.studentId,
          deviceId: input.capture.deviceId, captureId: input.capture.captureId, evidenceId: input.evidenceId,
          contentHash: digest, capturedAt: input.capture.capturedAt, captureTimeTrust: input.captureTimeTrust,
          retentionAnchor: input.captureTimeTrust === "verified"
            ? { startedAt: anchor, basis: "verified_capture", reason: "verified_capture_time" }
            : { startedAt: anchor, basis: "device_storage", reason: `${input.captureTimeTrust}_capture_time` },
          mimeType: input.mimeType, byteSize: input.bytes.byteLength, localState: "pending",
          localExpiresAt: instant(Date.parse(anchor) + input.policy.retentionDays * DAY),
          lastConfirmedAt: now, retentionPolicyVersion: input.policy.version,
        };
        if (!validateLocalEvidenceRef(ref).ok || input.capture.sessionId === null) fail("invalid_input");
        row = await put({ revision: 1, storedAt: null, sessionId: input.capture.sessionId, folderId: input.folderId,
          fileName, ref, policy: input.policy, lastFailure: null }, null);
        createdIndex = true;
        owned(input.capture, signal);
      }
      if (row.lastFailure === "file_conflict") fail("file_conflict");
      if (row.ref.localState === "deleted" || row.ref.localState === "deleting"
        || currentTime() >= Date.parse(row.ref.localExpiresAt)) fail("expired");
      await permission(directory);
      owned(input.capture, signal);
      const handle = await file(directory, row.fileName);
      owned(input.capture, signal);
      if (handle !== null) {
        if (createdIndex) fail("file_conflict");
        // Recovery after close but before the index commit, or an exact idempotent retry.
        await checkedBytes(handle, row.ref);
        owned(input.capture, signal);
      } else {
        // Never silently resurrect a stored/deleted/manually removed evidence file.
        if (row.storedAt !== null || row.ref.localState === "stored" || row.ref.localState === "missing") fail("missing");
        const records = await list();
        owned(input.capture, signal);
        let used = 0;
        for (const other of records) {
          if (other.ref.evidenceId === input.evidenceId || other.ref.localState === "deleted") continue;
          // Failed reservations without a file must not exhaust the image budget forever. Stat
          // managed entries; reserve their expected size conservatively if access is unavailable.
          let allocated = other.ref.byteSize;
          try {
            const otherDirectory = await folder(other.folderId, other.ref);
            await permission(otherDirectory);
            const otherHandle = await file(otherDirectory, other.fileName);
            allocated = otherHandle === null ? 0 : (await otherHandle.getFile()).size;
            if (!Number.isSafeInteger(allocated) || allocated < 0) fail("storage_error");
          } catch { allocated = other.ref.byteSize; /* Unknown allocation remains conservatively reserved. */ }
          used += allocated;
          owned(input.capture, signal);
        }
        if (!Number.isSafeInteger(used) || input.bytes.byteLength > input.policy.maxLocalImageBytes - used) fail("storage_full");
        const free = await ports.freeBytes(directory);
        owned(input.capture, signal);
        if (free !== null && (!Number.isSafeInteger(free) || free < 0)) fail("capacity_unknown");
        if (free === null && input.policy.minFreeBytes > 0) fail("capacity_unknown");
        if (free !== null && input.bytes.byteLength > free - input.policy.minFreeBytes) fail("storage_full");
        if (await file(directory, row.fileName) !== null) fail("file_conflict");
        owned(input.capture, signal);
        const created = await directory.handle.getFileHandle(row.fileName, { create: true });
        owned(input.capture, signal);
        if (created.kind !== "file" || (await created.getFile()).size !== 0) fail("file_conflict");
        owned(input.capture, signal);
        try {
          writable = await created.createWritable({ keepExistingData: false });
          owned(input.capture, signal);
          await writable.write(input.bytes);
        } catch (error) {
          if (reasonOf(error) === "storage_full") {
            try {
              // A rejected open has no stream. A failed write must abort its stream first.
              await abortWritable();
              const rotated = await rotateQuotaReservation(directory, row, signal);
              if (rotated) {
                row = rotated;
                owned(input.capture, signal);
                return { status: "failed", reason: "storage_full", ref: clone(row.ref) };
              }
            } catch { /* Preserve the previous path when a new reservation cannot be confirmed. */ }
          }
          throw error;
        }
        owned(input.capture, signal);
        await writable.close();
        writable = null;
        owned(input.capture, signal);
        await checkedBytes(created, row.ref);
        owned(input.capture, signal);
      }
      if (currentTime() >= Date.parse(row.ref.localExpiresAt)) fail("expired");
      row = await change(row, "stored", null);
      owned(input.capture, signal);
      return { status: "stored", ref: clone(row.ref) };
    } catch (error) {
      let reason = reasonOf(error);
      if (writable !== null) { try { await abortWritable(); } catch { /* Never expose raw OS paths. */ } }
      if (row !== null && !["index_conflict", "index_error", "unauthorized", "cancelled"].includes(reason)) {
        try {
          owned(row.ref, signal);
          row = await rememberFailure(row, reason);
          owned(row.ref, signal);
        } catch (failure) {
          const code = reasonOf(failure);
          reason = code === "cancelled" || code === "unauthorized" ? code : "index_error";
        }
      }
      return { status: "failed", reason, ref: row === null ? null : clone(row.ref) };
    } finally { lease?.release(); budgetLease?.release(); }
  }

  async function read(raw: EvidenceFetchRequest | LocalPhotoSelection,
    consume: (bytes: Uint8Array, signal: AbortSignal) => Promise<void>,
    signal?: AbortSignal, beforeRead?: (leaseSignal: AbortSignal) => Promise<boolean>): Promise<ReadLocalPhotoResult> {
    let request: EvidenceFetchRequest | LocalPhotoSelection;
    let authorize: () => Promise<boolean>;
    try {
      if (typeof consume !== "function") return { status: "failed", reason: "invalid_input" };
      if (exactKeys(raw, ["selectionId", "facilityId", "studentId", "deviceId", "captureId", "evidenceId", "expectedHash", "capturedAt", "mimeType", "byteSize", "requestedAt", "expiresAt"])) {
        const selected = raw as unknown as LocalPhotoSelection;
        if (![selected.selectionId, selected.facilityId, selected.studentId, selected.deviceId, selected.captureId, selected.evidenceId].every(isServiceId)
          || !isObservationHash(selected.expectedHash) || ![selected.capturedAt, selected.requestedAt, selected.expiresAt].every(isServiceInstant)
          || selected.capturedAt > selected.requestedAt || selected.requestedAt >= selected.expiresAt
          || !["image/jpeg", "image/png", "image/webp"].includes(selected.mimeType)
          || !Number.isSafeInteger(selected.byteSize) || selected.byteSize < 1 || selected.byteSize > 16_777_216)
          return { status: "failed", reason: "invalid_input" };
        const stable = clone(selected); request = stable;
        authorize = async () => ports.authorizeSelection ? ports.authorizeSelection(clone(stable)) : false;
      } else {
        const checked = validateEvidenceFetchRequest(raw);
        if (!checked.ok || !["requested", "waiting_device", "transferring"].includes(checked.value.status)) return { status: "failed", reason: "invalid_input" };
        const stable = clone(checked.value); request = stable;
        authorize = () => ports.authorizeRequest(clone(stable));
      }
    } catch { return { status: "failed", reason: "invalid_input" }; }
    const controller = new AbortController();
    let abortReason: LocalPhotoFailure = "cancelled";
    const held: { lease: ExclusiveLease | null } = { lease: null };
    let timer: ReturnType<typeof setTimeout> | null = null;
    let monitor: ReturnType<typeof setInterval> | null = null;
    const abort = (reason: LocalPhotoFailure) => { if (!controller.signal.aborted) { abortReason = reason; controller.abort(); } };
    const cancelled = () => abort("cancelled");
    signal?.addEventListener("abort", cancelled, { once: true });
    if (signal?.aborted) abort("cancelled");
    let start: number;
    try { start = currentTime(); } catch {
      signal?.removeEventListener("abort", cancelled);
      return { status: "failed", reason: "storage_error" };
    }
    let deadline = Date.parse(request.expiresAt);
    function check(): void {
      if (controller.signal.aborted) fail(abortReason);
      owned(request, controller.signal);
      const now = currentTime();
      if (now < start) fail("storage_error");
      if (now < Date.parse(request.requestedAt)) fail("invalid_input");
      if (now >= deadline) fail("request_expired");
    }
    const arm = (duration: number) => {
      if (timer !== null) clearTimeout(timer);
      if (duration <= 0) { abort("request_expired"); return; }
      // The maximum JS timer interval is platform mechanics, not an operating retention value.
      timer = setTimeout(() => {
        if (duration > 2_147_483_647) arm(duration - 2_147_483_647);
        else abort("request_expired");
      }, Math.min(duration, 2_147_483_647));
    };
    const aborted = new Promise<never>((_, reject) => {
      controller.signal.addEventListener("abort", () => reject(new StoreFailure(abortReason)), { once: true });
      if (controller.signal.aborted) reject(new StoreFailure(abortReason));
    });
    void aborted.catch(() => undefined);
    try {
      check();
      arm(deadline - start);
      const operation = (async () => {
        if (!await authorize()) fail("unauthorized");
        check();
        held.lease = await acquire(photoLock(request.evidenceId), controller.signal);
        if (controller.signal.aborted) { held.lease.release(); fail(abortReason); }
        check();
        const row = await get(request.evidenceId);
        check();
        if (row === null) fail("missing");
        if (!(sameOwner(request, row.ref) && request.captureId === row.ref.captureId && request.evidenceId === row.ref.evidenceId && request.expectedHash === row.ref.contentHash) || request.capturedAt !== row.ref.capturedAt
          || request.mimeType !== row.ref.mimeType || request.byteSize !== row.ref.byteSize) fail("index_conflict");
        // A server clock reassessment is not a byte identity change; the device anchor stays fixed.
        if (currentTime() >= Date.parse(row.ref.localExpiresAt) || ["expired", "deleted", "deleting"].includes(row.ref.localState)) fail("expired");
        if (row.ref.localState !== "stored") fail(row.lastFailure ?? "storage_error");
        const admittedAt = currentTime();
        const duration = Math.min(deadline - admittedAt,
          Date.parse(row.ref.localExpiresAt) + row.policy.maxTransferGraceMs - admittedAt);
        deadline = Math.min(deadline, admittedAt + duration);
        arm(duration);
        check();
        if (beforeRead && !await beforeRead(controller.signal)) fail("unauthorized");
        check();
        const directory = await folder(row.folderId, row.ref);
        check();
        await permission(directory);
        check();
        const handle = await file(directory, row.fileName);
        check();
        if (handle === null) { await change(row, "missing", "missing"); fail("missing"); }
        const bytes = await checkedBytes(handle, row.ref);
        check();
        if (!await authorize()) fail("unauthorized");
        check();
        // Caller must honor abort; already handed-out memory cannot be revoked. The lease is bounded
        // even if a buggy upload callback never settles. Poll owner/clock to interrupt revoked use.
        monitor = setInterval(() => { try { check(); } catch (error) { abort(reasonOf(error)); } }, Math.min(duration, 50));
        await consume(bytes, controller.signal);
        check();
        return { status: "consumed" } as const;
      })();
      return await Promise.race([operation, aborted]);
    } catch (error) {
      return { status: "failed", reason: reasonOf(error, "transfer_failed") };
    } finally {
      if (timer !== null) clearTimeout(timer);
      if (monitor !== null) clearInterval(monitor);
      signal?.removeEventListener("abort", cancelled);
      controller.abort();
      held.lease?.release();
    }
  }
  async function find(evidenceId: string, signal?: AbortSignal): Promise<FindLocalPhotoResult> {
    let lease: ExclusiveLease | undefined;
    try {
      if (!isServiceId(evidenceId)) fail("invalid_input");
      const owner = ports.currentOwner();
      if (!isCaptureOwner(owner)) fail("unauthorized");
      owned(owner, signal);
      lease = await acquire(photoLock(evidenceId), signal);
      const row = await get(evidenceId);
      owned(owner, signal);
      if (!row || !sameOwner(owner, row.ref)) fail("missing");
      const check = () => {
        owned(owner, signal);
        if (currentTime() >= Date.parse(row.ref.localExpiresAt)) fail("expired");
        if (row.ref.localState !== "stored") fail("missing");
      };
      check();
      const directory = await folder(row.folderId, owner);
      await permission(directory);
      check();
      const handle = await file(directory, row.fileName);
      if (!handle) fail("missing");
      await checkedBytes(handle, row.ref);
      await permission(directory);
      check();
      return { status: "found", fileName: row.fileName };
    } catch (error) {
      return { status: "failed", reason: reasonOf(error) };
    } finally {
      lease?.release();
    }
  }
  async function readRelay(offer: LocalPhotoRelayOffer,
    consume: (bytes: Uint8Array<ArrayBuffer>, image?: LocalPhotoRelayImage) => Promise<void>,
    signal: AbortSignal): Promise<ReadLocalPhotoResult> {
    let lease: ExclusiveLease | undefined;
    try {
      if (![offer.facilityId, offer.studentId, offer.deviceId].every(isServiceId)) fail("invalid_input");
      owned(offer, signal);
      let evidenceId: string | undefined;
      if ("window" in offer) {
        const { sessionId, start, end, at } = offer.window;
        if (!isServiceId(sessionId) || ![start, end, at].every(isServiceInstant) || at < start || at >= end)
          fail("invalid_input");
        const rows = await ports.index.range(offer, sessionId, start, end);
        owned(offer, signal);
        const stored = rows.filter(row => row.ref.mimeType === "image/jpeg" && row.ref.localState === "stored");
        const now = currentTime();
        const available = stored.filter(row => now < Math.min(Date.parse(row.ref.localExpiresAt),
          Date.parse(row.ref.capturedAt) + 7 * DAY));
        if (available.length === 0 && stored.length > 0) fail("expired");
        const requestAt = Date.parse(at);
        available.sort((a, b) => Math.abs(Date.parse(a.ref.capturedAt) - requestAt) - Math.abs(Date.parse(b.ref.capturedAt) - requestAt)
          || a.ref.capturedAt.localeCompare(b.ref.capturedAt) || a.ref.evidenceId.localeCompare(b.ref.evidenceId));
        evidenceId = available[0]?.ref.evidenceId;
      } else {
        if (!isServiceId(offer.captureId) || !isServiceInstant(offer.capturedAt)
          || (offer.evidenceId !== null && !isServiceId(offer.evidenceId))) fail("invalid_input");
        // Alerts map their capture ID locally. Existing reports bind both IDs and the original digest.
        evidenceId = offer.evidenceId ?? (await ports.index.getByCapture(offer, offer.captureId))?.ref.evidenceId;
        owned(offer, signal);
      }
      if (evidenceId === undefined) fail("missing");
      lease = await acquire(photoLock(evidenceId), signal);
      const row = await get(evidenceId);
      owned(offer, signal);
      if (row === null || !sameOwner(offer, row.ref) || row.ref.mimeType !== "image/jpeg") fail("missing");
      if ("window" in offer) {
        const { sessionId, start, end } = offer.window;
        if (row.sessionId !== sessionId || row.ref.capturedAt < start || row.ref.capturedAt >= end)
          fail("missing");
      } else if (row.ref.captureId !== offer.captureId || row.ref.capturedAt !== offer.capturedAt
        || (offer.expectedHash !== null && offer.expectedHash !== row.ref.contentHash)
        || (offer.byteSize !== null && offer.byteSize !== row.ref.byteSize)) fail("missing");
      const check = () => {
        owned(offer, signal);
        if (currentTime() >= Date.parse(row.ref.localExpiresAt)) fail("expired");
        if (row.ref.localState !== "stored") fail(row.lastFailure ?? "missing");
      };
      check();
      const directory = await folder(row.folderId, offer);
      await permission(directory);
      check();
      const handle = await file(directory, row.fileName);
      if (!handle) fail("missing");
      const bytes = await checkedBytes(handle, row.ref, check);
      await permission(directory);
      check();
      if ("window" in offer) await consume(bytes, { capturedAt: row.ref.capturedAt, contentHash: row.ref.contentHash });
      else await consume(bytes);
      check();
      return { status: "consumed" };
    } catch (error) {
      return { status: "failed", reason: reasonOf(error, "transfer_failed") };
    } finally {
      lease?.release();
    }
  }

  return { save, cleanup, find, read, readRelay };

}
