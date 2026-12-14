import {
  isFiveFactorObservation, isModelProvenance, isServiceId, isServiceInstant,
  validateCaptureSubmission, validateFocusObservation, validateLocalEvidenceRef, validateObservationEnvelope,
  type CaptureSubmission, type FiveFactorObservation, type FocusObservation, type ModelProvenance, type ObservationEnvelope,
  type ObservationFailureReason,
} from "@runners-high/contracts";
import { isCaptureBinding, isCaptureRun, sameBinding, sameOwner } from "../../lib/capture/policy.ts";
import type { ProducedCapture } from "../../lib/capture/types.ts";
import type { DeliveryEntry, DeliveryKind, DeliveryOwner, DeliveryTimer } from "./delivery-types.ts";
import type { BehaviorModelRunner, BehaviorModelSnapshot, FocusModelRunner, StudentAnalysisAuthority } from "./model-types.ts";
import { captureJsonSnapshot } from "./transport.ts";

export type StudentAnalysisIssue = "invalid_input" | "stale_authority" | "cancelled" | "resource_limit"
  | "delivery_queue_failed" | "model_unconfigured" | "model_unavailable" | "model_error" | "unsupported_input"
  | "capacity_exceeded" | "store_unavailable" | "store_corrupt" | "schema_mismatch";
export class StudentAnalysisError extends Error {
  readonly code: StudentAnalysisIssue;
  constructor(code: StudentAnalysisIssue) { super(code); this.name = "StudentAnalysisError"; this.code = code; }
}
export interface StudentAnalysisSnapshot {
  readonly phase: "idle" | "preparing" | "ready" | "analyzing" | "error" | "destroyed";
  readonly issue: StudentAnalysisIssue | null;
  readonly behavior: BehaviorModelSnapshot;
  readonly analysisQueued: number;
  readonly focusStatus: "unavailable" | "available";
}
export interface AnalysisPersistence {
  enqueue(kind: DeliveryKind, owner: DeliveryOwner, body: unknown): Promise<{ readonly status: "enqueued" | "duplicate"; readonly entry: Pick<DeliveryEntry, "kind" | "owner" | "body"> }>;
  list?(owner: DeliveryOwner): Promise<readonly DeliveryEntry[]>;
  /** Detail-mode direct lookup avoids scanning a week of observations on every captured frame. */
  findAnalysis?(owner: DeliveryOwner, captureId: string): Promise<ObservationEnvelope | null>;
  enqueueProduced?(owner: DeliveryOwner, produced: ProducedCapture, model: ModelProvenance | null): Promise<{ readonly status: "enqueued" | "duplicate"; readonly entry: Pick<DeliveryEntry, "kind" | "owner" | "body"> }>;
  markUnavailable?(owner: DeliveryOwner, captureId: string, reason: string): Promise<void>;
}
export type OnObservation = (envelope: ObservationEnvelope, capture: Pick<CaptureSubmission, "sessionId" | "capturedAt">) => void;

interface Options {
  readonly behavior: BehaviorModelRunner;
  readonly focus: FocusModelRunner | null;
  readonly store: AnalysisPersistence;
  readonly currentAuthority: () => StudentAnalysisAuthority | null;
  readonly nextId: () => string;
  readonly timer: DeliveryTimer;
  readonly analysisTimeoutMs: number;
  readonly omitRawPhotoReferences?: boolean;
  readonly onCaptureQueued?: (produced: ProducedCapture) => void;
  readonly onObservation?: OnObservation;
}
interface Flight {
  readonly kind: "prepare" | "consume";
  readonly authority: StudentAnalysisAuthority;
  readonly generation: number;
  readonly abort: AbortController;
  readonly external: AbortSignal | undefined;
  readonly task: Promise<void>;
  detach: () => void;
  reason: StudentAnalysisIssue;
  prepared: boolean;
}
const failures = new Set<ObservationFailureReason>(["model_error", "model_unavailable", "cancelled", "unsupported_input", "resource_limit",
  "not_requested", "session_inactive", "schedule_ineligible", "unspecified"]);
