import { canonicalStudyInterval } from "@runners-high/contracts";
const { Blob, crypto, structuredClone, TextEncoder } = globalThis;
export const studyBase = Date.parse("2026-11-18T00:00:00.000Z");
export const studyOwner = { accountId: "account", facilityId: "facility", studentId: "student", deviceId: "device" };
export const studyBinding = { facilityId: "facility", studentId: "student", deviceId: "device", clientInstanceId: "tab", sessionId: "session", sessionRevision: 1 };
export const studyModel = { modelId: "behavior-v15", modelArtifactSha256: "a".repeat(64), preprocessVersion: "dual224-v1", decisionPolicyHash: "b".repeat(64) };
export const studyFactors = { person_visible: "yes", phone_interaction: "no", head_down: "yes", reading_or_writing: "yes", desk_resting: "no" };
export function studyPlan() { return { schemaVersion: 1, planId: "plan", accountId: "account", binding: structuredClone(studyBinding), captureStreamId: "stream", bindingRevision: "binding-v1", settingsVersion: "settings-v1", policyReceiptId: "policy-receipt", policyHash: "c".repeat(64), samplingPolicyVersion: "capture-v1", analysisScheduleVersion: "analysis-v1", cadenceMs: 20_000,
  reading: { capturedAt: new Date(studyBase).toISOString(), clockSyncId: "clock", clockUncertaintyMs: 1, generation: "generation", observedMonotonicMs: 0 } }; }
export async function studyProduced(ordinal = 0) {
  const image = new Blob(["synthetic image bytes"], { type: "image/png" });
  const contentHash = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", await image.arrayBuffer())), n => n.toString(16).padStart(2, "0")).join("");
  const at = new Date(studyBase + ordinal * 20_000).toISOString(), captureId = `capture-${ordinal}`;
  return { run: { binding: structuredClone(studyBinding), captureStreamId: "stream", slotIdPrefix: "plan", folderId: "folder", policy: { version: "capture-v1", analysisScheduleVersion: "analysis-v1", cadenceMs: 20_000, maxLatenessMs: 500, frameTimeoutMs: 1_000, processingTimeoutMs: 2_000, mimeType: "image/png", targetScope: "assigned_study_place" }, storagePolicy: { version: "retention-v1", retentionDays: 7, maxLocalImageBytes: 100_000, minFreeBytes: 0, maxTransferGraceMs: 1_000 } },
    capture: { schemaVersion: 1, captureId, captureSequence: ordinal + 100, facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", capturedAt: at, captureStreamId: "stream", capturePurpose: "study_analysis", samplingPolicyVersion: "capture-v1", analysisScheduleVersion: "analysis-v1", analysisSlotId: `plan_${ordinal}`, analysisEligibility: "eligible", clockSyncId: "clock", clockUncertaintyMs: 1, targetScope: "assigned_study_place", imageRef: { evidenceId: `evidence-${ordinal}`, contentHash } },
    scheduledAt: at, image, local: { status: "failed", reason: "storage_full", ref: null } };
}
export function studyBehavior(factors = studyFactors) { return { getSnapshot: () => ({ phase: "ready", model: studyModel, issue: null }), subscribe: () => () => {}, prepare: async () => true, analyze: async captureId => ({ status: "success", captureId, model: studyModel, factors }), stop() {}, destroy() {} }; }
export async function studyHash(value) { return Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(canonicalStudyInterval(value)))), n => n.toString(16).padStart(2, "0")).join(""); }
export async function studyReady() {
  const policy = { scope: { facilityId: "facility", studentId: "student", deviceId: "device" },
    period: { facilityId: "facility", serviceDate: "2026-11-18", start: new Date(studyBase).toISOString(), end: new Date(studyBase + 46_800_000).toISOString(), timezone: "Asia/Seoul", dayPolicyVersion: "day-v1" },
    aggregationVersion: "interval-v1", qualityPeriodMinutes: 30, recentAnalysisPolicy: { quality: { minPresenceObservations: 2, minReceivedCoverage: 0.5, minPresenceCoverage: 0.5, minDistinctPeriods: 1 }, qualityApproved: false, attention: null, absence: { graceMs: 900_000, minReturnObservations: 2, minReturnSpanMs: 20_000 } },
    modelRegistryVersion: "registry-v1", model: studyModel, modelCompatibility: "compatible" };
  return { status: "ready", policy, policyHash: await studyHash(policy), sources: [] };
}
export const studyDeliveryPolicy = { maxRecords: 4_096, maxPayloadBytes: 32 * 1024 * 1024, maxAttempts: 5, retryDelayMs: 1_000, entryTtlMs: 86_400_000, ackRetentionMs: 86_400_000, leaseMs: 30_000 };
