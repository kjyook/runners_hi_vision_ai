import {
  canonicalStudyInterval, studyIntervalReceiptMatches, validateStudyIntervalBatch, validateStudyIntervalResult,
  validateIntervalEvidencePermit, type StudyIntervalBatch, type StudyIntervalResult, type IntervalEvidencePermit,
  type IntervalEvidenceAck, type StudyIntervalCandidate, type IntervalEvidenceSource,
} from "@runners-high/contracts";
import type { LocalPhotoSelection, LocalPhotoStore } from "../../lib/capture/types.ts";
import { sameOwner } from "../../lib/capture/policy.ts";
import type { IntervalEvidenceTransport } from "./interval-evidence-transport.ts";
import type { IntervalEvidenceJournal } from "./interval-evidence-store.ts";
import type { DeliveryGrant } from "./delivery-types.ts";
export interface IntervalEvidenceOutcome { readonly evidenceId: string; readonly status: "stored" | "pending" | "unavailable" | "failed"; readonly reason: string | null; readonly ack: IntervalEvidenceAck | null }
interface Flight { readonly grant: DeliveryGrant; readonly abort: AbortController; selected: IntervalEvidencePermit | null }
export interface IntervalEvidenceCoordinatorOptions {
  readonly transport: IntervalEvidenceTransport;
  readonly journal: IntervalEvidenceJournal;
  readonly photos: Pick<LocalPhotoStore, "read">;
  readonly currentGrant: () => DeliveryGrant | null;
  readonly online: () => boolean;
  readonly now: () => number;
}
function selection(p: IntervalEvidencePermit): LocalPhotoSelection {
  return { selectionId: p.permitId, facilityId: p.facilityId, studentId: p.studentId, deviceId: p.deviceId, captureId: p.captureId, evidenceId: p.evidenceId,
    expectedHash: p.contentHash, capturedAt: p.capturedAt, mimeType: p.mimeType, byteSize: p.byteSize, requestedAt: p.requestedAt, expiresAt: p.expiresAt };
}
const sameCandidate = (p: IntervalEvidencePermit, c: StudyIntervalCandidate) => ["evidenceId", "captureId", "contentHash", "capturedAt", "mimeType", "byteSize"].every(k => p[k as keyof StudyIntervalCandidate] === c[k as keyof StudyIntervalCandidate]);
/** Starts only after a committed summary ACK. Each photo may independently fail or recover its original ACK. */
export class IntervalEvidenceCoordinator {
  private active: Flight | null = null;
  constructor(private readonly options: IntervalEvidenceCoordinatorOptions) {}
  private current(active:Flight|null=this.active): boolean { const grant = this.options.currentGrant(); return active !== null && this.active === active && !active.abort.signal.aborted && this.options.online() && grant !== null && grant.epoch === active.grant.epoch && grant.owner.accountId === active.grant.owner.accountId && sameOwner(active.grant.owner, grant.owner); }
  authorizeSelection = async (input: LocalPhotoSelection): Promise<boolean> => {
    const p = this.active?.selected; return this.current() && p !== null && p !== undefined && this.options.now() >= Date.parse(p.requestedAt) && this.options.now() < Date.parse(p.expiresAt) && canonicalStudyInterval(selection(p)) === canonicalStudyInterval(input);
  };
  cancelPending(): void { this.active?.abort.abort(); this.active = null; this.options.transport.cancelPending(); }
  async afterAcknowledged(rawBatch: StudyIntervalBatch, rawResult: StudyIntervalResult): Promise<readonly IntervalEvidenceOutcome[]> {
    if (this.active !== null) return [];
    const batch = validateStudyIntervalBatch(rawBatch), accepted = validateStudyIntervalResult(rawResult);
    if (!batch.ok || !accepted.ok || accepted.value.status !== "accepted" && accepted.value.status !== "duplicate") throw new Error("interval_evidence_requires_ack");
    const bytes = new TextEncoder().encode(canonicalStudyInterval(batch.value));
    const digest = Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), b => b.toString(16).padStart(2, "0")).join("");
    if (!studyIntervalReceiptMatches(batch.value, accepted.value, digest)) throw new Error("interval_evidence_requires_ack");
    const { facilityId, studentId, deviceId } = batch.value.scope, owner = { facilityId, studentId, deviceId };
    const grant = this.options.currentGrant();
    if (this.active !== null || !this.options.online() || !grant || !sameOwner(owner, grant.owner)) return [];
    const active = { grant: structuredClone(grant), abort: new AbortController(), selected: null as IntervalEvidencePermit | null }; this.active = active;
    const source = { intervalId: accepted.value.receipt.intervalId, revision: accepted.value.receipt.revision, batchId: accepted.value.receipt.batchId, contentHash: accepted.value.receipt.contentHash };
    const outcomes: IntervalEvidenceOutcome[] = []; const deferred: StudyIntervalCandidate[] = [];
    try {
      for (const candidate of [...batch.value.candidates].sort((a, b) => a.capturedAt.localeCompare(b.capturedAt) || a.evidenceId.localeCompare(b.evidenceId))) if (await this.process(candidate, source, active, outcomes)) deferred.push(candidate);
      for (const candidate of deferred) if (await this.process(candidate, source, active, outcomes)) outcomes.push({ evidenceId: candidate.evidenceId, status: "pending", reason: "other_candidate_preferred", ack: null });
      return outcomes;
    } finally { if (this.active === active) this.active = null; }
  }

  private async process(candidate: StudyIntervalCandidate, source: IntervalEvidenceSource, active: Flight, outcomes: IntervalEvidenceOutcome[]): Promise<boolean> {
      const { facilityId, studentId, deviceId } = active.grant.owner, owner = { facilityId, studentId, deviceId };
      const key = canonicalStudyInterval([active.grant.owner.accountId, facilityId, studentId, deviceId, candidate.captureId, candidate.contentHash]);
      const outcome = (status: IntervalEvidenceOutcome["status"], reason: string | null, ack: IntervalEvidenceAck | null = null) => outcomes.push({ evidenceId: candidate.evidenceId, status, reason, ack });
      try {
        if (!this.current(active)) return false;
        let saved = await this.options.journal.get(key); if (!this.current(active)) return false;
        if (saved && (!sameOwner(saved.permit, owner) || !sameCandidate(saved.permit, candidate))) throw new Error("interval_evidence_journal_conflict");
        if (saved?.ack) { outcome("stored", null, saved.ack); return false; }
        if (saved) {
          const original = await this.options.transport.receipt(saved.permit, active.abort.signal); if (!this.current(active)) return false;
          if (original.status === "stored") { await this.options.journal.put(key, { permit: saved.permit, ack: original.ack }); outcome("stored", null, original.ack); return false; }
          if (original.status === "retryable_error" || original.status === "rejected") { outcome("pending", original.reason); return false; }
          if (original.status === "unavailable" && original.reason !== "permit_expired" && original.reason !== "receipt_pending") { outcome("unavailable", original.reason); return false; }
          if (original.status === "unavailable" && original.reason === "permit_expired" || this.options.now() >= Date.parse(saved.permit.expiresAt)) saved = null;
        }
        let p = saved?.permit;
        if (!p) {
          const granted = await this.options.transport.select({ schemaVersion: 1, scope: owner, source, evidenceId: candidate.evidenceId }, active.abort.signal); if (!this.current(active)) return false;
          if (granted.status === "unavailable" && granted.reason === "other_candidate_preferred") return true;
          if (granted.status === "stored") { if (granted.ack.evidenceId !== candidate.evidenceId || granted.ack.contentHash !== candidate.contentHash) throw new Error("invalid_response"); outcome("stored", null, granted.ack); return false; }
          if (granted.status !== "permitted") { outcome(granted.status === "retryable_error" ? "pending" : "unavailable", "reason" in granted ? granted.reason : "invalid_response"); return false; }
          const checked = validateIntervalEvidencePermit(granted.permit); if (!checked.ok || !sameCandidate(checked.value, candidate) || !sameOwner(checked.value, owner) || canonicalStudyInterval(checked.value.source) !== canonicalStudyInterval(source)) throw new Error("invalid_response");
          p = checked.value; await this.options.journal.put(key, { permit: p, ack: null }); if (!this.current(active)) return false;
        }
        active.selected = p; let ack: IntervalEvidenceAck | null = null;
        const read = await this.options.photos.read(selection(p), async (bytes, signal) => {
          if (!this.current(active)) throw new Error("cancelled");
          const uploaded = await this.options.transport.upload(p!, bytes, signal);
          if (!this.current(active)) throw new Error("cancelled");
          if (uploaded.status === "stored") ack = uploaded.ack;
          else { const recovered = await this.options.transport.receipt(p!, signal); if (recovered.status === "stored") ack = recovered.ack; }
        }, active.abort.signal, async () => {
          if (!this.current(active)) return false;
          const current = await this.options.transport.receipt(p!, active.abort.signal);
          if (current.status === "stored") { ack = current.ack; return false; }
          return this.current(active) && current.status === "unavailable" && current.reason === "receipt_pending";
        });
        active.selected = null; if (!this.current(active)) return false;
        if (ack) { await this.options.journal.put(key, { permit: p, ack }); outcome("stored", null, ack); }
        else if (read.status === "failed") { await this.options.transport.release(p, active.abort.signal); outcome("unavailable", read.reason); }
        else outcome("pending", "receipt_pending");
      } catch { active.selected = null; if (this.current(active)) outcome("failed", "dependency_failure"); }
      return false;
  }
  /** Retry only durable permits already granted to this exact account/device; never poll all photos. */
  async resumePending(): Promise<readonly IntervalEvidenceOutcome[]> {
    if (this.active !== null || !this.options.online()) return [];
    const grant = this.options.currentGrant(); if (grant === null) return [];
    const active: Flight = { grant: structuredClone(grant), abort: new AbortController(), selected: null }; this.active = active;
    const outcomes: IntervalEvidenceOutcome[] = [];
    try {
      const { accountId, facilityId, studentId, deviceId } = grant.owner;
      const pending = await this.options.journal.pending(accountId, { facilityId, studentId, deviceId });
      if (!this.current(active)) return [];
      for (const saved of pending) await this.process(saved.permit, saved.permit.source, active, outcomes);
      return outcomes;
    } finally { if (this.active === active) this.active = null; }
  }
}