const localFailures = new Set(["unsupported", "permission_required", "storage_full", "capacity_unknown", "storage_error", "index_error", "index_conflict", "file_conflict", "missing", "expired", "cancelled", "unauthorized", "busy", "invalid_input", "request_expired", "transfer_failed"]);
function modelFailure(error: unknown): ObservationFailureReason {
  try {
    const reason = error && typeof error === "object" && "code" in error ? error.code : error instanceof Error ? error.message : null;
    return failures.has(reason as ObservationFailureReason) ? reason as ObservationFailureReason : "model_error";
  } catch { return "model_error"; }
}
const modelIssues = new Set(["model_unconfigured", "model_unavailable", "model_error", "unsupported_input", "resource_limit", "cancelled"]);
function persistenceError(error: unknown): StudentAnalysisError {
  if (error instanceof StudentAnalysisError) return error;
  const code = error && typeof error === "object" && "code" in error ? error.code : null;
  return new StudentAnalysisError(typeof code === "string" && ["capacity_exceeded", "store_unavailable", "store_corrupt", "schema_mismatch"].includes(code)
    ? code as StudentAnalysisIssue : "delivery_queue_failed");
}
const id = (value: unknown): value is string => isServiceId(value) && !/[^A-Za-z0-9._:-]/.test(value);
const exact = (value: unknown, keys: readonly string[]): value is Record<string, unknown> => !!value && typeof value === "object"
  && !Array.isArray(value) && Reflect.ownKeys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key));
const fail = (code: StudentAnalysisIssue): never => { throw new StudentAnalysisError(code); };
const own = (a: DeliveryOwner | null | undefined, b: DeliveryOwner): boolean => !!a && a.accountId === b.accountId && sameOwner(a, b);
const modelEqual = (a: ModelProvenance, b: ModelProvenance): boolean => a.modelId === b.modelId && a.modelArtifactSha256 === b.modelArtifactSha256
  && a.preprocessVersion === b.preprocessVersion && a.decisionPolicyHash === b.decisionPolicyHash;
