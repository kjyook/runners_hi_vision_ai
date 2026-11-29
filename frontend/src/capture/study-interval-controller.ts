import {
  STUDY_INTERVAL_MS, buildStudyRecentStateSnapshot, canonicalStudyInterval, isServiceId,
  validateStudyIntervalPrepareResult, selectStudyRecentStateSources,
  type ModelProvenance, type StudyIntervalPrepareResult, type StudyIntervalBatch, type StudyRecentStateSource,
} from "@runners-high/contracts";
import type { DeliveryGrant, DeliveryOwner, DeliveryStorePolicy, DeliveryTimer } from "./delivery-types.ts";
import type { CapturePlanStart, CapturePlanStop } from "./plan-journal.ts";
import type { CaptureLocks, ExclusiveLease } from "../../lib/capture/types.ts";
import type { StudyDetailStore } from "./study-detail-store.ts";
import { StudyIntervalOutbox } from "./study-interval-outbox.ts";
import { buildStudyIntervalPart, studyIntervalParts } from "./study-interval-builder.ts";
import { studyCanonicalHash, type StudyIntervalTransport } from "./study-interval-transport.ts";
import { inspectStudyStorage, emptyStudyStorageStatus, type StudyStorageStatus } from "./study-storage-status.ts";

import type { withIntervalEvidenceCandidates } from "./interval-evidence-candidates.ts";
import type { IntervalPhotoPass, IntervalPhotoSnapshot } from "./study-interval-evidence-pass.ts";
import type { StudyIntervalOutboxRow } from "./study-interval-outbox.ts";

