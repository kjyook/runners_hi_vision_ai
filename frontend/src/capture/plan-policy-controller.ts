import {
  isServiceId, isServiceInstant, validateCaptureStreamBinding, validateCapturePlanPolicyRequest, validateCapturePlanPolicyResult,
  type CaptureStreamBinding, type CapturePlanPolicyRequest, type CapturePlanPolicyReceipt,
} from "@runners-high/contracts";
import { isCaptureBinding } from "../../lib/capture/policy.ts";
import type { CaptureClientSample, CaptureTimeSource } from "../../lib/capture/capture-time.ts";
import type { CaptureProtocolAuthority } from "./protocol-controller.ts";
import type { CapturePlanPolicyTransport } from "./plan-policy-transport.ts";
import { captureJsonSnapshot } from "./transport.ts";

export interface CapturePlanPolicySnapshot {
  readonly phase: "idle" | "preparing" | "ready" | "uncertain" | "blocked" | "destroyed";
  readonly policy: CapturePlanPolicyReceipt | null;
  readonly pending: boolean;
  readonly issue: string | null;
}
export interface CapturePlanPolicyControllerOptions {
  readonly transport: CapturePlanPolicyTransport;
  readonly timeSource: Pick<CaptureTimeSource, "sample">;
  readonly currentAuthority: () => CaptureProtocolAuthority | null;
  readonly currentStream: () => CaptureStreamBinding | null;
  readonly nextId: () => string;
}
interface Context { readonly authority: CaptureProtocolAuthority; readonly stream: CaptureStreamBinding }
const bindingKeys = ["facilityId", "studentId", "deviceId", "sessionId", "sessionRevision", "clientInstanceId"] as const;
const receiptKeys = [...bindingKeys, "captureStreamId", "bindingRevision"] as const;
const bounded = (n: unknown): n is number => typeof n === "number" && Number.isFinite(n) && n >= 0 && n <= Number.MAX_SAFE_INTEGER;
const equal = (a: Context | null, b: Context | null): boolean => a === null || b === null ? a === b
  : a.authority.accountId === b.authority.accountId && a.authority.epoch === b.authority.epoch
    && bindingKeys.every(key => a.authority.binding[key] === b.authority.binding[key])
    && (Object.keys(a.stream) as (keyof CaptureStreamBinding)[]).every(key => a.stream[key] === b.stream[key]);
const initial: CapturePlanPolicySnapshot = Object.freeze({ phase: "idle", policy: null, pending: false, issue: null });

