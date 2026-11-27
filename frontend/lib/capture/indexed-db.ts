import { isServiceId } from "@runners-high/contracts";
import { isCaptureOwner, isLocalPhotoRecord, sameOwner } from "./policy.ts";
import type { CaptureOwner, LocalFolderRecord, LocalPhotoIndex, LocalPhotoRecord, PhotoDirectoryHandle } from "./types.ts";

const VERSION = 1;
const PHOTOS = "photos";
const FOLDERS = "folders";
const FILE_INDEX = "folder_file";
const CAPTURE_INDEX = "capture_binding";
const fileKey = ["folderId", "fileName"];
const captureKey = ["ref.facilityId", "ref.studentId", "ref.deviceId", "ref.captureId"];

export type LocalPhotoIndexErrorCode = "invalid_input" | "index_unavailable" | "index_blocked"
  | "index_closed" | "index_corrupt" | "index_conflict" | "schema_mismatch";
/** Codes only: native errors can contain a database name or local filesystem details. */
export class LocalPhotoIndexError extends Error {
  readonly code: LocalPhotoIndexErrorCode;
  constructor(code: LocalPhotoIndexErrorCode) {
    super(code);
    this.name = "LocalPhotoIndexError";
    this.code = code;
  }
}
const failure = (code: LocalPhotoIndexErrorCode) => new LocalPhotoIndexError(code);

function errorCode(error: unknown): LocalPhotoIndexErrorCode {
  if (error instanceof LocalPhotoIndexError) return error.code;
  if (typeof error === "object" && error !== null && "name" in error) {
    if (error.name === "ConstraintError") return "index_conflict";
    if (error.name === "VersionError") return "schema_mismatch";
  }
  return "index_unavailable";
}
function validFolder(value: unknown): value is LocalFolderRecord {
  if (typeof value !== "object" || value === null || Array.isArray(value)
    || Reflect.ownKeys(value).length !== 3) return false;
  const v = value as Partial<LocalFolderRecord>;
  const h = v.handle;
  return isServiceId(v.folderId) && isCaptureOwner(v.owner)
    && typeof h === "object" && h !== null && h.kind === "directory"
    && typeof h.queryPermission === "function" && typeof h.requestPermission === "function"
    && typeof h.getFileHandle === "function" && typeof h.removeEntry === "function";
}
function copyFolder(value: LocalFolderRecord): LocalFolderRecord {
  return { folderId: value.folderId, owner: { ...value.owner }, handle: value.handle };
}
function immutableIdentity(record: LocalPhotoRecord, fileName = record.fileName): string {
  const { ref, policy } = record;
  return JSON.stringify([
    record.sessionId, record.folderId, fileName,
    ref.schemaVersion, ref.facilityId, ref.studentId, ref.deviceId, ref.captureId, ref.evidenceId,
    ref.contentHash, ref.capturedAt, ref.captureTimeTrust, ref.mimeType, ref.byteSize,
    ref.retentionAnchor.startedAt, ref.retentionAnchor.basis, ref.retentionAnchor.reason,
    ref.localExpiresAt, ref.retentionPolicyVersion,
    policy.version, policy.retentionDays, policy.maxLocalImageBytes, policy.minFreeBytes,
    policy.maxTransferGraceMs,
  ]);
}
function assertPhoto(value: unknown): asserts value is LocalPhotoRecord {
  if (!isLocalPhotoRecord(value)) throw failure("index_corrupt");
}
function sameStrings(actual: DOMStringList, expected: readonly string[]): boolean {
  return actual.length === expected.length && expected.every((name) => actual.contains(name));
}
function assertSchema(db: IDBDatabase): void {
  if (db.version !== VERSION || !sameStrings(db.objectStoreNames, [PHOTOS, FOLDERS]))
    throw failure("schema_mismatch");
  const tx = db.transaction([PHOTOS, FOLDERS], "readonly");
  const photos = tx.objectStore(PHOTOS), folders = tx.objectStore(FOLDERS);
  if (photos.keyPath !== "ref.evidenceId" || photos.autoIncrement
    || folders.keyPath !== "folderId" || folders.autoIncrement || folders.indexNames.length !== 0
    || !sameStrings(photos.indexNames, [FILE_INDEX, CAPTURE_INDEX])) throw failure("schema_mismatch");
  for (const [name, key] of [[FILE_INDEX, fileKey], [CAPTURE_INDEX, captureKey]] as const) {
    const index = photos.index(name);
    if (!index.unique || index.multiEntry || JSON.stringify(index.keyPath) !== JSON.stringify(key))
      throw failure("schema_mismatch");
  }
}

