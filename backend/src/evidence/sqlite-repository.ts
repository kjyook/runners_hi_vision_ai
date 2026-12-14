import {
  constants, closeSync, fstatSync, fsyncSync, lstatSync, mkdirSync, openSync, type Stats,
} from "node:fs";
import { dirname, isAbsolute, join, parse, relative, resolve, sep } from "node:path";
import { DatabaseSync } from "node:sqlite";
import {
  evidenceBindingsMatch, hasServiceKeys, isObservationHash, isServiceId, isServiceInstant, isServiceRecord,
  validateEvidenceAsset, validateEvidenceBinding, validateEvidenceFetchRequest, validateLocalEvidenceRef,
  type EvidenceBinding, type LocalEvidenceRef,
} from "@runners-high/contracts";
import type { ObservationScope } from "../observations/intake.js";
import {
  EvidenceTransactionAbort, type EvidenceRepository, type EvidenceTransaction,
  type StoredEvidenceAsset, type StoredEvidenceRequest,
} from "./repository.js";

export type EvidenceRepositoryErrorCode = "invalid_configuration" | "invalid_record" | "record_conflict"
  | "corrupt_record" | "unsupported_schema" | "transaction_closed" | "async_transaction"
  | "transaction_busy" | "repository_closed" | "storage_failure";
/** Contains no database path, SQL text, raw cause or persisted payload. */
export class EvidenceRepositoryError extends Error {
  constructor(readonly code: EvidenceRepositoryErrorCode) {
    super(`Evidence repository operation failed: ${code}`);
    this.name = "EvidenceRepositoryError";
  }
}

const APPLICATION_ID = 0x52484556; // RHEV, private application identifier.
const SCHEMA_VERSION = 1;
const DIRECTORY_FLAGS = constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW;
const READ_FLAGS = constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK;
const IDENTITY_COLUMNS = "facility_id, student_id, capture_id, device_id, evidence_id, content_hash";
const SCHEMA = [
  `CREATE TABLE evidence_local (
    evidence_id TEXT PRIMARY KEY, facility_id TEXT NOT NULL, student_id TEXT NOT NULL,
    capture_id TEXT NOT NULL, device_id TEXT NOT NULL, content_hash TEXT NOT NULL,
    record_json TEXT NOT NULL
  ) STRICT`,
  `CREATE TABLE evidence_requests (
    request_id TEXT PRIMARY KEY, deduplication_key TEXT NOT NULL UNIQUE,
    facility_id TEXT NOT NULL, student_id TEXT NOT NULL, device_id TEXT NOT NULL,
    record_json TEXT NOT NULL
  ) STRICT`,
  `CREATE TABLE evidence_assets (
    asset_id TEXT PRIMARY KEY, facility_id TEXT NOT NULL, student_id TEXT NOT NULL,
    capture_id TEXT NOT NULL, device_id TEXT NOT NULL, evidence_id TEXT NOT NULL,
    content_hash TEXT NOT NULL, record_json TEXT NOT NULL
  ) STRICT`,
  "CREATE INDEX evidence_requests_scope ON evidence_requests (facility_id, student_id, device_id)",
  `CREATE INDEX evidence_assets_binding ON evidence_assets (${IDENTITY_COLUMNS})`,
] as const;

