import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers";
import { openLocalPhotoIndex, LocalPhotoIndexError } from "./indexed-db.ts";

const { structuredClone, DOMException, queueMicrotask } = globalThis;

// Deliberately a transaction/event fixture, not proof of browser IndexedDB or native-handle cloning.
// Actual Chrome persistence/reopen coverage belongs to the parent browser integration run.
const tick = () => new Promise((resolve) => setImmediate(resolve));
const strings = (names) => ({ length: names.length, contains: (name) => names.includes(name) });
const path = (value, key) => key.split(".").reduce((v, field) => v[field], value);
const keyOf = (value, key) => JSON.stringify(Array.isArray(key) ? key.map((k) => path(value, k)) : path(value, key));
const clone = (value) => value?.handle
  ? { folderId: value.folderId, owner: structuredClone(value.owner), handle: value.handle }
  : structuredClone(value);
const owner = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a" };
const at = "2026-11-03T03:00:00.000Z";
const policy = { version: "retention-v1", retentionDays: 7, maxLocalImageBytes: 1_000_000,
  minFreeBytes: 0, maxTransferGraceMs: 20_000 };
function record(id = "evidence-a", changes = {}) {
  return { revision: 1, storedAt: null, sessionId: "session-a", folderId: "folder-a", fileName: `rhv-${"a".repeat(64)}.jpg`,
    ref: { schemaVersion: 1, ...owner, captureId: "capture-a", evidenceId: id, contentHash: "a".repeat(64),
      capturedAt: at, captureTimeTrust: "unverified", retentionAnchor: { startedAt: at,
        basis: "device_storage", reason: "unverified_capture_time" }, mimeType: "image/jpeg", byteSize: 24,
      localState: "pending", localExpiresAt: "2026-11-10T03:00:00.000Z", lastConfirmedAt: at,
      retentionPolicyVersion: policy.version }, policy: { ...policy }, lastFailure: null, ...changes };
}
function handle(id = "dir-a") {
  return { kind: "directory", id, async queryPermission() { return "granted"; },
    async requestPermission() { return "granted"; }, async getFileHandle() { throw Error("not used"); },
    async removeEntry() {}, async isSameEntry(other) { return other.id === id; } };
}
const folder = (id = "dir-a", changes = {}) => ({ folderId: "folder-a", owner: { ...owner }, handle: handle(id), ...changes });
const rejectsCode = async (promise, code) => assert.rejects(promise, (error) =>
  error instanceof LocalPhotoIndexError && error.code === code && error.message === code && error.cause === undefined);

