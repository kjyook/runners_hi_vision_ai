import { canonicalStudyInterval, isServiceId, isObservationHash, validateIntervalEvidenceAck, validateIntervalEvidencePermit, type IntervalEvidenceAck, type IntervalEvidencePermit, type IntervalEvidenceScope } from "@runners-high/contracts";
export interface IntervalEvidenceProgress { readonly permit: IntervalEvidencePermit; readonly ack: IntervalEvidenceAck | null }
export interface IntervalEvidenceJournal {
  get(key: string): Promise<IntervalEvidenceProgress | null>;
  put(key: string, progress: IntervalEvidenceProgress): Promise<void>;
  pending(accountId: string, scope: IntervalEvidenceScope): Promise<readonly IntervalEvidenceProgress[]>;
  close(): void;
}
const MAX_RECORDS = 1024;
// Existing server photo TTL, also enforced by validateIntervalEvidenceAck; not a new retention policy.
const SERVER_PHOTO_RETENTION_MS = 604_800_000;
type Identity = readonly [string, string, string, string, string, string];
const corrupt = () => new Error("interval_evidence_journal_corrupt");
const unavailable = () => new Error("interval_evidence_journal_unavailable");
function identity(key: unknown): Identity {
  if (typeof key !== "string" || key.length < 1 || key.length > 1024) throw corrupt();
  let value: unknown; try { value = JSON.parse(key); } catch { throw corrupt(); }
  if (!Array.isArray(value) || value.length !== 6 || !value.slice(0, 5).every(isServiceId) || !isObservationHash(value[5])
    || canonicalStudyInterval(value) !== key) throw corrupt();
  return value as unknown as Identity;
}
function checked(raw: unknown, key: Identity): IntervalEvidenceProgress {
  if (typeof raw !== "object" || raw === null || Array.isArray(raw) || ![Object.prototype, null].includes(Object.getPrototypeOf(raw))) throw corrupt();
  const fields = Reflect.ownKeys(raw), permitField = Object.getOwnPropertyDescriptor(raw, "permit"), ackField = Object.getOwnPropertyDescriptor(raw, "ack");
  if (fields.length !== 2 || !permitField?.enumerable || !("value" in permitField) || !ackField?.enumerable || !("value" in ackField)) throw corrupt();
  const permit = validateIntervalEvidencePermit(permitField.value), ack = ackField.value === null ? null : validateIntervalEvidenceAck(ackField.value);
  if (!permit.ok || ack !== null && (!ack.ok || ack.value.permitId !== permit.value.permitId || ack.value.evidenceId !== permit.value.evidenceId || ack.value.contentHash !== permit.value.contentHash || Date.parse(ack.value.storedAt) >= Date.parse(permit.value.expiresAt))) throw corrupt();
  const p = permit.value;
  if (key[1] !== p.facilityId || key[2] !== p.studentId || key[3] !== p.deviceId || key[4] !== p.captureId || key[5] !== p.contentHash) throw corrupt();
  return { permit: p, ack: ack?.ok ? ack.value : null };
}
const recoveryEnd = (value: IntervalEvidenceProgress): number => value.ack !== null ? Date.parse(value.ack.serverExpiresAt)
  // A lost 200 ACK can be recovered after the 120s permit ends. Server commit/recovery requires
  // storedAt < permit.expiresAt, so this bound outlives every possible original storedAt + 7-day TTL.
  : Date.parse(value.permit.expiresAt) + SERVER_PHOTO_RETENTION_MS;
