import {
  canonicalStudyInterval, isServiceId, isServiceInstant, isModelProvenance, validateCaptureSubmission, validateObservationEnvelope,
  validateCapturePlanEventSubmission, isStudyIntervalRenewal, type CaptureSubmission, type ObservationEnvelope, type ModelProvenance,
  validateLocalEvidenceRef,
} from "@runners-high/contracts";
import { isCaptureRun, sameOwner } from "../../lib/capture/policy.ts";
import type { CaptureRun, ProducedCapture, SaveLocalPhotoResult } from "../../lib/capture/types.ts";
import type { DeliveryOwner } from "./delivery-types.ts";
import type { CapturePlanStart, CapturePlanStop } from "./plan-journal.ts";
import { captureJsonSnapshot } from "./transport.ts";

export const STUDY_DETAIL_RETENTION_MS = 7 * 86_400_000;
export type StudyStoreIssue = "invalid_input" | "content_conflict" | "store_unavailable" | "store_blocked"
  | "store_closed" | "store_corrupt" | "schema_mismatch" | "capacity_exceeded" | "clock_invalid";
export class StudyStoreError extends Error {
  constructor(readonly code: StudyStoreIssue) { super(code); this.name = "StudyStoreError"; }
}
export interface StudyDetail {
  readonly key: string; readonly ownerKey: string; readonly owner: DeliveryOwner;
  readonly capture: CaptureSubmission; readonly run: CaptureRun; readonly scheduledAt: string;
  readonly local: SaveLocalPhotoResult; readonly slotOrdinal: number;
  readonly expectedModel: ModelProvenance | null;
  readonly analysis: ObservationEnvelope | null; readonly unavailableReason: string | null;
  readonly firstSavedAt: number; readonly expiresAt: number;
}
export interface StudyDetailPlan {
  readonly key: string; readonly ownerKey: string; readonly owner: DeliveryOwner;
  readonly start: CapturePlanStart; readonly stop: CapturePlanStop | null;
  readonly targetScope: CaptureSubmission["targetScope"];
  readonly firstSavedAt: number; readonly expiresAt: number;
}
/** Separate immutable payload and independently mutable delivery receipt; detail TTL never touches these rows. */
export interface StudyDocument {
  readonly key: string; readonly ownerKey: string; readonly owner: DeliveryOwner;
  readonly namespace: string; readonly id: string; readonly revision: number;
  readonly value: unknown; readonly firstSavedAt: number; readonly expiresAt: number;
}
export interface StudyDetailStore {
  putProduced(owner: DeliveryOwner, produced: ProducedCapture, model?: ModelProvenance | null): Promise<{ readonly status: "enqueued" | "duplicate"; readonly detail: StudyDetail }>;
  putAnalysis(owner: DeliveryOwner, analysis: ObservationEnvelope): Promise<{ readonly status: "enqueued" | "duplicate"; readonly detail: StudyDetail }>;
  markUnavailable(owner: DeliveryOwner, captureId: string, reason: string): Promise<void>;
  get(owner: DeliveryOwner, captureId: string): Promise<StudyDetail | null>;
  range(owner: DeliveryOwner, start: string, end: string, limit?: number): Promise<readonly StudyDetail[]>;
  savePlan(owner: DeliveryOwner, start: CapturePlanStart, stop?: CapturePlanStop, targetScope?: CaptureSubmission["targetScope"]): Promise<void>;
  plans(owner: DeliveryOwner, start: string, end: string): Promise<readonly StudyDetailPlan[]>;
  document(owner: DeliveryOwner, namespace: string, id: string): Promise<StudyDocument | null>;
  documents(owner: DeliveryOwner, namespace: string, limit?: number): Promise<readonly StudyDocument[]>;
  /** CAS and quotas are committed with the payload; callers do not hold a network transaction open. */
  putDocument(owner: DeliveryOwner, namespace: string, id: string, value: unknown, expectedRevision: number | null, ttlMs?: number): Promise<StudyDocument | null>;
  deleteDocument(owner: DeliveryOwner, namespace: string, id: string, expectedRevision: number): Promise<boolean>;
  cleanup(owner: DeliveryOwner, limit?: number): Promise<{ readonly details: number; readonly plans: number }>;
  close(): void;
}
const fail = (code: StudyStoreIssue): never => { throw new StudyStoreError(code); };
const ownerFields = ["accountId", "facilityId", "studentId", "deviceId"] as const;
const ownerKey = (owner: DeliveryOwner) => JSON.stringify(ownerFields.map(key => owner[key]));
function pinOwner(input: DeliveryOwner): DeliveryOwner {
  const owner = captureJsonSnapshot(input) as DeliveryOwner;
  if (!owner || Object.keys(owner).length !== 4 || !ownerFields.every(key => isServiceId(owner[key]))) return fail("invalid_input");
  return owner;
}
const key = (owner: DeliveryOwner, id: string) => JSON.stringify([ownerKey(owner), id]);
const bytes = (v: unknown) => new TextEncoder().encode(canonicalStudyInterval(v)).byteLength;
const same = (a: unknown, b: unknown) => canonicalStudyInterval(a) === canonicalStudyInterval(b);
const exact = (v: unknown, fields: readonly string[]) => !!v && typeof v === "object" && !Array.isArray(v)
  && Object.keys(v).length === fields.length && fields.every(field => Object.hasOwn(v, field));
