import test from "node:test";
import assert from "node:assert/strict";
import { boundedReportHash, reportIntervalEvidenceListPath, reportIntervalEvidenceAssetPath } from "@runners-high/contracts";
import { createTeacherIntervalEvidenceSource, createReportIntervalEvidenceSource, INTERVAL_EVIDENCE_METADATA_MAX_BYTES } from "./transport.ts";
const { Response, ReadableStream, AbortController, Uint8Array, TextEncoder, TextDecoder, crypto, structuredClone } = globalThis;
const time = Date.parse("2026-11-18T01:00:00.000Z"), at = ms => new Date(time + ms).toISOString();
const target = { facilityId: "facility", serviceDate: "2026-11-18", studentId: "student" };
const reportTarget = (patch = {}) => { const t = { ...target, facilityRevision: 2, revision: 3, ...patch }; return { ...t, reportId: "student-report-" + boundedReportHash([t.facilityId, t.serviceDate, t.studentId]) }; };
const protectedHeaders = { "Cache-Control": "private, no-store", "X-Content-Type-Options": "nosniff", "Cross-Origin-Resource-Policy": "same-origin", "X-RHV-Directory-Version": "directory-v2" };
const image = new TextEncoder().encode("synthetic selected photograph");
const digest = async data => Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", data)), n => n.toString(16).padStart(2, "0")).join("");
const ref = { assetId: "asset", evidenceId: "evidence", contentHash: await digest(image), capturedAt: at(-1_000), expiresAt: at(10_000) };
const metadata = (t = target, refs = [ref]) => ({ schemaVersion: 1, status: "available", target: t, directoryVersion: "directory-v2", refs });
const json = (value, headers = {}, status = 200) => new Response(JSON.stringify(value), { status, headers: { ...protectedHeaders, "Content-Type": "application/json", ...headers } });
const photo = (bytes = image, headers = {}) => new Response(bytes, { headers: { ...protectedHeaders, "Content-Type": "image/jpeg", ...headers } });
const signal = () => new AbortController().signal;
const options = (fetcher, extra = {}) => ({ fetcher, currentCaller: () => "account/session/permission-v1", now: () => time, ...extra });
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r; }); return { promise, resolve }; };

