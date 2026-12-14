import assert from "node:assert/strict";
import test from "node:test";
import {
  validateSessionEventSubmission, validateRecordedSessionEvent, recordSessionEvent,
  selectSessionEventRevisions, replayStudySession,
} from "../dist/service/study-session.js";

const time = (minute = 0) => new Date(Date.UTC(2026, 10, 3, 1, minute)).toISOString();
const scope = { sessionId: "session-a", dataCutoff: time(90) };
function submission(sequence = 1, kind = "start", minute = sequence, patch = {}) {
  return { schemaVersion: 1, eventId: `event-${sequence}`, sessionId: "session-a", facilityId: "facility-a",
    studentId: "student-a", deviceId: "device-a", sequence, eventRevision: 1, kind,
    occurredAt: time(minute), reason: { origin: "manual", code: null }, clockSyncId: "sync-a", clockUncertaintyMs: 10, ...patch };
}
function event(sequence = 1, kind = "start", minute = sequence, patch = {}, receipt = {}) {
  const result = recordSessionEvent(submission(sequence, kind, minute, patch), {
    receivedAt: time(minute + 1), timeTrust: "verified", ...receipt,
  });
  assert.equal(result.ok, true, JSON.stringify(result));
  return result.value;
}
const full = () => [event(1, "start", 0), event(2, "pause", 10), event(3, "resume", 20), event(4, "end", 30)];

test("submission excludes server authority and preserves measured clock/reason exactly", () => {
  const input = submission();
  assert.equal(validateSessionEventSubmission(input).ok, true);
  assert.equal(validateSessionEventSubmission({ ...input, receivedAt: time(2) }).ok, false);
  assert.equal(validateSessionEventSubmission({ ...input, timeTrust: "verified" }).ok, false);
  assert.equal(validateSessionEventSubmission({ ...input, schemaVersion: 2 }).ok, false);
  assert.equal(validateSessionEventSubmission({ ...input, photo: "data:image/png;base64,AA" }).ok, false);
  assert.equal(validateSessionEventSubmission({ ...input, studentId: "../student" }).ok, false);
  assert.equal(validateSessionEventSubmission({ ...input, reason: { origin: "automatic", code: "camera_failure", allowedBreak: true } }).ok, false);
  assert.equal(recordSessionEvent(input, { receivedAt: time(2), timeTrust: "verified", studentId: "other" }).ok, false);
});

test("invalid or absent clock fields never silently become measured zero uncertainty", () => {
  for (const patch of [{ clockUncertaintyMs: NaN }, { clockUncertaintyMs: Infinity }, { clockUncertaintyMs: -1 },
    { clockUncertaintyMs: 1.5 }, { clockSyncId: null }, { clockUncertaintyMs: null }])
    assert.equal(validateSessionEventSubmission(submission(1, "start", 1, patch)).ok, false);
  const unknown = submission(1, "start", 1, { clockSyncId: null, clockUncertaintyMs: null });
  assert.equal(recordSessionEvent(unknown, { receivedAt: time(2), timeTrust: "unverified" }).ok, true);
  assert.equal(recordSessionEvent(unknown, { receivedAt: time(2), timeTrust: "verified" }).ok, false);
  assert.equal(recordSessionEvent(submission(), { receivedAt: time(0), timeTrust: "verified" }).ok, false);
  assert.equal(recordSessionEvent(submission(), { receivedAt: time(0), timeTrust: "unverified" }).ok, true);
});

test("canonical UTC and positive safe sequence/revision are required", () => {
  for (const occurredAt of ["2026-11-03T10:00:00+09:00", "2026-02-30T01:00:00.000Z", "bad", time(1).replace(".000", "")])
    assert.equal(validateSessionEventSubmission(submission(1, "start", 1, { occurredAt })).ok, false);
  for (const sequence of [0, -1, 1.2, Infinity, Number.MAX_SAFE_INTEGER + 1])
    assert.equal(validateSessionEventSubmission(submission(1, "start", 1, { sequence })).ok, false);
  for (const eventRevision of [0, -1, 1.2])
    assert.equal(validateSessionEventSubmission(submission(1, "start", 1, { eventRevision })).ok, false);
  assert.equal(validateRecordedSessionEvent({ ...event(), receivedAt: "invalid" }).ok, false);
});

