import test from "node:test";
import assert from "node:assert/strict";
import { StudentIntervalController } from "./study-interval-controller.ts";
import { StudentAnalysisPipeline } from "./analysis-pipeline.ts";
import { createStudyDetailPersistence } from "./study-detail-adapter.ts";
import { openStudyDetailStore } from "./study-detail-store.ts";
import { StudyIntervalOutbox } from "./study-interval-outbox.ts";
import { studyIntervalParts, buildStudyIntervalPart } from "./study-interval-builder.ts";
import { createDeliveryIdbFixture, deliveryIdbKeyRanges } from "./test-support/delivery-idb-fixture.mjs";
import { studyBase as base, studyOwner as owner, studyBinding as binding, studyModel as model, studyProduced, studyPlan, studyReady, studyBehavior, studyHash, studyDeliveryPolicy as policy } from "./test-support/study-interval-fixture.mjs";
const { AbortController, structuredClone, setTimeout, clearTimeout } = globalThis;
const at = offset => new Date(base + offset).toISOString();
async function harness({ offset = 0, locks = null } = {}) {
  const idb = createDeliveryIdbFixture(), ready = await studyReady(), calls = [], hooks = {};
  let now = base, id = 0, grant = { owner, epoch: "original" };
  const storeOptions = { name: "study-intervals", clock: { now: () => now }, factory: idb.factory, ranges: deliveryIdbKeyRanges };
  const store = await openStudyDetailStore(storeOptions), timer = { now: () => now, set: setTimeout, clear: clearTimeout };
  const receipts = new Map(), recentReceipts = new Map();
  const transport = { prepare: async request => { calls.push({ kind: "prepare", request }); return hooks.prepare ? hooks.prepare(request) : ready; },
    async sync(submission) {
      calls.push({ kind: "sync", submission: structuredClone(submission) });
      if (hooks.sync) return hooks.sync(submission);
      let receipt = receipts.get(submission.batch.batchId), status = receipt ? "duplicate" : "accepted";
      if (!receipt) { receipt = { schemaVersion: 1, batchId: submission.batch.batchId, intervalId: submission.batch.intervalId, revision: submission.batch.revision, contentHash: await studyHash(submission.batch), receivedAt: new Date(now).toISOString() }; receipts.set(receipt.batchId, receipt); }
      let recentReceipt = submission.recentState && recentReceipts.get(submission.recentState.snapshotId);
      if (submission.recentState && !recentReceipt) { recentReceipt = { schemaVersion: 1, snapshotId: submission.recentState.snapshotId, contentHash: await studyHash(submission.recentState), receivedAt: new Date(now).toISOString() }; recentReceipts.set(recentReceipt.snapshotId, recentReceipt); }
      return { schemaVersion: 1, batch: { status, receipt }, recentState: submission.recentState ? { status, receipt: recentReceipt } : { status: "not_provided" } };
    }, cancelPending() {} };
  const options = { owner, store, transport, timer, policy, nextId: () => `id-${++id}`, currentGrant: () => grant,
    locks: locks ?? { tryAcquire: async () => ({ release() {} }) },
    sendOffsetMs: offset, storage: async () => ({ persistence: "denied", usageBytes: 100, quotaBytes: 1_000, estimate: "available" }) };
  const controller = new StudentIntervalController(options);
  async function observe(ordinal) {
    const pipeline = new StudentAnalysisPipeline({ behavior: studyBehavior(), focus: null, store: createStudyDetailPersistence(store),
      currentAuthority: () => ({ owner, binding, epoch: "capture" }), nextId: () => `observation-${ordinal}`, timer, analysisTimeoutMs: 1_000 });
    try { await pipeline.consume(await studyProduced(ordinal), new AbortController().signal); } finally { pipeline.destroy(); }
  }
  return { idb, store, storeOptions, timer, options, controller, calls, hooks, transport, receipts, recentReceipts, observe,
    setNow: value => { now = value; }, setGrant: value => { grant = value; }, get now() { return now; } };
}
test("device offset defers regular sends, fixed buckets exclude unsealed partial and STOP includes the final partial", async () => {
  const h = await harness({ offset: 10_000 });
  try {
    assert.equal(await h.controller.prepare(model), true); assert.equal(h.controller.getSnapshot().storage.persistence, "denied");
    await h.controller.recordStart(studyPlan(), "assigned_study_place"); await h.observe(0); await h.observe(44); await h.observe(45);
    h.setNow(base + 900_001); await h.controller.tick(); assert.equal(h.calls.filter(c => c.kind === "sync").length, 0);
    h.setNow(base + 910_000); await h.controller.tick();
    let sends = h.calls.filter(c => c.kind === "sync"); assert.equal(sends.length, 1);
    assert.deepEqual(sends[0].submission.batch.window, { start: at(0), end: at(900_000) });
    assert.equal(sends[0].submission.batch.coverage.expectedObservations, 45); assert.equal(sends[0].submission.batch.summary.counts.capturesReceived, 2);
    h.setNow(base + 950_000);
    await h.controller.recordStop(studyPlan(), { reading: { ...studyPlan().reading, capturedAt: at(950_000), observedMonotonicMs: 950_000 }, reason: "user_stopped", captureEnabled: true });
    await h.controller.seal(true); await h.controller.flush(); sends = h.calls.filter(c => c.kind === "sync");
    assert.equal(sends.length, 2); assert.deepEqual(sends[1].submission.batch.window, { start: at(900_000), end: at(950_000) });
    assert.equal(sends[1].submission.recentState.result.focusValue, null);
    assert.equal(sends[1].submission.recentState.sourceRefs.length, 2); assert.equal(h.controller.getSnapshot().acknowledged, 2);
    await h.controller.seal(true); await h.controller.flush(); assert.equal(h.calls.filter(c => c.kind === "sync").length, 2);
  } finally { await h.controller.close(); }
});
test("lost ACK retries the exact frozen submission/hash and original receipt without rerunning inference", async () => {
  const h = await harness();
  try {
    await h.controller.prepare(model); await h.controller.recordStart(studyPlan(), "assigned_study_place"); await h.observe(0);
    const normal = h.transport.sync.bind(h.transport); let first = true;
    h.hooks.sync = async submission => { delete h.hooks.sync; const result = await normal(submission); if (first) { first = false; throw new Error("timeout"); } return result; };
    h.setNow(base + 900_000); await h.controller.tick();
    const firstSend = h.calls.find(c => c.kind === "sync").submission;
    assert.equal(h.controller.getSnapshot().queued, 1);
    h.setNow(base + 901_001); await h.controller.flush();
    const sends = h.calls.filter(c => c.kind === "sync"); assert.deepEqual(sends.at(-1).submission, firstSend);
    const row = (await new StudyIntervalOutbox(h.store, h.timer, policy).list(owner))[0];
    assert.equal(row.entry.state, "acknowledged", row.entry.lastError); assert.deepEqual(row.entry.batchReceipt, h.receipts.get(firstSend.batch.batchId));
    assert.equal((await h.store.get(owner, "capture-0")).analysis.submission.observationId, "observation-0");
  } finally { await h.controller.close(); }
});
test("base ACK persists independently while recent snapshot defers; subsequent success reuses the original envelope", async () => {
  const h = await harness();
  try {
    await h.controller.prepare(model); await h.controller.recordStart(studyPlan(), "assigned_study_place"); await h.observe(0);
    const normal = h.transport.sync.bind(h.transport);
    h.hooks.sync = async submission => { delete h.hooks.sync; const result = await normal(submission); return { ...result, recentState: { status: "deferred", reason: "dependency_failure" } }; };
    h.setNow(base + 900_000); await h.controller.tick();
    const outbox = new StudyIntervalOutbox(h.store, h.timer, policy), first = (await outbox.list(owner))[0];
    assert.ok(first.entry.batchReceipt, first.entry.lastError); assert.equal(first.entry.recentReceipt, null); assert.equal(first.entry.state, "queued");
    assert.equal(h.controller.getSnapshot().acknowledged, 1);
    assert.ok(await h.store.document(owner, "interval-batch-acks", first.document.id));
    assert.equal(first.document.value.batchReceipt, null);
    h.setNow(base + 901_001); await h.controller.flush();
    const next = (await outbox.list(owner))[0]; assert.equal(next.entry.state, "acknowledged");
    assert.deepEqual(next.entry.batchReceipt, first.entry.batchReceipt); assert.deepEqual(next.entry.submission, first.entry.submission);
  } finally { await h.controller.close(); }
});
test("offline restart keeps the original owner and frozen ACK, and marks an unclosed plan without shrinking or overlapping old windows", async () => {
  const h = await harness();
  await h.controller.prepare(model); await h.controller.recordStart(studyPlan(), "assigned_study_place"); await h.observe(0);
  h.setNow(base + 900_000); await h.controller.tick();
  const first = h.calls.find(c => c.kind === "sync").submission.batch;
  await h.controller.close();
  const reopened = await openStudyDetailStore(h.storeOptions), controller = new StudentIntervalController({ ...h.options, store: reopened });
  try {
    h.setNow(base + 901_000); assert.equal(await controller.prepare(model), true);
    const rows = await new StudyIntervalOutbox(reopened, h.timer, policy).list(owner);
    const revised = rows.find(row => row.entry.submission.batch.revision === 2);
    assert.ok(revised); assert.deepEqual(revised.entry.submission.batch.window, first.window);
    assert.equal(revised.entry.submission.batch.sessionState, "end_unknown");
    assert.deepEqual(rows.find(row => row.document.id === first.batchId).entry.batchReceipt, h.receipts.get(first.batchId));
  } finally { await controller.close(); }
});
test("two tabs claim one immutable batch lease and detail expiry does not manufacture server ACK", async () => {
  const h = await harness();
  try {
    await h.controller.prepare(model); await h.controller.recordStart(studyPlan(), "assigned_study_place"); await h.observe(0);
    h.setNow(base + 900_000); await h.controller.seal(false);
    const other = await openStudyDetailStore(h.storeOptions), a = new StudyIntervalOutbox(h.store, h.timer, policy), b = new StudyIntervalOutbox(other, h.timer, policy);
    const claims = await Promise.all([a.claim(owner, "tab-a"), b.claim(owner, "tab-b")]);
    assert.equal(claims.filter(Boolean).length, 1);
    h.setNow(base + 604_800_000); await h.store.cleanup(owner);
    assert.equal(await h.store.get(owner, "capture-0"), null);
    await a.claim(owner, "after-ttl");
    const expired = (await a.list(owner))[0]; assert.equal(expired.entry.state, "expired"); assert.equal(expired.entry.batchReceipt, null);
    assert.equal(await h.store.document(owner, "interval-batch-acks", expired.document.id), null); other.close();
  } finally { await h.controller.close(); }
});
test("late first analysis makes explicit chained revision and never mutates an already frozen batch", async () => {
  const h = await harness();
  try {
    await h.controller.prepare(model); await h.controller.recordStart(studyPlan(), "assigned_study_place");
    await h.store.putProduced(owner, await studyProduced(0), model);
    h.setNow(base + 900_000); await h.controller.tick(); const first = h.calls.find(c => c.kind === "sync").submission.batch;
    assert.equal(first.summary.counts.pending, 1);
    await h.observe(0); h.setNow(base + 1_800_000); await h.controller.tick();
    const revised = h.calls.filter(c => c.kind === "sync").map(c => c.submission.batch).find(b => b.intervalId === first.intervalId && b.revision === 2);
    assert.ok(revised, JSON.stringify(h.controller.getSnapshot())); assert.equal(revised.previousRevisionHash, await studyHash(first)); assert.equal(revised.summary.counts.pending, 0);
    const firstStored = (await new StudyIntervalOutbox(h.store, h.timer, policy).list(owner)).find(row => row.document.id === first.batchId);
    assert.deepEqual(firstStored.entry.submission.batch, first);
  } finally { await h.controller.close(); }
});
test("failed prepare is visible with zero raw fallback; foreign owner cannot send durable old data", async () => {
  const h = await harness();
  try {
    h.hooks.prepare = async () => ({ status: "rejected", reason: "policy_unavailable" });
    assert.equal(await h.controller.prepare(model), false); assert.equal(h.controller.getSnapshot().issue, "policy_unavailable");
    await assert.rejects(h.controller.recordStart(studyPlan(), "assigned_study_place"), /interval_policy_unavailable/);
    delete h.hooks.prepare; assert.equal(await h.controller.prepare(model), true); await h.controller.recordStart(studyPlan(), "assigned_study_place"); await h.observe(0);
    h.setNow(base + 900_000); await h.controller.seal(false);
    h.setGrant({ owner: { ...owner, accountId: "replacement" }, epoch: "new" }); await h.controller.flush();
    assert.equal(h.calls.filter(c => c.kind === "sync").length, 0);
  } finally { await h.controller.close(); }
});
test("an old three-field frozen outbox body survives contract upgrade/restart/retry with its original hash and ACK identity", async () => {
  const h = await harness();
  await h.controller.prepare(model); await h.controller.recordStart(studyPlan(), "assigned_study_place"); await h.observe(0);
  const source = (await h.store.plans(owner, at(0), at(20_000)))[0], ready = await studyReady();
  const details = await h.store.range(owner, at(0), at(20_000));
  const part = studyIntervalParts(source, details, ready.policy, at(20_000), true)[0];
  const current = buildStudyIntervalPart(source, ready.policy, part, { intervalId: "old-interval", batchId: "old-batch", revision: 1, previousRevisionHash: null });
  assert.equal(current.coverage.expectedFirstSlotOrdinal, 0);
  const original = structuredClone(current); delete original.coverage.expectedFirstSlotOrdinal;
  const submission = { schemaVersion: 1, batch: original, recentState: null }, hash = await studyHash(original), body = JSON.stringify(submission);
  const outbox = new StudyIntervalOutbox(h.store, h.timer, policy); await outbox.enqueue(owner, submission, h.now);
  const first = await outbox.claim(owner, "old-tab"); await outbox.retry(first, "timeout");
  const originalReceipt = { schemaVersion: 1, batchId: "old-batch", intervalId: "old-interval", revision: 1, contentHash: hash, receivedAt: at(0) };
  await h.controller.close();
  const reopened = await openStudyDetailStore(h.storeOptions), retryBox = new StudyIntervalOutbox(reopened, h.timer, policy);
  try {
    h.setNow(base + 1001); const retry = await retryBox.claim(owner, "new-tab");
    assert.equal(JSON.stringify(retry.entry.submission), body); assert.equal(retry.entry.batchContentHash, hash);
    assert.equal(Object.hasOwn(retry.entry.submission.batch.coverage, "expectedFirstSlotOrdinal"), false);
    assert.equal(await retryBox.settle(retry, { schemaVersion: 1, batch: { status: "duplicate", receipt: originalReceipt }, recentState: { status: "not_provided" } }), true);
    const final = (await retryBox.list(owner))[0]; assert.equal(JSON.stringify(final.entry.submission), body);
    assert.deepEqual(final.entry.batchReceipt, originalReceipt); assert.equal(final.entry.state, "acknowledged");
  } finally { reopened.close(); }
});

