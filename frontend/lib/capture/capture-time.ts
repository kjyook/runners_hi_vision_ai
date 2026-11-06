import {
  isServiceId, isServiceInstant, validateCaptureClockMeasurement, type CaptureClockMeasurement,
} from "@runners-high/contracts";
import type { CaptureTimeReader, CaptureTimeReading } from "./types.ts";

export interface CaptureClientSample {
  readonly wallAt: string;
  readonly monotonicMs: number;
  readonly generation: string;
}
export interface CaptureTimePolicy {
  readonly maxWallJumpMs: number;
  readonly frameTimingBudgetMs: number;
  readonly maxUncertaintyMs: number;
}
export interface CaptureTimeSourceOptions {
  readonly wallNow: () => number;
  readonly monotonicNow: () => number;
  readonly nextGeneration: () => string;
  readonly policy: CaptureTimePolicy;
}
export interface CaptureTimeSource extends CaptureTimeReader {
  sample(): CaptureClientSample;
  generation(): string;
  reset(): void;
  install(input: unknown, receipt: CaptureClientSample, captureStreamId: string): boolean;
}
const maximum = Number.MAX_SAFE_INTEGER;
const bounded = (value: unknown): value is number => typeof value === "number" && Number.isFinite(value) && value >= 0 && value <= maximum;
const identifier = (value: unknown): value is string => isServiceId(value)
  && !Array.from(value).some(char => !"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-".includes(char));
function record(value: unknown): value is Record<string, unknown> {
  if (value === null || typeof value !== "object" || Array.isArray(value)) return false;
  const prototype = Object.getPrototypeOf(value);
  return prototype === Object.prototype || prototype === null;
}
function data(value: unknown, keys: readonly string[]): value is Record<string, unknown> {
  if (!record(value) || Reflect.ownKeys(value).length !== keys.length) return false;
  return keys.every(key => {
    const property = Object.getOwnPropertyDescriptor(value, key);
    return property?.enumerable === true && "value" in property;
  });
}
export function isCaptureTimeReading(value: unknown): value is CaptureTimeReading {
  try {
    if (!data(value, ["capturedAt", "clockSyncId", "clockUncertaintyMs", "generation", "observedMonotonicMs"])) return false;
    return isServiceInstant(value.capturedAt) && identifier(value.generation) && bounded(value.observedMonotonicMs)
      && (value.clockSyncId === null ? value.clockUncertaintyMs === null
        : identifier(value.clockSyncId) && bounded(value.clockUncertaintyMs));
  } catch { return false; }
}
function clientSample(value: unknown): value is CaptureClientSample {
  return data(value, ["wallAt", "monotonicMs", "generation"]) && isServiceInstant(value.wallAt)
    && bounded(value.monotonicMs) && identifier(value.generation);
}
function canonical(epoch: number): string | null {
  if (!Number.isFinite(epoch) || Math.abs(epoch) > 8.64e15) return null;
  const value = new Date(epoch).toISOString();
  return isServiceInstant(value) ? value : null;
}
function equalProfile(first: CaptureClockMeasurement, second: CaptureClockMeasurement): boolean {
  return Object.keys(first).every(key => Object.is(first[key as keyof CaptureClockMeasurement], second[key as keyof CaptureClockMeasurement]));
}
const invalidClock = () => new Error("capture_clock_invalid");

