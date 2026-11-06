import assert from "node:assert/strict";
import { test } from "node:test";
import { createCaptureTimeSource, isCaptureTimeReading } from "./capture-time.ts";
const base = Date.parse("2026-11-04T03:00:00.000Z");
const at = value => new Date(value).toISOString();
const policy = () => ({ maxWallJumpMs: 2, frameTimingBudgetMs: 2, maxUncertaintyMs: 1000 });
function harness(custom = {}) {
  const state = { wall: base + 50_000, mono: 100, walls: 0, monos: 0, generation: 0 };
  const config = { wallNow: () => { state.walls++; return state.wall; }, monotonicNow: () => { state.monos++; return state.mono; },
    nextGeneration: () => `generation-${++state.generation}`, policy: policy(), ...custom };
  const source = createCaptureTimeSource(config);
  return { source, state, config, advance(ms) { state.wall += ms; state.mono += ms; } };
}
function measurement(sample, changes = {}) {
  return { schemaVersion: 1, clockSyncId: "sync-1", captureStreamId: "stream", clientClockGeneration: sample.generation,
    clientReceivedMonoMs: sample.monotonicMs, estimatedServerAtClientReceive: at(base), uncertaintyMs: 10,
    validFrom: at(base + 5), validUntil: at(base + 1000), policyVersion: "clock-test-v1", maxDriftPpm: 100, ...changes };
}
function installed(custom) {
  const h = harness(custom); const receipt = h.source.sample(); const input = measurement(receipt);
  assert.equal(h.source.install(input, receipt, "stream"), true); return { ...h, receipt, input };
}
const invalidClock = error => error instanceof Error && error.message === "capture_clock_invalid";

