/* global File, DOMException, crypto, structuredClone, AbortController, Buffer */
import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { createLocalPhotoStore } from "./photo-store.ts";
import { isLocalPhotoRecord } from "./policy.ts";

const START = Date.parse("2026-11-03T03:00:00.000Z");
const DAY = 86_400_000;
const owner = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a" };
// A complete 1x1 PNG, not a real student image.
const PNG = Uint8Array.from(Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQAAAABJRU5ErkJggg==", "base64"));
async function digest(bytes) {
  return Buffer.from(await crypto.subtle.digest("SHA-256", bytes)).toString("hex");
}
function deferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}
async function until(condition) {
  for (let i = 0; i < 1000; i++) { if (condition()) return; await setImmediate(); }
  assert.fail("condition did not become true");
}
function harness() {
  const h = { now: START, owner: { ...owner }, permission: "granted", free: 1_000_000,
    hooks: {}, rows: new Map(), files: new Map(), locks: new Set(), writes: 0, closes: 0, aborts: 0,
    deletes: [], authorization: true, authorizeCalls: 0, folderLookups: 0 };
  const hook = async (name, ...args) => { if (h.hooks[name]) await h.hooks[name](...args); };
  const directory = {
    kind: "directory",
    async queryPermission() { await hook("permission"); return h.permission; },
    async requestPermission() { return h.permission; },
    async getFileHandle(name, options) {
      await hook("getFileHandle", name, options);
      if (!h.files.has(name)) {
        if (!options?.create) throw new DOMException("private path", "NotFoundError");
        h.files.set(name, new Uint8Array());
      }
      return {
        kind: "file",
        async getFile() {
          await hook("getFile", name);
          if (!h.files.has(name)) throw new DOMException("private path", "NotFoundError");
          return new File([h.files.get(name)], name, { type: h.mimeType ?? "image/png" });
        },
        async createWritable() {
          await hook("createWritable", name);
          let pending = new Uint8Array();
          return {
            async write(bytes) { await hook("write", name, bytes); pending = new Uint8Array(bytes); h.writes++; },
            async close() { await hook("close", name); h.files.set(name, pending); h.closes++; },
            async abort() { h.aborts++; await hook("abort", name); },
          };
        },
      };
    },
    async removeEntry(name) {
      await hook("removeEntry", name);
      if (!h.files.has(name)) throw new DOMException("private path", "NotFoundError");
      h.deletes.push(name); h.files.delete(name);
    },
  };
  h.directory = directory;
  h.index = {
    async get(id) { await hook("indexGet", id); return structuredClone(h.rows.get(id) ?? null); },
    async list() { await hook("indexList"); return structuredClone([...h.rows.values()]); },
    async getByCapture(scope, captureId) {
      return structuredClone([...h.rows.values()].find(row => row.ref.facilityId === scope.facilityId
        && row.ref.studentId === scope.studentId && row.ref.deviceId === scope.deviceId && row.ref.captureId === captureId) ?? null);
    },
    async range(scope, sessionId, start, end) {
      return structuredClone([...h.rows.values()].filter(row => row.ref.facilityId === scope.facilityId
        && row.ref.studentId === scope.studentId && row.ref.deviceId === scope.deviceId
        && row.sessionId === sessionId && row.ref.capturedAt >= start && row.ref.capturedAt < end));
    },
    async put(row, expected, mode) {
      assert.equal(isLocalPhotoRecord(row), true, "store produced a valid local record");
      await hook("put", row, expected, mode);
      const previous = h.rows.get(row.ref.evidenceId);
      if ((previous?.revision ?? null) !== expected) return false;
      if (previous && previous.fileName !== row.fileName && mode !== "rotate-quota-reservation") return false;
      if (row.revision !== (expected ?? 0) + 1) return false;
      h.rows.set(row.ref.evidenceId, structuredClone(row)); return true;
    },
    async rememberFolder() {},
    async getFolder(id) {
      h.folderLookups++; await hook("getFolder", id);
      return id === "folder-a" ? { folderId: id, owner: { ...owner }, handle: directory } : null;
    },
  };
  h.ports = {
    index: h.index,
    locks: { async tryAcquire(key, signal) {
      await hook("lock", key);
      if (signal?.aborted) throw new DOMException("aborted", "AbortError");
      if (h.locks.has(key)) return null;
      h.locks.add(key); return { release() { h.locks.delete(key); } };
    } },
    clock: { now: () => h.now }, currentOwner: () => h.owner,
    authorizeRequest: async (request) => { h.authorizeCalls++; await hook("authorize", request); return h.authorization; },
    freeBytes: async () => { await hook("freeBytes"); return h.free; },
  };
  h.store = createLocalPhotoStore(h.ports);
  return h;
}
async function input(overrides = {}) {
  return { capture: {
    schemaVersion: 1, ...owner, sessionId: "session-a", captureId: "capture-a", captureSequence: 1,
    capturedAt: new Date(START).toISOString(), captureStreamId: "stream-a", capturePurpose: "study_analysis",
    samplingPolicyVersion: "capture-v1", analysisScheduleVersion: "schedule-v1", analysisSlotId: "slot_0",
    analysisEligibility: "eligible", clockSyncId: null, clockUncertaintyMs: null,
    targetScope: "assigned_study_place", imageRef: { evidenceId: "evidence-a", contentHash: await digest(PNG) },
  }, evidenceId: "evidence-a", captureTimeTrust: "unverified", bytes: new Uint8Array(PNG), mimeType: "image/png",
  folderId: "folder-a", policy: { version: "retention-v1", retentionDays: 7,
    maxLocalImageBytes: 1_000_000, minFreeBytes: 0, maxTransferGraceMs: 2000 }, ...overrides };
}
function request(ref, at = START, overrides = {}) {
  return { schemaVersion: 1, facilityId: ref.facilityId, studentId: ref.studentId, deviceId: ref.deviceId,
    captureId: ref.captureId, evidenceId: ref.evidenceId, requestId: "request-a", expectedHash: ref.contentHash,
    capturedAt: ref.capturedAt, captureTimeTrust: ref.captureTimeTrust, mimeType: ref.mimeType, byteSize: ref.byteSize,
    purpose: "report_evidence", targetRef: { kind: "report", reportId: "report-a", revision: 1 },
    requesterScope: { kind: "service_job", facilityId: ref.facilityId, studentId: ref.studentId, jobId: "job-a" },
    requestedAt: new Date(at).toISOString(), expiresAt: new Date(at + 60_000).toISOString(), status: "requested", assetId: null,
    ...overrides };
}
async function saved(h, options) {
  const value = await input(options); const result = await h.store.save(value);
  assert.equal(result.status, "stored"); return { value, ref: result.ref, row: h.rows.get(value.evidenceId) };
}

