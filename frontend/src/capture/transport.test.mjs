import assert from "node:assert/strict";
import test from "node:test";
import { createCaptureCookieTransport } from "./transport.ts";

const { Response, AbortController, ReadableStream, TextEncoder } = globalThis;
const now = "2026-11-04T03:00:00.000Z", later = "2026-11-04T03:05:00.000Z";
const clone = value => JSON.parse(JSON.stringify(value));
const json = (value, status = 200) => new Response(JSON.stringify(value), { status, headers: { "Content-Type": "application/json" } });
const csrf = () => json({ headerName: "X-CSRF-TOKEN", token: "fixture-token" });
const signal = () => new AbortController().signal;
const scope = { facilityId: "facility", studentId: "student", deviceId: "device" };
const issue = { schemaVersion: 1, requestId: "issue-r", ...scope, sessionId: "session", sessionRevision: 1, clientInstanceId: "tab" };
const binding = { schemaVersion: 1, captureStreamId: "stream", bindingRevision: "binding-v1", ...scope,
  sessionId: "session", sessionRevision: 1, clientInstanceId: "tab", issuedAt: now, validUntil: later };
const issued = { status: "issued", requestId: issue.requestId, binding, observedAt: now, usable: true };
const probe = { schemaVersion: 1, requestId: "probe-r", ...scope, captureStreamId: "stream", clientClockGeneration: "axis", clientSentWallAt: now, clientSentMonoMs: 10 };
const challenge = { schemaVersion: 1, requestId: probe.requestId, challengeId: "challenge", captureStreamId: "stream", clientClockGeneration: "axis",
  serverReceivedAt: now, serverSentAt: now, expiresAt: "2026-11-04T03:00:30.000Z", nonce: "A".repeat(43) };
const probed = { status: "issued", challenge, observedAt: now, usable: true };
const commit = { schemaVersion: 1, requestId: "commit-r", ...scope, captureStreamId: "stream", challengeId: "challenge", nonce: challenge.nonce,
  clientClockGeneration: "axis", clientReceivedWallAt: now, clientReceivedMonoMs: 11.5 };
const measurement = { schemaVersion: 1, clockSyncId: "clock-sync", captureStreamId: "stream", clientClockGeneration: "axis", clientReceivedMonoMs: 11.5,
  estimatedServerAtClientReceive: now, uncertaintyMs: 2, validFrom: now, validUntil: later, policyVersion: "clock-v1", maxDriftPpm: 100 };
const committed = { status: "recorded", requestId: commit.requestId, measurement, observedAt: now, usable: true };
const capture = { schemaVersion: 1, captureId: "capture", captureSequence: 0, ...scope, sessionId: "session", capturedAt: "2026-11-04T03:00:10.000Z",
  captureStreamId: "stream", capturePurpose: "study_analysis", samplingPolicyVersion: "sampling-v1", analysisScheduleVersion: "schedule-v1", analysisSlotId: "slot-0",
  analysisEligibility: "eligible", clockSyncId: "clock-sync", clockUncertaintyMs: 3.25, targetScope: "assigned_study_place", imageRef: { evidenceId: "evidence", contentHash: "c".repeat(64) } };
const stored = { submission: capture, receivedAt: "2026-11-04T03:00:20.000Z", associationStatus: "matched", assignmentRevision: "binding-v1", timeTrust: "verified" };
const captured = { status: "accepted", record: stored };
const observation = { schemaVersion: 1, observationId: "analysis", captureId: "capture", analysisRevision: 1, analyzedAt: "2026-11-04T03:00:11.000Z", inferenceStatus: "success",
  factors: { person_visible: "yes", phone_interaction: "no", head_down: "yes", reading_or_writing: "yes", desk_resting: "no" }, failureReason: null,
  model: { modelId: "model-v1", modelArtifactSha256: "d".repeat(64), preprocessVersion: "preprocess-v1", decisionPolicyHash: "e".repeat(64) }, focus: null };