const sameOwner = (key: Identity, owner: readonly string[]) => key.slice(0, 4).every((v, i) => v === owner[i]);
/** Durable permit/ACK identity only. No photo bytes, fake summary ACKs or memory success fallback. */
export async function openIntervalEvidenceJournal(factory: IDBFactory = globalThis.indexedDB, databaseName = "rhv-interval-evidence-v1", now: () => number = Date.now): Promise<IntervalEvidenceJournal> {
  if (!factory) throw unavailable();
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const request = factory.open(databaseName, 1); let settled = false;
    request.onupgradeneeded = () => { if (!request.result.objectStoreNames.contains("progress")) request.result.createObjectStore("progress"); };
    request.onblocked = () => { settled = true; reject(new Error("interval_evidence_journal_blocked")); };
    request.onerror = () => { settled = true; reject(unavailable()); };
    request.onsuccess = () => { if (settled) request.result.close(); else { settled = true; resolve(request.result); } };
  });
  let closed = false; db.onversionchange = () => { closed = true; db.close(); };
  function clock(): number { let at: number; try { at = now(); } catch { throw unavailable(); } if (!Number.isSafeInteger(at) || at < 0 || !Number.isFinite(new Date(at).getTime())) throw unavailable(); return at; }
  async function transaction<T>(write: boolean, operation: (store: IDBObjectStore, done: (v: T) => void, abort: (error?: Error) => void) => void): Promise<T> {
    if (closed) throw unavailable();
    return new Promise<T>((resolve, reject) => {
      let tx: IDBTransaction; try { tx = db.transaction("progress", write ? "readwrite" : "readonly"); } catch { reject(unavailable()); return; }
      let value: T; let assigned = false, failure: Error = unavailable();
      const abort = (error = unavailable()) => { failure = error; tx.abort(); };
      tx.oncomplete = () => assigned ? resolve(value) : reject(corrupt());
      tx.onabort = () => reject(failure);
      try { operation(tx.objectStore("progress"), v => { value = v; assigned = true; }, abort); } catch { abort(); }
    });
  }
  function prune(store: IDBObjectStore, owner: readonly string[], at: number, done: (retained: number, pending: IntervalEvidenceProgress[]) => void, abort: (e?: Error) => void): void {
    const request = store.openCursor(); let scanned = 0, retained = 0; const pending: IntervalEvidenceProgress[] = [];
    request.onsuccess = () => {
      const cursor = request.result; if (!cursor) { done(retained, pending); return; }
      try {
        if (++scanned > MAX_RECORDS) throw corrupt();
        const key = identity(cursor.key), value = checked(cursor.value, key), owned = sameOwner(key, owner);
        // Validate even foreign rows. Unknown/corrupt records abort the whole transaction, including earlier deletes.
        if (owned && recoveryEnd(value) <= at) cursor.delete();
        else { retained++; if (owned && value.ack === null) pending.push(value); }
        cursor.continue();
      } catch { abort(corrupt()); }
    };
  }
  return {
    get: async key => { const id = identity(key); return transaction(false, (store, done, abort) => { const r = store.get(key); r.onsuccess = () => { try { done(r.result === undefined ? null : checked(r.result, id)); } catch { abort(corrupt()); } }; }); },
    async pending(accountId, scope) {
      const owner = [accountId, scope.facilityId, scope.studentId, scope.deviceId]; if (!owner.every(isServiceId)) throw corrupt(); const at = clock();
      // Resume runs before new batches. Prune here too, instead of retrying 1,024 irrecoverable receipts.
      return transaction(true, (store, done, abort) => prune(store, owner, at, (_retained, pending) => done(pending), abort));
    },
    async put(key, input) {
      const id = identity(key), progress = checked(input, id), at = clock();
      if (recoveryEnd(progress) <= at) throw new Error("interval_evidence_journal_expired");
      await transaction<void>(true, (store, done, abort) => prune(store, id.slice(0, 4), at, retained => {
        const r = store.get(key); r.onsuccess = () => {
          try {
            const old = r.result === undefined ? null : checked(r.result, id);
            if (old?.ack && canonicalStudyInterval(old) !== canonicalStudyInterval(progress)) throw corrupt();
            if (old && progress.permit.permitId === old.permit.permitId && (progress.permit.fence < old.permit.fence
              || progress.permit.fence === old.permit.fence && canonicalStudyInterval(old.permit) !== canonicalStudyInterval(progress.permit))) throw corrupt();
            if (old === null && retained >= MAX_RECORDS) throw unavailable();
            store.put(progress, key); done(undefined);
          } catch { abort(); }
        };
      }, abort));
    },
    close() { closed = true; db.close(); },
  };
}