test("raw readings use one clock point and never invent server confidence", () => {
  const h = harness(); assert.equal(h.source.generation(), "generation-1"); assert.equal(h.state.walls, 0); assert.equal(h.state.monos, 0);
  const reading = h.source.read(); assert.equal(h.state.walls, 1); assert.equal(h.state.monos, 1);
  assert.deepEqual(reading, { capturedAt: at(h.state.wall), clockSyncId: null, clockUncertaintyMs: null, generation: "generation-1", observedMonotonicMs: 100 });
  assert.equal(isCaptureTimeReading(reading), true); assert.ok(Object.isFrozen(reading));
  assert.throws(() => { reading.clockSyncId = "invented"; }, TypeError);
  h.config.policy.frameTimingBudgetMs = 9000; assert.equal(h.source.frameTimingBudgetMs, 2);
});
test("immutable profile advances by monotonic elapsed instead of raw wall offset", () => {
  const h = installed(); h.advance(10.25); const reading = h.source.read();
  assert.equal(reading.capturedAt, at(base + 10)); assert.equal(reading.clockSyncId, "sync-1");
  assert.ok(reading.clockUncertaintyMs >= 13); assert.equal(reading.observedMonotonicMs, 110.25); assert.notEqual(reading.capturedAt, at(h.state.wall));
  const fixed = { ...reading }; h.input.estimatedServerAtClientReceive = at(base + 500); h.input.clockSyncId = "changed";
  h.advance(1); const later = h.source.read(); assert.equal(later.clockSyncId, "sync-1"); assert.equal(later.capturedAt, at(base + 11));
  h.source.reset(); assert.deepEqual(reading, fixed); assert.equal(h.source.read().clockSyncId, null);
});
test("validFrom and exclusive validity end do not rotate an unchanged axis", () => {
  const h = installed(); assert.equal(h.source.read().clockSyncId, null);
  h.advance(5); assert.equal(h.source.read().clockSyncId, "sync-1");
  h.advance(994); assert.equal(h.source.read().clockSyncId, "sync-1");
  h.advance(1); const reading = h.source.read(); assert.equal(reading.clockSyncId, null); assert.equal(reading.generation, "generation-1");
  assert.equal(h.source.install(h.input, h.receipt, "stream"), false);
});
test("uncertainty is never clipped to a policy ceiling", () => {
  const h = harness({ policy: { ...policy(), maxUncertaintyMs: 12 } }); const sample = h.source.sample();
  assert.equal(h.source.install(measurement(sample), sample, "stream"), false);
  h.advance(10); assert.equal(h.source.read().clockUncertaintyMs, null);
  const second = harness({ policy: { ...policy(), maxUncertaintyMs: 13 } }); const receipt = second.source.sample();
  assert.equal(second.source.install(measurement(receipt, { maxDriftPpm: 100_000 }), receipt, "stream"), true);
  second.advance(10); assert.equal(second.source.read().clockSyncId, null);
});
test("extreme finite uncertainty or UTC estimates cannot wrap into a trusted frame", () => {
  const hugeBudget = harness({ policy: { ...policy(), frameTimingBudgetMs: Number.MAX_SAFE_INTEGER, maxUncertaintyMs: Number.MAX_SAFE_INTEGER } });
  const receipt = hugeBudget.source.sample(); assert.equal(hugeBudget.source.install(measurement(receipt), receipt, "stream"), false);
  assert.equal(hugeBudget.source.read().clockSyncId, null);
  const h = installed({ policy: { maxWallJumpMs: Number.MAX_SAFE_INTEGER, frameTimingBudgetMs: 0, maxUncertaintyMs: Number.MAX_SAFE_INTEGER } });
  h.state.mono = Number.MAX_SAFE_INTEGER; const reading = h.source.read();
  assert.equal(reading.clockSyncId, null); assert.equal(reading.capturedAt, at(h.state.wall)); assert.equal(reading.generation, "generation-1");
});
test("wall and monotonic discontinuities invalidate profiles and preserve earlier frames", () => {
  const h = installed(); h.advance(10); const original = h.source.read();
  h.state.wall += 3; const jumped = h.source.read(); assert.equal(jumped.generation, "generation-2"); assert.equal(jumped.clockSyncId, null);
  assert.equal(h.source.install(h.input, h.receipt, "stream"), false);
  const receipt = h.source.sample(); assert.equal(h.source.install(measurement(receipt, { validFrom: at(base), clockSyncId: "sync-2" }), receipt, "stream"), true);
  h.state.mono -= 1; const reversed = h.source.read(); assert.equal(reversed.generation, "generation-3"); assert.equal(reversed.clockSyncId, null);
  assert.equal(original.clockSyncId, "sync-1"); assert.equal(original.generation, "generation-1");
});
test("jump equality is allowed and explicit reset always rotates", () => {
  const h = installed(); h.state.wall += 2; assert.equal(h.source.sample().generation, "generation-1");
  h.source.reset(); assert.equal(h.source.generation(), "generation-2"); h.source.reset(); assert.equal(h.source.generation(), "generation-3");
  assert.equal(h.source.read().clockSyncId, null);
});
test("invalid wall or monotonic values cannot retain calibration", () => {
  for (const [field, value] of [["wall", NaN], ["wall", Infinity], ["wall", 8.64e15], ["mono", -1], ["mono", NaN], ["mono", Number.MAX_SAFE_INTEGER + 1]]) {
    const h = installed(); const previous = h.state[field]; h.state[field] = value;
    assert.throws(() => h.source.read(), invalidClock); h.state[field] = previous;
    assert.equal(h.source.read().clockSyncId, null); assert.equal(h.source.generation(), "generation-2");
  }
});
test("duplicate or invalid generations fail closed until a fresh explicit reset", () => {
  const names = ["same", "same", "fresh"]; const h = harness({ nextGeneration: () => names.shift() });
  assert.throws(() => h.source.reset(), invalidClock); assert.throws(() => h.source.generation(), invalidClock); assert.throws(() => h.source.read(), invalidClock);
  h.source.reset(); assert.equal(h.source.generation(), "fresh"); assert.equal(h.source.read().clockSyncId, null);
  for (const id of ["", "bad.id", "bad\n", ["id"], undefined]) assert.throws(() => harness({ nextGeneration: () => id }), invalidClock);
});
test("install binds exact receipt, stream, generation and monotonic chronology", () => {
  const h = harness(); const receipt = h.source.sample(); const input = measurement(receipt);
  for (const changes of [{ captureStreamId: "other" }, { clientClockGeneration: "other" }, { clientReceivedMonoMs: 100.25 }, { schemaVersion: 2 }])
    assert.equal(h.source.install({ ...input, ...changes }, receipt, "stream"), false);
  assert.equal(h.source.install(input, { ...receipt, generation: "other" }, "stream"), false);
  assert.equal(h.source.install(input, { ...receipt, wallAt: "bad" }, "stream"), false);
  const future = { ...receipt, monotonicMs: 101 }; assert.equal(h.source.install(measurement(future), future, "stream"), false);
  assert.equal(h.source.install(input, { ...receipt }, "stream"), true);
  h.source.reset(); assert.equal(h.source.install(input, receipt, "stream"), false);
});
test("late older or changed same-point profiles cannot replace a newer receipt", () => {
  const h = installed(); assert.equal(h.source.install({ ...h.input }, { ...h.receipt }, "stream"), true);
  assert.equal(h.source.install({ ...h.input, clockSyncId: "changed-id" }, h.receipt, "stream"), false);
  h.advance(1); const newerReceipt = h.source.sample(); const newer = measurement(newerReceipt, { clockSyncId: "sync-2", validFrom: at(base) });
  assert.equal(h.source.install(newer, newerReceipt, "stream"), true); assert.equal(h.source.install(h.input, h.receipt, "stream"), false);
  h.advance(5); assert.equal(h.source.read().clockSyncId, "sync-2");
});
test("another capture stream requires an explicit source reset", () => {
  const h = installed(); h.advance(1); const receipt = h.source.sample();
  assert.equal(h.source.install(measurement(receipt, { captureStreamId: "another", clockSyncId: "sync-2" }), receipt, "another"), false);
  h.source.reset(); const fresh = h.source.sample();
  assert.equal(h.source.install(measurement(fresh, { captureStreamId: "another", clockSyncId: "sync-2" }), fresh, "another"), true);
});
test("install samples again and rejects a discontinuity since receipt", () => {
  const h = harness(); const receipt = h.source.sample(); h.state.wall += 50;
  assert.equal(h.source.install(measurement(receipt), receipt, "stream"), false); assert.equal(h.source.generation(), "generation-2");
  assert.equal(h.source.read().clockSyncId, null);
});
test("hidden/accessor/nonfinite data cannot become an installed profile or frame", () => {
  const h = harness(); const receipt = h.source.sample(); let calls = 0;
  const hidden = measurement(receipt); Object.defineProperty(hidden, "private", { value: "secret", enumerable: false });
  const accessor = measurement(receipt); Object.defineProperty(accessor, "uncertaintyMs", { get() { calls++; throw new Error("secret"); }, enumerable: true });
  const symbol = measurement(receipt); symbol[Symbol("private")] = "secret";
  for (const input of [hidden, accessor, symbol, null, [], { ...measurement(receipt), maxDriftPpm: NaN }]) assert.equal(h.source.install(input, receipt, "stream"), false);
  assert.equal(calls, 0);
  const good = { capturedAt: at(base), clockSyncId: "sync", clockUncertaintyMs: 0.25, generation: "generation", observedMonotonicMs: 0.125 };
  assert.equal(isCaptureTimeReading(good), true); assert.equal(isCaptureTimeReading({ ...good, clockUncertaintyMs: 0 }), true);
  for (const changes of [{ capturedAt: "bad" }, { clockSyncId: null }, { clockSyncId: ["sync"] }, { clockUncertaintyMs: [] }, { generation: ["generation"] }, { observedMonotonicMs: Infinity }, { private: true }])
    assert.equal(isCaptureTimeReading({ ...good, ...changes }), false);
  const getter = { ...good }; Object.defineProperty(getter, "generation", { get() { calls++; return "generation"; }, enumerable: true });
  assert.equal(isCaptureTimeReading(getter), false); assert.equal(calls, 0);
});
test("policies and clock ports are explicit and have no invalid-value fallback", () => {
  for (const invalid of [null, {}, { ...policy(), maxWallJumpMs: -1 }, { ...policy(), frameTimingBudgetMs: NaN }, { ...policy(), maxUncertaintyMs: 0 }, { ...policy(), maxUncertaintyMs: Infinity }])
    assert.throws(() => harness({ policy: invalid }), /invalid_capture_time_options/);
  assert.throws(() => harness({ wallNow: 1 }), /invalid_capture_time_options/); assert.throws(() => harness({ extra: "private" }), /invalid_capture_time_options/);
  const h = harness({ policy: { maxWallJumpMs: 0, frameTimingBudgetMs: 0, maxUncertaintyMs: Number.MAX_SAFE_INTEGER } }); const receipt = h.source.sample();
  assert.equal(h.source.install(measurement(receipt, { validFrom: at(base), maxDriftPpm: 0 }), receipt, "stream"), true);
  assert.equal(h.source.read().clockUncertaintyMs, 11);
});
function decimal(value) {
  const [mantissa, rawExponent = "0"] = String(value).toLowerCase().split("e");
  const fraction = (mantissa.split(".")[1] ?? "").length; const exponent = Number(rawExponent) - fraction; const digits = BigInt(mantissa.replace(".", ""));
  return exponent >= 0 ? [digits * 10n ** BigInt(exponent), 1n] : [digits, 10n ** BigInt(-exponent)];
}
function add(a, b) { return [a[0] * b[1] + b[0] * a[1], a[1] * b[1]]; }
function exactMinimum(uncertainty, roundedDelta, drift, frame) {
  const ppm = decimal(drift); const sum = add(add(add(decimal(uncertainty), [BigInt(roundedDelta) * ppm[0], ppm[1] * 1_000_000n]), decimal(frame)), [1n, 2n]);
  return (sum[0] + sum[1] - 1n) / sum[1];
}
test("floating uncertainty never underclaims an independent decimal server minimum", () => {
  let cases = 0;
  for (const drift of [0, 100, 1 / 3, 999999.9999999999, Number.MIN_VALUE]) for (const frame of [0, 0.5, 0.1]) for (const elapsed of [0.5, 1.125, 1_000_000]) {
    const h = harness({ policy: { maxWallJumpMs: 10, frameTimingBudgetMs: frame, maxUncertaintyMs: Number.MAX_SAFE_INTEGER } }); const receipt = h.source.sample();
    const input = measurement(receipt, { uncertaintyMs: 100, validFrom: at(base), validUntil: at(base + 2_000_000), maxDriftPpm: drift });
    assert.equal(h.source.install(input, receipt, "stream"), true); h.advance(elapsed); const reading = h.source.read(); assert.equal(reading.clockSyncId, "sync-1");
    assert.ok(BigInt(reading.clockUncertaintyMs) >= exactMinimum(100, Math.abs(Date.parse(reading.capturedAt) - base), drift, frame)); cases++;
  }
  assert.equal(cases, 45);
});