const analysis = { scope, submission: observation };
const analyzed = { status: "accepted", record: { scope, revision: { submission: observation, receivedAt: "2026-11-04T03:00:12.000Z", compatibility: "unverified" }, captureLink: "pending_capture", captureReceivedAt: null } };
const routes = [
  ["issue", "/api/observations/capture-streams", issue, issued, 200],
  ["probe", "/api/observations/clock/probe", probe, probed, 200],
  ["commit", "/api/observations/clock/commit", commit, committed, 200],
  ["capture", "/api/observations/captures", capture, captured, 201],
  ["analysis", "/api/observations/analyses", analysis, analyzed, 201],
];
const options = (body, status = 200) => ({ fetch: async path => path.endsWith("/csrf") ? csrf() : json(body, status) });
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; };

test("all actual routes use same-origin cookies and CSRF without sending an image or a bearer token", async () => {
  for (const [method, route, request, reply, status] of routes) {
    const calls = [];
    const transport = createCaptureCookieTransport({ fetch: async (path, init) => { calls.push([path, init]); return path.endsWith("/csrf") ? csrf() : json(reply, status); } });
    assert.equal(calls.length, 0);
    assert.deepEqual(await transport[method](request, signal()), reply);
    assert.equal(calls.length, 2);assert.equal(calls[1][0], route);
    const init = calls[1][1];assert.equal(init.method, "POST");assert.equal(init.credentials, "same-origin");assert.equal(init.mode, "same-origin");
    assert.equal(init.cache, "no-store");assert.equal(init.redirect, "error");assert.equal(init.headers["X-CSRF-TOKEN"], "fixture-token");
    assert.equal(init.headers.Authorization, undefined);assert.deepEqual(JSON.parse(init.body), request);
    assert.equal("imageBytes" in JSON.parse(init.body), false);assert.equal("localPath" in JSON.parse(init.body), false);
  }
});
test("invalid or non-JSON input is rejected before CSRF and does not invoke accessors", async () => {
  let calls = 0, getters = 0;
  const transport = createCaptureCookieTransport({ fetch: async () => { calls++; throw new Error("must not call"); } });
  for (const [method, , request] of routes) {
    for (const bad of [null, [], { ...request, private: "hidden" }])
      assert.deepEqual(await transport[method](bad, signal()), { status: "rejected", reason: "invalid_payload" });
  }
  const accessor = clone(capture);Object.defineProperty(accessor, "captureId", { enumerable: true, get() { getters++; return "capture"; } });
  const hidden = clone(capture);Object.defineProperty(hidden, "hidden", { value: "private" });
  const symbol = clone(capture);symbol[Symbol("private")] = "private";
  const cyclic = clone(capture);cyclic.imageRef = cyclic;
  for (const input of [accessor, hidden, symbol, cyclic, { ...capture, clockUncertaintyMs: Infinity }])
    assert.equal((await transport.capture(input, signal())).reason, "invalid_payload");
  assert.equal(getters, 0);assert.equal(calls, 0);
});
test("nested original metadata is frozen before waiting for CSRF", async () => {
  const gate = deferred();const input = clone(capture);let sent;
  const transport = createCaptureCookieTransport({ fetch: async (path, init) => {
    if (path.endsWith("/csrf")) return gate.promise;
    sent = JSON.parse(init.body);return json(captured, 201);
  } });
  const pending = transport.capture(input, signal());input.captureId = "other";input.imageRef.contentHash = "f".repeat(64);gate.resolve(csrf());
  assert.deepEqual(await pending, captured);assert.deepEqual(sent, capture);
});
test("stream ACK request, owner, writer and revision must match the complete original request", async () => {
  for (const field of ["facilityId", "studentId", "deviceId", "sessionId", "sessionRevision", "clientInstanceId"]) {
    const reply = clone(issued);reply.binding[field] = field === "sessionRevision" ? 2 : "other";
    await assert.rejects(createCaptureCookieTransport(options(reply)).issue(issue, signal()), { code: "invalid_response" });
  }
  await assert.rejects(createCaptureCookieTransport(options({ ...issued, requestId: "other" })).issue(issue, signal()), { code: "invalid_response" });
  const ended = { ...issued, status: "duplicate", observedAt: later, usable: false };
  assert.deepEqual(await createCaptureCookieTransport(options(ended)).issue(issue, signal()), ended);
});
test("probe and commit ACKs cannot cross request, stream, generation or client receipt", async () => {
  for (const field of ["requestId", "captureStreamId", "clientClockGeneration"]) {
    const reply = clone(probed);reply.challenge[field] = "other";
    await assert.rejects(createCaptureCookieTransport(options(reply)).probe(probe, signal()), { code: "invalid_response" });
  }
  for (const field of ["captureStreamId", "clientClockGeneration", "clientReceivedMonoMs"]) {
    const reply = clone(committed);reply.measurement[field] = field === "clientReceivedMonoMs" ? 12.5 : "other";
    await assert.rejects(createCaptureCookieTransport(options(reply)).commit(commit, signal()), { code: "invalid_response" });
  }
  await assert.rejects(createCaptureCookieTransport(options({ ...committed, requestId: "other" })).commit(commit, signal()), { code: "invalid_response" });
});
test("capture ACK content is exact including hash, policy, sequence and fractional clock uncertainty", async () => {
  for (const change of [
    value => { value.captureSequence = 1; }, value => { value.clockUncertaintyMs = 3.5; },
    value => { value.samplingPolicyVersion = "changed-v1"; }, value => { value.imageRef.contentHash = "a".repeat(64); },
    value => { value.studentId = "other"; }, value => { value.capturedAt = "2026-11-04T03:00:10.001Z"; },
  ]) {
    const reply = clone(captured);change(reply.record.submission);
    await assert.rejects(createCaptureCookieTransport(options(reply, 201)).capture(capture, signal()), { code: "invalid_response" });
  }
  const duplicate = { ...captured, status: "duplicate" };
  assert.deepEqual(await createCaptureCookieTransport(options(duplicate)).capture(capture, signal()), duplicate);
});
test("analysis duplicate may ACK a canonical alias ID but no other content or owner may change", async () => {
  const reply = clone(analyzed);reply.status = "duplicate";reply.record.revision.submission.observationId = "canonical";
  reply.record.captureLink = "linked";reply.record.captureReceivedAt = stored.receivedAt;
  assert.deepEqual(await createCaptureCookieTransport(options(reply)).analysis(analysis, signal()), reply);
  await assert.rejects(createCaptureCookieTransport(options({ ...reply, status: "accepted" }, 201)).analysis(analysis, signal()), { code: "invalid_response" });
  for (const change of [
    value => { value.record.scope.studentId = "other"; },value => { value.record.revision.submission.analysisRevision = 2; },
    value => { value.record.revision.submission.captureId = "other"; },value => { value.record.revision.submission.model.modelArtifactSha256 = "a".repeat(64); },
    value => { value.record.revision.submission.factors.head_down = "no"; },value => { value.record.revision.submission.analyzedAt = now; },
  ]) {
    const changed = clone(reply);change(changed);
    await assert.rejects(createCaptureCookieTransport(options(changed)).analysis(analysis, signal()), { code: "invalid_response" });
  }
});
test("success/failure HTTP statuses are strict and errors cannot be mistaken for an ACK", async () => {
  for (const [method, , request, reply, success] of routes) {
    for (const status of [200, 201, 400, 401, 403, 409, 413, 415, 503].filter(value => value !== success))
      await assert.rejects(createCaptureCookieTransport(options(reply, status))[method](request, signal()), { code: "invalid_response" });
    for (const status of [400, 413, 415])assert.deepEqual(await createCaptureCookieTransport(options({ status: "rejected", reason: "invalid_payload" }, status))[method](request, signal()), { status: "rejected", reason: "invalid_payload" });
    for (const [body, status] of [[{ status: "rejected", reason: "unauthorized" }, 403], [{ status: "retryable_error", reason: "dependency_failure" }, 503], [{ status: "conflict", reason: method === "issue" ? "revision_conflict" : "identity_conflict" }, 409]])
      assert.deepEqual(await createCaptureCookieTransport(options(body, status))[method](request, signal()), body);
  }
});
test("authentication and service security envelopes map separately from CSRF rejection", async () => {
  for (const [status, code, reason] of [[401, "unauthenticated", "unauthorized"], [403, "forbidden", "unauthorized"], [503, "temporarily_unavailable", "dependency_failure"]]) {
    for (const duringCsrf of [false, true]) {
      const transport = createCaptureCookieTransport({ fetch: async path => path.endsWith("/csrf") && !duringCsrf ? csrf() : json({ code }, status) });
      assert.equal((await transport.capture(capture, signal())).reason, reason);
    }
  }
  for (const duringCsrf of [false, true])await assert.rejects(createCaptureCookieTransport({ fetch: async path => path.endsWith("/csrf") && !duringCsrf ? csrf() : json({ code: "csrf_rejected" }, 403) }).capture(capture, signal()), { code: "csrf_rejected", status: 403 });
  for (const [body, status] of [[{ code: "unauthenticated" }, 403], [{ code: "forbidden", secret: "private" }, 403], [{ code: ["forbidden"] }, 403]])
    await assert.rejects(createCaptureCookieTransport(options(body, status)).capture(capture, signal()), { code: "invalid_response" });
});
test("clock terminal measurement rejection is a 400 receipt, not an invalid response or a retry", async () => {
  const invalid = { status: "rejected", reason: "invalid_measurement" };
  assert.deepEqual(await createCaptureCookieTransport(options(invalid, 400)).commit(commit, signal()), invalid);
  await assert.rejects(createCaptureCookieTransport(options(invalid, 403)).commit(commit, signal()), { code: "invalid_response" });
  await assert.rejects(createCaptureCookieTransport(options(invalid, 413)).commit(commit, signal()), { code: "invalid_response" });
  const inactive = { status: "conflict", reason: "stream_inactive" };
  assert.deepEqual(await createCaptureCookieTransport(options(inactive, 409)).commit(commit, signal()), inactive);
});
test("successful protocol and metadata results are detached and deeply immutable", async () => {
  for (const [method, , request, reply, status] of routes) {
    const result = await createCaptureCookieTransport(options(reply, status))[method](request, signal());
    const nested = result.binding ?? result.challenge ?? result.measurement ?? result.record;
    assert.ok(Object.isFrozen(result));assert.ok(Object.isFrozen(nested));
    assert.throws(() => { nested.private = "bad"; }, TypeError);
    if (result.record?.revision)assert.ok(Object.isFrozen(result.record.revision.submission.model));
    if (result.record?.submission)assert.ok(Object.isFrozen(result.record.submission.imageRef));
  }
});
test("malformed bodies and hostile errors expose only sanitized transport codes", async () => {
  for (const response of [new Response("not-json", { headers: { "Content-Type": "application/json" } }), new Response("<secret>SQL</secret>", { headers: { "Content-Type": "text/html" } }),
    new Response(new Uint8Array([255]), { headers: { "Content-Type": "application/json" } }), json({ status: "accepted", record: { private: "SQL" } }, 201)]) {
    const transport = createCaptureCookieTransport({ fetch: async path => path.endsWith("/csrf") ? csrf() : response });
    await assert.rejects(transport.capture(capture, signal()), error => error.code === "invalid_response" && error.message === "invalid_response");
  }
  await assert.rejects(createCaptureCookieTransport({ fetch: async () => { throw new Error("private-key-and-SQL"); } }).capture(capture, signal()), error => error.code === "network_error" && error.message === "network_error");
});
test("one deadline covers CSRF and a stalled response stream without implicit retry", async () => {
  for (const stage of ["csrf", "body"]) {
    let posts = 0, cancelled = false;
    const transport = createCaptureCookieTransport({ timeoutMs: 10, fetch: async (path) => {
      if (path.endsWith("/csrf")) return stage === "csrf" ? new Promise(() => {}) : csrf();
      posts++;return new Response(new ReadableStream({ start(controller) { controller.enqueue(new TextEncoder().encode("{")); }, cancel() { cancelled = true; } }), { status: 201, headers: { "Content-Type": "application/json" } });
    } });
    await assert.rejects(transport.capture(capture, signal()), { code: "timeout" });
    assert.equal(posts, stage === "body" ? 1 : 0);if (stage === "body")assert.equal(cancelled, true);
  }
});
test("cancel and abort cannot accept a late successful response or silently retry it", async () => {
  for (const explicitAbort of [false, true]) {
    const gate = deferred();let posts = 0;const controller = new AbortController();
    const transport = createCaptureCookieTransport({ fetch: async path => { if (path.endsWith("/csrf"))return csrf();posts++;return gate.promise; } });
    const pending = transport.capture(capture, controller.signal);
    await new Promise(resolve => globalThis.setTimeout(resolve, 0));
    if (explicitAbort)controller.abort();else transport.cancelPending();
    gate.resolve(json(captured, 201));await assert.rejects(pending, { code: "aborted" });assert.equal(posts, 1);
  }
});