function fail(code: EvidenceRepositoryErrorCode): never { throw new EvidenceRepositoryError(code); }
function sanitized(error: unknown): EvidenceRepositoryError | EvidenceTransactionAbort {
  return error instanceof EvidenceRepositoryError || error instanceof EvidenceTransactionAbort
    ? error : new EvidenceRepositoryError("storage_failure");
}
function hasCode(error: unknown, code: string): boolean {
  return isServiceRecord(error) && error.code === code;
}
function strictKeys(value: Record<string, unknown>, keys: readonly string[]): boolean {
  return hasServiceKeys(value, keys) && Reflect.ownKeys(value).length === keys.length;
}
function version(value: unknown): value is string {
  return typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value);
}
function deduplicationKey(value: unknown): value is string {
  return typeof value === "string" && value.trim().length > 0 && value.length <= 512
    && ![...value].some((character) => character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127);
}
function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical);
  if (isServiceRecord(value)) return Object.fromEntries(Object.keys(value).sort().map((key) => [key, canonical(value[key])]));
  return value;
}
function same(left: unknown, right: unknown): boolean { return JSON.stringify(canonical(left)) === JSON.stringify(canonical(right)); }
function checkBinding(value: unknown): EvidenceBinding {
  const parsed = validateEvidenceBinding(value);
  if (!parsed.ok) fail("invalid_record");
  return parsed.value;
}
function bindingOf(value: EvidenceBinding): EvidenceBinding {
  return { facilityId: value.facilityId, studentId: value.studentId, captureId: value.captureId,
    deviceId: value.deviceId, evidenceId: value.evidenceId, contentHash: value.contentHash };
}
function checkScope(value: unknown): ObservationScope {
  if (!isServiceRecord(value) || !strictKeys(value, ["facilityId", "studentId", "deviceId"])
    || !isServiceId(value.facilityId) || !isServiceId(value.studentId) || !isServiceId(value.deviceId)) fail("invalid_record");
  return { facilityId: value.facilityId, studentId: value.studentId, deviceId: value.deviceId };
}
function checkRequest(value: unknown, code: "invalid_record" | "corrupt_record"): StoredEvidenceRequest {
  if (!isServiceRecord(value) || !strictKeys(value, ["request", "deduplicationKey", "serverExpiresAt", "serverRetentionPolicyVersion"])) fail(code);
  const parsed = validateEvidenceFetchRequest(value.request);
  if (!parsed.ok || !deduplicationKey(value.deduplicationKey) || !isServiceInstant(value.serverExpiresAt)
    || !version(value.serverRetentionPolicyVersion)) fail(code);
  if (value.serverExpiresAt <= parsed.value.requestedAt) fail(code);
  return { request: parsed.value, deduplicationKey: value.deduplicationKey,
    serverExpiresAt: value.serverExpiresAt, serverRetentionPolicyVersion: value.serverRetentionPolicyVersion };
}
function checkAsset(value: unknown, code: "invalid_record" | "corrupt_record"): StoredEvidenceAsset {
  if (!isServiceRecord(value) || !strictKeys(value, ["asset", "blob"])) fail(code);
  const parsed = validateEvidenceAsset(value.asset);
  const blob = value.blob;
  if (!parsed.ok || !isServiceRecord(blob) || !strictKeys(blob, ["storageKey", "contentHash", "byteSize", "mimeType"])
    || !isObservationHash(blob.storageKey) || !isObservationHash(blob.contentHash)
    || blob.contentHash !== parsed.value.contentHash || blob.byteSize !== parsed.value.byteSize || blob.mimeType !== parsed.value.mimeType) fail(code);
  return { asset: parsed.value, blob: { storageKey: blob.storageKey, contentHash: blob.contentHash,
    byteSize: parsed.value.byteSize, mimeType: parsed.value.mimeType } };
}
function recordJson(row: Record<string, unknown>): unknown {
  if (typeof row.record_json !== "string") fail("corrupt_record");
  try { return JSON.parse(row.record_json) as unknown; } catch { return fail("corrupt_record"); }
}
function assertIndexedBinding(row: Record<string, unknown>, value: EvidenceBinding): void {
  if (row.facility_id !== value.facilityId || row.student_id !== value.studentId || row.capture_id !== value.captureId
    || row.device_id !== value.deviceId || row.evidence_id !== value.evidenceId || row.content_hash !== value.contentHash) fail("corrupt_record");
}
function localRow(row: Record<string, unknown>): LocalEvidenceRef {
  const parsed = validateLocalEvidenceRef(recordJson(row));
  if (!parsed.ok) fail("corrupt_record");
  assertIndexedBinding(row, parsed.value);
  return parsed.value;
}
function requestRow(row: Record<string, unknown>): StoredEvidenceRequest {
  const value = checkRequest(recordJson(row), "corrupt_record");
  if (row.request_id !== value.request.requestId || row.deduplication_key !== value.deduplicationKey
    || row.facility_id !== value.request.facilityId || row.student_id !== value.request.studentId || row.device_id !== value.request.deviceId) fail("corrupt_record");
  return value;
}
function assetRow(row: Record<string, unknown>): StoredEvidenceAsset {
  const value = checkAsset(recordJson(row), "corrupt_record");
  assertIndexedBinding(row, value.asset);
  if (row.asset_id !== value.asset.assetId) fail("corrupt_record");
  return value;
}
function except(value: object, keys: readonly string[]): unknown {
  return Object.fromEntries(Object.entries(value).filter(([key]) => !keys.includes(key)));
}
function immutableRequest(value: StoredEvidenceRequest): unknown {
  return { ...value, request: except(value.request, ["status", "assetId"]) };
}
function immutableAsset(value: StoredEvidenceAsset): unknown {
  return { ...value, asset: except(value.asset, ["storageStatus", "storedAt", "usageRefs"]) };
}
function immutableLocal(value: LocalEvidenceRef): unknown {
  return except(value, ["localState", "lastConfirmedAt"]);
}
function owned(stats: Stats): boolean { return typeof process.getuid !== "function" || stats.uid === process.getuid(); }
function privateDirectory(stats: Stats): boolean { return stats.isDirectory() && (stats.mode & 0o7777) === 0o700 && owned(stats); }
function privateFile(stats: Stats): boolean { return stats.isFile() && stats.nlink === 1 && (stats.mode & 0o7777) === 0o600 && owned(stats); }
function sameFile(left: Stats, right: Stats): boolean { return left.dev === right.dev && left.ino === right.ino; }
/** Parents must remain operator controlled; portable Node has no openat-based ancestor pinning. */
function assertAncestors(directory: string): void {
  const root = parse(directory).root;
  let current = root;
  for (const component of relative(root, directory).split(sep).filter(Boolean)) {
    current = join(current, component);
    const stats = lstatSync(current);
    if (!stats.isDirectory() || stats.isSymbolicLink()) fail("storage_failure");
  }
}
function syncDirectory(directory: string, identity?: Stats): void {
  const fd = openSync(directory, DIRECTORY_FLAGS);
  try {
    if (identity && !sameFile(identity, fstatSync(fd))) fail("storage_failure");
    fsyncSync(fd);
  } finally { closeSync(fd); }
}