function fixture() {
  const definitions = new Map(), rows = new Map(), queue = [], transactions = [], connections = [];
  let active = null, nextFault = null, nextHold = false, held = null;
  let blocked = false, version = 0, lastRequest;
  function storeApi(name, tx) {
    const definition = definitions.get(name);
    if (!definition) throw new DOMException("private db path", "NotFoundError");
    const request = (action) => {
      if (tx.terminal) throw new DOMException("private db path", "TransactionInactiveError");
      const req = { result: undefined, error: null, onsuccess: null, onerror: null };
      tx.jobs.push(() => {
        try { req.result = action(); req.onsuccess?.({ target: req }); }
        catch (error) { req.error = error; tx.error = error; req.onerror?.({ target: req }); tx.onerror?.({ target: tx }); tx.abort(); }
      });
      if (active === tx) schedule(tx);
      return req;
    };
    const write = (value, create) => request(() => {
      if (tx.mode !== "readwrite") throw new DOMException("private", "ReadOnlyError");
      const table = tx.data.get(name), key = keyOf(value, definition.keyPath);
      if (create && table.has(key)) throw new DOMException("private", "ConstraintError");
      for (const index of definition.indexes.values()) {
        for (const [oldKey, prior] of table) {
          if (oldKey !== key && index.unique && keyOf(prior, index.keyPath) === keyOf(value, index.keyPath))
            throw new DOMException("private", "ConstraintError");
        }
      }
      table.set(key, clone(value)); return key;
    });
    return { keyPath: definition.keyPath, autoIncrement: false,
      get indexNames() { return strings([...definition.indexes.keys()]); },
      index(name) { return definition.indexes.get(name); },
      get(key) { return request(() => clone(tx.data.get(name).get(JSON.stringify(key)))); },
      getAll() { return request(() => [...tx.data.get(name).values()].map(clone)); },
      add(value) { return write(value, true); }, put(value) { return write(value, false); } };
  }
  function pump() {
    if (active || queue.length === 0) return;
    active = queue.shift();
    active.data = new Map([...rows].map(([name, values]) => [name, new Map([...values].map(([key, value]) => [key, clone(value)]))]));
    schedule(active);
  }
  function finish(tx, commit) {
    if (tx.terminal) return;
    tx.terminal = true;
    if (commit && tx.mode === "readwrite") for (const name of tx.stores) rows.set(name, tx.data.get(name));
    if (active === tx) active = null;
    else { const i = queue.indexOf(tx); if (i >= 0) queue.splice(i, 1); }
    queueMicrotask(() => { (commit ? tx.oncomplete : tx.onabort)?.({ target: tx }); pump(); });
  }
  function schedule(tx) {
    if (tx.scheduled || tx.terminal) return;
    tx.scheduled = true;
    setImmediate(() => {
      tx.scheduled = false;
      if (tx.terminal || active !== tx) return;
      const job = tx.jobs.shift();
      if (job) { job(); schedule(tx); return; }
      if (tx.hold) { held = tx; return; }
      if (tx.fault) { tx.error = new DOMException("PRIVATE DISK PATH", tx.fault); tx.onerror?.({ target: tx }); finish(tx, false); }
      else finish(tx, true);
    });
  }
  function connection() {
    const db = { version: 1, closed: false, onversionchange: null, onclose: null,
      get objectStoreNames() { return strings([...definitions.keys()]); },
      close() { db.closed = true; },
      createObjectStore(name, options) {
        definitions.set(name, { keyPath: options.keyPath, indexes: new Map() }); rows.set(name, new Map());
        return { createIndex(indexName, keyPath, opts) { definitions.get(name).indexes.set(indexName,
          { keyPath, unique: opts.unique, multiEntry: false }); } };
      },
      transaction(stores, mode, options) {
        if (db.closed) throw new DOMException("PRIVATE", "InvalidStateError");
        const tx = { stores, mode, options, jobs: [], data: null, scheduled: false, terminal: false,
          error: null, oncomplete: null, onerror: null, onabort: null, hold: nextHold, fault: nextFault,
          objectStore(name) { return storeApi(name, tx); }, abort() { finish(tx, false); } };
        nextHold = false; nextFault = null; transactions.push(tx); queue.push(tx); setImmediate(pump); return tx;
      } };
    connections.push(db); return db;
  }
  const factory = { open(name, requestedVersion) {
    const req = { result: undefined, error: null, transaction: null, onsuccess: null,
      onerror: null, onblocked: null, onupgradeneeded: null };
    lastRequest = req;
    const proceed = () => {
      if (version > requestedVersion) { req.error = new DOMException("PRIVATE", "VersionError"); req.onerror?.(); return; }
      const db = connection(); req.result = db;
      if (version === 0) {
        let aborted = false; req.transaction = { abort() { aborted = true; } };
        req.onupgradeneeded?.({ oldVersion: 0, newVersion: requestedVersion });
        if (aborted) { req.error = new DOMException("PRIVATE", "AbortError"); req.onerror?.(); return; }
        version = requestedVersion;
      }
      req.onsuccess?.();
    };
    req.unblock = proceed;
    setImmediate(() => { if (blocked) req.onblocked?.(); else proceed(); }); return req;
  } };
  return { factory, definitions, rows, transactions, connections,
    holdNext() { nextHold = true; }, faultNext(name) { nextFault = name; },
    async release() { while (!held) await tick(); const tx = held; held = null; tx.hold = false; schedule(tx); },
    async untilHeld() { while (!held) await tick(); },
    setVersion(v) { version = v; }, block() { blocked = true; }, unblock() { lastRequest.unblock(); },
    corruptPhoto(value) { rows.get("photos").set(JSON.stringify("evidence-a"), value); },
    corruptFolder(value) { rows.get("folders").set(JSON.stringify("folder-a"), value); } };
}
async function setup() {
  const f = fixture(), index = await openLocalPhotoIndex({ name: "capture-test", factory: f.factory });
  await index.rememberFolder(folder());
  return { f, index };
}

