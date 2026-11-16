import type { EvidenceFetchRequest, EvidenceStorageAck, LocalEvidenceRef } from "@runners-high/contracts";
import { sameOwner } from "../../lib/capture/policy.ts";
import type { LocalPhotoFailure, LocalPhotoStore } from "../../lib/capture/types.ts";
import { CookieJsonError } from "../shared/cookie-json.ts";
import type { DeliveryGrant } from "./delivery-types.ts";
import type { StudentEvidenceTransport } from "./evidence-transport.ts";

interface Options {
  readonly transport: StudentEvidenceTransport;
  readonly currentGrant: () => DeliveryGrant | null;
  readonly online: () => boolean;
  readonly now: () => number;
}
type Outcome = { readonly requestId: string; readonly status: "stored"; readonly ack: EvidenceStorageAck }
  | { readonly requestId: string; readonly status: "local_unavailable"; readonly evidenceId: string; readonly reason: LocalPhotoFailure }
  | { readonly requestId: string; readonly status: "unavailable" | "pending" };
interface Flight {
  readonly grant: DeliveryGrant;
  readonly abort: AbortController;
  selected: EvidenceFetchRequest | null;
}
interface PendingReceipt {
  readonly grant: DeliveryGrant;
  readonly request: EvidenceFetchRequest;
}
function sameGrant(a: DeliveryGrant, b: DeliveryGrant | null): boolean {
  return b !== null && a.epoch === b.epoch && a.owner.accountId === b.owner.accountId && sameOwner(a.owner,b.owner);
}
function code(error: unknown): string {
  return error instanceof CookieJsonError ? error.code : "invalid_response";
}
function terminalRequest(error: unknown): boolean {
  return ["unavailable","request_unavailable"].includes(code(error));
}
function retryable(error: unknown): boolean {
  return ["network_error","timeout","aborted","dependency_failure","temporarily_unavailable","invalid_response","receipt_available"].includes(code(error));
}

/** Scoped polling and transfer. A caller owns the lifecycle and schedules flushes on the current grant. */
export class StudentEvidenceController {
  private active: Flight | null = null;
  private pending: PendingReceipt | null = null;

  constructor(private readonly options: Options) {}

  private current(flight: Flight): boolean {
    return this.active === flight && !flight.abort.signal.aborted
      && this.options.online() && sameGrant(flight.grant,this.options.currentGrant());
  }

  /** Pass this directly to LocalPhotoStore; only the current polled record may lease its file. */
  authorizeRequest = async (request: EvidenceFetchRequest): Promise<boolean> => {
    const flight = this.active;
    return flight !== null && this.current(flight) && flight.selected !== null
      && JSON.stringify(flight.selected) === JSON.stringify(request)
      && this.options.now() < Date.parse(request.expiresAt);
  };

  /** Stop network and disk work while offline; preserve the request ID for ACK recovery. */
  interrupt(): void {
    this.active?.abort.abort();
    this.options.transport.cancelPending();
  }

  /** Reset on logout, owner change, device disconnect or workspace teardown. */
  cancelPending(): void {
    this.interrupt();
    this.active = null;
    this.pending = null;
  }

  /** Send only reference metadata after the matching capture intake ACK. */
  async registerLocal(ref: LocalEvidenceRef, signal: AbortSignal): Promise<LocalEvidenceRef> {
    const current = this.options.currentGrant();
    if (!current || !sameOwner(current.owner,ref) || !this.options.online() || signal.aborted)
      throw new CookieJsonError("aborted");
    const grant = { owner: { ...current.owner }, epoch: current.epoch };
    const result = await this.options.transport.register(ref,signal);
    if (signal.aborted || !sameGrant(grant,this.options.currentGrant())) throw new CookieJsonError("aborted");
    return result;
  }

