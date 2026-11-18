import { setImmediate } from "node:timers";
const { structuredClone, DOMException, queueMicrotask } = globalThis;
const tick = () => new Promise(resolve => setImmediate(resolve));
const strings = names => ({ length: names.length, contains: name => names.includes(name) });
const path = (value,key) => key.split(".").reduce((v,field) => v[field],value);
const keyOf = (value,key) => JSON.stringify(Array.isArray(key) ? key.map(k=>path(value,k)) : path(value,key));
const clone = value => structuredClone(value);
const compare = (a, b) => {
  if (Array.isArray(a) && Array.isArray(b)) { for (let i = 0; i < Math.min(a.length, b.length); i++) { const result = compare(a[i], b[i]); if (result) return result; } return a.length - b.length; }
  return a < b ? -1 : a > b ? 1 : 0;
};
export const deliveryIdbKeyRanges = { bound(lower, upper, lowerOpen = false, upperOpen = false) { return { lower, upper, lowerOpen, upperOpen }; } };
const inRange = (key, query) => query === undefined || query === null || ("lower" in Object(query)
  ? (compare(key, query.lower) > 0 || !query.lowerOpen && compare(key, query.lower) === 0)
    && (compare(key, query.upper) < 0 || !query.upperOpen && compare(key, query.upper) === 0)
  : compare(key, query) === 0);
