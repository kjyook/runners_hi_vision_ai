import type { FiveFactorObservation } from "./observation.js";
import type { ManagementReason } from "./study-read-models.js";
import type { StudyIntervalBatch, StudyIntervalRun, StudyIntervalScope, StudyIntervalSummary } from "./study-interval.js";
import {
  STUDY_INTERVAL_LIMITS, STUDY_INTERVAL_REASONS, canonicalStudyInterval, decodeStudyFactorState,
  studyIntervalRunLastAt, summarizeStudyIntervalRuns, validateStudyIntervalBatch,
} from "./study-interval.js";

export interface StudyIntervalReasonRule {
  readonly minObservations: number; readonly minSpanMs: number; readonly prolongedSpanMs: number;
  readonly minEpisodesForRepeat: number; readonly minPeriodsForRepeat: number;
}
export interface StudyIntervalAnalysisPolicy {
  readonly quality: {
    readonly minPresenceObservations: number; readonly minReceivedCoverage: number;
    readonly minPresenceCoverage: number; readonly minDistinctPeriods: number;
  };
  /** Chosen by a trusted server policy, never copied from an intake body. */
  readonly qualityApproved: boolean;
  readonly attention: {
    readonly version: string;
    readonly rules: Readonly<Record<ManagementReason, StudyIntervalReasonRule>>;
    readonly stableMinJointObservations: number;
    readonly stableMinJointRatio: number; readonly stableMinPresenceRatio: number;
  } | null;
  /** Research/continuity regression only: interval-v1 never exposes a numeric focus value. */
  readonly absence: { readonly graceMs: 900000; readonly minReturnObservations: number; readonly minReturnSpanMs: number } | null;
}
export interface StudyIntervalEpisode {
  readonly episodeKey: string; readonly sessionId: string; readonly captureStreamId: string;
  readonly reason: ManagementReason; readonly firstObservedAt: string; readonly lastObservedAt: string;
  readonly observationCount: number; readonly maxObservedGapMs: number;
  readonly originPeriodKey: string; readonly periodKeys: readonly string[];
  readonly status: "candidate" | "limited";
}
export interface StudyIntervalFinding {
  readonly reason: ManagementReason | "stable_study_observation" | "limited_observation";
  readonly kind: "repeated_across_periods" | "single_prolonged" | "stable_study_observation" | "limited_observation";
  readonly episodeKeys: readonly string[]; readonly periodKeys: readonly string[];
}
export interface MergedStudyIntervals {
  readonly schemaVersion: 1; readonly mode: "interval-v1";
  readonly period: StudyIntervalBatch["period"]; readonly studentId: string;
  readonly window: { readonly start: string; readonly end: string };
  readonly summary: StudyIntervalSummary;
  readonly policySegments: readonly {
    readonly samplingPolicyVersion: string; readonly cadenceMs: number;
    readonly aggregationVersion: string; readonly model: StudyIntervalBatch["policy"]["model"];
    readonly summary: StudyIntervalSummary;
  }[];
  readonly samplingPolicyVersions: readonly string[];
  readonly sessionState: StudyIntervalBatch["sessionState"];
  readonly quality: "sufficient" | "limited" | "no_data";
  readonly limitations: readonly string[];
  readonly episodes: readonly StudyIntervalEpisode[];
  readonly findings: readonly StudyIntervalFinding[];
  readonly absence: { readonly grace: number; readonly charged: number; readonly unknown: number };
  readonly intervalRefs: readonly { readonly intervalId: string; readonly revision: number; readonly batchId: string }[];
  readonly latestObservedAt: string | null;
  readonly focusValue: null;
}
function freezeResult<T>(value: T): T {
  if (value !== null && typeof value === "object" && !Object.isFrozen(value)) {
    for (const child of Object.values(value)) freezeResult(child);
    Object.freeze(value);
  }
  return value;
}
const ms = (at: string) => Date.parse(at);
const instant = (at: number) => new Date(at).toISOString();
const integer = (v: unknown, min = 0): v is number => typeof v === "number" && Number.isSafeInteger(v) && v >= min;
const probability = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v) && v >= 0 && v <= 1;
const fail = (reason: string): never => { throw new Error(reason); };
const requireValue = (ok: boolean, reason: string) => { if (!ok) fail(reason); };
const valid = (r: StudyIntervalRun) => r.captured && r.received && r.targetEligible && r.compatible && r.status === "eligible" && r.code !== null;
function checkedPolicy(p: StudyIntervalAnalysisPolicy | undefined): StudyIntervalAnalysisPolicy | undefined {
  if (p === undefined) return undefined;
  requireValue(typeof p === "object" && p !== null && typeof p.qualityApproved === "boolean"
    && typeof p.quality === "object" && p.quality !== null, "invalid_interval_analysis_policy");
  requireValue(integer(p.quality.minPresenceObservations) && integer(p.quality.minDistinctPeriods)
    && probability(p.quality.minReceivedCoverage) && probability(p.quality.minPresenceCoverage), "invalid_interval_analysis_policy");
  if (p.absence !== null) requireValue(p.absence.graceMs === 900000 && integer(p.absence.minReturnObservations, 1)
    && integer(p.absence.minReturnSpanMs), "invalid_interval_analysis_policy");
  if (p.attention !== null) {
    requireValue(typeof p.attention.version === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(p.attention.version)
      && integer(p.attention.stableMinJointObservations)
      && probability(p.attention.stableMinJointRatio) && probability(p.attention.stableMinPresenceRatio), "invalid_interval_analysis_policy");
    for (const reason of STUDY_INTERVAL_REASONS) {
      const r = p.attention.rules[reason];
      requireValue(!!r && integer(r.minObservations, 1) && integer(r.minSpanMs)
        && integer(r.prolongedSpanMs) && integer(r.minEpisodesForRepeat, 1) && integer(r.minPeriodsForRepeat, 1), "invalid_interval_analysis_policy");
    }
  }
  return p;
}
/** Stable source key, not a credential. Photo candidates may use the same key. */
export function studyIntervalEpisodeKey(scope: StudyIntervalScope, reason: ManagementReason, originSlotOrdinal: number): string {
  return [scope.facilityId, scope.studentId, scope.sessionId, scope.captureStreamId, scope.planId, reason, originSlotOrdinal].join("/");
}
function compatibleContinuity(a: StudyIntervalBatch, b: StudyIntervalBatch): boolean {
  return a.scope.facilityId === b.scope.facilityId && a.scope.studentId === b.scope.studentId
    && a.scope.deviceId === b.scope.deviceId && a.scope.sessionId === b.scope.sessionId
    && a.scope.captureStreamId === b.scope.captureStreamId && a.scope.planId === b.scope.planId
    && canonicalStudyInterval(a.policy) === canonicalStudyInterval(b.policy);
}
function sourceKey(batch: StudyIntervalBatch): string {
  const s = batch.scope;
  return canonicalStudyInterval([s.deviceId, s.sessionId, s.captureStreamId, s.planId]);
}
interface OrdinalRange { first: number; last: number; }
/** Inclusive ranges avoid overflowing the safe ordinal at MAX_SAFE_INTEGER + 1. */
function overlapCount(ranges: readonly OrdinalRange[], first: number, last: number): number {
  let low = 0, high = ranges.length;
  while (low < high) {
    const middle = Math.floor((low + high) / 2);
    if (ranges[middle]!.last < first) low = middle + 1; else high = middle;
  }
  let count = 0;
  for (let i = low; i < ranges.length && ranges[i]!.first <= last; i++)
    count += Math.max(0, Math.min(last, ranges[i]!.last) - Math.max(first, ranges[i]!.first) + 1);
  return count;
}
interface CoverageProof {
  readonly coverage: StudyIntervalBatch["coverage"];
  readonly captured: ReadonlyMap<string, readonly OrdinalRange[]>;
}
function coverageProof(batches: readonly StudyIntervalBatch[]): CoverageProof | null {
  if (!batches.every(b => b.coverage.expectedFirstSlotOrdinal !== undefined)) return null;
  const expected = new Map<string, OrdinalRange[]>(), captured = new Map<string, OrdinalRange[]>();
  let denominator = 0, captureCount = 0, presenceCount = 0;
  for (const b of batches) {
    const key = sourceKey(b), ranges = expected.get(key) ?? [], first = b.coverage.expectedFirstSlotOrdinal!, count = b.coverage.expectedObservations!;
    if (count > 0) ranges.push({ first, last: first + (count - 1) });
    expected.set(key, ranges); denominator += count;
  }
  for (const b of batches) {
    const key = sourceKey(b), expectedRanges = expected.get(key)!, actual = captured.get(key) ?? [];
    for (const run of b.runs) if (run.firstSlotOrdinal !== null && run.captured) {
      const first = run.firstSlotOrdinal, last = first + (run.count - 1);
      // The merge's source-ordinal checks guarantee that every actual capture is counted once.
      actual.push({ first, last });
      const count = overlapCount(expectedRanges, first, last); captureCount += count;
      if (valid(run) && decodeStudyFactorState(run.code!).person_visible !== "unknown") presenceCount += count;
    }
    captured.set(key, actual);
  }
  return { coverage: { expectedObservations: denominator, expectedCapturedObservations: captureCount,
    coveredPresenceObservations: presenceCount }, captured };
}
function neutralEmpty(batch: StudyIntervalBatch, proof: CoverageProof | null): boolean {
  if (batch.sessionState !== "observed") return false;
  const count = batch.coverage.expectedObservations;
  if (count === 0) return true;
  const first = batch.coverage.expectedFirstSlotOrdinal;
  return proof !== null && first !== undefined && count !== null
    && overlapCount(proof.captured.get(sourceKey(batch)) ?? [], first, first + (count - 1)) === count;
}
function combinedCoverage(batches: readonly StudyIntervalBatch[]): StudyIntervalBatch["coverage"] {
  const proof = coverageProof(batches);
  if (proof) return proof.coverage;
  return {
    expectedObservations: batches.some(b => b.coverage.expectedObservations === null) ? null
      : batches.reduce((n, b) => n + b.coverage.expectedObservations!, 0),
    expectedCapturedObservations: batches.reduce((n, b) => n + b.coverage.expectedCapturedObservations, 0),
    coveredPresenceObservations: batches.reduce((n, b) => n + b.coverage.coveredPresenceObservations, 0),
  };
}
interface MutableEpisode {
  episodeKey: string; sessionId: string; captureStreamId: string; reason: ManagementReason;
  firstObservedAt: string; lastObservedAt: string; observationCount: number; maxObservedGapMs: number;
  originPeriodKey: string; periods: Set<string>;
}
interface Point { batch: StudyIntervalBatch; run: StudyIntervalRun; at: string; ordinal: number; }
function periodKey(batch: StudyIntervalBatch, at: string): string {
  const ordinal = Math.floor((ms(at) - ms(batch.period.start)) / (batch.policy.qualityPeriodMinutes * 60_000));
  return batch.period.serviceDate + ":period:" + ordinal;
}
function positive(run: StudyIntervalRun, f: FiveFactorObservation | null, reason: ManagementReason): boolean {
  if (!valid(run) || f === null) return false;
  if (reason === "absence_observed") return f.person_visible === "no";
  if (f.person_visible !== "yes") return false;
  return reason === "phone_interaction_observed" ? !run.authorizedPhoneStudy && f.phone_interaction === "yes" : f.desk_resting === "yes";
}
function observedBoundary(batch: StudyIntervalBatch, ordinal: number, edge: "first" | "last"): number | null {
  const analysisRuns = batch.runs.filter(run => run.firstSlotOrdinal !== null);
  const run = edge === "first" ? analysisRuns[0] : analysisRuns.at(-1);
  if (!run || !valid(run) || run.code === null || run.exclusionReasons.includes("not_analysis_target")
    || decodeStudyFactorState(run.code).person_visible === "unknown") return null;
  const offset = edge === "first" ? 0 : run.count - 1;
  return run.firstSlotOrdinal! + offset === ordinal ? ms(run.firstAt) + offset * run.stepMs : null;
}
function verifiedRenewal(previous: StudyIntervalBatch, successor: StudyIntervalBatch): boolean {
  const renewal = successor.renewal, prior = previous.scope, moved = successor.scope;
  const { expectedFirstSlotOrdinal: first, expectedObservations: count } = previous.coverage;
  if (!renewal || renewal.previousCaptureStreamId !== prior.captureStreamId || renewal.previousPlanId !== prior.planId
    || renewal.previousPlanStoppedAt !== previous.window.end || first === undefined || !count
    || prior.deviceId !== moved.deviceId || prior.sessionId !== moved.sessionId
    || previous.sessionState !== "observed" || successor.sessionState !== "observed"
    || previous.clock.clockSyncId === null || successor.clock.clockSyncId === null
    || canonicalStudyInterval(previous.policy) !== canonicalStudyInterval(successor.policy)) return false;
  const cadence = successor.policy.cadenceMs;
  const windowGap = ms(successor.window.start) - ms(previous.window.end);
  if (windowGap < 0 || windowGap > cadence) return false;
  const before = observedBoundary(previous, first + count - 1, "last"), after = observedBoundary(successor, 0, "first");
  return before !== null && after !== null && after > before && after - before <= 2 * cadence;
}
function analyze(batches: readonly StudyIntervalBatch[], policy: StudyIntervalAnalysisPolicy | undefined, proof: CoverageProof | null, renewals: ReadonlySet<string>) {
  const episodes: MutableEpisode[] = [];
  const active = new Map<ManagementReason, MutableEpisode>();
  const absence = { grace: 0, charged: 0, unknown: 0 };
  let state: "unknown" | "ready" | "absent" = "unknown";
  let origin: string | null = null, returnFirst: string | null = null, returnCount = 0;
  let previous: Point | null = null, firstPoint = true, previousWindow: StudyIntervalBatch | null = null;
  for (const batch of batches) {
    // A nonanalysis-only partial block carries no analysis ordinal, but still proves an unbroken window chain.
    const renewed = renewals.has(batch.intervalId);
    if (previousWindow && !renewed && (previousWindow.window.end !== batch.window.start || !compatibleContinuity(previousWindow, batch))) {
      previous = null; active.clear(); state = "unknown"; origin = null; returnFirst = null; returnCount = 0;
    }
    previousWindow = batch;
    if (!batch.runs.some(run => run.firstSlotOrdinal !== null)
      && !neutralEmpty(batch, proof)) { previous = null; active.clear(); state = "unknown"; origin = null; returnFirst = null; returnCount = 0; }
    for (const run of batch.runs) {
      // General/nonanalysis captures affect raw metrics but are absent from the behavior sequence.
      if (run.captured && run.exclusionReasons.includes("not_analysis_target")) continue;
      const factors = run.code === null ? null : decodeStudyFactorState(run.code);
      for (let i = 0; i < run.count; i++) {
        const at = instant(ms(run.firstAt) + i * run.stepMs), ordinal = run.firstSlotOrdinal! + i;
        const claimed = i > 0 || run.contiguousToPrevious;
        const adjacent = previous !== null && at > previous.at
          && (claimed && compatibleContinuity(previous.batch, batch) && ordinal === previous.ordinal + 1
            || renewed && ordinal === 0 && previous.batch !== batch);
        if (firstPoint && run.historyOriginKnown) state = "ready";
        if (previous && !adjacent) { state = "unknown"; origin = null; returnFirst = null; returnCount = 0; }
        const person = valid(run) ? factors!.person_visible : "unknown";
        if (person === "unknown") { state = "unknown"; origin = null; returnFirst = null; returnCount = 0; }
        else if (person === "yes") {
          if (returnFirst === null) returnFirst = at;
          returnCount++;
          if (policy?.absence && returnCount >= policy.absence.minReturnObservations
            && ms(at) - ms(returnFirst) >= policy.absence.minReturnSpanMs) { state = "ready"; origin = null; }
        } else {
          returnFirst = null; returnCount = 0;
          if (state === "ready") { state = "absent"; origin = at; }
          if (!policy?.absence || state !== "absent" || origin === null) absence.unknown++;
          else if (ms(at) - ms(origin) > policy.absence.graceMs) absence.charged++;
          else absence.grace++;
        }
        for (const reason of STUDY_INTERVAL_REASONS) {
          if (!positive(run, factors, reason)) { active.delete(reason); continue; }
          let episode = active.get(reason);
          if (!episode || !adjacent) {
            episode = { episodeKey: studyIntervalEpisodeKey(batch.scope, reason, ordinal),
              sessionId: batch.scope.sessionId, captureStreamId: batch.scope.captureStreamId, reason,
              firstObservedAt: at, lastObservedAt: at, observationCount: 0, maxObservedGapMs: 0,
              originPeriodKey: periodKey(batch, at), periods: new Set() };
            active.set(reason, episode); episodes.push(episode);
          }
          if (episode.observationCount > 0) episode.maxObservedGapMs = Math.max(episode.maxObservedGapMs, ms(at) - ms(episode.lastObservedAt));
          episode.observationCount++; episode.lastObservedAt = at; episode.periods.add(periodKey(batch, at));
        }
        previous = { batch, run, at, ordinal }; firstPoint = false;
      }
    }
  }
  const values: StudyIntervalEpisode[] = episodes.map<StudyIntervalEpisode>(e => {
    const rule = policy?.attention?.rules[e.reason];
    return { episodeKey: e.episodeKey, sessionId: e.sessionId, captureStreamId: e.captureStreamId, reason: e.reason,
      firstObservedAt: e.firstObservedAt, lastObservedAt: e.lastObservedAt, observationCount: e.observationCount,
      maxObservedGapMs: e.maxObservedGapMs, originPeriodKey: e.originPeriodKey, periodKeys: [...e.periods].sort(),
      status: rule && policy!.qualityApproved && e.observationCount >= rule.minObservations
        && ms(e.lastObservedAt) - ms(e.firstObservedAt) >= rule.minSpanMs ? "candidate" : "limited" };
  }).sort((a, b) => a.firstObservedAt.localeCompare(b.firstObservedAt) || a.reason.localeCompare(b.reason) || a.episodeKey.localeCompare(b.episodeKey));
  const findings: StudyIntervalFinding[] = [];
  if (policy?.qualityApproved && policy.attention !== null) {
    for (const reason of STUDY_INTERVAL_REASONS) {
      const rule = policy.attention.rules[reason], candidates = values.filter(e => e.reason === reason && e.status === "candidate");
      const origins = [...new Set(candidates.map(e => e.originPeriodKey))].sort();
      if (candidates.length >= rule.minEpisodesForRepeat && origins.length >= rule.minPeriodsForRepeat) {
        findings.push({ reason, kind: "repeated_across_periods", episodeKeys: candidates.map(e => e.episodeKey), periodKeys: origins });
      } else {
        for (const e of candidates) if (ms(e.lastObservedAt) - ms(e.firstObservedAt) >= rule.prolongedSpanMs)
          findings.push({ reason, kind: "single_prolonged", episodeKeys: [e.episodeKey], periodKeys: e.periodKeys });
      }
    }
  }
  return { episodes: values, findings, absence };
}
/** Inputs must already be selected as-of a receipt cutoff. Conflicting revisions are never silently averaged. */
export function mergeStudyIntervals(raw: readonly unknown[], policyInput?: StudyIntervalAnalysisPolicy): MergedStudyIntervals {
  return merge(raw, policyInput);
}
/** Candidate IDs remain tied to their original source even when findings cross a verified renewal. */
export function mergeStudyIntervalsForEvidence(raw: readonly unknown[], policyInput?: StudyIntervalAnalysisPolicy):
  Pick<MergedStudyIntervals, "quality" | "episodes"> {
  const { quality, episodes } = merge(raw, policyInput, true);
  return { quality, episodes };
}
function merge(raw: readonly unknown[], policyInput?: StudyIntervalAnalysisPolicy, sourceLocalEpisodes = false): MergedStudyIntervals {
  requireValue(Array.isArray(raw) && raw.length > 0 && raw.length <= STUDY_INTERVAL_LIMITS.maxMergeIntervals, "invalid_interval_merge");
  const policy = checkedPolicy(policyInput);
  const unique = new Map<string, StudyIntervalBatch>(), identities = new Map<string, string>();
  for (const input of raw) {
    const checked = validateStudyIntervalBatch(input);
    if (!checked.ok) throw new Error("invalid_interval_merge");
    const batch = checked.value, key = batch.intervalId;
    const prior = unique.get(key);
    if (prior) {
      if (prior.revision !== batch.revision) fail("interval_revision_selection_required");
      requireValue(canonicalStudyInterval(prior) === canonicalStudyInterval(batch), "interval_content_conflict");
      continue;
    }
    const original = identities.get(batch.batchId);
    requireValue(original === undefined || original === key, "interval_identity_conflict");
    identities.set(batch.batchId, key); unique.set(key, batch);
  }
  const batches = [...unique.values()].sort((a, b) => a.window.start.localeCompare(b.window.start) || a.intervalId.localeCompare(b.intervalId));
  const first = batches[0]!;
  let total = 0, hasIntervalGap = false;
  const renewals = new Set<string>();
  const ordinalRanges = new Map<string, number>();
  const expectedRanges = new Map<string, { first: number; last: number | null }>();
  for (let index = 0; index < batches.length; index++) {
    const batch = batches[index]!, previous = batches[index - 1];
    requireValue(batch.scope.facilityId === first.scope.facilityId && batch.scope.studentId === first.scope.studentId
      && canonicalStudyInterval(batch.period) === canonicalStudyInterval(first.period), "interval_scope_mismatch");
    requireValue(batch.policy.qualityPeriodMinutes === first.policy.qualityPeriodMinutes, "interval_quality_period_mismatch");
    if (previous) {
      requireValue(previous.window.end <= batch.window.start, "overlapping_interval");
      if (verifiedRenewal(previous, batch)) renewals.add(batch.intervalId);
      else if (previous.window.end < batch.window.start) hasIntervalGap = true;
    }
    const streamKey = sourceKey(batch);
    if (batch.coverage.expectedFirstSlotOrdinal !== undefined) {
      const begin = batch.coverage.expectedFirstSlotOrdinal, count = batch.coverage.expectedObservations!, prior = expectedRanges.get(streamKey);
      requireValue(prior === undefined || begin >= prior.first && (prior.last === null || begin > prior.last), "overlapping_expected_source_ordinal");
      expectedRanges.set(streamKey, { first: begin, last: count > 0 ? begin + (count - 1) : prior?.last ?? null });
    }
    const analysisRuns = batch.runs.filter(run => run.firstSlotOrdinal !== null);
    if (analysisRuns.length > 0) {
      const begin = analysisRuns[0]!.firstSlotOrdinal!, last = analysisRuns[analysisRuns.length - 1]!;
      const priorOrdinal = ordinalRanges.get(streamKey);
      requireValue(priorOrdinal === undefined || begin > priorOrdinal, "overlapping_source_ordinal");
      ordinalRanges.set(streamKey, last.firstSlotOrdinal! + last.count - 1);
    }
    total += batch.runs.reduce((n, run) => n + run.count, 0);
    requireValue(total <= STUDY_INTERVAL_LIMITS.maxMergeSamples, "interval_merge_capacity_exceeded");
  }
  const summary = summarizeStudyIntervalRuns({ ...first, coverage: combinedCoverage(batches) }, batches.flatMap(b => b.runs));
  const groups = new Map<string, StudyIntervalBatch[]>();
  for (const batch of batches) {
    const key = canonicalStudyInterval(batch.policy), group = groups.get(key) ?? [];
    group.push(batch); groups.set(key, group);
  }
  const segments = [...groups.entries()].sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0).map(([, values]) => {
    const head = values[0]!;
    return { samplingPolicyVersion: head.policy.samplingPolicyVersion, cadenceMs: head.policy.cadenceMs,
      aggregationVersion: head.policy.aggregationVersion, model: head.policy.model,
      summary: summarizeStudyIntervalRuns({ ...head, coverage: combinedCoverage(values) }, values.flatMap(b => b.runs)) };
  });
  const versions = [...new Set(batches.map(b => b.policy.samplingPolicyVersion))].sort();
  const sessionState = batches.some(b => b.sessionState === "unresolved") ? "unresolved"
    : batches.some(b => b.sessionState === "end_unknown") ? "end_unknown"
    : batches.some(b => b.sessionState === "observed") ? "observed" : "not_started";
  const limitations = new Set(batches.flatMap(b => b.limitations));
  const proof = coverageProof(batches);
  if (!proof && batches.some(b => b.coverage.expectedFirstSlotOrdinal !== undefined)) limitations.add("mixed_expected_slot_proof");
  if (hasIntervalGap) limitations.add("interval_gap");
  if (batches.some(batch => !batch.runs.some(run => run.firstSlotOrdinal !== null)
    && batch.coverage.expectedObservations !== null && batch.coverage.expectedObservations > 0 && !neutralEmpty(batch, proof))) limitations.add("missing_interval_analysis");
  const analysis = analyze(batches, policy, proof, renewals);
  if (!policy?.attention) limitations.add("attention_policy_unconfigured");
  else if (!policy.qualityApproved) limitations.add("attention_quality_unverified");
  if (analysis.absence.unknown > 0) limitations.add(policy?.absence ? "absence_continuity_unknown" : "absence_policy_unconfigured");
  const c = summary.counts;
  if (c.observationsReceived === 0) limitations.add("no_observations");
  if (c.targetCaptures === 0) limitations.add("no_target_captures");
  if (summary.captureCoverage === null || summary.captureCoverage.value === null) limitations.add("unknown_capture_coverage");
  else if (policy && summary.captureCoverage.value < policy.quality.minReceivedCoverage) limitations.add("insufficient_capture_coverage");
  if (summary.presenceCoverage === null || summary.presenceCoverage.value === null) limitations.add("unknown_presence_coverage");
  else if (policy && summary.presenceCoverage.value < policy.quality.minPresenceCoverage) limitations.add("insufficient_presence_coverage");
  if (policy && c.presenceKnown < policy.quality.minPresenceObservations) limitations.add("insufficient_presence_observations");
  if (policy && summary.periodMetrics.filter(p => p.presenceKnown > 0).length < policy.quality.minDistinctPeriods) limitations.add("insufficient_period_distribution");
  if (versions.length > 1) limitations.add("mixed_sampling_policy");
  if (segments.length > versions.length) limitations.add("mixed_interval_policy");
  if (sessionState !== "observed") limitations.add(sessionState === "not_started" ? "learning_not_started" : sessionState === "end_unknown" ? "session_end_unknown" : "session_unresolved");
  if (!policy?.qualityApproved) limitations.add("quality_unverified");
  const sufficient = [...limitations].every(reason => reason === "attention_policy_unconfigured");
  const quality = c.observationsReceived === 0 ? "no_data" : sufficient ? "sufficient" : "limited";
  const findings = [...analysis.findings];
  const attention = policy?.attention, study = summary.jointStudyObservation, presence = summary.metrics.person_visible;
  if (sufficient && policy?.qualityApproved && attention && findings.length === 0
    && study.numerator >= attention.stableMinJointObservations && study.value !== null && study.value >= attention.stableMinJointRatio
    && presence.value !== null && presence.value >= attention.stableMinPresenceRatio
    && summary.periodMetrics.filter(p => p.positiveStudyObservations > 0).length >= policy.quality.minDistinctPeriods) {
    findings.push({ reason: "stable_study_observation", kind: "stable_study_observation", episodeKeys: [],
      periodKeys: summary.periodMetrics.filter(p => p.positiveStudyObservations > 0).map(p => p.periodKey).sort() });
  }
  if (!sufficient) findings.push({ reason: "limited_observation", kind: "limited_observation", episodeKeys: [], periodKeys: [] });
  const latest = batches.flatMap(b => b.runs.filter(r => r.captured).map(studyIntervalRunLastAt)).sort().at(-1) ?? null;
  return freezeResult<MergedStudyIntervals>({
    schemaVersion: 1, mode: "interval-v1", period: first.period, studentId: first.scope.studentId,
    window: { start: first.window.start, end: batches[batches.length - 1]!.window.end }, summary,
    policySegments: segments, samplingPolicyVersions: versions, sessionState, quality, limitations: [...limitations].sort(),
    episodes: sourceLocalEpisodes && renewals.size > 0 ? analyze(batches, policy, proof, new Set()).episodes : analysis.episodes,
    findings, absence: analysis.absence,
    intervalRefs: batches.map(b => ({ intervalId: b.intervalId, revision: b.revision, batchId: b.batchId })),
    latestObservedAt: latest, focusValue: null,
  });
}