/**
 * Local fixture/service adapter, not adoption of an operating database provider.
 * Uses a dedicated private directory, DELETE journals and FULL synchronization.
 * Synchronous bodies execute serially in one JS isolate; BEGIN IMMEDIATE also
 * serializes independent connections. No authorization is inferred from DTOs.
 */
export class SqliteEvidenceRepository implements EvidenceRepository {
  private readonly filename: string;
  private readonly directory: string;
  private readonly directoryIdentity: Stats;
  private readonly fileIdentity: Stats;
  private readonly database: DatabaseSync;
  private closed = false;
  private running = false;

  constructor(options: { filename: string; busyTimeoutMs?: number }) {
    const timeout = options?.busyTimeoutMs ?? 5000; // Lock wait only, never a retention/request deadline.
    if (!options || typeof options.filename !== "string" || !isAbsolute(options.filename)
      || options.filename.includes("\0") || !Number.isSafeInteger(timeout) || timeout < 0 || timeout > 60_000) fail("invalid_configuration");
    this.filename = resolve(options.filename);
    this.directory = dirname(this.filename);
    let database: DatabaseSync | undefined;
    try {
      assertAncestors(dirname(this.directory));
      try { mkdirSync(this.directory, { mode: 0o700 }); syncDirectory(dirname(this.directory)); }
      catch (error) { if (!hasCode(error, "EEXIST")) throw error; }
      assertAncestors(this.directory);
      this.directoryIdentity = lstatSync(this.directory);
      if (!privateDirectory(this.directoryIdentity)) fail("storage_failure");
      let created = false;
      let fd: number;
      try {
        fd = openSync(this.filename, constants.O_RDWR | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600);
        created = true;
      } catch (error) {
        if (!hasCode(error, "EEXIST")) throw error;
        fd = openSync(this.filename, READ_FLAGS);
      }
      try {
        this.fileIdentity = fstatSync(fd);
        if (!privateFile(this.fileIdentity)) fail("storage_failure");
        if (created) fsyncSync(fd);
      } finally { closeSync(fd); }
      this.assertFiles();
      // Inspect existing databases read-only before making any application/schema changes.
      if (!created) {
        const inspected = new DatabaseSync(this.filename, { readOnly: true, allowExtension: false, timeout });
        try { this.assertSchema(inspected, true); } finally { inspected.close(); }
      }
      database = new DatabaseSync(this.filename, { allowExtension: false, enableDoubleQuotedStringLiterals: false, timeout });
      database.exec("PRAGMA journal_mode=DELETE; PRAGMA synchronous=FULL; PRAGMA fullfsync=ON; PRAGMA trusted_schema=OFF;");
      database.exec("BEGIN IMMEDIATE");
      try {
        const versionRow = database.prepare("PRAGMA user_version").get();
        if (versionRow?.user_version === 0) {
          if (!created) this.assertSchema(database, true);
          for (const sql of SCHEMA) database.exec(sql);
          database.exec(`PRAGMA application_id=${APPLICATION_ID}; PRAGMA user_version=${SCHEMA_VERSION}`);
        }
        this.assertSchema(database, false);
        database.exec("COMMIT");
      } catch (error) { database.exec("ROLLBACK"); throw error; }
      syncDirectory(this.directory, this.directoryIdentity);
      this.database = database;
      this.assertFiles();
    } catch (error) {
      try { database?.close(); } catch { /* Preserve only the sanitized outer error. */ }
      throw sanitized(error);
    }
  }

