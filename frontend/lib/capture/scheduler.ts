import { isServiceId, isServiceInstant, validateCaptureSubmission, type CaptureSubmission } from "@runners-high/contracts";
import { isCaptureRun, sameBinding } from "./policy.ts";
import { BrowserCameraError } from "./browser-camera.ts";
import { isCaptureTimeReading } from "./capture-time.ts";
import type {
  CameraCapturePort, CaptureClock, CaptureLocks, CaptureProducerEvent, CaptureRun,
  CaptureSessionBinding, CaptureTimeReading, ExclusiveLease, LocalPhotoStore, ProducedCapture, SaveLocalPhotoResult,
} from "./types.ts";

export interface CaptureTimer {
  monotonicNow(): number;
  set(callback: () => void, delayMs: number): unknown;
  clear(handle: unknown): void;
}
export const browserCaptureTimer: CaptureTimer = {
  monotonicNow: () => globalThis.performance.now(),
  set: (callback, delayMs) => globalThis.setTimeout(callback, delayMs),
  clear: (handle) => globalThis.clearTimeout(handle as ReturnType<typeof setTimeout>),
};
export interface CaptureProducerPorts {
  readonly camera: CameraCapturePort;
  readonly store: LocalPhotoStore;
  readonly locks: CaptureLocks;
  readonly clock: CaptureClock;
  readonly timer: CaptureTimer;
  readonly currentBinding: () => CaptureSessionBinding | null;
  readonly nextId: () => string;
  /** WI-03/08 consumes this immutable image and its original binding. No network in this module. */
  readonly consume: (capture: ProducedCapture, signal: AbortSignal, remainingProcessingMs: () => number) => Promise<void>;
  /** UI telemetry. Durable plan writes use the separate run-scoped lifecycle. */
  readonly onEvent: (event: CaptureProducerEvent) => void;
}
export interface CapturePlanLifecycle {
  readonly current: () => boolean;
  readonly readTime: () => CaptureTimeReading;
  readonly recordStart: (reading: CaptureTimeReading) => Promise<void>;
  readonly beforeFirstFrame?: () => Promise<"permission_required" | "session_changed" | null>;
  readonly recordStop: (reading: CaptureTimeReading | null, reason: string, captureEnabled: boolean) => Promise<void>;
}
export interface CaptureProducerState {
  readonly phase: "idle" | "acquiring" | "running" | "stopped" | "error";
  readonly streamId: string | null;
  readonly issue: string | null;
  readonly inFlight: boolean;
}
type Active = {
  run: CaptureRun;
  plan: CapturePlanLifecycle | undefined;
  planStart: Promise<void> | null;
  settlingPlan: boolean;
  abort: AbortController;
  lease: ExclusiveLease | null;
  anchorWall: number;
  anchorMono: number;
  lastMono: number;
  nextOrdinal: number;
  nextCapture: number;
  timer: unknown;
  started: boolean;
  stopped: boolean;
  busy: boolean;
};

function freeze<T>(value: T): T {
  if (value && typeof value === "object") {
    Object.freeze(value);
    for (const nested of Object.values(value)) freeze(nested);
  }
  return value;
}
const instant = (ms: number): string => {
  if (!Number.isSafeInteger(ms) || ms < 0) throw new Error("clock_invalid");
  const value = new Date(ms).toISOString();
  if (!isServiceInstant(value)) throw new Error("clock_invalid");
  return value;
};

/** One capture/processing pipeline at a time. Timers schedule events, not representative photo buckets. */
export class StudyCaptureProducer {
  private active: Active | null = null;
  private draining: Promise<void> | null = null;
  private planSettlement: Promise<void> | null = null;
  private readonly completedPlans = new Set<string>();
  private readonly listeners = new Set<() => void>();
  private state: CaptureProducerState = Object.freeze({ phase: "idle", streamId: null, issue: null, inFlight: false });

