import fs from "node:fs";
import crypto from "node:crypto";
import { createRequire } from "node:module";
import { URL } from "node:url";
const require = createRequire(import.meta.url);
// Only the actual TypeScript validators produce expectations. Java results are never inputs.
const api = require("../../packages/contracts/dist/service/student-capture-settings.js");
const validators = {
  query: api.validateStudentCaptureSettingsQuery, settings: api.validateStudentCaptureSettings,
  facility: api.validateStudentCaptureFacilitySettings, result: api.validateStudentCaptureSettingsResult,
};
const query = { schemaVersion: 1, facilityId: "facility", studentId: "student", deviceId: "device" };
const facility = {
  facilityId: "facility",
  capture: { version: "sampling-test-v1", analysisScheduleVersion: "analysis-test-v1", cadenceMs: 20000, maxLatenessMs: 500,
    frameTimeoutMs: 5000, processingTimeoutMs: 10000, mimeType: "image/jpeg", targetScope: "assigned_study_place" },
  storage: { version: "retention-test-v1", retentionDays: 7, maxLocalImageBytes: 100000000, minFreeBytes: 0, maxTransferGraceMs: 5000 },
  camera: { width: 640, height: 480, jpegQuality: 0.8 },
  delivery: { maxRecords: 5000, maxPayloadBytes: 16777216, maxAttempts: 10, retryDelayMs: 5000,
    entryTtlMs: 86400000, ackRetentionMs: 3600000, leaseMs: 30000, pollMs: 1000 },
  maintenanceIntervalMs: 3600000,
};
const settings = { ...query, policyVersion: "capture-test-v1", ...facility,
  clock: { maxWallJumpMs: 10, frameTimingBudgetMs: 10, maxUncertaintyMs: 10000 } };
const result = { status: "ready", settings, observedAt: "2026-11-04T00:00:00.000Z" };
const bases = { query, settings, facility, result }, cases = [];
const clone = value => JSON.parse(JSON.stringify(value));
function add(kind, input, name = `${kind}-${cases.length}`) { cases.push({ name, kind, input, expected: validators[kind](input) }); }
function change(kind, path, value) { const target = clone(bases[kind]); let nested = target;for (const key of path.slice(0, -1)) nested = nested[key];nested[path.at(-1)] = value;add(kind, target); }
function paths(value, prefix = []) { return Object.entries(value).flatMap(([key, item]) => [[...prefix, key], ...(item && typeof item === "object" && !Array.isArray(item) ? paths(item, [...prefix, key]) : [])]); }
for (const [kind, base] of Object.entries(bases)) {
  add(kind, base, `valid-${kind}`);
  for (const input of [null, [], "private", 1, true, {}]) add(kind, input);
  for (const path of paths(base)) {
    const target = clone(base);let nested = target;for (const key of path.slice(0, -1)) nested = nested[key];delete nested[path.at(-1)];add(kind, target);
    for (const value of [null, [], {}, true, false, "", "private\n", [nested[path.at(-1)]]]) change(kind, path, value);
  }
  const objects = [[], ...paths(base).filter(path => { let value = base;for (const key of path)value = value[key];return value && typeof value === "object" && !Array.isArray(value); })];
  for (const path of objects) for (const extra of ["nonce", "imageBytes", "localPath", "accountId", "modelConfidence", "__proto__"]) {
    const target = clone(base);let nested = target;for (const key of path)nested = nested[key];
    Object.defineProperty(nested, extra, { value: "private", enumerable: true });add(kind, target);
  }
}
for (const path of paths(settings).filter(path => { let value = settings;for (const key of path)value = value[key];return typeof value === "number"; })) {
  for (const number of [-9007199254740992, -1, -0, 0, Number.MIN_VALUE, 0.25, 1, 1.5, 7, 8192, 8193,
    19999, 20000, 2147483647, 2147483648, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER + 1, 1e100]) change("settings", path, number);
}
for (const [field, values] of Object.entries({
  facilityId: ["a", "a".repeat(128), "a".repeat(129), "a\n", "a\r\n", "a.b", "학생", "-a"],
  studentId: ["a\n", "a".repeat(128), "a".repeat(129)], deviceId: ["a\r", "a".repeat(128), "a".repeat(129)],
  policyVersion: ["v1._:-2", "a".repeat(128), "a".repeat(129), "v1\n", "v1\r", "a b"],
})) for (const value of values) change("settings", [field], value);
for (const mimeType of ["image/jpeg", "image/png", "image/webp", "image/jpg", "IMAGE/JPEG", "image/jpeg\n"]) change("settings", ["capture", "mimeType"], mimeType);
for (const targetScope of ["assigned_study_place", "unresolved", "student", "assigned_study_place\n"]) change("settings", ["capture", "targetScope"], targetScope);
for (const cadenceMs of [1, 2, 20000, 2147483647]) for (const maxLatenessMs of [0, cadenceMs - 1, cadenceMs, cadenceMs + 1]) {
  add("settings", { ...settings, capture: { ...settings.capture, cadenceMs, maxLatenessMs } });
}
for (const observedAt of ["0000-01-01T00:00:00.000Z", "9999-12-31T23:59:59.999Z", "2026-02-30T00:00:00.000Z",
  "2026-11-04T00:00:00Z", "2026-11-04T09:00:00.000+09:00", "2026-11-04T00:00:00.000Z\n"]) change("result", ["observedAt"], observedAt);
for (const [status, reasons] of Object.entries({ unavailable: ["settings_not_configured"], rejected: ["invalid_payload", "unauthorized", "device_denied"], retryable_error: ["dependency_failure"] })) {
  for (const reason of reasons) {
    add("result", { status, reason });add("result", { status: [status], reason });add("result", { status, reason: [reason] });
    add("result", { status, reason, settings });add("result", { status, reason, nonce: "private" });
  }
  add("result", { status, reason: "made_up" });
}
const output = JSON.stringify(cases, null, 2) + "\n";
fs.writeFileSync(new URL("../../backend/src/test/resources/student-capture-settings-golden.json", import.meta.url), output);
console.log(JSON.stringify({ generatedBy: "actual TypeScript student-capture-settings validators; no Java output", total: cases.length,
  counts: Object.fromEntries(Object.keys(validators).map(kind => [kind, cases.filter(row => row.kind === kind).length])),
  sha256: crypto.createHash("sha256").update(output).digest("hex"), jsonOnly: true,
  nonJsonBoundaries: "non-JSON, hidden/accessor/cycle/private fields are separate direct Node and Java tests" }));