test("stores exact encoded bytes, fixed seven-day anchor, opaque filename and reference only", async () => {
  const h = harness(); const { ref, row } = await saved(h);
  assert.deepEqual(h.files.get(row.fileName), PNG);
  assert.equal(ref.localExpiresAt, new Date(START + 7 * DAY).toISOString());
  assert.equal(ref.retentionAnchor.basis, "device_storage");
  assert.equal(row.revision, 2); assert.equal(h.writes, 1); assert.equal(h.closes, 1);
  assert.match(row.fileName, /^rhv-[a-f0-9]{64}\.png$/);
  assert.equal(JSON.stringify(ref).includes(row.fileName), false); assert.equal(h.locks.size, 0);
});
test("pending intent precedes writing and stored result waits for close and index commit", async () => {
  const h = harness(); const close = deferred(); const commit = deferred();
  h.hooks.close = () => close.promise;
  h.hooks.put = (row) => row.ref.localState === "stored" ? commit.promise : undefined;
  let done = false; const result = h.store.save(await input()).then((r) => { done = true; return r; });
  await until(() => h.writes === 1);
  assert.equal(h.rows.get("evidence-a").ref.localState, "pending"); assert.equal(done, false);
  assert.equal([...h.files.values()][0].length, 0);
  close.resolve(); await until(() => h.closes === 1); assert.equal(done, false);
  commit.resolve(); assert.equal((await result).status, "stored");
});
test("failed close never acknowledges stored and aborts the writable", async () => {
  const h = harness(); h.hooks.close = () => { throw new Error("secret local path"); };
  const result = await h.store.save(await input());
  assert.equal(result.status, "failed"); assert.equal(result.reason, "storage_error");
  assert.equal(result.ref.localState, "storage_error"); assert.equal(h.aborts, 1); assert.equal(h.locks.size, 0);
  assert.equal(JSON.stringify(result).includes("secret"), false);
});
test("close-before-index crash recovery reuses exact file without rewriting or extending retention", async () => {
  const h = harness(); let failed = false;
  h.hooks.put = (row) => { if (row.ref.localState === "stored" && !failed) { failed = true; throw new Error("database offline"); } };
  const value = await input(); const first = await h.store.save(value);
  assert.equal(first.reason, "index_error"); assert.equal(h.closes, 1);
  const before = structuredClone(h.rows.get(value.evidenceId)); h.now += 1000;
  const second = await h.store.save(value);
  assert.equal(second.status, "stored"); assert.equal(h.closes, 1);
  assert.deepEqual(second.ref.retentionAnchor, before.ref.retentionAnchor);
  assert.equal(second.ref.localExpiresAt, before.ref.localExpiresAt);
});
test("a partial or manually changed existing file is not overwritten on retry", async () => {
  const h = harness(); h.hooks.write = () => { throw new Error("write failed"); };
  const value = await input(); assert.equal((await h.store.save(value)).reason, "storage_error");
  delete h.hooks.write;
  const result = await h.store.save(value);
  assert.equal(result.reason, "file_conflict"); assert.equal(h.closes, 0); assert.equal(h.deletes.length, 0);
});
test("rejects hash mismatch, invalid MIME, foreign owner and missing image reference before writing", async () => {
  for (const mutate of [
    (v) => { v.capture.imageRef.contentHash = "0".repeat(64); },
    (v) => { v.mimeType = "image/jpeg"; },
    (v) => { v.capture.studentId = "student-b"; },
    (v) => { v.capture.imageRef = null; },
    (v) => { v.capture.sessionId = null; },
  ]) {
    const h = harness(); const value = await input(); mutate(value);
    assert.equal((await h.store.save(value)).status, "failed"); assert.equal(h.files.size, 0); assert.equal(h.rows.size, 0);
  }
});
test("copies caller bytes and metadata before the first asynchronous step", async () => {
  const h = harness(); const value = await input(); const promise = h.store.save(value);
  value.bytes.fill(0); value.capture.studentId = "student-b"; value.policy.retentionDays = 1;
  const result = await promise; assert.equal(result.status, "stored"); assert.equal(result.ref.studentId, "student-a");
  assert.equal(result.ref.localExpiresAt, new Date(START + 7 * DAY).toISOString());
  assert.deepEqual([...h.files.values()][0], PNG);
});
test("student switch before writable close cancels finalization without changing original attribution", async () => {
  const h = harness(); h.hooks.write = () => { h.owner = { ...owner, studentId: "student-b" }; };
  const result = await h.store.save(await input());
  assert.equal(result.reason, "unauthorized"); assert.equal(h.closes, 0); assert.equal(h.aborts, 1);
  assert.equal(h.rows.get("evidence-a").ref.studentId, "student-a"); assert.equal(h.locks.size, 0);
});
test("student switch after close withholds success; original owner can recover exact saved image", async () => {
  const h = harness(); h.hooks.close = () => { h.owner = null; };
  const value = await input(); assert.equal((await h.store.save(value)).reason, "unauthorized");
  assert.equal(h.closes, 1); assert.equal(h.rows.get("evidence-a").ref.localState, "pending");
  delete h.hooks.close; h.owner = { ...owner };
  assert.equal((await h.store.save(value)).status, "stored"); assert.equal(h.closes, 1);
});
test("verified capture anchors at capture time; untrusted future capture anchors at storage time", async () => {
  const h = harness(); const value = await input(); value.capture.capturedAt = new Date(START - 2000).toISOString();
  value.captureTimeTrust = "verified";
  const result = await h.store.save(value);
  assert.equal(result.ref.localExpiresAt, new Date(START - 2000 + 7 * DAY).toISOString());
  const other = harness(); const future = await input(); future.capture.capturedAt = new Date(START + 20 * DAY).toISOString();
  const stored = await other.store.save(future);
  assert.equal(stored.status, "stored"); assert.equal(stored.ref.retentionAnchor.startedAt, new Date(START).toISOString());
});
test("retry cannot change ownership, filename policy, time trust or retention", async () => {
  for (const mutate of [
    (v) => { v.policy.retentionDays = 1; },
    (v) => { v.policy.version = "retention-v2"; },
    (v) => { v.captureTimeTrust = "verified"; },
    (v) => { v.capture.sessionId = "session-b"; },
    (v) => { v.capture.captureId = "capture-b"; },
  ]) {
    const h = harness(); const { value, row } = await saved(h); const before = structuredClone(row); mutate(value);
    assert.equal((await h.store.save(value)).reason, "index_conflict");
    assert.deepEqual(h.rows.get("evidence-a"), before); assert.equal(h.closes, 1);
  }
});
test("one-day and seven-day cleanup use exact expiry, only indexed matching files, and are idempotent", async () => {
  for (const days of [1, 7]) {
    const h = harness(); const v = await input(); v.policy.retentionDays = days;
    const { row } = await saved(h, { policy: v.policy }); h.files.set("my-homework.png", new Uint8Array(PNG));
    // The signed-in owner may clean offline without an active study/capture session.
    h.now += days * DAY - 1; assert.deepEqual(await h.store.cleanup(), []); assert.equal(h.files.has(row.fileName), true);
    h.now++; assert.deepEqual(await h.store.cleanup(), [{ evidenceId: "evidence-a", status: "deleted", reason: null }]);
    assert.equal(h.files.has("my-homework.png"), true); assert.equal(h.files.has(row.fileName), false);
    assert.equal(h.rows.get("evidence-a").ref.localState, "deleted");
    assert.deepEqual(await h.store.cleanup(), []); assert.equal(h.deletes.length, 1);
  }
});
test("cleanup preserves a manually modified app filename and reports conflict", async () => {
  const h = harness(); const { row } = await saved(h); const changed = new Uint8Array(PNG); changed[20] ^= 1;
  h.files.set(row.fileName, changed); h.now += 7 * DAY;
  assert.equal((await h.store.cleanup())[0].reason, "file_conflict"); assert.equal(h.deletes.length, 0);
  assert.deepEqual(h.files.get(row.fileName), changed);
});
test("manual deletion is missing and save does not recreate evidence", async () => {
  const h = harness(); const { value, row } = await saved(h); h.files.delete(row.fileName);
  assert.equal((await h.store.save(value)).reason, "missing"); assert.equal(h.closes, 1); assert.equal(h.files.size, 0);
  h.now += 7 * DAY; assert.equal((await h.store.cleanup())[0].status, "missing");
});
test("permission error cannot erase durable stored history and enable resurrection", async () => {
  const h = harness(); const { value, row } = await saved(h); const firstStoredAt = row.storedAt;
  assert.equal(firstStoredAt, new Date(START).toISOString());
  h.permission = "denied"; assert.equal((await h.store.save(value)).reason, "permission_required");
  assert.equal(h.rows.get("evidence-a").ref.localState, "permission_required");
  assert.equal(h.rows.get("evidence-a").storedAt, firstStoredAt);
  h.files.delete(row.fileName); h.permission = "granted"; h.now++;
  assert.equal((await h.store.save(value)).reason, "missing"); assert.equal(h.closes, 1);
  assert.equal(h.files.size, 0); assert.equal(h.rows.get("evidence-a").storedAt, firstStoredAt);
});
test("preexisting matching filename collision is not adopted and is never auto-deleted", async () => {
  const h = harness(); const value = await input();
  h.hooks.put = (row, expected) => { if (expected === null) h.files.set(row.fileName, new Uint8Array(PNG)); };
  assert.equal((await h.store.save(value)).reason, "file_conflict");
  assert.equal((await h.store.save(value)).reason, "file_conflict"); assert.equal(h.closes, 0);
  h.now += 7 * DAY;
  assert.equal((await h.store.cleanup())[0].reason, "file_conflict"); assert.equal(h.deletes.length, 0); assert.equal(h.files.size, 1);
});
test("permission denial is explicit and retry after permission restoration can write", async () => {
  const h = harness(); h.permission = "denied"; const value = await input();
  const first = await h.store.save(value); assert.equal(first.reason, "permission_required"); assert.equal(h.files.size, 0);
  h.permission = "granted"; h.now++;
  assert.equal((await h.store.save(value)).status, "stored");
  assert.equal(h.rows.get("evidence-a").ref.retentionAnchor.startedAt, first.ref.retentionAnchor.startedAt);
  h.permission = "prompt"; h.now += 7 * DAY;
  assert.equal((await h.store.cleanup())[0].reason, "permission_required"); assert.equal(h.deletes.length, 0);
});
test("capacity budget/full disk/unknown reserve never evict unexpired or foreign files", async () => {
  for (const scenario of ["budget", "disk", "unknown"]) {
    const h = harness(); h.files.set("outside.txt", new Uint8Array([1])); const value = await input();
    if (scenario === "budget") value.policy.maxLocalImageBytes = PNG.length - 1;
    if (scenario === "disk") h.free = PNG.length - 1;
    if (scenario === "unknown") { h.free = null; value.policy.minFreeBytes = 100; }
    const result = await h.store.save(value);
    assert.equal(result.reason, scenario === "unknown" ? "capacity_unknown" : "storage_full");
    assert.equal(h.deletes.length, 0); assert.equal(h.files.size, 1);
  }
  const h = harness(); h.free = null;
  assert.equal((await h.store.save(await input())).status, "stored", "zero reserve is explicit and allows unknown disk capacity");
});
const quotaError = () => new DOMException("secret path", "QuotaExceededError");

