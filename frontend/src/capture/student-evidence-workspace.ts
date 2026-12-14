import {
  isServiceRecord, validateCaptureIntakeResult, validateCaptureSubmission,
  validateEvidenceFetchRequest, type CaptureSubmission, type EvidenceFetchRequest,
} from "@runners-high/contracts";
import { isLocalPhotoRecord, sameOwner } from "../../lib/capture/policy.ts";
import type { LocalPhotoIndex, LocalPhotoStore } from "../../lib/capture/types.ts";
import { CookieJsonError } from "../shared/cookie-json.ts";
import type { DeliveryGrant, DeliveryStore } from "./delivery-types.ts";
import { StudentEvidenceController } from "./evidence-controller.ts";
import type { StudentEvidenceTransport } from "./evidence-transport.ts";
import { captureReceiptMatches } from "./transport.ts";

type Outcomes = Awaited<ReturnType<StudentEvidenceController["flush"]>>;
interface WorkspaceResult {
  readonly registered: number;
  readonly stateUpdated: number;
  readonly outcomes: Outcomes;
  readonly registrationDeferred: boolean;
}
interface Options {
  readonly delivery: Pick<DeliveryStore, "list">;
  readonly photos: Pick<LocalPhotoIndex, "list">;
  readonly transport: StudentEvidenceTransport;
  readonly currentGrant: () => DeliveryGrant | null;
  /** Stable across reloads of the same authenticated membership, different after login/owner changes. */
  readonly sessionScope: () => string | null;
  readonly online: () => boolean;
  readonly now: () => number;
  readonly registrationLimit: number;
  /** Tab session storage for one metadata-only unconfirmed upload. */
  readonly pendingStorage: Pick<Storage, "getItem" | "setItem" | "removeItem">;
}
interface Pass {
  readonly grant: DeliveryGrant;
  readonly scope: string;
  readonly abort: AbortController;
  resume: EvidenceFetchRequest | null;
}
const PENDING_KEY = "rhv.student-evidence.pending.v1";
const empty: WorkspaceResult = Object.freeze({
  registered: 0, stateUpdated: 0, outcomes: Object.freeze([]), registrationDeferred: false,
});
function sameRequest(a: EvidenceFetchRequest, b: EvidenceFetchRequest): boolean {
  return a.requestId === b.requestId && a.expectedHash === b.expectedHash && sameOwner(a,b)
    && a.captureId === b.captureId && a.evidenceId === b.evidenceId && a.byteSize === b.byteSize
    && a.mimeType === b.mimeType && a.requestedAt === b.requestedAt && a.expiresAt === b.expiresAt;
}

/** Owner-scoped composition. The workspace owns its schedule, folder and authenticated lifecycle. */
export class StudentEvidenceWorkspace {
  private readonly controller: StudentEvidenceController;
  private active: Pass | null = null;
  private registrationScope: string | null = null;
  private readonly registered = new Map<string, number>();
  private cursor = 0;

  constructor(private readonly options: Options) {
    if (!Number.isSafeInteger(options.registrationLimit) || options.registrationLimit < 1)
      throw new Error("invalid_evidence_registration_limit");
    const transport = options.transport;
    this.controller = new StudentEvidenceController({
      currentGrant: () => this.active && this.current(this.active) ? this.active.grant : null,
      online: options.online,
      now: options.now,
      transport: {
        register: (ref, signal) => transport.register(ref, signal),
        receipt: (request, signal) => transport.receipt(request, signal),
        cancelPending: () => transport.cancelPending(),
        poll: async (owner, signal) => {
          const pass = this.active;
          const requests = await transport.poll(owner, signal);
          const resume = pass?.resume;
          return resume ? requests.filter(request => sameRequest(request,resume)) : requests;
        },
        upload: (request, bytes, signal) => {
          const pass = this.active;
          if (!pass || !this.current(pass) || signal.aborted) throw new CookieJsonError("aborted");
          this.options.pendingStorage.setItem(PENDING_KEY,JSON.stringify({
            scope: pass.scope, accountId: pass.grant.owner.accountId, request,
          }));
          return transport.upload(request,bytes,signal);
        },
      },
    });
  }

