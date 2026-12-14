import {
  canonicalStudyInterval, isServiceId, isObservationHash, studyIntervalSyncResultMatches, validateStudyIntervalSyncSubmission,
  studyIntervalReceiptMatches, validateStudyRecentStateResult, validateStudyIntervalResult,
  type StudyIntervalSyncSubmission, type StudyIntervalSyncResult, type StudyIntervalReceipt, type StudyRecentStateReceipt,
} from "@runners-high/contracts";
import type { DeliveryOwner, DeliveryStorePolicy } from "./delivery-types.ts";
import type { StudyDetailStore, StudyDocument } from "./study-detail-store.ts";
import { studyCanonicalHash } from "./study-interval-transport.ts";
import { STUDY_DETAIL_RETENTION_MS } from "./study-detail-store.ts";

export interface StudyIntervalOutboxEntry {
  readonly submission: StudyIntervalSyncSubmission;
  readonly bodyHash: string; readonly batchContentHash: string; readonly recentContentHash: string | null;
  readonly state: "queued" | "sending" | "acknowledged" | "failed" | "expired";
  readonly attempts: number; readonly nextAttemptAt: number; readonly leaseToken: string | null; readonly leaseUntil: number | null;
  readonly deliveryExpiresAt: number;
  readonly batchReceipt: StudyIntervalReceipt | null; readonly recentReceipt: StudyRecentStateReceipt | null;
  readonly lastError: string | null;
  readonly receiptId?: string | null;
  readonly receiptDelayMs?: number;
}
export interface StudyIntervalOutboxRow { readonly document: StudyDocument; readonly entry: StudyIntervalOutboxEntry; }
const namespace = "interval-outbox";
const batchAcks = "interval-batch-acks", recentAcks = "interval-recent-acks";
const same = (a: unknown, b: unknown) => canonicalStudyInterval(a) === canonicalStudyInterval(b);
const success = (status: string) => status === "accepted" || status === "duplicate";
function read(document: StudyDocument): StudyIntervalOutboxRow {
  const entry = document.value as StudyIntervalOutboxEntry, checked = validateStudyIntervalSyncSubmission(entry?.submission);
  if (!checked.ok || checked.value.batch.batchId !== document.id
    || !["queued", "sending", "acknowledged", "failed", "expired"].includes(entry.state)
    || !Number.isSafeInteger(entry.attempts) || entry.attempts < 0 || !Number.isSafeInteger(entry.nextAttemptAt)
    || !Number.isSafeInteger(entry.deliveryExpiresAt) || entry.deliveryExpiresAt <= document.firstSavedAt || entry.deliveryExpiresAt > document.expiresAt
    || entry.receiptId != null && !isObservationHash(entry.receiptId)
    || entry.receiptDelayMs !== undefined && (!Number.isSafeInteger(entry.receiptDelayMs) || entry.receiptDelayMs < 0 || entry.receiptDelayMs > 30_000)
    || !/^[a-f0-9]{64}$/.test(entry.bodyHash) || !/^[a-f0-9]{64}$/.test(entry.batchContentHash)
    || (entry.recentContentHash === null) !== (checked.value.recentState === null)
    || entry.recentContentHash !== null && !/^[a-f0-9]{64}$/.test(entry.recentContentHash)
    || (entry.state === "sending" ? !isServiceId(entry.leaseToken) || !Number.isSafeInteger(entry.leaseUntil) : entry.leaseToken !== null || entry.leaseUntil !== null)
    || (["facilityId", "studentId", "deviceId"] as const).some(key => checked.value.batch.scope[key] !== document.owner[key])) throw new Error("store_corrupt");
  return { document, entry };
}
export class StudyIntervalOutbox {
  constructor(private readonly store: StudyDetailStore, private readonly clock: { now(): number }, private readonly policy: DeliveryStorePolicy) {}
  async list(owner: DeliveryOwner): Promise<readonly StudyIntervalOutboxRow[]> {
    const result: StudyIntervalOutboxRow[] = [];
    for (const document of await this.store.documents(owner, namespace)) {
      const row = read(document), { submission } = row.entry;
      const batch = await this.store.document(owner, batchAcks, submission.batch.batchId);
      const recent = submission.recentState === null ? null : await this.store.document(owner, recentAcks, submission.recentState.snapshotId);
      const batchReceipt = batch?.value as StudyIntervalReceipt | undefined, recentReceipt = recent?.value as StudyRecentStateReceipt | undefined;
      if (batchReceipt && (!validateStudyIntervalResult({ status: "accepted", receipt: batchReceipt }).ok
        || !studyIntervalReceiptMatches(submission.batch, { status: "accepted", receipt: batchReceipt }, row.entry.batchContentHash))) throw new Error("store_corrupt");
      if (recentReceipt && (!validateStudyRecentStateResult({ status: "accepted", receipt: recentReceipt }).ok
        || recentReceipt.snapshotId !== submission.recentState?.snapshotId || recentReceipt.contentHash !== row.entry.recentContentHash)) throw new Error("store_corrupt");
      result.push({ document, entry: { ...row.entry, batchReceipt: batchReceipt ?? null, recentReceipt: recentReceipt ?? null } });
    }
    return result;
  }
  async enqueue(owner: DeliveryOwner, raw: StudyIntervalSyncSubmission, dueAt: number): Promise<StudyIntervalOutboxRow> {
    const checked = validateStudyIntervalSyncSubmission(raw); if (!checked.ok || !Number.isSafeInteger(dueAt) || dueAt < 0) throw new Error("invalid_input");
    const submission = checked.value, bodyHash = await studyCanonicalHash(submission), batchContentHash = await studyCanonicalHash(submission.batch);
    const recentContentHash = submission.recentState === null ? null : await studyCanonicalHash(submission.recentState);
    const previous = await this.store.document(owner, namespace, submission.batch.batchId);
    if (previous) { const row = read(previous); if (row.entry.bodyHash !== bodyHash || !same(row.entry.submission, submission)) throw new Error("content_conflict"); return row; }
    const pending = (await this.list(owner)).filter(row => row.entry.state !== "acknowledged");
    if (pending.length >= this.policy.maxRecords || pending.reduce((n, row) => n + new TextEncoder().encode(canonicalStudyInterval(row.entry.submission)).byteLength, 0)
      + new TextEncoder().encode(canonicalStudyInterval(submission)).byteLength > this.policy.maxPayloadBytes) throw new Error("capacity_exceeded");
    const entry: StudyIntervalOutboxEntry = { submission, bodyHash, batchContentHash, recentContentHash, state: "queued", attempts: 0,
      deliveryExpiresAt: this.clock.now() + Math.min(STUDY_DETAIL_RETENTION_MS, this.policy.entryTtlMs),
      nextAttemptAt: dueAt, leaseToken: null, leaseUntil: null, batchReceipt: null, recentReceipt: null, lastError: null };
    const saved = await this.store.putDocument(owner, namespace, submission.batch.batchId, entry, null);
    if (saved) return read(saved);
    const raced = await this.store.document(owner, namespace, submission.batch.batchId);
    if (!raced) throw new Error("store_unavailable"); const row = read(raced);
    if (row.entry.bodyHash !== bodyHash || !same(row.entry.submission, submission)) throw new Error("content_conflict"); return row;
  }
  async claim(owner: DeliveryOwner, token: string): Promise<StudyIntervalOutboxRow | null> {
    if (!isServiceId(token)) throw new Error("invalid_input");
    const now = this.clock.now(), rows = (await this.list(owner)).slice().sort((a, b) => a.entry.nextAttemptAt - b.entry.nextAttemptAt || a.document.id.localeCompare(b.document.id));
    for (const row of rows) {
      const { entry } = row;
      if (!["queued", "sending"].includes(entry.state)) continue;
      if (entry.batchReceipt && (entry.submission.recentState === null || entry.recentReceipt)) { await this.save(row, { ...entry, state: "acknowledged", lastError: null, leaseToken: null, leaseUntil: null }); continue; }
      if (entry.deliveryExpiresAt <= now) { await this.save(row, { ...entry, state: "expired", lastError: "delivery_expired", leaseToken: null, leaseUntil: null }); continue; }
      if (entry.state === "sending" && entry.leaseUntil! > now || entry.nextAttemptAt > now) continue;
      if (entry.attempts >= this.policy.maxAttempts) { await this.save(row, { ...entry, state: "failed", lastError: "attempts_exhausted", leaseToken: null, leaseUntil: null }); continue; }
      if (entry.submission.batch.revision > 1 && rows.some(prior => prior.entry.submission.batch.intervalId === entry.submission.batch.intervalId
        && prior.entry.batchContentHash === entry.submission.batch.previousRevisionHash && prior.entry.batchReceipt === null)) continue;
      if (await studyCanonicalHash(entry.submission) !== entry.bodyHash || await studyCanonicalHash(entry.submission.batch) !== entry.batchContentHash
        || entry.submission.recentState !== null && await studyCanonicalHash(entry.submission.recentState) !== entry.recentContentHash) throw new Error("store_corrupt");
      const claimed = await this.save(row, { ...entry, state: "sending", attempts: entry.attempts + 1, leaseToken: token, leaseUntil: Math.min(entry.deliveryExpiresAt, now + this.policy.leaseMs) });
      if (claimed) return claimed;
    }
    return null;
  }
  private async save(row: StudyIntervalOutboxRow, entry: StudyIntervalOutboxEntry): Promise<StudyIntervalOutboxRow | null> {
    const { document } = row;
    // Receipts have their own first durable save/TTL and do not live in the mutable queue state.
    const saved = await this.store.putDocument(document.owner, namespace, document.id, { ...entry, batchReceipt: null, recentReceipt: null }, document.revision);
    return saved ? { document: saved, entry } : null;
  }
  private async receipt(owner: DeliveryOwner, namespace: string, id: string, value: unknown): Promise<void> {
    const previous = await this.store.document(owner, namespace, id);
    if (previous) { if (!same(previous.value, value)) throw new Error("invalid_response"); return; }
    if (!await this.store.putDocument(owner, namespace, id, value, null)) {
      const raced = await this.store.document(owner, namespace, id);
      if (!raced || !same(raced.value, value)) throw new Error("invalid_response");
    }
  }
  async awaitCommit(row: StudyIntervalOutboxRow, receiptId: string | null = null): Promise<void> {
    const { entry } = row;
    const now = this.clock.now();
    if (entry.state !== "sending" || entry.leaseUntil! <= now) return;
    const jitter = receiptId ? Number.parseInt(receiptId.slice(0, 3), 16) % 1000 : 0;
    const delay = receiptId
      ? Math.min(30_000, Math.max(5000, (entry.receiptDelayMs ?? 0) * 2) + jitter) : 0;
    await this.save(row, { ...entry, state: "queued", attempts: entry.attempts - 1, lastError: null,
      receiptId, receiptDelayMs: delay,
      nextAttemptAt: Math.min(entry.deliveryExpiresAt, now + Math.max(5000, this.policy.retryDelayMs, delay)),
      leaseToken: null, leaseUntil: null });
  }
  async settle(row: StudyIntervalOutboxRow, result: StudyIntervalSyncResult): Promise<boolean> {
    const current = await this.store.document(row.document.owner, namespace, row.document.id);
    if (!current || current.revision !== row.document.revision) return false;
    const stored = read(current), entry = { ...stored.entry, batchReceipt: row.entry.batchReceipt, recentReceipt: row.entry.recentReceipt }, now = this.clock.now();
    if (entry.state !== "sending" || entry.leaseToken !== row.entry.leaseToken || entry.leaseUntil! <= now) return false;
    if (!studyIntervalSyncResultMatches(entry.submission, result, { batchContentHash: entry.batchContentHash, recentContentHash: entry.recentContentHash })) throw new Error("invalid_response");
    const batchReceipt = success(result.batch.status) ? (result.batch as { receipt: StudyIntervalReceipt }).receipt : entry.batchReceipt;
    const recentReceipt = success(result.recentState.status) ? (result.recentState as { receipt: StudyRecentStateReceipt }).receipt : entry.recentReceipt;
    if (entry.batchReceipt !== null && batchReceipt !== null && !same(entry.batchReceipt, batchReceipt)
      || entry.recentReceipt !== null && recentReceipt !== null && !same(entry.recentReceipt, recentReceipt)) throw new Error("invalid_response");
    if (batchReceipt) await this.receipt(row.document.owner, batchAcks, row.document.id, batchReceipt);
    if (recentReceipt) await this.receipt(row.document.owner, recentAcks, recentReceipt.snapshotId, recentReceipt);
    const complete = batchReceipt !== null && (entry.submission.recentState === null || recentReceipt !== null);
    const permanent = result.batch.status === "conflict" || result.batch.status === "rejected" || result.recentState.status === "rejected";
    const reason = complete ? null : "reason" in result.recentState && result.recentState.status !== "not_processed" ? result.recentState.reason
      : "reason" in result.batch ? result.batch.reason : "dependency_failure";
    return !!await this.save(row, { ...entry, batchReceipt, recentReceipt, state: complete ? "acknowledged" : permanent ? "failed" : "queued",
      lastError: reason, nextAttemptAt: Math.min(entry.deliveryExpiresAt, now + this.policy.retryDelayMs), leaseToken: null, leaseUntil: null });
  }
  async retry(row: StudyIntervalOutboxRow, reason: string, permanent = false): Promise<boolean> {
    const current = await this.store.document(row.document.owner, namespace, row.document.id);
    if (!current || current.revision !== row.document.revision || row.entry.state !== "sending" || row.entry.leaseUntil! <= this.clock.now()) return false;
    return !!await this.save(row, { ...row.entry, state: permanent ? "failed" : "queued", lastError: /^[a-z_]{1,64}$/.test(reason) ? reason : "network_error",
      nextAttemptAt: Math.min(row.entry.deliveryExpiresAt, this.clock.now() + this.policy.retryDelayMs), leaseToken: null, leaseUntil: null });
  }
  /** Terminal archive expiry is distinct from delivery expiry; no pending removal is an acknowledgement. */
  async cleanup(owner: DeliveryOwner): Promise<void> {
    const now = this.clock.now();
    for (const row of await this.list(owner)) if (row.document.expiresAt <= now && ["acknowledged", "failed", "expired"].includes(row.entry.state))
      await this.store.deleteDocument(owner, namespace, row.document.id, row.document.revision);
    for (const name of [batchAcks, recentAcks]) for (const document of await this.store.documents(owner, name))
      if (document.expiresAt <= now) await this.store.deleteDocument(owner, name, document.id, document.revision);
  }
}