test("current-observation source uses shared exact routes, protected cookies and SHA-256 without creating object URLs", async () => {
  const calls = [], source = createTeacherIntervalEvidenceSource(options(async (url, init) => {
    calls.push(url); assert.equal(init.credentials, "same-origin"); assert.equal(init.mode, "same-origin"); assert.equal(init.cache, "no-store"); assert.equal(init.redirect, "error"); assert.equal(init.method, "GET");
    return url.includes("/assets/") ? photo() : json(metadata());
  }));
  const list = await source.list(target, signal()); assert.equal(list.status, "available"); assert.deepEqual(list.refs, [ref]);
  const result = await source.read(target, list.refs[0], list.directoryVersion, signal()); assert.equal(result.status, "available"); assert.equal(await result.blob.text(), new TextDecoder().decode(image));
  assert.deepEqual(calls, ["/api/interval-evidence/facility/2026-11-18/students/student", `/api/interval-evidence/facility/2026-11-18/students/student/assets/asset?evidenceId=evidence&contentHash=${ref.contentHash}`]);
});
test("immutable report source pins all six target fields and uses shared builders including facilityRevision for both requests", async () => {
  const t = reportTarget(), gate = deferred(), calls = [], source = createReportIntervalEvidenceSource(options(async url => { calls.push(url); return calls.length === 1 ? gate.promise : photo(); }));
  const pending = source.list(t, signal()), original = structuredClone(t); t.facilityRevision = 99; t.revision = 99;
  gate.resolve(json(metadata(original))); const list = await pending; assert.equal(list.status, "available");
  assert.equal((await source.read(original, ref, list.directoryVersion, signal())).status, "available");
  assert.deepEqual(calls, [reportIntervalEvidenceListPath(original), reportIntervalEvidenceAssetPath(original, ref)]);
  let requests = 0; const invalid = createReportIntervalEvidenceSource(options(async () => { requests++; return photo(); }));
  for (const bad of [{ ...original, facilityRevision: undefined }, { ...original, revision: 0 }, { ...original, reportId: "invented" }, { ...original, latest: true }]) assert.equal((await invalid.list(bad, signal())).status, "invalid_request");
  assert.equal(requests, 0);
});
test("metadata rejects foreign facility/day/student/report revisions, extra fields, duplicate refs and body/header proof mismatches", async () => {
  const t = reportTarget();
  const bodies = [metadata(reportTarget({ facilityId: "other" })), metadata(reportTarget({ serviceDate: "2026-11-19" })), metadata(reportTarget({ studentId: "other" })), metadata({ ...t, revision: 4 }), metadata({ ...t, facilityRevision: 3 }),
    { ...metadata(t), jobId: "private" }, metadata(t, [ref, ref]), metadata(t, [{ ...ref, contentHash: "bad" }]), { ...metadata(t), status: "ready" }];
  for (const body of bodies) assert.equal((await createReportIntervalEvidenceSource(options(async () => json(body))).list(t, signal())).status, "retryable_error");
  for (const header of ["directory-v3", "directory-v0", "directory-v2, directory-v3", "directory-v9007199254740992"]) assert.equal((await createReportIntervalEvidenceSource(options(async () => json(metadata(t), { "X-RHV-Directory-Version": header }))).list(t, signal())).status, "retryable_error");
});
test("metadata streaming is bounded, validates UTF-8/JSON/MIME and cancels oversized bodies", async () => {
  let cancelled = false;
  const stream = new ReadableStream({ start(c) { c.enqueue(new Uint8Array(INTERVAL_EVIDENCE_METADATA_MAX_BYTES + 1)); }, cancel() { cancelled = true; } });
  const source = createTeacherIntervalEvidenceSource(options(async () => new Response(stream, { headers: { ...protectedHeaders, "Content-Type": "application/json" } })));
  assert.equal((await source.list(target, signal())).status, "retryable_error"); assert.equal(cancelled, true);
  for (const response of [json(metadata(), { "Content-Type": "text/html" }), json(metadata(), { "Content-Length": "99999999999999999999" }), new Response(new Uint8Array([255]), { headers: { ...protectedHeaders, "Content-Type": "application/json" } }), json({ ...metadata(), refs: new Array(4).fill(ref) })]) {
    assert.equal((await createTeacherIntervalEvidenceSource(options(async () => response)).list(target, signal())).status, "retryable_error");
  }
});
test("binary integrity, safe MIME, privacy headers and current directory proof all fail closed", async () => {
  for (const response of [photo(new TextEncoder().encode("tampered")), photo(image, { "Content-Type": "image/svg+xml" }), photo(image, { "X-Content-Type-Options": "" }), photo(image, { "Cross-Origin-Resource-Policy": "cross-origin" }), photo(image, { "Cache-Control": "public, max-age=9999" }), photo(image, { "X-RHV-Directory-Version": "bad" })]) {
    assert.equal((await createTeacherIntervalEvidenceSource(options(async () => response)).read(target, ref, "directory-v2", signal())).status, "retryable_error");
  }
  assert.equal((await createTeacherIntervalEvidenceSource(options(async () => photo(image, { "X-RHV-Directory-Version": "directory-v3" }))).read(target, ref, "directory-v2", signal())).status, "scope_changed");
});
test("ref TTL is checked before fetch and after receiving/hash; valid bytes cannot revive an expired selection", async () => {
  let now = time + 10_000, requests = 0;
  const source = createTeacherIntervalEvidenceSource(options(async () => { requests++; now = time + 10_000; return photo(); }, { now: () => now }));
  assert.equal((await source.read(target, ref, "directory-v2", signal())).status, "expired"); assert.equal(requests, 0);
  now = time; assert.equal((await source.read(target, ref, "directory-v2", signal())).status, "expired"); assert.equal(requests, 1);
});
test("binary byte limits cover declared and streamed lengths, empty responses and false length declarations", async () => {
  for (const response of [photo(image, { "Content-Length": "-1" }), photo(image, { "Content-Length": "9" }), photo(image), photo(new Uint8Array()), photo(new Uint8Array([1]), { "Content-Length": "2" })]) {
    const source = createTeacherIntervalEvidenceSource(options(async () => response, { maxImageBytes: 8 }));
    assert.equal((await source.read(target, ref, "directory-v2", signal())).status, "retryable_error");
  }
});
test("abort, global cancellation and caller changes suppress late responses from abort-ignoring adapters", async () => {
  const gate = deferred(), abort = new AbortController(); let requests = 0;
  const source = createTeacherIntervalEvidenceSource(options(async () => { requests++; return gate.promise; }));
  const pending = source.list(target, abort.signal); abort.abort(); assert.equal((await pending).status, "cancelled"); gate.resolve(json(metadata()));
  const gate2 = deferred(); let caller = "original";
  const changed = createTeacherIntervalEvidenceSource(options(async () => gate2.promise, { currentCaller: () => caller }));
  const old = changed.read(target, ref, "directory-v2", signal()); caller = "replacement"; gate2.resolve(photo()); assert.equal((await old).status, "cancelled");
  const stalled = createTeacherIntervalEvidenceSource(options(async () => new Promise(() => {}))); const cancelled = stalled.list(target, signal()); stalled.cancelPending(); assert.equal((await cancelled).status, "cancelled");
  assert.equal((await createTeacherIntervalEvidenceSource(options(async () => { requests++; return json(metadata()); }, { currentCaller: () => null })).list(target, signal())).status, "forbidden");
  assert.equal(requests, 1);
});
test("one deadline bounds unresponsive fetch and response streams even when adapters ignore AbortSignal", async () => {
  const source = createTeacherIntervalEvidenceSource(options(async () => new Promise(() => {}), { timeoutMs: 10 }));
  assert.equal((await source.list(target, signal())).status, "retryable_error");
  let cancelled = false;
  const stream = new ReadableStream({ pull() { return new Promise(() => {}); }, cancel() { cancelled = true; } });
  const streaming = createTeacherIntervalEvidenceSource(options(async () => new Response(stream, { headers: { ...protectedHeaders, "Content-Type": "image/jpeg" } }), { timeoutMs: 10 }));
  assert.equal((await streaming.read(target, ref, "directory-v2", signal())).status, "retryable_error"); assert.equal(cancelled, true);
});
test("only finite status meanings are accepted; an honest empty list stays empty and invalid locators never fetch", async () => {
  for (const [http, expected] of [[400,"invalid_request"],[401,"forbidden"],[403,"forbidden"],[404,"unavailable"],[410,"expired"],[503,"retryable_error"],[201,"retryable_error"],[206,"retryable_error"],[302,"retryable_error"],[409,"retryable_error"],[429,"retryable_error"]]) {
    const source = createTeacherIntervalEvidenceSource(options(async () => new Response(null, { status: http })));
    assert.equal((await source.list(target, signal())).status, expected);
  }
  const empty = await createTeacherIntervalEvidenceSource(options(async () => json(metadata(target, [])))).list(target, signal()); assert.equal(empty.status, "available"); assert.deepEqual(empty.refs, []);
  let requests = 0, getterReads = 0; const source = createTeacherIntervalEvidenceSource(options(async () => { requests++; return photo(); }));
  const getter = { ...target }; Object.defineProperty(getter, "studentId", { enumerable: true, get() { getterReads++; return "student"; } });
  for (const bad of [getter, { ...target, studentId: "../outside" }, { ...target, serviceDate: "2026-02-30" }]) assert.equal((await source.list(bad, signal())).status, "invalid_request");
  assert.equal((await source.read(target, { ...ref, assetId: "//external" }, "directory-v2", signal())).status, "invalid_request"); assert.equal(requests, 0); assert.equal(getterReads, 0);
});

test("a backwards wall clock while reading cannot bypass the original monotonic ref expiry", async () => {
  let wall = time, mono = 0;
  const source = createTeacherIntervalEvidenceSource(options(async () => { wall -= 60_000; mono = 10_001; return photo(); }, { now: () => wall, monotonicNow: () => mono }));
  assert.equal((await source.read(target, ref, "directory-v2", signal())).status, "expired");
});
