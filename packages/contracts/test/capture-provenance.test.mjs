import assert from "node:assert/strict";
import test from "node:test";
import {
  validateCaptureStreamIssueRequest as request,
  validateCaptureStreamBinding as binding,
  validateCaptureStreamIssueResult as result,
} from "../dist/service/capture-provenance.js";

const issuedAt = "2026-11-04T00:00:00.000Z", validUntil = "2026-11-04T00:10:00.000Z";
const issue = { schemaVersion: 1, requestId: "request", facilityId: "facility", studentId: "student",
  deviceId: "device", sessionId: "session", sessionRevision: 1, clientInstanceId: "tab" };
const receipt = { schemaVersion: 1, captureStreamId: "stream", bindingRevision: "binding-v1:1",
  facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", sessionRevision: 1,
  clientInstanceId: "tab", issuedAt, validUntil };
const success = { status: "issued", requestId: "request", binding: receipt, observedAt: issuedAt, usable: true };
const without = (x, key) => Object.fromEntries(Object.entries(x).filter(([name]) => name !== key));

test("request is exact, detached, positive safe-revision and cannot carry authority or server time", () => {
  assert.deepEqual(request(issue), { ok: true, value: issue });
  const parsed = request(issue); assert.notEqual(parsed.value, issue);
  for (const key of Object.keys(issue)) assert.equal(request(without(issue, key)).ok, false, key);
  for (const extra of ["accountId", "role", "proof", "nonce", "sessionKeyHash", "receivedAt", "issuedAt", "validUntil"])
    assert.equal(request({ ...issue, [extra]: "forbidden" }).ok, false, extra);
  for (const sessionRevision of [0, -1, 0.5, Number.MAX_SAFE_INTEGER + 1, Infinity, NaN, "1", [1], null])
    assert.equal(request({ ...issue, sessionRevision }).ok, false);
  assert.equal(request({ ...issue, sessionRevision: Number.MAX_SAFE_INTEGER }).ok, true);
  for (const key of ["requestId", "facilityId", "studentId", "deviceId", "sessionId", "clientInstanceId"])
    for (const bad of [null, "", "../file", "a".repeat(129), ["valid"], 1, {}])
      assert.equal(request({ ...issue, [key]: bad }).ok, false, key);
});

test("own hidden/symbol extras and primitive or array shapes cannot enter any public wire", () => {
  for (const [check, value] of [[request, issue], [binding, receipt], [result, success]]) {
    for (const bad of [null, [], [value], false, "value", 1]) assert.equal(check(bad).ok, false);
    assert.equal(check({ ...value, [Symbol("hidden")]: 1 }).ok, false);
    assert.equal(check(Object.defineProperty({ ...value }, "hidden", { value: 1 })).ok, false);
  }
});

test("binding is immutable receipt data with canonical times and an exclusive positive validity period", () => {
  assert.equal(binding(receipt).ok, true);
  for (const key of Object.keys(receipt)) assert.equal(binding(without(receipt, key)).ok, false, key);
  for (const validUntil of [issuedAt, "2026-11-03T23:59:59.999Z", "2026-11-04T00:10:00Z", "2026-11-04T09:10:00.000+09:00", null])
    assert.equal(binding({ ...receipt, validUntil }).ok, false);
  assert.equal(binding({ ...receipt, issuedAt: "0000-01-01T00:00:00.000Z", validUntil: "9999-12-31T23:59:59.999Z" }).ok, true);
  for (const bindingRevision of [null, ["valid"], "", "../bad", "a".repeat(129)])
    assert.equal(binding({ ...receipt, bindingRevision }).ok, false);
  assert.equal(binding({ ...receipt, bindingRevision: "A.v1:cal-2_3" }).ok, true);
  assert.equal(binding({ ...receipt, sessionRevision: 0 }).ok, false);
  assert.equal(binding({ ...receipt, authSessionKeyHash: "private" }).ok, false);
});

test("issue success, duplicate acknowledgement and usability have separate expiry semantics", () => {
  assert.equal(result(success).ok, true);
  assert.equal(result({ ...success, status: "duplicate" }).ok, true);
  assert.equal(result({ ...success, status: "duplicate", usable: false }).ok, true);
  assert.equal(result({ ...success, status: "duplicate", usable: false, observedAt: validUntil }).ok, true);
  assert.equal(result({ ...success, observedAt: validUntil }).ok, false);
  assert.equal(result({ ...success, status: "duplicate", observedAt: validUntil }).ok, false);
  assert.equal(result({ ...success, usable: false }).ok, false);
  assert.equal(result({ ...success, observedAt: "2026-11-03T23:59:59.999Z" }).ok, false);
  for (const usable of [0, 1, "true", [true], null]) assert.equal(result({ ...success, usable }).ok, false);
  for (const status of [["issued"], ["duplicate"], "accepted", null]) assert.equal(result({ ...success, status }).ok, false);
  for (const key of Object.keys(success)) assert.equal(result(without(success, key)).ok, false, key);
});

test("result clone detaches the nested receipt in both directions without erasing its original validity", () => {
  const input = JSON.parse(JSON.stringify(success)), checked = result(input); assert.equal(checked.ok, true);
  assert.notEqual(checked.value, input); assert.notEqual(checked.value.binding, input.binding);
  input.binding.validUntil = "2026-12-31T00:00:00.000Z";
  assert.equal(checked.value.binding.validUntil, validUntil);
  checked.value.binding.clientInstanceId = "changed-copy";
  assert.equal(input.binding.clientInstanceId, "tab");
});

test("failure variants are exact, typed and reject status/reason coercion or receipt leakage", () => {
  const accepted = [
    ...["invalid_payload", "unauthorized", "device_denied"].map((reason) => ({ status: "rejected", reason })),
    ...["idempotency_conflict", "session_conflict", "revision_conflict", "writer_conflict", "session_inactive"].map((reason) => ({ status: "conflict", reason })),
    { status: "retryable_error", reason: "dependency_failure" },
  ];
  for (const value of accepted) {
    assert.deepEqual(result(value), { ok: true, value });
    assert.equal(result({ ...value, reason: [value.reason] }).ok, false);
    assert.equal(result({ ...value, status: [value.status] }).ok, false);
    assert.equal(result({ ...value, binding: receipt }).ok, false);
    assert.equal(result({ ...value, [Symbol("extra")]: true }).ok, false);
  }
  for (const value of [{ status: "rejected", reason: "dependency_failure" },
    { status: "conflict", reason: "device_denied" }, { status: "retryable_error", reason: "unauthorized" }])
    assert.equal(result(value).ok, false);
});
