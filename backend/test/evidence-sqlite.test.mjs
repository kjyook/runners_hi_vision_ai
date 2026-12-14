import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import {
  chmodSync, existsSync, linkSync, mkdirSync, mkdtempSync, readFileSync,
  realpathSync, rmSync, statSync, symlinkSync, writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { DatabaseSync } from "node:sqlite";
import test from "node:test";
import { setImmediate } from "node:timers";
import { fileURLToPath, URL } from "node:url";
import { Worker } from "node:worker_threads";
import { EvidenceTransactionAbort } from "../dist/evidence/repository.js";
import { EvidenceRepositoryError, SqliteEvidenceRepository } from "../dist/evidence/sqlite-repository.js";

const capturedAt = "2026-11-03T01:00:00.000Z";
const requestedAt = "2026-11-03T01:10:00.000Z";
const storedAt = "2026-11-03T01:11:00.000Z";
const expiresAt = "2026-11-03T02:00:00.000Z";
const serverExpiresAt = "2026-11-20T01:00:00.000Z";
const binding = () => ({ facilityId: "facility-1", studentId: "student-1", captureId: "capture-1",
  deviceId: "device-1", evidenceId: "evidence-1", contentHash: "a".repeat(64) });
const scope = () => ({ facilityId: "facility-1", studentId: "student-1", deviceId: "device-1" });
const usage = () => ({ purpose: "report_evidence", targetRef: { kind: "report", reportId: "report-1", revision: 1 } });
const local = () => ({ schemaVersion: 1, ...binding(), capturedAt, captureTimeTrust: "verified",
  retentionAnchor: { startedAt: capturedAt, basis: "verified_capture", reason: "verified_capture_time" }, mimeType: "image/jpeg", byteSize: 123,
  localState: "stored", localExpiresAt: "2026-11-10T01:00:00.000Z", lastConfirmedAt: requestedAt, retentionPolicyVersion: "local-v1" });
const request = () => {
  const { contentHash, ...identity } = binding();
  return { request: { schemaVersion: 1, ...identity, requestId: "request-1", expectedHash: contentHash, capturedAt, captureTimeTrust: "verified",
    mimeType: "image/jpeg", byteSize: 123, ...usage(), requestedAt, expiresAt, status: "requested", assetId: null,
    requesterScope: { kind: "service_job", facilityId: "facility-1", studentId: "student-1", jobId: "job-1" } },
  deduplicationKey: "dedupe-1", serverExpiresAt, serverRetentionPolicyVersion: "server-v1" };
};
const asset = () => ({ asset: { schemaVersion: 1, ...binding(), assetId: "asset-1", capturedAt, captureTimeTrust: "verified", mimeType: "image/jpeg", byteSize: 123,
  storedAt, serverExpiresAt, serverRetentionPolicyVersion: "server-v1", storageStatus: "available", usageRefs: [usage()] },
blob: { storageKey: "b".repeat(64), contentHash: "a".repeat(64), byteSize: 123, mimeType: "image/jpeg" } });
function code(expected) {
  return (error) => error instanceof EvidenceRepositoryError && error.code === expected && !error.message.includes("/") && !error.cause;
}
function environment(t) {
  const root = mkdtempSync(join(realpathSync(tmpdir()), "evidence-sqlite-"));
  const filename = join(root, "metadata", "evidence.sqlite");
  const repositories = [];
  const open = (options = {}) => {
    const repository = new SqliteEvidenceRepository({ filename, ...options });
    repositories.push(repository);
    return repository;
  };
  t.after(() => { for (const repository of repositories) repository.close(); rmSync(root, { recursive: true, force: true }); });
  return { root, filename, open };
}
function edit(filename, operation) {
  const database = new DatabaseSync(filename);
  try { return operation(database); } finally { database.close(); }
}
function prepareDatabase(filename, applicationId, version, sql = "") {
  mkdirSync(dirname(filename), { mode: 0o700 });
  edit(filename, (database) => {
    database.exec(`PRAGMA application_id=${applicationId}; PRAGMA user_version=${version}; ${sql}`);
  });
  chmodSync(filename, 0o600);
}
const bytesHash = (filename) => createHash("sha256").update(readFileSync(filename)).digest("hex");

test("commits local/request/asset state durably and restores detached records after reopen", async (t) => {
  const env = environment(t);
  let repository = env.open();
  const input = request();
  await repository.transaction((tx) => { tx.putLocal(local()); tx.putRequest(input); tx.putAsset(asset()); });
  input.request.targetRef.revision = 999;
  repository.close();
  repository = env.open();
  await repository.transaction((tx) => {
    assert.deepEqual(tx.getLocal(binding()), local());
    assert.deepEqual(tx.getRequest("request-1"), request());
    assert.deepEqual(tx.findRequest("dedupe-1"), request());
    assert.deepEqual(tx.getAsset("asset-1"), asset());
    tx.getAsset("asset-1").asset.usageRefs[0].targetRef.revision = 999;
    assert.equal(tx.getAsset("asset-1").asset.usageRefs[0].targetRef.revision, 1);
    tx.putRequest({ ...request(), request: { ...request().request, status: "ready", assetId: "asset-1" } });
  });
  repository.close();
  repository = env.open();
  assert.equal((await repository.transaction((tx) => tx.getRequest("request-1"))).request.status, "ready");
  assert.equal(statSync(dirname(env.filename)).mode & 0o777, 0o700);
  assert.equal(statSync(env.filename).mode & 0o777, 0o600);
  assert.equal(existsSync(`${env.filename}-wal`), false);
  assert.equal(existsSync(`${env.filename}-journal`), false);
});

test("rollback removes all writes and sanitizes unexpected callback failures", async (t) => {
  const { open } = environment(t);
  const repository = open();
  await assert.rejects(repository.transaction((tx) => {
    tx.putLocal(local()); tx.putRequest(request()); tx.putAsset(asset());
    throw new Error("/private/student-folder/private.jpg SELECT secret credentials");
  }), code("storage_failure"));
  await repository.transaction((tx) => {
    assert.equal(tx.getLocal(binding()), null);
    assert.equal(tx.getRequest("request-1"), null);
    assert.equal(tx.getAsset("asset-1"), null);
  });
  class DomainAbort extends EvidenceTransactionAbort {}
  const abort = new DomainAbort();
  await assert.rejects(repository.transaction((tx) => { tx.putRequest(request()); throw abort; }), (error) => error === abort);
  assert.equal(await repository.transaction((tx) => tx.getRequest("request-1")), null);
});

test("async bodies roll back immediately and late handles cannot access another transaction", async (t) => {
  const { open } = environment(t);
  const repository = open();
  let saved;
  let resume;
  const pause = new Promise((resolve) => { resume = resolve; });
  let lateError;
  await assert.rejects(repository.transaction(async (tx) => {
    saved = tx;
    tx.putRequest(request());
    await pause;
    try { tx.putLocal(local()); } catch (error) { lateError = error; }
  }), code("async_transaction"));
  assert.equal(await repository.transaction((tx) => tx.getRequest("request-1")), null);
  resume();
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(lateError.code, "transaction_closed");
  await repository.transaction((tx) => {
    for (const operation of [() => saved.getLocal(binding()), () => saved.putLocal(local()),
      () => saved.getRequest("request-1"), () => saved.findRequest("dedupe-1"), () => saved.listRequests(scope()),
      () => saved.putRequest(request()), () => saved.getAsset("asset-1"), () => saved.listAssets(binding()), () => saved.putAsset(asset())])
      assert.throws(operation, code("transaction_closed"));
    tx.putRequest(request());
  });
  await assert.rejects(repository.transaction((tx) => {
    tx.putAsset(asset());
    return { then: (resolve) => resolve() };
  }), code("async_transaction"));
  assert.equal(await repository.transaction((tx) => tx.getAsset("asset-1")), null);
});

test("nested and closed repository calls fail without releasing the active transaction guard", async (t) => {
  const { open } = environment(t);
  const repository = open();
  let nestedOne;
  let nestedTwo;
  await repository.transaction((tx) => {
    nestedOne = repository.transaction(() => undefined);
    nestedTwo = repository.transaction(() => undefined);
    assert.throws(() => repository.close(), code("transaction_busy"));
    tx.putRequest(request());
  });
  await assert.rejects(nestedOne, code("transaction_busy"));
  await assert.rejects(nestedTwo, code("transaction_busy"));
  assert.notEqual(await repository.transaction((tx) => tx.getRequest("request-1")), null);
  repository.close();
  repository.close();
  await assert.rejects(repository.transaction(() => undefined), code("repository_closed"));
});

test("scope-filtered lists and full-binding local reads cannot leak another student/device", async (t) => {
  const { open } = environment(t);
  const repository = open();
  await repository.transaction((tx) => { tx.putLocal(local()); tx.putRequest(request()); tx.putAsset(asset()); });
  await repository.transaction((tx) => {
    assert.equal(tx.listRequests(scope()).length, 1);
    assert.equal(tx.listAssets(binding()).length, 1);
    for (const field of ["facilityId", "studentId", "deviceId"]) assert.deepEqual(tx.listRequests({ ...scope(), [field]: "other" }), []);
    for (const field of Object.keys(binding())) {
      const other = { ...binding(), [field]: field === "contentHash" ? "c".repeat(64) : "other" };
      assert.equal(tx.getLocal(other), null);
      assert.deepEqual(tx.listAssets(other), []);
    }
  });
  await assert.rejects(repository.transaction((tx) => tx.listRequests({ ...scope(), role: "admin" })), code("invalid_record"));
  await assert.rejects(repository.transaction((tx) => tx.getRequest("../../private")), code("invalid_record"));
  await assert.rejects(repository.transaction((tx) => tx.putLocal({ ...local(), path: "/private/image.jpg" })), code("invalid_record"));
  await assert.rejects(repository.transaction((tx) => tx.putRequest({ ...request(), token: "secret" })), code("invalid_record"));
  await assert.rejects(repository.transaction((tx) => tx.putAsset({ ...asset(), blob: { ...asset().blob, url: "https://example.test" } })), code("invalid_record"));
});

test("request identity, deadlines, target and deduplication key cannot change on retry", async (t) => {
  const { open } = environment(t);
  const repository = open();
  await repository.transaction((tx) => tx.putRequest(request()));
  const mutations = [
    (value) => { value.request.captureId = "capture-other"; },
    (value) => { value.request.deviceId = "device-other"; },
    (value) => { value.request.expectedHash = "c".repeat(64); },
    (value) => { value.request.byteSize = 124; },
    (value) => { value.request.mimeType = "image/png"; },
    (value) => { value.request.expiresAt = "2026-11-03T03:00:00.000Z"; },
    (value) => { value.request.requestedAt = storedAt; },
    (value) => { value.request.targetRef.revision = 2; },
    (value) => { value.request.requesterScope.jobId = "job-other"; },
    (value) => { value.deduplicationKey = "dedupe-other"; },
    (value) => { value.serverExpiresAt = "2026-12-01T00:00:00.000Z"; },
    (value) => { value.serverRetentionPolicyVersion = "server-v2"; },
  ];
  for (const mutate of mutations) {
    const value = request(); mutate(value);
    await assert.rejects(repository.transaction((tx) => tx.putRequest(value)), code("record_conflict"));
  }
  await repository.transaction((tx) => tx.putRequest({ ...request(), request: { ...request().request, status: "waiting_device" } }));
  assert.equal((await repository.transaction((tx) => tx.getRequest("request-1"))).request.status, "waiting_device");
});

test("deduplication uniqueness is atomic and enforced by both adapter and SQLite", async (t) => {
  const { filename, open } = environment(t);
  const repository = open();
  await repository.transaction((tx) => tx.putRequest(request()));
  const duplicate = { ...request(), request: { ...request().request, requestId: "request-2" } };
  await assert.rejects(repository.transaction((tx) => { tx.putLocal(local()); tx.putRequest(duplicate); }), code("record_conflict"));
  assert.equal(await repository.transaction((tx) => tx.getLocal(binding())), null);
  edit(filename, (database) => {
    assert.throws(() => database.prepare(`INSERT INTO evidence_requests
      (request_id, deduplication_key, facility_id, student_id, device_id, record_json)
      VALUES (?, ?, ?, ?, ?, ?)`).run("request-2", "dedupe-1", "facility-1", "student-1", "device-1", JSON.stringify(duplicate)));
  });
  assert.equal((await repository.transaction((tx) => tx.listRequests(scope()))).length, 1);
});

test("asset binding/blob/deadline stay immutable and ready ACK requires matching available asset", async (t) => {
  const { open } = environment(t);
  const repository = open();
  const ready = { ...request(), request: { ...request().request, status: "ready", assetId: "asset-1" } };
  await assert.rejects(repository.transaction((tx) => tx.putRequest(ready)), code("record_conflict"));
  await repository.transaction((tx) => tx.putAsset(asset()));
  for (const mutate of [
    (value) => { value.asset.studentId = "other"; }, (value) => { value.blob.storageKey = "c".repeat(64); },
    (value) => { value.asset.serverExpiresAt = "2026-12-01T00:00:00.000Z"; },
    (value) => { value.asset.storedAt = requestedAt; },
  ]) {
    const value = asset(); mutate(value);
    await assert.rejects(repository.transaction((tx) => tx.putAsset(value)), code("record_conflict"));
  }
  await assert.rejects(repository.transaction((tx) => tx.putAsset({ ...asset(), blob: { ...asset().blob, contentHash: "c".repeat(64) } })), code("invalid_record"));
  const added = { ...asset(), asset: { ...asset().asset, usageRefs: [usage(), { ...usage(), targetRef: { ...usage().targetRef, revision: 2 } }] } };
  await repository.transaction((tx) => { tx.putAsset(added); tx.putRequest(ready); });
  await assert.rejects(repository.transaction((tx) => tx.putAsset(asset())), code("record_conflict"));
  await assert.rejects(repository.transaction((tx) => tx.putRequest({ ...ready, request: { ...ready.request, assetId: "asset-other" } })), code("record_conflict"));
  // Expiration of a stored asset does not rewrite a historical ready request.
  await repository.transaction((tx) => tx.putAsset({ ...added, asset: { ...added.asset, storageStatus: "expired" } }));
  assert.equal((await repository.transaction((tx) => tx.getRequest("request-1"))).request.status, "ready");
  assert.equal((await repository.transaction((tx) => tx.getRequest("request-1"))).request.expiresAt, expiresAt);
});

test("local metadata cannot be reassigned or retention extended after acceptance", async (t) => {
  const { open } = environment(t);
  const repository = open();
  await repository.transaction((tx) => tx.putLocal(local()));
  for (const changed of [{ studentId: "other" }, { deviceId: "other" }, { contentHash: "c".repeat(64) },
    { localExpiresAt: "2026-12-01T00:00:00.000Z" }, { lastConfirmedAt: capturedAt }])
    await assert.rejects(repository.transaction((tx) => tx.putLocal({ ...local(), ...changed })), code("record_conflict"));
  await repository.transaction((tx) => tx.putLocal({ ...local(), localState: "deleted", lastConfirmedAt: storedAt }));
  assert.equal((await repository.transaction((tx) => tx.getLocal(binding()))).localState, "deleted");
});

test("malformed persisted JSON, hidden scope changes and invalid descriptors fail closed", async (t) => {
  const { filename, open } = environment(t);
  const repository = open();
  await repository.transaction((tx) => { tx.putLocal(local()); tx.putRequest(request()); tx.putAsset(asset()); });
  const cases = [
    ["evidence_local", local(), (tx) => tx.getLocal(binding())],
    ["evidence_requests", request(), (tx) => tx.getRequest("request-1")],
    ["evidence_assets", asset(), (tx) => tx.getAsset("asset-1")],
  ];
  for (const [table, original, read] of cases) {
    edit(filename, (database) => database.prepare(`UPDATE ${table} SET record_json=?`).run("{broken secret /private/path"));
    await assert.rejects(repository.transaction(read), code("corrupt_record"));
    edit(filename, (database) => database.prepare(`UPDATE ${table} SET record_json=?`).run(JSON.stringify(original)));
    edit(filename, (database) => database.prepare(`UPDATE ${table} SET student_id=?`).run("other"));
    await assert.rejects(repository.transaction(read), code("corrupt_record"));
    edit(filename, (database) => database.prepare(`UPDATE ${table} SET student_id=?`).run("student-1"));
  }
  edit(filename, (database) => database.prepare("UPDATE evidence_assets SET record_json=?")
    .run(JSON.stringify({ ...asset(), blob: { ...asset().blob, storageKey: "../../private" } })));
  await assert.rejects(repository.transaction((tx) => tx.listAssets(binding())), code("corrupt_record"));
});

test("version-zero owned database migrates once; future/unrelated/changed schema is refused without modification", async (t) => {
  const env = environment(t);
  prepareDatabase(env.filename, 0x52484556, 0);
  const repository = env.open();
  await repository.transaction((tx) => tx.putRequest(request()));
  repository.close();
  assert.equal(edit(env.filename, (database) => database.prepare("PRAGMA user_version").get().user_version), 1);
  env.open().close();
  edit(env.filename, (database) => database.exec("PRAGMA user_version=2"));
  const futureHash = bytesHash(env.filename);
  assert.throws(() => env.open(), code("unsupported_schema"));
  assert.equal(bytesHash(env.filename), futureHash);
  edit(env.filename, (database) => database.exec("PRAGMA user_version=1; CREATE TABLE unrelated (secret TEXT)"));
  const changedHash = bytesHash(env.filename);
  assert.throws(() => env.open(), code("unsupported_schema"));
  assert.equal(bytesHash(env.filename), changedHash);
  const unrelated = join(env.root, "other", "data.sqlite");
  prepareDatabase(unrelated, 0, 0, "CREATE TABLE user_files (name TEXT)");
  const before = bytesHash(unrelated);
  assert.throws(() => new SqliteEvidenceRepository({ filename: unrelated }), code("unsupported_schema"));
  assert.equal(bytesHash(unrelated), before);
});

test("private path boundary refuses symlink directories/files/sidecars, hardlinks and broad permissions", (t) => {
  const env = environment(t);
  const outside = join(env.root, "outside");
  mkdirSync(outside, { mode: 0o700 });
  symlinkSync(outside, dirname(env.filename));
  assert.throws(() => env.open(), code("storage_failure"));
  assert.equal(existsSync(join(outside, "evidence.sqlite")), false);
  rmSync(dirname(env.filename));
  mkdirSync(dirname(env.filename), { mode: 0o755 });
  assert.throws(() => env.open(), code("storage_failure"));
  chmodSync(dirname(env.filename), 0o700);
  const protectedFile = join(outside, "private.txt");
  writeFileSync(protectedFile, "do not change", { mode: 0o600 });
  symlinkSync(protectedFile, env.filename);
  assert.throws(() => env.open(), code("storage_failure"));
  rmSync(env.filename);
  linkSync(protectedFile, env.filename);
  assert.throws(() => env.open(), code("storage_failure"));
  rmSync(env.filename);
  assert.equal(readFileSync(protectedFile, "utf8"), "do not change");
  const repository = env.open();
  repository.close();
  symlinkSync(protectedFile, `${env.filename}-journal`);
  assert.throws(() => env.open(), code("storage_failure"));
  assert.equal(readFileSync(protectedFile, "utf8"), "do not change");
  rmSync(`${env.filename}-journal`);
  chmodSync(env.filename, 0o644);
  assert.throws(() => env.open(), code("storage_failure"));
});

test("independent SQLite connections serialize competing deduplicated writes", async (t) => {
  const env = environment(t);
  env.open().close();
  const modulePath = fileURLToPath(new URL("../dist/evidence/sqlite-repository.js", import.meta.url));
  const source = `
    const { parentPort, workerData } = require('node:worker_threads');
    const { SqliteEvidenceRepository } = require(workerData.modulePath);
    const repository = new SqliteEvidenceRepository({ filename: workerData.filename, busyTimeoutMs: 5000 });
    repository.transaction((tx) => {
      const existing = tx.findRequest(workerData.record.deduplicationKey);
      if (existing) return existing.request.requestId;
      tx.putRequest(workerData.record);
      Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 20);
      return workerData.record.request.requestId;
    }).then((id) => { repository.close(); parentPort.postMessage({ id }); },
      (error) => { repository.close(); parentPort.postMessage({ error: error.code }); });
  `;
  const outputs = await Promise.all([1, 2, 3].map((number) => new Promise((resolve, reject) => {
    const record = { ...request(), request: { ...request().request, requestId: `request-${number}` } };
    const worker = new Worker(source, { eval: true, workerData: { filename: env.filename, modulePath, record } });
    t.after(() => worker.terminate());
    worker.once("message", resolve); worker.once("error", reject);
    worker.once("exit", (status) => { if (status !== 0) reject(new Error(`Worker exit ${status}`)); });
  })));
  assert.equal(outputs.every((output) => !output.error), true, JSON.stringify(outputs));
  assert.equal(new Set(outputs.map((output) => output.id)).size, 1);
  const repository = env.open();
  assert.equal((await repository.transaction((tx) => tx.listRequests(scope()))).length, 1);
});

test("fallback storage anchor and future capture clock survive reopen without changing retention origin", async (t) => {
  for (const captureTimeTrust of ["unverified", "quarantined"]) {
    const env = environment(t);
    let repository = env.open();
    const captureClock = "2099-01-01T00:00:00.000Z";
    const localRecord = { ...local(), capturedAt: captureClock, captureTimeTrust,
      retentionAnchor: { startedAt: requestedAt, basis: "device_storage", reason: `${captureTimeTrust}_capture_time` },
      localExpiresAt: "2026-11-10T01:10:00.000Z" };
    const requestRecord = { ...request(), request: { ...request().request, capturedAt: captureClock, captureTimeTrust } };
    const assetRecord = { ...asset(), asset: { ...asset().asset, capturedAt: captureClock, captureTimeTrust } };
    await repository.transaction((tx) => { tx.putLocal(localRecord); tx.putRequest(requestRecord); tx.putAsset(assetRecord); });
    repository.close();
    repository = env.open();
    await repository.transaction((tx) => {
      assert.deepEqual(tx.getLocal(binding()), localRecord);
      assert.deepEqual(tx.getRequest("request-1"), requestRecord);
      assert.deepEqual(tx.getAsset("asset-1"), assetRecord);
      tx.getLocal(binding()).retentionAnchor.startedAt = storedAt;
      assert.equal(tx.getLocal(binding()).retentionAnchor.startedAt, requestedAt);
      tx.putRequest({ ...requestRecord, request: { ...requestRecord.request, status: "ready", assetId: "asset-1" } });
    });
    // Even a later valid seven-day window cannot move the originally accepted storage anchor.
    const later = { ...localRecord, lastConfirmedAt: "2026-11-04T01:10:00.000Z",
      retentionAnchor: { ...localRecord.retentionAnchor, startedAt: "2026-11-04T01:10:00.000Z" },
      localExpiresAt: "2026-11-11T01:10:00.000Z" };
    await assert.rejects(repository.transaction((tx) => tx.putLocal(later)), code("record_conflict"));
    const otherTrust = captureTimeTrust === "unverified" ? "quarantined" : "unverified";
    await assert.rejects(repository.transaction((tx) => tx.putAsset({ ...assetRecord,
      asset: { ...assetRecord.asset, captureTimeTrust: otherTrust } })), code("record_conflict"));
    await assert.rejects(repository.transaction((tx) => tx.putRequest({ ...requestRecord,
      request: { ...requestRecord.request, captureTimeTrust: otherTrust } })), code("record_conflict"));
  }
});

test("ready ACK cannot pair an asset and request with different capture time trust", async (t) => {
  const { open } = environment(t);
  const repository = open();
  const captureClock = "2099-01-01T00:00:00.000Z";
  const stored = { ...asset(), asset: { ...asset().asset, capturedAt: captureClock, captureTimeTrust: "unverified" } };
  await repository.transaction((tx) => tx.putAsset(stored));
  const mismatched = { ...request(), request: { ...request().request, capturedAt: captureClock,
    captureTimeTrust: "quarantined", status: "ready", assetId: "asset-1" } };
  await assert.rejects(repository.transaction((tx) => tx.putRequest(mismatched)), code("record_conflict"));
  assert.equal(await repository.transaction((tx) => tx.getRequest("request-1")), null);
  await repository.transaction((tx) => tx.putRequest({ ...mismatched,
    request: { ...mismatched.request, captureTimeTrust: "unverified" } }));
  assert.equal((await repository.transaction((tx) => tx.getRequest("request-1"))).request.status, "ready");
});