for (const operation of ["createWritable", "write"]) {
  test(`quota failure in ${operation} rotates once and preserves the original path and retry identity`, async () => {
    const h = harness();
    h.files.set("outside.png", new Uint8Array());
    const value = await input();
    let original;
    h.hooks.put = (row, expected) => { if (expected === null) original = row; };
    h.hooks[operation] = () => { throw quotaError(); };
    const failed = await h.store.save(value);
    const row = h.rows.get(value.evidenceId);
    assert.equal(failed.reason, "storage_full");
    assert.notEqual(row.fileName, original.fileName);
    assert.deepEqual(h.deletes, []);
    assert.deepEqual([...h.files.keys()], ["outside.png", original.fileName]);
    assert.equal(h.locks.size, 0);
    assert.equal(h.closes, 0);
    assert.equal(h.aborts, operation === "write" ? 1 : 0);
    delete h.hooks[operation];
    h.now++;
    const retried = await h.store.save(value);
    assert.equal(retried.status, "stored");
    assert.deepEqual(h.files.get(row.fileName), PNG);
    assert.equal(retried.ref.evidenceId, value.evidenceId);
    assert.equal(retried.ref.contentHash, await digest(PNG));
    assert.deepEqual(retried.ref.retentionAnchor, original.ref.retentionAnchor);
    assert.equal(retried.ref.localExpiresAt, original.ref.localExpiresAt);
    assert.equal(h.files.get(original.fileName).length, 0);
  });
}

