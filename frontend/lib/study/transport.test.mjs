import test from "node:test";
import assert from "node:assert/strict";
import { createStudySessionTransport } from "./transport.ts";

const query = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a", clientInstanceId: "tab-a" };
const command = { ...query, schemaVersion: 1, commandId: "command-a", kind: "start", expectedRevision: 0, sessionId: null };
const signal = () => new globalThis.AbortController().signal;
function reply(value, status = 200) { return new globalThis.Response(JSON.stringify(value), { status, headers: { "Content-Type": "application/json" } }); }

test("missing or malformed credentials fail without network access", async () => {
  let calls = 0;
  for (const token of [null, "", "token with spaces", "bad\nheader"]) {
    const t = createStudySessionTransport({ getAccessToken: () => token, timeoutMs: 100,
      fetch: async () => { calls += 1; return reply({}); } });
    assert.deepEqual(await t.read(query, signal()), { status: "rejected", reason: "unauthorized" });
  }
  assert.equal(calls, 0);
});

test("same-origin bearer request keeps credentials out of body and disables redirect/cache/cookie forwarding", async () => {
  const calls = []; let token = "first-token";
  const t = createStudySessionTransport({ getAccessToken: () => token, timeoutMs: 100,
    fetch: async (path, init) => { calls.push({ path, init }); return reply({ status: "rejected", reason: "invalid_payload" }, 400); } });
  await t.read(query, signal()); token = "second-token"; await t.command(command, signal());
  assert.deepEqual(calls.map((call) => call.path), ["/study/session/read", "/study/session/commands"]);
  assert.deepEqual(JSON.parse(calls[0].init.body), query);
  assert.deepEqual(JSON.parse(calls[1].init.body), command);
  assert.equal(calls[0].init.headers.Authorization, "Bearer first-token");
  assert.equal(calls[1].init.headers.Authorization, "Bearer second-token");
  for (const { init } of calls) {
    assert.equal(init.method, "POST"); assert.equal(init.redirect, "error"); assert.equal(init.cache, "no-store");
    assert.equal(init.credentials, "omit"); assert.equal(init.body.includes("token"), false);
  }
});

test("provider or fetch errors are sanitized and never expose raw credentials", async () => {
  for (const failProvider of [true, false]) {
    const t = createStudySessionTransport({ timeoutMs: 100,
      getAccessToken: () => { if (failProvider) throw new Error("secret-token provider"); return "secret-token"; },
      fetch: async () => { throw new Error("URL?credential=secret-token"); } });
    await assert.rejects(t.read(query, signal()), { message: "Study request failed" });
  }
});

test("aborting while credential resolution waits prevents any later fetch", async () => {
  let resolveToken, calls = 0;
  const token = new Promise((resolve) => { resolveToken = resolve; });
  const t = createStudySessionTransport({ timeoutMs: 100, getAccessToken: () => token,
    fetch: async () => { calls += 1; return reply({}); } });
  const aborter = new globalThis.AbortController();
  const p = t.command(command, aborter.signal); aborter.abort();
  await assert.rejects(p, { message: "Study request failed" });
  resolveToken("late-token"); await Promise.resolve(); await Promise.resolve();
  assert.equal(calls, 0);
});

test("timeout also bounds a hanging credential provider", async () => {
  const t = createStudySessionTransport({ timeoutMs: 10, getAccessToken: () => new Promise(() => {}),
    fetch: async () => { throw new Error("unexpected fetch"); } });
  await assert.rejects(t.command(command, signal()), { message: "Study request failed" });
});

test("timeout bounds an uncooperative transport and response body", async () => {
  for (const pendingBody of [false, true]) {
    const t = createStudySessionTransport({ timeoutMs: 10, getAccessToken: () => "fixture-token",
      fetch: async () => pendingBody ? { ok: true, json: () => new Promise(() => {}) } : new Promise(() => {}) });
    await assert.rejects(t.read(query, signal()), { message: "Study request failed" });
  }
});

test("an error HTTP status cannot carry a successful write receipt", async () => {
  const t = createStudySessionTransport({ timeoutMs: 100, getAccessToken: () => "fixture-token",
    fetch: async () => reply({ status: "applied" }, 500) });
  await assert.rejects(t.command(command, signal()), { message: "Study request failed" });
});

test("request timeout requires a bounded explicit value", () => {
  for (const timeoutMs of [0, -1, 0.5, Number.NaN, 120_001])
    assert.throws(() => createStudySessionTransport({ timeoutMs, getAccessToken: () => null }), RangeError);
});
