import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord,
  type ServiceValidation,
} from "./identity.js";
import {
  isModelProvenance, isObservationHash, studyFactorKeys,
  type FiveFactorObservation, type ModelProvenance,
} from "./observation.js";
import { observationRatio, validateStudyPeriod, type ManagementReason, type ObservationRatio, type StudyPeriod } from "./study-read-models.js";

/** Protocol bounds, not operating behavior/quality thresholds. */
export const STUDY_INTERVAL_MS = 900_000;
export const STUDY_INTERVAL_LIMITS = Object.freeze({
  maxRuns: 2_048, maxSamples: 2_048, maxCandidates: 3,
  maxBatchBytes: 524_288, maxMergeIntervals: 1_024, maxMergeSamples: 200_000, maxExclusionReasons: 32,
});
export const STUDY_INTERVAL_POST_PATH = "/api/study-intervals";
export const STUDY_INTERVAL_REASONS = [
  "absence_observed", "phone_interaction_observed", "desk_resting_observed",
] as const;
export type IntervalRowStatus = "eligible" | "unknown" | "inconsistent" | "failed"
  | "skipped" | "pending" | "excluded" | "missing";
export type IntervalSessionState = "observed" | "not_started" | "end_unknown" | "unresolved";
export interface StudyIntervalScope {
  readonly facilityId: string; readonly studentId: string; readonly deviceId: string;
  readonly sessionId: string; readonly captureStreamId: string;
  readonly planId: string; readonly policyReceiptId: string;
}
export interface StudyIntervalPolicy {
  readonly aggregationVersion: string; readonly samplingPolicyVersion: string;
  readonly analysisScheduleVersion: string; readonly cadenceMs: number;
  readonly qualityPeriodMinutes: number; readonly model: ModelProvenance | null;
}
export interface StudyIntervalCoverage {
  /** Scheduled-slot denominator. It can differ from the count of actual-time captures. */
  readonly expectedObservations: number | null;
  /** Optional plan-local first scheduled ordinal, including when this actual-time part has no captures. */
  readonly expectedFirstSlotOrdinal?: number;
  readonly expectedCapturedObservations: number;
  readonly coveredPresenceObservations: number;
}
export interface StudyIntervalClock {
  /** A claimed profile reference, verified by the server; never a client trust verdict. */
  readonly clockSyncId: string | null; readonly clockUncertaintyMs: number | null;
}
/** Normalized local calculation input; not an HTTP DTO or an authority claim. */
export interface StudyIntervalSample {
  readonly at: string;
  /** Actual analysis schedule ordinal, NOT captureSequence. Null only for explicitly excluded nonanalysis captures. */
  readonly slotOrdinal: number | null;
  readonly status: IntervalRowStatus;
  readonly factors: FiveFactorObservation | null;
  readonly captured: boolean; readonly received: boolean;
  readonly targetEligible: boolean; readonly compatible: boolean;
  readonly authorizedPhoneStudy: boolean;
  readonly contiguousToPrevious: boolean;
  readonly historyOriginKnown: boolean;
  readonly exclusionReasons: readonly string[];
}
/** Exact arithmetic time progression. Jitter or missing slots split runs, never interpolate them. */
export interface StudyIntervalRun {
  readonly firstAt: string; readonly stepMs: number;
  /** Null only for excluded not_analysis_target rows; these do not occupy analysis slots. */
  readonly firstSlotOrdinal: number | null; readonly count: number;
  readonly status: IntervalRowStatus;
  /** Base-3 five-factor joint state; yes=0, no=1, unknown=2, in studyFactorKeys order. */
  readonly code: number | null;
  readonly captured: boolean; readonly received: boolean;
  readonly targetEligible: boolean; readonly compatible: boolean;
  readonly authorizedPhoneStudy: boolean;
  readonly contiguousToPrevious: boolean; readonly historyOriginKnown: boolean;
  readonly exclusionReasons: readonly string[];
}
export interface StudyIntervalCandidate {
  readonly evidenceId: string; readonly captureId: string; readonly contentHash: string;
  readonly mimeType: "image/jpeg"; readonly byteSize: number; readonly capturedAt: string;
  readonly reason: ManagementReason;
  /** Stable logical episode/source key; not an authorization token. */
  readonly episodeKey: string;
}
export interface StudyIntervalCounts {
  readonly capturesReceived: number; readonly observationsReceived: number;
  readonly targetCaptures: number; readonly presenceKnown: number;
  readonly seated: number; readonly absent: number; readonly unknownPresence: number;
  readonly failed: number; readonly skipped: number; readonly pending: number;
  readonly missingExpected: number; readonly excluded: number; readonly inconsistent: number;
}
export interface StudyIntervalSummary {
  readonly counts: StudyIntervalCounts;
  readonly metrics: Readonly<Record<keyof FiveFactorObservation, ObservationRatio>>;
  readonly captureCoverage: ObservationRatio | null;
  readonly presenceCoverage: ObservationRatio | null;
  readonly absenceRatio: ObservationRatio;
  readonly jointStudyObservation: ObservationRatio;
  readonly headWithReading: ObservationRatio;
  readonly headWithResting: ObservationRatio;
  readonly factorUnknownCounts: Readonly<Record<keyof FiveFactorObservation, number>>;
  readonly exclusionCounts: Readonly<Record<string, number>>;
  readonly periodMetrics: readonly {
    readonly periodKey: string;
    readonly metrics: Readonly<Record<keyof FiveFactorObservation, ObservationRatio>>;
    readonly presenceKnown: number; readonly positiveStudyObservations: number;
  }[];
}
export interface StudyIntervalRenewal {
  readonly previousCaptureStreamId: string;
  readonly previousPlanId: string;
  readonly previousPlanStoppedAt: string;
}
export interface StudyIntervalHeader {
  readonly schemaVersion: 1; readonly mode: "interval-v1";
  readonly batchId: string; readonly intervalId: string; readonly revision: number;
  readonly previousRevisionHash: string | null;
  readonly scope: StudyIntervalScope; readonly period: StudyPeriod;
  readonly window: { readonly start: string; readonly end: string };
  readonly policy: StudyIntervalPolicy; readonly clock: StudyIntervalClock;
  readonly coverage: StudyIntervalCoverage; readonly sessionState: IntervalSessionState;
  readonly candidates: readonly StudyIntervalCandidate[];
  readonly renewal?: StudyIntervalRenewal;
  readonly limitations: readonly string[];
}
export interface StudyIntervalBatch extends StudyIntervalHeader {
  readonly runs: readonly StudyIntervalRun[];
  readonly summary: StudyIntervalSummary;
}
export interface StudyIntervalReceipt {
  readonly schemaVersion: 1; readonly batchId: string; readonly intervalId: string;
  readonly revision: number; readonly contentHash: string; readonly receivedAt: string;
}
export type StudyIntervalResult =
  | { readonly status: "accepted" | "duplicate"; readonly receipt: StudyIntervalReceipt }
  | { readonly status: "conflict"; readonly reason: "identity_conflict" | "content_conflict" | "revision_conflict" | "overlapping_interval" | "input_mode_conflict" }
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" | "device_denied" | "unverified_time" | "unsupported_policy" | "outside_session" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" | "capacity_exceeded" };