test("quota rotation preserves a file written externally after abort and existing empty collisions", async () => {
  const existing = harness();
  existing.hooks.put = row => { if (row.ref.localState === "pending") existing.files.set(row.fileName, new Uint8Array()); };
  const value = await input();
  assert.equal((await existing.store.save(value)).reason, "file_conflict");
  assert.equal(existing.files.size, 1);
  assert.equal(existing.deletes.length, 0);

  const h = harness();
  let oldName;
  h.hooks.abort = name => { oldName = name; h.files.set(name, Uint8Array.of(1, 2, 3)); };
  h.hooks.write = () => { throw quotaError(); };
  assert.equal((await h.store.save(value)).reason, "storage_full");
  assert.notEqual(h.rows.get(value.evidenceId).fileName, oldName);
  delete h.hooks.write;
  assert.equal((await h.store.save(value)).status, "stored");
  assert.deepEqual(h.files.get(oldName), Uint8Array.of(1, 2, 3));
  assert.deepEqual(h.deletes, []);
});

for (const operation of ["createWritable", "write"]) {
  test(`a repeated quota failure in ${operation} cannot allocate further reservation names`, async () => {
    const h = harness();
    const value = await input();
    h.hooks[operation] = () => { throw quotaError(); };
    assert.equal((await h.store.save(value)).reason, "storage_full");
    const retryName = h.rows.get(value.evidenceId).fileName;
    assert.equal((await h.store.save(value)).reason, "storage_full");
    assert.equal(h.rows.get(value.evidenceId).fileName, retryName);
    delete h.hooks[operation];
    assert.equal((await h.store.save(value)).reason, "file_conflict");
    assert.equal(h.files.size, 2);
    assert.deepEqual(h.deletes, []);
  });
}

test("quota recovery leaves the entry when abort fails, capture stops, owner changes or access is revoked", async () => {
  for (const boundary of ["abort", "stop", "owner", "permission"]) {
    const h = harness();
    const controller = new AbortController();
    let afterWrite = false, postFailureReads = 0;
    h.hooks.getFile = () => { if (afterWrite) postFailureReads++; };
    h.hooks.write = () => {
      afterWrite = true;
      if (boundary === "stop") controller.abort();
      if (boundary === "owner") h.owner = { ...owner, studentId: "student-b" };
      if (boundary === "permission") h.permission = "denied";
      throw quotaError();
    };
    if (boundary === "abort") h.hooks.abort = () => { throw new Error("abort unavailable"); };
    const result = await h.store.save(await input(), controller.signal);
    assert.equal(result.reason, boundary === "stop" ? "cancelled" : boundary === "owner" ? "unauthorized" : "storage_full");
    assert.equal(h.aborts, 1);
    assert.equal(postFailureReads, 0);
    assert.equal(h.deletes.length, 0);
    assert.equal(h.files.size, 1);
    const row = h.rows.get("evidence-a");
    assert.equal(h.files.has(row.fileName), true);
    if (["stop", "owner"].includes(boundary)) assert.equal(row.ref.localState, "pending");
  }
});

test("quota error from close preserves valid committed bytes for idempotent recovery", async () => {
  const h = harness();
  h.hooks.close = name => { h.files.set(name, PNG); throw quotaError(); };
  const value = await input();
  assert.equal((await h.store.save(value)).reason, "storage_full");
  assert.equal(h.deletes.length, 0);
  assert.deepEqual([...h.files.values()][0], PNG);
  delete h.hooks.close;
  assert.equal((await h.store.save(value)).status, "stored");
  assert.equal(h.writes, 1);
});

