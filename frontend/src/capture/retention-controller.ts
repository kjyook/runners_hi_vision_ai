import { isServiceId, isServiceInstant } from "@runners-high/contracts";
import type { AuthController } from "../auth/controller.ts";
import type { StudyWorkspaceController } from "../study/controller.ts";
import { openLocalPhotoIndex } from "../../lib/capture/indexed-db.ts";
import { createLocalPhotoStore } from "../../lib/capture/photo-store.ts";
import { createBrowserCaptureLocks } from "../../lib/capture/browser-locks.ts";
import type { CaptureLocks, CaptureOwner, CleanupPhotoResult, LocalPhotoIndex, LocalPhotoStore, LocalPhotoStorePorts } from "../../lib/capture/types.ts";
import { onPhotoPageReturn } from "../../lib/capture/maintenance.ts";
import type { DeliveryOwner } from "./delivery-types.ts";

export interface PhotoRetentionRuntime {
  readonly now: () => number;
  readonly digestOwner: (owner: DeliveryOwner) => Promise<string>;
  readonly openPhotos: (name: string) => Promise<LocalPhotoIndex & { close(): void }>;
  readonly createLocks: () => CaptureLocks;
  readonly createStore: (ports: LocalPhotoStorePorts) => LocalPhotoStore;
}
export interface PhotoRetentionSnapshot {
  readonly phase: "idle" | "unavailable" | "cleaning" | "ready" | "error" | "destroyed";
  readonly issue: null | "permission_required" | "unsupported" | "cleanup_failed";
  readonly deleted: number;
  readonly missing: number;
  readonly failed: number;
  readonly skipped: number;
}
interface Options {
  readonly auth: Pick<AuthController, "getSnapshot" | "subscribe">;
  readonly study: Pick<StudyWorkspaceController, "getSnapshot" | "subscribe">;
  readonly runtime?: PhotoRetentionRuntime;
}
interface Authority { readonly key: string; readonly owner: DeliveryOwner; readonly photoOwner: CaptureOwner }
interface Flight {
  readonly authority: Authority;
  readonly generation: number;
  readonly abort: AbortController;
  readonly task: Promise<void>;
  index: (LocalPhotoIndex & { close(): void }) | null;
}
const emptyCounts = Object.freeze({ deleted: 0, missing: 0, failed: 0, skipped: 0 });
const id = (value: unknown): value is string => isServiceId(value) && !/[^A-Za-z0-9._:-]/.test(value);
function productionRuntime(): PhotoRetentionRuntime {
  return {
    now: () => Date.now(),
    async digestOwner(owner) {
      const value = new TextEncoder().encode(JSON.stringify([owner.accountId, owner.facilityId, owner.studentId, owner.deviceId]));
      const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", value));
      return Array.from(hash, byte => byte.toString(16).padStart(2, "0")).join("");
    },
    openPhotos: name => openLocalPhotoIndex({ name }),
    createLocks: createBrowserCaptureLocks,
    createStore: createLocalPhotoStore,
  };
}
function failureIssue(error: unknown): PhotoRetentionSnapshot["issue"] {
  // Native exceptions may carry local filesystem details; expose only this finite set.
  try {
    const code = error && typeof error === "object" && "code" in error ? error.code : error instanceof Error ? error.message : null;
    return code === "permission_required" || code === "unsupported" ? code : "cleanup_failed";
  } catch { return "cleanup_failed"; }
}
function counts(results: readonly CleanupPhotoResult[]): Pick<PhotoRetentionSnapshot, "deleted" | "missing" | "failed" | "skipped"> {
  if (!Array.isArray(results)) throw new Error("cleanup_failed");
  const value: { deleted: number; missing: number; failed: number; skipped: number } = { ...emptyCounts };
  const seen = new Set<string>();
  for (const result of results as readonly CleanupPhotoResult[]) {
    if (!result || typeof result !== "object" || !id(result.evidenceId) || seen.has(result.evidenceId)
      || !["deleted", "missing", "failed", "skipped"].includes(result.status)) throw new Error("cleanup_failed");
    seen.add(result.evidenceId); value[result.status]++;
  }
  return value;
}

