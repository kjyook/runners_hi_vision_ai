import assert from "node:assert/strict";
import test from "node:test";
import { createCapturePlanPolicyTransport } from "./plan-policy-transport.ts";

const { AbortController, Response, structuredClone } = globalThis;
const route = "/api/observations/capture-plan-policies";
const query = { schemaVersion: 1, requestId: "request-1", facilityId: "facility", studentId: "student", deviceId: "device", captureStreamId: "stream" };
const ready = { status: "ready", requestId: query.requestId, usable: true, observedAt: "2026-11-04T03:00:01.000Z", policy: {
  schemaVersion: 1, facilityId: "facility", studentId: "student", deviceId: "device", captureStreamId: "stream",
  policyReceiptId: "receipt", sessionId: "session", sessionRevision: 1, clientInstanceId: "tab", bindingRevision: "binding",
  settingsVersion: "settings-v1", policyHash: "a".repeat(64), issuedAt: "2026-11-04T03:00:00.000Z", validUntil: "2026-11-04T03:01:00.000Z",
  capture: { version: "capture-v1", analysisScheduleVersion: "analysis-v1", cadenceMs: 20000, maxLatenessMs: 500, frameTimeoutMs: 5000,
    processingTimeoutMs: 10000, mimeType: "image/jpeg", targetScope: "assigned_study_place" },
} };
const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
const csrf = () => json({ headerName: "X-CSRF-TOKEN", token: "fixture-token" });
const signal = () => new AbortController().signal;
const fixture = (body, status) => createCapturePlanPolicyTransport({ fetch: async path => path === "/api/auth/csrf" ? csrf() : json(body, status) });
function deferred() { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; }

test("only the fixed route receives immutable scoped metadata after CSRF, without identity headers", async () => {
  const calls = [], gate = deferred();
  const transport = createCapturePlanPolicyTransport({ fetch: async (path, init) => {
    calls.push([path, init]); return path === "/api/auth/csrf" ? gate.promise : json(ready);
  } });
  assert.equal(calls.length, 0);
  const input = { ...query }, pending = transport.prepare(input, signal());
  input.requestId = "mutated"; input.studentId = "foreign"; input.localPath = "hidden";
  gate.resolve(csrf());
  const result = await pending;
  assert.deepEqual(calls.map(([path, init]) => [path, init.method]), [["/api/auth/csrf", "GET"], [route, "POST"]]);
  const post = calls[1][1];
  assert.equal(post.credentials, "same-origin");
  assert.equal(post.cache, "no-store");
  assert.deepEqual(post.headers, { "Content-Type": "application/json", "X-CSRF-TOKEN": "fixture-token" });
  assert.deepEqual(JSON.parse(post.body), query);
  assert.deepEqual(result, ready);
  assert.ok(Object.isFrozen(result.policy.capture));
});

test("wrong HTTP status, request or scope cannot install or acknowledge a policy", async () => {
  for (const field of ["facilityId", "studentId", "deviceId", "captureStreamId"]) {
    const body = structuredClone(ready); body.policy[field] = "foreign";
    await assert.rejects(fixture(body, 200).prepare(query, signal()), { code: "invalid_response" });
  }
  const variants = [[ready, 503], [{ ...ready, requestId: "foreign" }, 200], [{ ...ready, extra: true }, 200],
    [{ status: "rejected", requestId: "foreign", reason: "stream_unavailable" }, 403],
    [{ status: "retryable_error", requestId: query.requestId, reason: "dependency_failure" }, 200]];
  for (const [body, status] of variants) await assert.rejects(fixture(body, status).prepare(query, signal()), { code: "invalid_response" });
});

test("domain outcomes and exact security errors have separate wire contracts", async () => {
  for (const [status, outcome, reason] of [[503, "unavailable", "settings_not_configured"], [409, "conflict", "idempotency_conflict"],
    [403, "rejected", "stream_unavailable"], [503, "retryable_error", "capacity_exceeded"]]) {
    const body = { status: outcome, requestId: query.requestId, reason };
    assert.deepEqual(await fixture(body, status).prepare(query, signal()), body);
  }
  for (const [code, ...statuses] of [["unauthenticated", 401], ["forbidden", 403], ["device_denied", 403], ["invalid_payload", 400, 413, 415],
    ["temporarily_unavailable", 503], ["csrf_rejected", 403]]) {
    for (const status of statuses) await assert.rejects(fixture({ code }, status).prepare(query, signal()), { code, status });
    await assert.rejects(fixture({ code }, 200).prepare(query, signal()), { code: "invalid_response" });
  }
  for (const body of [{ code: "device_denied", requestId: query.requestId }, { code: "__proto__" }, { code: ["device_denied"] }])
    await assert.rejects(fixture(body, 403).prepare(query, signal()), { code: "invalid_response" });
});

test("private/invalid input fails before fetch or accessors", async () => {
  let calls = 0, accesses = 0;
  const transport = createCapturePlanPolicyTransport({ fetch: async () => { calls++; throw new Error(); } });
  const accessor = { ...query };
  Object.defineProperty(accessor, "studentId", { enumerable: true, get() { accesses++; return query.studentId; } });
  const hidden = { ...query }; Object.defineProperty(hidden, "localPath", { value: "private" });
  for (const input of [null, accessor, hidden, { ...query, accountId: "foreign" }, { ...query, requestId: "path/like" }])
    await assert.rejects(transport.prepare(input, signal()), { code: "invalid_input" });
  assert.equal(calls, 0); assert.equal(accesses, 0);
});

test("caller abort and client cancellation both fence in-flight responses", async () => {
  for (const cancelTransport of [false, true]) {
    const entered = deferred(), gate = deferred(), owner = new AbortController();
    const transport = createCapturePlanPolicyTransport({ fetch: async (path, init) => {
      if (path === "/api/auth/csrf") return csrf();
      entered.resolve(init.signal); return gate.promise;
    } });
    const outcome = transport.prepare(query, owner.signal);
    const requestSignal = await entered.promise;
    if (cancelTransport) transport.cancelPending(); else owner.abort();
    assert.equal(requestSignal.aborted, true);
    const rejected = assert.rejects(outcome, { code: "aborted" });
    gate.resolve(json(ready)); await rejected;
  }
});
