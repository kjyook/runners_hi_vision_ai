import { Buffer } from "node:buffer";
import assert from "node:assert/strict";
import test from "node:test";
import { EvidenceService } from "../dist/evidence/service.js";
import { evidenceHarness, scope, binding, usage, command, picture, value } from "./support/evidence-harness.mjs";

const stored = (h, id) => h.repository.transaction((tx) => tx.getRequest(id));

test("registering labels/local metadata does not upload; selected job -> device -> durable file/DB -> teacher read", async (t) => {
  const h = await evidenceHarness(t);
  await h.register(); assert.equal(h.state.puts, 0);
  const request = await h.request(); assert.equal(request.status, "requested"); assert.equal(h.state.puts, 0);
  assert.equal(value(await h.service.poll(scope, "student"))[0].requestId, request.requestId);
  const ack = await h.upload(request.requestId);
  assert.equal((await stored(h, request.requestId)).request.status, "ready");
  assert.deepEqual(Buffer.from(value(await h.read(ack.assetId)).body), picture);
  assert.equal(ack.serverExpiresAt, "2026-11-03T09:00:00.000Z");
  assert.equal(JSON.stringify(ack).includes(h.directory), false);
  assert.equal(JSON.stringify(request).includes("contentHash"), false);
});

test("forged requesterScope and jobId alone cannot authorize uploads or selection", async (t) => {
  const h = await evidenceHarness(t); await h.register();
  assert.equal((await h.service.createForJob(command(), "report-job", { role: "service_job" })).status, "rejected");
  assert.equal((await h.service.createForTeacher(command({ usage: { ...usage, purpose: "teacher_evidence" } }), { role: "teacher" })).status, "rejected");
  assert.equal((await h.service.registerLocal(h.local, "teacher")).status, "rejected");
  assert.equal((await h.service.registerLocal(h.local, "other")).status, "rejected");
  assert.equal(h.state.puts, 0);
});

test("exact selected target and capture binding are required; arbitrary paths are rejected", async (t) => {
  const h = await evidenceHarness(t); await h.register(); h.state.selected = false;
  assert.equal((await h.service.createForJob(command(), "report-job", h.jobCredential)).reason, "evidence_not_selected");
  h.state.selected = true;
  assert.equal((await h.service.createForJob(command({ binding: { ...binding, contentHash: "a".repeat(64) } }), "report-job", h.jobCredential)).reason, "capture_binding_mismatch");
  assert.equal((await h.service.registerLocal({ ...h.local, localPath: "/private/file.png" }, "student")).status, "rejected");
  assert.equal((await h.service.createForJob({ ...command(), requesterScope: { kind: "service_job" } }, "report-job", h.jobCredential)).status, "rejected");
});

test("request idempotency preserves deadlines and conflicts on changed target", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const first = await h.request();
  h.state.now = "2026-11-03T03:01:00.000Z";
  assert.deepEqual(await h.request(), first);
  const changed = command({ usage: { ...usage, targetRef: { ...usage.targetRef, revision: 2 } } });
  assert.equal((await h.service.createForJob(changed, "report-job", h.jobCredential)).reason, "request_key_conflict");
});

test("teacher request checks current assignment and only teacher purpose", async (t) => {
  const h = await evidenceHarness(t); await h.register();
  const cmd = command({ usage: { ...usage, purpose: "teacher_evidence" } });
  assert.equal(value(await h.service.createForTeacher(cmd, "teacher")).requesterScope.accountId, "teacher-account-a");
  assert.equal((await h.service.createForTeacher(cmd, "foreign")).status, "rejected");
  assert.equal((await h.service.createForTeacher(command(), "teacher")).reason, "invalid_purpose");
  h.state.revoked = true;
  assert.equal((await h.service.createForTeacher(cmd, "teacher")).status, "rejected");
});

test("hash mismatch never ACKs; retry persists one valid asset", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request();
  const bad = Buffer.from(picture); bad[bad.length - 1] ^= 1;
  assert.notEqual((await h.service.upload(scope, request.requestId, bad, "student")).status, "ok");
  assert.equal((await stored(h, request.requestId)).request.status, "failed");
  const ack = await h.upload(request.requestId);
  assert.deepEqual(Buffer.from(value(await h.read(ack.assetId)).body), picture);
  assert.equal((await h.repository.transaction((tx) => tx.listAssets(binding))).length, 1);
});

test("concurrent uploads and ACK-loss retries keep one asset and one usage", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request();
  const results = await Promise.all(Array.from({ length: 8 }, () => h.upload(request.requestId)));
  assert.equal(new Set(results.map((r) => r.assetId)).size, 1);
  h.state.now = "2026-11-03T03:11:00.000Z";
  assert.deepEqual(await h.upload(request.requestId), results[0]);
  const assets = await h.repository.transaction((tx) => tx.listAssets(binding));
  assert.equal(assets.length, 1); assert.equal(assets[0].asset.usageRefs.length, 1);
});