test("failed no-file reservations do not permanently consume the image budget", async () => {
  const h = harness(); const value = await input(); value.policy.maxLocalImageBytes = PNG.length;
  h.permission = "denied"; assert.equal((await h.store.save(value)).reason, "permission_required");
  h.permission = "granted"; value.capture.captureId = "capture-b"; value.evidenceId = "evidence-b";
  value.capture.imageRef.evidenceId = "evidence-b";
  assert.equal((await h.store.save(value)).status, "stored"); assert.equal(h.files.size, 1);
});
test("hidden or symbolic capture metadata is rejected before any index mutation", async () => {
  for (const mutate of [
    (v) => Object.defineProperty(v.capture, "secret", { value: "path", enumerable: false }),
    (v) => { v.capture[Symbol("secret")] = 1; },
    (v) => Object.defineProperty(v.capture.imageRef, "secret", { value: "path", enumerable: false }),
  ]) {
    const h = harness(); const value = await input(); mutate(value);
    assert.equal((await h.store.save(value)).reason, "invalid_input"); assert.equal(h.rows.size, 0);
  }
});
test("global save lock prevents concurrent budget oversubscription", async () => {
  const h = harness(); const d = deferred(); h.hooks.freeBytes = () => d.promise;
  const first = h.store.save(await input()); await until(() => h.locks.has("rhv-photo:evidence-a"));
  const value = await input(); value.capture.captureId = "capture-b"; value.evidenceId = "evidence-b";
  value.capture.imageRef.evidenceId = "evidence-b";
  assert.equal((await h.store.save(value)).reason, "busy"); d.resolve(); assert.equal((await first).status, "stored");
});
test("request reads only exact matching bytes after independent authorization", async () => {
  const h = harness(); const { ref } = await saved(h); let got;
  const result = await h.store.read(request(ref), async (bytes, signal) => { got = new Uint8Array(bytes); assert.equal(signal.aborted, false); });
  assert.deepEqual(result, { status: "consumed" }); assert.deepEqual(got, PNG); assert.equal(h.authorizeCalls, 2); assert.equal(h.locks.size, 0);
  h.authorization = false; got = null;
  assert.equal((await h.store.read(request(ref), async () => { got = true; })).reason, "unauthorized"); assert.equal(got, null);
});
test("zero expiry grace still permits a normal read before local expiry", async () => {
  const h = harness(); const v = await input(); v.policy.maxTransferGraceMs = 0;
  const { ref } = await saved(h, { policy: v.policy });
  assert.equal((await h.store.read(request(ref), async (bytes) => assert.deepEqual(bytes, PNG))).status, "consumed");
  h.now += 7 * DAY;
  assert.equal((await h.store.read(request(ref, h.now), async () => assert.fail("expired"))).reason, "expired");
});
test("request metadata mismatch rejects and server time-trust reassessment does not change local anchor", async () => {
  const h = harness(); const { ref } = await saved(h);
  for (const changes of [{ captureId: "capture-b" }, { expectedHash: "0".repeat(64) }, { byteSize: PNG.length + 1 },
    { capturedAt: new Date(START - 1).toISOString() }, { mimeType: "image/jpeg" }]) {
    assert.equal((await h.store.read(request(ref, START, changes), async () => assert.fail("must not expose bytes"))).reason, "index_conflict");
  }
  assert.equal((await h.store.read(request(ref, START, { captureTimeTrust: "verified" }), async () => {})).status, "consumed");
  assert.deepEqual(h.rows.get("evidence-a").ref.retentionAnchor, ref.retentionAnchor);
});
test("read detects missing and modified files without exposing them", async () => {
  for (const missing of [true, false]) {
    const h = harness(); const { ref, row } = await saved(h);
    if (missing) h.files.delete(row.fileName); else h.files.set(row.fileName, new Uint8Array(PNG.length));
    const result = await h.store.read(request(ref), async () => assert.fail("must not expose bytes"));
    assert.equal(result.reason, missing ? "missing" : "file_conflict");
  }
});
test("expired local file and expired request deny new reads even before cleanup", async () => {
  const h = harness(); const { ref } = await saved(h); h.now += 7 * DAY;
  assert.equal((await h.store.read(request(ref, h.now), async () => assert.fail("expired"))).reason, "expired");
  assert.equal(h.files.size, 1);
  h.now = START + 60_000;
  assert.equal((await h.store.read(request(ref), async () => assert.fail("expired request"))).reason, "request_expired");
});
test("active transfer excludes cleanup, hung consumer expires and deletion can proceed", async () => {
  const h = harness(); const v = await input(); v.policy.maxTransferGraceMs = 40;
  const { ref } = await saved(h, { policy: v.policy }); h.now += 7 * DAY - 1;
  let entered = false; let consumeSignal;
  const reading = h.store.read(request(ref, h.now), async (_bytes, signal) => {
    entered = true; consumeSignal = signal; await new Promise(() => {});
  });
  await until(() => entered); h.now++;
  assert.equal((await h.store.cleanup())[0].reason, "busy"); assert.equal(h.files.size, 1);
  const result = await reading; assert.equal(result.status, "failed"); assert.equal(consumeSignal.aborted, true);
  assert.equal(h.locks.size, 0); assert.equal((await h.store.cleanup())[0].status, "deleted");
});
test("identity changes during consume abort the transfer lease", async () => {
  const h = harness(); const { ref } = await saved(h); let entered = false; let s;
  const reading = h.store.read(request(ref), async (_bytes, signal) => { entered = true; s = signal; await new Promise(() => {}); });
  await until(() => entered); h.owner = null;
  assert.equal((await reading).reason, "unauthorized"); assert.equal(s.aborted, true); assert.equal(h.locks.size, 0);
});
test("revoked authorization or student switch during read preparation prevents byte delivery", async () => {
  for (const revoke of [true, false]) {
    const h = harness(); const { ref } = await saved(h);
    h.hooks.getFile = () => { if (revoke) h.authorization = false; else h.owner = null; };
    const result = await h.store.read(request(ref), async () => assert.fail("must not expose bytes"));
    assert.equal(result.reason, "unauthorized"); assert.equal(h.locks.size, 0);
  }
});
test("aborted save/read never starts work and request statuses cannot replay ready assets", async () => {
  const h = harness(); const c = new AbortController(); c.abort();
  assert.equal((await h.store.save(await input(), c.signal)).reason, "cancelled"); assert.equal(h.files.size, 0);
  const { ref } = await saved(h);
  assert.equal((await h.store.read(request(ref), async () => assert.fail(), c.signal)).reason, "cancelled");
  assert.equal((await h.store.read(request(ref, START, { status: "ready", assetId: "asset-a" }), async () => assert.fail())).reason, "invalid_input");
});
test("late authorization resolution after timeout cannot acquire a lock or deliver bytes", async () => {
  const h = harness(); const { ref } = await saved(h); const auth = deferred(); h.hooks.authorize = () => auth.promise;
  const result = await h.store.read(request(ref, START, { expiresAt: new Date(START + 15).toISOString() }), async () => assert.fail("late delivery"));
  assert.equal(result.reason, "request_expired"); auth.resolve(); await setImmediate(); await setImmediate();
  assert.equal(h.locks.size, 0);
});
test("cleanup deletion committed before failed metadata update recovers without a second remove", async () => {
  const h = harness(); await saved(h); h.now += 7 * DAY;
  let once = true; h.hooks.put = (row) => { if (row.ref.localState === "deleted" && once) { once = false; throw new Error("disk/index failure"); } };
  assert.equal((await h.store.cleanup())[0].reason, "index_error");
  assert.equal(h.rows.get("evidence-a").ref.localState, "deleting"); assert.equal(h.files.size, 0);
  assert.equal((await h.store.cleanup())[0].status, "deleted"); assert.equal(h.deletes.length, 1);
});
test("corrupt index rows fail closed and do not delete a forged filename", async () => {
  const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
  row.fileName = "outside.png"; h.files.set("outside.png", new Uint8Array(PNG));
  await assert.rejects(h.store.cleanup(), { message: "index_error" }); assert.equal(h.deletes.length, 0);
});
test("saving an expired capture neither resurrects it nor triggers cleanup", async () => {
  const h = harness(); const { value } = await saved(h); h.now += 7 * DAY;
  const result = await h.store.save(value); assert.equal(result.reason, "expired"); assert.equal(h.closes, 1); assert.equal(h.files.size, 1);
  assert.equal((await h.store.cleanup())[0].status, "deleted");
  assert.equal(h.files.size, 0);
});