const statusNames: readonly string[] = ["eligible", "unknown", "inconsistent", "failed", "skipped", "pending", "excluded", "missing"];
const sessionNames: readonly string[] = ["observed", "not_started", "end_unknown", "unresolved"];
const headerKeys = ["schemaVersion", "mode", "batchId", "intervalId", "revision", "previousRevisionHash",
  "scope", "period", "window", "policy", "clock", "coverage", "sessionState", "candidates", "limitations"];
const runKeys = ["firstAt", "stepMs", "firstSlotOrdinal", "count", "status", "code", "captured", "received",
  "targetEligible", "compatible", "authorizedPhoneStudy", "contiguousToPrevious", "historyOriginKnown", "exclusionReasons"];
const booleanKeys = ["captured", "received", "targetEligible", "compatible", "authorizedPhoneStudy", "contiguousToPrevious", "historyOriginKnown"];
const version = (v: unknown): v is string => typeof v === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(v);
const integer = (v: unknown, min = 0, max = Number.MAX_SAFE_INTEGER): v is number =>
  typeof v === "number" && Number.isSafeInteger(v) && v >= min && v <= max;
const exact = (v: unknown, keys: readonly string[]): v is Record<string, unknown> =>
  isServiceRecord(v) && hasServiceKeys(v, keys);
const bool = (v: unknown): v is boolean => typeof v === "boolean";
const bad = <T>(path: string): ServiceValidation<T> => ({ ok: false, issues: [{ code: "invalid_shape", path }] });
const requireValue = (ok: boolean): void => { if (!ok) throw new Error("invalid_study_interval"); };
const atMs = (v: string) => Date.parse(v);
const instant = (ms: number) => new Date(ms).toISOString();
const sum = (values: readonly number[]) => values.reduce((a, b) => a + b, 0);
function utf8Bytes(value: string): number {
  let length = 0;
  for (const character of value) {
    const point = character.codePointAt(0)!;
    length += point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
  }
  return length;
}
const keys = studyFactorKeys;
const known = (v: string) => v === "yes" || v === "no";

