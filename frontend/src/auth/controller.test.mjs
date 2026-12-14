import test from "node:test";
import assert from "node:assert/strict";
import { AuthController } from "./controller.ts";
import { AuthClientError } from "./transport.ts";

const START = Date.parse("2026-11-03T00:00:00.000Z");
const session = (account = "a") => ({ schemaVersion: 1, accountId: `account-${account}`, loginId: `student.${account}`,
  authenticatedAt: new Date(START).toISOString(), expiresAt: new Date(START + 60_000).toISOString(),
  memberships: [{ membershipId: `membership-${account}`, facilityId: "facility-a", facilityName: "시험 학습관", role: "student", studentId: `student-${account}` }] });
function deferred() { let resolve, reject; const promise = new Promise((res, rej) => { resolve = res; reject = rej; }); return { promise, resolve, reject }; }
function clock() {
  const h = { now: START, timers: new Map(), id: 0 };
  h.port = { now: () => h.now, set(callback, ms) { const id = ++h.id; h.timers.set(id, { callback, at: h.now + ms }); return id; }, clear(id) { h.timers.delete(id); } };
  h.advance = (ms) => { h.now += ms; for (const [id, timer] of [...h.timers]) if (timer.at <= h.now) { h.timers.delete(id); timer.callback(); } };
  return h;
}
function harness(overrides = {}) {
  const time = clock(); const calls = [];
  const transport = { session: async () => null, login: async () => session(), logout: async () => {}, ...overrides };
  const controller = new AuthController(transport, time.port);
  controller.subscribe(() => calls.push(controller.getSnapshot()));
  return { controller, transport, time, calls };
}

test("a verified empty membership list is signed in, not a connection failure", async () => {
  const h = harness({ session: async () => ({ ...session(), memberships: [] }) });
  await h.controller.refresh(); assert.equal(h.controller.getSnapshot().phase, "signed_in");
  assert.deepEqual(h.controller.getSnapshot().session.memberships, []); h.controller.destroy();
});
test("teacher refresh failure hides previous personal data and remains an error", async () => {
  const h = harness({ login: async () => {
    const teacher = session();
    return { ...teacher, memberships: [{ ...teacher.memberships[0], role: "teacher", studentId: null }] };
  } });
  await h.controller.login("student.a", "password");
  h.transport.session = async () => { throw new AuthClientError("temporarily_unavailable"); };
  await h.controller.refresh(); assert.equal(h.controller.getSnapshot().phase, "error");
  assert.equal(h.controller.getSnapshot().session, null); assert.equal(h.controller.getSnapshot().issue, "temporarily_unavailable");
});
test("logout hides a pending login result and waits for its mutation before invalidating the cookie", async () => {
  const gate = deferred(); const order = [];
  const h = harness({ login: async () => { order.push("login-start"); const value = await gate.promise; order.push("login-end"); return value; },
    logout: async () => { order.push("logout"); } });
  const login = h.controller.login("student.a", "password"); await Promise.resolve(); const logout = h.controller.logout();
  assert.equal(h.controller.getSnapshot().phase, "signing_out"); assert.deepEqual(order, ["login-start"]);
  gate.resolve(session()); assert.equal(await login, false); assert.equal(await logout, true);
  assert.deepEqual(order, ["login-start", "login-end", "logout"]);
  assert.equal(h.calls.some((state) => state.phase === "signed_in"), false);
  assert.equal(h.controller.getSnapshot().phase, "signed_out");
});
test("a stale read cannot restore account A after logout and a new account B login", async () => {
  const gate = deferred(); const h = harness({ session: async () => gate.promise, login: async () => session("b") });
  const old = h.controller.refresh(); await h.controller.logout(); await h.controller.login("student.b", "password");
  gate.resolve(session("a")); await old;
  assert.equal(h.controller.getSnapshot().session.accountId, "account-b"); h.controller.destroy();
});
test("duplicate login is refused and does not create a second credential request", async () => {
  const gate = deferred(); let sent = 0;
  const h = harness({ login: async () => { sent++; return gate.promise; } });
  const first = h.controller.login("student.a", "first"); assert.equal(await h.controller.login("student.b", "second"), false);
  assert.equal(sent, 1); gate.resolve(session()); assert.equal(await first, true); h.controller.destroy();
});
test("failed logout stays unconfirmed and cannot be reversed by automatic refresh or a new login", async () => {
  let reads = 0; let logins = 0; let shouldFail = true;
  const h = harness({ session: async () => { reads++; return session(); }, login: async () => { logins++; return session(); },
    logout: async () => { if (shouldFail) throw new AuthClientError("network_error"); } });
  await h.controller.login("student.a", "password"); assert.equal(await h.controller.logout(), false);
  assert.equal(h.controller.getSnapshot().phase, "logout_failed"); assert.equal(h.controller.getSnapshot().session, null);
  assert.equal(await h.controller.refresh(), false); assert.equal(await h.controller.login("student.b", "password"), false);
  assert.equal(reads, 0); assert.equal(logins, 1);
  shouldFail = false; assert.equal(await h.controller.logout(), true); assert.equal(h.controller.getSnapshot().phase, "signed_out");
});
test("duplicate logout shares one operation and does not send another request", async () => {
  const gate = deferred(); let count = 0; const h = harness({ logout: async () => { count++; await gate.promise; } });
  const first = h.controller.logout(); const second = h.controller.logout(); assert.equal(first, second); await Promise.resolve(); assert.equal(count, 1);
  gate.resolve(); await first; assert.equal(h.controller.getSnapshot().phase, "signed_out");
});
test("local expiry hides session data at the boundary and clears scheduled timers", async () => {
  const h = harness(); await h.controller.login("student.a", "password");
  h.time.advance(59_999); assert.equal(h.controller.getSnapshot().phase, "signed_in");
  h.time.advance(1); assert.equal(h.controller.getSnapshot().phase, "signed_out"); assert.equal(h.controller.getSnapshot().issue, "session_expired");
  assert.equal(h.controller.getSnapshot().session, null); assert.equal(h.time.timers.size, 0);
});
test("snapshot owns immutable copies of the authenticated identities", async () => {
  const original = session(); const h = harness({ login: async () => original });
  await h.controller.login("student.a", "password"); original.memberships[0].studentId = "foreign-student";
  assert.equal(h.controller.getSnapshot().session.memberships[0].studentId, "student-a");
  assert.throws(() => { h.controller.getSnapshot().session.memberships[0].role = "facility_admin"; }, TypeError);
  h.controller.destroy(); assert.equal(h.time.timers.size, 0);
});
test("destroyed controller ignores late reads and does not notify or run later operations", async () => {
  const gate = deferred(); const h = harness({ session: async () => gate.promise });
  const old = h.controller.refresh(); h.controller.destroy(); const count = h.calls.length;
  gate.resolve(session()); assert.equal(await old, false); assert.equal(h.calls.length, count);
  assert.equal(await h.controller.login("student.a", "password"), false); assert.equal(await h.controller.logout(), false);
});
test("throttle response retains safe retry seconds without turning it into a password error", async () => {
  const h = harness({ login: async () => { throw new AuthClientError("too_many_attempts", 20); } });
  await h.controller.login("student.a", "password"); const state = h.controller.getSnapshot();
  assert.equal(state.phase, "signed_out"); assert.equal(state.issue, "too_many_attempts"); assert.equal(state.retryAfterSeconds, 20);
});

