import test from "node:test";
import assert from "node:assert/strict";
import { StudentIntervalController } from "./study-interval-controller.ts";
import { StudentAnalysisPipeline } from "./analysis-pipeline.ts";
import { createStudyDetailPersistence } from "./study-detail-adapter.ts";
import { openStudyDetailStore } from "./study-detail-store.ts";
import { StudyIntervalOutbox } from "./study-interval-outbox.ts";
import { CookieJsonError } from "../shared/cookie-json.ts";
import { studyIntervalParts, buildStudyIntervalPart } from "./study-interval-builder.ts";
import { createDeliveryIdbFixture, deliveryIdbKeyRanges } from "./test-support/delivery-idb-fixture.mjs";
import { studyBase as base, studyOwner as owner, studyBinding as binding, studyModel as model, studyProduced, studyPlan, studyReady, studyBehavior, studyHash, studyDeliveryPolicy as policy } from "./test-support/study-interval-fixture.mjs";
const { AbortController, structuredClone, setTimeout, clearTimeout } = globalThis;
const at = offset => new Date(base + offset).toISOString();
async function harness({ offset = 0, locks = null, settledThrough } = {}) {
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
    sendOffsetMs: offset, settledThrough, storage: async () => ({ persistence: "denied", usageBytes: 100, quotaBytes: 1_000, estimate: "available" }) };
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
test("HTTP admission 503 leaves the original batch queued until its committed receipt", async () => {
  const h = await harness();
  try {
    await h.controller.prepare(model);
    await h.controller.recordStart(studyPlan(), "assigned_study_place");
    await h.observe(0);
    h.hooks.sync = async () => { throw new CookieJsonError("temporarily_unavailable", 503); };
    h.setNow(base + 900_000);
    await h.controller.tick();

    const outbox = new StudyIntervalOutbox(h.store, h.timer, policy);
    const [pending] = await outbox.list(owner);
    assert.equal(pending.entry.state, "queued");
    assert.equal(pending.entry.batchReceipt, null);
    assert.equal(pending.entry.lastError, "temporarily_unavailable");
    assert.equal(h.receipts.size, 0);
    assert.equal(h.controller.getSnapshot().acknowledged, 0);

    delete h.hooks.sync;
    h.setNow(base + 901_001);
    await h.controller.flush();
    const sent = h.calls.filter(call => call.kind === "sync").map(call => call.submission);
    assert.deepEqual(sent, [pending.entry.submission, pending.entry.submission]);
    const [committed] = await outbox.list(owner);
    assert.equal(committed.entry.state, "acknowledged");
    assert.equal(h.receipts.size, 1);
    assert.deepEqual(committed.entry.batchReceipt, h.receipts.get(pending.entry.submission.batch.batchId));
  } finally { await h.controller.close(); }
});
test("durable admission preserves the frozen batch while waiting for the committed receipt", async () => {
  const h = await harness();
  try {
    await h.controller.prepare(model);
    await h.controller.recordStart(studyPlan(), "assigned_study_place");
    await h.observe(0);
    h.hooks.sync = async submission => ({ schemaVersion: 1, status: "queued",
      batchId: submission.batch.batchId, submissionHash: await studyHash(submission) });
    h.setNow(base + 900_000);
    await h.controller.tick();
    const outbox = new StudyIntervalOutbox(h.store, h.timer, policy);
    const pending = (await outbox.list(owner))[0].entry;
    assert.equal(pending.state, "queued");
    assert.equal(pending.batchReceipt, null);
    assert.equal(pending.attempts, 0);
    assert.equal(h.controller.getSnapshot().acknowledged, 0);

    h.setNow(base + 903_000);
    await h.controller.flush();
    assert.equal(h.calls.filter(c => c.kind === "sync").length, 1);
    delete h.hooks.sync;
    h.setNow(base + 906_000);
    await h.controller.flush();
    const committed = (await outbox.list(owner))[0].entry;
    assert.deepEqual(committed.submission, pending.submission);
    assert.equal(committed.state, "acknowledged");
    assert.ok(committed.batchReceipt);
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

async function renewedClockObservation(h, ordinal) {
  const produced = await studyProduced(ordinal);
  produced.scheduledAt = at(19_900 + ordinal * 20_000);
  produced.capture.capturedAt = at(19_900 + ordinal * 20_000 + (ordinal === 44 ? 200 : 0));
  produced.capture.clockSyncId = ordinal < 44 ? "initial-clock" : "renewed-clock";
  const pipeline = new StudentAnalysisPipeline({ behavior: studyBehavior(), focus: null, store: createStudyDetailPersistence(h.store),
    currentAuthority: () => ({ owner, binding, epoch: "capture" }), nextId: () => `observation-${ordinal}`, timer: h.timer, analysisTimeoutMs: 1_000 });
  try { await pipeline.consume(produced, new AbortController().signal); } finally { pipeline.destroy(); }
}
function renewedClockPlan() {
  const start = studyPlan(); start.reading.capturedAt = at(19_900); start.reading.clockSyncId = "initial-clock";
  start.reading.observedMonotonicMs = 19_900; return start;
}
async function assertTwoStableTicks(h, first) {
  const box = new StudyIntervalOutbox(h.store, h.timer, policy);
  for (let ordinal = 45; ordinal < 90; ordinal++) await renewedClockObservation(h, ordinal);
  h.setNow(base + 1_800_500); await h.controller.tick();
  const rows = await box.list(owner), originals = rows.filter(row => first.some(old => old.document.id === row.document.id));
  assert.deepEqual(originals, first, "the first seal's frozen body, hash, lease settlement and original receipts stay byte-for-byte equivalent");
  const batches = rows.filter(row => row.entry.submission.batch.scope.planId === "plan").map(row => row.entry.submission.batch)
    .sort((a, b) => a.window.start.localeCompare(b.window.start));
  assert.equal(batches.length, 3); assert.ok(batches.every(b => b.revision === 1));
  for (let i = 1; i < batches.length; i++) assert.equal(batches[i - 1].window.end, batches[i].window.start, "seals must cover adjacent, non-overlapping windows");
  assert.equal(batches.reduce((n, b) => n + b.summary.counts.capturesReceived, 0), 90);
  assert.equal(h.controller.getSnapshot().phase, "ready"); assert.equal(h.controller.getSnapshot().issue, null);
  assert.equal(h.controller.getSnapshot().queued, 0);
}
test("remote review: two regular ticks retain the renewed-clock boundary, frozen hash and original ACK", async () => {
  const h = await harness({ settledThrough: () => true });
  try {
    await h.controller.prepare(model); h.setNow(base + 19_900); await h.controller.recordStart(renewedClockPlan(), "assigned_study_place");
    for (let ordinal = 0; ordinal <= 44; ordinal++) await renewedClockObservation(h, ordinal);
    h.setNow(base + 900_500); await h.controller.tick();
    const first = await new StudyIntervalOutbox(h.store, h.timer, policy).list(owner);
    assert.ok(first.every(row => row.entry.state === "acknowledged"));
    await assertTwoStableTicks(h, first);
    assert.equal(first.length, 2);
    assert.equal(first.at(-1).entry.submission.batch.clock.clockSyncId, "renewed-clock");
    assert.equal(first.at(-1).entry.submission.batch.summary.counts.capturesReceived, 0, "the late capture remains in the next actual-time bucket");
  } finally { await h.controller.close(); }
});
test("remote review: an uncommitted boundary frame defers the seal, keeps retries alive, and resumes before the next opportunity", async () => {
  let settled = false; const proofs = [], h = await harness({ settledThrough: (planId, cutoff) => { proofs.push({ planId, cutoff }); return settled; } });
  try {
    await h.controller.prepare(model);
    const ready = await studyReady(), old = { owner, start: studyPlan(), stop: null, targetScope: "assigned_study_place", expiresAt: base + 86_400_000 };
    old.start.planId = "old-plan";
    const part = studyIntervalParts(old, [], ready.policy, at(19_900), true)[0];
    const batch = buildStudyIntervalPart(old, ready.policy, part, { intervalId: "old-interval", batchId: "old-batch", revision: 1, previousRevisionHash: null });
    const box = new StudyIntervalOutbox(h.store, h.timer, policy);
    await box.enqueue(owner, { schemaVersion: 1, batch, recentState: null }, h.now);
    h.setNow(base + 19_900); await h.controller.recordStart(renewedClockPlan(), "assigned_study_place");
    for (let ordinal = 0; ordinal < 44; ordinal++) await renewedClockObservation(h, ordinal);
    h.setNow(base + 900_000); await h.controller.tick();
    assert.equal(h.controller.getSnapshot().phase, "ready");
    assert.equal((await box.list(owner)).length, 1, "never freeze an incomplete scheduled prefix");
    assert.equal((await box.list(owner))[0].entry.state, "acknowledged", "frozen delivery still flushes while the new seal waits");
    await renewedClockObservation(h, 44); h.setNow(base + 900_200); await h.controller.tick();
    assert.equal((await box.list(owner)).length, 1, "metadata arrival alone does not replace actual producer settlement");
    settled = true; h.setNow(base + 900_600); await h.controller.tick();
    const first = (await box.list(owner)).filter(row => row.entry.submission.batch.scope.planId === "plan");
    assert.equal(first.length, 2, "the deferred 15-minute cutoff recovers on refresh, without waiting for 30 minutes");
    assert.equal(proofs.at(-1).cutoff, at(900_000));
    await assertTwoStableTicks(h, first);
  } finally { await h.controller.close(); }
});
test("remote review: a detail snapshot read before producer settlement is refreshed after the proof", async () => {
  const h = await harness({ settledThrough: () => true });
  try {
    await h.controller.prepare(model); h.setNow(base + 19_900); await h.controller.recordStart(renewedClockPlan(), "assigned_study_place");
    for (let ordinal = 0; ordinal <= 44; ordinal++) await renewedClockObservation(h, ordinal);
    const range = h.store.range.bind(h.store); let reads = 0;
    h.store.range = async (...args) => { const rows = await range(...args); return reads++ === 0 ? rows.filter(row => row.slotOrdinal !== 44) : rows; };
    h.setNow(base + 900_500); await h.controller.tick();
    const rows = await new StudyIntervalOutbox(h.store, h.timer, policy).list(owner);
    assert.equal(rows.length, 2); assert.equal(rows.at(-1).entry.submission.batch.clock.clockSyncId, "renewed-clock");
    assert.ok(reads >= 2); assert.equal(h.controller.getSnapshot().phase, "ready");
  } finally { await h.controller.close(); }
});


async function preparedPeriod(h, start, end, serviceDate = "2026-11-18") {
  const ready = await studyReady(); ready.policy.period = { ...ready.policy.period, serviceDate, start: at(start), end: at(end) };
  ready.policyHash = await studyHash(ready.policy); h.hooks.prepare = async () => ready; return ready;
}
async function observePlan(h, start, ordinal) {
  const produced = await studyProduced(ordinal), instant = new Date(Date.parse(start.reading.capturedAt) + ordinal * 20_000).toISOString();
  produced.run.slotIdPrefix = start.planId; produced.scheduledAt = instant; produced.capture.capturedAt = instant;
  produced.capture.captureId = start.planId + "-capture-" + ordinal; produced.capture.analysisSlotId = start.planId + "_" + ordinal;
  const pipeline = new StudentAnalysisPipeline({ behavior: studyBehavior(), focus: null, store: createStudyDetailPersistence(h.store),
    currentAuthority: () => ({ owner, binding, epoch: "capture" }), nextId: () => start.planId + "-observation-" + ordinal, timer: h.timer, analysisTimeoutMs: 1_000 });
  try { await pipeline.consume(produced, new AbortController().signal); } finally { pipeline.destroy(); }
}
function stopAt(start, end) { return { reading: { ...start.reading, capturedAt: at(end), observedMonotonicMs: end }, reason: "user_stopped", captureEnabled: true }; }
test("remote review: STOP one millisecond after prepared period ends preserves the terminal partial and original ACK", async () => {
  const h = await harness({ settledThrough: () => true }), end = 900_001, start = studyPlan();
  try {
    await preparedPeriod(h, 0, end); await h.controller.prepare(model); await h.controller.recordStart(start, "assigned_study_place"); await h.observe(0); await h.observe(44);
    h.setNow(base + 900_000); await h.controller.tick(); const box = new StudyIntervalOutbox(h.store, h.timer, policy), first = (await box.list(owner))[0];
    await h.observe(45); h.setNow(base + end + 1); await h.controller.recordStop(start, stopAt(start, end + 1));
    await h.controller.seal(true); await h.controller.flush();
    const rows = await box.list(owner); assert.deepEqual(rows.find(r => r.document.id === first.document.id), first);
    assert.equal(rows.length, 2); assert.deepEqual(rows.at(-1).entry.submission.batch.window, { start: at(900_000), end: at(end) });
    assert.equal(rows.at(-1).entry.submission.batch.summary.counts.capturesReceived, 1); assert.equal(rows.at(-1).entry.submission.batch.sessionState, "observed");
    assert.equal((await h.store.plans(owner, at(0), at(end + 10)))[0].stop.reading.capturedAt, at(end + 1), "retain the genuine STOP rather than rewriting its timestamp");
    h.setNow(base + 1_800_000); await h.controller.tick(); assert.deepEqual(await box.list(owner), rows);
    assert.equal(h.controller.getSnapshot().phase, "ready"); assert.equal(h.controller.getSnapshot().issue, null);
  } finally { await h.controller.close(); }
});
test("exact period-end STOP includes the non-grid final partial and remains stable on later ticks", async () => {
  const h = await harness(), end = 900_001, start = studyPlan();
  try {
    await preparedPeriod(h, 0, end); await h.controller.prepare(model); await h.controller.recordStart(start, "assigned_study_place"); await h.observe(0); await h.observe(45);
    h.setNow(base + end); await h.controller.recordStop(start, stopAt(start, end)); await h.controller.seal(true); await h.controller.flush();
    const box = new StudyIntervalOutbox(h.store, h.timer, policy), rows = await box.list(owner);
    assert.deepEqual(rows.map(r => r.entry.submission.batch.window), [{ start: at(0), end: at(900_000) }, { start: at(900_000), end: at(end) }]);
    h.setNow(base + 1_800_000); await h.controller.tick(); assert.deepEqual(await box.list(owner), rows); assert.equal(h.controller.getSnapshot().phase, "ready");
  } finally { await h.controller.close(); }
});
test("active rollover schedules the exact period boundary and defers its last partial only until producer settlement", async () => {
  const end = 900_001, proofs = []; let settled = false;
  const h = await harness({ settledThrough: (planId, cutoff) => { proofs.push({ planId, cutoff }); return cutoff !== at(end) || settled; } }), start = studyPlan();
  try {
    await preparedPeriod(h, 0, end); await h.controller.prepare(model); await h.controller.recordStart(start, "assigned_study_place"); await h.observe(0); await h.observe(44);
    h.setNow(base + 900_000); await h.controller.tick(); await h.observe(45);
    h.setNow(base + end); await h.controller.tick(); const box = new StudyIntervalOutbox(h.store, h.timer, policy);
    assert.equal((await box.list(owner)).length, 1); assert.equal(proofs.at(-1).cutoff, at(end));
    settled = true; h.setNow(base + end + 100); await h.controller.tick(); const rows = await box.list(owner);
    assert.equal(rows.length, 2); assert.equal(rows.at(-1).entry.submission.batch.window.end, at(end));
    await h.observe(46); h.setNow(base + 1_800_000); await h.controller.tick(); assert.deepEqual(await box.list(owner), rows, "later active captures stay outside the original operating period");
    await h.controller.recordStop(start, stopAt(start, 1_800_001)); await h.controller.seal(true); await h.controller.flush(); assert.deepEqual(await box.list(owner), rows);
    assert.equal(h.controller.getSnapshot().phase, "ready"); assert.ok(await h.store.get(owner, "capture-46"), "unattributed later pixels remain local and are not reassigned to a guessed day");
  } finally { await h.controller.close(); }
});
test("fresh server period preparation can seal a new plan while retaining a boundary-crossing old STOP in its original day", async () => {
  const h = await harness({ settledThrough: () => true }), end = 900_001, start = studyPlan(), nextStart = 86_400_000;
  try {
    await preparedPeriod(h, 0, end); await h.controller.prepare(model); await h.controller.recordStart(start, "assigned_study_place"); await h.observe(0);
    h.setNow(base + end + 1); await h.controller.recordStop(start, stopAt(start, end + 1)); await h.controller.seal(true); await h.controller.flush();
    const box = new StudyIntervalOutbox(h.store, h.timer, policy), old = await box.list(owner), next = studyPlan(); next.planId = "next-plan"; next.reading.capturedAt = at(nextStart); next.reading.observedMonotonicMs = 0;
    await assert.rejects(h.controller.recordStart(next, "assigned_study_place"), /interval_policy_unavailable/);
    h.setNow(base + nextStart); await preparedPeriod(h, nextStart, nextStart + end, "2026-11-19"); assert.equal(await h.controller.prepare(model), true);
    await h.controller.recordStart(next, "assigned_study_place"); await observePlan(h, next, 0); h.setNow(base + nextStart + 900_000); await h.controller.tick();
    const rows = await box.list(owner); assert.deepEqual(rows.filter(r => r.entry.submission.batch.scope.planId === start.planId), old);
    const current = rows.filter(r => r.entry.submission.batch.scope.planId === next.planId); assert.equal(current.length, 1); assert.equal(current[0].entry.submission.batch.period.serviceDate, "2026-11-19");
    assert.equal(current[0].entry.submission.batch.summary.counts.capturesReceived, 1); assert.equal(h.controller.getSnapshot().phase, "ready");
  } finally { await h.controller.close(); }
});
test("START outside a prepared period is refused before persistence, and abandoned recovery retains end_unknown with the original day", async () => {
  const h = await harness(), end = 900_001;
  try {
    await preparedPeriod(h, 0, end); await h.controller.prepare(model);
    for (const atStart of [-1, end, end + 1]) { const start = studyPlan(); start.planId = "outside-" + (atStart + 1); start.reading.capturedAt = at(atStart); await assert.rejects(h.controller.recordStart(start, "assigned_study_place"), /interval_policy_unavailable/); }
    assert.equal((await h.store.plans(owner, at(-1), at(end + 10))).length, 0);
    const start = studyPlan(); await h.controller.recordStart(start, "assigned_study_place"); await h.observe(0); h.setNow(base + end); await h.controller.tick();
    const box = new StudyIntervalOutbox(h.store, h.timer, policy), original = await box.list(owner); await h.controller.seal(true); await h.controller.flush();
    const rows = await box.list(owner), revisions = rows.filter(r => r.entry.submission.batch.revision === 2); assert.equal(revisions.length, original.length);
    for (const row of revisions) { assert.equal(row.entry.submission.batch.sessionState, "end_unknown"); assert.equal(row.entry.submission.batch.period.serviceDate, "2026-11-18"); assert.ok(row.entry.submission.batch.window.end <= at(end)); }
    for (const old of original) assert.deepEqual(rows.find(r => r.document.id === old.document.id), old);
    assert.equal(h.controller.getSnapshot().phase, "ready");
  } finally { await h.controller.close(); }
});