/** Reject getters, sparse arrays, prototypes, cycles/depth and oversized data before accessing fields. */
function snapshot(input: unknown, depth = 0, budget = { nodes: 0 }): unknown {
  if (++budget.nodes > 160_000 || depth > 12) throw new Error("invalid_study_interval");
  if (input === null || typeof input === "boolean") return input;
  if (typeof input === "number" && Number.isFinite(input)) return input;
  if (typeof input === "string" && input.length <= 2_048) {
    for (let i = 0; i < input.length; i++) {
      const code = input.charCodeAt(i);
      if (code >= 0xd800 && code <= 0xdbff) {
        const low = input.charCodeAt(++i);
        if (!(low >= 0xdc00 && low <= 0xdfff)) throw new Error("invalid_study_interval");
      } else if (code >= 0xdc00 && code <= 0xdfff) throw new Error("invalid_study_interval");
    }
    return input;
  }
  if (typeof input !== "object" || input === null) throw new Error("invalid_study_interval");
  const proto = Object.getPrototypeOf(input);
  if (Array.isArray(input)) {
    if (proto !== Array.prototype || input.length > STUDY_INTERVAL_LIMITS.maxRuns) throw new Error("invalid_study_interval");
    const names = Reflect.ownKeys(input);
    if (names.length !== input.length + 1 || !names.includes("length")) throw new Error("invalid_study_interval");
    const result: unknown[] = [];
    for (let i = 0; i < input.length; i++) {
      const d = Object.getOwnPropertyDescriptor(input, String(i));
      if (!d || !d.enumerable || !("value" in d)) throw new Error("invalid_study_interval");
      result.push(snapshot(d.value, depth + 1, budget));
    }
    return Object.freeze(result);
  }
  if (proto !== Object.prototype && proto !== null) throw new Error("invalid_study_interval");
  const names = Reflect.ownKeys(input);
  if (names.length > 64) throw new Error("invalid_study_interval");
  const out: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
  for (const name of names) {
    const d = Object.getOwnPropertyDescriptor(input, name);
    if (typeof name !== "string" || !d?.enumerable || !("value" in d)) throw new Error("invalid_study_interval");
    out[name] = snapshot(d.value, depth + 1, budget);
  }
  return Object.freeze({ ...out });
}
/** Canonical UTF-16 key order; the server hashes these UTF-8 bytes, not arbitrary request whitespace. */
export function canonicalStudyInterval(value: unknown): string {
  if (Array.isArray(value)) return "[" + value.map(canonicalStudyInterval).join(",") + "]";
  if (isServiceRecord(value)) return "{" + Object.keys(value).sort().map(k => JSON.stringify(k) + ":" + canonicalStudyInterval(value[k])).join(",") + "}";
  return JSON.stringify(value);
}
export function encodeStudyFactorState(factors: FiveFactorObservation): number {
  let code = 0, multiplier = 1;
  for (const key of keys) {
    const value = factors[key];
    if (value !== "yes" && value !== "no" && value !== "unknown") throw new Error("invalid_study_interval");
    code += (value === "yes" ? 0 : value === "no" ? 1 : 2) * multiplier;
    multiplier *= 3;
  }
  return code;
}
/** After validating factor values, producers normalize this combination to status=inconsistent. */
export function hasInconsistentStudyFactors(factors: FiveFactorObservation): boolean {
  return factors.person_visible === "no" && keys.some(key => key !== "person_visible" && factors[key] === "yes");
}
export function decodeStudyFactorState(code: number): FiveFactorObservation {
  requireValue(integer(code, 0, 242));
  const out = {} as Record<keyof FiveFactorObservation, "yes" | "no" | "unknown">;
  for (const key of keys) {
    const digit = code % 3;
    out[key] = digit === 0 ? "yes" : digit === 1 ? "no" : "unknown";
    code = Math.floor(code / 3);
  }
  return out;
}
export function studyIntervalRunLastAt(run: StudyIntervalRun): string {
  return instant(atMs(run.firstAt) + run.stepMs * (run.count - 1));
}
function periodOrdinal(header: Pick<StudyIntervalHeader, "period" | "policy">, at: string): number {
  return Math.floor((atMs(at) - atMs(header.period.start)) / (header.policy.qualityPeriodMinutes * 60_000));
}
function validRun(v: unknown, header: StudyIntervalHeader): v is StudyIntervalRun {
  if (!exact(v, runKeys) || !isServiceInstant(v.firstAt)
    || !integer(v.stepMs, 0, STUDY_INTERVAL_MS) || !(v.firstSlotOrdinal === null || integer(v.firstSlotOrdinal))
    || !integer(v.count, 1, STUDY_INTERVAL_LIMITS.maxSamples)
    || v.count > 1 && v.stepMs === 0 || v.count === 1 && v.stepMs !== 0
    || v.firstSlotOrdinal !== null && !integer(v.firstSlotOrdinal + v.count - 1)
    || !statusNames.includes(v.status as string) || !booleanKeys.every(k => bool(v[k]))
    || !(v.code === null || integer(v.code, 0, 242))
    || !Array.isArray(v.exclusionReasons) || v.exclusionReasons.length > STUDY_INTERVAL_LIMITS.maxExclusionReasons
    || !v.exclusionReasons.every(version) || new Set(v.exclusionReasons).size !== v.exclusionReasons.length
    || [...v.exclusionReasons].sort().some((value, i) => value !== (v.exclusionReasons as unknown[])[i])) return false;
  const run = v as unknown as StudyIntervalRun, last = studyIntervalRunLastAt(run);
  const nonanalysis = run.captured && run.exclusionReasons.includes("not_analysis_target");
  if (nonanalysis ? run.firstSlotOrdinal !== null || run.targetEligible || run.status !== "excluded"
    || run.contiguousToPrevious || run.historyOriginKnown : run.firstSlotOrdinal === null) return false;
  if (run.firstAt < header.window.start || last >= header.window.end
    || periodOrdinal(header, run.firstAt) !== periodOrdinal(header, last)) return false;
  if (header.policy.model === null && (run.code !== null || run.compatible)) return false;
  // Match preparation.ts: an empty seat cannot simultaneously exhibit a positive behavior.
  if (run.status === "eligible" && run.code !== null) {
    const factors = decodeStudyFactorState(run.code);
    if (hasInconsistentStudyFactors(factors)) return false;
  }
  if (run.received && !run.captured || run.status === "missing" && (run.captured || run.received || run.code !== null)
    || run.status !== "missing" && !run.captured
    || run.status === "eligible" && (!run.received || !run.compatible || !run.targetEligible || run.code === null)
    || !run.received && run.code !== null
    || run.historyOriginKnown && (!run.targetEligible || !run.captured || run.contiguousToPrevious)) return false;
  return true;
}
export function isStudyIntervalRenewal(value: unknown): value is StudyIntervalRenewal {
  return exact(value, ["previousCaptureStreamId", "previousPlanId", "previousPlanStoppedAt"])
    && isServiceId(value.previousCaptureStreamId) && isServiceId(value.previousPlanId)
    && isServiceInstant(value.previousPlanStoppedAt);
}
function exactHeader(value: unknown, extraKeys: readonly string[] = []): value is Record<string, unknown> {
  const keys = [...headerKeys, ...extraKeys];
  return exact(value, keys) || exact(value, [...keys, "renewal"]);
}
function validHeader(v: unknown): v is StudyIntervalHeader {
  if (!isServiceRecord(v) || !headerKeys.every(k => Object.hasOwn(v, k))
    || v.schemaVersion !== 1 || v.mode !== "interval-v1"
    || !isServiceId(v.batchId) || !isServiceId(v.intervalId)
    || !integer(v.revision, 1) || (v.revision === 1 ? v.previousRevisionHash !== null : !isObservationHash(v.previousRevisionHash))
    || !exact(v.scope, ["facilityId", "studentId", "deviceId", "sessionId", "captureStreamId", "planId", "policyReceiptId"])
    || !Object.values(v.scope).every(isServiceId)
    || !validateStudyPeriod(v.period).ok
    || !exact(v.window, ["start", "end"]) || !isServiceInstant(v.window.start) || !isServiceInstant(v.window.end)
    || v.window.start >= v.window.end
    || !exact(v.policy, ["aggregationVersion", "samplingPolicyVersion", "analysisScheduleVersion", "cadenceMs", "qualityPeriodMinutes", "model"])
    || !["aggregationVersion", "samplingPolicyVersion", "analysisScheduleVersion"].every(k => version((v.policy as Record<string, unknown>)[k]))
    || !integer(v.policy.cadenceMs, 1, STUDY_INTERVAL_MS) || !integer(v.policy.qualityPeriodMinutes, 1, 1_440)
    || !(v.policy.model === null || isModelProvenance(v.policy.model))
    || !exact(v.clock, ["clockSyncId", "clockUncertaintyMs"])
    || (v.clock.clockSyncId === null ? v.clock.clockUncertaintyMs !== null
      : !isServiceId(v.clock.clockSyncId) || typeof v.clock.clockUncertaintyMs !== "number"
        || !Number.isFinite(v.clock.clockUncertaintyMs) || v.clock.clockUncertaintyMs < 0 || v.clock.clockUncertaintyMs > STUDY_INTERVAL_MS)
    || !(exact(v.coverage, ["expectedObservations", "expectedCapturedObservations", "coveredPresenceObservations"])
      || exact(v.coverage, ["expectedObservations", "expectedCapturedObservations", "coveredPresenceObservations", "expectedFirstSlotOrdinal"]))
    || !(v.coverage.expectedObservations === null || integer(v.coverage.expectedObservations, 0, STUDY_INTERVAL_LIMITS.maxSamples))
    || !integer(v.coverage.expectedCapturedObservations, 0, STUDY_INTERVAL_LIMITS.maxSamples)
    || !integer(v.coverage.coveredPresenceObservations, 0, STUDY_INTERVAL_LIMITS.maxSamples)
    || v.coverage.coveredPresenceObservations > v.coverage.expectedCapturedObservations
    || v.coverage.expectedObservations !== null && v.coverage.expectedCapturedObservations > v.coverage.expectedObservations
    || "expectedFirstSlotOrdinal" in v.coverage && (v.coverage.expectedObservations === null
      || !integer(v.coverage.expectedFirstSlotOrdinal)
      || !integer(v.coverage.expectedFirstSlotOrdinal + Math.max(0, (v.coverage.expectedObservations as number) - 1)))
    || !sessionNames.includes(v.sessionState as string)
    || !Array.isArray(v.limitations) || v.limitations.length > 32 || !v.limitations.every(version)
    || new Set(v.limitations).size !== v.limitations.length
    || [...v.limitations].sort().some((value, i) => value !== (v.limitations as unknown[])[i])
    || !Array.isArray(v.candidates) || v.candidates.length > STUDY_INTERVAL_LIMITS.maxCandidates) return false;
  const h = v as unknown as StudyIntervalHeader;
  if (Object.hasOwn(v, "renewal") && (!isStudyIntervalRenewal(h.renewal)
    || h.renewal.previousCaptureStreamId === h.scope.captureStreamId || h.renewal.previousPlanId === h.scope.planId
    || h.renewal.previousPlanStoppedAt > h.window.start || h.coverage.expectedFirstSlotOrdinal !== 0
    || !h.coverage.expectedObservations)) return false;
  if (h.scope.facilityId !== h.period.facilityId || h.window.start < h.period.start || h.window.end > h.period.end
    || atMs(h.period.end) - atMs(h.period.start) > 172_800_000) return false;
  const bucket = Math.floor((atMs(h.window.start) - atMs(h.period.start)) / STUDY_INTERVAL_MS);
  if (atMs(h.window.end) > atMs(h.period.start) + (bucket + 1) * STUDY_INTERVAL_MS) return false;
  const seen = new Set<string>();
  for (const candidate of h.candidates) {
    if (!exact(candidate, ["evidenceId", "captureId", "contentHash", "mimeType", "byteSize", "capturedAt", "reason", "episodeKey"])
      || !isServiceId(candidate.evidenceId) || !isServiceId(candidate.captureId) || !isObservationHash(candidate.contentHash)
      || candidate.mimeType !== "image/jpeg" || !integer(candidate.byteSize, 1, 16_777_216)
      || !isServiceInstant(candidate.capturedAt) || candidate.capturedAt < h.window.start || candidate.capturedAt >= h.window.end
      || !STUDY_INTERVAL_REASONS.includes(candidate.reason)
      || typeof candidate.episodeKey !== "string" || candidate.episodeKey.length < 1 || candidate.episodeKey.length > 1_024
      || [...candidate.episodeKey].some(character => character.charCodeAt(0) < 32 || character.charCodeAt(0) === 127)) return false;
    const key = candidate.captureId + ":" + candidate.contentHash;
    if (seen.has(key)) return false;
    seen.add(key);
  }
  return true;
}
type Metrics = StudyIntervalSummary["metrics"];
type MutableCounts = { -readonly [K in keyof StudyIntervalCounts]: number };
function emptyCounts(): MutableCounts {
  return { capturesReceived: 0, observationsReceived: 0, targetCaptures: 0, presenceKnown: 0, seated: 0, absent: 0,
    unknownPresence: 0, failed: 0, skipped: 0, pending: 0, missingExpected: 0, excluded: 0, inconsistent: 0 };
}
const valid = (r: StudyIntervalRun) => r.captured && r.received && r.targetEligible && r.compatible && r.status === "eligible" && r.code !== null;
function metricRuns(runs: readonly StudyIntervalRun[]): Metrics {
  const numerators = Object.fromEntries(keys.map(k => [k, 0])) as Record<keyof FiveFactorObservation, number>;
  const denominators = { ...numerators };
  for (const run of runs) {
    if (!valid(run)) continue;
    const factors = decodeStudyFactorState(run.code!);
    if (!known(factors.person_visible)) continue;
    denominators.person_visible += run.count;
    if (factors.person_visible !== "yes") continue;
    numerators.person_visible += run.count;
    for (const key of keys) {
      if (key === "person_visible" || !known(factors[key])) continue;
      denominators[key] += run.count;
      if (factors[key] === "yes") numerators[key] += run.count;
    }
  }
  return Object.fromEntries(keys.map(k => [k, observationRatio(numerators[k], denominators[k])])) as unknown as Metrics;
}
function joint(runs: readonly StudyIntervalRun[], readable: readonly (keyof FiveFactorObservation)[],
  positive: (factors: FiveFactorObservation) => boolean, excludePhoneStudy = false): ObservationRatio {
  let numerator = 0, denominator = 0;
  for (const run of runs) {
    if (!valid(run) || excludePhoneStudy && run.authorizedPhoneStudy) continue;
    const factors = decodeStudyFactorState(run.code!);
    if (factors.person_visible !== "yes" || !readable.every(key => known(factors[key]))) continue;
    denominator += run.count;
    if (positive(factors)) numerator += run.count;
  }
  return observationRatio(numerator, denominator);
}
const studyPositive = (f: FiveFactorObservation) => f.reading_or_writing === "yes"
  && f.phone_interaction === "no" && f.desk_resting === "no";