test("logout requested by a state subscriber cannot be overtaken by an unsent login", async () => {
  let logins = 0, logouts = 0; let logout;
  const h = harness({ login: async () => { logins++; return session(); }, logout: async () => { logouts++; } });
  h.controller.subscribe(() => { if (h.controller.getSnapshot().phase === "signing_in") logout = h.controller.logout(); });
  assert.equal(await h.controller.login("student.a", "password"), false); assert.equal(await logout, true);
  assert.equal(logins, 0); assert.equal(logouts, 1); assert.equal(h.controller.getSnapshot().phase, "signed_out");
});

test("a student's transient refresh stays in the study and retries until the server confirms the session", async () => {
  const time = clock();
  const original = { ...session(), expiresAt: new Date(START + 300_000).toISOString() };
  let attempts = 0;
  const controller = new AuthController({
    login: async () => original,
    session: async () => {
      attempts++;
      if (attempts === 1) throw new AuthClientError("temporarily_unavailable");
      if (attempts === 2) return { ...original, expiresAt: new Date(START + 360_000).toISOString() };
      return null;
    },
    logout: async () => {},
  }, time.port, () => true);
  try {
    await controller.login("student.a", "password");
    const phases = [];
    controller.subscribe(() => phases.push(controller.getSnapshot().phase));
    assert.equal(await controller.refresh(), false);
    assert.equal(controller.getSnapshot().phase, "signed_in");
    time.advance(5_000);
    await Promise.resolve();
    assert.equal(attempts, 2);
    assert.equal(controller.getSnapshot().session.expiresAt, new Date(START + 360_000).toISOString());
    await controller.refresh();
    assert.deepEqual(phases, ["signed_in", "signed_out"]);
    assert.equal(controller.getSnapshot().issue, "session_expired");
    assert.equal(time.timers.size, 0);
  } finally { controller.destroy(); }
});
