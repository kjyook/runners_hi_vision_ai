import assert from "node:assert/strict";
import test from "node:test";
import {
  validateEvidenceSelectionCommand, validateEvidenceStorageAck, evidenceBindingsMatch, validateEvidenceAsset, validateEvidenceBinding,
  validateEvidenceFetchRequest, validateEvidenceRequesterScope, validateEvidenceTargetRef,
  validateEvidenceUsageRef, validateLocalCleanupRecord, validateLocalEvidenceRef,
} from "../dist/service/evidence.js";

const capturedAt = "2026-11-03T01:00:00.000Z";
const requestedAt = "2026-11-03T01:10:00.000Z";
const completedAt = "2026-11-03T01:11:00.000Z";
const deadline = "2026-11-03T02:00:00.000Z";
const binding = () => ({ facilityId: "facility-1", studentId: "student-1", captureId: "capture-1",
  deviceId: "device-1", evidenceId: "evidence-1", contentHash: "a".repeat(64) });
const reportTarget = () => ({ kind: "report", reportId: "report-1", revision: 1 });
const episodeTarget = () => ({ kind: "episode", episodeId: "episode-1", policyVersion: "attention-v1.0" });
const usage = () => ({ purpose: "report_evidence", targetRef: reportTarget() });
const local = () => ({ schemaVersion: 1, ...binding(), capturedAt, captureTimeTrust: "verified",
  retentionAnchor: { startedAt: capturedAt, basis: "verified_capture", reason: "verified_capture_time" }, mimeType: "image/jpeg", byteSize: 123,
  localState: "stored", localExpiresAt: "2026-11-10T01:00:00.000Z", lastConfirmedAt: requestedAt,
  retentionPolicyVersion: "local-7d-v1" });
const request = () => {
  const { contentHash, ...identity } = binding();
  return { schemaVersion: 1, ...identity, requestId: "request-1", expectedHash: contentHash, capturedAt, captureTimeTrust: "verified",
    mimeType: "image/jpeg", byteSize: 123, ...usage(),
    requesterScope: { kind: "service_job", facilityId: "facility-1", studentId: "student-1", jobId: "job-1" },
    requestedAt, expiresAt: deadline, status: "requested", assetId: null };
};
const asset = () => ({ schemaVersion: 1, ...binding(), assetId: "asset-1", capturedAt, captureTimeTrust: "verified",
  mimeType: "image/jpeg", byteSize: 123, storedAt: completedAt, serverExpiresAt: "2026-11-20T01:00:00.000Z",
  serverRetentionPolicyVersion: "explicit-test-server-v2", storageStatus: "available", usageRefs: [usage()] });
const cleanup = () => ({ schemaVersion: 1, ...binding(), cleanupId: "cleanup-1", state: "pending",
  requestedAt, startedAt: null, completedAt: null, lastError: null, retentionPolicyVersion: "local-7d-v1" });
const reject = (validator, value, code) => {
  const result = validator(value);
  assert.equal(result.ok, false);
  if (code) assert.equal(result.issues[0].code, code);
};

test("local, request, server asset and cleanup retain separate states and exact binding", () => {
  for (const [validator, fixture] of [[validateEvidenceBinding, binding], [validateLocalEvidenceRef, local],
    [validateEvidenceFetchRequest, request], [validateEvidenceAsset, asset], [validateLocalCleanupRecord, cleanup]]) {
    const input = fixture();
    const result = validator(input);
    assert.equal(result.ok, true);
    assert.deepEqual(result.value, input);
    assert.notEqual(result.value, input);
  }
  assert.equal(evidenceBindingsMatch(local(), request()), true);
  assert.equal(evidenceBindingsMatch(request(), asset()), true);
  assert.equal(evidenceBindingsMatch(request(), request()), true);
});

test("every identity and hash component participates in binding comparisons", () => {
  for (const key of ["facilityId", "studentId", "captureId", "deviceId", "evidenceId", "contentHash"])
    assert.equal(evidenceBindingsMatch(binding(), { ...binding(), [key]: key === "contentHash" ? "b".repeat(64) : "other" }), false, key);
  assert.equal(evidenceBindingsMatch(local(), { ...request(), expectedHash: "b".repeat(64) }), false);
  assert.equal(evidenceBindingsMatch({ ...request(), expectedHash: "b".repeat(64) }, local()), false);
  reject(validateEvidenceBinding, { ...binding(), studentId: "../another-student" }, "invalid_id");
  for (const contentHash of ["A".repeat(64), "a".repeat(63), "https://photos.test/file", null])
    reject(validateEvidenceBinding, { ...binding(), contentHash });
});