test("verified start/pause/resume/end produces half-open intervals and an explicit end", () => {
  const result = replayStudySession(full(), scope);
  assert.equal(result.status, "resolved");
  assert.equal(result.state, "ended");
  assert.equal(result.endStatus, "explicit_end");
  assert.deepEqual(result.intervals.map(({ state, start, end }) => ({ state, start, end })), [
    { state: "active", start: time(0), end: time(10) },
    { state: "paused", start: time(10), end: time(20) },
    { state: "active", start: time(20), end: time(30) },
  ]);
  assert.deepEqual(result.issues, []);
});

test("no events is unknown/no start, not successful study or absence", () => {
  const result = replayStudySession([], scope);
  assert.equal(result.status, "unresolved");
  assert.equal(result.state, "unknown");
  assert.equal(result.endStatus, "no_start");
  assert.deepEqual(result.intervals, []);
  assert.equal(result.identity, null);
});

test("open active/paused sessions retain null end and do not invent a heartbeat or closing time", () => {
  for (const rows of [[event()], [event(), event(2, "pause", 10, { reason: { origin: "automatic", code: "camera_failure" } })]]) {
    const result = replayStudySession(rows, scope);
    assert.equal(result.status, "limited");
    assert.equal(result.intervals.at(-1).end, null);
    assert.equal(result.endStatus, "session_end_unknown");
    assert.ok(result.issues.some(({ code }) => code === "session_end_unknown"));
    assert.equal(result.lastTrustedEventAt, rows.at(-1).occurredAt);
    assert.equal(Object.hasOwn(result, "authorizedBreak"), false);
  }
});

test("pause reasons remain producer facts, including automatic/unknown, without permitted-break conversion", () => {
  for (const origin of ["manual", "automatic", "unknown"]) {
    const rows = [event(1, "start", 0), event(2, "pause", 10, { reason: { origin, code: null } }), event(3, "end", 20)];
    const result = replayStudySession(rows, scope);
    assert.equal(result.status, "resolved");
    assert.deepEqual(result.selectedEvents[1].reason, { origin, code: null });
    assert.equal(result.intervals[1].state, "paused");
  }
});

test("duplicate delivery uses the first receipt regardless of input or reason field order", () => {
  const original = event();
  const retransmitted = { ...original, reason: { code: null, origin: "manual" }, receivedAt: time(12) };
  const a = selectSessionEventRevisions([retransmitted, original], scope);
  const b = selectSessionEventRevisions([original, retransmitted], scope);
  assert.deepEqual(a, b);
  assert.equal(a.status, "selected");
  assert.equal(a.events.length, 1);
  assert.equal(a.events[0].receivedAt, original.receivedAt);
  assert.equal(a.duplicateDeliveries, 1);
});

test("same event/revision with a different payload or time-trust assessment is a conflict", () => {
  const a = event();
  for (const b of [{ ...a, kind: "pause" }, { ...a, reason: { origin: "unknown", code: null } }, { ...a, timeTrust: "unverified" }]) {
    assert.equal(selectSessionEventRevisions([a, b], scope).reason, "conflicting_event");
    assert.equal(replayStudySession([a, b], scope).state, "unknown");
  }
});

test("latest revision is selected at cutoff; an older published replay remains unchanged", () => {
  const start = event(1, "start", 0);
  const pause = event(2, "pause", 10);
  const correction = event(2, "pause", 15, { eventRevision: 2 }, { receivedAt: time(40) });
  const old = replayStudySession([start, pause, correction], { ...scope, dataCutoff: time(20) });
  const snapshot = JSON.stringify(old);
  const newer = replayStudySession([correction, pause, start], scope);
  assert.equal(old.intervals[0].end, time(10));
  assert.equal(old.excludedAfterCutoff, 1);
  assert.equal(newer.intervals[0].end, time(15));
  assert.equal(newer.supersededRevisions, 1);
  pause.reason.origin = "unknown";
  assert.equal(JSON.stringify(old), snapshot);
  assert.equal(selectSessionEventRevisions([correction], { ...scope, dataCutoff: time(40) }).events.length, 1);
});

test("corrections cannot change immutable event identity or sequence", () => {
  const original = event();
  for (const patch of [{ studentId: "student-b" }, { facilityId: "facility-b" }, { deviceId: "device-b" },
    { sessionId: "session-b" }, { sequence: 2 }]) {
    const changed = { ...original, ...patch, eventRevision: 2 };
    assert.equal(selectSessionEventRevisions([original, changed], scope).reason, "identity_conflict");
  }
});

