import assert from "node:assert/strict";
import fs from "node:fs";
import { URL } from "node:url";
import test from "node:test";
import {
  validateStudentCaptureSettingsQuery as query, validateStudentCaptureSettings as settings,
  validateStudentCaptureFacilitySettings as facility, validateStudentCaptureSettingsResult as result,
} from "../dist/service/student-capture-settings.js";
const rows = JSON.parse(fs.readFileSync(new URL("../../../backend/src/test/resources/student-capture-settings-golden.json", import.meta.url), "utf8"));
const validators = { query, settings, facility, result };
const base = kind => JSON.parse(JSON.stringify(rows.find(row => row.name === `valid-${kind}`).input));
const bad = { ok: false, issues: [{ code: "invalid_shape", path: "captureSettings" }] };

test("deterministic JSON corpus preserves exact configuration and cross-field boundaries", () => {
  assert.ok(rows.length >= 1600);
  for (const row of rows) assert.deepEqual(validators[row.kind](row.input), row.expected, row.name);
  assert.equal(settings({ ...base("settings"), clock: { maxWallJumpMs: 0.25, frameTimingBudgetMs: 0.5, maxUncertaintyMs: Number.MIN_VALUE } }).ok, true);
});

test("successful settings detach and freeze without freezing caller-owned records", () => {
  const input = base("settings"), accepted = settings(input);
  assert.equal(accepted.ok, true);assert.notEqual(input, accepted.value);
  for (const key of ["capture", "storage", "camera", "clock", "delivery"]) {
    assert.notEqual(input[key], accepted.value[key]);assert.equal(Object.isFrozen(accepted.value[key]), true);
    assert.equal(Object.isFrozen(input[key]), false);
  }
  input.capture.cadenceMs = 1;assert.equal(accepted.value.capture.cadenceMs, 20000);
  assert.throws(() => { accepted.value.capture.cadenceMs = 1; }, TypeError);
  const acceptedResult = result(base("result"));assert.equal(acceptedResult.ok, true);
  assert.equal(Object.isFrozen(acceptedResult.value.settings.clock), true);
  assert.equal(Object.isFrozen(query(base("query")).value), true);
  assert.equal(Object.isFrozen(facility(base("facility")).value.storage), true);
});

test("private fields cannot be hidden by JSON serialization or accessor evaluation", () => {
  for (const kind of Object.keys(validators)) for (const attach of [
    target => { target[Symbol("private")] = "secret"; },
    target => Object.defineProperty(target, "secret", { value: "hidden" }),
    target => { target.rawPhoto = "private"; },
    target => { target.localPath = "/private/path"; },
    target => { target.toJSON = () => base(kind); },
  ]) {
    const input = base(kind);attach(input);assert.deepEqual(validators[kind](input), bad);
  }
  for (const key of ["capture", "storage", "camera", "clock", "delivery"]) {
    const input = base("settings");input[key][Symbol("private")] = "secret";assert.deepEqual(settings(input), bad);
    const hidden = base("settings");Object.defineProperty(hidden[key], "secret", { value: "hidden" });assert.deepEqual(settings(hidden), bad);
  }
  let reads = 0;const input = base("settings");
  Object.defineProperty(input.capture, "version", { enumerable: true, get() { reads++;return "v1"; } });
  assert.deepEqual(settings(input), bad);assert.equal(reads, 0);
});

test("non-JSON values, cyclic objects and foreign prototypes fail with the same sanitized issue", () => {
  for (const value of [undefined, NaN, Infinity, -Infinity, 1n, () => 1, new Date(), new Number(1), new Map(), new Set()]) {
    const input = base("settings");input.camera.jpegQuality = value;assert.deepEqual(settings(input), bad);
  }
  const cycle = base("settings");cycle.clock = cycle;assert.deepEqual(settings(cycle), bad);
  const deep = base("settings");let cursor = deep;for (let n = 0; n < 80; n++) cursor = cursor.private = {};assert.deepEqual(settings(deep), bad);
  const foreign = Object.assign(Object.create({ hidden: "secret" }), base("query"));assert.deepEqual(query(foreign), bad);
  const nullPrototype = Object.assign(Object.create(null), base("query"));assert.equal(query(nullPrototype).ok, true);
  const sparse = base("settings");sparse.camera.width = Array(1);assert.deepEqual(settings(sparse), bad);
  const throwing = new Proxy({}, { ownKeys() { throw new Error("private secret"); } });assert.deepEqual(query(throwing), bad);
  assert.equal(JSON.stringify(settings(cycle)).includes("private"), false);
});

test("missing facility policy and security failures never produce a usable setting", () => {
  for (const failure of [
    { status: "unavailable", reason: "settings_not_configured" },
    { status: "rejected", reason: "invalid_payload" }, { status: "rejected", reason: "unauthorized" },
    { status: "rejected", reason: "device_denied" }, { status: "retryable_error", reason: "dependency_failure" },
  ]) {
    const checked = result(failure);assert.equal(checked.ok, true);assert.deepEqual(checked.value, failure);
    assert.equal(Object.hasOwn(checked.value, "settings"), false);
  }
  for (const value of ["a\n", "a\r", "a\r\n", "a\u2028", "a ", "a/../b"]) {
    assert.deepEqual(query({ ...base("query"), deviceId: value }), bad);
    assert.deepEqual(settings({ ...base("settings"), policyVersion: value }), bad);
  }
});