function positiveCount(runs: readonly StudyIntervalRun[]): number {
  return sum(runs.filter(r => valid(r) && !r.authorizedPhoneStudy && decodeStudyFactorState(r.code!).person_visible === "yes"
    && studyPositive(decodeStudyFactorState(r.code!))).map(r => r.count));
}
/** No ML invocation. All numerator/denominator arithmetic is shared with the browser. */
export function summarizeStudyIntervalRuns(header: Pick<StudyIntervalHeader, "period" | "policy" | "coverage">,
  runs: readonly StudyIntervalRun[]): StudyIntervalSummary {
  const counts = emptyCounts();
  const unknown = Object.fromEntries(keys.map(k => [k, 0])) as Record<keyof FiveFactorObservation, number>;
  const exclusions: Record<string, number> = Object.create(null) as Record<string, number>;
  const periods = new Map<number, StudyIntervalRun[]>();
  for (const r of runs) {
    const n = r.count, f = r.code === null ? null : decodeStudyFactorState(r.code);
    if (r.captured) {
      counts.capturesReceived += n;
      if (r.received) counts.observationsReceived += n;
      if (r.targetEligible) counts.targetCaptures += n;
      if (["failed", "skipped", "pending", "excluded", "inconsistent"].includes(r.status))
        counts[r.status as "failed" | "skipped" | "pending" | "excluded" | "inconsistent"] += n;
      if (r.targetEligible && (r.status === "eligible" || r.status === "unknown") && f?.person_visible === "unknown")
        counts.unknownPresence += n;
      for (const reason of r.exclusionReasons) exclusions[reason] = (exclusions[reason] ?? 0) + n;
      if (r.received && r.authorizedPhoneStudy)
        exclusions.focus_authorized_phone_study = (exclusions.focus_authorized_phone_study ?? 0) + n;
    }
    if (r.status === "missing") counts.missingExpected += n;
    if (valid(r) && f && known(f.person_visible)) {
      counts.presenceKnown += n;
      if (f.person_visible === "no") counts.absent += n;
      else {
        counts.seated += n;
        for (const key of keys) if (key !== "person_visible" && f[key] === "unknown") unknown[key] += n;
      }
    }
    if (r.targetEligible) {
      const index = periodOrdinal(header, r.firstAt);
      const group = periods.get(index) ?? [];
      group.push(r); periods.set(index, group);
    }
  }
  unknown.person_visible = counts.unknownPresence;
  const periodMetrics = [...periods.entries()].sort(([a], [b]) => a - b).map(([index, rows]) => ({
    periodKey: header.period.serviceDate + ":period:" + index, metrics: metricRuns(rows),
    presenceKnown: sum(rows.filter(r => valid(r) && known(decodeStudyFactorState(r.code!).person_visible)).map(r => r.count)),
    positiveStudyObservations: positiveCount(rows),
  }));
  const coverage = header.coverage;
  return {
    counts, metrics: metricRuns(runs),
    captureCoverage: coverage.expectedObservations === null ? null
      : observationRatio(coverage.expectedCapturedObservations, coverage.expectedObservations),
    presenceCoverage: coverage.expectedObservations === null ? null
      : observationRatio(coverage.coveredPresenceObservations, coverage.expectedObservations),
    absenceRatio: observationRatio(counts.absent, counts.presenceKnown),
    jointStudyObservation: joint(runs, ["reading_or_writing", "phone_interaction", "desk_resting"], studyPositive, true),
    headWithReading: joint(runs, ["head_down", "reading_or_writing"], f => f.head_down === "yes" && f.reading_or_writing === "yes"),
    headWithResting: joint(runs, ["head_down", "desk_resting"], f => f.head_down === "yes" && f.desk_resting === "yes"),
    factorUnknownCounts: unknown,
    exclusionCounts: Object.fromEntries(Object.entries(exclusions).sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0)),
    periodMetrics,
  };
}
export function validateStudyIntervalBatch(input: unknown): ServiceValidation<StudyIntervalBatch> {
  try {
    const v = snapshot(input);
    if (!exactHeader(v, ["runs", "summary"]) || !validHeader(v)
      || !Array.isArray(v.runs) || v.runs.length > STUDY_INTERVAL_LIMITS.maxRuns) return bad("studyInterval");
    if (utf8Bytes(JSON.stringify(v)) > STUDY_INTERVAL_LIMITS.maxBatchBytes) return bad("studyInterval");
    const runs: StudyIntervalRun[] = [];
    let total = 0, lastAnalysisOrdinal: number | null = null;
    for (const value of v.runs) {
      if (!validRun(value, v)) return bad("studyInterval.runs");
      const prior = runs[runs.length - 1];
      if (prior && value.firstAt <= studyIntervalRunLastAt(prior)) return bad("studyInterval.runs");
      if (value.firstSlotOrdinal !== null) {
        if (lastAnalysisOrdinal !== null && value.firstSlotOrdinal <= lastAnalysisOrdinal) return bad("studyInterval.runs");
        lastAnalysisOrdinal = value.firstSlotOrdinal + value.count - 1;
      }
      total += value.count;
      if (total > STUDY_INTERVAL_LIMITS.maxSamples) return bad("studyInterval.runs");
      runs.push(value);
    }
    const expected = summarizeStudyIntervalRuns(v, runs);
    if (canonicalStudyInterval(v.summary) !== canonicalStudyInterval(expected)) return bad("studyInterval.summary");
    return { ok: true, value: v as unknown as StudyIntervalBatch };
  } catch { return bad("studyInterval"); }
}
function stateFor(sample: StudyIntervalSample): Omit<StudyIntervalRun, "firstAt" | "stepMs" | "firstSlotOrdinal" | "count"> {
  return {
    status: sample.status, code: sample.factors === null ? null : encodeStudyFactorState(sample.factors),
    captured: sample.captured, received: sample.received, targetEligible: sample.targetEligible,
    compatible: sample.compatible, authorizedPhoneStudy: sample.authorizedPhoneStudy,
    contiguousToPrevious: sample.contiguousToPrevious, historyOriginKnown: sample.historyOriginKnown,
    exclusionReasons: [...sample.exclusionReasons].sort(),
  };
}
/** Caller supplies server-approved scope/policy and scheduled-slot coverage; no implicit thresholds. */
export function summarizeStudyInterval(headerInput: StudyIntervalHeader, sampleInput: readonly StudyIntervalSample[]): StudyIntervalBatch {
  const h = snapshot(headerInput) as StudyIntervalHeader;
  requireValue(exactHeader(h) && validHeader(h));
  requireValue(Array.isArray(sampleInput) && sampleInput.length <= STUDY_INTERVAL_LIMITS.maxSamples);
  const input = snapshot(sampleInput) as readonly StudyIntervalSample[];
  const sampleKeys = ["at", "slotOrdinal", "status", "factors", ...booleanKeys, "exclusionReasons"];
  const samples = input.slice().sort((a, b) => a.at < b.at ? -1 : a.at > b.at ? 1 : (a.slotOrdinal ?? 0) - (b.slotOrdinal ?? 0));
  const runs: StudyIntervalRun[] = [];
  let previous: StudyIntervalSample | undefined, lastAnalysisOrdinal: number | null = null;
  for (const sample of samples) {
    requireValue(exact(sample, sampleKeys) && isServiceInstant(sample.at) && (sample.slotOrdinal === null || integer(sample.slotOrdinal))
      && sample.at >= h.window.start && sample.at < h.window.end
      && statusNames.includes(sample.status) && booleanKeys.every(k => bool((sample as unknown as Record<string, unknown>)[k]))
      && Array.isArray(sample.exclusionReasons) && sample.exclusionReasons.every(version)
      && new Set(sample.exclusionReasons).size === sample.exclusionReasons.length
      && (sample.factors === null || exact(sample.factors, keys)));
    if (previous) requireValue(sample.at > previous.at);
    if (sample.slotOrdinal !== null) {
      requireValue(lastAnalysisOrdinal === null || sample.slotOrdinal > lastAnalysisOrdinal);
      lastAnalysisOrdinal = sample.slotOrdinal;
    }
    const next: StudyIntervalRun = { firstAt: sample.at, stepMs: 0, firstSlotOrdinal: sample.slotOrdinal, count: 1, ...stateFor(sample) };
    requireValue(validRun(next, h));
    const tail = runs[runs.length - 1];
    const interval = previous ? atMs(sample.at) - atMs(previous.at) : 0;
    const sameState = tail && canonicalStudyInterval({ ...tail, firstAt: "", stepMs: 0, firstSlotOrdinal: 0, count: 0,
      contiguousToPrevious: false, historyOriginKnown: false }) === canonicalStudyInterval({ ...next, firstAt: "", stepMs: 0,
      firstSlotOrdinal: 0, count: 0, contiguousToPrevious: false, historyOriginKnown: false });
    if (tail && previous && sample.contiguousToPrevious && !sample.historyOriginKnown
      && sample.slotOrdinal !== null && previous.slotOrdinal !== null
      && sample.slotOrdinal === previous.slotOrdinal + 1 && sameState
      && periodOrdinal(h, tail.firstAt) === periodOrdinal(h, sample.at)
      && (tail.count === 1 || tail.stepMs === interval)) {
      runs[runs.length - 1] = { ...tail, stepMs: interval, count: tail.count + 1 };
    } else runs.push(next);
    previous = sample;
  }
  const value = { ...h, runs, summary: summarizeStudyIntervalRuns(h, runs) };
  const checked = validateStudyIntervalBatch(value);
  if (!checked.ok) throw new Error("invalid_study_interval");
  return checked.value;
}
export function validateStudyIntervalResult(input: unknown): ServiceValidation<StudyIntervalResult> {
  try {
    const v = snapshot(input);
    if (!isServiceRecord(v)) return bad("studyIntervalResult");
    if ((v.status === "accepted" || v.status === "duplicate") && exact(v, ["status", "receipt"])) {
      const r = v.receipt;
      if (!exact(r, ["schemaVersion", "batchId", "intervalId", "revision", "contentHash", "receivedAt"])
        || r.schemaVersion !== 1 || !isServiceId(r.batchId) || !isServiceId(r.intervalId)
        || !integer(r.revision, 1) || !isObservationHash(r.contentHash) || !isServiceInstant(r.receivedAt))
        return bad("studyIntervalResult");
      return { ok: true, value: v as unknown as StudyIntervalResult };
    }
    if (!exact(v, ["status", "reason"])) return bad("studyIntervalResult");
    const reasons: Record<string, readonly string[]> = {
      conflict: ["identity_conflict", "content_conflict", "revision_conflict", "overlapping_interval", "input_mode_conflict"],
      rejected: ["invalid_payload", "unauthorized", "device_denied", "unverified_time", "unsupported_policy", "outside_session"],
      retryable_error: ["dependency_failure", "capacity_exceeded"],
    };
    if (typeof v.status !== "string" || typeof v.reason !== "string" || !Object.hasOwn(reasons, v.status)
      || !reasons[v.status]!.includes(v.reason)) return bad("studyIntervalResult");
    return { ok: true, value: v as unknown as StudyIntervalResult };
  } catch { return bad("studyIntervalResult"); }
}
export function studyIntervalReceiptMatches(batch: StudyIntervalBatch, result: StudyIntervalResult, expectedContentHash: string): boolean {
  return isObservationHash(expectedContentHash) && (result.status === "accepted" || result.status === "duplicate")
    && result.receipt.batchId === batch.batchId && result.receipt.intervalId === batch.intervalId
    && result.receipt.revision === batch.revision && result.receipt.contentHash === expectedContentHash;
}
