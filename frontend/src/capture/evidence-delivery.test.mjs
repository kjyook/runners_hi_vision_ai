import test from "node:test";
import assert from "node:assert/strict";
import { StudentEvidenceController } from "./evidence-controller.ts";
import { createStudentEvidenceTransport } from "./evidence-transport.ts";
import { CookieJsonError } from "../shared/cookie-json.ts";

const owner = { facilityId: "facility", studentId: "student", deviceId: "device" };
const before = "2026-11-07T01:00:00.000Z", deadline = "2026-11-07T02:00:00.000Z";
const request = { ...owner, schemaVersion: 1, requestId: "request", captureId: "capture", evidenceId: "evidence",
  expectedHash: "a".repeat(64), byteSize: 3, mimeType: "image/png", capturedAt: before, captureTimeTrust: "verified",
  requesterScope: { kind: "service_job", facilityId: owner.facilityId, studentId: owner.studentId, jobId: "job" },
  purpose: "report_evidence", targetRef: { kind: "report", reportId: "report", revision: 1 },
  requestedAt: before, expiresAt: deadline, status: "waiting_device", assetId: null };
const ack = { requestId: request.requestId, assetId: "asset", contentHash: request.expectedHash,
  storedAt: before, serverExpiresAt: "2026-11-14T01:00:00.000Z" };
const bytes = Uint8Array.of(1, 2, 3);
const csrf = { headerName: "X-CSRF-TOKEN", token: "test" };
const signal = new globalThis.AbortController().signal;
const response = (value, status = 200) => globalThis.Response.json(value, { status });
const ok = value => response({ status: "ok", value });

test("poll and receipt send only identifiers, upload sends selected bytes using the same cookie/CSRF client", async () => {
  const calls = [];
  const transport = createStudentEvidenceTransport({ fetch: async (path, init) => {
    calls.push([path,init]);
    if (path.endsWith("/csrf")) return response(csrf);
    if (path.endsWith("/requests")) return ok([request]);
    if (path.endsWith("/receipt")) return response({ status: "unavailable", reason: "receipt_pending" },409);
    return ok(ack);
  } });
  assert.deepEqual(await transport.poll(owner,signal),[request]);
  assert.equal(await transport.receipt(request,signal),null);
  assert.deepEqual(await transport.upload(request,bytes,signal),ack);
  const [,poll,,receipt,,upload] = calls;
  assert.deepEqual(JSON.parse(poll[1].body),owner);
  assert.deepEqual(JSON.parse(receipt[1].body),{ ...owner, requestId: request.requestId });
  assert.equal(upload[0],"/api/evidence/content");
  assert.equal(upload[1].headers.get("X-RHV-Evidence-Request"),request.requestId);
  assert.equal(upload[1].headers.get("X-RHV-Device"),owner.deviceId);
  assert.equal(upload[1].headers.get("X-CSRF-TOKEN"),csrf.token);
  assert.equal(upload[1].headers.get("Content-Type"),request.mimeType);
  assert.equal(upload[1].credentials,"same-origin");
  assert.equal(upload[1].redirect,"error");
  assert.deepEqual(new Uint8Array(await upload[1].body.arrayBuffer()),bytes);
});

test("foreign selected records, duplicate IDs, mismatched ACK and wrong upload lengths fail closed", async () => {
  let payload = [{ ...request, deviceId: "foreign" }];
  let calls = 0;
  const transport = createStudentEvidenceTransport({ fetch: async (path) => {
    calls++;
    return path.endsWith("/csrf") ? response(csrf) : ok(payload);
  } });
  await assert.rejects(transport.poll(owner,signal),{ code: "invalid_response" });
  payload = [request,request];
  await assert.rejects(transport.poll(owner,signal),{ code: "invalid_response" });
  payload = { ...ack, contentHash: "b".repeat(64) };
  await assert.rejects(transport.upload(request,bytes,signal),{ code: "invalid_response" });
  const prior = calls;
  await assert.rejects(transport.upload(request,Uint8Array.of(1),signal),{ code: "invalid_input" });
  assert.equal(calls,prior);
});

function controllerFixture() {
  const state = { grant: { owner: { ...owner, accountId: "account" }, epoch: "epoch" },
    online: true, now: Date.parse(before), polls: 0, reads: 0, uploads: 0, ready: false, cancelCalls: 0 };
  const transport = {
    async poll() { state.polls++; return state.ready ? [] : [globalThis.structuredClone(request)]; },
    async receipt() { return state.ready ? ack : null; },
    async upload() { state.uploads++; return ack; },
    cancelPending() { state.cancelCalls++; },
  };
  const controller = new StudentEvidenceController({ transport, currentGrant: () => state.grant,
    online: () => state.online, now: () => state.now });
  const store = {
    async read(selection,consume,signal) {
      state.reads++;
      assert.equal(await controller.authorizeRequest(selection),true);
      assert.equal(await controller.authorizeRequest({ ...selection, expectedHash: "b".repeat(64) }),false);
      try { await consume(bytes,signal); return { status: "consumed" }; }
      catch { return { status: "failed", reason: "transfer_failed" }; }
    },
  };
  return { state, transport, controller, store };
}

