import test from "node:test";
import assert from "node:assert/strict";
import { openCapturePlanJournal } from "./plan-journal.ts";
import { createDeliveryIdbFixture } from "./test-support/delivery-idb-fixture.mjs";

const start = { schemaVersion: 1, planId: "plan", accountId: "account",
  binding: { facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", sessionRevision: 1, clientInstanceId: "tab" },
  captureStreamId: "stream", bindingRevision: "binding-v1", settingsVersion: "settings-v1", policyReceiptId: "policy", policyHash: "a".repeat(64),
  samplingPolicyVersion: "sampling-v1", analysisScheduleVersion: "analysis-v1", cadenceMs: 20000,
  reading: { capturedAt: "2026-11-07T10:00:00.000Z", clockSyncId: "clock", clockUncertaintyMs: 5, generation: "generation", observedMonotonicMs: 1000 } };
const stop = { reading: { ...start.reading, capturedAt: "2026-11-07T10:00:08.000Z", observedMonotonicMs: 9000 },
  reason: "workspace_changed", captureEnabled: true };
const row = (fixture, id = start.planId) => fixture.rows.get("plans").get(JSON.stringify(id));
const open = fixture => openCapturePlanJournal("owner-plans", fixture.factory);

test("START waits for a strict transaction commit; replay and STOP keep the original endpoints", async () => {
  const fixture = createDeliveryIdbFixture(), journal = await open(fixture);
  fixture.holdNext();
  let returned = false;
  const pending = journal.start(start).then(() => { returned = true; });
  await fixture.untilHeld();
  assert.equal(returned, false);
  assert.equal(row(fixture), undefined);
  assert.equal(fixture.transactions[0].options.durability, "strict");
  await fixture.release(); await pending;
  assert.deepEqual(row(fixture), { start, stop: null });
  await journal.stop(start, stop);
  await journal.stop(start, stop);
  await journal.start(start);
  await assert.rejects(journal.stop(start, { ...stop, reason: "replay_conflict" }), /plan_conflict/);
  assert.deepEqual(row(fixture), { start, stop });
  journal.close();
});

test("aborted writes retry the same endpoint; quota failure and reload leave missing STOP unknown", async () => {
  const fixture = createDeliveryIdbFixture(), first = await open(fixture);
  fixture.faultNext("AbortError");
  await first.start(start);
  assert.equal(fixture.transactions.length, 2);
  fixture.faultNext("QuotaExceededError");
  await assert.rejects(first.stop(start, stop), { name: "QuotaExceededError" });
  assert.equal(fixture.transactions.length, 3);
  first.close();
  const next = await open(fixture);
  await next.start({ ...start, planId: "later", binding: { ...start.binding, studentId: "other" } });
  assert.deepEqual(row(fixture), { start, stop: null });
  await assert.rejects(next.stop({ ...start, binding: { ...start.binding, studentId: "other" } }, stop), /plan_conflict/);
  assert.equal(row(fixture).stop, null);
  fixture.faultNext("AbortError");
  await next.stop(start, stop);
  assert.deepEqual(row(fixture), { start, stop });
  next.close();
});