test("unknown input rejects paths, handles, public URLs, credentials and mixed state fields", () => {
  const boundaries = [[validateLocalEvidenceRef, local], [validateEvidenceFetchRequest, request],
    [validateEvidenceAsset, asset], [validateLocalCleanupRecord, cleanup]];
  for (const [validator, fixture] of boundaries) {
    for (const value of [null, [], "stored", 1, { ...fixture(), schemaVersion: 2 }]) reject(validator, value);
    for (const key of ["path", "localPath", "fileHandle", "url", "storageKey", "token", "authorization", "credentials"])
      reject(validator, { ...fixture(), [key]: "private-value" });
    reject(validator, { ...fixture(), [Symbol("token")]: "private-value" });
    reject(validator, Object.defineProperty(fixture(), "token", { value: "private-value", enumerable: false }));
    for (const key of Object.keys(fixture())) {
      const value = fixture();
      delete value[key];
      reject(validator, value);
    }
  }
  reject(validateLocalEvidenceRef, { ...local(), storageStatus: "available" });
  reject(validateEvidenceAsset, { ...asset(), localState: "deleted" });
  reject(validateEvidenceFetchRequest, { ...request(), contentHash: binding().contentHash });
  reject(validateLocalCleanupRecord, { ...cleanup(), labelQueueState: "acked" });
});

test("supported MIME/size metadata is exact and never supplies an operating limit", () => {
  for (const [validator, fixture] of [[validateLocalEvidenceRef, local], [validateEvidenceFetchRequest, request], [validateEvidenceAsset, asset]]) {
    for (const mimeType of ["image/jpeg", "image/png", "image/webp"])
      assert.equal(validator({ ...fixture(), mimeType }).ok, true);
    for (const mimeType of ["image/svg+xml", "text/html", "image/jpg", "image/jpeg; charset=utf-8", "IMAGE/JPEG", ""])
      reject(validator, { ...fixture(), mimeType });
    for (const byteSize of [0, -1, 0.5, NaN, Infinity, Number.MAX_SAFE_INTEGER + 1, "123"])
      reject(validator, { ...fixture(), byteSize });
    assert.equal(validator({ ...fixture(), byteSize: Number.MAX_SAFE_INTEGER }).ok, true);
  }
});

test("target union pins exact positive report revision or episode policy version", () => {
  assert.equal(validateEvidenceTargetRef(reportTarget()).ok, true);
  assert.equal(validateEvidenceTargetRef(episodeTarget()).ok, true);
  for (const revision of [0, -1, 1.5, NaN, Infinity, Number.MAX_SAFE_INTEGER + 1, "1"])
    reject(validateEvidenceTargetRef, { ...reportTarget(), revision });
  assert.equal(validateEvidenceTargetRef({ ...reportTarget(), revision: Number.MAX_SAFE_INTEGER }).ok, true);
  reject(validateEvidenceTargetRef, { ...reportTarget(), episodeId: "episode-1" });
  reject(validateEvidenceTargetRef, { kind: "report", reportId: "report-1" });
  reject(validateEvidenceTargetRef, { kind: "episode", episodeId: "episode-1" });
  reject(validateEvidenceTargetRef, { ...episodeTarget(), policyVersion: "../../policy" });
  reject(validateEvidenceTargetRef, { kind: "student", studentId: "student-1" });
  reject(validateEvidenceUsageRef, { purpose: "report_evidence", targetRef: episodeTarget() }, "scope_mismatch");
  reject(validateEvidenceUsageRef, { purpose: "attention_evidence", targetRef: reportTarget() }, "scope_mismatch");
});

test("requester claims remain bounded and consistent with student/facility and purpose", () => {
  for (const key of ["facilityId", "studentId"])
    reject(validateEvidenceFetchRequest, { ...request(), requesterScope: { ...request().requesterScope, [key]: "other" } }, "scope_mismatch");
  const teacher = { kind: "teacher", facilityId: "facility-1", studentId: "student-1", accountId: "teacher-1" };
  assert.equal(validateEvidenceRequesterScope(teacher).ok, true);
  for (const targetRef of [reportTarget(), episodeTarget()])
    assert.equal(validateEvidenceFetchRequest({ ...request(), purpose: "teacher_evidence", requesterScope: teacher, targetRef }).ok, true);
  assert.equal(validateEvidenceFetchRequest({ ...request(), purpose: "attention_evidence", targetRef: episodeTarget() }).ok, true);
  reject(validateEvidenceFetchRequest, { ...request(), requesterScope: teacher }, "scope_mismatch");
  reject(validateEvidenceFetchRequest, { ...request(), purpose: "teacher_evidence" }, "scope_mismatch");
  for (const key of ["token", "role", "isAuthorized", "sessionId", "accountId"])
    reject(validateEvidenceRequesterScope, { ...request().requesterScope, [key]: "forged" });
  reject(validateEvidenceRequesterScope, { ...teacher, jobId: "job-1" });
});