  constructor(private readonly ports: CaptureProducerPorts) {}
  getSnapshot = (): CaptureProducerState => this.state;
  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };
  private publish(next: Partial<CaptureProducerState>): void {
    this.state = Object.freeze({ ...this.state, ...next });
    for (const listener of this.listeners) { try { listener(); } catch { /* A UI listener cannot own the camera lease. */ } }
  }
  private current(a: Active): boolean {
    if (this.active !== a || a.stopped || a.abort.signal.aborted) return false;
    // Refreshing authority can synchronously stop the producer.
    return sameBinding(a.run.binding, this.ports.currentBinding())
      && (a.plan?.current() ?? true) && this.active === a;
  }
  private release(a: Active): void {
    if (a.busy || a.settlingPlan) return;
    const lease = a.lease; a.lease = null;
    if (lease && a.stopped && a.started) {
      this.completedPlans.add(a.run.slotIdPrefix);
      // Matches the existing retained-plan scan ceiling; forgotten plans are never attested.
      if (this.completedPlans.size > 2_048) { const oldest = this.completedPlans.values().next().value; if (oldest !== undefined) this.completedPlans.delete(oldest); }
    }
    lease?.release();
  }
  private planTime(plan: CapturePlanLifecycle): CaptureTimeReading | null {
    try {
      const reading = plan.readTime();
      return isCaptureTimeReading(reading) ? Object.freeze({ ...reading }) : null;
    } catch { return null; }
  }
  private emit(event: CaptureProducerEvent): boolean {
    try { this.ports.onEvent(freeze(structuredClone(event))); return true; }
    catch { this.stop("event_sink_failed"); return false; }
  }
  async start(input: CaptureRun, plan?: CapturePlanLifecycle): Promise<boolean> {
    if (this.active || this.draining || this.planSettlement || !isCaptureRun(input)
      || !sameBinding(input.binding, this.ports.currentBinding()) || (plan && !plan.current())) return false;
    const run = freeze(structuredClone(input));
    this.completedPlans.delete(run.slotIdPrefix);
    const a: Active = { run, plan, planStart: null, settlingPlan: false, abort: new AbortController(), lease: null, anchorWall: 0,
      anchorMono: 0, lastMono: 0, nextOrdinal: 0, nextCapture: 0, timer: null, started: false, stopped: false, busy: false };
    this.active = a;
    this.publish({ phase: "acquiring", streamId: run.captureStreamId, issue: null, inFlight: false });
    try {
      // Identity fields are encoded as an unambiguous tuple. Two tabs of one student share this lock.
      a.lease = await this.ports.locks.tryAcquire(`study-capture:${JSON.stringify([run.binding.facilityId, run.binding.studentId])}`, a.abort.signal);
      if (!this.current(a)) {
        if (this.active === a) this.stop("session_changed");
        else this.release(a);
        return false;
      }
      if (!a.lease) { this.stop("controlled_elsewhere"); return false; }
      const reading = plan ? this.planTime(plan) : null;
      if (plan && !reading?.clockSyncId) { this.stop("plan_clock_unavailable"); return false; }
      a.anchorWall = reading ? Date.parse(reading.capturedAt) : this.ports.clock.now();
      a.anchorMono = reading?.observedMonotonicMs ?? this.ports.timer.monotonicNow();
      a.lastMono = a.anchorMono;
      if (!Number.isFinite(a.anchorMono)) throw new Error("clock_invalid");
      const at = instant(a.anchorWall);
      if (plan && reading) {
        // Set the promise before calling the sink so a reentrant STOP can settle it.
        a.planStart = Promise.resolve().then(() => plan.recordStart(reading));
        try { await a.planStart; }
        catch {
          if (this.active === a) { a.planStart = null; this.stop("plan_start_failed"); }
          return false;
        }
        if (!this.current(a)) { if (this.active === a) this.stop("session_changed"); return false; }
        if (plan.beforeFirstFrame) {
          const issue = await plan.beforeFirstFrame();
          if (issue || !this.current(a)) {
            if (this.active === a) this.stop(issue ?? "session_changed");
            return false;
          }
        }
        const now = this.planTime(plan);
        if (now?.clockSyncId !== reading.clockSyncId || now.generation !== reading.generation) {
          this.stop("plan_clock_unavailable"); return false;
        }
      }
      a.started = true;
      if (!this.emit({ kind: "plan_started", run, anchorAt: at, at }) || this.active !== a) return false;
      this.publish({ phase: "running" });
      this.tick(a);
      return this.current(a);
    } catch {
      if (this.active === a) this.stop("start_failed");
      this.release(a);
      return false;
    }
  }
  /** Teardown closes the old owner's journal only after a pending STOP has settled. */
  whenPlanSettled(): Promise<void> { return this.planSettlement ?? Promise.resolve(); }
  /** A due timer may not have run yet: idle/inFlight=false alone does not prove a sealed prefix.
   * One serial producer has either completed or explicitly skipped every ordinal below this frontier. */
  settledThrough(planId: string, cutoff: string): boolean {
    if (!isServiceId(planId) || !isServiceInstant(cutoff)) return false;
    if (this.completedPlans.has(planId)) return true;
    const a = this.active;
    if (!a || a.run.slotIdPrefix !== planId || !a.started || a.busy || a.settlingPlan || this.draining || this.planSettlement || !this.current(a)) return false;
    const nextScheduledAt = a.anchorWall + a.nextOrdinal * a.run.policy.cadenceMs;
    return Number.isSafeInteger(nextScheduledAt) && nextScheduledAt >= Date.parse(cutoff);
  }
  /** After stop, wait for the actual frame/file/consume operation as well as the STOP journal. */
  async whenWorkSettled(): Promise<void> {
    while (this.draining || this.planSettlement) await Promise.allSettled([this.draining, this.planSettlement]);
  }
  /** Called immediately on pause, hidden/offline, identity replacement, or explicit stop. */
  stop(reason = "stopped"): CaptureTimeReading | null {
    const a = this.active;
    if (!a) return null;
    this.active = null;
    a.stopped = true;
    // Read the original clock before abort, camera listeners or protocol refresh can invalidate it.
    const reading = a.plan && a.planStart ? this.planTime(a.plan) : null;
    if (a.plan && a.planStart) {
      const plan = a.plan;
      const captureEnabled = a.started;
      a.settlingPlan = true;
      const task = a.planStart.then(
        () => plan.recordStop(reading, reason, captureEnabled),
        () => { if (this.planSettlement === task) this.publish({ phase: "error", issue: "plan_start_failed" }); },
      ).catch(() => {
        if (this.planSettlement === task) this.publish({ phase: "error", issue: "plan_stop_failed" });
      }).finally(() => {
        a.settlingPlan = false;
        if (this.planSettlement === task) this.planSettlement = null;
        this.release(a);
      });
      this.planSettlement = task;
    }
    a.abort.abort();
    if (a.timer !== null) this.ports.timer.clear(a.timer);
    try { this.ports.camera.stop(); } catch { /* Still abort work and release the owned lease. */ }
    // An unabortable filesystem operation retains the capture lease until it actually settles.
    this.release(a);
    let issue: string | null = reason === "stopped" ? null : reason;
    if (a.started) {
      try {
        const at = reading?.capturedAt ?? instant(this.ports.clock.now());
        this.ports.onEvent(freeze({ kind: "interrupted", run: a.run, at, reason }));
        this.ports.onEvent(freeze({ kind: "plan_stopped", run: a.run, anchorAt: instant(a.anchorWall), at }));
      } catch { issue = "event_sink_failed"; }
    }
    this.publish({ phase: issue === "event_sink_failed" ? "error" : "stopped", issue, inFlight: a.busy });
    return reading;
  }
  private skipped(a: Active, firstOrdinal: number, count: number,
    reason: "busy" | "late" | "camera_error" | "cancelled" | "processing_error"): void {
    if (count < 1) return;
    this.emit({ kind: "slot_skipped", run: a.run, firstOrdinal, count,
      scheduledAt: instant(a.anchorWall + firstOrdinal * a.run.policy.cadenceMs),
      at: instant(this.ports.clock.now()), reason });
  }
  private tick(a: Active): void {
    if (!this.current(a)) { if (this.active === a) this.stop("session_changed"); return; }
    try {
      const now = this.ports.timer.monotonicNow();
      if (!Number.isFinite(now) || now < a.lastMono) { this.stop("clock_invalid"); return; }
      a.lastMono = now;
      const cadence = a.run.policy.cadenceMs;
      const due = Math.floor((now - a.anchorMono) / cadence);
      if (due >= a.nextOrdinal) {
        if (!Number.isSafeInteger(due)) { this.stop("clock_invalid"); return; }
        this.skipped(a, a.nextOrdinal, due - a.nextOrdinal, "late");
        if (!this.current(a)) return;
        a.nextOrdinal = due + 1;
        const lateness = now - (a.anchorMono + due * cadence);
        if (a.busy) this.skipped(a, due, 1, "busy");
        else if (lateness > a.run.policy.maxLatenessMs) this.skipped(a, due, 1, "late");
        else this.launch(a, due);
      }
      if (this.current(a)) a.timer = this.ports.timer.set(() => { a.timer = null; this.tick(a); },
        Math.max(0, a.anchorMono + a.nextOrdinal * cadence - this.ports.timer.monotonicNow()));
    } catch { if (this.active === a) this.stop("clock_invalid"); }
  }
  private launch(a: Active, ordinal: number): void {
    a.busy = true;
    this.publish({ inFlight: true });
    const task = this.process(a, ordinal).finally(() => {
      a.busy = false;
      if (a.stopped) this.release(a);
      if (this.draining === task) { this.draining = null; this.publish({ inFlight: false }); }
    });
    this.draining = task;
    // process handles errors. No retained list of frames or completed promises.
    void task;
  }
  private async process(a: Active, ordinal: number): Promise<void> {
    let timeout: unknown = null;
    let captured = false;
    try {
      if (!this.current(a)) return;
      timeout = this.ports.timer.set(() => { if (this.active === a) this.stop("camera_timeout"); }, a.run.policy.frameTimeoutMs);
      const frame = await this.ports.camera.capture(a.abort.signal);
      this.ports.timer.clear(timeout); timeout = null;
      if (!this.current(a)) return;
      const image = frame.image;
      const frameReading = frame.reading;
      const capturedAt = frame.capturedAt;
      if (!(image instanceof Blob) || image.size <= 0 || image.type !== a.run.policy.mimeType
        || !isServiceInstant(capturedAt) || !isCaptureTimeReading(frameReading) || capturedAt !== frameReading.capturedAt
        || !Number.isSafeInteger(frame.width) || frame.width <= 0
        || !Number.isSafeInteger(frame.height) || frame.height <= 0) throw new Error("invalid_frame");
      const reading = Object.freeze({ ...frameReading });
      captured = true;
      const processingDeadline = this.ports.timer.monotonicNow() + a.run.policy.processingTimeoutMs;
      timeout = this.ports.timer.set(() => { if (this.active === a) this.stop("processing_timeout"); }, a.run.policy.processingTimeoutMs);
      const captureId = this.ports.nextId();
      const evidenceId = this.ports.nextId();
      if (!isServiceId(captureId) || !isServiceId(evidenceId) || captureId === evidenceId) throw new Error("invalid_identity");
      const bytes = new Uint8Array(await image.arrayBuffer());
      if (!this.current(a)) return;
      const digest = await globalThis.crypto.subtle.digest("SHA-256", bytes);
      if (!this.current(a)) return;
      const hash = Array.from(new Uint8Array(digest), (byte) => byte.toString(16).padStart(2, "0")).join("");
      const capture: CaptureSubmission = freeze({ schemaVersion: 1, captureId, deviceId: a.run.binding.deviceId,
        captureSequence: a.nextCapture++, facilityId: a.run.binding.facilityId, studentId: a.run.binding.studentId,
        sessionId: a.run.binding.sessionId, capturedAt: reading.capturedAt, captureStreamId: a.run.captureStreamId,
        capturePurpose: "study_analysis", samplingPolicyVersion: a.run.policy.version,
        analysisScheduleVersion: a.run.policy.analysisScheduleVersion, analysisSlotId: `${a.run.slotIdPrefix}_${ordinal}`,
        analysisEligibility: "eligible", clockSyncId: reading.clockSyncId, clockUncertaintyMs: reading.clockUncertaintyMs,
        targetScope: a.run.policy.targetScope, imageRef: { evidenceId, contentHash: hash } });
      if (!validateCaptureSubmission(capture).ok) throw new Error("invalid_capture");
      let local: SaveLocalPhotoResult;
      try {
        local = await this.ports.store.save({ capture, evidenceId, captureTimeTrust: "unverified", bytes,
          mimeType: a.run.policy.mimeType, folderId: a.run.folderId, policy: a.run.storagePolicy }, a.abort.signal);
      } catch { local = { status: "failed", reason: "storage_error", ref: null }; }
      if (!this.current(a)) return;
      // Local storage failure does not invent a model failure or discard analyzable image bytes.
      await this.ports.consume(Object.freeze({ run: a.run, capture,
        scheduledAt: instant(a.anchorWall + ordinal * a.run.policy.cadenceMs), image, local }), a.abort.signal,
        () => processingDeadline - this.ports.timer.monotonicNow());
      if (!this.current(a)) return;
      this.emit({ kind: "capture_completed", captureId, run: a.run, at: instant(this.ports.clock.now()) });
    } catch (error) {
      if (this.current(a)) {
        try {
          this.skipped(a, ordinal, 1, captured ? "processing_error" : "camera_error");
          // An unavailable/stopped source needs preparation again. Only a per-frame
          // encoding failure is retryable on the next scheduled observation.
          if (!captured && error instanceof BrowserCameraError
            && error.code !== "capture_failed" && error.code !== "cancelled" && this.current(a))
            this.stop(`camera_${error.code}`);
        }
        catch { this.stop("clock_invalid"); }
      }
    } finally {
      if (timeout !== null) this.ports.timer.clear(timeout);
    }
  }
}

/** Re-check session readiness immediately on every controller transition, not only on the next timer tick. */
export function bindCaptureLifecycle(producer: StudyCaptureProducer,
  session: { subscribe(listener: () => void): () => void; captureBinding(): CaptureSessionBinding | null },
  activeBinding: () => CaptureSessionBinding | null): () => void {
  return session.subscribe(() => {
    if (!sameBinding(activeBinding(), session.captureBinding())) producer.stop("session_changed");
  });
}
