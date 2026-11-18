import test from "node:test";
import assert from "node:assert/strict";
import { canonicalStudyInterval } from "@runners-high/contracts";
import { openIntervalEvidenceJournal } from "./interval-evidence-store.ts";
const { structuredClone, setImmediate, queueMicrotask } = globalThis;
const DAY7 = 604_800_000, base = Date.parse("2026-11-18T00:00:00.000Z"), at = n => new Date(base + n).toISOString();
const scope = { facilityId: "facility", studentId: "student", deviceId: "device" };
function entry(id, { requested = 0, ack = false, stored = requested + 1, account = "account", ownScope = scope } = {}) {
  const permit = { schemaVersion: 1, permitId: "permit-" + id, fence: 1, source: { intervalId: "interval-" + id, revision: 1, batchId: "batch-" + id, contentHash: "b".repeat(64) }, ...ownScope,
    captureId: "capture-" + id, evidenceId: "evidence-" + id, contentHash: "a".repeat(64), capturedAt: at(requested), mimeType: "image/jpeg", byteSize: 5, reason: "phone_interaction_observed", episodeKey: "episode-" + id, requestedAt: at(requested), expiresAt: at(requested + 120_000) };
  const progress = { permit, ack: ack ? { permitId: permit.permitId, assetId: "asset-" + id, evidenceId: permit.evidenceId, contentHash: permit.contentHash, storedAt: at(stored), serverExpiresAt: at(stored + DAY7) } : null };
  return { key: canonicalStudyInterval([account, ownScope.facilityId, ownScope.studentId, ownScope.deviceId, permit.captureId, permit.contentHash]), progress };
}
// Out-of-line keys and serialized readwrite requests only; native Chrome is tested separately.
function journalIdbFixture() {
  let table = new Map(), active = null, failNext = false, scans = 0; const queue = [], connections = [], commits = [];
  const clone = value => structuredClone(value), strings = { contains: name => name === "progress" };
  function pump() { if (active || !queue.length) return; active = queue.shift(); active.data = new Map([...table].map(([k,v]) => [k,clone(v)])); schedule(active); }
  function finish(tx, commit) { if (tx.done) return; tx.done = true; if (commit && tx.write) { table = tx.data; commits.push(clone([...table])); } active = null; queueMicrotask(() => { (commit ? tx.oncomplete : tx.onabort)?.(); pump(); }); }
  function schedule(tx) { if (tx.scheduled || tx.done) return; tx.scheduled = true; setImmediate(() => { tx.scheduled = false; if (tx.done || active !== tx) return; const job = tx.jobs.shift(); if (job) { try { job(); } catch { finish(tx,false); } schedule(tx); } else finish(tx,!tx.fail); }); }
  function connection() {
    const db = { closed: false, objectStoreNames: strings, close() { db.closed = true; }, createObjectStore() {},
      transaction(_store, mode) {
        if (db.closed) throw Error("closed"); const tx = { write: mode === "readwrite", data: null, done: false, jobs: [], scheduled: false, fail: failNext, abort() { finish(tx,false); }, objectStore() { return store; } }; failNext = false;
        const request = work => { const r = { result: undefined, onsuccess: null }; tx.jobs.push(() => { r.result = work(); r.onsuccess?.(); }); if (active === tx) schedule(tx); return r; };
        const store = { get: k => request(() => clone(tx.data.get(k))), count: () => request(() => tx.data.size), put: (v,k) => request(() => { if (!tx.write) throw Error("readonly"); tx.data.set(k,clone(v)); }), delete: k => request(() => { if (!tx.write) throw Error("readonly"); tx.data.delete(k); }),
          openCursor() {
            const r = { result: null, onsuccess: null }, keys = () => [...tx.data.keys()].sort(); let after = null;
            const next = () => { scans++; const k = keys().find(k => after === null || k > after); r.result = k === undefined ? null : { key: k, value: clone(tx.data.get(k)), delete: () => store.delete(k), continue() { after = k; tx.jobs.push(next); } }; r.onsuccess?.(); };
            tx.jobs.push(next); if (active === tx) schedule(tx); return r;
          } };
        queue.push(tx); setImmediate(pump); return tx;
      } };
    connections.push(db); return db;
  }
  return { factory: { open() { const r = { result: null, onupgradeneeded: null, onsuccess: null }; setImmediate(() => { r.result = connection(); r.onupgradeneeded?.(); r.onsuccess?.(); }); return r; } },
    seed(rows) { for (const r of rows) table.set(r.key,clone(r.progress)); }, rows: () => clone(table), connections, commits, faultNext() { failNext = true; }, get scans() { return scans; } };
}
async function harness(now = base) { const idb = journalIdbFixture(), clock = { now }, open = () => openIntervalEvidenceJournal(idb.factory, "journal", () => clock.now); return { idb, clock, open, journal: await open() }; }

