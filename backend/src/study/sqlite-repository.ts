import {
  constants, closeSync, fstatSync, fsyncSync, lstatSync, mkdirSync, openSync, type Stats,
} from "node:fs";
import { dirname, isAbsolute, join, parse, relative, resolve, sep } from "node:path";
import { DatabaseSync } from "node:sqlite";
import {
  hasServiceKeys, isServiceId, isServiceRecord, validateRecordedSessionEvent,
  validateStudyCommandReceipt, validateStudySessionCommand, validateStudySessionState,
  type RecordedSessionEvent, type StudySessionStateRecord, type StudyStudentScope,
} from "@runners-high/contracts";
import {
  StudySessionTransactionAbort, type StoredStudyCommand, type StudySessionRepository, type StudySessionTransaction,
} from "./repository.js";

export type StudyRepositoryErrorCode = "invalid_configuration" | "invalid_record" | "record_conflict"
  | "corrupt_record" | "unsupported_schema" | "transaction_closed" | "async_transaction"
  | "transaction_busy" | "repository_closed" | "storage_failure";
/** Deliberately excludes paths, SQL, credentials and persisted student data. */
export class StudyRepositoryError extends Error {
  constructor(readonly code: StudyRepositoryErrorCode) {
    super(`Study repository operation failed: ${code}`); this.name = "StudyRepositoryError";
  }
}
const APPLICATION_ID = 0x52485353;
const SCHEMA_VERSION = 1;
const SCHEMA = [
  `CREATE TABLE study_states (
    facility_id TEXT NOT NULL, student_id TEXT NOT NULL, revision INTEGER NOT NULL,
    session_id TEXT UNIQUE, record_json TEXT NOT NULL, PRIMARY KEY (facility_id, student_id)
  ) STRICT`,
  `CREATE TABLE study_events (
    event_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, sequence INTEGER NOT NULL,
    facility_id TEXT NOT NULL, student_id TEXT NOT NULL, record_json TEXT NOT NULL,
    UNIQUE (session_id, sequence)
  ) STRICT`,
  `CREATE TABLE study_commands (
    command_id TEXT PRIMARY KEY, facility_id TEXT NOT NULL, student_id TEXT NOT NULL,
    applied_revision INTEGER NOT NULL, event_id TEXT NOT NULL UNIQUE, record_json TEXT NOT NULL,
    UNIQUE (facility_id, student_id, applied_revision)
  ) STRICT`,
  "CREATE INDEX study_events_scope ON study_events (facility_id, student_id)",
] as const;
const DIRECTORY_FLAGS = constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW;
const READ_FLAGS = constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK;
function fail(code: StudyRepositoryErrorCode): never { throw new StudyRepositoryError(code); }
function sanitized(error: unknown): StudyRepositoryError | StudySessionTransactionAbort {
  return error instanceof StudyRepositoryError || error instanceof StudySessionTransactionAbort
    ? error : new StudyRepositoryError("storage_failure");
}
function canonical(x: unknown): unknown {
  if (Array.isArray(x)) return x.map(canonical);
  return isServiceRecord(x) ? Object.fromEntries(Object.keys(x).sort().map((k) => [k, canonical(x[k])])) : x;
}
function same(a: unknown, b: unknown): boolean { return JSON.stringify(canonical(a)) === JSON.stringify(canonical(b)); }
function keys(x: unknown, names: readonly string[]): x is Record<string, unknown> {
  return isServiceRecord(x) && hasServiceKeys(x, names) && Reflect.ownKeys(x).length === names.length;
}
function scope(x: unknown): StudyStudentScope {
  if (!keys(x, ["facilityId", "studentId"]) || !isServiceId(x.facilityId) || !isServiceId(x.studentId)) fail("invalid_record");
  return { facilityId: x.facilityId, studentId: x.studentId };
}
function scopeOf(x: StudyStudentScope): StudyStudentScope { return { facilityId: x.facilityId, studentId: x.studentId }; }
function scopeKey(x: StudyStudentScope): string { return JSON.stringify([x.facilityId, x.studentId]); }
function parsed(row: Record<string, unknown>): unknown {
  if (typeof row.record_json !== "string") fail("corrupt_record");
  try { return JSON.parse(row.record_json) as unknown; } catch { return fail("corrupt_record"); }
}
function checkedCommand(x: unknown, code: "invalid_record" | "corrupt_record"): StoredStudyCommand {
  if (!keys(x, ["accountId", "command", "receipt"]) || !isServiceId(x.accountId)) fail(code);
  const command = validateStudySessionCommand(x.command), receipt = validateStudyCommandReceipt(x.receipt);
  if (!command.ok || !receipt.ok || command.value.commandId !== receipt.value.commandId
    || command.value.expectedRevision + 1 !== receipt.value.appliedRevision
    || (command.value.kind !== "start" && command.value.sessionId !== receipt.value.sessionId)) fail(code);
  return { accountId: x.accountId, command: command.value, receipt: receipt.value };
}
function stateRow(row: Record<string, unknown>): StudySessionStateRecord {
  const value = validateStudySessionState(parsed(row));
  if (!value.ok || row.facility_id !== value.value.facilityId || row.student_id !== value.value.studentId
    || row.revision !== value.value.revision || row.session_id !== (value.value.session?.sessionId ?? null)) fail("corrupt_record");
  return value.value;
}
function eventRow(row: Record<string, unknown>): RecordedSessionEvent {
  const value = validateRecordedSessionEvent(parsed(row));
  if (!value.ok || row.event_id !== value.value.eventId || row.session_id !== value.value.sessionId
    || row.sequence !== value.value.sequence || row.facility_id !== value.value.facilityId || row.student_id !== value.value.studentId) fail("corrupt_record");
  return value.value;
}
function commandRow(row: Record<string, unknown>): StoredStudyCommand {
  const value = checkedCommand(parsed(row), "corrupt_record");
  if (row.command_id !== value.command.commandId || row.facility_id !== value.command.facilityId
    || row.student_id !== value.command.studentId || row.applied_revision !== value.receipt.appliedRevision
    || row.event_id !== value.receipt.eventId) fail("corrupt_record");
  return value;
}
/** Reconstruct the exact next state from a persisted command/event pair, never from client state. */
function transition(previous: StudySessionStateRecord | null, stored: StoredStudyCommand, event: RecordedSessionEvent,
  code: "record_conflict" | "corrupt_record"): StudySessionStateRecord {
  const c = stored.command, r = stored.receipt, old = previous?.session ?? null;
  if (c.expectedRevision !== (previous?.revision ?? 0) || (previous && !same(scopeOf(previous), scopeOf(c)))
    || event.eventId !== r.eventId || event.sessionId !== r.sessionId || !same(scopeOf(event), scopeOf(c))
    || event.kind !== c.kind || event.eventRevision !== 1 || event.timeTrust !== "verified"
    || event.occurredAt !== event.receivedAt || event.clockUncertaintyMs !== 0
    || (old && event.occurredAt < old.updatedAt)) fail(code);
  if (c.kind === "start") {
    if ((old && old.state !== "ended") || event.sequence !== 1 || event.deviceId !== c.deviceId) fail(code);
    return { schemaVersion: 1, ...scopeOf(c), revision: r.appliedRevision, session: {
      sessionId: r.sessionId, deviceId: c.deviceId, writerInstanceId: c.clientInstanceId,
      state: "active", lastSequence: 1, startedAt: event.occurredAt, updatedAt: event.occurredAt, endedAt: null,
    } };
  }
  if (!old || c.sessionId !== old.sessionId || event.deviceId !== old.deviceId || event.sequence !== old.lastSequence + 1
    || (c.kind !== "end" && (c.deviceId !== old.deviceId || c.clientInstanceId !== old.writerInstanceId))
    || !((c.kind === "pause" && old.state === "active") || (c.kind === "resume" && old.state === "paused")
      || (c.kind === "end" && (old.state === "active" || old.state === "paused")))) fail(code);
  return { schemaVersion: 1, ...scopeOf(c), revision: r.appliedRevision, session: { ...old,
    state: c.kind === "end" ? "ended" : c.kind === "pause" ? "paused" : "active", lastSequence: event.sequence,
    updatedAt: event.occurredAt, endedAt: c.kind === "end" ? event.occurredAt : null,
  } };
}
function hasCode(x: unknown, code: string): boolean { return isServiceRecord(x) && x.code === code; }
function owned(s: Stats): boolean { return typeof process.getuid !== "function" || s.uid === process.getuid(); }
function privateDirectory(s: Stats): boolean { return s.isDirectory() && (s.mode & 0o7777) === 0o700 && owned(s); }
function privateFile(s: Stats): boolean { return s.isFile() && s.nlink === 1 && (s.mode & 0o7777) === 0o600 && owned(s); }
function sameFile(a: Stats, b: Stats): boolean { return a.dev === b.dev && a.ino === b.ino; }
/** Ancestors must remain operator controlled: portable Node lacks openat-based directory pinning. */
function assertAncestors(directory: string): void {
  const root = parse(directory).root; let current = root;
  for (const part of relative(root, directory).split(sep).filter(Boolean)) {
    current = join(current, part); const stats = lstatSync(current);
    if (!stats.isDirectory() || stats.isSymbolicLink()) fail("storage_failure");
  }
}
function syncDirectory(directory: string, identity?: Stats): void {
  const fd = openSync(directory, DIRECTORY_FLAGS);
  try { if (identity && !sameFile(identity, fstatSync(fd))) fail("storage_failure"); fsyncSync(fd); }
  finally { closeSync(fd); }
}