type Ready = Extract<StudyIntervalPrepareResult, { status: "ready" }>;
export interface StudentIntervalSnapshot {
  readonly phase: "idle" | "preparing" | "ready" | "sending" | "blocked" | "stopped";
  readonly issue: string | null; readonly storage: StudyStorageStatus;
  readonly queued: number; readonly acknowledged: number; readonly failed: number; readonly expired: number;
  readonly detailSaved: number; readonly analysisSaved: number;
  readonly photos?: IntervalPhotoSnapshot;
  readonly latestBatchReceiptAt: string | null; readonly latestRecentReceiptAt: string | null;
}
interface Options {
  readonly owner: DeliveryOwner; readonly store: StudyDetailStore; readonly transport: StudyIntervalTransport;
  readonly timer: DeliveryTimer; readonly policy: DeliveryStorePolicy; readonly nextId: () => string;
  readonly currentGrant: () => DeliveryGrant | null;
  readonly locks: CaptureLocks;
  readonly storage?: () => Promise<StudyStorageStatus>;
  /** Deterministic per-device offset, not a behavior/quality threshold. */
  readonly sendOffsetMs: number;
  /** Internal producer watermark. Absent only in pure fixtures/independent readers. */
  readonly settledThrough?: (planId: string, cutoff: string) => boolean;
  readonly candidates?: typeof withIntervalEvidenceCandidates;
  readonly createPhotos?: (acknowledged:()=>Promise<readonly StudyIntervalOutboxRow[]>,publish:(state:IntervalPhotoSnapshot)=>void)=>IntervalPhotoPass|null;
  readonly photoIssue?: string|null;
}
const same = (a: unknown, b: unknown) => canonicalStudyInterval(a) === canonicalStudyInterval(b);
const sourceKey = (b: StudyIntervalBatch) => b.intervalId;
const errorCode = (e: unknown) => {
  const reason = e && typeof e === "object" && "code" in e ? e.code : e instanceof Error ? e.message : null;
  return typeof reason === "string" && /^[a-z_]{1,64}$/.test(reason) ? reason : "interval_sync_failed";
};
function contribution(batch: StudyIntervalBatch): string {
  const { batchId: _batch, revision: _revision, previousRevisionHash: _previous, ...source } = batch;
  void _batch; void _revision; void _previous;
  return canonicalStudyInterval(source);
}
/** Account-scoped local lifecycle. It never calls capture/analysis HTTP and never grants offline capture authority. */
export class StudentIntervalController {
  private state: StudentIntervalSnapshot = Object.freeze({ phase: "idle", issue: null, storage: emptyStudyStorageStatus,
    queued: 0, acknowledged: 0, failed: 0, expired: 0, detailSaved: 0, analysisSaved: 0, latestBatchReceiptAt: null, latestRecentReceiptAt: null });
  private readonly listeners = new Set<() => void>();
  private readonly outbox: StudyIntervalOutbox;
  private readonly photos: IntervalPhotoPass|null;
  private prepared: Ready | null = null;
  private readonly activePlans = new Set<string>();
  private readonly localPlans = new Set<string>();
  private deferredSeal: { final: boolean; asOf: number } | null = null;
  private readonly abort = new AbortController();
  private preparing: Promise<boolean> | null = null;
  private sealing: Promise<void> = Promise.resolve();
  private sending: Promise<void> | null = null;
  private nextTick = -Infinity;
  private nextRetryAt = Infinity;
  private closed = false;
  constructor(private readonly options: Options) {
    if (!Number.isSafeInteger(options.sendOffsetMs) || options.sendOffsetMs < 0 || options.sendOffsetMs >= STUDY_INTERVAL_MS) throw new Error("invalid_input");
    this.outbox = new StudyIntervalOutbox(options.store, options.timer, options.policy);
    this.photos=options.createPhotos?.(async()=>{
      // Detect the photo scan ceiling explicitly; never call a truncated ACK list complete.
      const documents=await options.store.documents(options.owner,"interval-outbox",4097);
      if(documents.length>4096)throw new Error("capacity_exceeded");
      return this.outbox.list(options.owner);
    },photos=>this.publish({photos}))??null;
    if(options.photoIssue)this.publish({photos:{phase:"failed",issue:options.photoIssue,stored:0,pending:0,failed:0}});
  }
  getSnapshot = (): StudentIntervalSnapshot => this.state;
  subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; };
  private publish(update: Partial<StudentIntervalSnapshot>) {
    if (this.closed) return; this.state = Object.freeze({ ...this.state, ...update });
    for (const listener of this.listeners) { try { listener(); } catch { /* UI has no authority. */ } }
  }
  private grant(): DeliveryGrant | null {
    const grant = this.options.currentGrant();
    return !this.closed && grant && same(grant.owner, this.options.owner) ? grant : null;
  }
  async prepare(model: ModelProvenance | null): Promise<boolean> {
    if (!this.grant()) return false;
    const now = this.options.timer.now();
    if (this.prepared && now >= Date.parse(this.prepared.policy.period.start) && now < Date.parse(this.prepared.policy.period.end)
      && same(this.prepared.policy.model, model) && ["ready", "sending"].includes(this.state.phase)) return true;
    if (this.preparing) return this.preparing;
    const grant = this.grant()!;
    const task = (async () => {
      this.publish({ phase: "preparing", issue: null });
      try {
        const storage = await (this.options.storage ?? inspectStudyStorage)();
        if (!this.grant() || this.grant()!.epoch !== grant.epoch) return false;
        this.publish({ storage });
        const { facilityId, studentId, deviceId } = this.options.owner;
        const raw = await this.options.transport.prepare({ schemaVersion: 1, facilityId, studentId, deviceId, model }, this.abort.signal);
        const checked = validateStudyIntervalPrepareResult(raw);
        if (!checked.ok) throw new Error("invalid_response");
        if (checked.value.status !== "ready") throw new Error(checked.value.reason);
        const ready = checked.value;
        if (!same(ready.policy.scope, { facilityId, studentId, deviceId }) || !same(ready.policy.model, model)
          || await studyCanonicalHash(ready.policy) !== ready.policyHash) throw new Error("invalid_response");
        for (const source of ready.sources) if (await studyCanonicalHash(source.batch) !== source.receipt.contentHash) throw new Error("invalid_response");
        if (!this.grant() || this.grant()!.epoch !== grant.epoch) return false;
        const cached = await this.options.store.document(this.options.owner, "prepared-policy", ready.policyHash);
        if (cached && !same(cached.value, ready)) {
          // Same policy can return a newer set of bootstrap sources; their independently checked receipts remain distinct.
          await this.options.store.putDocument(this.options.owner, "prepared-policy", ready.policyHash, ready, cached.revision);
        } else if (!cached) await this.options.store.putDocument(this.options.owner, "prepared-policy", ready.policyHash, ready, null);
        if (!this.grant() || this.grant()!.epoch !== grant.epoch) return false;
        this.prepared = ready; this.publish({ phase: "ready", issue: null });
        this.nextTick = -Infinity; await this.tick(); return true;
      } catch (e) { this.publish({ phase: "blocked", issue: errorCode(e) }); return false; }
      finally { this.preparing = null; }
    })();
    this.preparing = task; return task;
  }
  async recordStart(start: CapturePlanStart, targetScope: "assigned_study_place" | "unresolved"): Promise<void> {
    if (!this.prepared || !this.grant() || !start.policyReceiptId) throw new Error("interval_policy_unavailable");
    const original = this.prepared, startAt = Date.parse(start.reading.capturedAt);
    // A rollover needs a new server preparation; never attach a new START to an expired/foreign period.
    if (!Number.isFinite(startAt) || startAt < Date.parse(original.policy.period.start) || startAt >= Date.parse(original.policy.period.end)) throw new Error("interval_policy_unavailable");
    await this.options.store.savePlan(this.options.owner, start, undefined, targetScope);
    const prior = await this.options.store.document(this.options.owner, "plan-preparation", start.planId);
    if (prior && !same(prior.value, original)) throw new Error("content_conflict");
    if (!prior && !await this.options.store.putDocument(this.options.owner, "plan-preparation", start.planId, original, null)) throw new Error("content_conflict");
    this.activePlans.add(start.planId); this.localPlans.add(start.planId);
  }
  async recordStop(start: CapturePlanStart, stop: CapturePlanStop): Promise<void> {
    // Original scope is retained after logout; only the local STOP is committed without a delivery grant.
    await this.options.store.savePlan(this.options.owner, start, stop); this.activePlans.delete(start.planId);
  }
  detailCommitted(analysis: boolean): void {
    this.publish(analysis ? { analysisSaved: this.state.analysisSaved + 1 } : { detailSaved: this.state.detailSaved + 1 });
  }
  /** Normal calls are no-ops until the device offset of the next 15-minute send opportunity. */
  async tick(): Promise<void> {
    if (this.closed || !this.grant()) return;
    void this.requestPhotos();
    if (!this.prepared) {
      // Frozen retries and seven-day cleanup do not depend on a new operating-day policy or a camera.
      if (this.options.timer.now() >= this.nextTick || this.options.timer.now() >= this.nextRetryAt) {
        this.nextTick = this.options.timer.now() + STUDY_INTERVAL_MS;
        await this.flush(); await this.cleanup();
      }
      return;
    }
    if (this.options.timer.now() < this.nextTick) {
      if (this.deferredSeal) { const pending = this.deferredSeal; await this.seal(pending.final, pending.asOf); await this.flush(); }
      else if (this.options.timer.now() >= this.nextRetryAt) await this.flush();
      return;
    }
    const now = this.options.timer.now(), day = Date.parse(this.prepared.policy.period.start), periodEnd = Date.parse(this.prepared.policy.period.end);
    const opportunity = day + Math.floor((now - day - this.options.sendOffsetMs) / STUDY_INTERVAL_MS) * STUDY_INTERVAL_MS + this.options.sendOffsetMs;
    // The configured period can end between send opportunities. Seal that last partial at its exact boundary.
    this.nextTick = now < periodEnd ? Math.min(opportunity + STUDY_INTERVAL_MS, periodEnd) : opportunity + STUDY_INTERVAL_MS;
    await this.seal(false, now >= periodEnd ? periodEnd : opportunity); await this.flush();
    await this.cleanup();
  }
  private async cleanup(): Promise<void> {
    try { await this.options.store.cleanup(this.options.owner); await this.outbox.cleanup(this.options.owner); }
    catch (e) { this.publish({ issue: errorCode(e) }); }
  }
  /** Caller waits for the producer STOP and frame/file/consume drain before the terminal partial. */
  seal(final: boolean, asOf = this.options.timer.now()): Promise<void> {
    const task = this.sealing.catch(() => {}).then(async () => {
      const lease = await this.options.locks.tryAcquire("rhv-study-seal-" + canonicalStudyInterval(this.options.owner));
      if (!lease) return;
      try { await this.sealNow(final, asOf); }
      finally { lease.release(); }
    });
    this.sealing = task;
    return task.catch(e => { this.publish({ phase: "blocked", issue: errorCode(e) }); throw e; });
  }
  private async sealNow(final: boolean, asOf: number): Promise<void> {
    if (!this.prepared) return;
    const { owner, store } = this.options, currentDay = this.prepared.policy.period;
    const plans = await store.plans(owner, new Date(Date.parse(currentDay.start) - 7 * 86_400_000).toISOString(), currentDay.end);
    if (plans.length > 2_048) throw new Error("capacity_exceeded");
    const retained = new Set(plans.map(p => p.start.planId));
    for (const id of this.localPlans) if (!retained.has(id) && !this.activePlans.has(id)) this.localPlans.delete(id);
    let deferred = false;
    const originalRows = await this.outbox.list(owner), byDay = new Map<string, Map<string, StudyRecentStateSource>>();
    const daySources = (period: StudyIntervalBatch["period"]) => {
      const key = canonicalStudyInterval(period); let sources = byDay.get(key);
      if (!sources) { sources = new Map(); byDay.set(key, sources); } return sources;
    };
    for (const source of this.prepared.sources) daySources(source.batch.period).set(sourceKey(source.batch), { batch: source.batch, contentHash: source.receipt.contentHash });
    for (const row of originalRows) {
      const batch = row.entry.submission.batch, sources = daySources(batch.period), prior = sources.get(sourceKey(batch));
      if (!prior || prior.batch.revision < batch.revision) sources.set(sourceKey(batch), { batch, contentHash: row.entry.batchContentHash });
    }
    for (const plan of plans) {
      if (plan.stop?.captureEnabled === false || plan.expiresAt <= this.options.timer.now()) continue;
      const preparation = await store.document(owner, "plan-preparation", plan.start.planId), checked = validateStudyIntervalPrepareResult(preparation?.value);
      if (!checked.ok || checked.value.status !== "ready") throw new Error("interval_policy_unavailable");
      const ready = checked.value;
      const day = ready.policy.period, sources = daySources(day);
      for (const source of ready.sources) {
        const prior = sources.get(source.batch.intervalId);
        if (!prior || prior.batch.revision < source.batch.revision) sources.set(source.batch.intervalId, { batch: source.batch, contentHash: source.receipt.contentHash });
      }
      const active = this.activePlans.has(plan.start.planId), knownEnd = plan.stop?.reading?.capturedAt ?? null;
      let recoveryLease: ExclusiveLease | null = null;
      if (knownEnd === null && (!active || final)) {
        // The producer holds this facility/student lease through in-flight writes and STOP persistence.
        // Owning the separate seal lock does not prove that another tab has stopped capturing.
        recoveryLease = await this.options.locks.tryAcquire(`study-capture:${JSON.stringify([owner.facilityId, owner.studentId])}`, this.abort.signal);
        if (!recoveryLease) continue;
      }
      try {
      let all = (await store.range(owner, plan.start.reading.capturedAt, day.end, 40_000)).filter(row => row.run.slotIdPrefix === plan.start.planId);
      const known = knownEnd !== null || active && !final;
      const confirmedEnd = Math.max(Date.parse(plan.start.reading.capturedAt), ...[...sources.values()]
        .filter(source => source.batch.scope.planId === plan.start.planId).map(source => Date.parse(source.batch.window.end)));
      // STOP remains genuine in the journal; this contribution belongs only to its original prepared period.
      const periodEnd = Date.parse(day.end);
      let end = Math.min(periodEnd, knownEnd === null ? active && !final ? asOf
        : Math.max(confirmedEnd, all.length ? Date.parse(all.at(-1)!.capture.capturedAt) + 1 : Date.parse(plan.start.reading.capturedAt)) : Date.parse(knownEnd));
      if (active && !final && end < periodEnd) end = Date.parse(day.start) + Math.floor((end - Date.parse(day.start)) / STUDY_INTERVAL_MS) * STUDY_INTERVAL_MS;
      if (end <= Date.parse(plan.start.reading.capturedAt)) continue;
      if (this.localPlans.has(plan.start.planId) && this.options.settledThrough) {
        if (!this.options.settledThrough(plan.start.planId, new Date(end).toISOString())) {
          deferred = true; continue; // Ready/retries remain usable while the original due frame settles.
        }
        // The first read may predate a consume transaction that completed just before the proof.
        // Read again after the watermark so a now-settled profile cannot disappear from this seal.
        all = (await store.range(owner, plan.start.reading.capturedAt, day.end, 40_000)).filter(row => row.run.slotIdPrefix === plan.start.planId);
        if (knownEnd === null && (!active || final)) end = Math.min(periodEnd, Math.max(confirmedEnd,
          all.length ? Date.parse(all.at(-1)!.capture.capturedAt) + 1 : Date.parse(plan.start.reading.capturedAt)));
      }
      const parts = studyIntervalParts(plan, all, ready.policy, new Date(end).toISOString(), known);
      for (const part of parts) {
        const intervalId = "interval-" + (await studyCanonicalHash({ planId: plan.start.planId, window: part.window, clockSyncId: part.clock.clockSyncId, model: part.model })).slice(0, 48);
        const prior = sources.get(intervalId);
        const candidateAt=this.options.timer.now();
        const withCandidates=(batch:StudyIntervalBatch)=>this.options.candidates?.(batch,[...sources.values()].map(s=>s.batch),all,ready.policy.recentAnalysisPolicy,candidateAt)??batch;
        const preview = withCandidates(buildStudyIntervalPart(plan, ready.policy, part, { intervalId, batchId: "preview", revision: 1, previousRevisionHash: null }));
        if (prior && contribution(prior.batch) === contribution(preview)) continue;
        const batchId = this.options.nextId(); if (!isServiceId(batchId)) throw new Error("invalid_input");
        const batch = withCandidates(buildStudyIntervalPart(plan, ready.policy, part, { intervalId, batchId,
          revision: (prior?.batch.revision ?? 0) + 1, previousRevisionHash: prior?.contentHash ?? null }));
        const contentHash = await studyCanonicalHash(batch);
        sources.set(intervalId, { batch, contentHash });
        const selected = selectStudyRecentStateSources([...sources.values()], batch.window.end);
        const recentState = buildStudyRecentStateSnapshot({ snapshotId: this.options.nextId(), scope: ready.policy.scope, policyHash: ready.policyHash }, selected, ready.policy.recentAnalysisPolicy);
        await this.outbox.enqueue(owner, { schemaVersion: 1, batch, recentState }, this.options.timer.now());
      }
      } finally { recoveryLease?.release(); }
    }
    this.deferredSeal = deferred ? { final: final || this.deferredSeal?.final === true, asOf: Math.max(asOf, this.deferredSeal?.asOf ?? asOf) } : null;
    await this.refreshCounts();
  }
  async flush(): Promise<void> {
    if (!this.grant() || this.closed) return;
    if (this.sending) return this.sending;
    const grant = this.grant()!, previousPhase = this.state.phase;
    const task = (async () => {
      try {
        this.publish({ phase: "sending", issue: null });
        // Bound one connection opportunity. Remaining frozen batches stay durable for the next refresh.
        for (let count = 0; count < 64; count++) {
          if (!this.grant() || this.grant()!.epoch !== grant.epoch) break;
          const row = await this.outbox.claim(this.options.owner, this.options.nextId()); if (!row) break;
          if (!this.grant() || this.grant()!.epoch !== grant.epoch) break;
          try {
            const transport = this.options.transport;
            const receiptId = row.entry.receiptId;
            const result = receiptId && transport.receipt
              ? await transport.receipt(receiptId, this.abort.signal)
              : await transport.sync(row.entry.submission, this.abort.signal);
            if (!this.grant() || this.grant()!.epoch !== grant.epoch) break;
            if ("status" in result) {
              const next = result.status === "pending" ? receiptId
                : result.status === "queued" ? result.receiptId : null;
              await this.outbox.awaitCommit(row, next ?? null);
            } else if (await this.outbox.settle(row, result)) {
              void this.requestPhotos(true);
            }
          } catch (e) {
            const reason = errorCode(e);
            if (this.grant() && this.grant()!.epoch === grant.epoch) await this.outbox.retry(row, reason, ["unauthorized", "forbidden", "device_denied", "csrf_rejected"].includes(reason));
            this.publish({ issue: reason }); break;
          }
        }
        await this.refreshCounts(); if (this.grant()) this.publish({ phase: previousPhase === "blocked" ? "blocked" : this.prepared ? "ready" : "idle" });
      } catch (e) { this.publish({ phase: "blocked", issue: errorCode(e) }); }
      finally { this.sending = null; }
    })();
    this.sending = task; void this.requestPhotos(); return task;
  }
  private async refreshCounts() {
    const rows = await this.outbox.list(this.options.owner), count = (state: string) => rows.filter(row => row.entry.state === state).length;
    this.nextRetryAt = Math.min(Infinity, ...rows.filter(row => row.entry.state === "queued" || row.entry.state === "sending")
      .map(row => row.entry.state === "sending" ? row.entry.leaseUntil! : row.entry.nextAttemptAt));
    const batchTimes = rows.flatMap(row => row.entry.batchReceipt ? [row.entry.batchReceipt.receivedAt] : []).sort();
    const recentTimes = rows.flatMap(row => row.entry.recentReceipt ? [row.entry.recentReceipt.receivedAt] : []).sort();
    this.publish({ queued: count("queued") + count("sending"), acknowledged: rows.filter(row => row.entry.batchReceipt !== null).length, failed: count("failed"), expired: count("expired"),
      latestBatchReceiptAt: batchTimes.at(-1) ?? null, latestRecentReceiptAt: recentTimes.at(-1) ?? null });
  }
  private requestPhotos(force=false):Promise<void> {
    const failed=()=>this.publish({photos:{phase:"failed",issue:"photo_delivery_failed",stored:this.state.photos?.stored??0,pending:this.state.photos?.pending??0,failed:this.state.photos?.failed??0}});
    try{return (this.photos?.request(force)??Promise.resolve()).catch(failed);}
    catch{failed();return Promise.resolve();}
  }
  suspendPhotos():void {try{this.photos?.suspend();}catch{/* Photo cancellation cannot rewrite a summary receipt. */}}
  retryPhotos():Promise<void> {return this.requestPhotos(true);}
  /** Network is revoked immediately; local terminal persistence is drained before the DB is closed. */
  async close(): Promise<void> {
    this.abort.abort(); this.options.transport.cancelPending();this.suspendPhotos();
    await this.sealing.catch(() => {}); await this.sending?.catch(() => {});
    try {await this.photos?.close();}
    finally {this.publish({ phase: "stopped" }); this.closed = true; this.listeners.clear(); this.options.store.close();}
  }
}
