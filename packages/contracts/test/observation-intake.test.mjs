import assert from "node:assert/strict";
import fs from "node:fs";
import { URL } from "node:url";
import test from "node:test";
import {
  validateObservationScope as scope, validateObservationEnvelope as envelope,
  validateScopedObservation as scoped, validateCaptureIntakeResult as captureResult,
  validateObservationIntakeResult as observationResult,
} from "../dist/service/observation-intake.js";

const source = JSON.parse(fs.readFileSync(new URL("../../../backend/src/test/resources/observation-golden.json", import.meta.url), "utf8"));
const fixture = kind => JSON.parse(source.wireCases.find(row => row.kind === kind && row.expected.ok).rawJson);
const stored = fixture("storedCapture"), revision = fixture("revision");
const owner = { facilityId: stored.submission.facilityId, studentId: stored.submission.studentId, deviceId: stored.submission.deviceId };
const record = { scope: owner, revision, captureLink: "linked", captureReceivedAt: stored.receivedAt };
const input = { scope: owner, submission: revision.submission };
const clone = value => JSON.parse(JSON.stringify(value));
const bad = { ok: false, issues: [{ code: "invalid_shape", path: "intakeWire" }] };
const reasons = ["invalid_payload", "unauthorized", "device_denied", "device_unverified", "device_scope_mismatch", "untrusted_context", "invalid_request", "stale_context", "unauthenticated", "session_not_started", "session_expired", "session_revoked", "account_disabled", "facility_unavailable", "forbidden", "student_inactive"];

test("stage results reuse existing capture and observation semantics without mixing receipts", () => {
  assert.equal(scope(owner).ok, true); assert.equal(envelope(input).ok, true);
  for (const status of ["accepted", "duplicate"]) {
    assert.equal(captureResult({ status, record: stored }).ok, true);
    assert.equal(observationResult({ status, record }).ok, true);
    assert.deepEqual(captureResult({ status, record }), bad);
    assert.deepEqual(observationResult({ status, record: stored }), bad);
  }
  const legacy = { ...stored, timeTrust: "unverified" };
  assert.equal(captureResult({ status: "duplicate", record: legacy }).ok, true);
  assert.deepEqual(captureResult({ status: "accepted", record: { ...stored, timeTrust: ["verified"] } }), bad);
  assert.deepEqual(envelope({ ...input, accountId: "private" }), bad);
});

test("capture link state preserves receipt before or after analysis and strict null meanings", () => {
  for (const captureReceivedAt of ["2026-11-02T00:00:00.000Z", "2026-11-04T00:00:00.000Z"]) {
    assert.equal(scoped({ ...record, captureReceivedAt }).ok, true);
  }
  for (const captureLink of ["pending_capture", "scope_conflict"]) {
    assert.equal(scoped({ ...record, captureLink, captureReceivedAt: null }).ok, true);
    assert.deepEqual(scoped({ ...record, captureLink }), bad);
  }
  assert.deepEqual(scoped({ ...record, captureReceivedAt: null }), bad);
  assert.deepEqual(scoped({ ...record, captureLink: ["linked"] }), bad);
});

test("failure vocabulary, issue bounds and issue provenance are exact", () => {
  for (const validate of [captureResult, observationResult]) {
    for (const reason of reasons) assert.equal(validate({ status: "rejected", reason }).ok, true);
    for (const reason of ["identity_conflict", "content_conflict", "sequence_conflict"]) assert.equal(validate({ status: "conflict", reason }).ok, true);
    assert.equal(validate({ status: "retryable_error", reason: "dependency_failure" }).ok, true);
    const issue = { code: "invalid_shape", path: "capture.imageRef" };
    assert.equal(validate({ status: "rejected", reason: "invalid_payload", issues: [issue] }).ok, true);
    assert.equal(validate({ status: "rejected", reason: "invalid_payload", issues: Array.from({ length: 32 }, () => issue) }).ok, true);
    for (const issues of [[], Array.from({ length: 33 }, () => issue), [null], [{ ...issue, value: "private" }], [{ ...issue, code: ["invalid_shape"] }], [{ ...issue, path: "" }], [{ ...issue, path: "x".repeat(257) }]]) {
      assert.deepEqual(validate({ status: "rejected", reason: "invalid_payload", issues }), bad);
    }
    for (const char of ["\u0000", "\n", "\r", "\u007f", "\u009f", "\u2028", "\u2029"]) {
      assert.deepEqual(validate({ status: "rejected", reason: "invalid_payload", issues: [{ ...issue, path: "path" + char }] }), bad);
    }
    assert.equal(validate({ status: "rejected", reason: "invalid_payload", issues: [{ ...issue, path: "x".repeat(256) }] }).ok, true);
    for (const value of [
      { status: ["rejected"], reason: "invalid_payload" }, { status: "rejected", reason: ["invalid_payload"] },
      { status: "rejected", reason: "made_up" }, { status: "conflict", reason: "dependency_failure" },
      { status: "rejected", reason: "unauthorized", issues: [issue] }, { status: "conflict", reason: "identity_conflict", issues: [issue] },
      { status: "retryable_error", reason: "dependency_failure", record: stored }, { status: "rejected", reason: "invalid_payload", nonce: "private" },
    ]) assert.deepEqual(validate(value), bad);
  }
});