test("expired acknowledged lifetime cap is reclaimed atomically before a new permit is persisted", async () => {
  const h = await harness(base + DAY7 + 120_000); h.idb.seed(Array.from({ length: 1024 }, (_,i) => entry("old-"+i,{ack:true})));
  const current = entry("new",{requested:DAY7+120_000}); await h.journal.put(current.key,current.progress);
  assert.equal(h.idb.rows().size,1); assert.deepEqual(await h.journal.get(current.key),current.progress); h.journal.close();
});
test("pending prunes unrecoverable entries before resume but retains uncertain ACK loss until permit expiry plus seven days", async () => {
  const h = await harness(base+DAY7+119_998), uncertain = entry("uncertain"), expired = entry("expired",{requested:-1_000}); h.idb.seed([uncertain,expired]);
  assert.deepEqual(await h.journal.pending("account",scope),[uncertain.progress]); assert.equal(h.idb.rows().has(expired.key),false); assert.equal(h.idb.rows().has(uncertain.key),true);
  const original = entry("uncertain",{ack:true,stored:119_999}).progress; await h.journal.put(uncertain.key,original); assert.deepEqual(await h.journal.get(uncertain.key),original);
  h.journal.close(); const reopened = await h.open(); assert.deepEqual(await reopened.get(uncertain.key),original); reopened.close();
});
test("ACK uses its original exact server expiry rather than the shorter permit expiry", async () => {
  const item = entry("ack",{ack:true,stored:119_999}), h = await harness(base+DAY7+119_998); h.idb.seed([item]);
  await h.journal.pending("account",scope); assert.deepEqual(await h.journal.get(item.key),item.progress);
  h.clock.now++; await h.journal.pending("account",scope); assert.equal(await h.journal.get(item.key),null); h.journal.close();
});
test("pending is removed at the conservative exact recovery boundary without inventing a stored ACK", async () => {
  const h = await harness(base+DAY7+120_000), item = entry("uncertain"); h.idb.seed([item]); assert.deepEqual(await h.journal.pending("account",scope),[]); assert.equal(await h.journal.get(item.key),null); h.journal.close();
});
test("live capacity stays 1024 and concurrent tabs cannot both claim the last reclaimed slot", async () => {
  const h = await harness(base+DAY7+120_000), live = Array.from({length:1023},(_,i)=>entry("live-"+i,{requested:DAY7})), expired = entry("old",{ack:true}); h.idb.seed([...live,expired]); const other = await h.open();
  const one = entry("one",{requested:DAY7+120_000}),two = entry("two",{requested:DAY7+120_000}); const results = await Promise.allSettled([h.journal.put(one.key,one.progress),other.put(two.key,two.progress)]);
  assert.equal(results.filter(r=>r.status==="fulfilled").length,1); assert.equal(h.idb.rows().size,1024); assert.equal(h.idb.rows().has(expired.key),false); for(const row of live)assert.deepEqual(h.idb.rows().get(row.key),row.progress); h.journal.close();other.close();
});
test("cleanup is owner isolated; foreign expired records are preserved and not returned", async () => {
  const h = await harness(base+DAY7+120_000), own = entry("own"), foreign = entry("foreign",{account:"other"}), device = entry("device",{ownScope:{...scope,deviceId:"other-device"}});h.idb.seed([own,foreign,device]);
  assert.deepEqual(await h.journal.pending("account",scope),[]); assert.equal(h.idb.rows().size,2);assert.deepEqual(h.idb.rows().get(foreign.key),foreign.progress);assert.deepEqual(h.idb.rows().get(device.key),device.progress);h.journal.close();
});
test("unknown or corrupt rows abort and roll back earlier expired deletions", async () => {
  for(const bad of [{key:"invalid",progress:entry("bad").progress},{...entry("bad"),progress:{...entry("bad").progress,extra:true}},{...entry("bad"),progress:{...entry("bad").progress,permit:{...entry("bad").progress.permit,studentId:"foreign"}}}]){
    const h=await harness(base+DAY7+120_000),old=entry("aaa-old",{ack:true});h.idb.seed([old,bad]);const before=h.idb.rows(),next=entry("new",{requested:DAY7+120_000});await assert.rejects(h.journal.put(next.key,next.progress));assert.deepEqual(h.idb.rows(),before);h.journal.close();
  }
});
test("record/key binding and same-fence immutable permit/ACK identity fail closed",async()=>{
  const h=await harness(),item=entry("one");await assert.rejects(h.journal.put(entry("other").key,item.progress));await assert.rejects(h.journal.get("not-json"));await h.journal.put(item.key,item.progress);
  await assert.rejects(h.journal.put(item.key,{...item.progress,permit:{...item.progress.permit,source:{...item.progress.permit.source,batchId:"different"}}}));
  const acked=entry("one",{ack:true}).progress;await h.journal.put(item.key,acked);await assert.rejects(h.journal.put(item.key,item.progress));assert.deepEqual(await h.journal.get(item.key),acked);h.journal.close();
});
test("transaction abort rolls cleanup and insertion back; closed handles refuse later work",async()=>{
  const h=await harness(base+DAY7+120_000),old=entry("old",{ack:true}),next=entry("new",{requested:DAY7+120_000});h.idb.seed([old]);const before=h.idb.rows();h.idb.faultNext();await assert.rejects(h.journal.put(next.key,next.progress));assert.deepEqual(h.idb.rows(),before);h.journal.close();await assert.rejects(h.journal.put(next.key,next.progress));const reopened=await h.open();await reopened.put(next.key,next.progress);assert.equal(h.idb.rows().size,1);reopened.close();
});
test("oversized/corrupt journals do not trigger an unbounded scan or silently repair to success",async()=>{
  const h=await harness(base+DAY7+120_000);h.idb.seed(Array.from({length:1025},(_,i)=>entry("old-"+i,{ack:true})));const before=h.idb.rows();await assert.rejects(h.journal.pending("account",scope));assert.deepEqual(h.idb.rows(),before);assert.ok(h.idb.scans<=1025);h.journal.close();
});