  authorizeRequest = (request: EvidenceFetchRequest): Promise<boolean> => this.controller.authorizeRequest(request);

  hasPendingReceipt(): boolean {
    try { return this.options.pendingStorage.getItem(PENDING_KEY) !== null; }
    catch { return false; }
  }

  /** Pause on offline/hidden and preserve metadata for receipt recovery. */
  interrupt(): void {
    this.active?.abort.abort();
    this.controller.interrupt();
  }

  /** Drop old-grant work on logout, membership switch or device disconnect. */
  reset(): void {
    this.active?.abort.abort();
    this.controller.cancelPending();
    try { this.options.pendingStorage.removeItem(PENDING_KEY); }
    catch { /* The next session still requires its own scope and account. */ }
    this.registrationScope = null;
    this.registered.clear();
    this.cursor = 0;
  }

  private current(pass: Pass): boolean {
    const grant = this.options.currentGrant();
    return this.active === pass && !pass.abort.signal.aborted && this.options.online()
      && this.options.sessionScope() === pass.scope && grant !== null
      && grant.epoch === pass.grant.epoch && grant.owner.accountId === pass.grant.owner.accountId
      && sameOwner(grant.owner,pass.grant.owner);
  }

  private pending(pass: Pass): EvidenceFetchRequest | null {
    const value = this.options.pendingStorage.getItem(PENDING_KEY);
    if (value === null) return null;
    try {
      const row: unknown = JSON.parse(value);
      if (isServiceRecord(row) && Object.keys(row).length === 3 && row.scope === pass.scope
          && row.accountId === pass.grant.owner.accountId) {
        const parsed = validateEvidenceFetchRequest(row.request);
        if (parsed.ok && parsed.value.status === "waiting_device" && sameOwner(parsed.value,pass.grant.owner))
          return parsed.value;
      }
    } catch { /* A corrupt record cannot authorize a read or upload. */ }
    this.options.pendingStorage.removeItem(PENDING_KEY);
    return null;
  }

  async tick(store: Pick<LocalPhotoStore, "read">, {
    scanReferences = true, pollRequests = true, recoverReceipt = false,
  } = {}): Promise<WorkspaceResult> {
    if (this.active) {
      if (!this.current(this.active)) this.interrupt();
      return empty;
    }
    const grant = this.options.currentGrant();
    const scope = this.options.sessionScope();
    if (!grant || !scope || !this.options.online()) return empty;
    const pass: Pass = { grant: { owner: { ...grant.owner }, epoch: grant.epoch }, scope,
      abort: new AbortController(), resume: null };
    this.active = pass;
    try {
      const registration = scanReferences ? await this.registerReferences(pass)
        : { registered: 0, stateUpdated: 0, registrationDeferred: false };
      if (!this.current(pass)) return empty;
      if (!pollRequests && !recoverReceipt) return { ...registration, outcomes: empty.outcomes };
      const pending = this.pending(pass);
      if (pending) {
        try {
          const ack = await this.options.transport.receipt(pending,pass.abort.signal);
          if (!this.current(pass)) return empty;
          if (ack) {
            this.controller.cancelPending();
            this.options.pendingStorage.removeItem(PENDING_KEY);
            return { ...registration, outcomes: [{ status: "stored", requestId: pending.requestId, ack }] };
          }
        } catch (error) {
          if (!this.current(pass)) return empty;
          if (!(error instanceof CookieJsonError)) throw error;
          if (error.code === "unavailable" || error.code === "request_unavailable") {
            this.controller.cancelPending();
            this.options.pendingStorage.removeItem(PENDING_KEY);
            return { ...registration, outcomes: [{ status: "unavailable", requestId: pending.requestId }] };
          }
          if (error.status === 403 && error.code !== "csrf_rejected") {
            this.controller.cancelPending();
            this.options.pendingStorage.removeItem(PENDING_KEY);
          }
          throw error;
        }
        // A persisted request ID never authorizes a photo. Only a fresh matching poll can do that.
        pass.resume = pending;
      }
      if (!pollRequests) return { ...registration, outcomes: empty.outcomes };
      const outcomes = await this.controller.flush(store);
      if (!this.current(pass)) return empty;
      const outstanding = this.pending(pass);
      if (outstanding && outcomes.some(outcome => outcome.requestId === outstanding.requestId
          && (outcome.status === "stored" || outcome.status === "unavailable")))
        this.options.pendingStorage.removeItem(PENDING_KEY);
      return { ...registration, outcomes };
    } finally {
      pass.abort.abort();
      this.active = null;
    }
  }

