import assert from "node:assert/strict";
import {
  chmodSync, existsSync, linkSync, mkdirSync, mkdtempSync, realpathSync, rmSync, statSync, symlinkSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { DatabaseSync } from "node:sqlite";
import test from "node:test";
import { URL } from "node:url";
import { Worker } from "node:worker_threads";
import { StudySessionTransactionAbort } from "../dist/study/repository.js";
import { SqliteStudySessionRepository, StudyRepositoryError } from "../dist/study/sqlite-repository.js";

const scope = { facilityId: "facility-a", studentId: "student-a" };
function code(expected) {
  return (error) => error instanceof StudyRepositoryError && error.code === expected
    && !error.message.includes("/") && !error.cause;
}
function env(t) {
  const root = mkdtempSync(join(realpathSync(tmpdir()), "study-sqlite-"));
  const filename = join(root, "private", "study.sqlite"), repositories = [];
  const open = (options = {}) => {
    const repository = new SqliteStudySessionRepository({ filename, ...options }); repositories.push(repository); return repository;
  };
  t.after(() => { for (const r of repositories) r.close(); rmSync(root, { recursive: true, force: true }); });
  return { root, filename, open };
}
function bundle(previous = null, kind = "start", suffix = "1", overrides = {}) {
  const revision = (previous?.revision ?? 0) + 1;
  const at = new Date(Date.UTC(2026, 10, 3, 1, 0, revision)).toISOString();
  const query = { ...scope, deviceId: "device-a", clientInstanceId: "tab-a", ...overrides };
  const command = { schemaVersion: 1, ...query, commandId: `command-${suffix}`, kind,
    expectedRevision: revision - 1, sessionId: kind === "start" ? null : previous.session.sessionId };
  const session = kind === "start" ? {
    sessionId: `session-${suffix}`, deviceId: query.deviceId, writerInstanceId: query.clientInstanceId,
    state: "active", lastSequence: 1, startedAt: at, updatedAt: at, endedAt: null,
  } : { ...previous.session, state: kind === "end" ? "ended" : kind === "pause" ? "paused" : "active",
    lastSequence: previous.session.lastSequence + 1, updatedAt: at, endedAt: kind === "end" ? at : null };
  const state = { schemaVersion: 1, facilityId: query.facilityId, studentId: query.studentId, revision, session };
  const event = { schemaVersion: 1, ...scope, facilityId: query.facilityId, studentId: query.studentId,
    eventId: `event-${suffix}`, sessionId: session.sessionId, deviceId: session.deviceId,
    sequence: session.lastSequence, eventRevision: 1, kind, occurredAt: at, receivedAt: at,
    reason: { origin: "manual", code: "student_command" }, clockSyncId: "server-study-command",
    clockUncertaintyMs: 0, timeTrust: "verified" };
  const stored = { accountId: "account-a", command,
    receipt: { commandId: command.commandId, appliedRevision: revision, sessionId: session.sessionId, eventId: event.eventId } };
  return { state, event, stored };
}
function write(tx, b) { tx.putState(b.state); tx.appendEvent(b.event); tx.putCommand(b.stored); }
function edit(filename, body) { const db = new DatabaseSync(filename); try { return body(db); } finally { db.close(); } }

test("persist lifecycle atomically, reopen, and preserve immutable previous sessions and detached objects", async (t) => {
  const e = env(t); let repository = e.open();
  const b1 = bundle(), b2 = bundle(b1.state, "pause", "2"), b3 = bundle(b2.state, "resume", "3");
  const b4 = bundle(b3.state, "end", "4"), b5 = bundle(b4.state, "start", "5");
  for (const b of [b1, b2, b3, b4, b5]) await repository.transaction((tx) => write(tx, b));
  repository.close(); repository = e.open();
  await repository.transaction((tx) => {
    assert.deepEqual(tx.getState(scope), b5.state);
    assert.deepEqual(tx.listEvents("session-1"), [b1.event, b2.event, b3.event, b4.event]);
    assert.deepEqual(tx.listEvents("session-5"), [b5.event]);
    assert.deepEqual(tx.getCommand("command-1"), b1.stored);
    tx.getState(scope).session.state = "ended";
    tx.getCommand("command-1").command.studentId = "wrong";
    tx.listEvents("session-1")[0].reason.code = "wrong";
    assert.deepEqual(tx.getState(scope), b5.state); assert.deepEqual(tx.getCommand("command-1"), b1.stored);
    assert.deepEqual(tx.listEvents("session-1")[0], b1.event);
  });
  assert.equal(statSync(dirname(e.filename)).mode & 0o777, 0o700);
  assert.equal(statSync(e.filename).mode & 0o777, 0o600);
  assert.equal(existsSync(`${e.filename}-journal`), false); assert.equal(existsSync(`${e.filename}-wal`), false);
});

test("exact retries are harmless across reopen; conflicting immutable event or command rolls back", async (t) => {
  const r = env(t).open(), b = bundle(); await r.transaction((tx) => write(tx, b));
  await r.transaction((tx) => write(tx, b));
  await assert.rejects(r.transaction((tx) => tx.appendEvent({ ...b.event, reason: { origin: "manual", code: "changed" } })), code("record_conflict"));
  await assert.rejects(r.transaction((tx) => tx.putCommand({ ...b.stored, accountId: "other" })), code("record_conflict"));
  assert.deepEqual(await r.transaction((tx) => tx.listEvents("session-1")), [b.event]);
});

test("missing any state/event/receipt prevents durable partial command", async (t) => {
  const r = env(t).open(), b = bundle();
  for (const omitted of ["state", "event", "receipt"]) {
    await assert.rejects(r.transaction((tx) => {
      if (omitted !== "state") tx.putState(b.state);
      if (omitted !== "event") tx.appendEvent(b.event);
      if (omitted !== "receipt") tx.putCommand(b.stored);
    }), code("record_conflict"));
    assert.equal(await r.transaction((tx) => tx.getState(scope)), null);
    assert.equal(await r.transaction((tx) => tx.getCommand("command-1")), null);
    assert.deepEqual(await r.transaction((tx) => tx.listEvents("session-1")), []);
  }
  // The API does not require a particular write order, only an atomic complete set.
  await r.transaction((tx) => { tx.putCommand(b.stored); tx.appendEvent(b.event); tx.putState(b.state); });
  assert.deepEqual(await r.transaction((tx) => tx.getState(scope)), b.state);
});

test("callback failures and deliberate domain abort roll back without leaking raw causes", async (t) => {
  const r = env(t).open(), b = bundle();
  await assert.rejects(r.transaction((tx) => { write(tx, b); throw new Error("/private/student token SELECT"); }), code("storage_failure"));
  const failure = new StudySessionTransactionAbort();
  await assert.rejects(r.transaction((tx) => { write(tx, b); throw failure; }), (e) => e === failure);
  assert.equal(await r.transaction((tx) => tx.getState(scope)), null);
});

test("reject async callback and invalidate escaped handles on success and failure", async (t) => {
  const r = env(t).open(), b = bundle(); let handle;
  await assert.rejects(r.transaction(async (tx) => { handle = tx; write(tx, b); await Promise.resolve(); }), code("async_transaction"));
  assert.throws(() => handle.getState(scope), code("transaction_closed"));
  assert.equal(await r.transaction((tx) => tx.getState(scope)), null);
  await r.transaction((tx) => { handle = tx; });
  assert.throws(() => handle.putState(b.state), code("transaction_closed"));
  r.close(); await assert.rejects(r.transaction(() => null), code("repository_closed"));
});

test("reject stale revision, second live session, sequence gaps and reused session IDs", async (t) => {
  const r = env(t).open(), b1 = bundle(); await r.transaction((tx) => write(tx, b1));
  const stale = bundle(null, "start", "stale");
  await assert.rejects(r.transaction((tx) => write(tx, stale)), code("record_conflict"));
  const second = bundle(b1.state, "start", "second");
  await assert.rejects(r.transaction((tx) => write(tx, second)), code("record_conflict"));
  const gap = bundle(b1.state, "pause", "gap"); gap.state.session.lastSequence = 3; gap.state.revision = 3;
  await assert.rejects(r.transaction((tx) => write(tx, gap)), code("record_conflict"));
  const ended = bundle(b1.state, "end", "end"); await r.transaction((tx) => write(tx, ended));
  const reused = bundle(ended.state, "start", "new");
  reused.state.session.sessionId = "session-1"; reused.event.sessionId = "session-1"; reused.stored.receipt.sessionId = "session-1";
  await assert.rejects(r.transaction((tx) => write(tx, reused)), code("record_conflict"));
  assert.deepEqual(await r.transaction((tx) => tx.getState(scope)), ended.state);
});

test("reject mismatched scope, receipt and event state; protect session ownership", async (t) => {
  const r = env(t).open(); const b1 = bundle(); await r.transaction((tx) => write(tx, b1));
  for (const mutate of [
    (b) => { b.event.studentId = "other"; },
    (b) => { b.stored.receipt.eventId = "missing"; },
    (b) => { b.state.session.state = "active"; },
    (b) => { b.event.deviceId = "other"; },
    (b) => { b.state.session.writerInstanceId = "tab-other"; },
    (b) => { b.event.occurredAt = b.event.receivedAt = "2026-11-03T00:00:00.000Z"; },
  ]) {
    const next = bundle(b1.state, "pause", "bad"); mutate(next);
    await assert.rejects(r.transaction((tx) => write(tx, next)), code("record_conflict"));
  }
  assert.deepEqual(await r.transaction((tx) => tx.getState(scope)), b1.state);
});

test("pause/resume require original writer; authorized end can keep original session from another device", async (t) => {
  const r = env(t).open(), b1 = bundle(); await r.transaction((tx) => write(tx, b1));
  const pause = bundle(b1.state, "pause", "2", { clientInstanceId: "tab-b" });
  await assert.rejects(r.transaction((tx) => write(tx, pause)), code("record_conflict"));
  const end = bundle(b1.state, "end", "3", { deviceId: "device-b", clientInstanceId: "tab-b" });
  await r.transaction((tx) => write(tx, end));
  assert.equal((await r.transaction((tx) => tx.getState(scope))).session.deviceId, "device-a");
  assert.equal((await r.transaction((tx) => tx.getCommand("command-3"))).command.deviceId, "device-b");
});

test("multiple database connections observe the committed revision and cannot overwrite it", async (t) => {
  const e = env(t), a = e.open(), b = e.open(), first = bundle();
  await a.transaction((tx) => write(tx, first));
  assert.deepEqual(await b.transaction((tx) => tx.getState(scope)), first.state);
  await assert.rejects(b.transaction((tx) => write(tx, bundle(null, "start", "second"))), code("record_conflict"));
  const next = bundle(first.state, "pause", "pause"); await b.transaction((tx) => write(tx, next));
  assert.deepEqual(await a.transaction((tx) => tx.getState(scope)), next.state);
});

test("independent workers competing to start serialize into one active session", async (t) => {
  const e = env(t), r = e.open();
  const moduleUrl = new URL("../dist/study/sqlite-repository.js", import.meta.url).href;
  const workerSource = `const { parentPort, workerData } = require('node:worker_threads');
    import(workerData.moduleUrl).then(({SqliteStudySessionRepository}) => {
      const r = new SqliteStudySessionRepository({filename:workerData.filename});
      parentPort.postMessage({ready:true});
      parentPort.once('message', async () => {
        try { const result = await r.transaction(tx => {
          if (tx.getState(workerData.scope)) return 'conflict';
          const b=workerData.bundle; tx.putState(b.state); tx.appendEvent(b.event); tx.putCommand(b.stored); return 'applied';
        }); parentPort.postMessage({result}); } catch(e) { parentPort.postMessage({error:e.code}); }
        finally { r.close(); }
      });
    });`;
  const workers = [1, 2].map((i) => new Worker(workerSource, { eval: true, workerData: {
    moduleUrl, filename: e.filename, scope, bundle: bundle(null, "start", `worker-${i}`),
  } }));
  t.after(async () => { await Promise.all(workers.map((w) => w.terminate())); });
  await Promise.all(workers.map((w) => new Promise((resolve, reject) => { w.once("message", resolve); w.once("error", reject); })));
  const results = workers.map((w) => new Promise((resolve, reject) => { w.once("message", resolve); w.once("error", reject); }));
  for (const w of workers) w.postMessage("start");
  assert.deepEqual((await Promise.all(results)).map((x) => x.result).sort(), ["applied", "conflict"]);
  const state = await r.transaction((tx) => tx.getState(scope));
  assert.equal(state.revision, 1); assert.equal(state.session.state, "active");
  assert.equal((await r.transaction((tx) => tx.listEvents(state.session.sessionId))).length, 1);
});

test("fail closed on tampered JSON, index disagreement or deleted historical rows", async (t) => {
  for (const corrupt of [
    (db) => db.exec("UPDATE study_states SET record_json='not JSON'"),
    (db) => db.exec("UPDATE study_states SET revision=99"),
    (db) => db.exec("DELETE FROM study_commands"),
    (db) => db.exec("DELETE FROM study_events"),
    (db) => db.exec("UPDATE study_events SET student_id='other'"),
  ]) {
    const e = env(t), r = e.open(); await r.transaction((tx) => write(tx, bundle())); edit(e.filename, corrupt);
    await assert.rejects(r.transaction((tx) => tx.getState(scope)), code("corrupt_record"));
  }
});

test("reject foreign, future and schema-modified databases", async (t) => {
  for (const sql of ["PRAGMA application_id=123", "PRAGMA user_version=2", "CREATE TABLE extra (x)"]) {
    const e = env(t), r = e.open(); r.close(); edit(e.filename, (db) => db.exec(sql));
    assert.throws(() => e.open(), code("unsupported_schema"));
  }
});

test("reject symlink, hardlink and insecure permissions without following them", async (t) => {
  const e = env(t), r = e.open(); r.close();
  const alias = join(e.root, "linked"); symlinkSync(dirname(e.filename), alias, "dir");
  assert.throws(() => e.open({ filename: join(alias, "study.sqlite") }), code("storage_failure"));
  const hard = join(dirname(e.filename), "hard.sqlite"); linkSync(e.filename, hard);
  assert.throws(() => e.open(), code("storage_failure")); rmSync(hard);
  chmodSync(e.filename, 0o644); assert.throws(() => e.open(), code("storage_failure")); chmodSync(e.filename, 0o600);
  chmodSync(dirname(e.filename), 0o755); assert.throws(() => e.open(), code("storage_failure")); chmodSync(dirname(e.filename), 0o700);
});

test("existing symlink sidecar and replaced database inode are rejected", async (t) => {
  const e = env(t), r = e.open();
  symlinkSync(e.filename, `${e.filename}-journal`);
  await assert.rejects(r.transaction((tx) => tx.getState(scope)), code("storage_failure")); rmSync(`${e.filename}-journal`);
  const other = join(e.root, "other"); mkdirSync(other, { mode: 0o700 });
  const replacement = new SqliteStudySessionRepository({ filename: join(other, "study.sqlite") }); replacement.close();
  rmSync(e.filename); linkSync(join(other, "study.sqlite"), e.filename);
  await assert.rejects(r.transaction((tx) => tx.getState(scope)), code("storage_failure"));
});

test("invalid configurations and untrusted record fields fail with sanitized errors", async (t) => {
  const e = env(t), r = e.open();
  for (const options of [{ filename: "relative.sqlite" }, { busyTimeoutMs: -1 }, { busyTimeoutMs: 60_001 }])
    assert.throws(() => e.open(options), code("invalid_configuration"));
  await assert.rejects(r.transaction((tx) => tx.getState({ ...scope, role: "student" })), code("invalid_record"));
  const b = bundle(); b.stored.role = "student";
  await assert.rejects(r.transaction((tx) => tx.putCommand(b.stored)), code("invalid_record"));
});