test("timestamps use canonical instants and reject impossible or reversed periods", () => {
  for (const value of ["2026-11-03T10:00:00.000+09:00", "2026-02-30T01:00:00.000Z", "2026-11-03T01:00:00Z", "yesterday"])
    for (const [validator, fixture] of [[validateLocalEvidenceRef, local], [validateEvidenceFetchRequest, request], [validateEvidenceAsset, asset]])
      reject(validator, { ...fixture(), capturedAt: value }, "invalid_time");
  reject(validateLocalEvidenceRef, { ...local(), localExpiresAt: capturedAt }, "invalid_period");
  reject(validateLocalEvidenceRef, { ...local(), lastConfirmedAt: "2026-11-02T23:59:59.999Z" }, "invalid_period");
  reject(validateLocalEvidenceRef, { ...local(), localState: "expired" }, "invalid_period");
  reject(validateEvidenceFetchRequest, { ...request(), requestedAt: "2026-11-02T23:59:59.999Z" }, "invalid_period");
  reject(validateEvidenceFetchRequest, { ...request(), expiresAt: requestedAt }, "invalid_period");
  reject(validateEvidenceAsset, { ...asset(), serverExpiresAt: capturedAt }, "invalid_period");
  reject(validateEvidenceAsset, { ...asset(), storedAt: "2026-11-02T23:59:59.999Z" }, "invalid_period");
  reject(validateEvidenceAsset, { ...asset(), serverExpiresAt: completedAt }, "invalid_period");
});

test("local retention and server retention are independently explicit; local deletion preserves asset availability", () => {
  const deleted = { ...local(), localState: "deleted", lastConfirmedAt: "2026-11-11T01:00:00.000Z" };
  const available = asset();
  assert.equal(validateLocalEvidenceRef(deleted).ok, true);
  assert.equal(validateEvidenceAsset(available).ok, true);
  assert.equal(evidenceBindingsMatch(deleted, available), true);
  assert.notEqual(deleted.localExpiresAt, available.serverExpiresAt);
  assert.equal(validateEvidenceAsset({ ...available, serverExpiresAt: deadline }).ok, true);
  reject(validateEvidenceAsset, { ...available, serverExpiresAt: null });
  reject(validateEvidenceAsset, { ...available, serverRetentionPolicyVersion: null });
  reject(validateLocalEvidenceRef, { ...deleted, retentionPolicyVersion: "" });
  for (const localState of ["pending", "stored", "permission_required", "storage_error", "missing", "expired", "deleting", "deleted"])
    assert.equal(validateLocalEvidenceRef({ ...deleted, localState }).ok, true);
});

test("ready requires an asset ID; waiting and failed records cannot masquerade as storage ACK", () => {
  for (const status of ["requested", "waiting_device", "transferring", "storing", "failed", "expired"])
    assert.equal(validateEvidenceFetchRequest({ ...request(), status }).ok, true);
  assert.equal(validateEvidenceFetchRequest({ ...request(), status: "ready", assetId: "asset-1" }).ok, true);
  reject(validateEvidenceFetchRequest, { ...request(), status: "ready" });
  reject(validateEvidenceFetchRequest, { ...request(), status: "ready", assetId: "../asset-1" });
  reject(validateEvidenceFetchRequest, { ...request(), status: "storing", assetId: "asset-1" });
  reject(validateEvidenceFetchRequest, { ...request(), status: "acked" });
  // Structural validation does not expire historic ready records or silently rewrite deadlines.
  const historical = validateEvidenceFetchRequest({ ...request(), status: "ready", assetId: "asset-1" });
  assert.equal(historical.value.expiresAt, deadline);
});

