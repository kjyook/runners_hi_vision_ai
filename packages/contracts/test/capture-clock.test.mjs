import assert from "node:assert/strict";
import test from "node:test";
import {
  validateCaptureClockProbeRequest as probeRequest, validateCaptureClockChallenge as challenge,
  validateCaptureClockProbeResult as probeResult, validateCaptureClockCommitRequest as commitRequest,
  validateCaptureClockMeasurement as measurement, validateCaptureClockCommitResult as commitResult,
} from "../dist/service/capture-clock.js";

const now = "2026-11-04T00:00:00.000Z", later = "2026-11-04T00:01:00.000Z", nonce = "A".repeat(43);
const scope = { schemaVersion: 1, requestId: "request", facilityId: "facility", studentId: "student", deviceId: "device", captureStreamId: "stream", clientClockGeneration: "generation" };
const probe = { ...scope, clientSentWallAt: now, clientSentMonoMs: 12.25 };
const ticket = { schemaVersion: 1, requestId: "request", challengeId: "challenge", captureStreamId: "stream", clientClockGeneration: "generation", serverReceivedAt: now, serverSentAt: now, expiresAt: later, nonce };
const commit = { ...scope, challengeId: "challenge", nonce, clientReceivedWallAt: now, clientReceivedMonoMs: 20.75 };
const recorded = { schemaVersion: 1, clockSyncId: "sync", captureStreamId: "stream", clientClockGeneration: "generation", clientReceivedMonoMs: 20.75, estimatedServerAtClientReceive: now, uncertaintyMs: 2, validFrom: now, validUntil: later, policyVersion: "clock-v1:1", maxDriftPpm: 25.5 };
const issued = { status: "issued", challenge: ticket, observedAt: now, usable: true };
const completed = { status: "recorded", requestId: "request", measurement: recorded, observedAt: now, usable: true };
const types = [[probeRequest, probe], [challenge, ticket], [probeResult, issued], [commitRequest, commit], [measurement, recorded], [commitResult, completed]];
const without = (x, key) => Object.fromEntries(Object.entries(x).filter(([name]) => name !== key));

test("all six public shapes require exact own keys and reject private or wrong-stage payloads", () => {
  for (const [check, value] of types) {
    assert.deepEqual(check(value), { ok: true, value });
    for (const key of Object.keys(value)) assert.equal(check(without(value, key)).ok, false, key);
    for (const extra of ["accountId", "role", "proof", "authSessionKeyHash", "receivedAt", "timeTrust", "offsetMs"])
      assert.equal(check({ ...value, [extra]: "private" }).ok, false);
    assert.equal(check({ ...value, [Symbol("hidden")]: true }).ok, false);
    assert.equal(check(Object.defineProperty({ ...value }, "hidden", { value: 1 })).ok, false);
    for (const bad of [null, [], [value], false, "wire", 1]) assert.equal(check(bad).ok, false);
  }
  assert.equal(commitRequest(probe).ok, false); assert.equal(probeRequest(commit).ok, false);
  assert.equal(probeResult(completed).ok, false); assert.equal(commitResult(issued).ok, false);
});

test("monotonic values allow finite decimals while uncertainty and drift have distinct bounds", () => {
  for (const [check, value, key] of [[probeRequest, probe, "clientSentMonoMs"], [commitRequest, commit, "clientReceivedMonoMs"], [measurement, recorded, "clientReceivedMonoMs"]]) {
    for (const good of [0, -0, 0.125, Number.MAX_SAFE_INTEGER]) assert.equal(check({ ...value, [key]: good }).ok, true);
    for (const bad of [-1, Number.MAX_SAFE_INTEGER + 1, Infinity, NaN, "1", [1], null]) assert.equal(check({ ...value, [key]: bad }).ok, false);
  }
  for (const uncertaintyMs of [0, -1, 0.5, Number.MAX_SAFE_INTEGER + 1, Infinity, NaN, [1]]) assert.equal(measurement({ ...recorded, uncertaintyMs }).ok, false);
  assert.equal(measurement({ ...recorded, uncertaintyMs: Number.MAX_SAFE_INTEGER }).ok, true);
  for (const maxDriftPpm of [0, 0.125, 999999.999]) assert.equal(measurement({ ...recorded, maxDriftPpm }).ok, true);
  for (const maxDriftPpm of [-1, 1_000_000, Infinity, NaN, "1", [1]]) assert.equal(measurement({ ...recorded, maxDriftPpm }).ok, false);
});

