import assert from "node:assert/strict";
import test from "node:test";
import {
  validateStudyEndAdmission, validateStudySessionCommand, validateStudySessionSnapshot,
  validateStudySessionCommandResult, validateStudySessionReadResult,
  createIdentityFixture, createSessionFixture, createServerAccessContext,
  authorizeServiceAccess, revalidateServiceAccessTime, serviceFixtureNow,
} from "../dist/index.js";
const query = { facilityId: "f", studentId: "s", deviceId: "d", clientInstanceId: "tab" };
const command = { ...query, schemaVersion: 1, commandId: "cmd", expectedRevision: 0, sessionId: null, kind: "start" };
const inactive = { schemaVersion: 1, facilityId: "f", studentId: "s", revision: 0, session: null, observedAt: serviceFixtureNow };
test("commands cannot supply event time, revision assignment, server identity or a start session ID", () => {
  assert.equal(validateStudySessionCommand(command).ok, true);
  for (const bad of [{ ...command, occurredAt: serviceFixtureNow }, { ...command, role: "student" },
    { ...command, sessionId: "chosen" }, { ...command, kind: "resume" }, { ...command, expectedRevision: -1 },
    { ...command, expectedRevision: 0.5 }, Object.defineProperty({ ...command }, "hidden", { value: true }),
    { ...command, [Symbol("hidden")]: true }]) assert.equal(validateStudySessionCommand(bad).ok, false);
});
test("snapshot validates revision, session dates, terminal state and detached copy", () => {
  assert.equal(validateStudySessionSnapshot(inactive).ok, true);
  assert.equal(validateStudySessionSnapshot({ ...inactive, revision: 1 }).ok, false);
  const value = { ...inactive, revision: 1, session: { sessionId: "sess", deviceId: "d", writerInstanceId: "tab",
    state: "active", lastSequence: 1, startedAt: serviceFixtureNow, updatedAt: serviceFixtureNow, endedAt: null } };
  const parsed = validateStudySessionSnapshot(value); assert.equal(parsed.ok, true);
  value.session.state = "ended"; assert.equal(parsed.value.session.state, "active");
  assert.equal(validateStudySessionSnapshot(value).ok, false);
  assert.equal(validateStudySessionSnapshot({ ...inactive, observedAt: "2026-11-03" }).ok, false);
});
test("receipt may acknowledge older command while returning current state, never revision ahead", () => {
  const result = { status: "duplicate", commandId: "cmd", appliedRevision: 1, sessionId: "s1", eventId: "e1",
    snapshot: { ...inactive, revision: 2, session: { sessionId: "s1", deviceId: "d", writerInstanceId: "tab",
      state: "ended", lastSequence: 2, startedAt: serviceFixtureNow, updatedAt: serviceFixtureNow, endedAt: serviceFixtureNow } } };
  assert.equal(validateStudySessionCommandResult(result).ok, true);
  assert.equal(validateStudySessionCommandResult({ ...result, appliedRevision: 3 }).ok, false);
});
test("END admission is an exact acknowledgement separate from a completed command result", () => {
  const queued = {status: "queued", commandId: "end-42"};
  assert.deepEqual(validateStudyEndAdmission(queued), {ok: true, value: queued});
  assert.equal(validateStudySessionCommandResult(queued).ok, false);
  for (const invalid of [{...queued, snapshot: inactive}, {...queued, commandId: "bad ID"},
    {...queued, status: "applied"}, {status: "queued"}]) {
    assert.equal(validateStudyEndAdmission(invalid).ok, false);
  }
});
test("commit time check catches expiry without loosening original fresh-context check", () => {
  const at = serviceFixtureNow, later = "2026-11-04T00:00:00.000Z";
  const context = createServerAccessContext({ directory: createIdentityFixture(), session: createSessionFixture() }, at).value;
  const request = { action: "study.write", facilityId: "facility-a", studentId: "student-a" };
  assert.equal(authorizeServiceAccess(context, request, at).allowed, true);
  assert.equal(authorizeServiceAccess(context, request, later).reason, "stale_context");
  assert.equal(revalidateServiceAccessTime(context, request, later).reason, "session_expired");
  assert.equal(revalidateServiceAccessTime({ ...context }, request, at).reason, "untrusted_context");
  assert.equal(revalidateServiceAccessTime(context, request, "2026-11-03T02:59:59.999Z").allowed, false);
});
test("V09 JSON arrays cannot impersonate a command kind", () => {
  for (const kind of [["start"], ["pause"], ["resume"], ["end"], null, 1, {}]) {
    assert.equal(validateStudySessionCommand({ ...command, kind, sessionId: "sess", expectedRevision: 3 }).ok, false);
  }
});
test("V10 JSON array states cannot enter a student snapshot", () => {
  const snapshot = { ...inactive, revision: 3, session: { sessionId: "sess", deviceId: "d", writerInstanceId: "tab",
    state: ["active"], lastSequence: 3, startedAt: serviceFixtureNow, updatedAt: serviceFixtureNow, endedAt: null } };
  assert.equal(validateStudySessionSnapshot(snapshot).ok, false);
});
test("V11 rejection and conflict reasons cannot be coerced from arrays", () => {
  assert.equal(validateStudySessionReadResult({ status: "rejected", reason: ["unauthorized"] }).ok, false);
  assert.equal(validateStudySessionCommandResult({ status: "conflict", reason: ["writer_conflict"], snapshot: inactive }).ok, false);
});
