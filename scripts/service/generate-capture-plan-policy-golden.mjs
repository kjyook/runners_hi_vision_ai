import fs from "node:fs";
import crypto from "node:crypto";
import { createRequire } from "node:module";
import { URL } from "node:url";
const require = createRequire(import.meta.url);
const api = require("../../packages/contracts/dist/service/capture-plan-policy.js");
const validators = { request: api.validateCapturePlanPolicyRequest, policy: api.validateCapturePlanPolicyReceipt, result: api.validateCapturePlanPolicyResult };
const request = { schemaVersion: 1, requestId: "request", facilityId: "facility", studentId: "student", deviceId: "device", captureStreamId: "stream" };
const policy = { schemaVersion: 1, policyReceiptId: "policy-receipt", facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", sessionRevision: 1, clientInstanceId: "client", captureStreamId: "stream", bindingRevision: "binding-v1", settingsVersion: "settings-test-v1",
  capture: { version: "sampling-test-v1", analysisScheduleVersion: "analysis-test-v1", cadenceMs: 20000, maxLatenessMs: 500, frameTimeoutMs: 5000, processingTimeoutMs: 10000, mimeType: "image/jpeg", targetScope: "assigned_study_place" },
  policyHash: "a".repeat(64), issuedAt: "2026-11-04T00:00:00.000Z", validUntil: "2026-11-04T01:00:00.000Z" };