test("a file conflict discovered after deletion intent survives restart and restored bytes", async () => {
  const h = harness(); const { row } = await saved(h);
  h.now = START + 7 * DAY;
  h.hooks.put = (next) => {
    if (next.ref.localState === "deleting" && next.lastFailure === null) {
      h.files.set(row.fileName, Uint8Array.from([42]));
    }
  };
  assert.equal((await h.store.cleanup())[0].reason, "file_conflict");
  assert.equal(h.rows.get("evidence-a").lastFailure, "file_conflict");
  assert.equal(h.deletes.length, 0);
  delete h.hooks.put;
  h.files.set(row.fileName, new Uint8Array(PNG));
  h.store = createLocalPhotoStore(h.ports);
  assert.equal((await h.store.cleanup())[0].reason, "file_conflict");
  assert.equal(h.deletes.length, 0);
  assert.deepEqual(h.files.get(row.fileName), PNG);
});

test("cleanup denies absent authority before scanning and never mutates a foreign owner's expired row", async () => {
  const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
  const before = structuredClone(row); let scans = 0; h.hooks.indexList = () => { scans++; };
  h.owner = null;
  await assert.rejects(h.store.cleanup(), { message: "unauthorized" }); assert.equal(scans, 0);
  h.owner = { ...owner, studentId: "student-b" };
  assert.deepEqual(await h.store.cleanup(), [{ evidenceId: "evidence-a", status: "skipped", reason: "unauthorized" }]);
  assert.deepEqual(h.rows.get("evidence-a"), before); assert.equal(h.folderLookups, 1);
  assert.equal(h.deletes.length, 0); assert.equal(h.locks.size, 0);
});

test("cleanup skips a valid mixed-owner row without folder access while deleting its own expired row", async () => {
  const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
  const foreign = structuredClone(row); foreign.ref.evidenceId = "foreign-evidence";
  foreign.ref.studentId = "student-b"; foreign.folderId = "foreign-folder";
  foreign.fileName = `rhv-${"b".repeat(64)}.png`;
  assert.equal(isLocalPhotoRecord(foreign), true);
  h.rows.set(foreign.ref.evidenceId, foreign); h.files.set(foreign.fileName, new Uint8Array(PNG));
  const before = structuredClone(foreign); const lookups = h.folderLookups;
  const results = await h.store.cleanup();
  assert.deepEqual(results.map(r => [r.evidenceId, r.status, r.reason]), [["evidence-a", "deleted", null], ["foreign-evidence", "skipped", "unauthorized"]]);
  assert.deepEqual(h.rows.get("foreign-evidence"), before); assert.equal(h.files.has(foreign.fileName), true);
  assert.equal(h.folderLookups, lookups + 1); assert.deepEqual(h.deletes, [row.fileName]);
});

test("cleanup pins its initial owner across list completion instead of adopting a newly selected student", async () => {
  const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
  const before = structuredClone(row); h.hooks.indexList = () => { h.owner = { ...owner, studentId: "student-b" }; };
  await assert.rejects(h.store.cleanup(), { message: "unauthorized" });
  assert.deepEqual(h.rows.get("evidence-a"), before); assert.equal(h.deletes.length, 0); assert.equal(h.locks.size, 0);
});

test("cleanup rechecks authority after lock, row, folder, permission and file boundaries without failure writes", async () => {
  for (const boundary of ["lock", "indexGet", "getFolder", "permission", "getFileHandle", "getFile"]) {
    const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
    const before = structuredClone(row); h.hooks[boundary] = () => { h.owner = null; };
    const result = await h.store.cleanup();
    assert.equal(result[0].status, "skipped", boundary); assert.equal(result[0].reason, "unauthorized", boundary);
    assert.deepEqual(h.rows.get("evidence-a"), before, boundary); assert.equal(h.files.has(row.fileName), true, boundary);
    assert.equal(h.deletes.length, 0, boundary); assert.equal(h.locks.size, 0, boundary);
  }
});

test("cleanup rechecks authority after arrayBuffer and hash reads before deletion intent", async () => {
  for (const boundary of ["arrayBuffer", "hash"]) {
    const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
    const before = structuredClone(row); const original = crypto.subtle.digest;
    if (boundary === "arrayBuffer") {
      const originalGet = h.directory.getFileHandle;
      h.directory.getFileHandle = async (...args) => {
        const handle = await originalGet(...args); const originalFile = handle.getFile;
        handle.getFile = async () => {
          const value = await originalFile(); const originalBytes = value.arrayBuffer.bind(value);
          value.arrayBuffer = async () => { const bytes = await originalBytes(); h.owner = null; return bytes; };
          return value;
        }; return handle;
      };
    } else crypto.subtle.digest = async (...args) => { const result = await original.apply(crypto.subtle, args); h.owner = null; return result; };
    try {
      assert.deepEqual(await h.store.cleanup(), [{ evidenceId: "evidence-a", status: "skipped", reason: "unauthorized" }]);
      assert.deepEqual(h.rows.get("evidence-a"), before); assert.equal(h.deletes.length, 0); assert.equal(h.locks.size, 0);
    } finally { crypto.subtle.digest = original; }
  }
});

