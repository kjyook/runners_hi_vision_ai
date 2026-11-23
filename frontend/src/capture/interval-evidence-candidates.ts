import {
  STUDY_INTERVAL_LIMITS, decodeStudyFactorState, mergeStudyIntervalsForEvidence, validateLocalEvidenceRef, validateStudyIntervalBatch,
  type StudyIntervalAnalysisPolicy, type StudyIntervalBatch, type StudyIntervalCandidate,
} from "@runners-high/contracts";
import { sameOwner } from "../../lib/capture/policy.ts";
import type { ProducedCapture } from "../../lib/capture/types.ts";

/** Matches one observed grid point; a capture between observations cannot stand in for the episode. */
function observed(batch: StudyIntervalBatch, at: string, reason: StudyIntervalCandidate["reason"]): boolean {
  const instant = Date.parse(at);
  for (const run of batch.runs) {
    const first = Date.parse(run.firstAt), offset = instant - first;
    if (offset < 0 || offset > run.stepMs * (run.count - 1) || run.count > 1 && (run.stepMs === 0 || offset % run.stepMs !== 0)) continue;
    if (!run.captured || !run.received || !run.targetEligible || !run.compatible || run.status !== "eligible" || run.code === null) return false;
    const factors = decodeStudyFactorState(run.code);
    return reason === "absence_observed" ? factors.person_visible === "no" : factors.person_visible === "yes"
      && (reason === "phone_interaction_observed" ? !run.authorizedPhoneStudy && factors.phone_interaction === "yes" : factors.desk_resting === "yes");
  }
  return false;
}
/** Adds only a bounded candidate projection; neither all local refs nor photo bytes enter the batch.
 * Call for preview and final batch before content hashing. Student/day quota remains the server's authority. */
export function withIntervalEvidenceCandidates(input: StudyIntervalBatch, history: readonly StudyIntervalBatch[],
  local: readonly Pick<ProducedCapture, "capture" | "local">[], policy: StudyIntervalAnalysisPolicy, now: number): StudyIntervalBatch {
  const checked = validateStudyIntervalBatch(input);
  if (!checked.ok || !Number.isSafeInteger(now) || now < 0 || local.length > 40_000) throw new Error("invalid_interval_evidence_source");
  const batch = checked.value;
  // The current contribution replaces its old revision; no duplicate interval revision is merged.
  const sources = history.filter(b => b.intervalId !== batch.intervalId && b.scope.facilityId === batch.scope.facilityId
    && b.scope.studentId === batch.scope.studentId && b.period.serviceDate === batch.period.serviceDate);
  const merged = mergeStudyIntervalsForEvidence([...sources, batch], policy);
  const candidates: StudyIntervalCandidate[] = [];
  if (merged.quality === "sufficient") for (const episode of merged.episodes) {
    if (episode.status !== "candidate" || episode.observationCount < 2 || episode.sessionId !== batch.scope.sessionId
      || episode.captureStreamId !== batch.scope.captureStreamId) continue;
    const options = local.filter(row => {
      const { capture } = row, result = row.local;
      if (result.status !== "stored" || result.ref.localState !== "stored" || !sameOwner(capture, batch.scope) || !sameOwner(result.ref, batch.scope)
        || capture.sessionId !== batch.scope.sessionId || capture.captureStreamId !== batch.scope.captureStreamId
        || capture.capturedAt < batch.window.start || capture.capturedAt >= batch.window.end
        || capture.capturedAt < episode.firstObservedAt || capture.capturedAt > episode.lastObservedAt
        || capture.capturedAt !== result.ref.capturedAt || capture.captureId !== result.ref.captureId
        || capture.imageRef?.evidenceId !== result.ref.evidenceId || capture.imageRef.contentHash !== result.ref.contentHash
        || result.ref.mimeType !== "image/jpeg" || result.ref.byteSize > 16_777_216 || now >= Date.parse(result.ref.localExpiresAt)
        || !validateLocalEvidenceRef(result.ref).ok || !observed(batch, capture.capturedAt, episode.reason)) return false;
      return true;
    }).sort((a, b) => a.capture.capturedAt.localeCompare(b.capture.capturedAt) || a.capture.captureId.localeCompare(b.capture.captureId));
    const row = options[0]; if (!row || row.local.status !== "stored") continue;
    const ref = row.local.ref;
    candidates.push({ evidenceId: ref.evidenceId, captureId: ref.captureId, contentHash: ref.contentHash, mimeType: "image/jpeg",
      byteSize: ref.byteSize, capturedAt: ref.capturedAt, reason: episode.reason, episodeKey: episode.episodeKey });
  }
  const chosen: StudyIntervalCandidate[] = [], selectedPhotos = new Set<string>();
  while (chosen.length < STUDY_INTERVAL_LIMITS.maxCandidates && candidates.length > 0) {
    const reasons = chosen.map(c => c.reason), bucket = (c: StudyIntervalCandidate) => Math.floor((Date.parse(c.capturedAt) - Date.parse(batch.period.start)) / 900_000);
    const buckets = chosen.map(bucket);
    candidates.sort((a, b) => Number(reasons.includes(a.reason)) - Number(reasons.includes(b.reason))
      || Number(buckets.includes(bucket(a))) - Number(buckets.includes(bucket(b))) || a.capturedAt.localeCompare(b.capturedAt) || a.evidenceId.localeCompare(b.evidenceId));
    const next = candidates.shift()!, key = next.captureId + ":" + next.contentHash;
    if (!selectedPhotos.has(key)) { selectedPhotos.add(key); chosen.push(next); }
  }
  const result = validateStudyIntervalBatch({ ...batch, candidates: chosen });
  if (!result.ok) throw new Error("invalid_interval_evidence_source");
  return result.value;
}