test("asset persisted state requires verified-storage time and a nonempty unique target set", () => {
  for (const storageStatus of ["available", "expired", "deleted"]) {
    assert.equal(validateEvidenceAsset({ ...asset(), storageStatus }).ok, true);
    reject(validateEvidenceAsset, { ...asset(), storageStatus, storedAt: null });
  }
  for (const storageStatus of ["pending", "storing", "failed"]) {
    assert.equal(validateEvidenceAsset({ ...asset(), storageStatus, storedAt: null }).ok, true);
    reject(validateEvidenceAsset, { ...asset(), storageStatus });
  }
  reject(validateEvidenceAsset, { ...asset(), usageRefs: [] });
  reject(validateEvidenceAsset, { ...asset(), usageRefs: [usage(), usage()] }, "duplicate_id");
  reject(validateEvidenceAsset, { ...asset(), usageRefs: [{ ...usage(), url: "https://example.test" }] });
  assert.equal(validateEvidenceAsset({ ...asset(), usageRefs: [usage(),
    { purpose: "report_evidence", targetRef: { ...reportTarget(), revision: 2 } },
    { purpose: "attention_evidence", targetRef: episodeTarget() }] }).ok, true);
});

test("cleanup states require actual-start/completion evidence and bounded error codes", () => {
  const running = { ...cleanup(), state: "running", startedAt: requestedAt };
  const succeeded = { ...running, state: "succeeded", completedAt };
  const failed = { ...running, state: "failed", completedAt, lastError: "permission_required" };
  for (const record of [cleanup(), running, succeeded, failed]) assert.equal(validateLocalCleanupRecord(record).ok, true);
  for (const record of [
    { ...cleanup(), startedAt: requestedAt }, { ...running, startedAt: null },
    { ...running, completedAt }, { ...succeeded, lastError: "delete_failed" },
    { ...succeeded, completedAt: null }, { ...failed, lastError: null },
    { ...failed, lastError: "/Users/student/private/photo.jpg: denied" },
    { ...failed, lastError: { message: "private path", token: "secret" } },
    { ...cleanup(), state: "deleted" },
  ]) reject(validateLocalCleanupRecord, record);
  reject(validateLocalCleanupRecord, { ...succeeded, completedAt: capturedAt }, "invalid_period");
  reject(validateLocalCleanupRecord, { ...running, startedAt: capturedAt }, "invalid_period");
  reject(validateLocalCleanupRecord, { ...succeeded, completedAt: "2026-02-30T00:00:00.000Z" }, "invalid_time");
});

test("validated request and asset snapshots do not retain mutable nested input references", () => {
  const input = request();
  const parsed = validateEvidenceFetchRequest(input);
  assert.equal(parsed.ok, true);
  input.targetRef.revision = 999;
  input.requesterScope.studentId = "other";
  assert.equal(parsed.value.targetRef.revision, 1);
  assert.equal(parsed.value.requesterScope.studentId, "student-1");
  const assetInput = asset();
  const parsedAsset = validateEvidenceAsset(assetInput);
  assert.equal(parsedAsset.ok, true);
  assetInput.usageRefs[0].targetRef.reportId = "other";
  assetInput.usageRefs.push(usage());
  assert.equal(parsedAsset.value.usageRefs.length, 1);
  assert.equal(parsedAsset.value.usageRefs[0].targetRef.reportId, "report-1");
});

test("unverified or quarantined capture clocks use fixed device storage time regardless of capture ordering", () => {
  for (const captureTimeTrust of ["unverified", "quarantined"]) {
    for (const captureClock of ["2099-01-01T00:00:00.000Z", "1970-01-01T00:00:00.000Z"]) {
      const record = { ...local(), capturedAt: captureClock, captureTimeTrust,
        retentionAnchor: { startedAt: requestedAt, basis: "device_storage", reason: `${captureTimeTrust}_capture_time` },
        localExpiresAt: "2026-11-10T01:10:00.000Z" };
      assert.equal(validateLocalEvidenceRef(record).ok, true);
      assert.equal(validateEvidenceFetchRequest({ ...request(), capturedAt: captureClock, captureTimeTrust }).ok, true);
      assert.equal(validateEvidenceAsset({ ...asset(), capturedAt: captureClock, captureTimeTrust }).ok, true);
    }
  }
  const future = "2099-01-01T00:00:00.000Z";
  reject(validateLocalEvidenceRef, { ...local(), capturedAt: future,
    retentionAnchor: { startedAt: future, basis: "verified_capture", reason: "verified_capture_time" } }, "invalid_period");
  reject(validateEvidenceFetchRequest, { ...request(), capturedAt: future }, "invalid_period");
  reject(validateEvidenceAsset, { ...asset(), capturedAt: future }, "invalid_period");
});

