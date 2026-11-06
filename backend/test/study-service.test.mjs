import assert from "node:assert/strict";
import test from "node:test";
import { replayStudySession } from "@runners-high/contracts";
import { StudySessionService } from "../dist/study/service.js";
import { studyHarness, query, command } from "./support/study-harness.mjs";

test("server generates ordered start/pause/resume/end events with replayable identity and time", async (t) => {
  const h = await studyHarness(t);
  assert.equal((await h.service.read(query, "student")).snapshot.session, null);
  const start = await h.start(); assert.equal(start.status, "applied");
  const sessionId = start.sessionId;
  for (const [i, kind] of ["pause", "resume", "end"].entries()) {
    h.state.now = `2026-11-03T03:0${i + 1}:00.000Z`;
    const r = await h.start(command({ kind, commandId: `command-${kind}`, expectedRevision: i + 1, sessionId }));
    assert.equal(r.status, "applied"); assert.equal(r.appliedRevision, i + 2);
  }
  const events = await h.repository.transaction((tx) => tx.listEvents(sessionId));
  assert.deepEqual(events.map((e) => e.kind), ["start", "pause", "resume", "end"]);
  assert.deepEqual(events.map((e) => e.sequence), [1, 2, 3, 4]);
  const replay = replayStudySession(events, { sessionId, dataCutoff: h.state.now });
  assert.equal(replay.status, "resolved"); assert.equal(replay.state, "ended");
  assert.deepEqual(replay.intervals.map((x) => x.state), ["active", "paused", "active"]);
});
test("lost start response retry returns current ended session and creates no second event", async (t) => {
  const h = await studyHarness(t), start = await h.start();
  await h.start(command({ commandId: "end", kind: "end", expectedRevision: 1, sessionId: start.sessionId }));
  const retry = await h.start();
  assert.equal(retry.status, "duplicate"); assert.equal(retry.appliedRevision, 1);
  assert.equal(retry.snapshot.revision, 2); assert.equal(retry.snapshot.session.state, "ended");
  assert.equal((await h.repository.transaction((tx) => tx.listEvents(start.sessionId))).length, 2);
});
test("concurrent tabs starting share one student-wide revision and one active session", async (t) => {
  const h = await studyHarness(t);
  const results = await Promise.all(Array.from({ length: 12 }, (_, i) => h.start(command({ commandId: `c-${i}`, clientInstanceId: `tab-${i}` }))));
  assert.equal(results.filter((x) => x.status === "applied").length, 1);
  assert.equal(results.filter((x) => x.status === "conflict" && x.reason === "revision_conflict").length, 11);
  assert.equal((await h.service.read(query, "student")).snapshot.revision, 1);
});
test("concurrent identical command is applied once and deduplicated afterward", async (t) => {
  const h = await studyHarness(t), results = await Promise.all(Array.from({ length: 8 }, () => h.start()));
  assert.equal(results.filter((x) => x.status === "applied").length, 1);
  assert.equal(results.filter((x) => x.status === "duplicate").length, 7);
  assert.equal(new Set(results.map((x) => x.sessionId)).size, 1);
});
test("command id cannot be reused with different payload", async (t) => {
  const h = await studyHarness(t), start = await h.start();
  const r = await h.start(command({ kind: "end", expectedRevision: 1, sessionId: start.sessionId }));
  assert.equal(r.reason, "idempotency_conflict"); assert.equal(r.snapshot.session.state, "active");
});
test("other tabs cannot pause/resume but the student can end a lost writer session", async (t) => {
  const h = await studyHarness(t), start = await h.start();
  const common = { sessionId: start.sessionId, expectedRevision: 1, clientInstanceId: "other-tab", deviceId: "other-device" };
  assert.equal((await h.start(command({ ...common, kind: "pause", commandId: "pause" }))).reason, "writer_conflict");
  const ended = await h.start(command({ ...common, kind: "end", commandId: "end" }));
  assert.equal(ended.status, "applied"); assert.equal(ended.snapshot.session.deviceId, query.deviceId);
  const events = await h.repository.transaction((tx) => tx.listEvents(start.sessionId));
  assert.equal(events[1].deviceId, query.deviceId);
  assert.equal((await h.start(command({ kind: "pause", commandId: "late-pause", sessionId: start.sessionId, expectedRevision: 1 }))).reason, "revision_conflict");
});
test("new session after end increments student revision while resetting only session sequence", async (t) => {
  const h = await studyHarness(t), first = await h.start();
  await h.start(command({ kind: "end", commandId: "end", sessionId: first.sessionId, expectedRevision: 1 }));
  const second = await h.start(command({ commandId: "second", expectedRevision: 2 }));
  assert.equal(second.status, "applied"); assert.notEqual(second.sessionId, first.sessionId);
  assert.equal(second.appliedRevision, 3); assert.equal(second.snapshot.session.lastSequence, 1);
  const late = await h.start(command({ kind: "end", commandId: "late", sessionId: first.sessionId, expectedRevision: 3 }));
  assert.equal(late.reason, "session_conflict"); assert.equal(late.snapshot.session.sessionId, second.sessionId);
});
test("invalid transitions never create events and pause is not inferred from photo/error absence", async (t) => {
  const h = await studyHarness(t), start = await h.start();
  assert.equal((await h.start(command({ commandId: "double-start", expectedRevision: 1 }))).reason, "invalid_transition");
  assert.equal((await h.start(command({ commandId: "resume", kind: "resume", expectedRevision: 1, sessionId: start.sessionId }))).reason, "invalid_transition");
  h.state.now = "2026-11-03T06:00:00.000Z";
  assert.equal((await h.service.read(query, "student")).snapshot.session.state, "active");
  assert.equal((await h.repository.transaction((tx) => tx.listEvents(start.sessionId))).length, 1);
});
test("foreign student, teacher and no credential are rejected before state read", async (t) => {
  const h = await studyHarness(t); await h.start();
  for (const credential of ["foreign", "teacher", "invalid", null, { role: "student" }]) {
    assert.deepEqual(await h.service.read(query, credential), { status: "rejected", reason: "unauthorized" });
    assert.deepEqual(await h.service.command(command(), credential), { status: "rejected", reason: "unauthorized" });
  }
});
test("revocation after original success rejects duplicate command before revealing state", async (t) => {
  const h = await studyHarness(t); await h.start(); h.state.session.revokedAt = h.state.now;
  assert.deepEqual(await h.start(), { status: "rejected", reason: "unauthorized" });
});
test("current device denied or mismatched binding cannot write", async (t) => {
  const h = await studyHarness(t); h.state.deviceAllowed = false;
  assert.equal((await h.start()).reason, "device_denied");
  const bad = new StudySessionService({ ...h.ports, devices: { authorize: async (r) => ({ status: "verified", binding: { ...r, deviceId: "wrong" } }) } });
  assert.equal((await bad.command(command(), "student")).reason, "device_denied");
  assert.equal(await h.repository.transaction((tx) => tx.getState({ facilityId: query.facilityId, studentId: query.studentId })), null);
});
test("auth is refreshed after device await and temporal expiry checked at transaction", async (t) => {
  const h = await studyHarness(t);
  h.state.deviceHook = async () => { h.state.session.revokedAt = h.state.now; };
  assert.equal((await h.start()).reason, "unauthorized");
  h.state.session.revokedAt = null; h.state.deviceHook = null;
  h.state.transactionHook = () => { h.state.now = h.state.session.expiresAt; };
  assert.equal((await h.start()).reason, "unauthorized");
  assert.equal(await h.repository.transaction((tx) => tx.getState({ facilityId: query.facilityId, studentId: query.studentId })), null);
});
test("expiry while resolver is awaiting cannot authorize a past snapshot", async (t) => {
  const h = await studyHarness(t);
  h.state.resolveHook = async (n) => { if (n === 2) h.state.now = h.state.session.expiresAt; };
  assert.equal((await h.start()).reason, "unauthorized");
  assert.equal(await h.repository.transaction((tx) => tx.getCommand("command-a")), null);
});
test("storage failure rolls back state event and receipt, retry applies once", async (t) => {
  const h = await studyHarness(t);
  const failing = new StudySessionService({ ...h.ports, repository: { transaction: (op) => h.repository.transaction((tx) => {
    const result = op(tx); throw new Error(`private/path:${result.status}`);
  }) } });
  assert.deepEqual(await failing.command(command(), "student"), { status: "retryable_error", reason: "dependency_failure" });
  assert.equal(await h.repository.transaction((tx) => tx.getCommand("command-a")), null);
  assert.equal((await h.start()).status, "applied");
});
test("invalid payload, identity switch and backwards clock cannot mutate prior session", async (t) => {
  const h = await studyHarness(t), start = await h.start();
  assert.equal((await h.start({ ...command(), role: "student" })).reason, "invalid_payload");
  assert.equal((await h.service.command(command({ studentId: "student-b", commandId: "other" }), "student")).reason, "unauthorized");
  h.state.now = "2026-11-03T02:59:59.999Z";
  const r = await h.start(command({ kind: "end", commandId: "end", expectedRevision: 1, sessionId: start.sessionId }));
  assert.equal(r.status, "retryable_error");
  assert.equal((await h.repository.transaction((tx) => tx.listEvents(start.sessionId))).length, 1);
});