test("selected stored asset is reused for another report revision without another upload or TTL renewal", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const first = await h.request(); const ack = await h.upload(first.requestId);
  h.state.now = "2026-11-03T03:02:00.000Z";
  await h.register({ localState: "deleted", lastConfirmedAt: h.state.now });
  const second = await h.request({ requestKey: "second-selection", usage: { ...usage, targetRef: { ...usage.targetRef, revision: 2 } } });
  assert.equal(second.status, "ready"); assert.equal(second.assetId, ack.assetId); assert.equal(h.state.puts, 1);
  const assets = await h.repository.transaction((tx) => tx.listAssets(binding));
  assert.equal(assets[0].asset.serverExpiresAt, ack.serverExpiresAt); assert.equal(assets[0].asset.usageRefs.length, 2);
});

test("request expiration does not renew on retry; fresh authorized selection gets a new request", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request();
  h.state.now = request.expiresAt;
  assert.deepEqual(value(await h.service.poll(scope, "student")), []);
  const old = await h.request(); assert.equal(old.status, "expired"); assert.equal(old.expiresAt, request.expiresAt);
  assert.equal((await h.service.upload(scope, request.requestId, picture, "student")).reason, "request_expired");
  assert.notEqual((await h.request({ requestKey: "fresh-selection" })).requestId, request.requestId);
  assert.equal(h.state.puts, 0);
});

test("revoked device after file I/O cannot publish a ready asset", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request();
  const put = h.ports.blobs.put;
  h.ports.blobs.put = async (...args) => { const result = await put(...args); h.state.device = false; return result; };
  assert.equal((await h.service.upload(scope, request.requestId, picture, "student")).reason, "device_not_authorized");
  assert.equal((await stored(h, request.requestId)).request.status, "storing");
  assert.equal((await h.repository.transaction((tx) => tx.listAssets(binding))).length, 0);
  h.state.device = true; h.ports.blobs.put = put;
  await h.upload(request.requestId);
});

test("request expiry during slow upload cannot ACK a stored orphan", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request();
  async function* stream() { yield picture.subarray(0, 20); h.state.now = request.expiresAt; yield picture.subarray(20); }
  assert.equal((await h.service.upload(scope, request.requestId, stream(), "student")).reason, "request_expired");
  assert.equal((await h.repository.transaction((tx) => tx.listAssets(binding))).length, 0);
});

test("failed DB commit after durable file storage returns no ACK; retry safely reuses the bytes", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request();
  const transaction = h.repository.transaction.bind(h.repository);
  h.ports.repository = { transaction: (operation) => transaction((tx) => operation({ ...tx, putAsset: () => { throw new Error("simulated commit failure /secret/path"); } })) };
  assert.equal((await h.service.upload(scope, request.requestId, picture, "student")).status, "retryable_error");
  assert.notEqual((await stored(h, request.requestId)).request.status, "ready");
  h.ports.repository = h.repository;
  await h.upload(request.requestId);
});

test("current teacher permission and server expiry are checked on each image read", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const ack = await h.upload((await h.request()).requestId);
  assert.equal((await h.read(ack.assetId, "student")).status, "rejected");
  assert.equal((await h.read(ack.assetId, "foreign")).status, "rejected");
  h.state.revoked = true; assert.equal((await h.read(ack.assetId)).status, "rejected");
  h.state.revoked = false; h.state.now = ack.serverExpiresAt;
  assert.equal((await h.read(ack.assetId)).reason, "asset_unavailable");
});

test("permission revocation during disk read is checked again before returning bytes", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const ack = await h.upload((await h.request()).requestId);
  const read = h.ports.blobs.read;
  h.ports.blobs.read = async (...args) => { const bytes = await read(...args); h.state.revoked = true; return bytes; };
  assert.equal((await h.read(ack.assetId)).status, "rejected");
});

test("missing stored bytes cannot be hidden by a ready metadata record", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request(), ack = await h.upload(request.requestId);
  const asset = await h.repository.transaction((tx) => tx.getAsset(ack.assetId));
  await h.blobs.remove(asset.blob.storageKey);
  assert.equal((await h.read(ack.assetId)).reason, "asset_missing");
  assert.equal((await h.service.upload(scope, request.requestId, picture, "student")).reason, "asset_missing");
});