test("a session cannot contain conflicting student/facility/device attribution or duplicate sequence slots", () => {
  for (const patch of [{ studentId: "student-b" }, { facilityId: "facility-b" }, { deviceId: "device-b" }])
    assert.equal(selectSessionEventRevisions([event(), event(2, "end", 10, patch)], scope).reason, "identity_conflict");
  const collision = event(1, "end", 10, { eventId: "another-event" });
  assert.equal(selectSessionEventRevisions([event(), collision], scope).reason, "sequence_conflict");
});

test("missing start or initial sequence never creates an active interval", () => {
  for (const rows of [[event(2, "resume", 10), event(3, "end", 20)], [event(1, "pause", 10), event(2, "end", 20)]]) {
    const result = replayStudySession(rows, scope);
    assert.equal(result.state, "unknown");
    assert.ok(result.issues.some(({ code }) => code === "missing_start"));
    assert.equal(result.intervals.some(({ state }) => state === "active"), false);
  }
});

test("missing middle events preserve only the closed known prefix and do not bridge active study", () => {
  const result = replayStudySession([event(1, "start", 0), event(2, "pause", 10), event(4, "end", 30)], scope);
  assert.equal(result.state, "unknown");
  assert.equal(result.endStatus, "explicit_end");
  assert.deepEqual(result.intervals.map(({ state, start, end }) => ({ state, start, end })), [
    { state: "active", start: time(0), end: time(10) },
    { state: "unknown", start: time(10), end: time(30) },
  ]);
  assert.ok(result.issues.some(({ code }) => code === "missing_event"));
});

test("an unverified event timestamp poisons the open interval even when a later end is verified", () => {
  const pause = event(2, "pause", 10, { clockSyncId: null, clockUncertaintyMs: null }, { timeTrust: "unverified" });
  const result = replayStudySession([event(1, "start", 0), pause, event(3, "end", 30)], scope);
  assert.equal(result.state, "unknown");
  assert.deepEqual(result.intervals, [{ state: "unknown", start: time(0), end: time(30), sourceEventIds: ["event-1", "event-3"] }]);
  assert.ok(result.issues.some(({ code }) => code === "unverified_event_time"));
});

test("sequence order is authoritative; sorting by occurrence time cannot conceal an invalid chronology", () => {
  const result = replayStudySession([event(1, "start", 10), event(2, "pause", 5), event(3, "end", 30)], scope);
  assert.equal(result.state, "unknown");
  assert.ok(result.issues.some(({ code }) => code === "non_monotonic_event_time"));
  assert.equal(result.intervals.some(({ state }) => state === "active"), false);
});

test("invalid transitions and events after end are visible instead of restarting a session", () => {
  for (const rows of [[event(1, "start", 0), event(2, "resume", 10), event(3, "end", 20)],
    [event(1, "start", 0), event(2, "end", 10), event(3, "start", 20)]]) {
    const result = replayStudySession(rows, scope);
    assert.equal(result.state, "unknown");
    assert.ok(result.issues.some(({ code }) => code === "invalid_transition"));
    assert.equal(result.intervals.some(({ state, start }) => state === "active" && start === time(20)), false);
  }
});

test("same-instant transition boundaries add no zero-length learning interval", () => {
  const result = replayStudySession([event(1, "start", 0), event(2, "pause", 0), event(3, "end", 5)], scope);
  assert.equal(result.status, "resolved");
  assert.deepEqual(result.intervals.map(({ state, start, end }) => ({ state, start, end })), [
    { state: "paused", start: time(0), end: time(5) },
  ]);
});

test("invalid/sparse inputs fail without exceptions and unrelated sessions remain distinct", () => {
  for (const input of [null, {}, [undefined], new Array(2), [{ ...event(), receivedAt: "bad" }]])
    assert.equal(selectSessionEventRevisions(input, scope).reason, "invalid_input");
  assert.equal(selectSessionEventRevisions([], { ...scope, dataCutoff: "bad" }).reason, "invalid_input");
  const other = event(1, "start", 0, { sessionId: "session-b", eventId: "other-event", studentId: "student-b" });
  assert.equal(selectSessionEventRevisions([other, event()], scope).events.length, 1);
});
