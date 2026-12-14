import test from "node:test";
import assert from "node:assert/strict";
import { StudentStudyController } from "./controller.ts";

const query = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a", clientInstanceId: "tab-a" };
const at = "2026-11-03T03:00:00.000Z";
function deferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}
function snapshot(revision = 0, state = "active", options = {}) {
  return { schemaVersion: 1, facilityId: query.facilityId, studentId: query.studentId, revision,
    session: revision === 0 ? null : { sessionId: "session-a", deviceId: query.deviceId, writerInstanceId: query.clientInstanceId,
      state, lastSequence: revision, startedAt: at, updatedAt: at, endedAt: state === "ended" ? at : null },
    observedAt: at, ...options };
}
function harness(options = {}) {
  const reads = [], commands = [];
  let id = 0;
  const controller = new StudentStudyController({ nextCommandId: options.nextCommandId ?? (() => `command-${++id}`), transport: {
    read(input, signal) { const d = deferred(); reads.push({ input, signal, ...d }); return d.promise; },
    command(input, signal) { const d = deferred(); commands.push({ input, signal, ...d }); return d.promise; },
  } });
  const refresh = async (value = snapshot()) => {
    const pending = controller.refresh(); reads.at(-1).resolve({ status: "ok", snapshot: value }); await pending;
  };
  const ready = async (value = snapshot(), identity = query) => { controller.bindIdentity(identity); await refresh(value); };
  const answer = (call, value, status = "applied", changes = {}) => call.resolve({ status, commandId: call.input.commandId,
    appliedRevision: call.input.expectedRevision + 1, sessionId: "session-a", eventId: `event-${call.input.commandId}`,
    snapshot: value, ...changes });
  return { controller, reads, commands, ready, refresh, answer };
}

test("start waits for a confirmed server state and coalesces double clicks", async () => {
  const h = harness(); await h.ready();
  assert.deepEqual(h.controller.getSnapshot().allowedActions, ["start"]);
  const first = h.controller.command("start");
  assert.equal(await h.controller.command("start"), false);
  assert.equal(h.commands.length, 1);
  assert.equal(h.controller.getSnapshot().phase, "sending");
  assert.equal(h.controller.captureBinding(), null);
  assert.equal(h.controller.getSnapshot().snapshot.session, null);
  h.answer(h.commands[0], snapshot(1)); await first;
  assert.equal(h.controller.getSnapshot().phase, "ready");
  assert.deepEqual(h.controller.captureBinding(), { ...query, sessionId: "session-a", sessionRevision: 1 });
});

test("pause, resume and end preserve the session and consume server revisions", async () => {
  const h = harness(); await h.ready(snapshot(1));
  for (const [kind, revision, state] of [["pause", 2, "paused"], ["resume", 3, "active"], ["end", 4, "ended"]]) {
    const p = h.controller.command(kind), call = h.commands.at(-1);
    assert.equal(call.input.sessionId, "session-a");
    assert.equal(call.input.expectedRevision, revision - 1);
    assert.equal(h.controller.captureBinding(), null);
    h.answer(call, snapshot(revision, state)); await p;
    assert.equal(h.controller.getSnapshot().snapshot.session.state, state);
  }
  assert.deepEqual(h.controller.getSnapshot().allowedActions, ["start"]);
  assert.equal(h.controller.captureBinding(), null);
});

test("lost ACK keeps exact pending command across a newer read and duplicate retry", async () => {
  const h = harness(); await h.ready();
  const start = h.controller.command("start"); const original = h.commands[0].input;
  h.commands[0].reject(new Error("network disconnected")); await start;
  assert.equal(h.controller.getSnapshot().phase, "uncertain");
  await h.refresh(snapshot(1));
  assert.deepEqual(h.controller.getSnapshot().pendingCommand, original);
  assert.equal(h.controller.captureBinding(), null);
  assert.equal(await h.controller.command("pause"), false);
  const retry = h.controller.retryPending();
  assert.deepEqual(h.commands[1].input, original);
  assert.equal(await h.controller.retryPending(), false);
  h.answer(h.commands[1], snapshot(1), "duplicate"); await retry;
  assert.equal(h.controller.getSnapshot().pendingCommand, null);
  assert.equal(h.controller.captureBinding().sessionRevision, 1);
});