const localFailures = new Set(["unsupported", "permission_required", "storage_full", "capacity_unknown", "storage_error", "index_error", "index_conflict", "file_conflict", "missing", "expired", "cancelled", "unauthorized", "busy", "invalid_input", "request_expired", "transfer_failed"]);
const instant = (ms: number) => new Date(ms).toISOString();
const numericTime = (ms: number) => Number.isSafeInteger(ms) && Number.isFinite(ms) && isServiceInstant(instant(ms));
const validLimit = (n: number) => Number.isSafeInteger(n) && n > 0 && n <= 40_000;
function code(error: unknown): StudyStoreIssue {
  if (error instanceof StudyStoreError) return error.code;
  if (error && typeof error === "object" && "name" in error) {
    if (error.name === "QuotaExceededError") return "capacity_exceeded";
    if (error.name === "VersionError") return "schema_mismatch";
  }
  return "store_unavailable";
}
function pinCapture(owner: DeliveryOwner, produced: ProducedCapture, rawModel: ModelProvenance | null = null) {
  const capture = validateCaptureSubmission(captureJsonSnapshot(produced.capture)), run = captureJsonSnapshot(produced.run);
  const local = captureJsonSnapshot(produced.local) as SaveLocalPhotoResult;
  const expectedModel = captureJsonSnapshot(rawModel) as ModelProvenance | null;
  if (!capture.ok || !isCaptureRun(run) || !sameOwner(capture.value, owner) || !sameOwner(run.binding, owner)
    || capture.value.sessionId !== run.binding.sessionId || capture.value.captureStreamId !== run.captureStreamId
    || capture.value.samplingPolicyVersion !== run.policy.version || capture.value.analysisScheduleVersion !== run.policy.analysisScheduleVersion
    || capture.value.analysisEligibility !== "eligible" || capture.value.capturePurpose !== "study_analysis"
    || !isServiceInstant(produced.scheduledAt) || !local || !["stored", "failed"].includes(local.status)
    || expectedModel !== null && !isModelProvenance(expectedModel)) return fail("invalid_input");
  if (local.status === "stored" ? !exact(local, ["status", "ref"]) || local.ref === null
    : !exact(local, ["status", "reason", "ref"]) || !localFailures.has(local.reason)) return fail("invalid_input");
  if (local.ref !== null) {
    const ref = validateLocalEvidenceRef(local.ref);
    if (!ref.ok || !sameOwner(ref.value, owner) || ref.value.captureId !== capture.value.captureId
      || ref.value.contentHash !== capture.value.imageRef?.contentHash || ref.value.evidenceId !== capture.value.imageRef?.evidenceId) return fail("invalid_input");
  }
  const prefix = run.slotIdPrefix + "_", suffix = capture.value.analysisSlotId?.slice(prefix.length);
  if (!capture.value.analysisSlotId?.startsWith(prefix) || !suffix || !/^(0|[1-9][0-9]*)$/.test(suffix)
    || !Number.isSafeInteger(Number(suffix))) return fail("invalid_input");
  return { capture: capture.value, run, local, expectedModel, scheduledAt: produced.scheduledAt, slotOrdinal: Number(suffix) };
}
function checkedDetail(raw: unknown, owner: DeliveryOwner): StudyDetail {
  const row = captureJsonSnapshot(raw) as StudyDetail;
  if (!exact(row, ["key", "ownerKey", "owner", "capture", "run", "local", "expectedModel", "scheduledAt", "slotOrdinal", "analysis", "unavailableReason", "firstSavedAt", "expiresAt"])
    || row.key !== key(owner, row.capture?.captureId) || row.ownerKey !== ownerKey(owner) || !same(row.owner, owner)
    || !(row.unavailableReason === null || typeof row.unavailableReason === "string" && /^[a-z_]{1,64}$/.test(row.unavailableReason))
    || !numericTime(row.firstSavedAt) || row.expiresAt !== row.firstSavedAt + STUDY_DETAIL_RETENTION_MS) return fail("store_corrupt");
  try {
    const pinned = pinCapture(owner, row as unknown as ProducedCapture, row.expectedModel);
    if (pinned.slotOrdinal !== row.slotOrdinal || !same(pinned.capture, row.capture)) return fail("store_corrupt");
    if (row.analysis !== null) {
      const analysis = validateObservationEnvelope(row.analysis);
      if (!analysis.ok || !sameOwner(analysis.value.scope, owner) || analysis.value.submission.captureId !== row.capture.captureId) return fail("store_corrupt");
    }
  } catch { return fail("store_corrupt"); }
  return row;
}
function planWire(start: CapturePlanStart, stop?: CapturePlanStop) {
  const { accountId: _account, binding, reading, renewal, ...rest } = start;
  void _account;
  if (Object.hasOwn(start, "renewal") && (!isStudyIntervalRenewal(renewal)
    || renewal.previousCaptureStreamId === start.captureStreamId || renewal.previousPlanId === start.planId
    || renewal.previousPlanStoppedAt > reading.capturedAt)) return { ok: false };
  const raw = { ...rest, ...binding, kind: stop ? "stop" : "start", ...(stop ?? { reading }) };
  return validateCapturePlanEventSubmission(raw);
}
function checkedPlan(raw: unknown, owner: DeliveryOwner): StudyDetailPlan {
  const row = captureJsonSnapshot(raw) as StudyDetailPlan;
  if (!exact(row, ["key", "ownerKey", "owner", "start", "stop", "targetScope", "firstSavedAt", "expiresAt"])
    || row.key !== key(owner, row.start?.planId) || row.ownerKey !== ownerKey(owner) || !same(row.owner, owner)
    || row.start.accountId !== owner.accountId || !sameOwner(row.start.binding, owner) || !planWire(row.start).ok
    || !["assigned_study_place", "unresolved"].includes(row.targetScope)
    || row.stop !== null && !planWire(row.start, row.stop).ok
    || !numericTime(row.firstSavedAt) || row.expiresAt !== row.firstSavedAt + STUDY_DETAIL_RETENTION_MS) return fail("store_corrupt");
  return row;
}
function checkedDocument(raw: unknown, owner: DeliveryOwner, namespace: string): StudyDocument {
  const row = captureJsonSnapshot(raw) as StudyDocument;
  if (!exact(row, ["key", "ownerKey", "owner", "namespace", "id", "revision", "value", "firstSavedAt", "expiresAt"])
    || row.key !== key(owner, namespace + "/" + row.id) || row.ownerKey !== ownerKey(owner) || !same(row.owner, owner)
    || row.namespace !== namespace || !isServiceId(row.id) || !Number.isSafeInteger(row.revision) || row.revision < 1
    || !numericTime(row.firstSavedAt) || !numericTime(row.expiresAt) || row.expiresAt <= row.firstSavedAt) return fail("store_corrupt");
  return row;
}
const schema = {
  details: { owner_time: ["ownerKey", "capture.capturedAt", "key"], owner_expiry: ["ownerKey", "expiresAt", "key"] },
  plans: { owner_time: ["ownerKey", "start.reading.capturedAt", "key"], owner_expiry: ["ownerKey", "expiresAt", "key"] },
  documents: { owner_namespace: ["ownerKey", "namespace", "id"] },
  counters: {},
} as const;
export interface OpenStudyDetailStoreOptions {
  readonly name: string; readonly clock: { now(): number }; readonly factory?: IDBFactory;
  readonly ranges?: Pick<typeof IDBKeyRange, "bound">;
  readonly maxRecords?: number; readonly maxPayloadBytes?: number;
}
/** IndexedDB metadata only: no image bytes, OS handles, cookie values or memory fallback. */
export async function openStudyDetailStore(options: OpenStudyDetailStoreOptions): Promise<StudyDetailStore> {
  const factory = options.factory ?? globalThis.indexedDB, ranges = options.ranges ?? globalThis.IDBKeyRange;
  const maxRecords = options.maxRecords ?? 40_000, maxPayloadBytes = options.maxPayloadBytes ?? 128 * 1024 * 1024;
  if (!isServiceId(options.name) || !factory?.open || !ranges?.bound || !validLimit(maxRecords)
    || !Number.isSafeInteger(maxPayloadBytes) || maxPayloadBytes < 1) return fail("store_unavailable");
  const now = () => { let time; try { time = options.clock.now(); if (!numericTime(time)) throw new Error(); } catch { return fail("clock_invalid"); } return time; };
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    let finished = false;
    const rejectOnce = (e: unknown) => { if (!finished) { finished = true; reject(new StudyStoreError(code(e))); } };
    let request: IDBOpenDBRequest;
    try { request = factory.open(options.name, 1); } catch (e) { rejectOnce(e); return; }
    request.onblocked = () => rejectOnce(new StudyStoreError("store_blocked"));
    request.onerror = () => rejectOnce(request.error);
    request.onupgradeneeded = event => {
      try {
        if (event.oldVersion !== 0 || request.result.objectStoreNames.length !== 0 || finished) return fail("schema_mismatch");
        for (const [name, indexes] of Object.entries(schema)) {
          const store = request.result.createObjectStore(name, { keyPath: "key" });
          for (const [name, path] of Object.entries(indexes)) store.createIndex(name, [...path]);
        }
      } catch (e) { request.transaction?.abort(); rejectOnce(e); }
    };
    request.onsuccess = () => {
      const db = request.result;
      if (finished) { db.close(); return; }
      try {
        if (db.version !== 1 || db.objectStoreNames.length !== 4) return fail("schema_mismatch");
        const tx = db.transaction(Object.keys(schema), "readonly");
        for (const [name, indexes] of Object.entries(schema)) {
          const store = tx.objectStore(name);
          if (store.keyPath !== "key" || store.autoIncrement || store.indexNames.length !== Object.keys(indexes).length) return fail("schema_mismatch");
          for (const [index, path] of Object.entries(indexes)) {
            const found = store.index(index);
            if (!same(found.keyPath, path) || found.unique || found.multiEntry) return fail("schema_mismatch");
          }
        }
      } catch (e) { db.close(); rejectOnce(e); return; }
      finished = true; resolve(db);
    };
  });
  let closed = false;
  const close = () => { closed = true; db.close(); }; db.onversionchange = close;
  const request = <T>(req: IDBRequest<T>) => new Promise<T>((resolve, reject) => {
    req.onsuccess = () => resolve(req.result); req.onerror = () => reject(new StudyStoreError(code(req.error)));
  });
  const transaction = <T>(names: readonly string[], write: boolean, work: (tx: IDBTransaction) => Promise<T>): Promise<T> => new Promise((resolve, reject) => {
    if (closed) { reject(new StudyStoreError("store_closed")); return; }
    let tx: IDBTransaction, result: T, problem: unknown;
    try { tx = db.transaction([...names], write ? "readwrite" : "readonly", write ? { durability: "strict" } : undefined); }
    catch (e) { reject(new StudyStoreError(code(e))); return; }
    tx.oncomplete = () => resolve(result);
    tx.onabort = () => reject(new StudyStoreError(code(problem ?? tx.error)));
    void work(tx).then(value => { result = value; }, e => { problem = e; try { tx.abort(); } catch { reject(new StudyStoreError(code(e))); } });
  });
  const bounded = (owner: DeliveryOwner, start: string, end: string) => ranges.bound([ownerKey(owner), start, ""], [ownerKey(owner), end, ""], false, true);
  async function budget(tx: IDBTransaction, owner: DeliveryOwner, table: string, previous: unknown, next: unknown) {
    const counters = tx.objectStore("counters"), id = key(owner, table);
    const count = await request(counters.get(id)) as { key: string; records: number; payloadBytes: number } | undefined;
    const records = (count?.records ?? 0) + (previous === undefined ? 1 : 0) - (next === undefined ? 1 : 0);
    const payloadBytes = (count?.payloadBytes ?? 0) + (next === undefined ? 0 : bytes(next)) - (previous === undefined ? 0 : bytes(previous));
    if (!Number.isSafeInteger(records) || records < 0 || !Number.isSafeInteger(payloadBytes) || payloadBytes < 0) return fail("store_corrupt");
    if (records > maxRecords || payloadBytes > maxPayloadBytes) return fail("capacity_exceeded");
    await request(counters.put({ key: id, records, payloadBytes }));
  }
  const store: StudyDetailStore = {
    async putProduced(rawOwner, produced, model = null) {
      const owner = pinOwner(rawOwner), pinned = pinCapture(owner, produced, model), firstSavedAt = now(), id = key(owner, pinned.capture.captureId);
      return transaction(["details", "counters"], true, async tx => {
        const table = tx.objectStore("details"), raw = await request(table.get(id));
        if (raw !== undefined) {
          const existing = checkedDetail(raw, owner);
          if (!same(pinned, { capture: existing.capture, run: existing.run, local: existing.local, expectedModel: existing.expectedModel, scheduledAt: existing.scheduledAt, slotOrdinal: existing.slotOrdinal })) return fail("content_conflict");
          return { status: "duplicate", detail: existing };
        }
        const detail: StudyDetail = { key: id, ownerKey: ownerKey(owner), owner, ...pinned, analysis: null, unavailableReason: null,
          firstSavedAt, expiresAt: firstSavedAt + STUDY_DETAIL_RETENTION_MS };
        await budget(tx, owner, "details", undefined, detail); await request(table.add(detail)); return { status: "enqueued", detail };
      });
    },
    async putAnalysis(rawOwner, raw) {
      const owner = pinOwner(rawOwner), checked = validateObservationEnvelope(captureJsonSnapshot(raw));
      if (!checked.ok || !sameOwner(checked.value.scope, owner)) return fail("invalid_input");
      const analysis = checked.value, id = key(owner, analysis.submission.captureId);
      return transaction(["details", "counters"], true, async tx => {
        const table = tx.objectStore("details"), raw = await request(table.get(id));
        if (raw === undefined) return fail("content_conflict");
        const previous = checkedDetail(raw, owner);
        if (previous.analysis !== null) {
          if (!same(previous.analysis, analysis)) return fail("content_conflict");
          return { status: "duplicate", detail: previous };
        }
        const detail = { ...previous, analysis, unavailableReason: null };
        await budget(tx, owner, "details", previous, detail); await request(table.put(detail)); return { status: "enqueued", detail };
      });
    },
    async markUnavailable(rawOwner, captureId, reason) {
      const owner = pinOwner(rawOwner);
      if (!isServiceId(captureId) || !/^[a-z_]{1,64}$/.test(reason)) return fail("invalid_input");
      await transaction(["details", "counters"], true, async tx => {
        const table = tx.objectStore("details"), raw = await request(table.get(key(owner, captureId)));
        if (!raw) return fail("content_conflict"); const previous = checkedDetail(raw, owner);
        if (previous.analysis) return;
        const next = { ...previous, unavailableReason: reason };
        await budget(tx, owner, "details", previous, next); await request(table.put(next));
      });
    },
    async get(rawOwner, captureId) {
      const owner = pinOwner(rawOwner); if (!isServiceId(captureId)) return fail("invalid_input");
      return transaction(["details"], false, async tx => { const raw = await request(tx.objectStore("details").get(key(owner, captureId))); return raw === undefined ? null : checkedDetail(raw, owner); });
    },
    async range(rawOwner, start, end, limit = 2_049) {
      const owner = pinOwner(rawOwner); if (!isServiceInstant(start) || !isServiceInstant(end) || start >= end || !validLimit(limit)) return fail("invalid_input");
      return transaction(["details"], false, async tx => (await request(tx.objectStore("details").index("owner_time").getAll(bounded(owner, start, end), limit))).map(raw => checkedDetail(raw, owner)));
    },
    async savePlan(rawOwner, rawStart, rawStop, targetScope = "unresolved") {
      const owner = pinOwner(rawOwner), start = captureJsonSnapshot(rawStart) as CapturePlanStart;
      const stop = rawStop === undefined ? null : captureJsonSnapshot(rawStop) as CapturePlanStop;
      if (start.accountId !== owner.accountId || !sameOwner(start.binding, owner) || !planWire(start).ok || stop !== null && !planWire(start, stop).ok
        || !["assigned_study_place", "unresolved"].includes(targetScope)) return fail("invalid_input");
      const firstSavedAt = now();
      await transaction(["plans", "counters"], true, async tx => {
        const table = tx.objectStore("plans"), id = key(owner, start.planId), raw = await request(table.get(id));
        const previous = raw === undefined ? undefined : checkedPlan(raw, owner);
        if (previous && (!same(previous.start, start) || stop !== null && previous.stop !== null && !same(previous.stop, stop)) || !previous && stop !== null) return fail("content_conflict");
        const next: StudyDetailPlan = previous ? { ...previous, stop: stop ?? previous.stop } : { key: id, ownerKey: ownerKey(owner), owner, start, stop, targetScope,
          firstSavedAt, expiresAt: firstSavedAt + STUDY_DETAIL_RETENTION_MS };
        await budget(tx, owner, "plans", previous, next); await request(table.put(next));
      });
    },
    async plans(rawOwner, start, end) {
      const owner = pinOwner(rawOwner); if (!isServiceInstant(start) || !isServiceInstant(end) || start >= end) return fail("invalid_input");
      // Include plans starting earlier in this operating day, so a plan spanning several buckets remains available.
      return transaction(["plans"], false, async tx => (await request(tx.objectStore("plans").index("owner_time").getAll(bounded(owner, start, end), 2_049))).map(raw => checkedPlan(raw, owner)));
    },
    async document(rawOwner, namespace, id) {
      const owner = pinOwner(rawOwner); if (!isServiceId(namespace) || !isServiceId(id)) return fail("invalid_input");
      return transaction(["documents"], false, async tx => { const raw = await request(tx.objectStore("documents").get(key(owner, namespace + "/" + id))); return raw === undefined ? null : checkedDocument(raw, owner, namespace); });
    },
    async documents(rawOwner, namespace, limit = 4_096) {
      const owner = pinOwner(rawOwner); if (!isServiceId(namespace) || !validLimit(limit)) return fail("invalid_input");
      return transaction(["documents"], false, async tx => (await request(tx.objectStore("documents").index("owner_namespace").getAll(
        ranges.bound([ownerKey(owner), namespace, ""], [ownerKey(owner), namespace, "\uffff"]), limit))).map(raw => checkedDocument(raw, owner, namespace)));
    },
    async putDocument(rawOwner, namespace, id, rawValue, expectedRevision, ttlMs = STUDY_DETAIL_RETENTION_MS) {
      const owner = pinOwner(rawOwner), value = captureJsonSnapshot(rawValue), firstSavedAt = now();
      if (!isServiceId(namespace) || !isServiceId(id) || !(expectedRevision === null || Number.isSafeInteger(expectedRevision) && expectedRevision > 0)
        || !Number.isSafeInteger(ttlMs) || ttlMs <= 0 || ttlMs > STUDY_DETAIL_RETENTION_MS) return fail("invalid_input");
      return transaction(["documents", "counters"], true, async tx => {
        const table = tx.objectStore("documents"), idKey = key(owner, namespace + "/" + id), raw = await request(table.get(idKey));
        const previous = raw === undefined ? undefined : checkedDocument(raw, owner, namespace);
        if ((previous?.revision ?? null) !== expectedRevision) return null;
        const next: StudyDocument = { key: idKey, ownerKey: ownerKey(owner), owner, namespace, id, value, revision: (previous?.revision ?? 0) + 1,
          firstSavedAt: previous?.firstSavedAt ?? firstSavedAt, expiresAt: previous?.expiresAt ?? firstSavedAt + ttlMs };
        await budget(tx, owner, "documents", previous, next); await request(table.put(next)); return next;
      });
    },
    async deleteDocument(rawOwner, namespace, id, expectedRevision) {
      const owner = pinOwner(rawOwner);
      if (!isServiceId(namespace) || !isServiceId(id) || !Number.isSafeInteger(expectedRevision) || expectedRevision < 1) return fail("invalid_input");
      return transaction(["documents", "counters"], true, async tx => {
        const table = tx.objectStore("documents"), idKey = key(owner, namespace + "/" + id), raw = await request(table.get(idKey));
        if (raw === undefined) return false;
        const previous = checkedDocument(raw, owner, namespace); if (previous.revision !== expectedRevision) return false;
        await budget(tx, owner, "documents", previous, undefined); await request(table.delete(idKey)); return true;
      });
    },
    async cleanup(rawOwner, limit = 128) {
      const owner = pinOwner(rawOwner), time = now(); if (!validLimit(limit)) return fail("invalid_input");
      return transaction(["details", "plans", "documents", "counters"], true, async tx => {
        const counts = { details: 0, plans: 0 };
        for (const name of ["details", "plans"] as const) {
          const table = tx.objectStore(name), found = await request(table.index("owner_expiry").getAll(
            ranges.bound([ownerKey(owner), 0, ""], [ownerKey(owner), time, "\uffff"]), limit));
          for (const raw of found) {
            const row = name === "details" ? checkedDetail(raw, owner) : checkedPlan(raw, owner);
            await budget(tx, owner, name, row, undefined); await request(table.delete(row.key)); counts[name]++;
          }
        }
        // Preparation caches expire independently of frozen packets and their receipt archives.
        // Page by the existing namespace index, including past live IDs to reach expired tails.
        const documents = tx.objectStore("documents"), pageSize = Math.min(limit, 128);
        for (const namespace of ["prepared-policy", "plan-preparation"]) {
          let after: string | null = null, scanned = 0, reclaimed = 0;
          while (scanned < maxRecords && reclaimed < limit) {
            const found = await request(documents.index("owner_namespace").getAll(ranges.bound(
              [ownerKey(owner), namespace, after ?? ""], [ownerKey(owner), namespace, "\uffff"], after !== null),
            Math.min(pageSize, maxRecords - scanned)));
            if (found.length === 0) break;
            scanned += found.length;
            for (const raw of found) {
              const row = checkedDocument(raw, owner, namespace); after = row.id;
              if (row.expiresAt <= time) {
                await budget(tx, owner, "documents", row, undefined); await request(documents.delete(row.key)); reclaimed++;
                if (reclaimed >= limit) break;
              }
            }
            if (found.length < pageSize) break;
          }
        }
        return counts;
      });
    },
    close,
  };
  return store;
}