/** The source estimates UTC from an immutable server profile; it does not attest student behavior. */
export function createCaptureTimeSource(options: CaptureTimeSourceOptions): CaptureTimeSource {
  if (!data(options, ["wallNow", "monotonicNow", "nextGeneration", "policy"])
    || typeof options.wallNow !== "function" || typeof options.monotonicNow !== "function" || typeof options.nextGeneration !== "function"
    || !data(options.policy, ["maxWallJumpMs", "frameTimingBudgetMs", "maxUncertaintyMs"])
    || !bounded(options.policy.maxWallJumpMs) || !bounded(options.policy.frameTimingBudgetMs)
    || !bounded(options.policy.maxUncertaintyMs) || options.policy.maxUncertaintyMs <= 0)
    throw new Error("invalid_capture_time_options");
  const { wallNow, monotonicNow, nextGeneration } = options;
  const policy = Object.freeze({ ...options.policy });
  const used = new Set<string>();
  let axis = "";
  let fault = false;
  let previous: { wall: number; mono: number } | null = null;
  let profile: CaptureClockMeasurement | null = null;
  let latestProfile: CaptureClockMeasurement | null = null;
  const rotate = () => {
    profile = null; latestProfile = null; previous = null;
    try {
      const next = nextGeneration();
      if (!identifier(next) || used.has(next)) throw invalidClock();
      used.add(next); axis = next; fault = false;
    } catch { fault = true; throw invalidClock(); }
  };
  const healthy = () => { if (fault) throw invalidClock(); };
  rotate();
  const sample = (): CaptureClientSample => {
    healthy();
    let wall: number, mono: number, wallAt: string | null;
    try {
      wall = wallNow(); mono = monotonicNow(); wallAt = canonical(wall);
      if (wallAt === null || !bounded(mono)) throw invalidClock();
    } catch {
      // An unreadable source cannot retain the old calibration for a later frame.
      rotate(); throw invalidClock();
    }
    if (previous && (mono < previous.mono || Math.abs((wall - previous.wall) - (mono - previous.mono)) > policy.maxWallJumpMs)) rotate();
    previous = { wall, mono };
    return Object.freeze({ wallAt, monotonicMs: mono, generation: axis });
  };
  const estimated = (measurement: CaptureClockMeasurement, mono: number) => {
    const elapsed = mono - measurement.clientReceivedMonoMs;
    if (!Number.isFinite(elapsed) || elapsed < 0) return null;
    const base = Date.parse(measurement.estimatedServerAtClientReceive);
    const epoch = Math.round(base + elapsed);
    const at = canonical(epoch);
    if (at === null) return null;
    // The server recomputes drift from the rounded timestamp, not the raw local wall clock.
    const drift = Math.abs(epoch - base) * measurement.maxDriftPpm / 1_000_000;
    const total = measurement.uncertaintyMs + drift + policy.frameTimingBudgetMs + 0.5;
    // A conservative IEEE arithmetic bound avoids rounding just below an integer server minimum.
    const floatingBudget = 8 * Number.EPSILON * Math.max(1, total, drift, policy.frameTimingBudgetMs, measurement.uncertaintyMs);
    const uncertainty = Math.ceil(total + floatingBudget);
    if (!bounded(uncertainty) || uncertainty > policy.maxUncertaintyMs) return null;
    return { at, uncertainty };
  };
  return Object.freeze({
    frameTimingBudgetMs: policy.frameTimingBudgetMs,
    monotonicNow,
    generation() { healthy(); return axis; },
    reset: rotate,
    sample,
    install(input: unknown, receipt: CaptureClientSample, captureStreamId: string): boolean {
      try {
        healthy();
        // Public profiles contain primitive fields only; reject hidden/accessor metadata before validation.
        const fields = ["schemaVersion", "clockSyncId", "captureStreamId", "clientClockGeneration", "clientReceivedMonoMs", "estimatedServerAtClientReceive",
          "uncertaintyMs", "validFrom", "validUntil", "policyVersion", "maxDriftPpm"];
        if (!data(input, fields) || !clientSample(receipt) || !identifier(captureStreamId)) return false;
        const checked = validateCaptureClockMeasurement(input);
        if (!checked.ok) return false;
        const candidate = Object.freeze({ ...checked.value });
        const current = sample();
        if (receipt.generation !== current.generation || candidate.clientClockGeneration !== current.generation
          || candidate.captureStreamId !== captureStreamId || candidate.clientReceivedMonoMs !== receipt.monotonicMs
          || receipt.monotonicMs > current.monotonicMs) return false;
        if (latestProfile && (candidate.captureStreamId !== latestProfile.captureStreamId
          || candidate.clientReceivedMonoMs < latestProfile.clientReceivedMonoMs
          || (candidate.clientReceivedMonoMs === latestProfile.clientReceivedMonoMs && !equalProfile(candidate, latestProfile)))) return false;
        const now = estimated(candidate, current.monotonicMs);
        if (now === null || now.at >= candidate.validUntil) return false;
        profile = candidate; latestProfile = candidate;
        return true;
      } catch { return false; }
    },
    read(): CaptureTimeReading {
      const current = sample();
      let capturedAt = current.wallAt, clockSyncId: string | null = null, clockUncertaintyMs: number | null = null;
      if (profile && profile.clientClockGeneration === current.generation) {
        const value = estimated(profile, current.monotonicMs);
        if (value && value.at >= profile.validFrom && value.at < profile.validUntil) {
          capturedAt = value.at; clockSyncId = profile.clockSyncId; clockUncertaintyMs = value.uncertainty;
        } else if (value === null || (value && value.at >= profile.validUntil)) profile = null;
      }
      return Object.freeze({ capturedAt, clockSyncId, clockUncertaintyMs, generation: current.generation, observedMonotonicMs: current.monotonicMs });
    },
  });
}