export interface OpenLocalPhotoIndexOptions {
  readonly name: string;
  readonly factory?: IDBFactory;
}

/** No OPFS/localStorage fallback: inability to persist handles and rows remains observable. */
export async function openLocalPhotoIndex(options: OpenLocalPhotoIndexOptions): Promise<LocalPhotoIndex & { close(): void }> {
  let factory: IDBFactory;
  try {
    if (typeof options !== "object" || options === null || !isServiceId(options.name)
      || Reflect.ownKeys(options).some((key) => key !== "name" && key !== "factory")) throw failure("invalid_input");
    factory = options.factory ?? globalThis.indexedDB;
    if (!factory || typeof factory.open !== "function") throw failure("index_unavailable");
  } catch (error) { throw failure(errorCode(error)); }
  const name = options.name;
  return new Promise((resolve, reject) => {
    let settled = false;
    let request: IDBOpenDBRequest;
    const rejectOnce = (code: LocalPhotoIndexErrorCode) => {
      if (!settled) { settled = true; reject(failure(code)); }
    };
    try { request = factory.open(name, VERSION); }
    catch (error) { rejectOnce(errorCode(error)); return; }
    request.onblocked = () => rejectOnce("index_blocked");
    request.onerror = () => rejectOnce(errorCode(request.error));
    request.onupgradeneeded = (event) => {
      try {
        // A blocked/rejected open must not later mutate a database when another tab closes.
        if (settled || event.oldVersion !== 0 || request.result.objectStoreNames.length !== 0) {
          request.transaction?.abort();
          request.result.close();
          rejectOnce("schema_mismatch");
          return;
        }
        const photos = request.result.createObjectStore(PHOTOS, { keyPath: "ref.evidenceId" });
        photos.createIndex(FILE_INDEX, fileKey, { unique: true });
        photos.createIndex(CAPTURE_INDEX, captureKey, { unique: true });
        request.result.createObjectStore(FOLDERS, { keyPath: "folderId" });
      } catch (error) {
        try { request.transaction?.abort(); } catch { /* Already aborted. */ }
        request.result.close();
        rejectOnce(errorCode(error));
      }
    };
    request.onsuccess = () => {
      const db = request.result;
      if (settled) { db.close(); return; }
      try { assertSchema(db); }
      catch (error) { db.close(); rejectOnce(errorCode(error)); return; }
      settled = true;
      resolve(createIndex(db));
    };
  });
}

