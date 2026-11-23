import { validateCapturePlanEventSubmission, type CapturePlanEventSubmission, type StudyIntervalRenewal } from "@runners-high/contracts";
import type { DeliveryOwner } from "./delivery-types.ts";
import type { CaptureSessionBinding, CaptureTimeReading } from "../../lib/capture/types.ts";

/** Local record only. A later server verifier must check the original clock and policy receipts. */
export interface CapturePlanStart {
  readonly schemaVersion: 1;
  /** Also the prefix used in the existing analysisSlotId. */
  readonly planId: string;
  readonly accountId: string;
  readonly binding: CaptureSessionBinding;
  readonly captureStreamId: string;
  readonly bindingRevision: string;
  readonly settingsVersion: string;
  readonly policyReceiptId: string | null;
  readonly policyHash: string | null;
  readonly samplingPolicyVersion: string;
  readonly analysisScheduleVersion: string;
  readonly cadenceMs: number;
  readonly reading: CaptureTimeReading;
  readonly renewal?: StudyIntervalRenewal;
}
export interface CapturePlanStop {
  readonly reading: CaptureTimeReading | null;
  readonly reason: string;
  /** False when the attempt ended before the scheduler allowed any frames. */
  readonly captureEnabled: boolean;
}
interface Row {
  readonly start: CapturePlanStart;
  /** An absent STOP remains unknown even after reload or a later START. */
  readonly stop: CapturePlanStop | null;
  readonly queued?: Readonly<Partial<Record<CapturePlanEventSubmission["kind"], true>>>;
}
export interface CapturePlanJournal {
  start(record: CapturePlanStart): Promise<void>;
  stop(record: CapturePlanStart, endpoint: CapturePlanStop): Promise<void>;
  pending(owner: DeliveryOwner, limit: number): Promise<readonly CapturePlanEventSubmission[]>;
  markQueued(owner: DeliveryOwner, event: CapturePlanEventSubmission): Promise<void>;
  close(): void;
}
const table = "plans";
const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);
const failed = () => new Error("plan_journal_unavailable");

function belongs(row: Row, owner: DeliveryOwner): boolean {
  return row.start.accountId === owner.accountId && (["facilityId", "studentId", "deviceId"] as const)
    .every(key => row.start.binding[key] === owner[key]);
}
function wire(row: Row, kind: CapturePlanEventSubmission["kind"]): CapturePlanEventSubmission {
  const { start } = row;
  const common = { schemaVersion: start.schemaVersion, planId: start.planId, ...start.binding,
    captureStreamId: start.captureStreamId, bindingRevision: start.bindingRevision, settingsVersion: start.settingsVersion,
    policyReceiptId: start.policyReceiptId, policyHash: start.policyHash, samplingPolicyVersion: start.samplingPolicyVersion,
    analysisScheduleVersion: start.analysisScheduleVersion, cadenceMs: start.cadenceMs };
  const raw = kind === "start" ? { ...common, kind, reading: start.reading } : { ...common, kind, ...row.stop };
  const event = validateCapturePlanEventSubmission(raw);
  if (!event.ok) throw failed();
  return event.value;
}

export function openCapturePlanJournal(name: string, factory = globalThis.indexedDB): Promise<CapturePlanJournal> {
  return new Promise((resolve, reject) => {
    if (!factory) { reject(failed()); return; }
    let blocked = false;
    const request = factory.open(name, 1);
    request.onupgradeneeded = () => request.result.createObjectStore(table, { keyPath: "start.planId" });
    request.onblocked = () => { blocked = true; reject(failed()); };
    request.onerror = () => reject(failed());
    request.onsuccess = () => {
      const db = request.result;
      if (blocked || db.objectStoreNames.length !== 1 || !db.objectStoreNames.contains(table)) {
        db.close(); reject(failed()); return;
      }
      db.onversionchange = () => db.close();
      resolve(journal(db));
    };
  });
}

function journal(db: IDBDatabase): CapturePlanJournal {
  function write(start: CapturePlanStart, stop: CapturePlanStop | null): Promise<void> {
    return new Promise((resolve, reject) => {
      const tx = db.transaction([table], "readwrite", { durability: "strict" });
      let conflict = false;
      tx.oncomplete = () => resolve();
      tx.onabort = () => reject(conflict ? new Error("plan_conflict") : tx.error ?? new DOMException("", "AbortError"));
      const plans = tx.objectStore(table);
      const lookup = plans.get(start.planId);
      lookup.onsuccess = () => {
        const existing = lookup.result as Row | undefined;
        if (existing === undefined && stop === null) { plans.add({ start, stop }); return; }
        if (!existing || !same(existing.start, start) || (stop && existing.stop !== null && !same(existing.stop, stop))) {
          conflict = true; tx.abort(); return;
        }
        if (stop && existing.stop === null) plans.put({ ...existing, start, stop });
      };
    });
  }
  async function save(start: CapturePlanStart, stop: CapturePlanStop | null): Promise<void> {
    // Retry one aborted transaction with the exact same sample. Conflicts and quota errors are final.
    try { await write(start, stop); }
    catch (error) {
      if (!(error instanceof DOMException) || error.name !== "AbortError") throw error;
      await write(start, stop);
    }
  }
  return {
    start: record => save(structuredClone(record), null),
    stop: (record, endpoint) => save(structuredClone(record), structuredClone(endpoint)),
    pending: (owner, limit) => new Promise((resolve, reject) => {
      if (!Number.isSafeInteger(limit) || limit < 1) { reject(failed()); return; }
      const tx = db.transaction([table], "readonly");
      const batch: CapturePlanEventSubmission[] = [];
      const plans = tx.objectStore(table);
      tx.onabort = () => reject(failed());
      tx.oncomplete = () => resolve(Object.freeze(batch));
      function add(row: Row) {
        if (!belongs(row, owner)) return;
        if (!row.queued?.start && batch.length < limit) batch.push(wire(row, "start"));
        if (row.stop !== null && !row.queued?.stop && batch.length < limit) batch.push(wire(row, "stop"));
      }
      const request = plans.openCursor();
      request.onsuccess = () => {
        const cursor = request.result;
        if (!cursor) return;
        try {
          add(cursor.value as Row);
          if (batch.length < limit) cursor.continue();
        } catch { tx.abort(); }
      };
    }),
    markQueued: (owner, event) => new Promise((resolve, reject) => {
      const tx = db.transaction([table], "readwrite", { durability: "strict" });
      tx.oncomplete = () => resolve();
      tx.onabort = () => reject(failed());
      const plans = tx.objectStore(table);
      const request = plans.get(event.planId);
      request.onsuccess = () => {
        try {
          const row = request.result as Row | undefined;
          if (!row || !belongs(row, owner) || !same(wire(row, event.kind), event)) throw failed();
          if (!row.queued?.[event.kind]) plans.put({ ...row, queued: { ...row.queued, [event.kind]: true } });
        } catch { tx.abort(); }
      };
    }),
    close: () => db.close(),
  };
}
