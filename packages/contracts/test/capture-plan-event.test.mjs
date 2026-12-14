import assert from "node:assert/strict";
import test from "node:test";
import {
  validateCapturePlanEventResult as result,
  validateCapturePlanEventSubmission as submission,
} from "../dist/index.js";

const occurredAt = "2026-11-07T00:00:01.000Z";
const receivedAt = "2026-11-07T00:01:00.000Z";
const start = {
  schemaVersion: 1, planId: "plan", kind: "start", facilityId: "facility", studentId: "student", deviceId: "device",
  sessionId: "session", sessionRevision: 1, clientInstanceId: "client", captureStreamId: "stream", bindingRevision: "binding",
  settingsVersion: "settings-v1", policyReceiptId: "policy", policyHash: "a".repeat(64), samplingPolicyVersion: "sample-v1",
  analysisScheduleVersion: "schedule-v1", cadenceMs: 20000,
  reading: { capturedAt: occurredAt, generation: "gen", observedMonotonicMs: 301.25, clockSyncId: "clock", clockUncertaintyMs: 14 },
};

test("START keeps its original sample; a cancelled STOP may have no sample", () => {
  const input = { ...start, reading: { ...start.reading } };
  const parsed = submission(input);
  assert.equal(parsed.ok, true);
  input.reading.observedMonotonicMs = 999;
  assert.equal(parsed.value.reading.observedMonotonicMs, 301.25);
  assert.equal(submission({ ...start, reading: null }).ok, false);
  const stop = { ...start, kind: "stop", reading: null, reason: "permission_required", captureEnabled: false };
  assert.deepEqual(submission(stop), { ok: true, value: stop });
});

test("partial receipts and client authority or server verdict claims are rejected", () => {
  for (const value of [
    { ...start, policyReceiptId: null },
    { ...start, reading: { ...start.reading, clockSyncId: null } },
    { ...start, accountId: "account" },
    { ...start, reading: { ...start.reading, verification: "verified" } },
  ]) assert.equal(submission(value).ok, false);
  let reads = 0;
  const hidden = { ...start };
  Object.defineProperty(hidden, "studentId", { enumerable: true, get() { reads++; return "other"; } });
  assert.equal(submission(hidden).ok, false);
  assert.equal(reads, 0);
});

test("receipts keep receive time separate from occurrence and cannot certify unknown time", () => {
  const receipt = { schemaVersion: 1, receiptId: "receipt", planId: "plan", kind: "stop", receivedAt, verification: "verified", occurredAt };
  for (const status of ["accepted", "duplicate"]) assert.deepEqual(result({ status, receipt }), { ok: true, value: { status, receipt } });
  assert.equal(result({ status: "accepted", receipt: { ...receipt, verification: "unverified" } }).ok, false);
  assert.equal(result({ status: "accepted", receipt: { ...receipt, occurredAt: "2026-11-07T00:01:01.000Z" } }).ok, false);
  assert.equal(result({ status: "accepted", receipt: { ...receipt, verification: "unverified", occurredAt: null } }).ok, true);
});
