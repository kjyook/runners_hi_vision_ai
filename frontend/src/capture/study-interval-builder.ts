import {
  STUDY_INTERVAL_MS, STUDY_INTERVAL_LIMITS, canonicalStudyInterval, hasInconsistentStudyFactors, summarizeStudyInterval,
  type ModelProvenance, type StudyIntervalBatch, type StudyIntervalHeader, type StudyIntervalSample, type StudyIntervalPreparePolicy,
} from "@runners-high/contracts";
import type { StudyDetail, StudyDetailPlan } from "./study-detail-store.ts";

const same = (a: unknown, b: unknown) => canonicalStudyInterval(a) === canonicalStudyInterval(b);
const at = (value: number) => new Date(value).toISOString();
export interface StudyIntervalPart {
  readonly window: { readonly start: string; readonly end: string };
  readonly clock: StudyIntervalHeader["clock"];
  readonly model: ModelProvenance | null;
  readonly samples: readonly StudyIntervalSample[];
  readonly coverage: StudyIntervalHeader["coverage"];
  readonly sessionState: StudyIntervalHeader["sessionState"];
  readonly limitations: readonly string[];
}
/** Samples keep capture time. Scheduled ordinals/denominators come only from the original START. */
export function studyIntervalParts(plan: StudyDetailPlan, details: readonly StudyDetail[], policy: StudyIntervalPreparePolicy,
  endAt: string, endKnown: boolean): readonly StudyIntervalPart[] {
  const start = plan.start, anchor = Date.parse(start.reading.capturedAt), end = Date.parse(endAt), day = Date.parse(policy.period.start);
  if (!Number.isFinite(end) || end <= anchor || !start.policyReceiptId || end > Date.parse(policy.period.end)
    || anchor < day || details.length > 40_000) throw new Error("invalid_interval_source");
  const allRows = details.filter(row => row.run.slotIdPrefix === start.planId && row.capture.capturedAt >= start.reading.capturedAt)
    .slice().sort((a, b) => a.capture.capturedAt < b.capture.capturedAt ? -1 : a.capture.capturedAt > b.capture.capturedAt ? 1 : 0);
  const rows = allRows.filter(row => row.capture.capturedAt < endAt);
  const slots = new Map<number, StudyDetail>();
  for (const row of allRows) {
    if (row.capture.samplingPolicyVersion !== start.samplingPolicyVersion || row.capture.analysisScheduleVersion !== start.analysisScheduleVersion
      || row.run.policy.cadenceMs !== start.cadenceMs || row.scheduledAt !== at(anchor + row.slotOrdinal * start.cadenceMs)
      || !same(row.run.binding, start.binding) || row.capture.sessionId !== start.binding.sessionId
      || row.capture.captureStreamId !== start.captureStreamId || row.run.captureStreamId !== start.captureStreamId
      || slots.has(row.slotOrdinal)) throw new Error("invalid_interval_source");
    slots.set(row.slotOrdinal, row);
  }
  const boundaries = new Set<number>([anchor, end]);
  for (let value = day + (Math.floor((anchor - day) / STUDY_INTERVAL_MS) + 1) * STUDY_INTERVAL_MS; value < end; value += STUDY_INTERVAL_MS) boundaries.add(value);
  let clock = { clockSyncId: start.reading.clockSyncId, clockUncertaintyMs: start.reading.clockUncertaintyMs }, model = policy.model;
  const profiles = [{ at: anchor, clock, model }];
  const unsafeTransitions = new Set<number>();
  let previousCaptureAt: number | null = null;
  // A committed frame whose scheduled slot precedes this cutoff already fixes its profile,
  // even when its actual pixels belong to the next base bucket. Never backdate that split later.
  for (const row of allRows.filter(row => row.scheduledAt < endAt || row.capture.capturedAt < endAt)) {
    const capturedAt = Date.parse(row.capture.capturedAt), scheduledAt = Date.parse(row.scheduledAt);
    const nextClock = { clockSyncId: row.capture.clockSyncId, clockUncertaintyMs: row.capture.clockUncertaintyMs };
    const nextModel = row.expectedModel;
    if (clock.clockSyncId !== nextClock.clockSyncId || !same(model, nextModel)) {
      // A normal late frame belongs to the profile of its original scheduled slot. Splitting at
      // capturedAt would strand that slot in the old profile (and can create an empty base-bucket fragment).
      // Never move a profile behind an actual capture that already used the preceding profile.
      const aligned = scheduledAt >= anchor && scheduledAt <= capturedAt
        && capturedAt - scheduledAt <= row.run.policy.maxLatenessMs + row.run.policy.frameTimeoutMs
        && (previousCaptureAt === null || previousCaptureAt < scheduledAt);
      const boundary = aligned ? scheduledAt : capturedAt;
      if (!aligned) unsafeTransitions.add(row.slotOrdinal);
      if (boundary < end) boundaries.add(boundary); clock = nextClock; model = nextModel;
      profiles.push({ at: boundary, clock, model });
    }
    previousCaptureAt = capturedAt;
  }
  const sorted = [...boundaries].sort((a, b) => a - b), result: StudyIntervalPart[] = [];
  const normalCaptureTime = (sample: StudyIntervalSample): boolean => {
    if (sample.slotOrdinal === null) return false;
    const row = slots.get(sample.slotOrdinal);
    if (!row) return false;
    const lateness = Date.parse(row.capture.capturedAt) - Date.parse(row.scheduledAt);
    return lateness >= 0 && lateness <= row.run.policy.maxLatenessMs + row.run.policy.frameTimeoutMs;
  };
  let previous: StudyIntervalSample | null = null, previousModel: string | null = null;
  for (let index = 0; index < sorted.length - 1; index++) {
    const left = sorted[index]!, right = sorted[index + 1]!;
    if (left >= right) continue;
    const profile = profiles.filter(p => p.at <= left).at(-1)!;
    const actual = rows.filter(row => Date.parse(row.capture.capturedAt) >= left && Date.parse(row.capture.capturedAt) < right);
    const firstOrdinal = Math.max(0, Math.ceil((left - anchor) / start.cadenceMs)), afterOrdinal = Math.max(firstOrdinal, Math.ceil((right - anchor) / start.cadenceMs));
    const expected = afterOrdinal - firstOrdinal;
    if (expected > STUDY_INTERVAL_LIMITS.maxSamples || actual.length > STUDY_INTERVAL_LIMITS.maxSamples) throw new Error("capacity_exceeded");
    const samples: StudyIntervalSample[] = actual.map(row => {
      const observation = row.analysis?.submission, reasons: string[] = [];
      const targetEligible = row.capture.targetScope === "assigned_study_place";
      const compatible = observation !== undefined && profile.model !== null && same(observation.model, profile.model)
        && same(profile.model, policy.model) && policy.modelCompatibility === "compatible";
      const factors = observation?.factors ?? null;
      let status: StudyIntervalSample["status"] = "pending";
      if (!targetEligible) { status = "excluded"; reasons.push("wrong_target_scope"); }
      else if (!observation) { if (row.unavailableReason) { status = "failed"; reasons.push(row.unavailableReason); } else reasons.push("analysis_not_received"); }
      else if (observation.inferenceStatus === "failed") { status = "failed"; reasons.push(observation.failureReason ?? "model_error"); }
      else if (observation.inferenceStatus === "skipped") { status = "skipped"; reasons.push(observation.failureReason ?? "not_requested"); }
      else if (!compatible) { status = "excluded"; reasons.push("model_incompatible"); }
      else if (factors && hasInconsistentStudyFactors(factors)) { status = "inconsistent"; reasons.push("inconsistent_factors"); }
      else status = factors?.person_visible === "unknown" ? "unknown" : "eligible";
      return { at: row.capture.capturedAt, slotOrdinal: row.slotOrdinal, status, factors,
        captured: true, received: observation !== undefined, targetEligible, compatible, authorizedPhoneStudy: false,
        contiguousToPrevious: false, historyOriginKnown: false, exclusionReasons: reasons };
    });
    for (let ordinal = firstOrdinal; ordinal < afterOrdinal; ordinal++) if (!slots.has(ordinal)) samples.push({
      at: at(anchor + ordinal * start.cadenceMs), slotOrdinal: ordinal, status: "missing", factors: null, captured: false, received: false,
      targetEligible: plan.targetScope === "assigned_study_place", compatible: false, authorizedPhoneStudy: false, contiguousToPrevious: false, historyOriginKnown: false, exclusionReasons: ["scheduled_capture_missing"],
    });
    samples.sort((a, b) => a.at < b.at ? -1 : a.at > b.at ? 1 : 0);
    // A renewed clock receipt is still independently assessed against this original plan/generation on intake.
    // Its ID is an authority/profile boundary, not evidence that the behavior sequence stopped.
    const modelKey = canonicalStudyInterval(profile.model);
    for (let i = 0; i < samples.length; i++) {
      const sample = samples[i]!, adjacent = previous !== null && previousModel === modelKey && previous.slotOrdinal !== null
        && sample.slotOrdinal === previous.slotOrdinal + 1 && previous.at < sample.at && previous.captured && sample.captured
        && !unsafeTransitions.has(sample.slotOrdinal!)
        && normalCaptureTime(previous) && normalCaptureTime(sample);
      samples[i] = { ...sample, contiguousToPrevious: adjacent,
        historyOriginKnown: sample.slotOrdinal === 0 && sample.captured && sample.targetEligible };
      previous = samples[i]!; previousModel = modelKey;
    }
    const capturedExpected = actual.filter(row => row.slotOrdinal >= firstOrdinal && row.slotOrdinal < afterOrdinal).length;
    const coveredPresence = samples.filter(s => s.slotOrdinal! >= firstOrdinal && s.slotOrdinal! < afterOrdinal && s.status === "eligible"
      && s.compatible && (s.factors?.person_visible === "yes" || s.factors?.person_visible === "no")).length;
    const partClock = { clockSyncId: profile.clock.clockSyncId, clockUncertaintyMs: profile.clock.clockSyncId === null ? null
      : Math.max(profile.clock.clockUncertaintyMs ?? 0, ...actual.map(row => row.capture.clockUncertaintyMs ?? 0)) };
    result.push({ window: { start: at(left), end: at(right) }, clock: partClock, model: profile.model, samples,
      coverage: { expectedObservations: expected, expectedFirstSlotOrdinal: firstOrdinal,
        expectedCapturedObservations: capturedExpected, coveredPresenceObservations: coveredPresence },
      sessionState: endKnown ? "observed" : "end_unknown", limitations: endKnown ? [] : ["capture_end_unknown"] });
  }
  return result;
}
export function buildStudyIntervalPart(plan: StudyDetailPlan, policy: StudyIntervalPreparePolicy, part: StudyIntervalPart,
  identity: { readonly intervalId: string; readonly batchId: string; readonly revision: number; readonly previousRevisionHash: string | null }): StudyIntervalBatch {
  const start = plan.start;
  if (!start.policyReceiptId) throw new Error("plan_policy_unavailable");
  return summarizeStudyInterval({ schemaVersion: 1, mode: "interval-v1", ...identity,
    scope: { facilityId: plan.owner.facilityId, studentId: plan.owner.studentId, deviceId: plan.owner.deviceId,
      sessionId: start.binding.sessionId, captureStreamId: start.captureStreamId, planId: start.planId, policyReceiptId: start.policyReceiptId },
    period: policy.period, window: part.window,
    ...(start.renewal && part.window.start === start.reading.capturedAt && part.coverage.expectedFirstSlotOrdinal === 0
      && part.coverage.expectedObservations ? { renewal: start.renewal } : {}),
    policy: { aggregationVersion: policy.aggregationVersion, samplingPolicyVersion: start.samplingPolicyVersion,
      analysisScheduleVersion: start.analysisScheduleVersion, cadenceMs: start.cadenceMs, qualityPeriodMinutes: policy.qualityPeriodMinutes, model: part.model },
    clock: part.clock, coverage: part.coverage, sessionState: part.sessionState, candidates: [], limitations: part.limitations }, part.samples);
}
