import { createHash } from "node:crypto";
import { replayStudySession, type StoredCapture, type ObservationRevision } from "@runners-high/contracts";
import { selectObservationRevision } from "../observations/intake.js";
import type { AggregationInput, CapturePlan, ContextExclusion, PreparedObservation, PreparedStudent } from "./types.js";

export function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(",")}]`;
  if (typeof value === "object" && value !== null) return `{${Object.keys(value).sort()
    .map((key) => `${JSON.stringify(key)}:${canonical((value as Record<string, unknown>)[key])}`).join(",")}}`;
  return JSON.stringify(value);
}
export const manifestHash = (value: unknown): string => createHash("sha256").update(canonical(value)).digest("hex");
const between = (at: string, start: string, end: string) => at >= start && at < end;
const ms = Date.parse;
const iso = (value: number) => new Date(value).toISOString();
interface ActiveInterval { sessionId: string; deviceId: string; start: string; end: string; originKnown: boolean }
interface ExpectedEvent { key: string; slotId: string; at: string; until: string; plan: CapturePlan; ordinal: number; active: ActiveInterval }

function uniqueRecords<T extends { receivedAt: string }>(records: readonly T[], getId: (record: T) => string): T[] {
  const groups = new Map<string, T>();
  for (const item of records) {
    const previous = groups.get(getId(item));
    if (previous && canonical({ ...previous, receivedAt: null }) !== canonical({ ...item, receivedAt: null })) throw new Error("conflicting_configuration");
    if (!previous || item.receivedAt < previous.receivedAt) groups.set(getId(item), item);
  }
  return [...groups.values()].sort((a, b) => getId(a).localeCompare(getId(b)));
}

/** Validated, server-attributed read inputs only. No browser-provided session/photo claims become trusted here. */
export function prepareStudent(input: AggregationInput, studentId: string): PreparedStudent {
  const { period, window, dataCutoff, policy } = input;
  const scope = (v: { facilityId: string; studentId: string }) => v.facilityId === period.facilityId && v.studentId === studentId;
  const limitations = new Set<string>();
  const visibleCaptures = input.captures.filter((c) => c.receivedAt <= dataCutoff);
  const visibleObservations = input.observations.filter((o) => o.revision.receivedAt <= dataCutoff);
  const visiblePlans = input.plans?.filter((p) => p.receivedAt <= dataCutoff && scope(p)) ?? [];
  const catalogAvailable = input.sessions.status === "available" && input.sessions.receivedAt <= dataCutoff;
  const records = catalogAvailable ? input.sessions.events.filter((e) => e.receivedAt <= dataCutoff) : [];
  const sessionIds = [...new Set([
    ...records.filter(scope).map((e) => e.sessionId),
    ...visiblePlans.filter((p) => p.start < window.end && p.end > window.start).map((p) => p.sessionId),
    ...visibleCaptures.filter((c) => scope(c.submission) && between(c.submission.capturedAt, window.start, window.end))
      .flatMap((c) => c.submission.sessionId ? [c.submission.sessionId] : []),
  ])].sort();
  const active: ActiveInterval[] = [];
  let sessionUnresolved = !catalogAvailable;
  let endUnknown = false;
  let anySessionInWindow = false;
  const sessionManifest: unknown[] = [];
  if (!catalogAvailable) limitations.add("session_unresolved");
  if (input.sessions.completeFrom === null || input.sessions.completeFrom > window.start) limitations.add("incomplete_session_history");
  for (const sessionId of sessionIds) {
    const sessionRecords = records.filter((e) => e.sessionId === sessionId);
    const referencedNow = visibleCaptures.some((c) => scope(c.submission) && c.submission.sessionId === sessionId
      && between(c.submission.capturedAt, window.start, window.end))
      || visiblePlans.some((p) => p.sessionId === sessionId && p.start < window.end && p.end > window.start);
    const terminalSequence = sessionRecords.reduce((max, e) => Math.max(max, e.sequence), 0);
    // Even if old reason/metadata revisions conflict, a wholly past session whose terminal
    // variants all explicitly ended cannot supply today's active history. Current references
    // or uncertain terminal state still require full replay and fail-closed handling.
    if (!referencedNow && sessionRecords.length > 0 && sessionRecords.every((e) => e.occurredAt < window.start)
      && sessionRecords.filter((e) => e.sequence === terminalSequence).every((e) => e.kind === "end" && e.timeTrust === "verified")) continue;
    const replay = replayStudySession(records, { sessionId, dataCutoff });
    if (!replay.identity || !scope(replay.identity)) {
      sessionUnresolved = true; limitations.add("session_unresolved"); continue;
    }
    const relevant = replay.intervals.some((i) => i.start < window.end && (i.end === null || i.end > window.start));
    if (!relevant) continue;
    anySessionInWindow = true;
    const confirmations = input.sessions.activeConfirmations.filter((c) => c.sessionId === sessionId && c.receivedAt <= dataCutoff);
    const confirmedThrough = confirmations.map((c) => c.through).sort().at(-1) ?? null;
    sessionManifest.push({ sessionId, selectedEvents: replay.selectedEvents, confirmedThrough });
    for (const interval of replay.intervals) {
      if (interval.state !== "paused" || interval.start >= window.end || interval.end !== null && interval.end <= window.start) continue;
      const pause = replay.selectedEvents.find((e) => e.eventId === interval.sourceEventIds[0]);
      if (pause?.reason.origin === "automatic") limitations.add("automatic_pause_observation_gap");
      else if (pause?.reason.origin !== "manual") limitations.add("unknown_pause_observation_gap");
    }
    if (replay.status === "unresolved" || replay.intervals.some((i) => i.state === "unknown" && i.start < window.end
      && (i.end === null || i.end > window.start))) { sessionUnresolved = true; limitations.add("session_unresolved"); }
    if (replay.endStatus === "session_end_unknown" && (policy.scope === "day" || confirmedThrough === null || confirmedThrough < window.end)) {
      endUnknown = true; limitations.add("session_end_unknown");
    }
    for (const interval of replay.intervals) {
      if (interval.state !== "active") continue;
      const end = interval.end ?? confirmedThrough;
      if (end === null || end <= interval.start) continue;
      active.push({ sessionId, deviceId: replay.identity.deviceId, start: interval.start,
        end: end < window.end ? end : window.end,
        originKnown: replay.selectedEvents[0]?.kind === "start" && replay.selectedEvents[0].occurredAt === interval.start
          && input.sessions.completeFrom !== null && input.sessions.completeFrom <= interval.start
          && !records.some((e) => scope(e) && e.sessionId !== sessionId && e.kind === "start"
            && e.occurredAt >= input.sessions.completeFrom! && e.occurredAt < interval.start) });
    }
  }
  const relevantPlanIds = new Set(visiblePlans.filter((p) => active.some((i) => i.sessionId === p.sessionId && i.deviceId === p.deviceId
    && p.start < i.end && p.end > i.start)).map((p) => p.planId));
  // Relevance belongs to the immutable plan-ID group. Once one variant matters, a conflicting
  // past/future variant cannot be hidden by filtering its interval before conflict detection.
  const plans = uniqueRecords(visiblePlans.filter((p) => relevantPlanIds.has(p.planId)), (p) => p.planId);
  const contextGroups = new Map<string, ContextExclusion[]>();
  for (const c of input.context.filter((c) => c.receivedAt <= dataCutoff && scope(c)))
    contextGroups.set(c.exclusionId, [...(contextGroups.get(c.exclusionId) ?? []), c]);
  const contexts: ContextExclusion[] = [];
  for (const group of contextGroups.values()) {
    const revision = group.reduce((max, c) => Math.max(max, c.revision), 0);
    const latest = group.filter((c) => c.revision === revision).sort((a, b) => a.receivedAt.localeCompare(b.receivedAt));
    // Choose the latest revision before checking relevance; an out-of-range correction must
    // not resurrect the older in-range exclusion. Irrelevant conflicts never affect this window.
    if (!latest.some((c) => active.some((i) => c.sessionId === i.sessionId && c.start < i.end && c.end > i.start))) continue;
    if (new Set(latest.map((c) => canonical({ ...c, receivedAt: null }))).size > 1) throw new Error("conflicting_context_revision");
    contexts.push(latest[0]!);
  }
  contexts.sort((a, b) => a.exclusionId.localeCompare(b.exclusionId));
  const hasContext = (sessionId: string, at: string, reason: ContextExclusion["reason"]) =>
    contexts.some((c) => c.sessionId === sessionId && c.reason === reason && between(at, c.start, c.end));
  // Overlapping sessions cannot silently double the expected count or establish one student's presence twice.
  const inAnyOverlap = (at: string) => active.filter((i) => between(at, i.start, i.end)).length > 1;
  if (active.some((a, index) => active.slice(index + 1).some((b) => a.start < b.end && b.start < a.end))) limitations.add("overlapping_sessions");
  const relevantPlans = plans.filter((p) => active.some((i) => i.sessionId === p.sessionId && i.deviceId === p.deviceId
    && Math.max(ms(p.start), ms(i.start), ms(window.start)) < Math.min(ms(p.end), ms(i.end), ms(window.end))));
  if (new Set(relevantPlans.map((p) => p.cadenceMs)).size > 1) limitations.add("mixed_sampling_cadence");
  const expected: ExpectedEvent[] = [];
  let evaluatedSlots = 0;
  if (input.plans === null) limitations.add("schedule_unavailable");
  for (const plan of plans) {
    for (const interval of active.filter((i) => i.sessionId === plan.sessionId && i.deviceId === plan.deviceId)) {
      const start = Math.max(ms(plan.start), ms(interval.start));
      const end = Math.min(ms(plan.end), ms(interval.end), ms(window.end));
      const ordinalStart = Math.max(0, Math.ceil((start - ms(plan.anchorAt)) / plan.cadenceMs));
      for (let ordinal = ordinalStart; ms(plan.anchorAt) + ordinal * plan.cadenceMs < end; ordinal++) {
        if (++evaluatedSlots > policy.maxExpectedSlots) throw new Error("expected_slot_limit");
        const at = iso(ms(plan.anchorAt) + ordinal * plan.cadenceMs);
        if (hasContext(plan.sessionId, at, "authorized_break")) continue;
        expected.push({ key: `${plan.planId}:${ordinal}`, slotId: `${plan.slotIdPrefix}_${ordinal}`, at,
          until: iso(Math.min(end, ms(at) + plan.cadenceMs)), plan, ordinal, active: interval });
      }
    }
  }
  expected.sort((a, b) => a.at.localeCompare(b.at) || a.key.localeCompare(b.key));
  const groupedCaptures = new Map<string, StoredCapture[]>();
  // Only this window and its relevant active history can affect its judgment. An unrelated old
  // capture is not evidence that today's catalog is unresolved, nor a break in today's absence.
  const isRelevantCapture = (c: StoredCapture) => scope(c.submission)
    && (between(c.submission.capturedAt, window.start, window.end) || active.some((i) =>
    i.sessionId === c.submission.sessionId && i.deviceId === c.submission.deviceId
    && between(c.submission.capturedAt, i.start, i.end)));
  const relevantCaptureIds = new Set(visibleCaptures.filter(isRelevantCapture).map((c) => c.submission.captureId));
  // Scope/time decide whether an immutable ID matters, not which of its variants are checked.
  // An as-of-cutoff conflicting variant remains a conflict even outside this window or scope.
  for (const capture of visibleCaptures.filter((c) => relevantCaptureIds.has(c.submission.captureId))) {
    const id = capture.submission.captureId;
    groupedCaptures.set(id, [...(groupedCaptures.get(id) ?? []), capture]);
  }
  const rows: PreparedObservation[] = [];
  const eventMatches = new Map<string, number[]>();
  let duplicateCaptures = 0;
  let duplicateObservations = 0;
  for (const group of groupedCaptures.values()) {
    const sorted = [...group].sort((a, b) => a.receivedAt.localeCompare(b.receivedAt) || canonical(a).localeCompare(canonical(b)));
    // Retain the relevant current row for diagnostics; never choose an out-of-window conflicting
    // variant that would hide this exclusion from current counts. No variant is trusted for judgment.
    const capture = sorted.find((c) => scope(c.submission) && between(c.submission.capturedAt, window.start, window.end))
      ?? sorted.find(isRelevantCapture)!;
    const c = capture.submission;
    duplicateCaptures += sorted.length - 1;
    const inWindow = between(c.capturedAt, window.start, window.end);
    const exclusions: string[] = [];
    if (new Set(sorted.map((x) => canonical({ ...x, receivedAt: null }))).size > 1) {
      exclusions.push("conflicting_capture"); limitations.add("conflicting_capture");
    }
    if (capture.associationStatus !== "matched") exclusions.push("session_unresolved");
    if (capture.timeTrust !== "verified") exclusions.push("unverified_capture_time");
    if (c.capturePurpose !== "study_analysis" || c.analysisEligibility !== "eligible") exclusions.push("not_analysis_target");
    if (c.targetScope !== "assigned_study_place") exclusions.push("unresolved_target");
    const intervals = active.filter((i) => i.sessionId === c.sessionId && i.deviceId === c.deviceId && between(c.capturedAt, i.start, i.end));
    if (intervals.length !== 1 || inAnyOverlap(c.capturedAt)) exclusions.push("outside_verified_active_interval");
    if (c.sessionId !== null && hasContext(c.sessionId, c.capturedAt, "authorized_break")) exclusions.push("authorized_break");
    const targetEligible = exclusions.length === 0;
    const matchingEvents = expected.filter((e) => e.slotId === c.analysisSlotId && e.plan.sessionId === c.sessionId
      && e.plan.deviceId === c.deviceId && e.plan.captureStreamId === c.captureStreamId
      && e.plan.samplingPolicyVersion === c.samplingPolicyVersion && e.plan.analysisScheduleVersion === c.analysisScheduleVersion
      && between(c.capturedAt, e.at, e.until));
    const overlappingPlans = plans.filter((p) => p.sessionId === c.sessionId && p.deviceId === c.deviceId
      && p.captureStreamId === c.captureStreamId && between(c.capturedAt, p.start, p.end));
    const event = targetEligible && matchingEvents.length === 1 && overlappingPlans.length === 1 ? matchingEvents[0]! : null;
    if (targetEligible && event === null && inWindow) limitations.add(matchingEvents.length > 1 || overlappingPlans.length > 1
      ? "ambiguous_schedule_mapping" : "unplanned_capture");
    const obs = visibleObservations.filter((o) => o.revision.submission.captureId === c.captureId);
    duplicateObservations += obs.length - new Set(obs.map((o) => o.revision.submission.analysisRevision)).size;
    const selected = selectObservationRevision(obs, { captureId: c.captureId, dataCutoff, compatibility: "all" });
    let revision: ObservationRevision | null = null;
    let status: PreparedObservation["status"] = targetEligible ? "pending" : "excluded";
    if (selected.status === "unresolved") { exclusions.push(selected.reason); status = "excluded"; }
    if (selected.status === "selected") {
      const o = selected.record;
      revision = o.revision;
      if (!scope(o.scope) || o.scope.deviceId !== c.deviceId || o.captureReceivedAt !== capture.receivedAt) {
        exclusions.push("observation_scope_or_receipt_mismatch"); status = "excluded";
      } else if (targetEligible) {
        status = revision.compatibility !== "compatible" ? "unknown"
          : revision.submission.inferenceStatus === "failed" ? "failed"
          : revision.submission.inferenceStatus === "skipped" ? "skipped" : "eligible";
        if (revision.compatibility !== "compatible" && inWindow) limitations.add("incompatible_observation_model");
      }
    }
    const factors = revision?.compatibility === "compatible" && revision.submission.inferenceStatus === "success" ? revision.submission.factors : null;
    if (status === "eligible" && factors?.person_visible === "unknown") status = "unknown";
    if (status === "eligible" && factors?.person_visible === "no"
      && [factors.head_down, factors.phone_interaction, factors.reading_or_writing, factors.desk_resting].includes("yes")) {
      status = "inconsistent"; exclusions.push("inconsistent_observation");
    }
    const key = `capture:${c.captureId}`;
    rows.push({ key, kind: "observation", at: c.capturedAt, capture, revision,
      hasReceivedObservation: obs.length > 0, status, factors, inWindow, withinDay: between(c.capturedAt, period.start, period.end),
      operatingDayKey: between(c.capturedAt, period.start, period.end) ? period.serviceDate : `before:${period.serviceDate}`,
      targetEligible, exclusionReasons: exclusions, expectedSlotId: event?.key ?? null,
      continuityKey: event ? `${event.plan.planId}:${event.active.start}` : null,
      contiguousToPrevious: false, historyOriginKnown: event !== null && event.active.originKnown
        && event.plan.start <= event.active.start && event.ordinal === Math.ceil((ms(event.active.start) - ms(event.plan.anchorAt)) / event.plan.cadenceMs),
      samplingPolicyVersion: c.samplingPolicyVersion,
      cadenceMs: event?.plan.cadenceMs ?? null,
      authorizedPhoneStudy: c.sessionId !== null && hasContext(c.sessionId, c.capturedAt, "authorized_phone_study") });
    if (event) eventMatches.set(event.key, [...(eventMatches.get(event.key) ?? []), rows.length - 1]);
  }
  for (const event of expected) {
    const matches = eventMatches.get(event.key) ?? [];
    if (matches.length === 1) continue;
    for (const index of matches) rows[index] = { ...rows[index]!, expectedSlotId: null, continuityKey: null, historyOriginKnown: false };
    if (matches.length > 1 && between(event.at, window.start, window.end)) limitations.add("ambiguous_schedule_mapping");
    rows.push({ key: `missing:${event.key}`, kind: "missing", at: event.at, capture: null, revision: null,
      hasReceivedObservation: false, status: "missing", factors: null, inWindow: between(event.at, window.start, window.end),
      withinDay: between(event.at, period.start, period.end), operatingDayKey: between(event.at, period.start, period.end)
        ? period.serviceDate : `before:${period.serviceDate}`, targetEligible: true, exclusionReasons: ["missing_expected_capture"],
      expectedSlotId: event.key, continuityKey: `${event.plan.planId}:${event.active.start}`, contiguousToPrevious: false,
      historyOriginKnown: false, samplingPolicyVersion: event.plan.samplingPolicyVersion, cadenceMs: event.plan.cadenceMs,
      authorizedPhoneStudy: false });
  }
  rows.sort((a, b) => a.at.localeCompare(b.at) || a.key.localeCompare(b.key));
  const expectedByKey = new Map(expected.map((e) => [e.key, e]));
  let previous: PreparedObservation | undefined;
  for (let index = 0; index < rows.length; index++) {
    const row = rows[index]!;
    // General/CCTV/manual/ineligible captures stay in raw counts, not the analysis timeline.
    if (row.kind === "observation" && row.exclusionReasons.includes("not_analysis_target")) continue;
    if (!previous) { previous = row; continue; }
    const currentEvent = row.expectedSlotId ? expectedByKey.get(row.expectedSlotId) : undefined;
    const previousEvent = previous.expectedSlotId ? expectedByKey.get(previous.expectedSlotId) : undefined;
    rows[index] = { ...row, contiguousToPrevious: row.continuityKey !== null && row.continuityKey === previous.continuityKey
      && currentEvent !== undefined && previousEvent !== undefined && currentEvent.ordinal === previousEvent.ordinal + 1
      && row.at > previous.at };
    previous = rows[index];
  }
  const expectedInWindow = expected.filter((e) => between(e.at, window.start, window.end));
  // Gaps in the supplied plan must not create a high coverage value for just its scheduled fraction.
  const planCovers = (interval: ActiveInterval) => {
    const start = interval.start > window.start ? interval.start : window.start;
    const end = interval.end < window.end ? interval.end : window.end;
    if (start >= end) return true;
    const spans = plans.filter((p) => p.sessionId === interval.sessionId && p.deviceId === interval.deviceId)
      .map((p) => ({ start: p.start, end: p.end })).sort((a, b) => a.start.localeCompare(b.start));
    let through = start;
    for (const span of spans) { if (span.start > through) break; if (span.end > through) through = span.end; }
    return through >= end;
  };
  const scheduleComplete = input.plans !== null && active.every(planCovers) && !limitations.has("overlapping_sessions");
  if (!scheduleComplete) limitations.add("schedule_unavailable");
  // Observations without a capture have no trusted capture time or operating-day attribution.
  // Their pending intake state stays in WI-01; expected missing rows already expose this window's gaps.
  const sessionState = sessionUnresolved ? "unresolved" : endUnknown ? "end_unknown" : anySessionInWindow ? "observed"
    : input.sessions.completeFrom !== null && input.sessions.completeFrom <= window.start ? "not_started" : "unresolved";
  if (sessionState === "unresolved") limitations.add("session_unresolved");
  const samplingPolicyVersions = [...new Set([
    ...rows.filter((r) => r.inWindow && r.targetEligible).flatMap((r) => r.samplingPolicyVersion ? [r.samplingPolicyVersion] : []),
    ...expectedInWindow.map((e) => e.plan.samplingPolicyVersion),
  ])].sort();
  const expectedCapturedObservations = expectedInWindow.filter((e) => eventMatches.get(e.key)?.length === 1).length;
  const expectedObservations = scheduleComplete && sessionState !== "unresolved" && sessionState !== "end_unknown" ? expectedInWindow.length : null;
  const orderedLimitations = [...limitations].sort();
  return { studentId, period, window, dataCutoff, policy, rows, sessionState, limitations: orderedLimitations,
    expectedObservations, expectedCapturedObservations, expectedSlotIdsInWindow: expectedInWindow.map((e) => e.key),
    samplingPolicyVersions, duplicateCaptures, duplicateObservations,
    inputManifestHash: manifestHash({ studentId, period, window, policy, rows, sessionState, limitations: orderedLimitations,
      expectedObservations, expectedCapturedObservations, sessionManifest,
      contexts: contexts.filter((c) => active.some((i) => i.sessionId === c.sessionId && c.start < i.end && c.end > i.start)) }) };
}