/** Readiness only: this neither starts capture nor reconstructs durable lifecycle events. */
export class CapturePlanPolicyController {
  private state: CapturePlanPolicySnapshot = initial;
  private readonly listeners = new Set<() => void>();
  private readonly usedIds = new Set<string>();
  private context: Context | null = null;
  private pending: CapturePlanPolicyRequest | null = null;
  private policy: CapturePlanPolicyReceipt | null = null;
  private deadline = 0;
  private lastSample: CaptureClientSample | null = null;
  private generation = 0;
  private running: Promise<boolean> | null = null;
  private abort: AbortController | null = null;
  private destroyed = false;
  constructor(private readonly options: CapturePlanPolicyControllerOptions) {
    if (!options || !options.transport || !options.timeSource
      || ![options.transport.prepare, options.transport.cancelPending, options.timeSource.sample,
        options.currentAuthority, options.currentStream, options.nextId].every(value => typeof value === "function"))
      throw new Error("invalid_capture_plan_policy_options");
  }
  getSnapshot = (): CapturePlanPolicySnapshot => this.state;
  subscribe = (listener: () => void): (() => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  private publish(phase: CapturePlanPolicySnapshot["phase"], issue: string | null = null): void {
    this.state = Object.freeze({ phase, policy: this.policy, pending: this.pending !== null, issue });
    for (const listener of this.listeners) { try { listener(); } catch { /* Rendering does not own preparation. */ } }
  }
  private readContext(): Context | null {
    try {
      const a = captureJsonSnapshot(this.options.currentAuthority()) as CaptureProtocolAuthority | null;
      if (!a || Reflect.ownKeys(a).length !== 3 || !Object.hasOwn(a, "epoch") || !Object.hasOwn(a, "accountId") || !Object.hasOwn(a, "binding")
        || !isServiceId(a.accountId) || typeof a.epoch !== "string" || !a.epoch.length || a.epoch.length > 256
        || Array.from(a.epoch).some(char => { const code = char.charCodeAt(0); return code <= 31 || (code >= 127 && code <= 159) || code === 0x2028 || code === 0x2029; }) || !isCaptureBinding(a.binding)) return null;
      const checked = validateCaptureStreamBinding(captureJsonSnapshot(this.options.currentStream()));
      if (!checked.ok || !bindingKeys.every(key => checked.value[key] === a.binding[key])) return null;
      return { authority: a, stream: captureJsonSnapshot(checked.value) as CaptureStreamBinding };
    } catch { return null; }
  }
  private clear(phase: CapturePlanPolicySnapshot["phase"], issue: string | null): void {
    const generation = ++this.generation, abort = this.abort;
    this.abort = null; this.running = null; this.pending = null; this.policy = null; this.deadline = 0; this.lastSample = null;
    abort?.abort();
    try { this.options.transport.cancelPending(); } catch { /* Clear local capabilities regardless. */ }
    if (this.generation === generation) this.publish(phase, issue);
  }
  private sync(): boolean {
    const generation = this.generation, current = this.readContext();
    if (this.destroyed || generation !== this.generation) return false;
    if (!equal(this.context, current)) {
      const empty = this.context === null && this.pending === null && this.policy === null && this.running === null;
      this.context = current;
      if (!empty) this.clear("idle", current ? "authority_changed" : "stream_unavailable");
    }
    return current !== null;
  }
  private valid(generation: number): boolean {
    if (this.destroyed || this.generation !== generation) return false;
    const current = this.readContext();
    if (this.destroyed || this.generation !== generation) return false;
    if (!equal(this.context, current)) { this.sync(); return false; }
    return this.context !== null;
  }
  private sample(generation: number): CaptureClientSample | null {
    if (!this.valid(generation)) return null;
    let value: CaptureClientSample;
    try { value = captureJsonSnapshot(this.options.timeSource.sample()) as CaptureClientSample; }
    catch { throw new Error("clock_invalid"); }
    if (!value || typeof value !== "object" || Reflect.ownKeys(value).length !== 3
      || !Object.hasOwn(value, "wallAt") || !Object.hasOwn(value, "generation") || !Object.hasOwn(value, "monotonicMs")
      || !isServiceInstant(value.wallAt) || !isServiceId(value.generation) || /[^A-Za-z0-9_-]/.test(value.generation)
      || !bounded(value.monotonicMs)) throw new Error("clock_invalid");
    if (this.lastSample && (this.lastSample.generation !== value.generation || value.monotonicMs < this.lastSample.monotonicMs))
      throw new Error("clock_discontinuity");
    if (!this.valid(generation)) return null;
    this.lastSample = value; return value;
  }
  refresh(): void {
    if (this.destroyed || !this.sync()) return;
    const generation = this.generation;
    try {
      const sample = this.sample(generation);
      if (sample && this.policy && sample.monotonicMs >= this.deadline) this.clear("blocked", "policy_expired");
    } catch (error) {
      if (this.valid(generation)) this.clear("blocked", error instanceof Error && error.message === "clock_discontinuity" ? error.message : "clock_invalid");
    }
  }
  activePolicy(): CapturePlanPolicyReceipt | null {
    this.refresh();
    return this.state.phase === "ready" && this.valid(this.generation) ? this.policy : null;
  }
  private begin(retryOnly: boolean): Promise<boolean> {
    if (this.destroyed || (retryOnly && !this.pending)) return Promise.resolve(false);
    if (!this.sync()) { if (!retryOnly && !this.destroyed) this.publish("blocked", "stream_unavailable"); return Promise.resolve(false); }
    const generation = this.generation;
    this.refresh();
    if (!this.valid(generation) || (retryOnly && !this.pending)) return Promise.resolve(false);
    if (this.running) return this.running;
    if (this.policy && this.state.phase === "ready") return Promise.resolve(true);
    const task = Promise.resolve().then(() => this.run(generation)).finally(() => { if (this.running === task) this.running = null; });
    this.running = task; return task;
  }
  prepare(): Promise<boolean> { return this.begin(false); }
  retry(): Promise<boolean> { return this.begin(true); }
  destroy(): void {
    if (this.destroyed) return;
    this.destroyed = true; this.context = null; this.clear("destroyed", null); this.listeners.clear();
  }
  private terminal(issue: string): false { this.pending = null; this.policy = null; this.publish("blocked", issue); return false; }
  private uncertain(issue: string): false { this.policy = null; this.publish("uncertain", issue); return false; }
  private async run(generation: number): Promise<boolean> {
    if (!this.valid(generation) || !this.context) return false;
    this.abort = new AbortController(); const signal = this.abort.signal;
    try {
      if (!this.pending) {
        const { facilityId, studentId, deviceId, captureStreamId } = this.context.stream;
        const requestId = this.options.nextId();
        if (!this.valid(generation)) return false;
        if (this.usedIds.has(requestId)) throw new Error("invalid_input");
        const checked = validateCapturePlanPolicyRequest({ schemaVersion: 1, requestId, facilityId, studentId, deviceId, captureStreamId });
        if (!checked.ok) throw new Error("invalid_input");
        this.usedIds.add(requestId); this.pending = checked.value;
      }
      const request = this.pending;
      const sent = this.sample(generation); if (!sent) return false;
      this.publish("preparing");
      if (!this.valid(generation)) return false;
      const raw = await this.options.transport.prepare(request, signal);
      const now = this.sample(generation); if (!now || !this.context) return false;
      const checked = validateCapturePlanPolicyResult(raw);
      if (!this.valid(generation)) return false;
      if (!checked.ok || checked.value.requestId !== request.requestId) return this.uncertain("invalid_response");
      const result = checked.value;
      if (result.status === "retryable_error") return this.uncertain(result.reason);
      if (result.status !== "ready") return this.terminal(result.reason);
      const { stream } = this.context;
      if (!receiptKeys.every(key => result.policy[key] === stream[key]) || result.policy.issuedAt < stream.issuedAt)
        return this.uncertain("invalid_response");
      if (!result.usable) return this.terminal("policy_unusable");
      const remaining = Math.min(Date.parse(result.policy.validUntil), Date.parse(stream.validUntil)) - Date.parse(result.observedAt);
      const end = sent.monotonicMs + remaining;
      if (!Number.isSafeInteger(remaining) || remaining <= 0) return this.terminal("policy_expired");
      if (!bounded(end)) throw new Error("clock_invalid");
      if (now.monotonicMs >= end) return this.terminal("policy_expired");
      this.pending = null; this.policy = result.policy; this.deadline = end; this.publish("ready");
      return this.activePolicy() !== null;
    } catch (error) {
      if (!this.valid(generation)) return false;
      const code = error instanceof Error ? error.message : "network_error";
      if (code === "clock_invalid" || code === "clock_discontinuity") { this.clear("blocked", code); return false; }
      if (["invalid_input", "unauthenticated", "forbidden", "device_denied", "invalid_payload", "csrf_rejected"].includes(code)) return this.terminal(code);
      return this.uncertain(["timeout", "aborted", "invalid_response", "temporarily_unavailable", "network_error"].includes(code) ? code : "network_error");
    } finally { if (generation === this.generation) this.abort = null; }
  }
}
