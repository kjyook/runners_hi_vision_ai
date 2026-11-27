import {
  isServiceId, validateCaptureSubmission, validateObservationEnvelope,
  validateCaptureIntakeResult, validateObservationIntakeResult, validateCapturePlanEventSubmission, validateCapturePlanEventResult,
  type CaptureSubmission, type ObservationEnvelope, type CapturePlanEventReceipt, type CapturePlanEventSubmission,
} from "@runners-high/contracts";
import { keyFor } from "./delivery-store.ts";
import { CookieJsonError } from "../shared/cookie-json.ts";
import {
  captureJsonSnapshot, captureReceiptMatches, analysisReceiptMatches, planReceiptMatches, type CaptureApiTransport,
} from "./transport.ts";
import type {
  CaptureAcknowledgement, DeliveryStore, DeliveryGrant, DeliveryOwner, DeliveryTimer, DeliveryEntry,
  DeliveryCompletion, DeliveryReason, DeliveryDispatcherSnapshot,
} from "./delivery-types.ts";

export interface DeliveryDispatcherOptions {
  readonly store: DeliveryStore;
  readonly transport: CaptureApiTransport;
  readonly currentGrant: () => DeliveryGrant | null;
  readonly nextLeaseToken: () => string;
  readonly timer: DeliveryTimer;
  readonly pollMs: number;
  readonly onCaptureAcknowledged?: (event: CaptureAcknowledgement) => void;
  readonly onPlanAcknowledged?: (grant: DeliveryGrant, receipt: CapturePlanEventReceipt) => void;
}
interface Attempt { readonly grant: DeliveryGrant; readonly generation: number; readonly abort: AbortController }
const ownerFields = ["accountId", "facilityId", "studentId", "deviceId"] as const;
const states = ["queued", "sending", "acknowledged", "failed", "expired"];
const rowFields = ["key", "kind", "owner", "body", "revision", "createdAt", "updatedAt", "expiresAt", "payloadBytes", "attempts",
  "nextAttemptAt", "state", "leaseToken", "leaseUntil", "lastError", "acknowledgedAt", "receipt"];
const empty = { queued: 0, acknowledged: 0, failed: 0, expired: 0 } as const;
const storeCodes = ["capacity_exceeded", "invalid_input", "content_conflict", "store_unavailable", "store_blocked", "store_closed",
  "store_corrupt", "schema_mismatch", "lease_conflict", "invalid_receipt", "clock_invalid", "unsupported"];
const securityCodes = ["unauthenticated", "unauthorized", "forbidden", "device_denied", "device_unverified", "device_scope_mismatch",
  "csrf_rejected", "untrusted_context", "invalid_request", "stale_context", "session_not_started", "session_expired", "session_revoked",
  "account_disabled", "facility_unavailable", "student_inactive"];
function record(value: unknown): value is Record<string, unknown> { return typeof value === "object" && value !== null && !Array.isArray(value); }
function exact(value: Record<string, unknown>, keys: readonly string[]): boolean {
  return Reflect.ownKeys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key));
}
function owner(value: unknown): value is DeliveryOwner {
  return record(value) && exact(value, ownerFields) && ownerFields.every(key => isServiceId(value[key]));
}
function sameOwner(first: DeliveryOwner, second: DeliveryOwner): boolean { return ownerFields.every(key => first[key] === second[key]); }
function sameGrant(first: DeliveryGrant | null, second: DeliveryGrant | null): boolean {
  return first === null || second === null ? first === second : first.epoch === second.epoch && sameOwner(first.owner, second.owner);
}
function grantKey(value: DeliveryGrant): string { return JSON.stringify([value.epoch, ...ownerFields.map(key => value.owner[key])]); }
function badStore(): Error { return Object.assign(new Error("store_corrupt"), { code: "store_corrupt" }); }
function safeStoreCode(error: unknown): string {
  if (typeof error === "object" && error !== null) {
    const descriptor = Object.getOwnPropertyDescriptor(error, "code");
    if (descriptor && "value" in descriptor && typeof descriptor.value === "string" && storeCodes.includes(descriptor.value)) return descriptor.value;
  }
  return "store_unavailable";
}