test("success and failure snapshots detach and freeze nested data without freezing callers", () => {
  const rawCapture = { status: "accepted", record: clone(stored) };
  const acceptedCapture = captureResult(rawCapture); assert.equal(acceptedCapture.ok, true);
  rawCapture.record.submission.imageRef.contentHash = "f".repeat(64);
  assert.notEqual(rawCapture.record.submission.imageRef.contentHash, acceptedCapture.value.record.submission.imageRef.contentHash);
  assert.throws(() => { acceptedCapture.value.record.submission.imageRef.evidenceId = "changed"; }, TypeError);
  const rawObservation = { status: "duplicate", record: clone(record) };
  const acceptedObservation = observationResult(rawObservation); assert.equal(acceptedObservation.ok, true);
  rawObservation.record.revision.submission.focus.visibility.eyes = "unknown";
  assert.equal(acceptedObservation.value.record.revision.submission.focus.visibility.eyes, record.revision.submission.focus.visibility.eyes);
  assert.throws(() => { acceptedObservation.value.record.revision.submission.focus.visibility.eyes = "unknown"; }, TypeError);
  const rejected = { status: "rejected", reason: "invalid_payload", issues: [{ code: "invalid_shape", path: "capture" }] };
  const checked = captureResult(rejected); assert.equal(checked.ok, true);
  rejected.issues[0].path = "changed"; assert.equal(checked.value.issues[0].path, "capture");
  assert.throws(() => checked.value.issues.push({ code: "invalid_shape", path: "new" }), TypeError);
});

test("private hidden fields and non-JSON values never disappear into a valid success", () => {
  for (const attach of [
    target => { target[Symbol("private")] = "secret"; },
    target => Object.defineProperty(target, "private", { value: "secret" }),
    target => { target.rawPhoto = "bytes"; },
  ]) {
    const root = clone(owner); attach(root); assert.deepEqual(scope(root), bad);
    const nested = { status: "accepted", record: clone(stored) }; attach(nested.record.submission.imageRef); assert.deepEqual(captureResult(nested), bad);
  }
  let called = 0; const accessor = clone(owner);
  Object.defineProperty(accessor, "studentId", { enumerable: true, get() { called++; return owner.studentId; } });
  assert.deepEqual(scope(accessor), bad); assert.equal(called, 0);
  const cycle = clone(owner); cycle.deviceId = cycle; assert.deepEqual(scope(cycle), bad);
  for (const value of [undefined, NaN, Infinity, -Infinity, 1n, () => 1, new Date()]) {
    const nested = clone(record); nested.revision.submission.focus.rawScore = value;
    assert.deepEqual(scoped(nested), bad);
  }
  const holes = { status: "rejected", reason: "invalid_payload", issues: Array(1) }; assert.deepEqual(captureResult(holes), bad);
});

test("five factors and focus unavailable states remain distinct in accepted revisions", () => {
  for (const row of source.wireCases.filter(row => row.kind === "revision" && row.expected.ok)) {
    const value = JSON.parse(row.rawJson);
    const checked = observationResult({ status: "accepted", record: { ...record, revision: value } });
    assert.equal(checked.ok, true, row.name); assert.deepEqual(checked.value.record.revision, value, row.name);
  }
  const nested = clone(record); nested.revision.submission.factors.person_visible = ["yes"];
  assert.deepEqual(observationResult({ status: "accepted", record: nested }), bad);
});
