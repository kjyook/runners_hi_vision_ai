import { Buffer } from "node:buffer";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdtemp, realpath, rm } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { createIdentityFixture, createSessionFixture, createServerAccessContext, createObservationInputFixtures } from "@runners-high/contracts";
import { EvidenceService } from "../../dist/evidence/service.js";
import { FileEvidenceBlobStore } from "../../dist/evidence/file-store.js";
import { SqliteEvidenceRepository } from "../../dist/evidence/sqlite-repository.js";

export const picture = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aFz8AAAAASUVORK5CYII=", "base64");
export const scope = { facilityId: "facility-a", studentId: "student-a", deviceId: "device-a" };
export const binding = { ...scope, captureId: "capture-a", evidenceId: "evidence-a", contentHash: createHash("sha256").update(picture).digest("hex") };
export const usage = { purpose: "report_evidence", targetRef: { kind: "report", reportId: "report-a", revision: 1 } };
export const command = (overrides = {}) => ({ requestKey: "selection-a", binding: { ...binding }, usage: globalThis.structuredClone(usage), ...overrides });
export const value = (result) => { assert.equal(result.status, "ok", JSON.stringify(result)); return result.value; };
export async function evidenceHarness(t) {
  const directory = await realpath(await mkdtemp(join(tmpdir(), "evidence-service-")));
  const repository = new SqliteEvidenceRepository({ filename: join(directory, "metadata", "evidence.sqlite") });
  const blobs = new FileEvidenceBlobStore({ directory: join(directory, "blobs"), maxBytesPerFile: 4096 });
  const state = { now: "2026-11-03T03:00:00.000Z", revoked: false, device: true, selected: true, capture: true, captureTimeTrust: "verified", puts: 0 };
  const jobCredential = Object.freeze({ job: Symbol("server-only-job") });
  const local = { schemaVersion: 1, ...binding, capturedAt: "2026-11-03T02:00:00.000Z", mimeType: "image/png", byteSize: picture.length,
    captureTimeTrust: "verified", retentionAnchor: { startedAt: "2026-11-03T02:00:00.000Z", basis: "verified_capture", reason: "verified_capture_time" },
    localState: "stored", localExpiresAt: "2026-11-10T02:00:00.000Z", lastConfirmedAt: state.now, retentionPolicyVersion: "test-local-v1" };
  const ports = {
    clock: { now: () => state.now }, repository,
    blobs: { put: async (...args) => { state.puts++; return blobs.put(...args); }, read: (...args) => blobs.read(...args), remove: (...args) => blobs.remove(...args) },
    access: { resolve: async (credential, checkedAt) => {
      const accountId = { student: "student-account-a", other: "student-account-b", teacher: "teacher-account-a", foreign: "teacher-account-b" }[credential];
      if (!accountId) return { accountId: "admin-account-a", role: "facility_admin" };
      const directory = createIdentityFixture();
      if (state.revoked) directory.teacherAssignments = [];
      const result = createServerAccessContext({ directory, session: createSessionFixture(accountId) }, checkedAt);
      assert.equal(result.ok, true); return result.value;
    } },
    devices: { authorize: async (request) => state.device && request.deviceId === "device-a" && request.accountId === "student-account-a"
      ? { status: "verified", binding: { ...request } } : { status: "denied" } },
    captures: { get: async (captureId) => {
      if (!state.capture || captureId !== binding.captureId) return null;
      const base = createObservationInputFixtures().success.capture;
      return { ...base, associationStatus: "matched", timeTrust: state.captureTimeTrust, submission: { ...base.submission,
        ...scope, captureId, capturedAt: local.capturedAt, imageRef: { evidenceId: binding.evidenceId, contentHash: binding.contentHash } } };
    } },
    selections: { contains: async () => state.selected },
    jobs: { authorize: async (credential, jobId) => credential === jobCredential && jobId === "report-job" },
    policy: { localRetentionPolicyVersion: "test-local-v1", serverRetentionPolicyVersion: "test-server-v1",
      serverRetentionMs: 6 * 3600000, requestTtlMs: 600000, maxBytesPerFile: 4096, allowedMimeTypes: ["image/png"] },
  };
  const service = new EvidenceService(ports);
  t.after(async () => { repository.close(); await rm(directory, { recursive: true, force: true }); });
  const register = async (overrides = {}) => value(await service.registerLocal({ ...local, ...overrides }, "student"));
  const request = async (overrides = {}) => value(await service.createForJob(command(overrides), "report-job", jobCredential));
  const upload = async (requestId) => value(await service.upload(scope, requestId, picture, "student"));
  const read = (assetId, credential = "teacher") => service.read({ binding, usage }, assetId, credential);
  return { directory, repository, blobs, ports, state, local, service, jobCredential, register, request, upload, read };
}