test("cleanup does not persist permission or index failures that settle after authority is revoked", async () => {
  for (const boundary of ["permission", "indexGet", "getFile"]) {
    const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
    const before = structuredClone(row); h.hooks[boundary] = () => { h.owner = null; throw new DOMException("private-canary", "NotAllowedError"); };
    const result = await h.store.cleanup(); assert.equal(result[0].reason, "unauthorized", boundary);
    assert.equal(result[0].status, "skipped", boundary); assert.deepEqual(h.rows.get("evidence-a"), before, boundary);
    assert.equal(JSON.stringify(result).includes("private-canary"), false); assert.equal(h.locks.size, 0);
  }
});

test("cleanup leaves committed deletion intent after authority changes during intent commit and later recovers", async () => {
  const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
  h.hooks.put = next => { if (next.ref.localState === "deleting") h.owner = null; };
  assert.deepEqual(await h.store.cleanup(), [{ evidenceId: "evidence-a", status: "skipped", reason: "unauthorized" }]);
  const intent = h.rows.get("evidence-a"); assert.equal(intent.ref.localState, "deleting"); assert.equal(intent.lastFailure, null);
  assert.equal(intent.ref.localExpiresAt, row.ref.localExpiresAt); assert.equal(h.files.has(row.fileName), true); assert.equal(h.deletes.length, 0);
  h.owner = { ...owner }; delete h.hooks.put;
  assert.equal((await h.store.cleanup())[0].status, "deleted"); assert.equal(h.deletes.length, 1);
});

test("cleanup retains native removal lock through revoked in-flight I/O and leaves recoverable intent without a success ACK", async () => {
  const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
  const gate = deferred();
  const entered = deferred();
  h.hooks.removeEntry = () => { entered.resolve(); return gate.promise; };
  const pending = h.store.cleanup();
  await Promise.race([
    entered.promise,
    pending.then(() => assert.fail("cleanup completed before starting native removal")),
  ]);
  h.owner = null;
  assert.equal(h.locks.has("rhv-photo:evidence-a"), true); assert.equal(h.files.has(row.fileName), true);
  const another = createLocalPhotoStore({ ...h.ports, currentOwner: () => ({ ...owner }) });
  assert.equal((await another.cleanup())[0].reason, "busy"); assert.equal(h.locks.size, 1);
  gate.resolve(); assert.deepEqual(await pending, [{ evidenceId: "evidence-a", status: "skipped", reason: "unauthorized" }]);
  assert.equal(h.files.has(row.fileName), false); assert.equal(h.rows.get("evidence-a").ref.localState, "deleting");
  assert.equal(h.rows.get("evidence-a").lastFailure, null); assert.equal(h.locks.size, 0);
  h.owner = { ...owner }; delete h.hooks.removeEntry;
  assert.equal((await h.store.cleanup())[0].status, "deleted"); assert.equal(h.deletes.length, 1);
});

test("cleanup rechecks scope after final native verification and after missing-file bookkeeping commits", async () => {
  for (const missing of [false, true]) {
    const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
    if (missing) h.files.delete(row.fileName);
    h.hooks.put = next => { if (next.ref.localState === (missing ? "missing" : "deleted")) h.owner = null; };
    assert.deepEqual(await h.store.cleanup(), [{ evidenceId: "evidence-a", status: "skipped", reason: "unauthorized" }]);
    assert.equal(h.rows.get("evidence-a").lastFailure, missing ? "missing" : null);
    assert.equal(h.rows.get("evidence-a").ref.localExpiresAt, row.ref.localExpiresAt); assert.equal(h.locks.size, 0);
  }
});

test("cleanup refuses a row whose persisted owner changed after the scan without inspecting its folder", async () => {
  const h = harness(); const { row } = await saved(h); h.now += 7 * DAY;
  const beforeLookups = h.folderLookups;
  h.hooks.indexGet = id => {
    const changed = structuredClone(h.rows.get(id)); changed.ref.studentId = "student-b";
    h.rows.set(id, changed);
  };
  assert.deepEqual(await h.store.cleanup(), [{ evidenceId: "evidence-a", status: "skipped", reason: "unauthorized" }]);
  assert.equal(h.rows.get("evidence-a").ref.studentId, "student-b");
  assert.equal(h.rows.get("evidence-a").revision, row.revision); assert.equal(h.folderLookups, beforeLookups);
  assert.equal(h.deletes.length, 0); assert.equal(h.locks.size, 0);
});

test("cleanup does not acknowledge failure bookkeeping that commits after authority changes", async () => {
  const h = harness(); await saved(h); h.now += 7 * DAY; h.permission = "denied";
  let commits = 0;
  h.hooks.put = next => { if (next.lastFailure === "permission_required") { commits++; h.owner = null; } };
  assert.deepEqual(await h.store.cleanup(), [{ evidenceId: "evidence-a", status: "skipped", reason: "unauthorized" }]);
  assert.equal(commits, 1); assert.equal(h.rows.get("evidence-a").lastFailure, "permission_required");
  assert.equal(h.deletes.length, 0); assert.equal(h.locks.size, 0);
});

test("cleanup abort during native removal retains the lease until I/O settles and suppresses success", async () => {
  const h = harness(); await saved(h); h.now += 7 * DAY; const gate = deferred(); let entered = false;
  const abort = new AbortController(); h.hooks.removeEntry = () => { entered = true; return gate.promise; };
  const pending = h.store.cleanup(abort.signal); await until(() => entered); abort.abort();
  assert.equal(h.locks.has("rhv-photo:evidence-a"), true); gate.resolve();
  assert.deepEqual(await pending, [{ evidenceId: "evidence-a", status: "skipped", reason: "cancelled" }]);
  assert.equal(h.rows.get("evidence-a").ref.localState, "deleting"); assert.equal(h.locks.size, 0);
});