test("wrong student/device upload never consumes the body or writes files", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request(); let consumed = 0;
  async function* stream() { consumed++; yield picture; }
  assert.equal((await h.service.upload(scope, request.requestId, stream(), "other")).status, "rejected");
  assert.equal((await h.service.upload({ ...scope, deviceId: "device-other" }, request.requestId, stream(), "student")).status, "rejected");
  assert.equal(consumed, 0); assert.equal(h.state.puts, 0);
});

test("local seven-day retention is fixed, stale updates do not resurrect deleted photos", async (t) => {
  const h = await evidenceHarness(t);
  assert.equal((await h.service.registerLocal({ ...h.local, localExpiresAt: "2026-11-11T02:00:00.000Z" }, "student")).reason, "local_policy_mismatch");
  await h.register(); h.state.now = "2026-11-03T03:01:00.000Z";
  await h.register({ localState: "deleted", lastConfirmedAt: h.state.now });
  assert.equal((await h.register()).localState, "deleted");
  h.state.now = "2026-11-03T03:02:00.000Z";
  assert.equal((await h.service.registerLocal({ ...h.local, lastConfirmedAt: h.state.now }, "student")).reason, "local_state_regression");
});

test("explicit server policy is required and cloned against later accidental mutation", async (t) => {
  const h = await evidenceHarness(t);
  assert.throws(() => new EvidenceService({ ...h.ports, policy: { ...h.ports.policy, serverRetentionMs: 0 } }));
  h.ports.policy.serverRetentionMs = 999999999;
  await h.register(); const request = await h.request(); const ack = await h.upload(request.requestId);
  assert.equal(ack.serverExpiresAt, "2026-11-03T09:00:00.000Z");
});

test("locally missing or deleted original is not polled or uploaded; label metadata remains", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request();
  h.state.now = "2026-11-03T03:01:00.000Z";
  await h.register({ localState: "missing", lastConfirmedAt: h.state.now });
  assert.deepEqual(value(await h.service.poll(scope, "student")), []);
  assert.equal((await h.service.upload(scope, request.requestId, picture, "student")).reason, "local_source_unavailable");
  assert.equal((await h.repository.transaction((tx) => tx.getLocal(binding))).localState, "missing");
  assert.equal(h.state.puts, 0);
});

test("published evidence remains readable after repository/adapter restart from actual disk", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request(); const ack = await h.upload(request.requestId);
  h.repository.close();
  const replacement = new h.repository.constructor({ filename: `${h.directory}/metadata/evidence.sqlite` });
  t.after(() => replacement.close());
  h.ports.repository = replacement;
  h.ports.blobs = new h.blobs.constructor({ directory: `${h.directory}/blobs`, maxBytesPerFile: 4096 });
  const restarted = new EvidenceService(h.ports);
  const result = value(await restarted.read({ binding, usage }, ack.assetId, "teacher"));
  assert.deepEqual(Buffer.from(result.body), picture);
  assert.equal(result.serverExpiresAt, ack.serverExpiresAt);
  assert.equal((await replacement.transaction((tx) => tx.getRequest(request.requestId))).request.status, "ready");
});

for (const trust of ["unverified", "quarantined"]) {
  test(`clock ${trust}: future capturedAt can use fixed storage-time retention without changing ownership or time quality`, async (t) => {
    const h = await evidenceHarness(t); h.state.captureTimeTrust = trust;
    h.local.capturedAt = "2026-12-03T02:00:00.000Z";
    const anchor = { startedAt: h.state.now, basis: "device_storage", reason: `${trust}_capture_time` };
    const local = await h.register({ captureTimeTrust: trust, retentionAnchor: anchor, localExpiresAt: "2026-11-10T03:00:00.000Z" });
    assert.equal(local.capturedAt, h.local.capturedAt); assert.deepEqual(local.retentionAnchor, anchor);
    const request = await h.request(); assert.equal(request.captureTimeTrust, trust);
    assert.ok(request.requestedAt < request.capturedAt);
    const ack = await h.upload(request.requestId);
    assert.deepEqual(Buffer.from(value(await h.read(ack.assetId)).body), picture);
    const asset = await h.repository.transaction((tx) => tx.getAsset(ack.assetId));
    assert.equal(asset.asset.captureTimeTrust, trust); assert.ok(asset.asset.storedAt < asset.asset.capturedAt);
    h.state.now = "2026-11-03T03:01:00.000Z";
    const sliding = await h.service.registerLocal({ ...local, lastConfirmedAt: h.state.now,
      retentionAnchor: { ...anchor, startedAt: h.state.now }, localExpiresAt: "2026-11-10T03:01:00.000Z" }, "student");
    assert.equal(sliding.reason, "local_metadata_conflict");
  });
}