test("out-of-order reads cannot overwrite newer revision or newer successful availability", async () => {
  const h = harness(); await h.ready(snapshot(1));
  const old = h.controller.refresh(), newer = h.controller.refresh();
  h.reads[2].resolve({ status: "ok", snapshot: snapshot(2, "paused") }); await newer;
  h.reads[1].reject(new Error("older failure")); await old;
  assert.equal(h.controller.getSnapshot().phase, "ready");
  assert.equal(h.controller.getSnapshot().snapshot.revision, 2);
  await h.refresh(snapshot(1));
  assert.equal(h.controller.getSnapshot().snapshot.revision, 2);
  assert.equal(h.controller.captureBinding(), null);
});

test("a failed latest read retains last confirmed display but revokes capture permission", async () => {
  const h = harness(); await h.ready(snapshot(1));
  const p = h.controller.refresh();
  assert.equal(h.controller.captureBinding(), null);
  h.reads[1].reject(new Error("failed")); await p;
  assert.equal(h.controller.getSnapshot().phase, "disconnected");
  assert.equal(h.controller.getSnapshot().snapshot.revision, 1);
  assert.deepEqual(h.controller.getSnapshot().allowedActions, []);
});

test("a read issued during a command cannot overwrite its later successful ACK", async () => {
  const h = harness(); await h.ready(snapshot(1));
  const command = h.controller.command("pause"), read = h.controller.refresh();
  h.answer(h.commands[0], snapshot(2, "paused")); await command;
  h.reads[1].resolve({ status: "ok", snapshot: snapshot(1) }); await read;
  assert.equal(h.controller.getSnapshot().snapshot.revision, 2);
  assert.equal(h.controller.getSnapshot().phase, "ready");
});

test("a command ACK can clear pending status without rolling back a newer read", async () => {
  const h = harness(); await h.ready();
  const command = h.controller.command("start");
  await h.refresh(snapshot(2, "ended"));
  h.answer(h.commands[0], snapshot(1)); await command;
  assert.equal(h.controller.getSnapshot().snapshot.revision, 2);
  assert.equal(h.controller.getSnapshot().pendingCommand, null);
  assert.equal(h.controller.captureBinding(), null);
});

test("same revision with contradictory contents is a protocol error", async () => {
  const h = harness(); await h.ready(snapshot(2, "paused"));
  await h.refresh(snapshot(2, "active"));
  assert.equal(h.controller.getSnapshot().phase, "error");
  assert.equal(h.controller.getSnapshot().issue, "invalid_response");
  assert.equal(h.controller.getSnapshot().snapshot.session.state, "paused");
});

test("equal session state is independent of JSON property order", async () => {
  const h = harness(); await h.ready(snapshot(2, "paused"));
  const reordered = snapshot(2, "paused");
  reordered.session = Object.fromEntries(Object.entries(reordered.session).reverse());
  await h.refresh(reordered);
  assert.equal(h.controller.getSnapshot().phase, "ready");
  assert.equal(h.controller.getSnapshot().issue, null);
});

test("a read for another student is never rendered or admitted to capture", async () => {
  const h = harness(); await h.ready();
  await h.refresh(snapshot(1, "active", { studentId: "student-b" }));
  assert.equal(h.controller.getSnapshot().issue, "invalid_response");
  assert.equal(h.controller.getSnapshot().snapshot.session, null);
  assert.equal(h.controller.captureBinding(), null);
});

test("unmatched command receipt stays uncertain and retains the retry body", async () => {
  const h = harness(); await h.ready();
  const p = h.controller.command("start");
  h.answer(h.commands[0], snapshot(1), "applied", { commandId: "wrong-command" }); await p;
  assert.equal(h.controller.getSnapshot().phase, "uncertain");
  assert.equal(h.controller.getSnapshot().pendingCommand.commandId, "command-1");
  assert.equal(h.controller.getSnapshot().snapshot.session, null);
});

test("receipt and resulting session must match at the applied revision", async () => {
  const h = harness(); await h.ready();
  const p = h.controller.command("start");
  h.answer(h.commands[0], snapshot(1), "applied", { sessionId: "wrong-session" }); await p;
  assert.equal(h.controller.getSnapshot().issue, "invalid_response");
  assert.equal(h.controller.captureBinding(), null);
});