/** One leased metadata row at a time. It never owns photo retention or a store connection's lifetime. */
export class DeliveryDispatcher {
  private readonly options: DeliveryDispatcherOptions;
  private state: DeliveryDispatcherSnapshot = Object.freeze({ phase: "idle", issue: null, ...empty });
  private readonly listeners = new Set<() => void>();
  private readonly blocked = new Map<string, string>();
  private grant: DeliveryGrant | null = null;
  private generation = 0;
  private stopped = false;
  private timer: unknown = null;
  private flight: Promise<void> | null = null;
  private flightGeneration: number | null = null;
  private abort: AbortController | null = null;
  private again = false;
  constructor(options: DeliveryDispatcherOptions) {
    if (!options || !options.store || !options.transport || !options.timer || typeof options.currentGrant !== "function"
      || typeof options.nextLeaseToken !== "function" || !Number.isSafeInteger(options.pollMs) || options.pollMs < 1 || options.pollMs > 2_147_483_647
      || [options.store.claim, options.store.settle, options.store.list, options.transport.capture, options.transport.analysis,
        options.transport.cancelPending, options.timer.now, options.timer.set, options.timer.clear].some(value => typeof value !== "function"))
      throw new Error("invalid_delivery_dispatcher_options");
    this.options = { ...options };
  }
  getSnapshot = (): DeliveryDispatcherSnapshot => this.state;
  subscribe = (listener: () => void): (() => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  private publish(next: Partial<DeliveryDispatcherSnapshot>): void {
    const value = Object.freeze({ ...this.state, ...next });
    if (Object.keys(value).every(key => value[key as keyof typeof value] === this.state[key as keyof DeliveryDispatcherSnapshot])) return;
    this.state = value;
    for (const listener of this.listeners) { try { listener(); } catch { /* A view cannot interrupt lease cleanup. */ } }
  }
  private readGrant(): DeliveryGrant | null {
    const raw = this.options.currentGrant();
    if (raw === null) return null;
    const value = captureJsonSnapshot(raw);
    if (!record(value) || !exact(value, ["owner", "epoch"]) || !owner(value.owner) || typeof value.epoch !== "string"
      || value.epoch.length < 1 || value.epoch.length > 256
      || Array.from(value.epoch).some(char => { const code = char.charCodeAt(0); return code <= 31 || code >= 127 && code <= 159 || code === 0x2028 || code === 0x2029; }))
      throw new Error("invalid_grant");
    return value as unknown as DeliveryGrant;
  }
  private clearTimer(): void { if (this.timer !== null) { this.options.timer.clear(this.timer); this.timer = null; } }
  private synchronize(): void {
    const next = this.readGrant();
    if (sameGrant(next, this.grant)) return;
    this.generation++; this.clearTimer();
    const active = this.abort !== null;
    this.abort?.abort();
    if (active) try { this.options.transport.cancelPending(); } catch { /* Generation checks still prevent a late ACK. */ }
    this.grant = next;
    this.again = next !== null;
    const issue = next === null ? null : this.blocked.get(grantKey(next)) ?? null;
    this.publish({ phase: issue ? "blocked" : "idle", issue, ...empty });
  }
  private current(attempt: Attempt): boolean {
    if (this.stopped || attempt.abort.signal.aborted || attempt.generation !== this.generation) return false;
    this.synchronize();
    return !this.stopped && !attempt.abort.signal.aborted && attempt.generation === this.generation && sameGrant(attempt.grant, this.grant);
  }
  refresh(): void { if (!this.stopped) void this.flush(); }
  flush(): Promise<void> {
    if (this.stopped) return Promise.resolve();
    try { this.synchronize(); }
    catch { this.pauseInvalidGrant(); return Promise.resolve(); }
    if (this.flight) {
      if (this.grant !== null && this.flightGeneration !== this.generation) this.again = true;
      return this.flight;
    }
    this.clearTimer();
    if (this.grant === null) { this.publish({ phase: "idle", issue: null, ...empty }); return Promise.resolve(); }
    const blocked = this.blocked.get(grantKey(this.grant));
    if (blocked) { this.publish({ phase: "blocked", issue: blocked }); return Promise.resolve(); }
    this.again = false;
    const attempt: Attempt = { grant: this.grant, generation: this.generation, abort: new AbortController() };
    this.abort = attempt.abort; this.flightGeneration = attempt.generation;
    const task = Promise.resolve().then(() => this.drain(attempt)).catch(error => {
      try { if (this.current(attempt)) this.publish({ phase: "error", issue: safeStoreCode(error) }); }
      catch { this.pauseInvalidGrant(); }
    }).finally(() => {
      if (this.flight !== task) return;
      this.flight = null; this.flightGeneration = null;
      if (this.abort === attempt.abort) this.abort = null;
      if (this.again && !this.stopped) { this.again = false; void this.flush(); }
    });
    this.flight = task;
    return task;
  }
  private pauseInvalidGrant(): void {
    this.generation++; this.grant = null; this.again = false; this.clearTimer(); this.abort?.abort();
    try { this.options.transport.cancelPending(); } catch { /* No authority means no further dispatch. */ }
    this.publish({ phase: "error", issue: "invalid_input", ...empty });
  }
  private checkedRow(raw: unknown, expectedOwner: DeliveryOwner): DeliveryEntry {
    const value = captureJsonSnapshot(raw);
    if (!record(value) || !exact(value, rowFields) || !owner(value.owner) || !sameOwner(value.owner, expectedOwner) || !states.includes(value.state as string)
      || !Number.isSafeInteger(value.revision) || (value.revision as number) < 1 || !["capture", "analysis", "plan"].includes(value.kind as string)) throw badStore();
    if (["createdAt", "updatedAt", "expiresAt", "nextAttemptAt", "payloadBytes", "attempts"].some(key => !Number.isSafeInteger(value[key]))
      || (value.payloadBytes as number) < 1 || (value.attempts as number) < 0 || (value.updatedAt as number) < (value.createdAt as number)
      || (value.expiresAt as number) <= (value.createdAt as number)
      || (value.lastError !== null && typeof value.lastError !== "string")) throw badStore();
    if (value.state === "sending" ? !isServiceId(value.leaseToken) || !Number.isSafeInteger(value.leaseUntil)
      || (value.leaseUntil as number) <= (value.updatedAt as number) || (value.leaseUntil as number) > (value.expiresAt as number)
      : value.leaseToken !== null || value.leaseUntil !== null) throw badStore();
    if (value.state === "acknowledged" ? !Number.isSafeInteger(value.acknowledgedAt) : value.acknowledgedAt !== null || value.receipt !== null) throw badStore();
    const checked = value.kind === "capture" ? validateCaptureSubmission(value.body)
      : value.kind === "analysis" ? validateObservationEnvelope(value.body) : validateCapturePlanEventSubmission(value.body);
    if (!checked.ok) throw badStore();
    const scope = value.kind === "analysis" ? (checked.value as ObservationEnvelope).scope : checked.value as CaptureSubmission | CapturePlanEventSubmission;
    if (["facilityId", "studentId", "deviceId"].some(key => scope[key as keyof typeof scope] !== expectedOwner[key as keyof DeliveryOwner])) throw badStore();
    if (value.key !== keyFor(value.kind as DeliveryEntry["kind"], expectedOwner, checked.value)) throw badStore();
    if (value.state === "acknowledged") {
      try { this.checkedReceipt(value as unknown as DeliveryEntry, value.receipt); } catch { throw badStore(); }
    }
    return value as unknown as DeliveryEntry;
  }
  private checkedReceipt(entry: DeliveryEntry, raw: unknown): unknown {
    try {
      const value = captureJsonSnapshot(raw);
      if (entry.kind === "capture") {
        const checked = validateCaptureIntakeResult(value);
        if (checked.ok && captureReceiptMatches(entry.body as CaptureSubmission, checked.value)) return checked.value;
      } else if (entry.kind === "plan") {
        const checked = validateCapturePlanEventResult(value);
        if (checked.ok && planReceiptMatches(entry.body as CapturePlanEventSubmission, checked.value)) return checked.value;
      } else {
        const checked = validateObservationIntakeResult(value);
        if (checked.ok && analysisReceiptMatches(entry.body as ObservationEnvelope, checked.value)) return checked.value;
      }
    } catch { /* Never send raw response details to a view or durable diagnostic. */ }
    throw new CookieJsonError("invalid_response");
  }
  private async rows(attempt: Attempt): Promise<readonly DeliveryEntry[] | null> {
    if (!this.current(attempt)) return null;
    const values = await this.options.store.list(attempt.grant.owner);
    if (!this.current(attempt)) return null;
    if (!Array.isArray(values)) throw badStore();
    return values.map(value => this.checkedRow(value, attempt.grant.owner));
  }
  private counts(rows: readonly DeliveryEntry[]): Pick<DeliveryDispatcherSnapshot, "queued" | "acknowledged" | "failed" | "expired"> {
    // Active leases are still pending delivery, so the queued count includes sending rows.
    return { queued: rows.filter(row => row.state === "queued" || row.state === "sending").length,
      acknowledged: rows.filter(row => row.state === "acknowledged").length,
      failed: rows.filter(row => row.state === "failed").length, expired: rows.filter(row => row.state === "expired").length };
  }
  private schedule(attempt: Attempt, rows: readonly DeliveryEntry[]): void {
    if (!this.current(attempt) || this.blocked.has(grantKey(attempt.grant))) return;
    const pending = rows.filter(row => row.state === "queued" || row.state === "sending");
    if (!pending.length) return;
    const now = this.options.timer.now();
    if (!Number.isSafeInteger(now)) throw Object.assign(new Error("clock_invalid"), { code: "clock_invalid" });
    let delay = this.options.pollMs;
    for (const row of pending) {
      // A ready analysis may still be waiting for its capture. Keep the capture's earlier wake-up.
      const due = row.state === "sending" ? row.leaseUntil ?? now : row.nextAttemptAt;
      if (due > now) delay = Math.min(delay, due - now);
      if (row.expiresAt > now) delay = Math.min(delay, row.expiresAt - now);
    }
    this.clearTimer();
    this.timer = this.options.timer.set(() => { this.timer = null; if (!this.stopped) void this.flush(); }, delay);
  }
  private failure(error: unknown): { completion: DeliveryCompletion; block: string | null } {
    const code = error instanceof CookieJsonError ? error.code : "network_error";
    if (securityCodes.includes(code)) return { completion: { kind: "retry", reason: code as DeliveryReason }, block: code };
    return { completion: { kind: "retry", reason: code === "timeout" || code === "invalid_response" || code === "aborted" ? code : "dependency_failure" === code || code === "temporarily_unavailable" ? "dependency_failure" : "network_error" }, block: null };
  }
  private async deliver(attempt: Attempt, entry: DeliveryEntry): Promise<{ completion: DeliveryCompletion; block: string | null } | null> {
    try {
      if (!this.current(attempt)) return null;
      const raw = entry.kind === "capture" ? await this.options.transport.capture(entry.body as CaptureSubmission, attempt.abort.signal)
        : entry.kind === "analysis" ? await this.options.transport.analysis(entry.body as ObservationEnvelope, attempt.abort.signal)
        : await this.options.transport.plan?.(entry.body as CapturePlanEventSubmission, attempt.abort.signal);
      if (!this.current(attempt)) return null;
      const value = captureJsonSnapshot(raw);
      const checked = entry.kind === "capture" ? validateCaptureIntakeResult(value)
        : entry.kind === "analysis" ? validateObservationIntakeResult(value) : validateCapturePlanEventResult(value);
      if (!checked.ok) throw new CookieJsonError("invalid_response");
      const result = checked.value;
      if (result.status === "accepted" || result.status === "duplicate") return { completion: { kind: "acknowledged", receipt: this.checkedReceipt(entry, result) }, block: null };
      if (result.status === "conflict" || result.status === "rejected" && result.reason === "invalid_payload")
        return { completion: { kind: "failed", reason: result.reason }, block: null };
      if (result.status === "rejected") return { completion: { kind: "retry", reason: result.reason }, block: result.reason };
      return { completion: { kind: "retry", reason: "dependency_failure" }, block: null };
    } catch (error) { if (!this.current(attempt)) return null; return this.failure(error); }
  }
  private async drain(attempt: Attempt): Promise<void> {
    while (this.current(attempt)) {
      const token = this.options.nextLeaseToken();
      if (!isServiceId(token)) throw Object.assign(new Error("invalid_input"), { code: "invalid_input" });
      const raw = await this.options.store.claim(attempt.grant.owner, token);
      if (!this.current(attempt)) return;
      if (raw === null) {
        const rows = await this.rows(attempt); if (rows === null) return;
        this.publish({ phase: rows.some(row => row.state === "queued" || row.state === "sending") ? "waiting" : "idle", issue: null, ...this.counts(rows) });
        this.schedule(attempt, rows); return;
      }
      const entry = this.checkedRow(raw, attempt.grant.owner);
      if (entry.state !== "sending" || entry.leaseToken !== token) throw badStore();
      const pending = await this.rows(attempt); if (pending === null) return;
      this.publish({ phase: "sending", issue: null, ...this.counts(pending) });
      const outcome = await this.deliver(attempt, entry); if (outcome === null || !this.current(attempt)) return;
      // A settle already started under this grant may commit for its original key. A changed
      // grant after await must never expose that ACK or start another old-owner operation.
      const settled = await this.options.store.settle(entry.key, entry.revision, token, outcome.completion);
      if (!this.current(attempt)) return;
      if (settled && entry.kind === "capture" && outcome.completion.kind === "acknowledged" && this.options.onCaptureAcknowledged) {
        const checked = validateCaptureIntakeResult(outcome.completion.receipt);
        if (checked.ok && (checked.value.status === "accepted" || checked.value.status === "duplicate")) {
          try { this.options.onCaptureAcknowledged(Object.freeze({ kind: "capture", grant: attempt.grant, receipt: checked.value.record })); }
          catch { /* Consumers cannot change the committed metadata ACK. */ }
        }
      }
      if (settled && entry.kind === "plan" && outcome.completion.kind === "acknowledged" && this.options.onPlanAcknowledged) {
        const checked = validateCapturePlanEventResult(outcome.completion.receipt);
        if (checked.ok && (checked.value.status === "accepted" || checked.value.status === "duplicate")) {
          try { this.options.onPlanAcknowledged(attempt.grant, checked.value.receipt); }
          catch { /* The durable receipt remains valid if the caller has already left. */ }
        }
      }
      if (outcome.block !== null) this.blocked.set(grantKey(attempt.grant), outcome.block);
      const rows = await this.rows(attempt); if (rows === null) return;
      if (outcome.block !== null) { this.publish({ phase: "blocked", issue: outcome.block, ...this.counts(rows) }); return; }
      this.publish({ phase: "waiting", issue: settled ? null : "lease_conflict", ...this.counts(rows) });
    }
  }
  stop(): void {
    if (this.stopped) return;
    this.stopped = true; this.generation++; this.grant = null; this.again = false; this.clearTimer(); this.abort?.abort();
    try { this.options.transport.cancelPending(); } catch { /* The terminal generation still rejects late results. */ }
    this.publish({ phase: "stopped", issue: null, ...empty });
  }
}