/** Cleans only the currently authenticated owner's retained originals, independently of capture preparation. */
export class PhotoRetentionController {
  private readonly runtime: PhotoRetentionRuntime;
  private state: PhotoRetentionSnapshot = Object.freeze({ phase: "idle", issue: null, ...emptyCounts });
  private readonly listeners = new Set<() => void>();
  private readonly unsubscribe: (() => void)[] = [];
  private authority: Authority | null = null;
  private lastCheck: { key: string; state: PhotoRetentionSnapshot } | null = null;
  private returnPending = false;
  private generation = 0;
  private flight: Flight | null = null;
  private disposed = false;
  private cleanupOffline: (() => Promise<void>) | null = null;
  constructor(private readonly options: Options) {
    this.runtime = options.runtime ?? productionRuntime();
    try {
      this.unsubscribe.push(options.auth.subscribe(() => this.synchronize()));
      this.unsubscribe.push(options.study.subscribe(() => this.synchronize()));
      this.unsubscribe.push(onPhotoPageReturn(this.resume));
      this.synchronize();
    } catch {
      this.destroy();
      throw new Error("cleanup_failed");
    }
  }
  getSnapshot = (): PhotoRetentionSnapshot => this.state;
  subscribe = (listener: () => void): (() => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  private publish(state: PhotoRetentionSnapshot): void {
    if (this.disposed) return;
    this.state = Object.freeze(state);
    for (const listener of this.listeners) { try { listener(); } catch { /* UI cannot grant filesystem authority. */ } }
  }
  private readAuthority(): Authority | null {
    try {
      const auth = this.options.auth.getSnapshot(), host = this.options.study.getSnapshot(), session = auth.session;
      const now = this.runtime.now();
      if ((typeof navigator !== "undefined" && navigator.onLine === false)
        || auth.phase !== "signed_in" || !session || !Number.isFinite(now)
        || !id(session.accountId) || !isServiceInstant(session.authenticatedAt) || !isServiceInstant(session.expiresAt)
        || Date.parse(session.authenticatedAt) > now || Date.parse(session.expiresAt) <= now
        || ["destroyed", "signed_out", "checking", "no_membership"].includes(host.phase)
        || !id(host.selectedMembershipId)) return null;
      const memberships = host.memberships.filter(m => m.membershipId === host.selectedMembershipId && m.role === "student");
      if (memberships.length !== 1) return null;
      const selected = memberships[0]!;
      if (!id(selected.facilityId) || !id(selected.studentId) || session.memberships.filter(m => m.membershipId === selected.membershipId
        && m.role === "student" && m.facilityId === selected.facilityId && m.studentId === selected.studentId).length !== 1) return null;
      const device = host.connection;
      if (!device || !id(device.deviceId) || device.facilityId !== selected.facilityId || device.studentId !== selected.studentId) return null;
      const photoOwner = Object.freeze({ facilityId: selected.facilityId, studentId: selected.studentId, deviceId: device.deviceId });
      const owner = Object.freeze({ accountId: session.accountId, ...photoOwner });
      return { owner, photoOwner, key: JSON.stringify([session.accountId, session.authenticatedAt, selected.membershipId,
        selected.facilityId, selected.studentId, device.deviceId]) };
    } catch { return null; }
  }
  private current(flight: Flight): boolean {
    return !this.disposed && this.flight === flight && this.generation === flight.generation
      && !flight.abort.signal.aborted && this.readAuthority()?.key === flight.authority.key;
  }
  private close(flight: Flight): void {
    const index = flight.index; flight.index = null;
    try { index?.close(); } catch { /* Closing our own connection must not prevent remaining teardown. */ }
  }
  private cancel(): void {
    const flight = this.flight; this.flight = null;
    if (flight) { flight.abort.abort(); this.close(flight); }
  }
  private synchronize(auto = true): void {
    if (this.disposed) return;
    const next = this.readAuthority();
    if (!next && this.options.auth.getSnapshot().phase === "signed_out") this.lastCheck = null;
    if (next?.key === this.authority?.key && this.state.phase !== "idle") return;
    this.generation++; this.cancel(); this.authority = next;
    if (!next) {
      this.publish({ phase: "unavailable", issue: null, ...emptyCounts });
    } else if (auto) {
      if (!this.returnPending && this.lastCheck?.key === next.key) this.publish(this.lastCheck.state);
      else if (typeof document === "undefined" || document.visibilityState !== "hidden") void this.start(next);
    }
  }
  bindOfflineCleanup(cleanup: () => Promise<void>): () => void {
    this.cleanupOffline = cleanup;
    return () => { if (this.cleanupOffline === cleanup) this.cleanupOffline = null; };
  }
  resume = (): Promise<void> => {
    this.returnPending = true;
    return this.run();
  };
  /** Explicit retry and page-resume entry point; no user permission or network requests. */
  run = (): Promise<void> => {
    if (this.disposed) return Promise.resolve();
    this.synchronize(false);
    if (typeof navigator !== "undefined" && navigator.onLine === false) {
      this.returnPending = false;
      return this.cleanupOffline?.() ?? Promise.resolve();
    }
    const authority = this.authority;
    if (!authority) return Promise.resolve();
    if (this.flight) {
      this.returnPending = false;
      return this.flight.task;
    }
    return this.start(authority);
  };
  private start(authority: Authority): Promise<void> {
    this.lastCheck = null;
    this.returnPending = false;
    const task = Promise.resolve().then(() => this.execute(flight));
    const flight: Flight = { authority, generation: this.generation, abort: new AbortController(), index: null, task };
    this.flight = flight;
    // Install the single-flight owner before notifying reentrant observers.
    this.publish({ phase: "cleaning", issue: null, ...emptyCounts });
    return task;
  }
  private async execute(flight: Flight): Promise<void> {
    let terminal: PhotoRetentionSnapshot | null = null;
    try {
      if (!this.current(flight)) return;
      const hash = await this.runtime.digestOwner(flight.authority.owner);
      if (!this.current(flight)) return;
      if (typeof hash !== "string" || !/^[a-f0-9]{64}$/.test(hash) || hash.length !== 64) throw new Error("cleanup_failed");
      const index = await this.runtime.openPhotos(`rhv-photos-v1-${hash}`);
      flight.index = index;
      if (!this.current(flight)) return;
      const locks = this.runtime.createLocks();
      if (!this.current(flight)) return;
      const store = this.runtime.createStore({ index, locks, clock: { now: () => this.runtime.now() },
        currentOwner: () => this.current(flight) ? flight.authority.photoOwner : null,
        authorizeRequest: async () => false, freeBytes: async () => null });
      if (!this.current(flight)) return;
      const results = await store.cleanup(flight.abort.signal);
      if (!this.current(flight)) return;
      const total = counts(results);
      const issue = total.failed > 0 ? results.some(r => r.status === "failed" && r.reason === "permission_required") ? "permission_required"
        : results.some(r => r.status === "failed" && r.reason === "unsupported") ? "unsupported" : "cleanup_failed" : null;
      terminal = { phase: issue ? "error" : "ready", issue, ...total };
    } catch (error) {
      if (this.current(flight)) terminal = { phase: "error", issue: failureIssue(error), ...emptyCounts };
    } finally {
      this.close(flight);
      const current = this.current(flight);
      if (this.flight === flight) this.flight = null;
      if (current && terminal) {
        this.lastCheck = { key: flight.authority.key, state: terminal };
        this.publish(terminal);
      }
      // Direct reads above also fence expiry/changes even when a host failed to emit an event.
      else if (!this.disposed && this.authority?.key === flight.authority.key && this.readAuthority()?.key !== this.authority.key) this.synchronize();
    }
  }
  destroy(): void {
    if (this.disposed) return;
    this.disposed = true; this.generation++; this.cancel(); this.authority = null; this.cleanupOffline = null;
    for (const remove of this.unsubscribe.splice(0)) { try { remove(); } catch { /* Continue disposing all owned listeners. */ } }
    this.state = Object.freeze({ phase: "destroyed", issue: null, ...emptyCounts });
    for (const listener of this.listeners) { try { listener(); } catch { /* Dispose despite view failures. */ } }
    this.listeners.clear();
  }
}
