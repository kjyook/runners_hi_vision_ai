import assert from "node:assert/strict";
import fs from "node:fs";
import { URL } from "node:url";
import test from "node:test";
import { validateCapturePlanPolicyRequest as request, validateCapturePlanPolicyReceipt as policy, validateCapturePlanPolicyResult as result } from "../dist/service/capture-plan-policy.js";
const rows = JSON.parse(fs.readFileSync(new URL("../../../backend/src/test/resources/capture-plan-policy-golden.json", import.meta.url), "utf8"));
const validators = { request, policy, result }, fixture = kind => JSON.parse(JSON.stringify(rows.find(row => row.name === `valid-${kind}`).input));
const bad = { ok: false, issues: [{ code: "invalid_shape", path: "capturePlanPolicy" }] };
test("actual validator JSON corpus covers exact DTOs, periods and existing capture-policy boundaries", () => {
  assert.ok(rows.length >= 1200);for (const row of rows)assert.deepEqual(validators[row.kind](row.input), row.expected, row.name);
  for (const status of ["ready", "unavailable", "conflict", "rejected", "retryable_error"])assert.ok(rows.some(row => row.kind === "result" && row.input?.status === status && row.expected.ok));
});
test("accepted data detach and freeze while original policy never gets modified or frozen", () => {
  for (const kind of Object.keys(validators)) { const input = fixture(kind), accepted = validators[kind](input);assert.equal(accepted.ok, true);assert.notEqual(input, accepted.value);assert.equal(Object.isFrozen(input), false);assert.equal(Object.isFrozen(accepted.value), true); }
  const input = fixture("result"), accepted = result(input);assert.equal(Object.isFrozen(accepted.value.policy.capture), true);assert.equal(Object.isFrozen(input.policy.capture), false);
  input.policy.capture.cadenceMs = 1;assert.equal(accepted.value.policy.capture.cadenceMs, 20000);assert.throws(() => { accepted.value.policy.capture.version = "changed"; }, TypeError);
});
test("hidden, symbol, accessor and serialization fields cannot smuggle identity or local image information", () => {
  for (const kind of Object.keys(validators))for (const attach of [
    target => { target[Symbol("private")] = "secret"; }, target => Object.defineProperty(target, "hidden", { value: "secret" }),
    target => { target.accountId = "private"; }, target => { target.folderId = "private"; }, target => { target.imageBytes = "private"; }, target => { target.toJSON = () => fixture(kind); },
  ]) { const input = fixture(kind);attach(input);assert.deepEqual(validators[kind](input), bad); }
  for (const attach of [target => { target[Symbol("private")] = "secret"; }, target => Object.defineProperty(target, "hidden", { value: "secret" }), target => { target.localPath = "private"; }]) {
    const input = fixture("policy");attach(input.capture);assert.deepEqual(policy(input), bad);
  }
  let reads = 0;const input = fixture("policy");Object.defineProperty(input.capture, "version", { enumerable: true, get() { reads++;return "test"; } });assert.deepEqual(policy(input), bad);assert.equal(reads, 0);
});
test("cycles, foreign prototypes, unsupported values and depth fail with one sanitized issue", () => {
  for (const value of [undefined, NaN, Infinity, -Infinity, 1n, () => 1, new Date(), new Number(1), new Map(), new Set()]) { const input = fixture("policy");input.capture.cadenceMs = value;assert.deepEqual(policy(input), bad); }
  const cycle = fixture("policy");cycle.capture = cycle;assert.deepEqual(policy(cycle), bad);
  const inherited = Object.create(fixture("request"));assert.deepEqual(request(inherited), bad);
  const deep = fixture("request");let at = deep;for (let n = 0; n < 80; n++) { at.extra = {};at = at.extra; }assert.deepEqual(request(deep), bad);
  const acceptedNullPrototype = Object.assign(Object.create(null), fixture("request"));assert.equal(request(acceptedNullPrototype).ok, true);
});
test("wire hash is an identifier while canonical hash semantics remain server-owned", () => {
  const input = fixture("policy");input.policyHash = "b".repeat(64);assert.equal(policy(input).ok, true);
  input.policyHash = "B".repeat(64);assert.deepEqual(policy(input), bad);
  const expired = fixture("result");expired.usable = false;expired.observedAt = "2026-11-05T00:00:00.000Z";assert.equal(result(expired).ok, true);
});
test("ready observations cannot predate issuance and usable has an exclusive expiry", () => {
  const input = fixture("result");for (const usable of [true, false])assert.deepEqual(result({ ...input, observedAt: "2026-11-03T23:59:59.999Z", usable }), bad);
  assert.equal(result({ ...input, observedAt: input.policy.issuedAt }).ok, true);
  assert.deepEqual(result({ ...input, observedAt: input.policy.validUntil, usable: true }), bad);
  assert.equal(result({ ...input, observedAt: input.policy.validUntil, usable: false }).ok, true);
  assert.equal(result({ ...input, observedAt: "2026-11-04T00:59:59.999Z", usable: true }).ok, true);
});