test("nonce is canonical unpadded base64url of exactly 32 bytes, including tail-bit validation", () => {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_", tails = "AEIMQUYcgkosw048";
  for (const tail of alphabet) for (const [check, value] of [[challenge, ticket], [commitRequest, commit]])
    assert.equal(check({ ...value, nonce: "A".repeat(42) + tail }).ok, tails.includes(tail), tail);
  for (const bad of ["A".repeat(42), "A".repeat(44), nonce + "=", nonce + "\n", nonce + "\r\n", "/" + "A".repeat(42), [nonce], null]) {
    assert.equal(challenge({ ...ticket, nonce: bad }).ok, false); assert.equal(commitRequest({ ...commit, nonce: bad }).ok, false);
  }
});

test("challenge ordering and canonical UTC periods include the supported four-digit year range", () => {
  assert.equal(challenge({ ...ticket, serverReceivedAt: "0000-01-01T00:00:00.000Z", serverSentAt: "0000-01-01T00:00:00.000Z", expiresAt: "9999-12-31T23:59:59.999Z" }).ok, true);
  assert.equal(challenge({ ...ticket, serverReceivedAt: later }).ok, false);
  assert.equal(challenge({ ...ticket, expiresAt: now }).ok, false);
  for (const bad of ["2026-11-04T00:00:00Z", "2026-11-04T09:00:00.000+09:00", "2026-02-30T00:00:00.000Z", "2026-11-04T00:00:00.000Z\n"])
    assert.equal(challenge({ ...ticket, serverSentAt: bad }).ok, false);
});

test("measurement validity includes the causal bound and does not convert uncertainty to a score", () => {
  assert.equal(measurement({ ...recorded, validFrom: "2026-11-04T00:00:00.002Z" }).ok, true);
  assert.equal(measurement({ ...recorded, validFrom: "2026-11-04T00:00:00.003Z" }).ok, false);
  assert.equal(measurement({ ...recorded, validFrom: "2026-11-03T23:59:59.999Z" }).ok, false);
  assert.equal(measurement({ ...recorded, validUntil: now }).ok, false);
  assert.equal(measurement({ ...recorded, estimatedServerAtClientReceive: "0000-01-01T00:00:00.000Z", validFrom: "9999-12-31T23:59:59.998Z", validUntil: "9999-12-31T23:59:59.999Z", uncertaintyMs: Number.MAX_SAFE_INTEGER }).ok, true);
  assert.equal(measurement({ ...recorded, confidence: 1 }).ok, false);
});

test("success, unusable duplicate and expiry boundaries are distinct for both stages", () => {
  for (const [check, value, firstStatus] of [[probeResult, issued, "issued"], [commitResult, completed, "recorded"]]) {
    assert.equal(check({ ...value, status: "duplicate", usable: false }).ok, true);
    assert.equal(check({ ...value, status: "duplicate", usable: false, observedAt: later }).ok, true);
    assert.equal(check({ ...value, observedAt: later }).ok, false);
    assert.equal(check({ ...value, usable: false }).ok, false);
    assert.equal(check({ ...value, observedAt: "2026-11-03T23:59:59.999Z" }).ok, false);
    assert.equal(check({ ...value, status: [firstStatus] }).ok, false);
    assert.equal(check({ ...value, usable: [true] }).ok, false);
  }
});

test("results detach their nested challenge or measurement without changing nonce or receipt identity", () => {
  for (const [check, value, key] of [[probeResult, issued, "challenge"], [commitResult, completed, "measurement"]]) {
    const input = JSON.parse(JSON.stringify(value)), parsed = check(input); assert.equal(parsed.ok, true);
    assert.notEqual(input[key], parsed.value[key]); input[key].captureStreamId = "changed";
    assert.equal(parsed.value[key].captureStreamId, "stream");
    parsed.value[key].clientClockGeneration = "copy-change"; assert.equal(input[key].clientClockGeneration, "generation");
  }
});

test("both stages use exact failure variants without coercion, credential leakage or stage mixing", () => {
  const valid = [...["invalid_payload", "unauthorized", "device_denied", "invalid_measurement"].map(reason => ({ status: "rejected", reason })),
    ...["idempotency_conflict", "identity_conflict", "stream_inactive", "challenge_consumed"].map(reason => ({ status: "conflict", reason })),
    { status: "retryable_error", reason: "dependency_failure" }];
  for (const check of [probeResult, commitResult]) for (const value of valid) {
    assert.deepEqual(check(value), { ok: true, value });
    assert.equal(check({ ...value, reason: [value.reason] }).ok, false);
    assert.equal(check({ ...value, status: [value.status] }).ok, false);
    assert.equal(check({ ...value, nonce }).ok, false);
  }
});