test("remote review: another tab cannot abandon a live capture plan at 18 minutes", async () => {
  const held = new Set(), acquisitions = [];
  const locks = { async tryAcquire(key) { acquisitions.push(key); if (held.has(key)) return null; held.add(key); return { release() { held.delete(key); } }; } };
  const h = await harness({ locks }); let second;
  // This is the exact facility/student lease held by the production StudyCaptureProducer.
  const captureKey = `study-capture:${JSON.stringify([owner.facilityId, owner.studentId])}`;
  const captureLease = await locks.tryAcquire(captureKey);
  try {
    await h.controller.prepare(model); await h.controller.recordStart(studyPlan(), "assigned_study_place");
    await h.observe(0); await h.observe(44); h.setNow(base + 900_000); await h.controller.tick();
    await h.observe(48); h.setNow(base + 1_080_000);
    const secondStore = await openStudyDetailStore(h.storeOptions);
    second = new StudentIntervalController({ ...h.options, store: secondStore });
    assert.equal(await second.prepare(model), true);
    const before = await new StudyIntervalOutbox(secondStore, h.timer, policy).list(owner);
    assert.equal(before.some(r => Date.parse(r.entry.submission.batch.window.end) > base + 900_000), false,
      "a second tab must not freeze the still-live 15–18 minute partial");
    assert.equal(before.length, 1, "the first live 15-minute batch is not revised to end_unknown");
    h.setNow(base + 1_800_000); await h.controller.tick();
    const sends = h.calls.filter(c => c.kind === "sync").map(c => c.submission.batch);
    assert.deepEqual(sends.map(b => b.window), [{ start: at(0), end: at(900_000) }, { start: at(900_000), end: at(1_800_000) }]);
    assert.equal(h.controller.getSnapshot().phase, "ready"); assert.ok(acquisitions.filter(k => k === captureKey).length >= 2);
  } finally { captureLease.release(); await second?.close(); await h.controller.close(); }
});

test("remote review: an unprepared recovery controller retries frozen batches without a current-day policy", async () => {
  const h=await harness();await h.controller.prepare(model);await h.controller.recordStart(studyPlan(),"assigned_study_place");await h.observe(0);
  h.setNow(base+900_000);await h.controller.seal(false);
  const original=(await new StudyIntervalOutbox(h.store,h.timer,policy).list(owner))[0].entry.submission;
  await h.controller.close();const reopened=await openStudyDetailStore(h.storeOptions),restored=new StudentIntervalController({...h.options,store:reopened});
  try {
    h.hooks.prepare=async()=>{throw Error("unexpected_policy_prepare");};h.setNow(base+901_000);await restored.tick();
    const row=(await new StudyIntervalOutbox(reopened,h.timer,policy).list(owner))[0];
    assert.equal(row.entry.state,"acknowledged");assert.deepEqual(row.entry.submission,original);
    assert.deepEqual(row.entry.batchReceipt,h.receipts.get(original.batch.batchId));assert.equal(restored.getSnapshot().phase,"idle");
    assert.equal(h.calls.filter(c=>c.kind==="prepare").length,1,"only the original controller prepared a policy");
  } finally {await restored.close();}
});