test("unsupported/invalid inputs fail without exposing native details", async () => {
  await rejectsCode(openLocalPhotoIndex({ name: "capture-test", factory: undefined }), "index_unavailable");
  for (const name of ["", "../private", ["db"]]) await rejectsCode(openLocalPhotoIndex({ name, factory: fixture().factory }), "invalid_input");
  await rejectsCode(openLocalPhotoIndex({ name: "capture-test", factory: { open() { throw Error("secret path"); } } }), "index_unavailable");
});

test("schema version, create-only folder and persisted owner boundaries", async () => {
  const { f, index } = await setup();
  assert.deepEqual([...f.definitions.keys()], ["photos", "folders"]);
  assert.equal(await index.get("missing"), null);
  assert.equal(await index.getFolder("missing"), null);
  await index.rememberFolder(folder());
  await rejectsCode(index.rememberFolder(folder("different")), "index_conflict");
  await rejectsCode(index.rememberFolder(folder("dir-a", { owner: { ...owner, studentId: "student-b" } })), "index_conflict");
  const read = await index.getFolder("folder-a"); read.owner.studentId = "changed";
  assert.equal((await index.getFolder("folder-a")).owner.studentId, "student-a");
  assert.ok(f.transactions.filter((t) => t.mode === "readwrite").every((t) => t.options.durability === "strict"));
  index.close();
});

test("CAS is atomic across competing inserts and updates, with detached snapshots", async () => {
  const { index } = await setup();
  assert.deepEqual(await Promise.all([index.put(record(), null), index.put(record(), null)]), [true, false]);
  const first = await index.get("evidence-a"); first.ref.studentId = "changed";
  assert.equal((await index.get("evidence-a")).ref.studentId, "student-a");
  const update = record(); update.revision = 2; update.storedAt = at; update.ref.localState = "stored";
  assert.deepEqual(await Promise.all([index.put(update, 1), index.put(update, 1)]), [true, false]);
  assert.equal((await index.get("evidence-a")).revision, 2);
  const listing = await index.list(); listing[0].policy.retentionDays = 1;
  assert.equal((await index.list())[0].policy.retentionDays, 7);
  index.close();
});

test("quota rotation is a filename-only CAS on a never-stored reservation", async () => {
  const { index } = await setup();
  assert.equal(await index.put(record(), null), true);
  const next = record("evidence-a", { revision: 2, fileName: `rhv-${"b".repeat(64)}.jpg`, lastFailure: "storage_full" });
  next.ref.localState = "storage_error";
  assert.equal(await index.put(next, 1), false);
  const retargeted = structuredClone(next); retargeted.ref.captureId = "wrong";
  assert.equal(await index.put(retargeted, 1, "rotate-quota-reservation"), false);
  const other = record("evidence-b", { fileName: next.fileName });
  other.ref.captureId = "capture-b";
  assert.equal(await index.put(other, null), true);
  await rejectsCode(index.put(next, 1, "rotate-quota-reservation"), "index_conflict");
  assert.deepEqual(await index.get("evidence-a"), record());
  next.fileName = `rhv-${"c".repeat(64)}.jpg`;
  assert.deepEqual(await Promise.all([
    index.put(next, 1, "rotate-quota-reservation"), index.put(next, 1, "rotate-quota-reservation"),
  ]), [true, false]);
  const stored = structuredClone(next);
  stored.revision++; stored.storedAt = at; stored.ref.localState = "stored"; stored.lastFailure = null;
  assert.equal(await index.put(stored, 2), true);
  const rejected = structuredClone(next);
  rejected.revision = 4; rejected.fileName = `rhv-${"d".repeat(64)}.jpg`;
  assert.equal(await index.put(rejected, 3, "rotate-quota-reservation"), false);
  assert.deepEqual(await index.get("evidence-a"), stored);
  index.close();
});

