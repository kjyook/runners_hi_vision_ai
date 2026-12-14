import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { CapturePlanPolicyController } from "./plan-policy-controller.ts";
import { CookieJsonError } from "../shared/cookie-json.ts";

const { structuredClone } = globalThis;
const base = Date.parse("2026-11-04T03:00:00.000Z"), at = ms => new Date(base + ms).toISOString();
const binding = { facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", sessionRevision: 1, clientInstanceId: "tab" };
const original = { accountId: "account", epoch: "auth-1", binding };
const stream = { schemaVersion: 1, ...binding, captureStreamId: "stream", bindingRevision: "binding", issuedAt: at(0), validUntil: at(1000) };
const capture = { version: "capture-v1", analysisScheduleVersion: "analysis-v1", cadenceMs: 20000, maxLatenessMs: 500,
  frameTimeoutMs: 5000, processingTimeoutMs: 10000, mimeType: "image/jpeg", targetScope: "assigned_study_place" };
function deferred() { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; }
function harness(t) {
  const calls = [];
  const h = { authority: structuredClone(original), stream: { ...stream }, mono: 100, axis: "axis-1", wallAt: at(86_400_000), cancels: 0, ids: 0, hooks: {} };
  h.normal = (request, observedAt = at(500)) => ({ status: "ready", requestId: request.requestId, observedAt, usable: true,
    policy: { ...h.stream, issuedAt: at(300), validUntil: at(1100), policyReceiptId: "receipt", policyHash: "a".repeat(64), settingsVersion: "settings-v1", capture: { ...capture } } });
  const transport = { async prepare(request, signal) {
    calls.push({ request, signal });
    return h.hooks.prepare ? h.hooks.prepare(request, signal) : h.normal(request);
  }, cancelPending() { h.cancels++; } };
  const controller = new CapturePlanPolicyController({ transport, currentAuthority: () => h.authority, currentStream: () => h.stream,
    nextId: () => h.hooks.id?.() ?? `request-${++h.ids}`, timeSource: { sample: () => ({ wallAt: h.wallAt, monotonicMs: h.mono, generation: h.axis }) } });
  t.after(() => controller.destroy());
  return Object.assign(h, { controller, calls });
}

test("prepare coalesces, makes only the scoped immutable request, and publishes only a validated policy", async t => {
  const h = harness(t), gate = deferred();
  h.hooks.prepare = async request => { await gate.promise; return h.normal(request); };
  const states = [];
  const unsub = h.controller.subscribe(() => states.push(h.controller.getSnapshot().phase));
  assert.deepEqual(h.controller.getSnapshot(), { phase: "idle", policy: null, pending: false, issue: null });
  assert.equal(h.calls.length, 0);
  const pending = h.controller.prepare();
  assert.equal(h.controller.prepare(), pending);
  await setImmediate();
  assert.equal(h.controller.retry(), pending);
  assert.equal(h.calls.length, 1);
  assert.deepEqual(h.calls[0].request, { schemaVersion: 1, requestId: "request-1", facilityId: "facility", studentId: "student", deviceId: "device", captureStreamId: "stream" });
  assert.equal(h.controller.activePolicy(), null);
  gate.resolve(); assert.equal(await pending, true);
  assert.ok(Object.isFrozen(h.controller.activePolicy().capture));
  assert.deepEqual(h.controller.activePolicy().capture, capture);
  assert.equal(h.controller.getSnapshot().pending, false);
  assert.deepEqual(states, ["preparing", "ready"]);
  unsub();
});

test("lost ACK, server 503 and retryable domain outcome retain one immutable request", async t => {
  const h = harness(t); let attempts = 0;
  h.hooks.prepare = request => {
    switch (++attempts) {
      case 1: throw new CookieJsonError("timeout");
      case 2: throw new CookieJsonError("temporarily_unavailable", 503);
      case 3: return { status: "retryable_error", requestId: request.requestId, reason: "dependency_failure" };
      default: return h.normal(request, at(700));
    }
  };
  assert.equal(await h.controller.prepare(), false);
  for (const issue of ["timeout", "temporarily_unavailable", "dependency_failure"]) {
    assert.deepEqual(h.controller.getSnapshot(), { phase: "uncertain", issue, pending: true, policy: null });
    h.mono += 100;
    const ok = await h.controller.retry();
    assert.equal(ok, issue === "dependency_failure");
  }
  const [first] = h.calls;
  assert.ok(Object.isFrozen(first.request));
  assert.ok(h.calls.every(call => call.request === first.request));
  assert.equal(h.ids, 1);
  h.mono = 699; assert.ok(h.controller.activePolicy());
  h.mono = 700; assert.equal(h.controller.activePolicy(), null);
});

test("every authority field and writer/stream field is checked before installing a receipt", async t => {
  for (const key of ["facilityId", "studentId", "deviceId", "sessionId", "sessionRevision", "clientInstanceId", "captureStreamId", "bindingRevision"]) {
    const h = harness(t);
    h.hooks.prepare = request => {
      const raw = h.normal(request); raw.policy[key] = key === "sessionRevision" ? 2 : "different"; return raw;
    };
    assert.equal(await h.controller.prepare(), false, key);
    assert.equal(h.controller.activePolicy(), null);
    assert.equal(h.controller.getSnapshot().issue, "invalid_response");
    assert.equal(h.controller.getSnapshot().pending, true);
  }
  const h = harness(t);
  h.authority.binding.sessionRevision++;
  assert.equal(await h.controller.prepare(), false);
  assert.equal(h.calls.length, 0);
});

test("delayed responses cannot become ready after changing owner, stream or destroying controller", async t => {
  for (const kind of ["accountId", "epoch", "sessionRevision", "bindingRevision", "stream-expiry", "destroy"]) {
    const h = harness(t), gate = deferred();
    h.hooks.prepare = () => gate.promise;
    const pending = h.controller.prepare(); await setImmediate();
    const { request, signal } = h.calls[0], response = h.normal(request);
    if (kind === "accountId" || kind === "epoch") h.authority[kind] = "different";
    else if (kind === "sessionRevision") { h.authority.binding.sessionRevision++; h.stream.sessionRevision++; }
    else if (kind === "bindingRevision") h.stream.bindingRevision = "binding-new";
    else if (kind === "stream-expiry") h.stream.validUntil = at(900);
    else h.controller.destroy();
    // Even without explicit refresh, post-await validation fences late results.
    gate.resolve(response); assert.equal(await pending, false, kind);
    assert.equal(signal.aborted, true);
    assert.equal(h.controller.activePolicy(), null);
    assert.equal(h.controller.getSnapshot().pending, false);
    assert.equal(await h.controller.retry(), false);
    assert.equal(h.calls.length, 1);
  }
});

test("retry cannot move the original request to another stream and new prepare cannot recycle its ID", async t => {
  const h = harness(t);
  h.hooks.prepare = () => { throw new CookieJsonError("network_error"); };
  assert.equal(await h.controller.prepare(), false);
  h.stream.captureStreamId = "stream-2";
  assert.equal(await h.controller.retry(), false);
  assert.equal(h.calls.length, 1);
  h.hooks.id = () => "request-1";
  assert.equal(await h.controller.prepare(), false);
  assert.equal(h.controller.getSnapshot().issue, "invalid_input");
  assert.equal(h.calls.length, 1);
  delete h.hooks.id; delete h.hooks.prepare;
  assert.equal(await h.controller.prepare(), true);
  assert.equal(h.calls[1].request.requestId, "request-2");
});

test("conservative deadline uses send monotonic time and the shorter server expiry, not wall time or receive time", async t => {
  for (const [policyUntil, deadline] of [[1100, 600], [900, 500]]) {
    const h = harness(t);
    h.hooks.prepare = request => {
      const result = h.normal(request); result.policy.validUntil = at(policyUntil); h.mono = 400; return result;
    };
    assert.equal(await h.controller.prepare(), true);
    h.mono = deadline - 1; assert.ok(h.controller.activePolicy());
    h.mono = deadline; assert.equal(h.controller.activePolicy(), null);
    assert.equal(h.controller.getSnapshot().issue, "policy_expired");
  }
  const h = harness(t);
  h.hooks.prepare = request => { h.mono = 600; return h.normal(request); };
  assert.equal(await h.controller.prepare(), false);
  assert.equal(h.controller.getSnapshot().issue, "policy_expired");
});

test("clock axis change, backward and invalid samples invalidate readiness permanently for that attempt", async t => {
  for (const [field, value, issue] of [["axis", "axis-2", "clock_discontinuity"], ["mono", 99, "clock_discontinuity"],
    ["mono", Infinity, "clock_invalid"], ["mono", "100", "clock_invalid"], ["wallAt", "invalid", "clock_invalid"]]) {
    const h = harness(t);
    assert.equal(await h.controller.prepare(), true);
    const before = h[field]; h[field] = value;
    assert.equal(h.controller.activePolicy(), null);
    assert.equal(h.controller.getSnapshot().issue, issue);
    h[field] = before; assert.equal(h.controller.activePolicy(), null);
  }
  const h = harness(t);
  h.hooks.prepare = request => { h.axis = "axis-2"; return h.normal(request); };
  assert.equal(await h.controller.prepare(), false);
  assert.equal(h.controller.getSnapshot().issue, "clock_discontinuity");
});

test("unusable, unavailable, conflict and rejected acknowledgements never substitute a policy", async t => {
  for (const [status, reason] of [["unavailable", "settings_not_configured"], ["conflict", "idempotency_conflict"], ["rejected", "stream_unavailable"], ["ready", "policy_unusable"]]) {
    const h = harness(t);
    h.hooks.prepare = request => status === "ready" ? { ...h.normal(request), usable: false } : { status, reason, requestId: request.requestId };
    assert.equal(await h.controller.prepare(), false);
    assert.deepEqual(h.controller.getSnapshot(), { phase: "blocked", pending: false, issue: reason, policy: null });
    assert.equal(h.controller.activePolicy(), null);
    assert.equal(await h.controller.retry(), false);
  }
});

test("ready authority changes revoke the exposed policy; preparing listener cancellation prevents a request", async t => {
  const ready = harness(t);
  assert.equal(await ready.controller.prepare(), true);
  ready.authority.epoch = "auth-2";
  assert.equal(ready.controller.activePolicy(), null);
  assert.equal(ready.controller.getSnapshot().policy, null);
  assert.equal(ready.cancels, 1);
  const waiting = harness(t);
  waiting.controller.subscribe(() => {
    if (waiting.controller.getSnapshot().phase !== "preparing") return;
    waiting.stream = null;
    waiting.controller.refresh();
  });
  assert.equal(await waiting.controller.prepare(), false);
  assert.equal(waiting.calls.length, 0);
  assert.equal(waiting.controller.getSnapshot().pending, false);
});
