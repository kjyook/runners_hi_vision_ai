import fs from "node:fs";
import crypto from "node:crypto";
import { URL } from "node:url";
import {
  validateObservationScope, validateObservationEnvelope, validateScopedObservation,
  validateCaptureIntakeResult, validateObservationIntakeResult,
} from "../../packages/contracts/dist/service/observation-intake.js";

const source = JSON.parse(fs.readFileSync(new URL("../../backend/src/test/resources/observation-golden.json", import.meta.url), "utf8"));
const fixture = kind => JSON.parse(source.wireCases.find(row => row.kind === kind && row.expected.ok).rawJson);
const stored = fixture("storedCapture"), revision = fixture("revision");
const scope = { facilityId: stored.submission.facilityId, studentId: stored.submission.studentId, deviceId: stored.submission.deviceId };
const envelope = { scope, submission: revision.submission };
const scopedObservation = { scope, revision, captureLink: "linked", captureReceivedAt: stored.receivedAt };
const captureResult = { status: "accepted", record: stored }, observationResult = { status: "accepted", record: scopedObservation };
const validators = { scope: validateObservationScope, envelope: validateObservationEnvelope, scopedObservation: validateScopedObservation,
  captureResult: validateCaptureIntakeResult, observationResult: validateObservationIntakeResult };
const bases = { scope, envelope, scopedObservation, captureResult, observationResult }, cases = [];
const clone = value => JSON.parse(JSON.stringify(value));
function add(kind, input) { cases.push({ kind, input, expected: validators[kind](input) }); }
function change(value, path, replacement) {
  const result = clone(value); let at = result;
  for (const key of path.slice(0, -1)) at = at[key]; at[path.at(-1)] = replacement; return result;
}
for (const [kind, base] of Object.entries(bases)) {
  add(kind, base);
  for (const value of [null, [], [base], "wire", false, 0, {}]) add(kind, value);
  for (const key of Object.keys(base)) {
    const missing = { ...base }; delete missing[key]; add(kind, missing);
    for (const value of [null, [], [base[key]], {}, "", -1, 0.25]) add(kind, { ...base, [key]: value });
    if (typeof base[key] === "string") for (const ending of ["\n", "\r", "\u2028", "\u2029"]) add(kind, { ...base, [key]: base[key] + ending });
  }
  for (const extra of ["accountId", "role", "photoBytes", "localPath", "nonce", "authSessionKeyHash", "embedding", "assessmentPolicyVersion"])
    add(kind, { ...base, [extra]: "private" });
  for (const other of Object.values(bases)) if (other !== base) add(kind, other);
}
for (const row of source.wireCases) {
  let input; try { input = JSON.parse(row.rawJson); } catch { continue; }
  if (row.kind === "storedCapture") for (const status of ["accepted", "duplicate"]) add("captureResult", { status, record: input });
  if (row.kind === "observation") add("envelope", { scope, submission: input });
  if (row.kind === "revision") {
    add("scopedObservation", { ...scopedObservation, revision: input });
    for (const status of ["accepted", "duplicate"]) add("observationResult", { status, record: { ...scopedObservation, revision: input } });
  }
}
for (const trace of source.intakeCases) for (const step of trace.steps) if (["accepted", "duplicate"].includes(step.expected.status)) {
  if (step.kind === "capture") add("captureResult", step.expected);
  if (step.kind === "observation") add("observationResult", step.expected);
}
for (const captureLink of ["linked", "pending_capture", "scope_conflict", ["linked"], "made_up"]) for (const captureReceivedAt of [null, stored.receivedAt, "2026-11-02T00:00:00.000Z", "2026-11-04T00:00:00.000Z", [stored.receivedAt], "2026-11-03T03:00:00Z"])
  for (const kind of ["scopedObservation", "observationResult"]) add(kind, kind === "scopedObservation" ? { ...scopedObservation, captureLink, captureReceivedAt } : { ...observationResult, record: { ...scopedObservation, captureLink, captureReceivedAt } });
const failures = { rejected: ["invalid_payload", "unauthorized", "device_denied", "device_unverified", "device_scope_mismatch", "untrusted_context", "invalid_request", "stale_context", "unauthenticated", "session_not_started", "session_expired", "session_revoked", "account_disabled", "facility_unavailable", "forbidden", "student_inactive"], conflict: ["identity_conflict", "content_conflict", "sequence_conflict"], retryable_error: ["dependency_failure"] };
const issue = { code: "invalid_shape", path: "capture.imageRef" };
for (const kind of ["captureResult", "observationResult"]) {
  for (const [status, reasons] of Object.entries(failures)) for (const reason of reasons) {
    add(kind, { status, reason }); add(kind, { status: [status], reason }); add(kind, { status, reason: [reason] });
    add(kind, { status, reason, nonce: "private" }); add(kind, { status, reason, issues: [issue] });
  }
  for (const value of [null, [], {}, [issue], Array.from({ length: 32 }, () => issue), Array.from({ length: 33 }, () => issue), [null], [{ ...issue, rawValue: "private" }]])
    add(kind, { status: "rejected", reason: "invalid_payload", issues: value });
  for (const code of ["invalid_shape", "invalid_id", "invalid_enum", "invalid_time", "invalid_period", "duplicate_id", "missing_reference", "scope_mismatch", "overlapping_binding", "snapshot_mismatch", "invalid_pagination", "duplicate_student", "made_up", ["invalid_shape"], null])
    add(kind, { status: "rejected", reason: "invalid_payload", issues: [{ ...issue, code }] });
  for (const path of ["x", "x".repeat(256), "x".repeat(257), "", null, ["capture"], "한글 경로", ...[0, 9, 10, 13, 31, 127, 128, 159, 0x2028, 0x2029].map(code => "path" + String.fromCharCode(code))])
    add(kind, { status: "rejected", reason: "invalid_payload", issues: [{ ...issue, path }] });
  for (const reason of [null, [], {}, "unknown", "dependency_failure", "identity_conflict"]) add(kind, { status: "rejected", reason });
  add(kind, { status: "accepted", record: kind === "captureResult" ? scopedObservation : stored });
}
for (const [kind, base, paths] of [
  ["captureResult", captureResult, [["record", "submission", "clockUncertaintyMs"], ["record", "submission", "imageRef"], ["record", "assignmentRevision"], ["record", "timeTrust"]]],
  ["observationResult", observationResult, [["record", "scope", "deviceId"], ["record", "revision", "compatibility"], ["record", "revision", "submission", "focus", "knownProbability"], ["record", "revision", "submission", "factors", "person_visible"]]],
]) for (const path of paths) for (const value of [null, [], {}, "unknown", -1, 0.5]) add(kind, change(base, path, value));
const output = JSON.stringify(cases, null, 2) + "\n";
fs.writeFileSync(new URL("../../backend/src/test/resources/observation-intake-golden.json", import.meta.url), output);
console.log(JSON.stringify({ generatedBy: "actual TypeScript observation-intake validators; no Java output", total: cases.length,
  counts: Object.fromEntries(Object.keys(validators).map(kind => [kind, cases.filter(row => row.kind === kind).length])),
  sha256: crypto.createHash("sha256").update(output).digest("hex"), jsonOnly: true }));
