import test from "node:test";
import assert from "node:assert/strict";
import { openStudyDetailStore, STUDY_DETAIL_RETENTION_MS } from "./study-detail-store.ts";
import { createStudyDetailPersistence } from "./study-detail-adapter.ts";
import { StudentAnalysisPipeline } from "./analysis-pipeline.ts";
import { createDeliveryIdbFixture, deliveryIdbKeyRanges } from "./test-support/delivery-idb-fixture.mjs";
import { studyBase as base, studyOwner as owner, studyBinding as binding, studyProduced, studyPlan, studyBehavior } from "./test-support/study-interval-fixture.mjs";
const { AbortController, setTimeout, clearTimeout } = globalThis;
async function fixture(extra = {}) {
  const idb = createDeliveryIdbFixture(); let now = base;
  const options = { name: "study-details", clock: { now: () => now }, factory: idb.factory, ranges: deliveryIdbKeyRanges, ...extra };
  const store = await openStudyDetailStore(options);
  return { idb, store, options, setNow: value => { now = value; } };
}
test("detail retains first durable save, true schedule ordinal and same Blob inference without any raw queue", async () => {
  const f = await fixture(), produced = await studyProduced(3); let seen;
  const behavior = studyBehavior(), analyze = behavior.analyze;
  behavior.analyze = (id, image) => { seen = image; return analyze(id); };
  const pipeline = new StudentAnalysisPipeline({ behavior, focus: null, store: createStudyDetailPersistence(f.store),
    currentAuthority: () => ({ owner, binding, epoch: "epoch" }), nextId: () => "observation", analysisTimeoutMs: 1_000,
    timer: { now: () => base + 60_000, set: setTimeout, clear: clearTimeout } });
  try {
    await pipeline.consume(produced, new AbortController().signal);
    const row = await f.store.get(owner, produced.capture.captureId);
    assert.equal(seen, produced.image); assert.equal(row.slotOrdinal, 3); assert.equal(row.capture.captureSequence, 103);
    assert.equal(row.analysis.submission.inferenceStatus, "success"); assert.equal(row.local.status, "failed");
    assert.equal(row.firstSavedAt, base); assert.equal(row.expiresAt, base + STUDY_DETAIL_RETENTION_MS);
    f.setNow(base + 100_000); await pipeline.consume(produced, new AbortController().signal);
    assert.equal((await f.store.get(owner, produced.capture.captureId)).expiresAt, row.expiresAt);
    assert.equal(f.idb.definitions.get("details").indexes.size, 2);
    assert.equal(JSON.stringify([...f.idb.rows.get("details").values()]).includes("synthetic image bytes"), false);
  } finally { pipeline.destroy(); f.store.close(); }
});
test("owner isolation, bounded time query, restart and detail expiry leave immutable outbox and ACK documents intact", async () => {
  const f = await fixture(); await f.store.putProduced(owner, await studyProduced(0)); await f.store.putProduced(owner, await studyProduced(2));
  await f.store.savePlan(owner, studyPlan());
  const document = await f.store.putDocument(owner, "interval-outbox", "batch", { body: "frozen", receipt: "original-ack" }, null);
  assert.equal(await f.store.get({ ...owner, accountId: "other" }, "capture-0"), null);
  assert.equal((await f.store.range(owner, new Date(base).toISOString(), new Date(base + 30_000).toISOString())).length, 1);
  f.store.close(); const reopened = await openStudyDetailStore(f.options);
  assert.equal((await reopened.get(owner, "capture-2")).slotOrdinal, 2);
  f.setNow(base + STUDY_DETAIL_RETENTION_MS - 1); assert.deepEqual(await reopened.cleanup(owner), { details: 0, plans: 0 });
  f.setNow(base + STUDY_DETAIL_RETENTION_MS); assert.deepEqual(await reopened.cleanup(owner), { details: 2, plans: 1 });
  assert.deepEqual((await reopened.document(owner, "interval-outbox", "batch")), document); reopened.close();
});
test("document compare-and-set is exclusive across connections and never extends first TTL", async () => {
  const f = await fixture(), other = await openStudyDetailStore(f.options);
  const first = await f.store.putDocument(owner, "interval-outbox", "batch", { state: "queued" }, null);
  f.setNow(base + 1_000);
  const values = await Promise.all([f.store.putDocument(owner, "interval-outbox", "batch", { state: "sending-a" }, 1), other.putDocument(owner, "interval-outbox", "batch", { state: "sending-b" }, 1)]);
  assert.equal(values.filter(Boolean).length, 1); assert.equal(values.find(Boolean).expiresAt, first.expiresAt);
  f.store.close(); other.close();
});
test("quota/failed transaction cannot claim a durable capture and unsupported IDB has no memory fallback", async () => {
  const f = await fixture(); f.idb.faultNext("QuotaExceededError");
  await assert.rejects(f.store.putProduced(owner, await studyProduced(0)), e => e.code === "capacity_exceeded");
  assert.equal(await f.store.get(owner, "capture-0"), null);
  await assert.rejects(openStudyDetailStore({ name: "missing", clock: { now: () => base }, factory: null, ranges: deliveryIdbKeyRanges }), e => e.code === "store_unavailable");
  f.store.close();
});
test("capture and plan mutations conflict; malformed ordinal never falls back to captureSequence", async () => {
  const f = await fixture(), produced = await studyProduced(0); await f.store.putProduced(owner, produced);
  const changed = { ...produced, capture: { ...produced.capture, captureSequence: 0 } };
  await assert.rejects(f.store.putProduced(owner, changed), e => e.code === "content_conflict");
  await assert.rejects(f.store.putProduced(owner, { ...produced, capture: { ...produced.capture, analysisSlotId: "wrong_0" } }), e => e.code === "invalid_input");
  await f.store.savePlan(owner, studyPlan());
  await assert.rejects(f.store.savePlan(owner, { ...studyPlan(), cadenceMs: 60_000 }), e => e.code === "content_conflict"); f.store.close();
});
test("preparation expiry reclaims only its namespaces and preserves another owner's frozen queue and ACK lifecycle", async () => {
  const f = await fixture(), other = { ...owner, accountId: "other" };
  try {
    const policy = await f.store.putDocument(owner, "prepared-policy", "policy", { policy: "original" }, null);
    await f.store.putDocument(owner, "plan-preparation", "plan", { plan: "original" }, null);
    const protectedRows = [];
    for (const name of ["interval-outbox", "interval-batch-acks", "interval-recent-acks", "unrelated"]) {
      protectedRows.push(await f.store.putDocument(owner, name, "original", { namespace: name, value: "frozen" }, null));
    }
    const foreign = await f.store.putDocument(other, "prepared-policy", "policy", { policy: "foreign" }, null);
    f.setNow(base + 86_400_000);
    const fresh = await f.store.putDocument(owner, "prepared-policy", "fresh", { policy: "fresh" }, null);
    f.setNow(policy.expiresAt - 1); await f.store.cleanup(owner);
    assert.deepEqual(await f.store.document(owner, "prepared-policy", "policy"), policy);
    f.setNow(policy.expiresAt); await f.store.cleanup(owner);
    assert.equal(await f.store.document(owner, "prepared-policy", "policy"), null);
    assert.equal(await f.store.document(owner, "plan-preparation", "plan"), null);
    assert.deepEqual(await f.store.document(owner, "prepared-policy", "fresh"), fresh);
    assert.deepEqual(await f.store.document(other, "prepared-policy", "policy"), foreign);
    for (const row of protectedRows) assert.deepEqual(await f.store.document(owner, row.namespace, row.id), row);
    f.store.close(); const reopened = await openStudyDetailStore(f.options);
    try {
      assert.equal(await reopened.document(owner, "prepared-policy", "policy"), null);
      for (const row of protectedRows) assert.deepEqual(await reopened.document(owner, row.namespace, row.id), row);
    } finally { reopened.close(); }
  } finally { f.store.close(); }
});
test("preparation cleanup skips live lexical prefixes and reaches expired tails with a bounded deletion limit", async () => {
  const f = await fixture();
  try {
    await f.store.putDocument(owner, "prepared-policy", "z-old", { old: 1 }, null);
    await f.store.putDocument(owner, "prepared-policy", "zz-old", { old: 2 }, null);
    f.setNow(base + 86_400_000);
    const fresh = await f.store.putDocument(owner, "prepared-policy", "a-live", { live: true }, null);
    f.setNow(base + STUDY_DETAIL_RETENTION_MS);
    await f.store.cleanup(owner, 1);
    assert.deepEqual(await f.store.document(owner, "prepared-policy", "a-live"), fresh);
    assert.equal(await f.store.document(owner, "prepared-policy", "z-old"), null);
    assert.ok(await f.store.document(owner, "prepared-policy", "zz-old"));
    await f.store.cleanup(owner, 1);
    assert.equal(await f.store.document(owner, "prepared-policy", "zz-old"), null);
    assert.deepEqual(await f.store.document(owner, "prepared-policy", "a-live"), fresh);
  } finally { f.store.close(); }
});
test("preparation reclamation frees document record and byte budgets without extending first expiry", async () => {
  const f = await fixture({ maxRecords: 2 });
  try {
    const first = await f.store.putDocument(owner, "prepared-policy", "old", { policy: "x".repeat(200) }, null);
    await f.store.putDocument(owner, "plan-preparation", "old", { plan: "x".repeat(200) }, null);
    await assert.rejects(f.store.putDocument(owner, "prepared-policy", "new", {}, null), e => e.code === "capacity_exceeded");
    f.setNow(base + STUDY_DETAIL_RETENTION_MS + 86_400_000); await f.store.cleanup(owner);
    const counter = [...f.idb.rows.get("counters").values()].find(row => JSON.parse(row.key)[1] === "documents");
    assert.equal(counter.records, 0); assert.equal(counter.payloadBytes, 0);
    const next = await f.store.putDocument(owner, "prepared-policy", "new", { policy: "new" }, null);
    assert.ok(next); assert.equal(next.firstSavedAt, base + STUDY_DETAIL_RETENTION_MS + 86_400_000);
    assert.equal(next.expiresAt - next.firstSavedAt, STUDY_DETAIL_RETENTION_MS);
    assert.equal(first.expiresAt, base + STUDY_DETAIL_RETENTION_MS);
  } finally { f.store.close(); }
});
test("preparation cleanup failure rolls back payload deletion and its byte counter together", async () => {
  const f = await fixture();
  try {
    const old = await f.store.putDocument(owner, "prepared-policy", "old", { policy: "original" }, null);
    const counters = globalThis.structuredClone([...f.idb.rows.get("counters").values()]);
    f.setNow(base + STUDY_DETAIL_RETENTION_MS); f.idb.faultNext("QuotaExceededError");
    await assert.rejects(f.store.cleanup(owner), e => e.code === "capacity_exceeded");
    assert.deepEqual(await f.store.document(owner, "prepared-policy", "old"), old);
    assert.deepEqual([...f.idb.rows.get("counters").values()], counters);
    await f.store.cleanup(owner);
    assert.equal(await f.store.document(owner, "prepared-policy", "old"), null);
  } finally { f.store.close(); }
});
