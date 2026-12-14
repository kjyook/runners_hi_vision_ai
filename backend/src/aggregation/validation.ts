import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  validateObservationRevision, validateRecordedSessionEvent, validateStoredCapture, validateStudyPeriod,
} from "@runners-high/contracts";
import type { AggregationInput, AggregationPolicy } from "./types.js";

const id = isServiceId;
const version = (v: unknown): v is string => typeof v === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(v);
const instant = isServiceInstant;
const record = isServiceRecord;
const count = (v: unknown): v is number => typeof v === "number" && Number.isSafeInteger(v) && v >= 0;
const positive = (v: unknown): v is number => count(v) && v > 0;
const ratio = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v) && v >= 0 && v <= 1;
const keys = hasServiceKeys;
const reasons = ["absence_observed", "phone_interaction_observed", "desk_resting_observed"] as const;

export function isAggregationPolicy(p: unknown): p is AggregationPolicy {
  if (!record(p) || !keys(p, ["version", "scope", "mode", "modelQuality", "qualityEvidenceRef", "periodMinutes",
    "maxExpectedSlots", "quality", "focus", "attention"]) || !version(p.version)
    || !["day", "window"].includes(p.scope as string) || !["research", "validated"].includes(p.mode as string)
    || !["unverified", "research_validated", "field_validated"].includes(p.modelQuality as string)
    || !(p.qualityEvidenceRef === null || id(p.qualityEvidenceRef))
    || !positive(p.periodMinutes) || !positive(p.maxExpectedSlots)) return false;
  const q = p.quality;
  if (!record(q) || !keys(q, ["minPresenceObservations", "minReceivedCoverage", "minPresenceCoverage", "minDistinctPeriods"])
    || !positive(q.minPresenceObservations) || !ratio(q.minReceivedCoverage) || !ratio(q.minPresenceCoverage)
    || !positive(q.minDistinctPeriods)) return false;
  if (p.focus !== null) {
    const f = p.focus;
    if (!record(f) || !keys(f, ["version", "scoreDefinitionVersion", "absencePolicyVersion", "calibrationVersion",
      "labelSchemaVersion", "compatibleModelKeys", "minScoredObservations", "minScoreCoverage", "graceMs",
      "minReturnObservations", "minReturnSpanMs"])
      || ![f.version, f.scoreDefinitionVersion, f.absencePolicyVersion, f.calibrationVersion, f.labelSchemaVersion].every(version)
      || !Array.isArray(f.compatibleModelKeys) || f.compatibleModelKeys.length === 0
      || !f.compatibleModelKeys.every((key) => {
        if (typeof key !== "string") return false;
        try {
          const tuple: unknown = JSON.parse(key);
          return Array.isArray(tuple) && tuple.length === 4 && version(tuple[0]) && version(tuple[2])
            && [tuple[1], tuple[3]].every((x) => typeof x === "string" && /^[a-f0-9]{64}$/.test(x))
            && JSON.stringify(tuple) === key;
        } catch { return false; }
      }) || new Set(f.compatibleModelKeys).size !== f.compatibleModelKeys.length
      || !positive(f.minScoredObservations) || !ratio(f.minScoreCoverage) || f.graceMs !== 900000
      || !positive(f.minReturnObservations) || f.minReturnObservations < 2 || !count(f.minReturnSpanMs)) return false;
  }
  if (p.attention !== null) {
    const a = p.attention;
    if (!record(a) || !keys(a, ["version", "rules", "stableMinJointObservations", "stableMinJointRatio", "stableMinPresenceRatio"])
      || !version(a.version) || !positive(a.stableMinJointObservations) || !ratio(a.stableMinJointRatio)
      || !ratio(a.stableMinPresenceRatio) || !record(a.rules) || !keys(a.rules, reasons)) return false;
    for (const reason of reasons) {
      const r = a.rules[reason];
      if (!record(r) || !keys(r, ["minObservations", "minSpanMs", "prolongedSpanMs", "minEpisodesForRepeat", "minPeriodsForRepeat"])
        || !positive(r.minObservations) || r.minObservations < 2 || !count(r.minSpanMs)
        || !count(r.prolongedSpanMs) || r.prolongedSpanMs < r.minSpanMs
        || !positive(r.minEpisodesForRepeat) || r.minEpisodesForRepeat < 2
        || !positive(r.minPeriodsForRepeat) || r.minPeriodsForRepeat < 2
        || reason === "absence_observed" && r.minSpanMs < 900000) return false;
    }
  }
  return true;
}

