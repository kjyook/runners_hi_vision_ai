import { canonicalStudyInterval, validateIntervalEvidenceAck, validateIntervalEvidencePermit, type IntervalEvidenceAck, type IntervalEvidencePermit, type IntervalEvidenceScope } from "@runners-high/contracts";
export interface IntervalEvidenceProgress { readonly permit: IntervalEvidencePermit; readonly ack: IntervalEvidenceAck | null }
export interface IntervalEvidenceJournal {
  get(key: string): Promise<IntervalEvidenceProgress | null>;
  put(key: string, progress: IntervalEvidenceProgress): Promise<void>;
  pending(accountId: string, scope: IntervalEvidenceScope): Promise<readonly IntervalEvidenceProgress[]>;
  close(): void;
}
function checked(raw: unknown): IntervalEvidenceProgress {
  if (typeof raw !== "object" || raw === null || Array.isArray(raw) || Object.keys(raw).length !== 2 || !("permit" in raw) || !("ack" in raw)) throw new Error("interval_evidence_journal_corrupt");
  const permit = validateIntervalEvidencePermit(raw.permit), ack = raw.ack === null ? null : validateIntervalEvidenceAck(raw.ack);
  if (!permit.ok || ack !== null && (!ack.ok || ack.value.permitId !== permit.value.permitId || ack.value.evidenceId !== permit.value.evidenceId || ack.value.contentHash !== permit.value.contentHash)) throw new Error("interval_evidence_journal_corrupt");
  return { permit: permit.value, ack: ack?.ok ? ack.value : null };
}
/** Durable permit/ACK identity only. No photo bytes, fake summary ACKs or memory success fallback. */
export async function openIntervalEvidenceJournal(factory: IDBFactory = globalThis.indexedDB, databaseName = "rhv-interval-evidence-v1"): Promise<IntervalEvidenceJournal> {
  if (!factory) throw new Error("interval_evidence_journal_unavailable");
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const request = factory.open(databaseName, 1); let settled = false;
    request.onupgradeneeded = () => { if (!request.result.objectStoreNames.contains("progress")) request.result.createObjectStore("progress"); };
    request.onblocked = () => { settled = true; reject(new Error("interval_evidence_journal_blocked")); };
    request.onerror = () => { settled = true; reject(new Error("interval_evidence_journal_unavailable")); };
    request.onsuccess = () => { if (settled) request.result.close(); else { settled = true; resolve(request.result); } };
  });
  let closed = false; db.onversionchange = () => { closed = true; db.close(); };
  async function transaction<T>(write: boolean, key: string, operation: (store: IDBObjectStore, done: (v: T) => void, abort: () => void) => void): Promise<T> {
    if (closed || typeof key !== "string" || key.length < 1 || key.length > 1024) throw new Error("interval_evidence_journal_unavailable");
    return new Promise<T>((resolve, reject) => {
      let tx: IDBTransaction; try { tx = db.transaction("progress", write ? "readwrite" : "readonly"); } catch { reject(new Error("interval_evidence_journal_unavailable")); return; }
      let value: T; let assigned = false;
      tx.oncomplete = () => assigned ? resolve(value) : reject(new Error("interval_evidence_journal_corrupt"));
      tx.onabort = tx.onerror = () => reject(new Error("interval_evidence_journal_unavailable"));
      try { operation(tx.objectStore("progress"), v => { value = v; assigned = true; }, () => tx.abort()); } catch { tx.abort(); }
    });
  }
  return {
    get: key => transaction(false, key, (store, done, abort) => { const r = store.get(key); r.onsuccess = () => { try { done(r.result === undefined ? null : checked(r.result)); } catch { abort(); } }; }),
    async pending(accountId, scope) {
      return transaction(false, "pending", (store, done, abort) => {
        const entries: IntervalEvidenceProgress[] = []; const request = store.openCursor(); let scanned = 0;
        request.onsuccess = () => { const cursor = request.result; if (!cursor) { done(entries); return; }
          try { if (++scanned > 1024 || typeof cursor.key !== "string") { abort(); return; }
            const identity: unknown = JSON.parse(cursor.key);
            if (!Array.isArray(identity) || identity.length !== 6) { abort(); return; }
            if (identity[0] === accountId && identity[1] === scope.facilityId && identity[2] === scope.studentId && identity[3] === scope.deviceId) {
              const value = checked(cursor.value);
              if (identity[4] !== value.permit.captureId || identity[5] !== value.permit.contentHash || value.permit.facilityId !== scope.facilityId || value.permit.studentId !== scope.studentId || value.permit.deviceId !== scope.deviceId) { abort(); return; }
              if (value.ack === null) entries.push(value);
            }
            cursor.continue();
          } catch { abort(); }
        };
      });
    },
    async put(key, input) {
      const progress = checked(input);
      await transaction<void>(true, key, (store, done, abort) => { const r = store.get(key); r.onsuccess = () => {
        try { const old = r.result === undefined ? null : checked(r.result);
          if (old?.ack && canonicalStudyInterval(old) !== canonicalStudyInterval(progress)) { abort(); return; }
          if (old && progress.permit.permitId === old.permit.permitId && progress.permit.fence < old.permit.fence) { abort(); return; }
          const count = store.count(); count.onsuccess = () => { if (r.result === undefined && count.result >= 1024) { abort(); return; } store.put(progress, key); done(undefined); };
        } catch { abort(); }
      }; });
    },
    close() { closed = true; db.close(); },
  };
}
