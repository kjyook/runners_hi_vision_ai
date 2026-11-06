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
}
export interface CapturePlanJournal {
  start(record: CapturePlanStart): Promise<void>;
  stop(record: CapturePlanStart, endpoint: CapturePlanStop): Promise<void>;
  close(): void;
}
const table = "plans";
const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);
const failed = () => new Error("plan_journal_unavailable");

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
        if (stop && existing.stop === null) plans.put({ start, stop });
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
    close: () => db.close(),
  };
}