test("a later student's identity rejects the old student's command and read results", async () => {
  const h = harness(); await h.ready();
  const p = h.controller.command("start");
  const oldRead = h.controller.refresh();
  h.controller.bindIdentity({ ...query, studentId: "student-b" });
  assert.equal(h.commands[0].signal.aborted, true);
  assert.equal(h.reads[1].signal.aborted, true);
  await h.refresh(snapshot(0, "active", { studentId: "student-b" }));
  h.answer(h.commands[0], snapshot(1)); h.reads[1].resolve({ status: "ok", snapshot: snapshot(1) });
  await Promise.all([p, oldRead]);
  assert.equal(h.controller.getSnapshot().snapshot.studentId, "student-b");
  assert.equal(h.controller.getSnapshot().snapshot.session, null);
  assert.equal(h.controller.getSnapshot().pendingCommand, null);
});

test("same IDs rebound after login still invalidate earlier authorization replies", async () => {
  const h = harness(); h.controller.bindIdentity(query);
  const old = h.controller.refresh(); h.controller.bindIdentity(query);
  h.reads[0].resolve({ status: "ok", snapshot: snapshot(1) }); await old;
  assert.equal(h.controller.getSnapshot().snapshot, null);
  assert.equal(h.controller.getSnapshot().phase, "loading");
});

test("invalid replacement identity clears prior student's capture permission before throwing", async () => {
  const h = harness(); await h.ready(snapshot(1));
  assert.throws(() => h.controller.bindIdentity({ ...query, studentId: "invalid student" }), TypeError);
  assert.equal(h.controller.getSnapshot().phase, "signed_out");
  assert.equal(h.controller.getSnapshot().snapshot, null);
  assert.equal(h.controller.captureBinding(), null);
});

test("destroy aborts requests and prevents a late response from reactivating the controller", async () => {
  const h = harness(); await h.ready();
  const p = h.controller.command("start"); h.controller.destroy();
  h.answer(h.commands[0], snapshot(1)); await p;
  assert.equal(h.commands[0].signal.aborted, true);
  assert.equal(h.controller.getSnapshot().phase, "destroyed");
  assert.equal(h.controller.captureBinding(), null);
  h.controller.bindIdentity(query); await h.controller.refresh();
  assert.equal(h.reads.length, 1);
});

test("visibility/offline interruption disables capture until a fresh server read without inventing an end", async () => {
  const h = harness(); await h.ready(snapshot(1));
  const binding = h.controller.captureBinding();
  h.controller.setAvailable(false);
  assert.equal(h.controller.captureBinding(), null);
  assert.equal(h.controller.getSnapshot().snapshot.session.state, "active");
  assert.equal(h.commands.length, 0);
  h.controller.setAvailable(true);
  assert.equal(h.controller.captureBinding(), null);
  await h.refresh(snapshot(1));
  assert.deepEqual(h.controller.captureBinding(), binding);
});

test("interrupted pending command survives reconnection with its original identity and revision", async () => {
  const h = harness(); await h.ready();
  const p = h.controller.command("start");
  const original = h.commands[0].input;
  h.controller.setAvailable(false); h.answer(h.commands[0], snapshot(1)); await p;
  assert.equal(await h.controller.retryPending(), false);
  h.controller.setAvailable(true); await h.refresh(snapshot(1));
  const retry = h.controller.retryPending();
  assert.deepEqual(h.commands[1].input, original);
  h.answer(h.commands[1], snapshot(1), "duplicate"); await retry;
  assert.equal(h.controller.getSnapshot().phase, "ready");
});

test("a current authorization denial invalidates in-flight successful command replies", async () => {
  const h = harness(); await h.ready();
  const p = h.controller.command("start"), r = h.controller.refresh();
  h.reads[1].resolve({ status: "rejected", reason: "unauthorized" }); await r;
  h.answer(h.commands[0], snapshot(1)); await p;
  assert.equal(h.controller.getSnapshot().phase, "unauthorized");
  assert.equal(h.controller.getSnapshot().snapshot, null);
  assert.equal(h.controller.captureBinding(), null);
});