test("client cannot claim a trusted capture clock or use an unapproved retention anchor", async (t) => {
  const h = await evidenceHarness(t); h.state.captureTimeTrust = "unverified";
  assert.equal((await h.service.registerLocal(h.local, "student")).reason, "local_policy_mismatch");
  assert.equal((await h.service.registerLocal({ ...h.local, captureTimeTrust: "unverified" }, "student")).reason, "invalid_local_reference");
});

test("canonical provider must return the exact requested capture ID even if every other binding matches", async (t) => {
  const h = await evidenceHarness(t); const get = h.ports.captures.get;
  h.ports.captures.get = async (id) => { const record = await get(id); return { ...record, submission: { ...record.submission, captureId: "another-capture" } }; };
  assert.equal((await h.service.registerLocal(h.local, "student")).reason, "capture_binding_mismatch");
  assert.equal(await h.repository.transaction((tx) => tx.getLocal(binding)), null);
});

test("ACK retry reloads current asset state after file I/O and does not acknowledge a concurrently deleted image", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const request = await h.request(); const ack = await h.upload(request.requestId);
  const read = h.ports.blobs.read;
  h.ports.blobs.read = async (descriptor) => {
    const bytes = await read(descriptor);
    await h.repository.transaction((tx) => {
      const record = tx.getAsset(ack.assetId); tx.putAsset({ ...record, asset: { ...record.asset, storageStatus: "deleted" } });
    });
    await h.blobs.remove(descriptor.storageKey);
    return bytes;
  };
  assert.equal((await h.service.upload(scope, request.requestId, picture, "student")).reason, "asset_unavailable");
});

for (const operation of ["upload", "read", "retry", "reuse", "poll", "upload-start"]) {
  test(`expiry advances during authority query: ${operation} checks current time after awaits`, async (t) => {
    const h = await evidenceHarness(t); await h.register(); const request = await h.request();
    let assetAck = null, pending = null;
    if (operation === "reuse") pending = await h.request({ requestKey: "pending-before-first-upload" });
    if (["read", "retry", "reuse"].includes(operation)) assetAck = await h.upload(request.requestId);
    let calls = 0, consumed = 0;
    const end = ["read", "retry"].includes(operation) ? assetAck.serverExpiresAt : request.expiresAt;
    h.state.now = new Date(Date.parse(end) - 1000).toISOString();
    h.ports.selections.contains = async () => {
      calls++;
      if (calls === (["poll", "upload-start"].includes(operation) ? 1 : 2)) h.state.now = end;
      return true;
    };
    async function* stream() { consumed++; yield picture; }
    if (operation === "read") assert.equal((await h.read(assetAck.assetId)).reason, "asset_unavailable");
    else if (operation === "reuse") {
      const result = await h.request({ requestKey: "pending-before-first-upload" });
      assert.equal(result.requestId, pending.requestId); assert.equal(result.status, "expired");
    } else if (operation === "poll") assert.deepEqual(value(await h.service.poll(scope, "student")), []);
    else {
      const result = await h.service.upload(scope, request.requestId, stream(), "student");
      assert.equal(result.reason, operation === "retry" ? "asset_unavailable" : "request_expired");
      if (operation === "upload-start") { assert.equal(consumed, 0); assert.equal(h.state.puts, 0); }
      if (operation === "upload") assert.equal((await h.repository.transaction((tx) => tx.listAssets(binding))).length, 0);
    }
  });
}

test("overlapping report selections poll one photo and attach the stored asset to every remaining request", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const first = await h.request();
  const second = await h.request({ requestKey: "overlapping-report", usage: { ...usage, targetRef: { ...usage.targetRef, revision: 2 } } });
  const pending = value(await h.service.poll(scope, "student")); assert.equal(pending.length, 1);
  const ack = await h.upload(pending[0].requestId);
  assert.deepEqual(value(await h.service.poll(scope, "student")), []);
  for (const request of [first, second]) {
    const current = await stored(h, request.requestId);
    assert.equal(current.request.status, "ready"); assert.equal(current.request.assetId, ack.assetId);
  }
  assert.equal(h.state.puts, 1);
  const asset = await h.repository.transaction((tx) => tx.getAsset(ack.assetId));
  assert.equal(asset.asset.usageRefs.length, 2);
});

test("a previously queued second selection reuses the first asset without consuming another upload body", async (t) => {
  const h = await evidenceHarness(t); await h.register(); const first = await h.request();
  const second = await h.request({ requestKey: "queued-second-report", usage: { ...usage, targetRef: { ...usage.targetRef, revision: 2 } } });
  const ack = await h.upload(first.requestId); let consumed = 0;
  async function* unexpectedBody() { consumed++; yield picture; }
  const retry = value(await h.service.upload(scope, second.requestId, unexpectedBody(), "student"));
  assert.equal(retry.assetId, ack.assetId); assert.equal(consumed, 0); assert.equal(h.state.puts, 1);
});