  async flush(store: Pick<LocalPhotoStore,"read">): Promise<readonly Outcome[]> {
    const current = this.options.currentGrant();
    if (!current || !this.options.online() || this.active) return [];
    const grant = { owner: { ...current.owner }, epoch: current.epoch };
    const flight: Flight = { grant, abort: new AbortController(), selected: null };
    const signal = flight.abort.signal;
    this.active = flight;
    const results: Outcome[] = [];
    try {
      const pending = this.pending && sameGrant(grant,this.pending.grant) ? this.pending.request : null;
      if (pending) {
        try {
          const recovered = await this.recover(pending,signal);
          if (!this.current(flight)) return [];
          if (recovered) {
            this.pending = null;
            return [recovered === "unavailable" ? { requestId: pending.requestId, status: recovered }
              : { requestId: pending.requestId, status: "stored", ack: recovered }];
          }
        } catch (error) {
          // A denied receipt cannot be recovered under this grant. Let a later poll reassess selection.
          if (this.current(flight) && error instanceof CookieJsonError && error.status === 403
            && error.code !== "csrf_rejected") this.pending = null;
          throw error;
        }
      } else {
        this.pending = null;
      }
      const polled = await this.options.transport.poll(grant.owner,signal);
      if (!this.current(flight)) return [];
      const selected = pending ? polled.filter(request => request.requestId === pending.requestId) : polled;
      // The server may have committed between receipt_pending and poll, which excludes ready requests.
      if (pending && selected.length === 0) return [{ requestId: pending.requestId, status: "pending" }];
      for (const request of selected) {
        if (!this.current(flight)) return [];
        if (!sameOwner(request,grant.owner) || request.status !== "waiting_device")
          throw new CookieJsonError("invalid_response");
        const requestId = request.requestId;
        if (this.options.now() >= Date.parse(request.expiresAt)) {
          results.push({ requestId, status: pending ? "pending" : "unavailable" });
          continue;
        }
        // Another tab/device retry may have committed after the poll.
        const prior = await this.recover(request,signal);
        if (!this.current(flight)) return [];
        if (prior) {
          if (pending) this.pending = null;
          if (prior === "unavailable") {
            results.push({ requestId, status: prior });
            continue;
          }
          results.push({ requestId, status: "stored", ack: prior });
          break;
        }
        flight.selected = request;
        const attempt: { started: boolean; ack?: EvidenceStorageAck; error?: unknown;
          receipt?: EvidenceStorageAck | "unavailable"; receiptError?: { cause: unknown } } = { started: false };
        const local = await store.read(request,async (bytes,leaseSignal) => {
          if (!this.current(flight) || leaseSignal.aborted) throw new CookieJsonError("aborted");
          attempt.started = true;
          this.pending = { grant, request };
          try { attempt.ack = await this.options.transport.upload(request,bytes,leaseSignal); }
          catch (error) { attempt.error = error; throw error; }
        },signal,async leaseSignal => {
          // The earlier receipt can be stale by the time this tab acquires the photo lease.
          if (!this.current(flight) || leaseSignal.aborted) return false;
          try {
            const receipt = await this.recover(request,leaseSignal);
            if (!this.current(flight) || leaseSignal.aborted) return false;
            if (receipt) attempt.receipt = receipt;
            return receipt === null;
          } catch (cause) {
            if (this.current(flight) && !leaseSignal.aborted) attempt.receiptError = { cause };
            return false;
          }
        });
        flight.selected = null;
        if (!this.current(flight)) return [];
        if (attempt.receiptError) throw attempt.receiptError.cause;
        if (attempt.receipt === "unavailable") {
          if (pending) this.pending = null;
          results.push({ requestId, status: "unavailable" });
          continue;
        }
        const confirmed = attempt.ack ?? attempt.receipt;
        if (confirmed) {
          this.pending = null;
          results.push({ requestId, status: "stored", ack: confirmed });
          break;
        } else if (attempt.started && (!attempt.error || retryable(attempt.error))) {
          // The lease can end before the upload promise settles. Recover this receipt before another file.
          results.push({ requestId, status: "pending" });
          break;
        } else if (attempt.error) {
          // An error from this retry does not settle a previous upload with an unknown outcome.
          if (!pending) this.pending = null;
          if (!terminalRequest(attempt.error) && !["invalid_payload","conflict"].includes(code(attempt.error)))
            throw attempt.error;
          results.push({ requestId, status: pending ? "pending" : "unavailable" });
        } else if (local.status === "failed") {
          results.push({ requestId, status: "local_unavailable", evidenceId: request.evidenceId, reason: local.reason });
        }
      }
      return results;
    } finally {
      flight.abort.abort();
      if (this.active === flight) this.active = null;
    }
  }

  private async recover(request: EvidenceFetchRequest, signal: AbortSignal): Promise<EvidenceStorageAck | "unavailable" | null> {
    try { return await this.options.transport.receipt(request,signal); }
    catch (error) {
      if (terminalRequest(error)) return "unavailable";
      throw error;
    }
  }
}