/** Receipt cutoff is applied before validating/merging later record contents. */
export function validateAggregationInput(value: unknown):
  { ok: true; value: AggregationInput } | { ok: false; issues: readonly string[] } {
  const bad = (path: string) => ({ ok: false as const, issues: [path] });
  if (!record(value) || !keys(value, ["period", "window", "dataCutoff", "rosterPages", "sessions", "plans", "captures", "observations", "context", "policy"]))
    return bad("aggregation_input");
  if (!validateStudyPeriod(value.period).ok || !instant(value.dataCutoff) || !record(value.period)) return bad("period_or_cutoff");
  const window = value.window;
  if (!record(window) || !keys(window, ["start", "end"]) || !instant(window.start) || !instant(window.end)
    || window.start >= window.end || window.start < (value.period.start as string)
    || window.end > (value.period.end as string) || window.end > value.dataCutoff) return bad("window");
  if (!isAggregationPolicy(value.policy)) return bad("policy");
  if (value.policy.scope === "day" && (window.start !== value.period.start || window.end !== value.period.end)) return bad("day_window");
  if (!Array.isArray(value.rosterPages) || !Array.isArray(value.captures) || !Array.isArray(value.observations)
    || !Array.isArray(value.context) || !(value.plans === null || Array.isArray(value.plans))) return bad("collections");
  const s = value.sessions;
  if (!record(s) || !keys(s, ["status", "receivedAt", "completeFrom", "events", "activeConfirmations"])
    || !["available", "unavailable"].includes(s.status as string) || !instant(s.receivedAt)
    || !(s.completeFrom === null || instant(s.completeFrom) && s.completeFrom <= s.receivedAt)
    || !Array.isArray(s.events) || !Array.isArray(s.activeConfirmations)) return bad("sessions");
  const cutoff = value.dataCutoff;
  const filterReceived = (items: readonly unknown[], path: string, nested = false): unknown[] => items.filter((item) => {
    const receipt = record(item) && nested ? item.revision : item;
    if (!record(receipt) || !instant(receipt.receivedAt)) throw new Error(path);
    return receipt.receivedAt <= cutoff;
  });
  try {
    const captures = filterReceived(value.captures, "capture_receipt");
    if (!captures.every((x) => validateStoredCapture(x).ok)) return bad("capture");
    const observations = filterReceived(value.observations, "observation_receipt", true);
    if (!observations.every((x) => record(x) && keys(x, ["scope", "revision", "captureLink", "captureReceivedAt"])
      && record(x.scope) && keys(x.scope, ["facilityId", "studentId", "deviceId"])
      && Object.values(x.scope).every(id) && validateObservationRevision(x.revision).ok
      && ["linked", "pending_capture", "scope_conflict"].includes(x.captureLink as string)
      && (x.captureLink === "linked" ? instant(x.captureReceivedAt) : x.captureReceivedAt === null))) return bad("observation");
    const events = s.receivedAt <= cutoff ? filterReceived(s.events, "session_receipt") : [];
    if (!events.every((x) => validateRecordedSessionEvent(x).ok)) return bad("session_event");
    const confirmations = s.receivedAt <= cutoff ? filterReceived(s.activeConfirmations, "confirmation_receipt") : [];
    if (!confirmations.every((x) => record(x) && keys(x, ["sessionId", "through", "receivedAt"])
      && id(x.sessionId) && instant(x.through) && instant(x.receivedAt) && x.through <= x.receivedAt)) return bad("confirmation");
    const plans = value.plans === null ? null : filterReceived(value.plans, "plan_receipt");
    if (plans && !plans.every((p) => record(p) && keys(p, ["planId", "facilityId", "studentId", "deviceId", "sessionId",
      "captureStreamId", "samplingPolicyVersion", "analysisScheduleVersion", "receivedAt", "start", "end", "anchorAt", "cadenceMs", "slotIdPrefix"])
      && [p.planId, p.facilityId, p.studentId, p.deviceId, p.sessionId, p.captureStreamId, p.slotIdPrefix].every(id)
      && [p.samplingPolicyVersion, p.analysisScheduleVersion].every(version)
      && instant(p.start) && instant(p.end) && instant(p.anchorAt) && p.start < p.end
      && p.anchorAt <= p.start && positive(p.cadenceMs))) return bad("plan");
    const context = filterReceived(value.context, "context_receipt");
    if (!context.every((c) => record(c) && keys(c, ["exclusionId", "facilityId", "studentId", "sessionId", "start", "end", "receivedAt", "reason", "revision"])
      && [c.exclusionId, c.facilityId, c.studentId, c.sessionId].every(id) && instant(c.start) && instant(c.end)
      && c.start < c.end && positive(c.revision) && ["authorized_break", "authorized_phone_study"].includes(c.reason as string))) return bad("context");
    // The internal typed read model is not a public request or an authorization decision.
    return { ok: true, value: { ...value, captures, observations, plans, context,
      sessions: { ...s, status: s.receivedAt <= cutoff ? s.status : "unavailable", events, activeConfirmations: confirmations },
    } as unknown as AggregationInput };
  } catch (error) { return bad(error instanceof Error ? error.message : "invalid_receipt"); }
}