test("backwards time conservatively retains recovery; invalid now cannot delete or insert",async()=>{
 const h=await harness(base+DAY7+119_998),item=entry("uncertain");h.idb.seed([item]);h.clock.now=base;assert.deepEqual(await h.journal.pending("account",scope),[item.progress]);
 const before=h.idb.rows();for(const bad of [NaN,Infinity,-1,.5,Number.MAX_SAFE_INTEGER]){h.clock.now=bad;await assert.rejects(h.journal.pending("account",scope));const next=entry("new");await assert.rejects(h.journal.put(next.key,next.progress));assert.deepEqual(h.idb.rows(),before);}h.journal.close();
});
test("expired new input and getter/key aliases never manufacture a durable journal success",async()=>{
 const h=await harness(base+DAY7+120_000),old=entry("old",{ack:true});await assert.rejects(h.journal.put(old.key,old.progress));assert.equal(h.idb.rows().size,0);
 const fresh=entry("new",{requested:DAY7+120_000});let reads=0;const getter={ack:null};Object.defineProperty(getter,"permit",{enumerable:true,get(){reads++;return fresh.progress.permit;}});await assert.rejects(h.journal.put(fresh.key,getter));assert.equal(reads,0);
 await assert.rejects(h.journal.put(" "+fresh.key,fresh.progress));assert.equal(h.idb.rows().size,0);h.journal.close();
});
test("default two-argument callsite remains usable with the current clock",async()=>{
 const idb=journalIdbFixture(),journal=await openIntervalEvidenceJournal(idb.factory,"default"),live=entry("default",{requested:Date.now()-base});await journal.put(live.key,live.progress);assert.deepEqual(await journal.get(live.key),live.progress);journal.close();
});