  private assertSchema(database: DatabaseSync, allowVersionZero: boolean): void {
    const application = database.prepare("PRAGMA application_id").get()?.application_id;
    const versionValue = database.prepare("PRAGMA user_version").get()?.user_version;
    if (application !== APPLICATION_ID || (versionValue !== SCHEMA_VERSION && !(allowVersionZero && versionValue === 0))) fail("unsupported_schema");
    const definitions = database.prepare("SELECT sql FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%' ORDER BY name").all();
    const expected = versionValue === 0 ? [] : [...SCHEMA].sort();
    const actual = definitions.map((row) => row.sql).sort();
    if (!same(actual, expected)) fail("unsupported_schema");
  }

  private assertFiles(): void {
    assertAncestors(this.directory);
    const directory = lstatSync(this.directory);
    const file = lstatSync(this.filename);
    if (!privateDirectory(directory) || !sameFile(directory, this.directoryIdentity)
      || !privateFile(file) || !sameFile(file, this.fileIdentity)) fail("storage_failure");
    for (const suffix of ["-journal", "-wal", "-shm"]) {
      try { if (!privateFile(lstatSync(`${this.filename}${suffix}`))) fail("storage_failure"); }
      catch (error) { if (!hasCode(error, "ENOENT")) throw error; }
    }
  }

