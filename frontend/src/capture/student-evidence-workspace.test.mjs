import test from "node:test";
import assert from "node:assert/strict";
import { Buffer } from "node:buffer";
import { createHash } from "node:crypto";
import { access, mkdtemp, readFile, rm, unlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createLocalPhotoStore } from "../../lib/capture/photo-store.ts";
import { openDeliveryStore } from "./delivery-store.ts";
import { createStudentEvidenceTransport, evidenceOwner } from "./evidence-transport.ts";
import { StudentEvidenceWorkspace } from "./student-evidence-workspace.ts";
import { createDeliveryIdbFixture } from "./test-support/delivery-idb-fixture.mjs";

const start = Date.parse("2026-11-07T01:00:00.000Z");
const day = 86_400_000;
const at = time => new Date(time).toISOString();
const owner = { facilityId: "facility", studentId: "student", deviceId: "device" };
const deliveryOwner = { ...owner, accountId: "account" };
const bytes = new Uint8Array(Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQAAAABJRU5ErkJggg==","base64"));
const hash = createHash("sha256").update(bytes).digest("hex");
const capture = { schemaVersion: 1, ...owner, sessionId: "session", captureId: "capture", captureSequence: 1,
  capturedAt: at(start), captureStreamId: "stream", capturePurpose: "study_analysis", samplingPolicyVersion: "capture-v1",
  analysisScheduleVersion: null, analysisSlotId: null, analysisEligibility: "eligible", clockSyncId: null,
  clockUncertaintyMs: null, targetScope: "assigned_study_place", imageRef: { evidenceId: "evidence", contentHash: hash } };
const analysis = { scope: owner, submission: { schemaVersion: 1, observationId: "observation", captureId: "capture",
  analysisRevision: 1, analyzedAt: at(start), inferenceStatus: "success",
  factors: { person_visible: "yes", phone_interaction: "no", head_down: "no", reading_or_writing: "yes", desk_resting: "no" },
  failureReason: null, model: { modelId: "model-v1", modelArtifactSha256: "a".repeat(64), preprocessVersion: "preprocess-v1",
    decisionPolicyHash: "b".repeat(64) }, focus: null } };
const ref = { schemaVersion: 1, ...owner, captureId: capture.captureId, evidenceId: capture.imageRef.evidenceId,
  contentHash: hash, capturedAt: capture.capturedAt, captureTimeTrust: "unverified",
  retentionAnchor: { startedAt: at(start), basis: "device_storage", reason: "unverified_capture_time" },
  mimeType: "image/png", byteSize: bytes.length, localState: "stored", localExpiresAt: at(start+7*day),
  lastConfirmedAt: at(start), retentionPolicyVersion: "retention-v1" };
const request = { schemaVersion: 1, ...owner, requestId: "request", captureId: ref.captureId, evidenceId: ref.evidenceId,
  expectedHash: hash, capturedAt: ref.capturedAt, captureTimeTrust: ref.captureTimeTrust, mimeType: ref.mimeType, byteSize: ref.byteSize,
  requesterScope: { kind: "service_job", facilityId: owner.facilityId, studentId: owner.studentId, jobId: "selection-fixture" },
  purpose: "report_evidence", targetRef: { kind: "report", reportId: "report", revision: 1 },
  requestedAt: at(start), expiresAt: at(start+60_000), status: "waiting_device", assetId: null };
const ack = { requestId: request.requestId, assetId: "asset", contentHash: hash, storedAt: at(start), serverExpiresAt: at(start+7*day) };
const response = (body, status = 200) => globalThis.Response.json(body, { status });
const ok = value => response({ status: "ok", value });

async function fixture(t, { ackRetentionMs = 100_000, registrationLimit = 2 } = {}) {
  const state = { now: start, grant: { owner: deliveryOwner, epoch: "epoch-one" }, sessionScope: "signed-in-membership",
    online: true, selected: false, committed: false, failUpload: null, failRegister: false, fileReads: 0, missing: false, beforeFile: null,
    calls: [], storage: new Map(), registered: null, canonicalCaptures: new Map(), extraRows: [],
    filePath: null, lastPoll: [], request };
  const clock = { now: () => state.now };
  const idb = createDeliveryIdbFixture();
  const connections = [];
  const openDelivery = async () => {
    const store = await openDeliveryStore({ name: "workspace-fixture", factory: idb.factory, clock,
      policy: { maxRecords: 20, maxPayloadBytes: 200_000, maxAttempts: 4, retryDelayMs: 100,
        entryTtlMs: 100_000, ackRetentionMs, leaseMs: 5000 } });
    connections.push(store);
    return store;
  };
  t.after(() => connections.forEach(store => store.close()));
  state.delivery = await openDelivery();
  const open = ({ journal = state.storage, locks = { tryAcquire: async () => ({ release() {} }) }, onReceipt } = {}) => {
    const folder = { kind: "directory", queryPermission: async () => "granted",
      async getFileHandle() {
        if (state.filePath) {
          try { await access(state.filePath); }
          catch (error) {
            if (error.code !== "ENOENT") throw error;
            throw new globalThis.DOMException("unavailable", "NotFoundError");
          }
        }
        if (state.missing) throw new globalThis.DOMException("unavailable", "NotFoundError");
        return { kind: "file", async getFile() {
          state.fileReads++;
          await state.beforeFile?.();
          const content = state.filePath ? await readFile(state.filePath) : bytes;
          return new globalThis.File([content],"private-fixture.png",{ type: ref.mimeType });
        } };
      }, removeEntry: async () => {} };
    const index = {
      async get(id) { return id === ref.evidenceId ? globalThis.structuredClone(state.row) : null; },
      async list() { return globalThis.structuredClone([state.row,...state.extraRows]); },
      async getFolder() { return { folderId: "folder", owner, handle: folder }; },
      async put(row, revision) {
        if (state.row.revision !== revision) return false;
        state.row = row;
        return true;
      },
    };
    const transport = createStudentEvidenceTransport({ fetch: async (path, init) => {
      if (path.endsWith("/csrf")) return response({ headerName: "X-CSRF-TOKEN", token: "synthetic" });
      if (path.endsWith("/content")) {
        const id = init.headers.get("X-RHV-Evidence-Request");
        const sent = new Uint8Array(await init.body.arrayBuffer());
        state.calls.push(["upload",id,createHash("sha256").update(sent).digest("hex")]);
        assert.equal(id,request.requestId);
        assert.deepEqual(sent,bytes);
        if (state.failUpload !== "uncommitted") state.committed = true;
        if (state.failUpload) throw new Error("dropped response");
        return ok(ack);
      }
      const body = JSON.parse(init.body);
      if (path.endsWith("/local")) {
        state.calls.push(["register",body]);
        if (state.failRegister) return response({ status: "retryable_error", reason: "dependency_failure" },503);
        if (state.grant?.owner.accountId !== deliveryOwner.accountId)
          return response({ status: "rejected", reason: "device_not_authorized" },403);
        const canonical = state.canonicalCaptures.get(body.captureId);
        if (!canonical) return response({ status: "retryable_error", reason: "dependency_failure" },503);
        const source = canonical.submission;
        if (canonical.associationStatus !== "matched" || source.facilityId !== body.facilityId || source.studentId !== body.studentId
            || source.deviceId !== body.deviceId || source.imageRef?.evidenceId !== body.evidenceId
            || source.imageRef.contentHash !== body.contentHash)
          return response({ status: "rejected", reason: "not_authorized" },403);
        const previous = state.registered;
        if (previous?.evidenceId === body.evidenceId && previous.lastConfirmedAt > body.lastConfirmedAt)
          return ok(previous);
        state.registered = body;
        return ok(body);
      }
      if (path.endsWith("/requests")) {
        state.calls.push(["poll",body]);
        state.lastPoll = state.selected && state.registered?.localState === "stored" && !state.committed ? [state.request] : [];
        return ok(state.lastPoll);
      }
      assert.ok(path.endsWith("/receipt"));
      state.calls.push(["receipt",body.requestId]);
      assert.equal(body.requestId,request.requestId);
      const reply = state.committed ? ok(ack) : response({ status: "unavailable", reason: "receipt_pending" },409);
      await onReceipt?.();
      return reply;
    } });
    const workspace = new StudentEvidenceWorkspace({ delivery: state.delivery, photos: index, transport,
      currentGrant: () => state.grant, sessionScope: () => state.sessionScope, online: () => state.online,
      now: clock.now, registrationLimit, pendingStorage: {
        getItem: key => journal.get(key) ?? null,
        setItem: (key, value) => journal.set(key,value),
        removeItem: key => journal.delete(key),
      } });
    const local = createLocalPhotoStore({ index, locks, clock,
      currentOwner: () => state.grant ? evidenceOwner(state.grant.owner) : null, authorizeRequest: workspace.authorizeRequest,
      freeBytes: async () => 1_000_000 });
    return { workspace, local, tick: () => workspace.tick(local) };
  };
  state.row = { revision: 1, storedAt: at(start), sessionId: "session", folderId: "folder", fileName: `rhv-${hash}.png`,
    ref, policy: { version: "retention-v1", retentionDays: 7, maxLocalImageBytes: 100_000, minFreeBytes: 0,
      maxTransferGraceMs: 2000 }, lastFailure: null };
  state.open = open;
  state.restart = async () => { state.delivery.close(); state.delivery = await openDelivery(); return open(); };
  state.acknowledge = async (kind, receipt) => {
    const item = await state.delivery.claim(deliveryOwner,"lease");
    assert.equal(item.kind,kind);
    assert.equal(await state.delivery.settle(item.key,item.revision,"lease",{ kind: "acknowledged", receipt }),true);
  };
  state.captureAck = async (associationStatus = "matched", status = "accepted") => {
    await state.delivery.enqueue("capture",deliveryOwner,capture);
    const record = { submission: capture, receivedAt: at(start), associationStatus,
      assignmentRevision: associationStatus === "matched" ? "assignment" : null, timeTrust: "unverified" };
    state.canonicalCaptures.set(capture.captureId,record);
    await state.acknowledge("capture",{ status, record });
  };
  return state;
}

test("the capture ACK path ignores label ACKs and a selected poll is the sole byte-read path", async t => {
  const f = await fixture(t);
  const ui = f.open();
  f.selected = true;
  await f.delivery.enqueue("analysis",deliveryOwner,analysis);
  await f.acknowledge("analysis",{ status: "accepted", record: { scope: owner,
    revision: { submission: analysis.submission, receivedAt: at(start), compatibility: "unverified" },
    captureLink: "pending_capture", captureReceivedAt: null } });
  await f.delivery.enqueue("capture",deliveryOwner,capture);
  assert.equal((await ui.tick()).registered,0);
  assert.equal(f.fileReads,0);
  const unauthorized = await ui.local.read(request,async () => assert.fail("unexpected byte read"));
  assert.deepEqual(unauthorized,{ status: "failed", reason: "unauthorized" });
  await f.captureAck("matched","duplicate");
  f.selected = false;
  assert.equal((await ui.tick()).registered,1);
  assert.deepEqual(f.registered,ref);
  assert.equal(f.fileReads,0);
  f.selected = true;
  assert.deepEqual(await ui.tick(),{ registered: 0, stateUpdated: 0, registrationDeferred: false,
    outcomes: [{ status: "stored", requestId: request.requestId, ack }] });
  assert.equal(f.fileReads,1);
  assert.equal(f.storage.size,0);
  assert.deepEqual(f.calls.filter(([kind]) => kind === "upload"),[["upload",request.requestId,hash]]);
  assert.equal((await f.delivery.list(deliveryOwner)).filter(row => row.state === "acknowledged").length,2);
});

test("a stale pending receipt from another tab cannot trigger a second photo read or upload", async t => {
  const f = await fixture(t);
  const held = new Set();
  const locks = {
    async tryAcquire(key) {
      if (held.has(key)) return null;
      held.add(key);
      return { release: () => held.delete(key) };
    },
  };
  let reportPending;
  const pendingReceived = new Promise(resolve => { reportPending = resolve; });
  let releasePending;
  const staleResponse = new Promise(resolve => { releasePending = resolve; });
  const tabOne = f.open({ locks, journal: new Map() });
  const tabTwo = f.open({ locks, journal: new Map(), onReceipt: () => {
    if (f.committed) return;
    reportPending();
    return staleResponse;
  } });
  await f.captureAck();
  f.selected = true;

  const delayed = tabTwo.tick();
  await pendingReceived;
  try {
    assert.deepEqual((await tabOne.tick()).outcomes,[{ status: "stored", requestId: request.requestId, ack }]);
    assert.equal(held.size,0);
  } finally {
    releasePending();
  }
  assert.deepEqual((await delayed).outcomes,[{ status: "stored", requestId: request.requestId, ack }]);
  assert.equal(f.fileReads,1);
  assert.deepEqual(f.calls.filter(([kind]) => kind === "upload"),[["upload",request.requestId,hash]]);
});

test("unmatched capture and expired grants cannot register or access local bytes", async t => {
  const f = await fixture(t);
  await f.captureAck("unresolved");
  const ui = f.open();
  f.selected = true;
  assert.equal((await ui.tick()).registered,0);
  const calls = f.calls.length;
  f.grant = null;
  assert.deepEqual((await ui.tick()).outcomes,[]);
  assert.equal(f.calls.length,calls);
  assert.equal(f.fileReads,0);
});

test("metadata registration retries from the same committed capture ACK without changing delivery state", async t => {
  const f = await fixture(t);
  await f.captureAck();
  const original = await f.delivery.list(deliveryOwner);
  const ui = f.open();
  f.failRegister = true;
  assert.deepEqual(await ui.tick(),{ registered: 0, stateUpdated: 0, registrationDeferred: true, outcomes: [] });
  f.failRegister = false;
  assert.deepEqual(await ui.tick(),{ registered: 1, stateUpdated: 0, registrationDeferred: false, outcomes: [] });
  assert.equal(f.fileReads,0);
  assert.deepEqual(f.calls.filter(([kind]) => kind === "register"),[["register",ref],["register",ref]]);
  assert.deepEqual(await f.delivery.list(deliveryOwner),original);
});

test("registration resumes after zero-retention enqueue pruning, restart, and a long offline period", async t => {
  const f = await fixture(t,{ ackRetentionMs: 0 });
  await f.captureAck();
  const before = f.open();
  f.failRegister = true;
  assert.deepEqual(await before.tick(),{ registered: 0, stateUpdated: 0, registrationDeferred: true, outcomes: [] });
  // The production enqueue path may prune the capture ACK before evidence registration succeeds.
  await f.delivery.enqueue("analysis",deliveryOwner,analysis);
  assert.deepEqual((await f.delivery.list(deliveryOwner)).map(row => row.kind),["analysis"]);
  f.online = false;
  before.workspace.interrupt();
  f.now = start+3*day;
  const after = await f.restart();
  const offline = f.calls.length;
  assert.equal((await after.tick()).registered,0);
  assert.equal(f.calls.length,offline);

  f.online = true;
  assert.deepEqual(await after.tick(),{ registered: 0, stateUpdated: 0, registrationDeferred: true, outcomes: [] });
  assert.equal(f.registered,null);
  f.failRegister = false;
  assert.deepEqual(await after.tick(),{ registered: 1, stateUpdated: 0, registrationDeferred: false, outcomes: [] });
  assert.deepEqual(f.registered,ref);
  assert.equal((await after.tick()).registered,0);
  assert.equal(f.fileReads,0);
  assert.equal(f.calls.some(([kind]) => kind === "upload"),false);
});

test("a terminal capture without a local ACK can recover a committed server capture", async t => {
  const f = await fixture(t);
  await f.delivery.enqueue("capture",deliveryOwner,capture);
  const item = await f.delivery.claim(deliveryOwner,"lease");
  assert.equal(await f.delivery.settle(item.key,item.revision,"lease",{ kind: "failed", reason: "attempts_exhausted" }),true);
  f.canonicalCaptures.set(capture.captureId,{ associationStatus: "matched", submission: capture });
  const ui = f.open();
  assert.deepEqual(await ui.tick(),{ registered: 1, stateUpdated: 0, registrationDeferred: false, outcomes: [] });
  assert.deepEqual(f.registered,ref);
  assert.equal((await f.delivery.list(deliveryOwner))[0].state,"failed");
  assert.equal(f.fileReads,0);
});

test("fallback is bounded and skips foreign, expired-stored and never-stored originals before server calls", async t => {
  const f = await fixture(t,{ registrationLimit: 1 });
  f.now = start+day;
  const row = (captureId,evidenceId,fields = {}) => ({ ...f.row, ref: { ...ref, captureId, evidenceId, ...fields } });
  const old = at(start-6*day);
  const expired = row("expired","expired-photo",{ capturedAt: old, lastConfirmedAt: old, localExpiresAt: at(f.now),
    retentionAnchor: { ...ref.retentionAnchor, startedAt: old } });
  f.extraRows = [
    row("foreign-local","foreign-local-photo",{ studentId: "other-student" }),
    { ...expired, storedAt: old },
    { ...row("deleted","deleted-photo",{ localState: "deleted" }), storedAt: null },
    { ...row("unverified","unverified-photo"), lastFailure: "file_conflict" },
    row("foreign-canonical","foreign-canonical-photo"),
    row("wrong-hash","wrong-hash-photo"),
    row("valid","valid-photo"),
  ];
  for (const item of f.extraRows.slice(4)) {
    const local = item.ref;
    f.canonicalCaptures.set(local.captureId,{ associationStatus: "matched",
      submission: { ...capture, captureId: local.captureId,
        studentId: local.captureId === "foreign-canonical" ? "other-student" : owner.studentId,
        imageRef: { evidenceId: local.evidenceId, contentHash: local.captureId === "wrong-hash" ? "a".repeat(64) : hash } } });
  }
  const ui = f.open();
  for (const missingOrWrong of ["capture","foreign-canonical","wrong-hash"]) {
    const prior = f.calls.length;
    assert.deepEqual(await ui.tick(),{ registered: 0, stateUpdated: 0, registrationDeferred: true, outcomes: [] });
    assert.deepEqual(f.calls.slice(prior).filter(([kind]) => kind === "register").map(([,body]) => body.captureId),[missingOrWrong]);
    assert.equal(f.registered,null);
  }
  assert.deepEqual(await ui.tick(),{ registered: 1, stateUpdated: 0, registrationDeferred: false, outcomes: [] });
  assert.deepEqual(f.registered,f.extraRows.at(-1).ref);
  assert.deepEqual(f.calls.filter(([kind]) => kind === "register").map(([,body]) => body.captureId),
    ["capture","foreign-canonical","wrong-hash","valid"]);
  assert.equal(f.fileReads,0);
  assert.equal(f.calls.some(([kind]) => kind === "upload"),false);
});

test("reload reopens the metadata outbox and recovers a lost committed ACK without another byte read", async t => {
  const f = await fixture(t);
  await f.captureAck();
  const ui = f.open();
  f.selected = true;
  f.failUpload = "committed";
  assert.equal((await ui.tick()).outcomes[0].status,"pending");
  assert.equal(f.storage.size,1);
  assert.equal([...f.storage.values()][0].includes("private-fixture.png"),false);
  const afterReload = await f.restart();
  const first = f.calls.length;
  assert.deepEqual((await afterReload.tick()).outcomes,[{ status: "stored", requestId: request.requestId, ack }]);
  assert.deepEqual(f.calls.slice(first).map(([kind]) => kind),["register","receipt"]);
  assert.equal(f.fileReads,1);
  assert.equal(f.storage.size,0);
});

test("receipt-only recovery can confirm a commit and never polls or reads when the receipt is pending", async t => {
  for (const committed of [false,true]) {
    const f = await fixture(t);
    await f.captureAck();
    f.selected = true;
    f.failUpload = committed ? "committed" : "uncommitted";
    assert.equal((await f.open().tick()).outcomes[0].status,"pending");
    const afterReload = await f.restart();
    const first = f.calls.length;
    const result = await afterReload.workspace.tick({
      read: async () => assert.fail("receipt-only recovery must not read a photo"),
    }, { scanReferences: false, pollRequests: false, recoverReceipt: true });
    assert.deepEqual(result.outcomes,committed ? [{ status: "stored", requestId: request.requestId, ack }] : []);
    assert.deepEqual(f.calls.slice(first).map(([kind]) => kind),["receipt"]);
    assert.equal(f.fileReads,1);
    assert.equal(f.storage.size,committed ? 0 : 1);
    if (!committed) {
      const options = { scanReferences: false, pollRequests: false, recoverReceipt: true };
      const current = f.grant;
      f.grant = null;
      await afterReload.workspace.tick(afterReload.local,options);
      assert.equal(f.storage.size,1);
      f.grant = { owner: { ...deliveryOwner, accountId: "other-account" }, epoch: current.epoch };
      await afterReload.workspace.tick(afterReload.local,options);
      assert.equal(f.storage.size,0);
      assert.deepEqual(f.calls.slice(first).map(([kind]) => kind),["receipt"]);
    }
  }
});

test("offline and restart preserve only the same request and hash for an uncommitted retry", async t => {
  const f = await fixture(t);
  await f.captureAck();
  f.selected = true;
  f.failUpload = "uncommitted";
  const ui = f.open();
  assert.equal((await ui.tick()).outcomes[0].status,"pending");
  f.online = false;
  ui.workspace.interrupt();
  const afterReload = await f.restart();
  const first = f.calls.length;
  assert.deepEqual((await afterReload.tick()).outcomes,[]);
  assert.equal(f.calls.length,first);
  f.online = true;
  f.failUpload = null;
  f.request = { ...request, expectedHash: "b".repeat(64) };
  assert.deepEqual((await afterReload.tick()).outcomes,[]);
  assert.equal(f.fileReads,1);
  f.request = { ...request, expiresAt: at(start+120_000) };
  assert.deepEqual((await afterReload.tick()).outcomes,[]);
  assert.equal(f.fileReads,1);
  f.request = request;
  assert.equal((await afterReload.tick()).outcomes[0].status,"stored");
  assert.deepEqual(f.calls.filter(([kind]) => kind === "upload"),[["upload",request.requestId,hash],["upload",request.requestId,hash]]);
});

test("logout and membership change cancel the active lease and discard the old resume scope", async t => {
  const f = await fixture(t);
  await f.captureAck();
  f.selected = true;
  const ui = f.open();
  f.beforeFile = () => {
    f.grant = null;
    f.sessionScope = null;
    ui.workspace.reset();
  };
  assert.deepEqual((await ui.tick()).outcomes,[]);
  assert.equal(f.calls.some(([kind]) => kind === "upload"),false);
  assert.equal(f.storage.size,0);
  f.beforeFile = null;
  f.sessionScope = "second-membership";
  f.grant = { owner: { ...deliveryOwner, studentId: "other-student" }, epoch: "epoch-two" };
  f.selected = false;
  assert.equal((await ui.tick()).registered,0);
  assert.deepEqual(f.calls.at(-1),["poll",{ ...owner, studentId: "other-student" }]);
  assert.equal(f.fileReads,1);
});

test("a different account cannot recover a previous tab journal even with the same membership label", async t => {
  const f = await fixture(t);
  await f.captureAck();
  f.selected = true;
  f.failUpload = "committed";
  assert.equal((await f.open().tick()).outcomes[0].status,"pending");
  assert.equal(f.storage.size,1);
  f.grant = { owner: { ...deliveryOwner, accountId: "other-account" }, epoch: "epoch-two" };
  const other = await f.restart();
  const first = f.calls.length;
  assert.deepEqual(await other.tick(),{ registered: 0, stateUpdated: 0, registrationDeferred: true, outcomes: [] });
  assert.deepEqual(f.calls.slice(first).map(([kind]) => kind),["register","poll"]);
  assert.equal(f.fileReads,1);
  assert.equal(f.storage.size,0);
});

test("the local lease refuses expired originals and reports known missing state without sending bytes", async t => {
  const f = await fixture(t);
  await f.captureAck();
  f.selected = true;
  const ui = f.open();
  f.now = start+1;
  f.missing = true;
  assert.equal((await ui.tick()).outcomes[0].reason,"missing");
  assert.equal((await ui.tick()).stateUpdated,1);
  assert.equal(f.registered.localState,"missing");
  f.row = { ...f.row, revision: f.row.revision+1, ref };
  f.registered = ref; // Exercise the lease's expiry guard even if the server's view is stale.
  f.now = start+7*day;
  f.request = { ...request, requestedAt: at(f.now), expiresAt: at(f.now+60_000) };
  assert.equal((await ui.tick()).outcomes[0].reason,"expired");
  assert.equal(f.fileReads,0);
  assert.equal(f.calls.some(([kind]) => kind === "upload"),false);
});

test("physical removal after ACK pruning updates missing and suppresses the next selected poll", async t => {
  const f = await fixture(t,{ ackRetentionMs: 0 });
  const directory = await mkdtemp(join(tmpdir(),"workspace-original-"));
  t.after(() => rm(directory,{ recursive: true, force: true }));
  f.filePath = join(directory,"synthetic.png");
  await writeFile(f.filePath,bytes);
  await f.captureAck();
  const before = f.open();
  assert.equal((await before.tick()).registered,1);
  await f.delivery.enqueue("analysis",deliveryOwner,analysis);
  assert.deepEqual((await f.delivery.list(deliveryOwner)).map(row => row.kind),["analysis"]);
  await unlink(f.filePath);
  f.now = start+1;
  f.selected = true;
  const after = await f.restart();
  assert.equal((await after.tick()).outcomes[0].reason,"missing");
  assert.equal(f.row.ref.localState,"missing");
  assert.deepEqual(await after.tick(),{ registered: 0, stateUpdated: 1, registrationDeferred: false, outcomes: [] });
  assert.deepEqual(f.registered,{ ...ref, localState: "missing", lastConfirmedAt: at(f.now) });
  assert.deepEqual(f.lastPoll,[]);
  assert.equal(f.fileReads,0);
  assert.equal(f.calls.some(([kind]) => kind === "upload"),false);
});

test("an unconfirmed file state stays unavailable and a stale server response does not report success", async t => {
  const f = await fixture(t,{ ackRetentionMs: 0 });
  await f.captureAck();
  const ui = f.open();
  assert.equal((await ui.tick()).registered,1);
  await f.delivery.enqueue("analysis",deliveryOwner,analysis);
  f.now = start+2;
  f.selected = true;
  f.registered = { ...ref, localState: "missing", lastConfirmedAt: at(start+2) };
  f.row = { ...f.row, revision: 2, lastFailure: "file_conflict",
    ref: { ...ref, localState: "storage_error", lastConfirmedAt: at(start+1) } };
  assert.deepEqual(await ui.tick(),{ registered: 0, stateUpdated: 0, registrationDeferred: false, outcomes: [] });
  assert.equal(f.registered.localState,"missing");
  f.now = start+3;
  f.row = { ...f.row, revision: 3, ref: { ...f.row.ref, lastConfirmedAt: at(f.now) } };
  assert.deepEqual(await ui.tick(),{ registered: 0, stateUpdated: 1, registrationDeferred: false, outcomes: [] });
  assert.equal(f.registered.localState,"storage_error");
  f.now = start+4;
  f.row = { ...f.row, revision: 4, lastFailure: null,
    ref: { ...f.row.ref, localState: "deleted", lastConfirmedAt: at(f.now) } };
  assert.deepEqual(await ui.tick(),{ registered: 0, stateUpdated: 1, registrationDeferred: false, outcomes: [] });
  assert.equal(f.registered.localState,"deleted");
  assert.deepEqual(f.lastPoll,[]);
  assert.equal(f.fileReads,0);
});