  private async registerReferences(pass: Pass): Promise<Omit<WorkspaceResult, "outcomes">> {
    if (this.registrationScope !== pass.scope) {
      this.registrationScope = pass.scope;
      this.registered.clear();
      this.cursor = 0;
    }
    const result = { registered: 0, stateUpdated: 0, registrationDeferred: false };
    let attempted = 0;
    try {
      const entries = await this.options.delivery.list(pass.grant.owner);
      if (!this.current(pass)) return result;
      const captures = new Map<string, CaptureSubmission | null>();
      for (const entry of entries) {
        if (entry.kind !== "capture" || entry.owner.accountId !== pass.grant.owner.accountId
            || !sameOwner(entry.owner,pass.grant.owner)) continue;
        // A terminal delivery without an ACK may still have committed on the server.
        if (entry.state === "failed" || entry.state === "expired") continue;
        const capture = validateCaptureSubmission(entry.body);
        if (!capture.ok || !sameOwner(capture.value,pass.grant.owner)) continue;
        const ack = validateCaptureIntakeResult(entry.receipt);
        const matched = entry.state === "acknowledged" && ack.ok
          && (ack.value.status === "accepted" || ack.value.status === "duplicate")
          && ack.value.record.associationStatus === "matched" && captureReceiptMatches(capture.value,ack.value);
        captures.set(capture.value.captureId,matched ? capture.value : null);
      }
      const rows = (await this.options.photos.list()).filter(row => sameOwner(row.ref,pass.grant.owner));
      if (!this.current(pass)) return result;
      const keys = new Set(rows.map(row => row.ref.evidenceId));
      for (const key of this.registered.keys()) if (!keys.has(key)) this.registered.delete(key);
      for (let examined = 0; examined < rows.length && attempted < this.options.registrationLimit; examined++) {
        const row = rows[this.cursor % rows.length];
        if (!row) break;
        this.cursor = (this.cursor + 1) % rows.length;
        if (!row.storedAt || row.revision === this.registered.get(row.ref.evidenceId) || !isLocalPhotoRecord(row)) continue;
        const ref = row.ref;
        if (ref.localState === "pending"
            || (ref.localState === "stored" && (row.lastFailure !== null
                || !(this.options.now() < Date.parse(ref.localExpiresAt))))) continue;
        const capture = captures.get(ref.captureId);
        if (capture === null) continue;
        if (capture && (capture.imageRef?.evidenceId !== ref.evidenceId || capture.imageRef.contentHash !== ref.contentHash
            || capture.capturedAt !== ref.capturedAt)) continue;
        // Without a capture ACK, the server confirms the binding for both registration and state updates.
        try {
          attempted++;
          const saved = await this.controller.registerLocal(ref,pass.abort.signal);
          if (!this.current(pass)) return result;
          this.registered.set(ref.evidenceId,row.revision);
          if (saved.localState !== ref.localState) continue;
          if (saved.localState === "stored") result.registered++;
          else result.stateUpdated++;
        } catch {
          if (!this.current(pass)) return result;
          result.registrationDeferred = true;
        }
      }
    } catch {
      result.registrationDeferred = true;
    }
    return result;
  }
}