test("another tab's active session offers only explicit end recovery", async () => {
  const h = harness(); const other = snapshot(1); other.session.writerInstanceId = "tab-b";
  await h.ready(other);
  assert.equal(h.controller.getSnapshot().controlledElsewhere, true);
  assert.deepEqual(h.controller.getSnapshot().allowedActions, ["end"]);
  assert.equal(await h.controller.command("pause"), false);
  assert.equal(h.controller.captureBinding(), null);
  const p = h.controller.command("end");
  assert.equal(h.commands[0].input.clientInstanceId, "tab-a");
  const ended = snapshot(2, "ended"); ended.session.writerInstanceId = "tab-b";
  h.answer(h.commands[0], ended); await p;
  assert.deepEqual(h.controller.getSnapshot().allowedActions, ["start"]);
});

test("end recovery from another device retains the original session while using the current request device", async () => {
  const h = harness(); const other = snapshot(1); other.session.deviceId = "old-device";
  await h.ready(other);
  assert.equal(h.controller.getSnapshot().controlledElsewhere, true);
  assert.deepEqual(h.controller.getSnapshot().allowedActions, ["end"]);
  const p = h.controller.command("end");
  assert.equal(h.commands[0].input.deviceId, query.deviceId);
  assert.equal(h.commands[0].input.sessionId, "session-a");
  const ended = snapshot(2, "ended"); ended.session.deviceId = "old-device";
  h.answer(h.commands[0], ended); await p;
  assert.equal(h.controller.getSnapshot().snapshot.session.deviceId, "old-device");
  assert.equal(h.controller.captureBinding(), null);
  assert.deepEqual(h.controller.getSnapshot().allowedActions, ["start"]);
});

test("conflict exposes the server state without retrying or fabricating a command success", async () => {
  const h = harness(); await h.ready();
  const p = h.controller.command("start"); const other = snapshot(1); other.session.writerInstanceId = "tab-b";
  h.commands[0].resolve({ status: "conflict", reason: "revision_conflict", snapshot: other }); await p;
  assert.equal(h.controller.getSnapshot().issue, "revision_conflict");
  assert.equal(h.controller.getSnapshot().pendingCommand, null);
  assert.equal(await h.controller.retryPending(), false);
  assert.deepEqual(h.controller.getSnapshot().allowedActions, ["end"]);
});

test("invalid generated ID never reaches the transport", async () => {
  const h = harness({ nextCommandId: () => "bad id" }); await h.ready();
  assert.equal(await h.controller.command("start"), false);
  assert.equal(h.commands.length, 0);
  assert.equal(h.controller.getSnapshot().issue, "invalid_command_id");
});

test("definitive payload rejection clears pending while dependency failure preserves it", async () => {
  const h = harness(); await h.ready();
  let p = h.controller.command("start");
  h.commands[0].resolve({ status: "retryable_error", reason: "dependency_failure" }); await p;
  assert.equal(h.controller.getSnapshot().phase, "uncertain");
  p = h.controller.retryPending();
  h.commands[1].resolve({ status: "rejected", reason: "invalid_payload" }); await p;
  assert.equal(h.controller.getSnapshot().phase, "error");
  assert.equal(h.controller.getSnapshot().pendingCommand, null);
});

test("stored identity, snapshots, capture binding and retry body cannot be externally mutated", async () => {
  const h = harness(); const identity = { ...query }; await h.ready(snapshot(1), identity);
  identity.studentId = "student-b";
  assert.equal(h.controller.getSnapshot().query.studentId, "student-a");
  assert.throws(() => { h.controller.getSnapshot().snapshot.session.state = "ended"; }, TypeError);
  const binding = h.controller.captureBinding();
  assert.throws(() => { binding.studentId = "student-b"; }, TypeError);
  const p = h.controller.command("pause");
  assert.throws(() => { h.commands[0].input.expectedRevision = 30; }, TypeError);
  h.commands[0].reject(new Error("retry later")); await p;
  assert.equal(h.controller.getSnapshot().pendingCommand.expectedRevision, 1);
});

test("malformed and extra-field response cannot be interpreted as a usable active session", async () => {
  const h = harness(); h.controller.bindIdentity(query);
  const p = h.controller.refresh();
  h.reads[0].resolve({ status: "ok", snapshot: snapshot(1), credentials: "unwanted" }); await p;
  assert.equal(h.controller.getSnapshot().issue, "invalid_response");
  assert.equal(h.controller.captureBinding(), null);
});