const bases = { request, policy, result: { status: "ready", requestId: "request", policy, observedAt: "2026-11-04T00:01:00.000Z", usable: true } };
const cases = [], clone = value => JSON.parse(JSON.stringify(value));
function add(kind, input, name = `${kind}-${cases.length}`) { cases.push({ name, kind, input, expected: validators[kind](input) }); }
function paths(value, prefix = []) { return Object.entries(value).flatMap(([key, item]) => [[...prefix, key], ...(item && typeof item === "object" && !Array.isArray(item) ? paths(item, [...prefix, key]) : [])]); }
function change(kind, path, value) { const input = clone(bases[kind]);let at = input;for (const key of path.slice(0, -1))at = at[key];at[path.at(-1)] = value;add(kind, input); }
for (const [kind, base] of Object.entries(bases)) {
  add(kind, clone(base), `valid-${kind}`);
  for (const input of [null, [], "private", 1, true, {}])add(kind, input);
  for (const path of paths(base)) {
    const input = clone(base);let at = input;for (const key of path.slice(0, -1))at = at[key];delete at[path.at(-1)];add(kind, input);
    for (const value of [null, [], {}, true, false, "", "private\n", [0]])change(kind, path, value);
  }
  const objects = [[], ...paths(base).filter(path => { let at = base;for (const key of path)at = at[key];return at && typeof at === "object" && !Array.isArray(at); })];
  for (const path of objects)for (const extra of ["accountId", "authSessionKeyHash", "nonce", "folderId", "localPath", "imageBytes", "storagePolicy", "__proto__"]) {
    const input = clone(base);let at = input;for (const key of path)at = at[key];Object.defineProperty(at, extra, { value: "private", enumerable: true });add(kind, input);
  }
}
for (const kind of ["policy", "result"])for (const path of paths(bases[kind])) {
  let value = bases[kind];for (const key of path)value = value[key];
  if (typeof value === "number")for (const n of [-9007199254740992, -1, -0, 0, Number.MIN_VALUE, 0.5, 1, 1.5, 19999, 20000, 2147483647, 2147483648, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER + 1, 1e100])change(kind, path, n);
}
for (const [kind, base] of Object.entries(bases))for (const path of paths(base)) {
  const key = path.at(-1);let original = base;for (const part of path)original = original[part];
  if (typeof original !== "string") continue;
  if (key.endsWith("Id") || key === "bindingRevision")for (const value of ["a", "a".repeat(128), "a".repeat(129), "a\n", "a\r\n", "a.b", "학생", "-a", "a b", "a\u0000", "a/other"] )change(kind, path, value);
  if (key === "version" || key.endsWith("Version"))for (const value of ["v1._:-2", "v".repeat(128), "v".repeat(129), "v1\n", "v1\r", "a b", "v1\u0000", "버전"])change(kind, path, value);
  if (key === "policyHash")for (const value of ["a".repeat(64), "0".repeat(64), "A".repeat(64), "a".repeat(63), "a".repeat(65), "a".repeat(64) + "\n"])change(kind, path, value);
}
for (const [field, values] of Object.entries({
  policyReceiptId: ["a", "a".repeat(128), "a".repeat(129), "a\n", "a\r", "a.b", "학생", "-a"],
  settingsVersion: ["v1._:-2", "a".repeat(128), "a".repeat(129), "v1\n", "v1\r", "a b"],
  policyHash: ["a".repeat(64), "0".repeat(64), "A".repeat(64), "a".repeat(63), "a".repeat(65), "a".repeat(64) + "\n"],
}))for (const value of values)change("policy", [field], value);
for (const time of ["0000-01-01T00:00:00.000Z", "9999-12-31T23:59:59.999Z", "2026-02-30T00:00:00.000Z", "2026-11-04T00:00:00Z", "2026-11-04T09:00:00.000+09:00", "2026-11-04T00:00:00.000Z\n"]) {
  change("policy", ["issuedAt"], time);change("policy", ["validUntil"], time);change("result", ["observedAt"], time);
}
for (const cadenceMs of [1, 2, 20000, 2147483647])for (const maxLatenessMs of [0, cadenceMs - 1, cadenceMs, cadenceMs + 1])add("policy", { ...policy, capture: { ...policy.capture, cadenceMs, maxLatenessMs } });
for (const mimeType of ["image/jpeg", "image/png", "image/webp", "image/jpg", "IMAGE/JPEG", "image/jpeg\n"])change("policy", ["capture", "mimeType"], mimeType);
for (const targetScope of ["assigned_study_place", "unresolved", "student", "assigned_study_place\n"])change("policy", ["capture", "targetScope"], targetScope);
for (const [status, reasons] of Object.entries({ unavailable: ["settings_not_configured"], conflict: ["idempotency_conflict"], rejected: ["stream_unavailable"], retryable_error: ["dependency_failure", "capacity_exceeded"] })) {
  for (const reason of reasons) { add("result", { status, requestId: "request", reason });add("result", { status: [status], requestId: "request", reason });add("result", { status, requestId: "request", reason: [reason] });add("result", { status, requestId: "request", reason, policy }); }
  add("result", { status, requestId: "request", reason: "made_up" });add("result", { status, reason: reasons[0] });
}
for (const usable of [false, null, 0, 1, "true"])change("result", ["usable"], usable);
for (const observedAt of ["2026-11-03T23:59:59.999Z", policy.issuedAt, "2026-11-04T00:59:59.999Z", policy.validUntil, "2026-11-04T01:00:00.001Z"])for (const usable of [false, true])add("result", { ...bases.result, observedAt, usable });
for (const status of ["ready", "unavailable", "conflict", "rejected", "retryable_error"])for (const reason of ["settings_not_configured", "idempotency_conflict", "stream_unavailable", "dependency_failure", "capacity_exceeded"])add("result", { status, requestId: "request", reason });
for (const issuedAt of ["0000-01-01T00:00:00.000Z", policy.issuedAt, policy.validUntil, "9999-12-31T23:59:59.999Z"])for (const validUntil of ["0000-01-01T00:00:00.000Z", policy.issuedAt, policy.validUntil, "9999-12-31T23:59:59.999Z"])add("policy", { ...policy, issuedAt, validUntil });
add("policy", { ...policy, validUntil: policy.issuedAt });add("policy", { ...policy, issuedAt: policy.validUntil, validUntil: policy.issuedAt });
const output = JSON.stringify(cases, null, 2) + "\n";
fs.writeFileSync(new URL("../../backend/src/test/resources/capture-plan-policy-golden.json", import.meta.url), output);
console.log(JSON.stringify({ generatedBy: "actual TypeScript capture-plan-policy validators; no Java output", total: cases.length, counts: Object.fromEntries(Object.keys(validators).map(kind => [kind, cases.filter(row => row.kind === kind).length])), sha256: crypto.createHash("sha256").update(output).digest("hex"), jsonOnly: true }));