test("an ACK lost after commit is recovered on reconnect with one local read and one binary upload", async () => {
  const { state, transport, controller, store } = controllerFixture();
  transport.upload = async () => {
    state.uploads++;
    state.ready = true;
    throw new CookieJsonError("network_error");
  };
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "pending" }]);
  state.online = false;
  assert.deepEqual(await controller.flush(store),[]);
  assert.equal(state.polls,1);
  state.online = true;
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "stored", ack }]);
  assert.equal(state.reads,1);
  assert.equal(state.uploads,1);
  assert.equal(await controller.authorizeRequest(request),false);
});

test("missing local file, deadline and changed authority prevent binary upload", async () => {
  const { state, controller, store } = controllerFixture();
  const missing = { read: async () => ({ status: "failed", reason: "missing" }) };
  assert.deepEqual(await controller.flush(missing),[{ requestId: request.requestId, status: "local_unavailable", evidenceId: request.evidenceId, reason: "missing" }]);
  state.now = Date.parse(deadline);
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "unavailable" }]);
  state.now = Date.parse(before);
  assert.deepEqual(await controller.flush({ read: async (selection,consume,signal) => {
    state.grant = { ...state.grant, epoch: "new-session" };
    assert.equal(await controller.authorizeRequest(selection),false);
    await assert.rejects(consume(bytes,signal),{ code: "aborted" });
    return { status: "failed", reason: "unauthorized" };
  } }),[]);
  assert.equal(state.uploads,0);
  assert.equal(state.reads,0);
});

test("cancel interrupts the old poll before a new session can read a file", async () => {
  const { state, controller, transport, store } = controllerFixture();
  let release;
  transport.poll = async (_owner,signal) => {
    await new Promise(resolve => { release = resolve; });
    assert.equal(signal.aborted,true);
    return [request];
  };
  const old = controller.flush(store);
  controller.cancelPending();
  release();
  assert.deepEqual(await old,[]);
  assert.equal(state.reads,0);
  assert.equal(state.cancelCalls,1);
});

test("a recovered ACK reaches the caller before another poll can fail", async () => {
  const { state, transport, controller, store } = controllerFixture();
  transport.upload = async () => {
    state.uploads++;
    state.ready = true;
    throw new CookieJsonError("network_error");
  };
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "pending" }]);
  transport.poll = async () => { throw new CookieJsonError("network_error"); };
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "stored", ack }]);
  await assert.rejects(controller.flush(store),{ code: "network_error" });
  assert.equal(state.uploads,1);
});

test("an interrupted file lease preserves the upload receipt even while its promise is settling", async () => {
  const { state, transport, controller, store } = controllerFixture();
  const next = { ...request, requestId: "next-request", evidenceId: "next-evidence" };
  transport.poll = async () => [request,next];
  let rejectUpload;
  transport.upload = async () => {
    state.uploads++;
    state.ready = true;
    return new Promise((_,reject) => { rejectUpload = reject; });
  };
  const interrupted = {
    async read(selection,consume,signal) {
      assert.equal(selection.requestId,request.requestId);
      void consume(bytes,signal).catch(() => {});
      return { status: "failed", reason: "request_expired" };
    },
  };
  assert.deepEqual(await controller.flush(interrupted),[{ requestId: request.requestId, status: "pending" }]);
  rejectUpload(new CookieJsonError("aborted"));
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "stored", ack }]);
  assert.equal(state.uploads,1);
});

test("a confirmed upload is returned before another selected request starts", async () => {
  const { state, transport, controller, store } = controllerFixture();
  const next = { ...request, requestId: "next-request", evidenceId: "next-evidence" };
  transport.poll = async () => [request,next];
  transport.receipt = async selection => {
    if (selection.requestId === next.requestId) throw new CookieJsonError("network_error");
    return null;
  };
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "stored", ack }]);
  assert.equal(state.uploads,1);
});

test("a pending receipt remains recoverable when the server commits before the next poll", async () => {
  const { state, transport, controller, store } = controllerFixture();
  transport.upload = async () => {
    state.uploads++;
    throw new CookieJsonError("network_error");
  };
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "pending" }]);
  transport.poll = async () => {
    state.ready = true;
    return [{ ...request, requestId: "other-request", evidenceId: "other-evidence" }];
  };
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "pending" }]);
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "stored", ack }]);
  assert.equal(state.reads,1);
  assert.equal(state.uploads,1);
});

test("a polled pending ID can retry its upload when the original did not commit", async () => {
  const { state, transport, controller, store } = controllerFixture();
  transport.upload = async selection => {
    assert.equal(selection.requestId,request.requestId);
    if (++state.uploads === 1) throw new CookieJsonError("network_error");
    return ack;
  };
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "pending" }]);
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "stored", ack }]);
  assert.equal(state.uploads,2);
});

test("a revoked receipt surfaces denial and lets a later poll check the current selection", async () => {
  const { state, transport, controller, store } = controllerFixture();
  transport.upload = async () => {
    state.uploads++;
    throw new CookieJsonError("network_error");
  };
  assert.deepEqual(await controller.flush(store),[{ requestId: request.requestId, status: "pending" }]);
  transport.receipt = async () => { throw new CookieJsonError("unauthorized",403); };
  await assert.rejects(controller.flush(store),{ code: "unauthorized" });
  transport.poll = async () => [];
  assert.deepEqual(await controller.flush(store),[]);
  assert.equal(state.uploads,1);
});
