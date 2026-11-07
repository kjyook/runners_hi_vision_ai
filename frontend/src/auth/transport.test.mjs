/* global Response, AbortController */
import test from "node:test";
import assert from "node:assert/strict";
import { createAuthTransport, AuthClientError } from "./transport.ts";

const session = { schemaVersion: 1, accountId: "account-a", loginId: "student.a", authenticatedAt: "2026-11-03T00:00:00.000Z",
  expiresAt: "2026-11-03T01:00:00.000Z", memberships: [{ membershipId: "membership-a", facilityId: "facility-a",
    facilityName: "시험 학습관", role: "student", studentId: "student-a" }] };
const json = (value, status = 200, headers = {}) => new Response(JSON.stringify(value), { status, headers: { "Content-Type": "application/json", ...headers } });
const csrf = () => json({ headerName: "X-CSRF-TOKEN", token: "csrf_token-v1" });
function sequence(responses) {
  const calls = [];
  const transport = createAuthTransport({ fetch: async (path, init) => {
    calls.push({ path, init }); const response = responses.shift();
    if (response instanceof Error) throw response;
    assert.ok(response, "unexpected request"); return response;
  } });
  return { transport, calls };
}
const code = (expected) => (error) => error instanceof AuthClientError && error.code === expected;

test("login uses same-origin cookies, fresh CSRF before and after authentication, and exact password", async () => {
  const h = sequence([csrf(), new Response(null, { status: 204 }), csrf(), json(session)]);
  assert.deepEqual(await h.transport.login(" Student.A ", "  original password  "), session);
  assert.deepEqual(h.calls.map((call) => call.path), ["/api/auth/csrf", "/api/auth/login", "/api/auth/csrf", "/api/auth/session"]);
  const post = h.calls[1].init;
  assert.equal(post.body.get("username"), "student.a"); assert.equal(post.body.get("password"), "  original password  ");
  assert.equal(post.headers["X-CSRF-TOKEN"], "csrf_token-v1");
  for (const { init } of h.calls) {
    assert.equal(init.credentials, "same-origin"); assert.equal(init.mode, "same-origin");
    assert.equal(init.cache, "no-store"); assert.equal(init.redirect, "error");
  }
});
test("only a 401 session response means signed out; unavailable or malformed responses are errors", async () => {
  assert.equal(await sequence([json({ code: "unauthenticated" }, 401)]).transport.session(), null);
  await assert.rejects(sequence([json({ code: "temporarily_unavailable" }, 503)]).transport.session(), code("temporarily_unavailable"));
  await assert.rejects(sequence([json({})]).transport.session(), code("invalid_response"));
  await assert.rejects(sequence([json(session, 404)]).transport.session(), code("invalid_response"));
});
test("valid empty memberships remains a verified logged-in session", async () => {
  const result = await sequence([json({ ...session, memberships: [] })]).transport.session();
  assert.equal(result.accountId, "account-a"); assert.deepEqual(result.memberships, []);
});
test("invalid CSRF response cannot choose an arbitrary header or submit credentials", async () => {
  for (const body of [{ headerName: "Authorization", token: "secret" }, { headerName: "X-CSRF-TOKEN", token: "bad\r\nvalue" }]) {
    const h = sequence([json(body)]);
    await assert.rejects(h.transport.login("student.a", "password"), code("invalid_response"));
    assert.equal(h.calls.length, 1);
  }
});
test("login credentials failure, CSRF rejection and throttling stay distinguishable", async () => {
  await assert.rejects(sequence([csrf(), json({}, 401)]).transport.login("student.a", "password"), code("invalid_credentials"));
  await assert.rejects(sequence([csrf(), json({}, 403)]).transport.login("student.a", "password"), code("csrf_rejected"));
  await assert.rejects(sequence([csrf(), json({}, 429, { "Retry-After": "15" })]).transport.login("student.a", "password"),
    (error) => code("too_many_attempts")(error) && error.retryAfterSeconds === 15);
});
test("post-login 401 is not reported as successful login", async () => {
  await assert.rejects(sequence([csrf(), new Response(null, { status: 204 }), csrf(), json({}, 401)]).transport.login("student.a", "password"), code("unauthenticated"));
});
test("logout requires confirmed 204, while a subsequent CSRF refresh failure cannot undo logout", async () => {
  const h = sequence([csrf(), new Response(null, { status: 204 }), json({}, 503)]);
  await h.transport.logout(); assert.equal(h.calls.length, 3);
  await assert.rejects(sequence([csrf(), json({}, 403)]).transport.logout(), code("csrf_rejected"));
  await assert.rejects(sequence([csrf(), new Error("private network details")]).transport.logout(), code("network_error"));
});
test("logout reconciles a revoked session before posting a logout request", async () => {
  const revoked = sequence([json({}, 401), json({}, 401)]);
  await revoked.transport.logout();
  assert.deepEqual(revoked.calls.map(({ path }) => path), ["/api/auth/csrf", "/api/auth/session"]);
  await assert.rejects(sequence([json({}, 401), json(session)]).transport.logout(), code("unauthenticated"));
});
test("invalid input fails before network; response and network details never escape errors", async () => {
  const h = sequence([]); await assert.rejects(h.transport.login("../other", "password"), code("invalid_input"));
  assert.equal(h.calls.length, 0);
  await assert.rejects(sequence([new Error("private host and credentials")]).transport.session(), (error) => {
    assert.equal(error.message, "network_error"); return true;
  });
});
test("non-JSON and oversized response bodies are rejected", async () => {
  await assert.rejects(sequence([new Response("<html>sign in</html>", { headers: { "Content-Type": "text/html" } })]).transport.session(), code("invalid_response"));
  await assert.rejects(sequence([json({ headerName: "X-CSRF-TOKEN", token: "a".repeat(9000) })]).transport.login("student.a", "password"), code("invalid_response"));
});
test("request timeout aborts network work and a pre-aborted read sends no request", async () => {
  let calls = 0;
  const transport = createAuthTransport({ timeoutMs: 5, fetch: async (_path, init) => {
    calls++; return new Promise((_, reject) => init.signal.addEventListener("abort", () => reject(new Error("aborted")), { once: true }));
  } });
  await assert.rejects(transport.session(), code("timeout"));
  const abort = new AbortController(); abort.abort();
  await assert.rejects(transport.session(abort.signal), code("aborted")); assert.equal(calls, 1);
});