test("caller mutations after invocation cannot retarget the pending write", async () => {
  const { index } = await setup();
  const item = record(), pending = index.put(item, null);
  item.ref.studentId = "other"; item.ref.evidenceId = "other"; item.policy.retentionDays = 1;
  assert.equal(await pending, true);
  assert.equal((await index.get("evidence-a")).ref.studentId, "student-a");
  assert.equal(await index.get("other"), null); index.close();
});

test("no success before commit and aborted disk writes do not become stored records", async () => {
  const { f, index } = await setup();
  f.holdNext(); let settled = false;
  const pending = index.put(record(), null).finally(() => { settled = true; });
  await f.untilHeld(); assert.equal(settled, false);
  await f.release(); assert.equal(await pending, true);
  f.faultNext("QuotaExceededError");
  const changed = record(); changed.revision = 2; changed.storedAt = at; changed.ref.localState = "stored";
  await rejectsCode(index.put(changed, 1), "index_unavailable");
  assert.equal((await index.get("evidence-a")).ref.localState, "pending"); index.close();
});

test("immutable attribution, bytes, retention origin, filename and policy cannot change", async () => {
  const { index } = await setup(); await index.put(record(), null);
  for (const mutate of [
    (r) => { r.sessionId = "other"; }, (r) => { r.fileName = `rhv-${"b".repeat(64)}.jpg`; },
    (r) => { r.ref.captureId = "other"; }, (r) => { r.ref.contentHash = "b".repeat(64); },
    (r) => { r.ref.byteSize = 25; }, (r) => { r.policy.maxTransferGraceMs += 1; },
    (r) => { r.ref.capturedAt = "2026-11-03T02:00:00.000Z"; },
    (r) => { r.ref.retentionAnchor.startedAt = "2026-11-03T04:00:00.000Z";
      r.ref.localExpiresAt = "2026-11-10T04:00:00.000Z"; r.ref.lastConfirmedAt = "2026-11-03T04:00:00.000Z"; },
  ]) {
    const changed = record(); changed.revision = 2; mutate(changed);
    assert.equal(await index.put(changed, 1), false);
  }
  assert.equal((await index.get("evidence-a")).revision, 1); index.close();
});

test("deleted records cannot be resurrected and confirmation time cannot move backwards", async () => {
  const { index } = await setup(); await index.put(record(), null);
  const deleted = record(); deleted.revision = 2; deleted.ref.localState = "deleted";
  deleted.ref.lastConfirmedAt = "2026-11-10T03:00:00.000Z";
  assert.equal(await index.put(deleted, 1), true);
  const restored = structuredClone(deleted); restored.revision = 3; restored.storedAt = at; restored.ref.localState = "stored";
  assert.equal(await index.put(restored, 2), false);
  const older = structuredClone(deleted); older.revision = 3; older.ref.lastConfirmedAt = at;
  assert.equal(await index.put(older, 2), false); index.close();
});

test("one indexed file and one capture cannot acquire another evidence identity", async () => {
  const { index } = await setup(); await index.put(record(), null);
  const sameFile = record("evidence-b"); sameFile.ref.captureId = "capture-b";
  await rejectsCode(index.put(sameFile, null), "index_conflict");
  const sameCapture = record("evidence-b"); sameCapture.fileName = `rhv-${"b".repeat(64)}.jpg`;
  await rejectsCode(index.put(sameCapture, null), "index_conflict");
  assert.equal((await index.list()).length, 1); index.close();
});

test("first completion requires an existing write-ahead row and stored status", async () => {
  const { index } = await setup();
  for (const state of ["pending", "stored", "permission_required", "storage_error", "missing", "deleted"]) {
    const first = record(); first.storedAt = at; first.ref.localState = state;
    await rejectsCode(index.put(first, null), "invalid_input");
  }
  assert.equal(await index.get("evidence-a"), null);
  await index.put(record(), null);
  for (const state of ["pending", "permission_required", "storage_error", "missing", "deleted"]) {
    const wrong = record(); wrong.revision = 2; wrong.storedAt = at; wrong.ref.localState = state;
    assert.equal(await index.put(wrong, 1), false);
  }
  const unfinished = record(); unfinished.revision = 2; unfinished.ref.localState = "permission_required";
  assert.equal(await index.put(unfinished, 1), true);
  const complete = record(); complete.revision = 3; complete.storedAt = at; complete.ref.localState = "stored";
  assert.equal(await index.put(complete, 2), true);
  assert.equal((await index.get("evidence-a")).storedAt, at); index.close();
});