function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(",")}]`;
  if (value !== null && typeof value === "object") return `{${Object.keys(value).sort().map(key => `${JSON.stringify(key)}:${canonical((value as Record<string, unknown>)[key])}`).join(",")}}`;
  return JSON.stringify(value);
}
function unavailableFocus(captureId: string, status: "not_run" | "failed", reason: ObservationFailureReason): FocusObservation {
  return { schemaVersion: 1, captureId, status, model: null, labelSchemaVersion: null, calibrationVersion: null,
    studyVisualSupport: null, rawScore: null, calibratedScore: null, knownProbability: null,
    headDirection: null, gazeDirection: null, visibility: null, reason };
}
function behaviorSnapshot(runner: BehaviorModelRunner): BehaviorModelSnapshot {
  const value = captureJsonSnapshot(runner.getSnapshot());
  if (!exact(value, ["phase", "model", "issue"]) || !["idle", "preparing", "ready", "error", "destroyed"].includes(value.phase as string)
    || !(value.model === null || isModelProvenance(value.model)) || !(value.issue === null || modelIssues.has(value.issue as string))
    || value.phase === "ready" && value.model === null) return fail("model_error");
  return value as unknown as BehaviorModelSnapshot;
}
function authoritySnapshot(read: () => StudentAnalysisAuthority | null): StudentAnalysisAuthority | null {
  try {
    const value = captureJsonSnapshot(read());
    if (!exact(value, ["owner", "epoch", "binding"]) || !exact(value.owner, ["accountId", "facilityId", "studentId", "deviceId"])
      || !Object.values(value.owner).every(id) || typeof value.epoch !== "string" || !value.epoch.length || value.epoch.length > 512
      || [...value.epoch].some(c => c.charCodeAt(0) < 32 || c.charCodeAt(0) === 127) || !isCaptureBinding(value.binding)
      || !sameOwner(value.owner as unknown as DeliveryOwner, value.binding)) return null;
    return value as unknown as StudentAnalysisAuthority;
  } catch { return null; }
}
function pinProduced(raw: ProducedCapture, authority: StudentAnalysisAuthority): ProducedCapture {
  // Capture the data properties without invoking caller accessors. Blob itself stays immutable and is shared by both model paths.
  if (!exact(raw, ["run", "capture", "scheduledAt", "image", "local"])) return fail("invalid_input");
  const data = Object.getOwnPropertyDescriptors(raw);
  if (Object.values(data).some(d => !d.enumerable || !("value" in d))) return fail("invalid_input");
  const run = captureJsonSnapshot(data.run!.value), checked = validateCaptureSubmission(captureJsonSnapshot(data.capture!.value));
  const local = captureJsonSnapshot(data.local!.value), scheduledAt = data.scheduledAt!.value, image = data.image!.value;
  if (!isCaptureRun(run) || !checked.ok || !sameBinding(run.binding, authority.binding) || !sameOwner(checked.value, authority.owner)
    || checked.value.sessionId !== run.binding.sessionId || checked.value.captureStreamId !== run.captureStreamId
    || checked.value.samplingPolicyVersion !== run.policy.version || checked.value.analysisScheduleVersion !== run.policy.analysisScheduleVersion
    || checked.value.capturePurpose !== "study_analysis" || checked.value.analysisEligibility !== "eligible"
    || checked.value.targetScope !== run.policy.targetScope || !isServiceInstant(scheduledAt)
    || !(image instanceof Blob) || !((exact(local, ["status", "ref"]) && local.status === "stored")
      || (exact(local, ["status", "reason", "ref"]) && local.status === "failed" && localFailures.has(local.reason as string)))) return fail("invalid_input");
  if (local.status === "stored" && local.ref === null) return fail("invalid_input");
  if (local.ref !== null) {
    const ref = validateLocalEvidenceRef(local.ref);
    if (!ref.ok || ref.value.captureId !== checked.value.captureId || !sameOwner(ref.value, authority.owner)
      || ref.value.contentHash !== checked.value.imageRef?.contentHash || ref.value.evidenceId !== checked.value.imageRef?.evidenceId) return fail("invalid_input");
  }
  return Object.freeze({ run, capture: captureJsonSnapshot(checked.value), scheduledAt, image, local }) as unknown as ProducedCapture;
}

/** Immutable capture -> original-owner durable metadata -> independent A/B observation. It owns no image transport. */
export class StudentAnalysisPipeline {
  private state: StudentAnalysisSnapshot;
  private readonly listeners = new Set<() => void>();
  private readonly unsubscribe: () => void;
  private flight: Flight | null = null;
  private generation = 0;
  private disposed = false;
  private stopping = false;
  constructor(private readonly options: Options) {
    if (!Number.isSafeInteger(options.analysisTimeoutMs) || options.analysisTimeoutMs < 1 || options.analysisTimeoutMs > 2_147_483_647)
      throw new StudentAnalysisError("invalid_input");
    this.state = Object.freeze({ phase: "idle", issue: null, behavior: behaviorSnapshot(options.behavior), analysisQueued: 0, focusStatus: "unavailable" });
    this.unsubscribe = options.behavior.subscribe(() => {
      if (this.disposed) return;
      try { this.publish({ behavior: behaviorSnapshot(options.behavior) }); }
      catch { this.publish({ issue: "model_error" }); }
    });
  }
  getSnapshot = (): StudentAnalysisSnapshot => this.state;
  subscribe = (listener: () => void): (() => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  private publish(update: Partial<StudentAnalysisSnapshot>): void {
    if (this.disposed) return;
    this.state = Object.freeze({ ...this.state, ...update });
    for (const listener of this.listeners) { try { listener(); } catch { /* A view cannot grant ownership. */ } }
  }
  private matches(f: Flight): boolean {
    const now = authoritySnapshot(this.options.currentAuthority);
    return now !== null && now.epoch === f.authority.epoch && own(now.owner, f.authority.owner) && sameBinding(now.binding, f.authority.binding);
  }
  private current(f: Flight): boolean {
    return !this.disposed && this.flight === f && f.generation === this.generation && !f.abort.signal.aborted && this.matches(f);
  }
  private check(f: Flight): void {
    if (f.abort.signal.aborted) fail(f.reason);
    if (!this.current(f)) fail("stale_authority");
  }
  private boundary<T>(f: Flight, action: () => T | Promise<T>, timeoutMs: number | null = this.options.analysisTimeoutMs, onTimeout?: () => void): Promise<T> {
    this.check(f);
    return new Promise<T>((resolve, reject) => {
      let settled = false, deadline: unknown = null;
      const detach = () => { f.abort.signal.removeEventListener("abort", abort); if (deadline !== null) { try { this.options.timer.clear(deadline); } catch { /* Cleanup cannot hide the terminal outcome. */ } } };
      const abort = () => { if (settled) return; settled = true; detach(); reject(new StudentAnalysisError(f.reason)); };
      f.abort.signal.addEventListener("abort", abort, { once: true });
      if (f.abort.signal.aborted) { abort(); return; }
      if (timeoutMs !== null) deadline = this.options.timer.set(() => {
        if (settled) return; settled = true; detach();
        try { onTimeout?.(); } catch { /* Timeout still settles the pipeline. */ }
        reject(new StudentAnalysisError("resource_limit"));
      }, timeoutMs);
      Promise.resolve().then(() => { if (settled) throw new StudentAnalysisError("resource_limit"); this.check(f); return action(); }).then(value => {
        if (settled) return; settled = true; detach();
        try { this.check(f); resolve(value); } catch (error) { reject(error); }
      }, error => { if (settled) return; settled = true; detach(); reject(error); });
    });
  }
  private makeFlight(kind: Flight["kind"], authority: StudentAnalysisAuthority, signal: AbortSignal | undefined,
    work: (f: Flight) => Promise<void>): Flight {
    const task = Promise.resolve().then(() => work(f)).finally(() => {
      try { f.detach(); } catch { /* Settle even if an injected listener remover fails. */ }
      if (this.flight === f) {
        this.flight = null;
        if (!this.disposed && ["preparing", "analyzing"].includes(this.state.phase)) this.publish({ phase: "idle", issue: null });
      }
    });
    const f: Flight = { kind, authority, generation: this.generation, abort: new AbortController(), external: signal, task,
      detach: () => undefined, reason: "cancelled", prepared: false };
    this.flight = f;
    const cancel = () => { f.reason = "cancelled"; f.abort.abort(); this.safeStopModels(); };
    if (signal) { signal.addEventListener("abort", cancel, { once: true }); f.detach = () => signal.removeEventListener("abort", cancel); if (signal.aborted) cancel(); }
    return f;
  }
  prepare(signal?: AbortSignal): Promise<boolean> {
    if (this.disposed || this.stopping || signal?.aborted) return Promise.resolve(false);
    if (this.flight) {
      const flight = this.flight;
      return flight.kind === "prepare" ? flight.task.then(() => this.prepared(flight)) : Promise.resolve(false);
    }
    const authority = authoritySnapshot(this.options.currentAuthority); if (!authority) return Promise.resolve(false);
    let ready = false;
    const f = this.makeFlight("prepare", authority, signal, async flight => {
      try {
        ready = await this.boundary(flight, () => this.options.behavior.prepare(flight.abort.signal), null);
        this.check(flight);
        const behavior = behaviorSnapshot(this.options.behavior);
        ready = ready && behavior.phase === "ready";
        this.check(flight); flight.prepared = ready;
        this.publish({ phase: ready ? "ready" : "error", issue: ready ? null : behavior.issue ?? "model_unavailable", behavior });
      } catch {
        if (this.current(flight)) this.publish({ phase: "error", issue: "model_error" });
      }
    });
    this.publish({ phase: "preparing", issue: null });
    return f.task.then(() => this.prepared(f));
  }
  private prepared(f: Flight): boolean {
    return f.prepared && !this.disposed && !f.abort.signal.aborted && f.generation === this.generation && this.matches(f);
  }
  consume(raw: ProducedCapture, signal: AbortSignal, remainingProcessingMs?: () => number): Promise<void> {
    if (this.disposed || this.stopping || signal.aborted) return Promise.resolve();
    if (this.flight) return Promise.reject(new StudentAnalysisError("resource_limit"));
    const authority = authoritySnapshot(this.options.currentAuthority); if (!authority) return Promise.reject(new StudentAnalysisError("stale_authority"));
    let produced: ProducedCapture;
    try { produced = pinProduced(raw, authority); } catch { return Promise.reject(new StudentAnalysisError("invalid_input")); }
    const behavior = behaviorSnapshot(this.options.behavior);
    const f = this.makeFlight("consume", authority, signal, flight => this.execute(flight, produced, behavior, remainingProcessingMs));
    this.publish({ phase: "analyzing", issue: null, focusStatus: "unavailable" });
    return f.task;
  }
  private async enqueue(f: Flight, kind: DeliveryKind, body: unknown, produced?: ProducedCapture, model: ModelProvenance | null = null): Promise<"enqueued" | "duplicate"> {
    let result;
    try { result = await this.boundary(f, () => produced && this.options.store.enqueueProduced
      ? this.options.store.enqueueProduced(f.authority.owner, produced, model) : this.options.store.enqueue(kind, f.authority.owner, body)); }
    catch (error) { this.check(f); throw persistenceError(error); }
    try {
      if (!result || !["enqueued", "duplicate"].includes(result.status) || !result.entry || result.entry.kind !== kind
        || !own(result.entry.owner, f.authority.owner) || canonical(captureJsonSnapshot(result.entry.body)) !== canonical(body)) fail("delivery_queue_failed");
    } catch { return fail("delivery_queue_failed"); }
    return result.status;
  }
  private async existing(f: Flight, captureId: string): Promise<ObservationEnvelope | null> {
    if (this.options.store.findAnalysis) {
      try {
        const result = await this.boundary(f, () => this.options.store.findAnalysis!(f.authority.owner, captureId));
        if (result === null) return null;
        const checked = validateObservationEnvelope(captureJsonSnapshot(result));
        if (!checked.ok || !sameOwner(checked.value.scope, f.authority.owner) || checked.value.submission.captureId !== captureId
          || checked.value.submission.analysisRevision !== 1) return fail("delivery_queue_failed");
        return checked.value;
      } catch { this.check(f); return fail("delivery_queue_failed"); }
    }
    let entries: readonly DeliveryEntry[];
    try { entries = await this.boundary(f, () => this.options.store.list ? this.options.store.list(f.authority.owner) : fail("delivery_queue_failed")); }
    catch { this.check(f); return fail("delivery_queue_failed"); }
    if (!Array.isArray(entries)) return fail("delivery_queue_failed");
    for (const entry of entries) {
      if (!entry || !own(entry.owner, f.authority.owner)) return fail("delivery_queue_failed");
      if (entry.kind !== "analysis") continue;
      const checked = validateObservationEnvelope(captureJsonSnapshot(entry.body));
      if (!checked.ok || !sameOwner(checked.value.scope, f.authority.owner)) return fail("delivery_queue_failed");
      if (checked.value.submission.captureId === captureId && checked.value.submission.analysisRevision === 1) return captureJsonSnapshot(checked.value) as ObservationEnvelope;
    }
    return null;
  }
  private async execute(f: Flight, produced: ProducedCapture, { model, issue }: BehaviorModelSnapshot,
    remainingProcessingMs?: () => number): Promise<void> {
    const inferenceTimeout = () => {
      if (!remainingProcessingMs) return this.options.analysisTimeoutMs;
      // Leave part of the current producer budget for recording the inference outcome.
      const usable = Math.floor(remainingProcessingMs() * 0.75);
      if (!Number.isSafeInteger(usable) || usable < 1) return fail("resource_limit");
      return Math.min(this.options.analysisTimeoutMs, usable);
    };
    try {
      const captureForQueue = this.options.omitRawPhotoReferences && !this.options.store.enqueueProduced
        ? { ...produced.capture, imageRef: null }
        : produced.capture;
      const captureQueued = await this.enqueue(f, "capture", captureForQueue, produced, model);
      this.check(f);
      try { if (captureQueued === "enqueued") this.options.onCaptureQueued?.(produced); } catch { /* A notification error cannot erase an already queued capture or A result. */ }
      this.check(f);
      const previous = await this.existing(f, produced.capture.captureId);
      this.check(f);
      if (previous) { this.publish({ phase: "ready", issue: null }); return; }
      if (!model) {
        if (this.options.store.markUnavailable) await this.boundary(f, () => this.options.store.markUnavailable!(f.authority.owner, produced.capture.captureId, issue ?? "model_unavailable"));
        this.publish({ phase: "error", issue: issue ?? "model_unavailable" }); return;
      }
      let factors: FiveFactorObservation | null = null, reason: ObservationFailureReason | null = null;
      const bytes = await this.boundary(f, () => Blob.prototype.arrayBuffer.call(produced.image));
      const digest = await this.boundary(f, () => crypto.subtle.digest("SHA-256", bytes));
      const hash = Array.from(new Uint8Array(digest), n => n.toString(16).padStart(2, "0")).join("");
      const imageValid = produced.capture.imageRef !== null && hash === produced.capture.imageRef.contentHash && produced.image.size > 0
        && ["image/jpeg", "image/png", "image/webp"].includes(produced.image.type);
      if (!imageValid) reason = "unsupported_input";
      else try {
        const result = captureJsonSnapshot(await this.boundary(f, () => this.options.behavior.analyze(produced.capture.captureId, produced.image, f.abort.signal), inferenceTimeout(), () => this.options.behavior.stop()));
        if (!exact(result, ["captureId", "status", "model", result && typeof result === "object" && "status" in result && result.status === "success" ? "factors" : "reason"])
          || result.captureId !== produced.capture.captureId || !isModelProvenance(result.model) || !modelEqual(result.model, model)) throw new Error();
        if (result.status === "success" && isFiveFactorObservation(result.factors)) factors = captureJsonSnapshot(result.factors) as FiveFactorObservation;
        else if (result.status === "failed" && failures.has(result.reason as ObservationFailureReason)) reason = result.reason as ObservationFailureReason;
        else throw new Error();
      } catch (error) { this.check(f); reason = modelFailure(error); }
      let focus = unavailableFocus(produced.capture.captureId, "not_run", imageValid ? "model_unavailable" : "unsupported_input");
      if (this.options.focus && imageValid) try {
        const result = validateFocusObservation(captureJsonSnapshot(await this.boundary(f, () => this.options.focus!.analyze(produced.capture.captureId, produced.image, factors, f.abort.signal), inferenceTimeout(), () => this.options.focus?.stop())));
        if (!result.ok || result.value.captureId !== produced.capture.captureId) throw new Error();
        focus = result.value;
      } catch (error) { this.check(f); focus = unavailableFocus(produced.capture.captureId, "failed", modelFailure(error)); }
      this.check(f);
      const observationId = this.options.nextId(), analyzedAt = new Date(this.options.timer.now()).toISOString();
      if (!id(observationId) || !isServiceInstant(analyzedAt)) fail("invalid_input");
      const checked = validateObservationEnvelope(captureJsonSnapshot({ scope: { facilityId: f.authority.owner.facilityId,
        studentId: f.authority.owner.studentId, deviceId: f.authority.owner.deviceId }, submission: {
        schemaVersion: 1, observationId, captureId: produced.capture.captureId, analysisRevision: 1, analyzedAt,
        inferenceStatus: factors ? "success" : "failed", factors, failureReason: factors ? null : reason ?? "model_error", model, focus } }));
      if (!checked.ok) throw new StudentAnalysisError("model_error");
      const queued = await this.enqueue(f, "analysis", captureJsonSnapshot(checked.value));
      this.check(f);
      if (queued === "enqueued") {
        try { this.options.onObservation?.(checked.value, produced.capture); }
        catch { /* An observer cannot change the stored result. */ }
      }
      this.check(f);
      this.publish({ phase: reason ? "error" : "ready", issue: reason ? reason === "unsupported_input" ? "unsupported_input" : "model_error" : null,
        analysisQueued: this.state.analysisQueued + (queued === "enqueued" ? 1 : 0), focusStatus: focus.status === "success" ? "available" : "unavailable" });
    } catch (error) {
      const code = error instanceof StudentAnalysisError ? error.code : "model_error";
      if (this.current(f)) {
        this.publish({ phase: "error", issue: code });
      }
      if (!["cancelled", "stale_authority"].includes(code)) throw new StudentAnalysisError(code);
    }
  }
  private safeStopModels(): void {
    try { this.options.behavior.stop(); } catch { /* Continue releasing B. */ }
    try { this.options.focus?.stop(); } catch { /* Model errors never grant authority. */ }
  }
  stop(): void {
    if (this.disposed || this.stopping) return;
    this.stopping = true;
    try {
      this.generation++; const f = this.flight; this.flight = null; if (f) { f.reason = "cancelled"; f.abort.abort(); }
      this.safeStopModels(); this.publish({ phase: "idle", issue: null, focusStatus: "unavailable" });
    } finally { this.stopping = false; }
  }
  destroy(): void {
    if (this.disposed) return;
    this.disposed = true; this.generation++; const f = this.flight; this.flight = null; if (f) { f.reason = "cancelled"; f.abort.abort(); }
    try { this.unsubscribe(); } catch { /* Continue disposing owned runners. */ }
    try { this.options.behavior.destroy(); } catch { /* Continue disposing B. */ }
    try { this.options.focus?.destroy(); } catch { /* No lingering next operation. */ }
    this.state = Object.freeze({ ...this.state, phase: "destroyed", issue: null, focusStatus: "unavailable" }); this.listeners.clear();
  }
}
