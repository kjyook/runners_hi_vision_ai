import fs from "node:fs";
import crypto from "node:crypto";
import { createRequire } from "node:module";
import { URL } from "node:url";
const require = createRequire(import.meta.url);
// Actual TypeScript validators are the oracle; no Java result is read or generated here.
const api = require("../../packages/contracts/dist/service/capture-clock.js");
const validators = Object.fromEntries(["ProbeRequest", "Challenge", "ProbeResult", "CommitRequest", "Measurement", "CommitResult"]
  .map(name => [name[0].toLowerCase() + name.slice(1), api["validateCaptureClock" + name]]));
const now = "2026-11-04T00:00:00.000Z", later = "2026-11-04T00:01:00.000Z", nonce = "A".repeat(43);
const scope = { schemaVersion: 1, requestId: "request", facilityId: "facility", studentId: "student", deviceId: "device", captureStreamId: "stream", clientClockGeneration: "generation" };
const probeRequest = { ...scope, clientSentWallAt: now, clientSentMonoMs: 12.25 };
const challenge = { schemaVersion: 1, requestId: "request", challengeId: "challenge", captureStreamId: "stream", clientClockGeneration: "generation", serverReceivedAt: now, serverSentAt: now, expiresAt: later, nonce };
const commitRequest = { ...scope, challengeId: "challenge", nonce, clientReceivedWallAt: now, clientReceivedMonoMs: 20.75 };
const measurement = { schemaVersion: 1, clockSyncId: "sync", captureStreamId: "stream", clientClockGeneration: "generation", clientReceivedMonoMs: 20.75, estimatedServerAtClientReceive: now, uncertaintyMs: 2, validFrom: now, validUntil: later, policyVersion: "clock-v1:1", maxDriftPpm: 25.5 };
const probeResult = { status: "issued", challenge, observedAt: now, usable: true };
const commitResult = { status: "recorded", requestId: "request", measurement, observedAt: now, usable: true };
const bases = { probeRequest, challenge, probeResult, commitRequest, measurement, commitResult }, cases = [];
function add(kind, input) { cases.push({ kind, input, expected: validators[kind](input) }); }
for (const [kind, value] of Object.entries(bases)) {
  add(kind, value);
  for (const bad of [null, [], [value], false, "wire", 1]) add(kind, bad);
  for (const key of Object.keys(value)) {
    const missing = { ...value }; delete missing[key]; add(kind, missing);
    for (const bad of [null, [], [value[key]], {}, "", -1, 0.25]) add(kind, { ...value, [key]: bad });
    if (typeof value[key] === "string") for (const end of ["\n", "\r", "\u2028", "\u2029"])
      add(kind, { ...value, [key]: value[key] + end });
  }
  for (const key of ["accountId", "role", "proof", "authSessionKeyHash", "timeTrust", "offsetMs", "calibrationVersion"])
    add(kind, { ...value, [key]: "private" });
  for (const other of Object.values(bases)) if (other !== value) add(kind, other);
}
for (const [kind, key] of [["probeRequest", "clientSentMonoMs"], ["commitRequest", "clientReceivedMonoMs"], ["measurement", "clientReceivedMonoMs"]])
  for (const value of [0, 0.125, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER + 1, -1, "1", [1]]) add(kind, { ...bases[kind], [key]: value });
for (const uncertaintyMs of [0, 1, 0.5, -1, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER + 1, "1", [1]]) add("measurement", { ...measurement, uncertaintyMs });
for (const maxDriftPpm of [0, 0.125, 999999.999, 1_000_000, -1, "1", [1]]) add("measurement", { ...measurement, maxDriftPpm });
const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
for (const tail of alphabet) for (const kind of ["challenge", "commitRequest"]) add(kind, { ...bases[kind], nonce: "A".repeat(42) + tail });
for (const bad of ["A".repeat(42), "A".repeat(44), nonce + "=", nonce + "\n", nonce + "\r\n", "/" + "A".repeat(42), [nonce], null])
  for (const kind of ["challenge", "commitRequest"]) add(kind, { ...bases[kind], nonce: bad });
for (const changes of [
  { serverReceivedAt: later }, { serverSentAt: later }, { expiresAt: now },
  { serverReceivedAt: "0000-01-01T00:00:00.000Z", serverSentAt: "0000-01-01T00:00:00.000Z", expiresAt: "9999-12-31T23:59:59.999Z" },
  { serverSentAt: "2026-02-30T00:00:00.000Z" }, { serverSentAt: "2026-11-04T00:00:00Z" }, { serverSentAt: "2026-11-04T09:00:00.000+09:00" },
]) add("challenge", { ...challenge, ...changes });
for (const changes of [
  { validFrom: "2026-11-04T00:00:00.001Z" }, { validFrom: "2026-11-04T00:00:00.002Z" }, { validFrom: "2026-11-04T00:00:00.003Z" },
  { validFrom: "2026-11-03T23:59:59.999Z" }, { validUntil: now }, { validUntil: "2026-11-03T23:59:59.999Z" },
  { estimatedServerAtClientReceive: "0000-01-01T00:00:00.000Z", validFrom: "9999-12-31T23:59:59.998Z", validUntil: "9999-12-31T23:59:59.999Z", uncertaintyMs: Number.MAX_SAFE_INTEGER },
  { estimatedServerAtClientReceive: "0000-01-01T00:00:00.000Z", validFrom: "9999-12-31T23:59:59.998Z", validUntil: "9999-12-31T23:59:59.999Z", uncertaintyMs: 1 },
  { policyVersion: "clock.v1:1-2_3" }, { policyVersion: "a".repeat(128) }, { policyVersion: "a".repeat(129) },
]) add("measurement", { ...measurement, ...changes });
for (const kind of ["probeResult", "commitResult"]) for (const status of [bases[kind].status, "duplicate"]) for (const usable of [true, false])
  for (const observedAt of ["2026-11-03T23:59:59.999Z", now, later, "2026-11-04T00:01:00.001Z"])
    add(kind, { ...bases[kind], status, usable, observedAt });
const failures = { rejected: ["invalid_payload", "unauthorized", "device_denied", "invalid_measurement"], conflict: ["idempotency_conflict", "identity_conflict", "stream_inactive", "challenge_consumed"], retryable_error: ["dependency_failure"] };
for (const kind of ["probeResult", "commitResult"]) for (const [status, values] of Object.entries(failures)) for (const reason of values) {
  add(kind, { status, reason }); add(kind, { status: [status], reason }); add(kind, { status, reason: [reason] });
  add(kind, { status, reason, nonce });
}
const output = JSON.stringify(cases, null, 2) + "\n";
fs.writeFileSync(new URL("../../backend/src/test/resources/capture-clock-golden.json", import.meta.url), output);
console.log(JSON.stringify({ generatedBy: "actual TypeScript capture-clock validators; no Java output", total: cases.length,
  counts: Object.fromEntries(Object.keys(validators).map(kind => [kind, cases.filter(row => row.kind === kind).length])),
  sha256: crypto.createHash("sha256").update(output).digest("hex"), jsonOnly: true,
  nonJsonBoundaries: "symbol/nonenumerable keys, NaN and Infinity are separately checked by Node/Java direct tests" }));