test("first successful storage remains immutable across later errors and deletion", async () => {
  const { index } = await setup(); await index.put(record(), null);
  const complete = record(); complete.revision = 2; complete.storedAt = at; complete.ref.localState = "stored";
  await index.put(complete, 1);
  const lostPermission = structuredClone(complete); lostPermission.revision = 3;
  lostPermission.ref.localState = "permission_required"; lostPermission.lastFailure = "permission_required";
  assert.equal(await index.put(lostPermission, 2), true);
  const reset = structuredClone(lostPermission); reset.revision = 4; reset.storedAt = null;
  assert.equal(await index.put(reset, 3), false);
  const moved = structuredClone(lostPermission); moved.revision = 4;
  moved.storedAt = "2026-11-03T03:00:01.000Z"; moved.ref.lastConfirmedAt = moved.storedAt;
  assert.equal(await index.put(moved, 3), false);
  const deleted = structuredClone(lostPermission); deleted.revision = 4;
  deleted.ref.localState = "deleted"; deleted.ref.lastConfirmedAt = deleted.ref.localExpiresAt;
  assert.equal(await index.put(deleted, 3), true);
  assert.equal((await index.get("evidence-a")).storedAt, at); index.close();
});

test("missing/wrong owner folder and corrupt persisted rows fail closed", async () => {
  const { f, index } = await setup();
  const missing = record(); missing.folderId = "missing";
  await rejectsCode(index.put(missing, null), "index_conflict");
  const wrong = record(); wrong.ref.studentId = "student-b";
  await rejectsCode(index.put(wrong, null), "index_conflict");
  f.corruptPhoto({ privatePath: "/private/example" });
  await rejectsCode(index.get("evidence-a"), "index_corrupt");
  await rejectsCode(index.list(), "index_corrupt");
  f.corruptFolder({ folderId: "folder-a", owner });
  await rejectsCode(index.getFolder("folder-a"), "index_corrupt"); index.close();
});

test("malformed revisions and folder inputs are rejected before a transaction", async () => {
  const { f, index } = await setup(); const before = f.transactions.length;
  for (const revision of [0, -1, 1.5, NaN, Infinity, "1", [1]]) {
    const item = record(); item.revision = revision;
    await rejectsCode(index.put(item, null), "invalid_input");
  }
  await rejectsCode(index.put(record(), 0), "invalid_input");
  await rejectsCode(index.put(record(), 1), "invalid_input");
  await rejectsCode(index.rememberFolder({ ...folder(), path: "/secret" }), "invalid_input");
  assert.equal(f.transactions.length, before); index.close();
});

test("schema mismatch does not repair or overwrite an existing database", async () => {
  const { f, index } = await setup(); index.close();
  f.definitions.get("photos").indexes.delete("folder_file");
  await rejectsCode(openLocalPhotoIndex({ name: "capture-test", factory: f.factory }), "schema_mismatch");
  assert.equal(f.definitions.get("photos").indexes.has("folder_file"), false);
  const newer = fixture(); newer.setVersion(2);
  await rejectsCode(openLocalPhotoIndex({ name: "capture-test", factory: newer.factory }), "schema_mismatch");
});

test("blocked opening rejects promptly and later unblocking cannot initialize the database", async () => {
  const f = fixture(); f.block();
  await rejectsCode(openLocalPhotoIndex({ name: "capture-test", factory: f.factory }), "index_blocked");
  f.unblock(); await tick();
  assert.equal(f.definitions.size, 0);
});

test("versionchange and explicit close abort pending work and reject new operations", async () => {
  const { f, index } = await setup(); f.holdNext();
  const pending = index.put(record(), null); await f.untilHeld();
  f.connections[0].onversionchange();
  await rejectsCode(pending, "index_closed");
  await rejectsCode(index.get("evidence-a"), "index_closed");
  assert.equal(f.rows.get("photos").size, 0);
  index.close();
  const fresh = await setup(); fresh.index.close();
  await rejectsCode(fresh.index.getFolder("folder-a"), "index_closed");
});
