import { isServiceId, isServiceInstant, isServiceRecord, STUDY_INTERVAL_REASONS } from "@runners-high/contracts";
import type { BoundedReportDetail, StudyIntervalCandidate } from "@runners-high/contracts";

export interface LocalPhotoReference {
  readonly evidenceId: string;
  readonly capturedAt: string | null;
  readonly reason: StudyIntervalCandidate["reason"] | null;
}

type CandidateReference = Pick<StudyIntervalCandidate, "evidenceId" | "captureId" | "capturedAt" | "reason" | "episodeKey">;
const maxReferences = 3;
const compare = (a: string, b: string) => a === b ? 0 : a < b ? -1 : 1;
const bucket = (candidate: CandidateReference, periodStart: number) =>
  Math.floor((Date.parse(candidate.capturedAt) - periodStart) / 900_000);

export function selectLocalPhotoReferences(input: readonly CandidateReference[], periodStart: string): LocalPhotoReference[] {
  const candidates = [...input].sort((a, b) => compare(a.capturedAt, b.capturedAt)
    || compare(a.evidenceId, b.evidenceId) || compare(a.captureId, b.captureId)
    || compare(a.episodeKey, b.episodeKey) || compare(a.reason, b.reason));
  const output: LocalPhotoReference[] = [];
  const evidenceIds = new Set<string>();
  const episodes = new Set<string>();
  const captures = new Set<string>();
  const reasons = new Set<StudyIntervalCandidate["reason"]>();
  const buckets = new Set<number>();
  const origin = Date.parse(periodStart);
  const score = (candidate: CandidateReference) =>
    2 * Number(!reasons.has(candidate.reason)) + Number(!buckets.has(bucket(candidate, origin)));
  while (output.length < maxReferences) {
    let next: CandidateReference | undefined;
    for (const candidate of candidates) {
      if (evidenceIds.has(candidate.evidenceId) || captures.has(candidate.captureId) || episodes.has(candidate.episodeKey)) continue;
      if (!next || score(candidate) > score(next)) next = candidate;
    }
    if (!next) break;
    output.push({ evidenceId: next.evidenceId, capturedAt: next.capturedAt, reason: next.reason });
    evidenceIds.add(next.evidenceId);
    episodes.add(next.episodeKey);
    captures.add(next.captureId);
    reasons.add(next.reason);
    buckets.add(bucket(next, origin));
  }
  return output;
}

function isCandidate(value: unknown): value is CandidateReference {
  return isServiceRecord(value) && isServiceId(value.evidenceId) && isServiceId(value.captureId)
    && isServiceInstant(value.capturedAt) && STUDY_INTERVAL_REASONS.some(reason => reason === value.reason)
    && typeof value.episodeKey === "string" && value.episodeKey.length > 0 && value.episodeKey.length <= 1_024;
}

export function reportLocalPhotoReferences(report: Pick<BoundedReportDetail, "document"> & {header: {period: {start: string}}}): LocalPhotoReference[] {
  const { document, header } = report;
  if (document.sourceKind === "interval-v1") {
    const candidates = document.sourceManifest.selected.flatMap(source =>
      source.sourceKind === "interval-v1" && Array.isArray(source.candidates) && source.candidates.length <= maxReferences
        ? source.candidates.filter(isCandidate)
        : []);
    return selectLocalPhotoReferences(candidates, header.period.start);
  }
  return document.sourceKind === "raw-observations-v1" && "evidenceRefs" in document.content
    ? legacyLocalPhotoReferences(document.content.evidenceRefs)
    : [];
}

export function legacyLocalPhotoReferences(values: readonly unknown[]): LocalPhotoReference[] {
  const references = new Map<string, LocalPhotoReference>();
  for (const value of values) {
    if (!isServiceRecord(value) || !isServiceId(value.evidenceId) || references.has(value.evidenceId)) continue;
    references.set(value.evidenceId, {
      evidenceId: value.evidenceId,
      capturedAt: isServiceInstant(value.capturedAt) ? value.capturedAt : null,
      reason: null,
    });
    if (references.size === maxReferences) break;
  }
  return [...references.values()];
}