test("finds an existing local file by its report reference without changing the file or its retention", async () => {
  const h = harness();
  assert.equal((await h.store.save(await input())).status, "stored");
  const row = structuredClone(h.rows.get("evidence-a"));
  const lookup = await h.store.find(row.ref.evidenceId);
  assert.deepEqual(lookup, { status: "found", fileName: row.fileName });
  assert.deepEqual(h.rows.get(row.ref.evidenceId), row);
  assert.deepEqual(h.files.get(row.fileName), PNG);
  assert.equal(h.writes, 1);
  assert.deepEqual(h.deletes, []);
  assert.equal(h.authorizeCalls, 0);
  assert.equal(h.locks.size, 0);
});

test("local reference lookup hides unavailable, modified, expired and foreign files", async () => {
  const h = harness();
  assert.equal((await h.store.save(await input())).status, "stored");
  const { fileName } = h.rows.get("evidence-a");
  h.owner = { ...owner, studentId: "student-b" };
  assert.deepEqual(await h.store.find("evidence-a"), { status: "failed", reason: "missing" });
  h.owner = { ...owner };
  h.permission = "denied";
  assert.deepEqual(await h.store.find("evidence-a"), { status: "failed", reason: "permission_required" });
  h.permission = "granted";
  h.files.set(fileName, new Uint8Array(PNG.length));
  assert.deepEqual(await h.store.find("evidence-a"), { status: "failed", reason: "file_conflict" });
  h.files.delete(fileName);
  assert.deepEqual(await h.store.find("evidence-a"), { status: "failed", reason: "missing" });
  h.now = START + 7 * DAY;
  assert.deepEqual(await h.store.find("evidence-a"), { status: "failed", reason: "expired" });
  assert.equal(h.locks.size, 0);
});

test("does not return a local file name when the authenticated owner changes during lookup", async () => {
  const h = harness();
  assert.equal((await h.store.save(await input())).status, "stored");
  h.hooks.getFile = () => { h.owner = { ...owner, deviceId: "device-b" }; };
  assert.deepEqual(await h.store.find("evidence-a"), { status: "failed", reason: "unauthorized" });
  assert.equal(h.locks.size, 0);
});


test("selected report and alert photos resolve through the exact local owner and index", async () => {
  const h = harness();
  // Local filesystem fixture. Envelope validation is separate from browser JPEG decoding.
  const bytes = new Uint8Array([255, 216, 255, 217]);
  h.mimeType = "image/jpeg";
  const base = await input();
  base.capture.imageRef.contentHash = await digest(bytes);
  const { ref, row } = await saved(h, { capture: base.capture, bytes, mimeType: h.mimeType });
  const signal = new AbortController().signal;
  const offer = { ...owner, requestId: "local-photo-request", expiresAt: new Date(START + 35_000).toISOString(),
    captureId: ref.captureId, evidenceId: ref.evidenceId, capturedAt: ref.capturedAt, expectedHash: ref.contentHash, byteSize: ref.byteSize };
  const uploaded = [];
  const consume = async received => { uploaded.push(received); };
  assert.deepEqual(await h.store.readRelay(offer, consume, signal), { status: "consumed" });
  assert.deepEqual(await h.store.readRelay({ ...offer, evidenceId: null, expectedHash: null, byteSize: null }, consume, signal),
    { status: "consumed" });
  assert.deepEqual(uploaded, [bytes, bytes]);
  assert.deepEqual(h.files.get(row.fileName), bytes);
  assert.equal(h.writes, 1);

  const failure = reason => ({ status: "failed", reason });
  assert.deepEqual(await h.store.readRelay({ ...offer, deviceId: "unrelated-device" }, consume, signal), failure("unauthorized"));
  assert.deepEqual(await h.store.readRelay({ ...offer, captureId: "other-capture" }, consume, signal), failure("missing"));
  assert.deepEqual(await h.store.readRelay({ ...offer, expectedHash: "0".repeat(64) }, consume, signal), failure("missing"));
  h.permission = "prompt";
  assert.deepEqual(await h.store.readRelay(offer, consume, signal), failure("permission_required"));
  h.permission = "granted";
  h.hooks.getFile = () => { h.permission = "denied"; };
  assert.deepEqual(await h.store.readRelay(offer, consume, signal), failure("permission_required"));
  delete h.hooks.getFile;
  h.permission = "granted";
  h.now = START + 7 * DAY;
  assert.deepEqual(await h.store.readRelay(offer, consume, signal), failure("expired"));
  assert.deepEqual(uploaded, [bytes, bytes]);
  assert.equal(h.locks.size, 0);
});


test("timeline relay picks the nearest stored JPEG only in the authorized session and time window", async () => {
  const h = harness();
  h.mimeType = "image/jpeg";
  const bytes = new Uint8Array([255, 216, 255, 217]);
  const time = offset => new Date(START + offset).toISOString();
  const contentHash = await digest(bytes);
  async function save(ordinal, offset, sessionId = "session-a") {
    const base = await input();
    const evidenceId = "evidence-" + ordinal;
    return saved(h, { capture: { ...base.capture, sessionId, capturedAt: time(offset),
      captureId: "capture-" + ordinal, captureSequence: ordinal, imageRef: { evidenceId, contentHash },
    }, evidenceId, bytes, mimeType: h.mimeType });
  }
  await save(1, 0);
  await save(2, 4_000);
  await save(3, 3_000, "session-b");
  await save(4, 5_000);
  h.now += 5_000;
  const offer = { ...owner, requestId: "timeline-a", expiresAt: time(40_000),
    window: { sessionId: "session-a", start: time(0), end: time(5_000), at: time(3_000) } };
  const selected = [];
  const consume = async (verified, metadata) => { assert.deepEqual(verified, bytes); selected.push(metadata); };
  const signal = new AbortController().signal;
  assert.deepEqual(await h.store.readRelay(offer, consume, signal), { status: "consumed" });
  assert.deepEqual(selected, [{ capturedAt: time(4_000), contentHash }]);
  assert.deepEqual(await h.store.readRelay({ ...offer, window: { ...offer.window, at: time(5_000) } }, consume, signal),
    { status: "failed", reason: "invalid_input" });
  h.now += 7 * DAY;
  assert.deepEqual(await h.store.readRelay(offer, consume, signal), { status: "failed", reason: "expired" });
  assert.equal(selected.length, 1);
});