function createIndex(db: IDBDatabase): LocalPhotoIndex & { close(): void } {
  let closed = false;
  const pending = new Set<IDBTransaction>();
  const close = () => {
    if (closed) return;
    closed = true;
    for (const tx of pending) {
      try { tx.abort(); } catch { /* A completed transaction cannot be aborted. */ }
    }
    db.close();
  };
  db.onversionchange = close;
  db.onclose = close;

  function transact<T>(stores: string[], mode: IDBTransactionMode,
    run: (tx: IDBTransaction, result: (value: T) => void, fail: (error: unknown) => void) => void): Promise<T> {
    return new Promise((resolve, reject) => {
      if (closed) { reject(failure("index_closed")); return; }
      let tx: IDBTransaction;
      try { tx = mode === "readwrite" ? db.transaction(stores, mode, { durability: "strict" }) : db.transaction(stores, mode); }
      catch (error) { reject(failure(errorCode(error))); return; }
      pending.add(tx);
      let value: T;
      let received = false;
      let problem: LocalPhotoIndexErrorCode | null = null;
      const fail = (error: unknown) => {
        problem = errorCode(error);
        try { tx.abort(); } catch {
          pending.delete(tx);
          reject(failure(problem));
        }
      };
      // A request error bubbles before transaction.error is necessarily assigned.
      // Do not prevent its default abort; classify the finalized error in onabort.
      tx.onabort = () => {
        pending.delete(tx);
        reject(failure(closed ? "index_closed" : problem ?? errorCode(tx.error)));
      };
      tx.oncomplete = () => {
        pending.delete(tx);
        if (closed || problem || !received) reject(failure(closed ? "index_closed" : problem ?? "index_corrupt"));
        else resolve(value);
      };
      try { run(tx, (v) => { value = v; received = true; }, fail); }
      catch (error) { fail(error); }
    });
  }

  async function getFolder(folderId: string): Promise<LocalFolderRecord | null> {
    if (!isServiceId(folderId)) throw failure("invalid_input");
    return transact([FOLDERS], "readonly", (tx, result, fail) => {
      const request = tx.objectStore(FOLDERS).get(folderId);
      request.onsuccess = () => {
        try {
          const raw: unknown = request.result;
          if (raw === undefined) { result(null); return; }
          if (!validFolder(raw) || raw.folderId !== folderId) throw failure("index_corrupt");
          result(copyFolder(raw));
        } catch (error) { fail(error); }
      };
    });
  }

  return {
    close,
    getFolder,
    async rememberFolder(input) {
      let folder: LocalFolderRecord;
      try {
        if (!validFolder(input)) throw failure("invalid_input");
        folder = copyFolder(input);
      } catch (error) { throw failure(errorCode(error)); }
      const existing = await transact<LocalFolderRecord | null>([FOLDERS], "readwrite", (tx, result, fail) => {
        const store = tx.objectStore(FOLDERS), request = store.get(folder.folderId);
        request.onsuccess = () => {
          try {
            const raw: unknown = request.result;
            if (raw !== undefined) {
              if (!validFolder(raw)) throw failure("index_corrupt");
              if (raw.folderId !== folder.folderId || !sameOwner(raw.owner, folder.owner)) throw failure("index_conflict");
              result(copyFolder(raw));
              return;
            }
            store.add(folder);
            result(null);
          } catch (error) { fail(error); }
        };
      });
      if (existing !== null) {
        // isSameEntry is asynchronous; never await it inside an IndexedDB transaction.
        // Rows are create-only, so checking outside the completed read cannot replace a handle.
        const handle = existing.handle as PhotoDirectoryHandle & {
          isSameEntry?: (other: PhotoDirectoryHandle) => Promise<boolean>;
        };
        let same: boolean;
        try { same = typeof handle.isSameEntry === "function" && await handle.isSameEntry(folder.handle); }
        catch { throw failure("index_conflict"); }
        if (closed) throw failure("index_closed");
        if (!same) throw failure("index_conflict");
      }
    },
    async get(evidenceId) {
      if (!isServiceId(evidenceId)) throw failure("invalid_input");
      return transact([PHOTOS], "readonly", (tx, result, fail) => {
        const request = tx.objectStore(PHOTOS).get(evidenceId);
        request.onsuccess = () => {
          try {
            const raw: unknown = request.result;
            if (raw === undefined) { result(null); return; }
            assertPhoto(raw);
            if (raw.ref.evidenceId !== evidenceId) throw failure("index_corrupt");
            result(structuredClone(raw));
          } catch (error) { fail(error); }
        };
      });
    },
    async getByCapture(owner: CaptureOwner, captureId: string) {
      const scope = { facilityId: owner.facilityId, studentId: owner.studentId, deviceId: owner.deviceId };
      if (!isCaptureOwner(scope) || !isServiceId(captureId)) throw failure("invalid_input");
      const key = [scope.facilityId, scope.studentId, scope.deviceId, captureId];
      return transact([PHOTOS], "readonly", (tx, result, fail) => {
        const request = tx.objectStore(PHOTOS).index(CAPTURE_INDEX).get(key);
        request.onsuccess = () => {
          try {
            const raw: unknown = request.result;
            if (raw === undefined) { result(null); return; }
            assertPhoto(raw);
            if (!sameOwner(scope, raw.ref) || raw.ref.captureId !== captureId) throw failure("index_corrupt");
            result(structuredClone(raw));
          } catch (error) { fail(error); }
        };
      });
    },
    async list() {
      return transact([PHOTOS], "readonly", (tx, result, fail) => {
        const request = tx.objectStore(PHOTOS).getAll();
        request.onsuccess = () => {
          try {
            const rows: unknown = request.result;
            if (!Array.isArray(rows)) throw failure("index_corrupt");
            rows.forEach(assertPhoto);
            result(structuredClone(rows as LocalPhotoRecord[]));
          } catch (error) { fail(error); }
        };
      });
    },
    async put(input, expectedRevision, mode) {
      const rotate = mode === "rotate-quota-reservation";
      let record: LocalPhotoRecord;
      try {
        if (!isLocalPhotoRecord(input) || !(expectedRevision === null
          || Number.isSafeInteger(expectedRevision) && expectedRevision >= 1)
          || input.revision !== (expectedRevision === null ? 1 : expectedRevision + 1)
          // A new row is the write-ahead record, never proof of an already completed file write.
          || expectedRevision === null && input.storedAt !== null
          || rotate && (expectedRevision === null || input.storedAt !== null
            || input.ref.localState !== "storage_error" || input.lastFailure !== "storage_full")) throw failure("invalid_input");
        record = structuredClone(input);
        if (!isLocalPhotoRecord(record)) throw failure("invalid_input");
      } catch (error) { throw failure(errorCode(error)); }
      return transact([PHOTOS, FOLDERS], "readwrite", (tx, result, fail) => {
        const folderRequest = tx.objectStore(FOLDERS).get(record.folderId);
        folderRequest.onsuccess = () => {
          try {
            const folder: unknown = folderRequest.result;
            if (folder === undefined) throw failure("index_conflict");
            if (!validFolder(folder)) throw failure("index_corrupt");
            if (folder.folderId !== record.folderId || !sameOwner(folder.owner, record.ref)) throw failure("index_conflict");
            const store = tx.objectStore(PHOTOS), request = store.get(record.ref.evidenceId);
            request.onsuccess = () => {
              try {
                const prior: unknown = request.result;
                if (prior === undefined) {
                  if (expectedRevision !== null) { result(false); return; }
                  store.add(record);
                } else {
                  assertPhoto(prior);
                  const sameIdentity = rotate
                    ? prior.fileName !== record.fileName && prior.storedAt === null && prior.lastFailure !== "file_conflict"
                      && ["pending", "storage_error", "permission_required"].includes(prior.ref.localState)
                      && immutableIdentity(prior, record.fileName) === immutableIdentity(record)
                    : immutableIdentity(prior) === immutableIdentity(record);
                  if (expectedRevision === null || prior.revision !== expectedRevision || !sameIdentity
                    // Save completion is recorded once. A later permission/storage error must
                    // retain this history so recovery cannot silently recreate a deleted original.
                    || (prior.storedAt !== null ? record.storedAt !== prior.storedAt
                      : record.storedAt !== null && record.ref.localState !== "stored")
                    || record.ref.lastConfirmedAt < prior.ref.lastConfirmedAt
                    || prior.ref.localState === "deleted" && record.ref.localState !== "deleted") {
                    result(false); return;
                  }
                  store.put(record);
                }
                result(true);
              } catch (error) { fail(error); }
            };
          } catch (error) { fail(error); }
        };
      });
    },
  };
}