// Controlled serialized transaction fixture only; not browser IndexedDB/disk proof.
export function createDeliveryIdbFixture() {
  const definitions = new Map(), rows = new Map(), queue = [], transactions = [], connections = [];
  let active = null, nextFault = null, nextHold = false, held = null;
  let blocked = false, version = 0, lastRequest;
  function storeApi(name, tx) {
    const definition = definitions.get(name);
    if (!definition) throw new DOMException("private db path", "NotFoundError");
    const request = (action) => {
      if (tx.terminal) throw new DOMException("private db path", "TransactionInactiveError");
      const req = { result: undefined, error: null, onsuccess: null, onerror: null };
      tx.jobs.push(() => {
        try { req.result = action(); req.onsuccess?.({ target: req }); }
        catch (error) { req.error = error; tx.error = error; req.onerror?.({ target: req }); tx.onerror?.({ target: tx }); tx.abort(); }
      });
      if (active === tx) schedule(tx);
      return req;
    };
    const write = (value, create) => request(() => {
      if (tx.mode !== "readwrite") throw new DOMException("private", "ReadOnlyError");
      const table = tx.data.get(name), key = keyOf(value, definition.keyPath);
      if (create && table.has(key)) throw new DOMException("private", "ConstraintError");
      for (const index of definition.indexes.values()) {
        for (const [oldKey, prior] of table) {
          if (oldKey !== key && index.unique && keyOf(prior, index.keyPath) === keyOf(value, index.keyPath))
            throw new DOMException("private", "ConstraintError");
        }
      }
      table.set(key, clone(value)); return key;
    });
    return { keyPath: definition.keyPath, autoIncrement: false,
      get indexNames() { return strings([...definition.indexes.keys()]); },
      index(indexName) {
        const index = definition.indexes.get(indexName);
        if (!index) throw new DOMException("private", "NotFoundError");
        return { ...index, getAll(query, count) { return request(() => [...tx.data.get(name).values()]
          .filter(row => inRange(JSON.parse(keyOf(row, index.keyPath)), query))
          .sort((a, b) => compare(JSON.parse(keyOf(a, index.keyPath)), JSON.parse(keyOf(b, index.keyPath))))
          .slice(0, count).map(clone)); } };
      },
      get(key) { return request(() => clone(tx.data.get(name).get(JSON.stringify(key)))); },
      getAll() { return request(() => [...tx.data.get(name).values()].map(clone)); },
      delete(key) { return request(() => tx.data.get(name).delete(JSON.stringify(key))); },
      add(value) { return write(value, true); }, put(value) { return write(value, false); } };
  }
  function pump() {
    if (active || queue.length === 0) return;
    active = queue.shift();
    active.data = new Map([...rows].map(([name, values]) => [name, new Map([...values].map(([key, value]) => [key, clone(value)]))]));
    schedule(active);
  }
  function finish(tx, commit) {
    if (tx.terminal) return;
    tx.terminal = true;
    if (commit && tx.mode === "readwrite") for (const name of tx.stores) rows.set(name, tx.data.get(name));
    if (active === tx) active = null;
    else { const i = queue.indexOf(tx); if (i >= 0) queue.splice(i, 1); }
    queueMicrotask(() => { (commit ? tx.oncomplete : tx.onabort)?.({ target: tx }); pump(); });
  }
  function schedule(tx) {
    if (tx.scheduled || tx.terminal) return;
    tx.scheduled = true;
    setImmediate(() => {
      tx.scheduled = false;
      if (tx.terminal || active !== tx) return;
      const job = tx.jobs.shift();
      if (job) { job(); schedule(tx); return; }
      if (tx.hold) { held = tx; return; }
      if (tx.fault) { tx.error = new DOMException("PRIVATE DISK PATH", tx.fault); tx.onerror?.({ target: tx }); finish(tx, false); }
      else finish(tx, true);
    });
  }
  function connection() {
    const db = { version: 1, closed: false, onversionchange: null, onclose: null,
      get objectStoreNames() { return strings([...definitions.keys()]); },
      close() { db.closed = true; },
      createObjectStore(name, options) {
        definitions.set(name, { keyPath: options.keyPath, indexes: new Map() }); rows.set(name, new Map());
        return { createIndex(indexName, keyPath, opts) { definitions.get(name).indexes.set(indexName,
          { keyPath, unique: opts?.unique ?? false, multiEntry: false }); } };
      },
      transaction(stores, mode, options) {
        if (db.closed) throw new DOMException("PRIVATE", "InvalidStateError");
        const tx = { stores, mode, options, jobs: [], data: null, scheduled: false, terminal: false,
          error: null, oncomplete: null, onerror: null, onabort: null, hold: nextHold, fault: nextFault,
          objectStore(name) { return storeApi(name, tx); }, abort() { finish(tx, false); } };
        nextHold = false; nextFault = null; transactions.push(tx); queue.push(tx); setImmediate(pump); return tx;
      } };
    connections.push(db); return db;
  }
  const factory = { open(name, requestedVersion) {
    const req = { result: undefined, error: null, transaction: null, onsuccess: null,
      onerror: null, onblocked: null, onupgradeneeded: null };
    lastRequest = req;
    const proceed = () => {
      if (version > requestedVersion) { req.error = new DOMException("PRIVATE", "VersionError"); req.onerror?.(); return; }
      const db = connection(); req.result = db;
      if (version === 0) {
        let aborted = false; req.transaction = { abort() { aborted = true; } };
        req.onupgradeneeded?.({ oldVersion: 0, newVersion: requestedVersion });
        if (aborted) { req.error = new DOMException("PRIVATE", "AbortError"); req.onerror?.(); return; }
        version = requestedVersion;
      }
      req.onsuccess?.();
    };
    req.unblock = proceed;
    setImmediate(() => { if (blocked) req.onblocked?.(); else proceed(); }); return req;
  } };
  return { factory, definitions, rows, transactions, connections,
    holdNext() { nextHold = true; }, faultNext(name) { nextFault = name; },
    async release() { while (!held) await tick(); const tx = held; held = null; tx.hold = false; schedule(tx); },
    async untilHeld() { while (!held) await tick(); },
    setVersion(v) { version = v; }, block() { blocked = true; }, unblock() { lastRequest.unblock(); },
    corrupt(key,value) { rows.get("entries").set(JSON.stringify(key),value); } };
}