  private handle(assertActive: () => void): EvidenceTransaction {
    const database = this.database;
    const getRequest = (requestId: string): StoredEvidenceRequest | null => {
      assertActive();
      if (!isServiceId(requestId)) fail("invalid_record");
      const row = database.prepare("SELECT * FROM evidence_requests WHERE request_id=?").get(requestId);
      return row ? requestRow(row) : null;
    };
    const getAsset = (assetId: string): StoredEvidenceAsset | null => {
      assertActive();
      if (!isServiceId(assetId)) fail("invalid_record");
      const row = database.prepare("SELECT * FROM evidence_assets WHERE asset_id=?").get(assetId);
      return row ? assetRow(row) : null;
    };
    return {
      getLocal: (input) => {
        assertActive();
        const binding = checkBinding(input);
        const row = database.prepare("SELECT * FROM evidence_local WHERE evidence_id=?").get(binding.evidenceId);
        if (!row) return null;
        const local = localRow(row);
        return evidenceBindingsMatch(local, binding) ? local : null;
      },
      putLocal: (input) => {
        assertActive();
        const parsed = validateLocalEvidenceRef(input);
        if (!parsed.ok) fail("invalid_record");
        const value = parsed.value;
        const row = database.prepare("SELECT * FROM evidence_local WHERE evidence_id=?").get(value.evidenceId);
        if (row) {
          const old = localRow(row);
          if (!same(immutableLocal(old), immutableLocal(value)) || value.lastConfirmedAt < old.lastConfirmedAt) fail("record_conflict");
        }
        database.prepare(`INSERT INTO evidence_local (${IDENTITY_COLUMNS}, record_json) VALUES (?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT(evidence_id) DO UPDATE SET record_json=excluded.record_json`).run(value.facilityId, value.studentId,
          value.captureId, value.deviceId, value.evidenceId, value.contentHash, JSON.stringify(value));
      },
      getRequest,
      findRequest: (key) => {
        assertActive();
        if (!deduplicationKey(key)) fail("invalid_record");
        const row = database.prepare("SELECT * FROM evidence_requests WHERE deduplication_key=?").get(key);
        return row ? requestRow(row) : null;
      },
      listRequests: (input) => {
        assertActive();
        const scope = checkScope(input);
        return database.prepare("SELECT * FROM evidence_requests WHERE facility_id=? AND student_id=? AND device_id=? ORDER BY request_id")
          .all(scope.facilityId, scope.studentId, scope.deviceId).map(requestRow);
      },
      putRequest: (input) => {
        assertActive();
        const value = checkRequest(input, "invalid_record");
        const old = getRequest(value.request.requestId);
        if (old && (!same(immutableRequest(old), immutableRequest(value))
          || (old.request.assetId !== null && old.request.assetId !== value.request.assetId))) fail("record_conflict");
        const duplicate = database.prepare("SELECT * FROM evidence_requests WHERE deduplication_key=?").get(value.deduplicationKey);
        if (duplicate && requestRow(duplicate).request.requestId !== value.request.requestId) fail("record_conflict");
        if (value.request.status === "ready") {
          const asset = getAsset(value.request.assetId!);
          if (!asset || asset.asset.storageStatus !== "available" || !evidenceBindingsMatch(asset.asset, value.request)
            || asset.asset.byteSize !== value.request.byteSize || asset.asset.mimeType !== value.request.mimeType
            || asset.asset.capturedAt !== value.request.capturedAt || asset.asset.captureTimeTrust !== value.request.captureTimeTrust) fail("record_conflict");
        }
        database.prepare(`INSERT INTO evidence_requests (request_id, deduplication_key, facility_id, student_id, device_id, record_json)
          VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(request_id) DO UPDATE SET record_json=excluded.record_json`)
          .run(value.request.requestId, value.deduplicationKey, value.request.facilityId, value.request.studentId, value.request.deviceId, JSON.stringify(value));
      },
      getAsset,
      listAssets: (input) => {
        assertActive();
        const binding = checkBinding(input);
        return database.prepare(`SELECT * FROM evidence_assets WHERE facility_id=? AND student_id=? AND capture_id=?
          AND device_id=? AND evidence_id=? AND content_hash=? ORDER BY asset_id`).all(binding.facilityId, binding.studentId,
          binding.captureId, binding.deviceId, binding.evidenceId, binding.contentHash).map(assetRow);
      },
      putAsset: (input) => {
        assertActive();
        const value = checkAsset(input, "invalid_record");
        const old = getAsset(value.asset.assetId);
        if (old && (!same(immutableAsset(old), immutableAsset(value))
          || (old.asset.storedAt !== null && old.asset.storedAt !== value.asset.storedAt)
          || old.asset.usageRefs.some((usage) => !value.asset.usageRefs.some((next) => same(usage, next))))) fail("record_conflict");
        const binding = bindingOf(value.asset);
        database.prepare(`INSERT INTO evidence_assets (asset_id, ${IDENTITY_COLUMNS}, record_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
          ON CONFLICT(asset_id) DO UPDATE SET record_json=excluded.record_json`).run(value.asset.assetId, binding.facilityId,
          binding.studentId, binding.captureId, binding.deviceId, binding.evidenceId, binding.contentHash, JSON.stringify(value));
      },
    };
  }

  transaction<T>(operation: (transaction: EvidenceTransaction) => T): Promise<T> {
    let active = false;
    let began = false;
    let ownsTransaction = false;
    try {
      if (this.closed) fail("repository_closed");
      if (this.running) fail("transaction_busy");
      if (typeof operation !== "function") fail("invalid_record");
      this.assertFiles();
      this.database.exec("BEGIN IMMEDIATE");
      began = true;
      this.running = true;
      ownsTransaction = true;
      active = true;
      this.assertSchema(this.database, false);
      const handle = this.handle(() => { if (!active || this.closed) fail("transaction_closed"); });
      const result = operation(handle);
      if (result !== null && (typeof result === "object" || typeof result === "function") && "then" in result && typeof result.then === "function") {
        // Discard a wrongly supplied async body's eventual failure after invalidating its handle.
        void Promise.resolve(result).catch(() => undefined);
        fail("async_transaction");
      }
      active = false;
      this.database.exec("COMMIT");
      began = false;
      syncDirectory(this.directory, this.directoryIdentity);
      this.assertFiles();
      return Promise.resolve(result);
    } catch (error) {
      active = false;
      if (began) { try { this.database.exec("ROLLBACK"); } catch { /* Never expose SQLite failure details. */ } }
      return Promise.reject(sanitized(error));
    } finally {
      active = false;
      if (ownsTransaction) this.running = false;
    }
  }

  close(): void {
    if (this.closed) return;
    if (this.running) fail("transaction_busy");
    try { this.database.close(); this.closed = true; } catch (error) { throw sanitized(error); }
  }
}