test("retention anchor requires the exact trust/basis/reason and its own valid time bounds", () => {
  for (const [validator, fixture] of [[validateLocalEvidenceRef, local], [validateEvidenceFetchRequest, request], [validateEvidenceAsset, asset]])
    for (const captureTimeTrust of ["unknown", "trusted", null, 1]) reject(validator, { ...fixture(), captureTimeTrust }, "invalid_enum");
  for (const retentionAnchor of [null, {}, { ...local().retentionAnchor, startedAt: requestedAt },
    { ...local().retentionAnchor, basis: "device_storage" },
    { ...local().retentionAnchor, reason: "unverified_capture_time" },
    { ...local().retentionAnchor, path: "/private/photo.jpg" },
    { ...local().retentionAnchor, [Symbol("private")]: "secret" }]) reject(validateLocalEvidenceRef, { ...local(), retentionAnchor });
  const fallback = { ...local(), capturedAt: "2099-01-01T00:00:00.000Z", captureTimeTrust: "unverified",
    retentionAnchor: { startedAt: requestedAt, basis: "device_storage", reason: "unverified_capture_time" },
    localExpiresAt: "2026-11-10T01:10:00.000Z" };
  for (const retentionAnchor of [{ ...fallback.retentionAnchor, basis: "verified_capture" },
    { ...fallback.retentionAnchor, reason: "quarantined_capture_time" },
    { ...fallback.retentionAnchor, startedAt: "2026-02-30T00:00:00.000Z" }]) reject(validateLocalEvidenceRef, { ...fallback, retentionAnchor });
  reject(validateLocalEvidenceRef, { ...fallback, lastConfirmedAt: capturedAt }, "invalid_period");
  reject(validateLocalEvidenceRef, { ...fallback, localExpiresAt: requestedAt }, "invalid_period");
  reject(validateEvidenceFetchRequest, { ...request(), captureTimeTrust: "unverified", expiresAt: requestedAt }, "invalid_period");
  reject(validateEvidenceAsset, { ...asset(), captureTimeTrust: "unverified", serverExpiresAt: completedAt }, "invalid_period");
});

test("validated local retention anchor is detached from later input mutation", () => {
  const input = local();
  const parsed = validateLocalEvidenceRef(input);
  assert.equal(parsed.ok, true);
  input.retentionAnchor.startedAt = requestedAt;
  input.retentionAnchor.basis = "device_storage";
  assert.deepEqual(parsed.value.retentionAnchor, { startedAt: capturedAt, basis: "verified_capture", reason: "verified_capture_time" });
});


test("selection interface boundary is detached and never accepts path or requester capability claims",()=>{
 const command={requestKey:"selection-1",binding:binding(),usage:usage()};const checked=validateEvidenceSelectionCommand(command);assert.equal(checked.ok,true);
 command.binding.captureId="changed";command.usage.targetRef.revision=2;assert.equal(checked.value.binding.captureId,"capture-1");assert.equal(checked.value.usage.targetRef.revision,1);
 for(const invalid of [{...command,path:"private-canary"},{...command,requesterScope:{kind:"service_job",jobId:"forged"}},{...command,binding:{...binding(),contentHash:"bad"}}])assert.equal(validateEvidenceSelectionCommand(invalid).ok,false);
 let reads=0;const getter={requestKey:"request-1",get binding(){reads++;return binding();},usage:usage()};assert.equal(validateEvidenceSelectionCommand(getter).ok,false);assert.equal(reads,0);
 const cycle={};cycle.self=cycle;assert.equal(validateEvidenceSelectionCommand(cycle).ok,false);
});
test("storage ACK interface validates exact IDs hash and immutable period without inventing server retention policy",()=>{
 const value={requestId:"request-1",assetId:"asset-1",contentHash:"a".repeat(64),storedAt:completedAt,serverExpiresAt:deadline};assert.equal(validateEvidenceStorageAck(value).ok,true);
 for(const bad of [{...value,storedAt:"bad"},{...value,serverExpiresAt:completedAt},{...value,contentHash:"bad"},{...value,filePath:"private-canary"}])assert.equal(validateEvidenceStorageAck(bad).ok,false);
 const hidden={...value};Object.defineProperty(hidden,"secret",{value:"private-canary"});const answer=validateEvidenceStorageAck(hidden);assert.equal(answer.ok,false);assert.equal(JSON.stringify(answer).includes("private-canary"),false);
});