/** Local private SQLite adapter; operating DB adoption and real identity/device authorization remain external. */
export class SqliteStudySessionRepository implements StudySessionRepository {
  private readonly filename: string;
  private readonly directory: string;
  private readonly directoryIdentity: Stats;
  private readonly fileIdentity: Stats;
  private readonly database: DatabaseSync;
  private closed = false;
  private running = false;

  constructor(options: { filename: string; busyTimeoutMs?: number }) {
    const timeout = options?.busyTimeoutMs ?? 5000;
    if (!options || typeof options.filename !== "string" || !isAbsolute(options.filename) || options.filename.includes("\0")
      || !Number.isSafeInteger(timeout) || timeout < 0 || timeout > 60_000) fail("invalid_configuration");
    this.filename = resolve(options.filename); this.directory = dirname(this.filename);
    let database: DatabaseSync | undefined;
    try {
      assertAncestors(dirname(this.directory));
      try { mkdirSync(this.directory, { mode: 0o700 }); syncDirectory(dirname(this.directory)); }
      catch (error) { if (!hasCode(error, "EEXIST")) throw error; }
      assertAncestors(this.directory); this.directoryIdentity = lstatSync(this.directory);
      if (!privateDirectory(this.directoryIdentity)) fail("storage_failure");
      let created = false, fd: number;
      try { fd = openSync(this.filename, constants.O_RDWR | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600); created = true; }
      catch (error) { if (!hasCode(error, "EEXIST")) throw error; fd = openSync(this.filename, READ_FLAGS); }
      try { this.fileIdentity = fstatSync(fd); if (!privateFile(this.fileIdentity)) fail("storage_failure"); if (created) fsyncSync(fd); }
      finally { closeSync(fd); }
      this.assertFiles();
      if (!created) {
        const inspected = new DatabaseSync(this.filename, { readOnly: true, allowExtension: false, timeout });
        try { this.assertSchema(inspected); } finally { inspected.close(); }
      }
      database = new DatabaseSync(this.filename, { allowExtension: false, enableDoubleQuotedStringLiterals: false, timeout });
      database.exec("PRAGMA journal_mode=DELETE; PRAGMA synchronous=FULL; PRAGMA fullfsync=ON; PRAGMA trusted_schema=OFF;");
      database.exec("BEGIN IMMEDIATE");
      try {
        if (created) {
          for (const sql of SCHEMA) database.exec(sql);
          database.exec(`PRAGMA application_id=${APPLICATION_ID}; PRAGMA user_version=${SCHEMA_VERSION}`);
        }
        this.assertSchema(database); database.exec("COMMIT");
      } catch (error) { database.exec("ROLLBACK"); throw error; }
      syncDirectory(this.directory, this.directoryIdentity); this.database = database; this.assertFiles();
    } catch (error) { try { database?.close(); } catch { /* Preserve sanitized error only. */ } throw sanitized(error); }
  }
  private assertSchema(db: DatabaseSync): void {
    if (db.prepare("PRAGMA application_id").get()?.application_id !== APPLICATION_ID
      || db.prepare("PRAGMA user_version").get()?.user_version !== SCHEMA_VERSION) fail("unsupported_schema");
    const actual = db.prepare("SELECT sql FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%'").all().map((r) => r.sql).sort();
    if (!same(actual, [...SCHEMA].sort())) fail("unsupported_schema");
  }
  private assertFiles(): void {
    assertAncestors(this.directory);
    const d = lstatSync(this.directory), f = lstatSync(this.filename);
    if (!privateDirectory(d) || !sameFile(d, this.directoryIdentity) || !privateFile(f) || !sameFile(f, this.fileIdentity)) fail("storage_failure");
    for (const suffix of ["-journal", "-wal", "-shm"]) {
      try { if (!privateFile(lstatSync(`${this.filename}${suffix}`))) fail("storage_failure"); }
      catch (error) { if (!hasCode(error, "ENOENT")) throw error; }
    }
  }
  private rawState(s: StudyStudentScope): StudySessionStateRecord | null {
    const row = this.database.prepare("SELECT * FROM study_states WHERE facility_id=? AND student_id=?").get(s.facilityId, s.studentId);
    return row ? stateRow(row) : null;
  }
  /** Verify the whole student's immutable command/event chain, including ended sessions. */
  private assertHistory(s: StudyStudentScope, code: "record_conflict" | "corrupt_record"): void {
    const rows = this.database.prepare("SELECT * FROM study_commands WHERE facility_id=? AND student_id=? ORDER BY applied_revision")
      .all(s.facilityId, s.studentId).map(commandRow);
    const events = this.database.prepare("SELECT * FROM study_events WHERE facility_id=? AND student_id=?")
      .all(s.facilityId, s.studentId).map(eventRow);
    if (rows.length !== events.length) fail(code);
    const byId = new Map(events.map((e) => [e.eventId, e]));
    const started = new Set<string>(); let expected: StudySessionStateRecord | null = null;
    for (const row of rows) {
      const event = byId.get(row.receipt.eventId); if (!event) fail(code);
      if (event.kind === "start") { if (started.has(event.sessionId)) fail(code); started.add(event.sessionId); }
      expected = transition(expected, row, event, code);
    }
    if (!same(expected, this.rawState(s))) fail(code);
  }
  private handle(assertActive: () => void, touched: Map<string, StudyStudentScope>): StudySessionTransaction {
    const db = this.database;
    const note = (s: StudyStudentScope) => { touched.set(scopeKey(s), scopeOf(s)); };
    const getCommand = (id: string) => {
      assertActive(); if (!isServiceId(id)) fail("invalid_record");
      const row = db.prepare("SELECT * FROM study_commands WHERE command_id=?").get(id);
      if (!row) return null;
      const value = commandRow(row); this.assertHistory(scopeOf(value.command), "corrupt_record"); return value;
    };
    return {
      getState: (input) => {
        assertActive(); const s = scope(input); this.assertHistory(s, "corrupt_record"); return this.rawState(s);
      },
      getCommand,
      listEvents: (id) => {
        assertActive(); if (!isServiceId(id)) fail("invalid_record");
        const events = db.prepare("SELECT * FROM study_events WHERE session_id=? ORDER BY sequence").all(id).map(eventRow);
        if (events[0]) this.assertHistory(scopeOf(events[0]), "corrupt_record");
        return events;
      },
      putState: (input) => {
        assertActive(); const checked = validateStudySessionState(input); if (!checked.ok) fail("invalid_record");
        const value = checked.value, s = scopeOf(value), old = this.rawState(s);
        if (same(old, value)) return;
        if (touched.has(scopeKey(s)) && old?.revision === value.revision) fail("record_conflict");
        if (value.revision !== (old?.revision ?? 0) + 1 || value.session === null) fail("record_conflict");
        db.prepare(`INSERT INTO study_states (facility_id, student_id, revision, session_id, record_json) VALUES (?, ?, ?, ?, ?)
          ON CONFLICT(facility_id, student_id) DO UPDATE SET revision=excluded.revision, session_id=excluded.session_id, record_json=excluded.record_json`)
          .run(value.facilityId, value.studentId, value.revision, value.session.sessionId, JSON.stringify(value));
        note(s);
      },
      appendEvent: (input) => {
        assertActive(); const checked = validateRecordedSessionEvent(input); if (!checked.ok) fail("invalid_record");
        const value = checked.value;
        const old = db.prepare("SELECT * FROM study_events WHERE event_id=?").get(value.eventId);
        if (old) { if (!same(eventRow(old), value)) fail("record_conflict"); return; }
        const sameSession = db.prepare("SELECT * FROM study_events WHERE session_id=? LIMIT 1").get(value.sessionId);
        if (sameSession && !same(scopeOf(eventRow(sameSession)), scopeOf(value))) fail("record_conflict");
        const position = db.prepare("SELECT event_id FROM study_events WHERE session_id=? AND sequence=?").get(value.sessionId, value.sequence);
        if (position) fail("record_conflict");
        db.prepare("INSERT INTO study_events (event_id, session_id, sequence, facility_id, student_id, record_json) VALUES (?, ?, ?, ?, ?, ?)")
          .run(value.eventId, value.sessionId, value.sequence, value.facilityId, value.studentId, JSON.stringify(value));
        note(value);
      },
      putCommand: (input) => {
        assertActive(); const value = checkedCommand(input, "invalid_record");
        const old = db.prepare("SELECT * FROM study_commands WHERE command_id=?").get(value.command.commandId);
        if (old) { if (!same(commandRow(old), value)) fail("record_conflict"); return; }
        const conflict = db.prepare("SELECT command_id FROM study_commands WHERE event_id=? OR (facility_id=? AND student_id=? AND applied_revision=?)")
          .get(value.receipt.eventId, value.command.facilityId, value.command.studentId, value.receipt.appliedRevision);
        if (conflict) fail("record_conflict");
        db.prepare("INSERT INTO study_commands (command_id, facility_id, student_id, applied_revision, event_id, record_json) VALUES (?, ?, ?, ?, ?, ?)")
          .run(value.command.commandId, value.command.facilityId, value.command.studentId, value.receipt.appliedRevision, value.receipt.eventId, JSON.stringify(value));
        note(value.command);
      },
    };
  }
  transaction<T>(operation: (tx: StudySessionTransaction) => T): Promise<T> {
    let active = false, began = false, owns = false;
    try {
      if (this.closed) fail("repository_closed"); if (this.running) fail("transaction_busy");
      if (typeof operation !== "function") fail("invalid_record");
      this.assertFiles(); this.database.exec("BEGIN IMMEDIATE"); began = true; this.running = true; owns = true; active = true;
      this.assertSchema(this.database); const touched = new Map<string, StudyStudentScope>();
      const result = operation(this.handle(() => { if (!active || this.closed) fail("transaction_closed"); }, touched));
      if (result !== null && (typeof result === "object" || typeof result === "function") && "then" in result && typeof result.then === "function") {
        void Promise.resolve(result).catch(() => undefined); fail("async_transaction");
      }
      for (const s of touched.values()) this.assertHistory(s, "record_conflict");
      active = false; this.database.exec("COMMIT"); began = false;
      syncDirectory(this.directory, this.directoryIdentity); this.assertFiles(); return Promise.resolve(result);
    } catch (error) {
      active = false;
      if (began) { try { this.database.exec("ROLLBACK"); } catch { /* Never expose SQLite internals. */ } }
      return Promise.reject(sanitized(error));
    } finally { active = false; if (owns) this.running = false; }
  }
  close(): void {
    if (this.closed) return; if (this.running) fail("transaction_busy");
    try { this.database.close(); this.closed = true; } catch (error) { throw sanitized(error); }
  }
}
