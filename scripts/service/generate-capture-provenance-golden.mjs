import fs from "node:fs";
import crypto from "node:crypto";
import { createRequire } from "node:module";
import { URL } from "node:url";
const require = createRequire(import.meta.url);
// The TypeScript validators are the oracle. No Java output is used.
const api = require("../../packages/contracts/dist/service/capture-provenance.js");
const validators = { request: api.validateCaptureStreamIssueRequest, binding: api.validateCaptureStreamBinding, result: api.validateCaptureStreamIssueResult };
const request = { schemaVersion: 1, requestId: "request", facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", sessionRevision: 1, clientInstanceId: "tab" };
const binding = { schemaVersion: 1, captureStreamId: "stream", bindingRevision: "binding-v1:1", facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", sessionRevision: 1, clientInstanceId: "tab", issuedAt: "2026-11-04T00:00:00.000Z", validUntil: "2026-11-04T00:10:00.000Z" };
const success = { status: "issued", requestId: "request", binding, observedAt: binding.issuedAt, usable: true };
const cases = [];
function add(kind, input) { cases.push({ kind, input, expected: validators[kind](input) }); }
const bases = { request, binding, result: success };
for (const [kind, value] of Object.entries(bases)) {
  add(kind, value);
  for (const bad of [null, [], [value], "wire", 1, false]) add(kind, bad);
  for (const key of Object.keys(value)) {
    const missing = { ...value }; delete missing[key]; add(kind, missing);
    for (const bad of [null, [], [value[key]], {}, "", -1, 0.5]) add(kind, { ...value, [key]: bad });
  }
  for (const key of ["accountId", "role", "proof", "nonce", "authSessionKeyHash", "receivedAt"]) add(kind, { ...value, [key]: "not-public" });
}
for (const sessionRevision of [Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER + 1, 0, -1, 0.1, "1", [1]]) {
  add("request", { ...request, sessionRevision }); add("binding", { ...binding, sessionRevision });
}
for (const captureStreamId of ["a".repeat(128), "a".repeat(129), "a:b", "a_b-2"]) add("binding", { ...binding, captureStreamId });
for (const bindingRevision of ["A.v1:cal-2_3", "a".repeat(128), "a".repeat(129), "../bad", ["valid"]]) add("binding", { ...binding, bindingRevision });
for (const dates of [
  { issuedAt: "0000-01-01T00:00:00.000Z", validUntil: "9999-12-31T23:59:59.999Z" },
  { issuedAt: binding.issuedAt, validUntil: binding.issuedAt },
  { issuedAt: binding.issuedAt, validUntil: "2026-11-03T23:59:59.999Z" },
  { issuedAt: binding.issuedAt, validUntil: "2026-11-04T09:10:00.000+09:00" },
  { issuedAt: "2026-02-30T00:00:00.000Z", validUntil: binding.validUntil },
]) add("binding", { ...binding, ...dates });
for (const status of ["issued", "duplicate"]) for (const usable of [true, false]) for (const observedAt of ["2026-11-03T23:59:59.999Z", binding.issuedAt, binding.validUntil, "2026-11-04T00:10:00.001Z"])
  add("result", { ...success, status, usable, observedAt });
const reasons = { rejected: ["invalid_payload", "unauthorized", "device_denied"], conflict: ["idempotency_conflict", "session_conflict", "revision_conflict", "writer_conflict", "session_inactive"], retryable_error: ["dependency_failure"] };
for (const [status, values] of Object.entries(reasons)) for (const reason of values) {
  add("result", { status, reason }); add("result", { status, reason: [reason] }); add("result", { status: [status], reason });
  add("result", { status, reason, binding });
}
for (const input of [{ status: "rejected", reason: "dependency_failure" }, { status: "conflict", reason: "device_denied" }, { status: "retryable_error", reason: "unauthorized" }]) add("result", input);
const output = JSON.stringify(cases, null, 2) + "\n";
fs.writeFileSync(new URL("../../backend/src/test/resources/capture-provenance-golden.json", import.meta.url), output);
const metadata = { generatedBy: "actual TypeScript validators from compiled capture-provenance.ts; no Java output", total: cases.length, counts: Object.fromEntries(Object.keys(validators).map(kind => [kind, cases.filter(x => x.kind === kind).length])), sha256: crypto.createHash("sha256").update(output).digest("hex"), jsonOnly: true, nonJsonBoundaries: "symbol/nonenumerable keys and nonfinite counters covered by Node tests separately" };
console.log(JSON.stringify(metadata));
