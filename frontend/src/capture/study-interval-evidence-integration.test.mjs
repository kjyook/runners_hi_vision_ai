import test from "node:test";
import assert from "node:assert/strict";
import { StudentIntervalController } from "./study-interval-controller.ts";
import { StudentAnalysisPipeline } from "./analysis-pipeline.ts";
import { createStudyDetailPersistence } from "./study-detail-adapter.ts";
import { openStudyDetailStore } from "./study-detail-store.ts";
import { StudyIntervalOutbox } from "./study-interval-outbox.ts";
import { createDeliveryIdbFixture, deliveryIdbKeyRanges } from "./test-support/delivery-idb-fixture.mjs";
import { studyBase as base, studyOwner as owner, studyBinding as binding, studyModel as model, studyProduced, studyPlan, studyReady, studyBehavior, studyHash, studyDeliveryPolicy as policy } from "./test-support/study-interval-fixture.mjs";
const { AbortController, structuredClone, setTimeout, clearTimeout } = globalThis;
const at = offset => new Date(base + offset).toISOString();
async function harness({ offset = 0, locks = null, extra = {}, customizeReady } = {}) {
  const idb = createDeliveryIdbFixture(), ready = await studyReady(), calls = [], hooks = {};
  if(customizeReady)await customizeReady(ready);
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
    sendOffsetMs: offset, ...extra, storage: async () => ({ persistence: "denied", usageBytes: 100, quotaBytes: 1_000, estimate: "available" }) };
  const controller = new StudentIntervalController(options);
  async function observe(ordinal) {
    const pipeline = new StudentAnalysisPipeline({ behavior: studyBehavior(), focus: null, store: createStudyDetailPersistence(store),
      currentAuthority: () => ({ owner, binding, epoch: "capture" }), nextId: () => `observation-${ordinal}`, timer, analysisTimeoutMs: 1_000 });
    try { await pipeline.consume(await studyProduced(ordinal), new AbortController().signal); } finally { pipeline.destroy(); }
  }
  return { idb, store, storeOptions, timer, options, controller, calls, hooks, transport, receipts, recentReceipts, observe,
    setNow: value => { now = value; }, setGrant: value => { grant = value; }, get now() { return now; } };
}

import {withIntervalEvidenceCandidates} from "./interval-evidence-candidates.ts";
import {AcknowledgedIntervalPhotoPass} from "./study-interval-evidence-pass.ts";
import {analysisPolicy} from "../../../packages/contracts/test/study-interval-fixtures.mjs";
import {canonicalStudyInterval,mergeStudyIntervals} from "@runners-high/contracts";
async function readyPolicy(ready){ready.policy.recentAnalysisPolicy=analysisPolicy();ready.policyHash=await studyHash(ready.policy);}
async function phone(h,ordinal,{anchor=0,renew=false}={}){const produced=await studyProduced(ordinal);
  produced.scheduledAt=at(anchor+ordinal*20000);produced.capture.capturedAt=at(anchor+ordinal*20000+(renew&&ordinal===44?200:0));
  if(renew)produced.capture.clockSyncId=ordinal<44?"initial-clock":"renewed-clock";produced.run.policy={...produced.run.policy,mimeType:"image/jpeg"};produced.image=new globalThis.Blob([Uint8Array.of(255,216,255,255,217)],{type:"image/jpeg"});
  const hash=Array.from(new Uint8Array(await globalThis.crypto.subtle.digest("SHA-256",await produced.image.arrayBuffer())),b=>b.toString(16).padStart(2,"0")).join("");produced.capture.imageRef={evidenceId:"photo-"+ordinal,contentHash:hash};
  produced.local={status:"stored",ref:{schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device",captureId:produced.capture.captureId,evidenceId:"photo-"+ordinal,contentHash:hash,capturedAt:produced.capture.capturedAt,captureTimeTrust:"verified",retentionAnchor:{startedAt:produced.capture.capturedAt,basis:"verified_capture",reason:"verified_capture_time"},mimeType:"image/jpeg",byteSize:5,localState:"stored",localExpiresAt:at(anchor+ordinal*20000+604800000),lastConfirmedAt:produced.capture.capturedAt,retentionPolicyVersion:"retention-v1"}};
  await h.store.putProduced(owner,produced,model);const behavior=studyBehavior({person_visible:"yes",phone_interaction:"yes",head_down:"no",reading_or_writing:"no",desk_resting:"no"});
  const pipeline=new StudentAnalysisPipeline({behavior,focus:null,store:createStudyDetailPersistence(h.store),currentAuthority:()=>({owner,binding,epoch:"capture"}),nextId:()=>"phone-observation-"+ordinal,timer:h.timer,analysisTimeoutMs:1000});try{await pipeline.consume(produced,new AbortController().signal);}finally{pipeline.destroy();}}
test("production seal preview and final receive candidates before hash without modifying statistics",async()=>{const seen=[];const h=await harness({customizeReady:readyPolicy,extra:{candidates:(batch,history,local,policy,now)=>{const result=withIntervalEvidenceCandidates(batch,history,local,policy,now);seen.push({batch,result,local,policy});assert.equal(canonicalStudyInterval(result.summary),canonicalStudyInterval(batch.summary));assert.equal(canonicalStudyInterval(result.runs),canonicalStudyInterval(batch.runs));return result;}}});
 try{await h.controller.prepare(model);await h.controller.recordStart(studyPlan(),"assigned_study_place");for(let i=0;i<4;i++)await phone(h,i);h.setNow(base+900000);await h.controller.tick();const sent=h.calls.find(c=>c.kind==="sync").submission;assert.equal(sent.batch.candidates.length,1);assert.ok(seen.some(v=>v.batch.batchId==="preview"));assert.ok(seen.some(v=>v.batch.batchId===sent.batch.batchId));assert.equal(seen[0].local.length,4);const row=(await new StudyIntervalOutbox(h.store,h.timer,policy).list(owner))[0];assert.equal(row.entry.batchContentHash,await studyHash(sent.batch));assert.equal(row.entry.batchReceipt.contentHash,row.entry.batchContentHash);}finally{await h.controller.close();}});
test("photo failure occurs after durable summary ACK and never blocks a later summary",async()=>{let photoCalls=0;let h;const extra={candidates:withIntervalEvidenceCandidates,createPhotos:(acknowledged,publish)=>new AcknowledgedIntervalPhotoPass({acknowledged,publish,currentGrant:()=>h.options.currentGrant(),folderReady:async()=>true,now:()=>h.now,retryMs:1000,closeJournal:()=>{},coordinator:{cancelPending(){},authorizeSelection:async()=>false,resumePending:async()=>[],afterAcknowledged:async(batch,result)=>{photoCalls++;const row=(await acknowledged()).find(r=>r.entry.submission.batch.batchId===batch.batchId);assert.ok(row.entry.batchReceipt);assert.ok(await h.store.document(owner,"interval-batch-acks",batch.batchId));assert.equal(result.receipt.contentHash,row.entry.batchReceipt.contentHash);throw Error("photo-upload-failed");}}})};
 h=await harness({customizeReady:readyPolicy,extra});try{await h.controller.prepare(model);await h.controller.recordStart(studyPlan(),"assigned_study_place");for(let i=0;i<4;i++)await phone(h,i);h.setNow(base+900000);await h.controller.tick();await h.controller.retryPhotos();assert.ok(photoCalls>0);const rows=await new StudyIntervalOutbox(h.store,h.timer,policy).list(owner);assert.equal(rows[0].entry.state,"acknowledged");assert.equal(h.controller.getSnapshot().acknowledged,1);assert.equal(h.controller.getSnapshot().phase,"ready");assert.equal(h.controller.getSnapshot().photos.phase,"failed");await h.controller.flush();assert.equal(h.controller.getSnapshot().acknowledged,1);}finally{await h.controller.close();}});

test("even synchronous photo-adapter failure cannot retry or erase a settled summary",async()=>{const h=await harness({extra:{createPhotos:()=>({request(){throw Error("photo adapter failed");},suspend(){},close:async()=>{}})}});try{await h.controller.prepare(model);await h.controller.recordStart(studyPlan(),"assigned_study_place");await h.observe(0);h.setNow(base+900000);await h.controller.tick();assert.equal(h.controller.getSnapshot().phase,"ready");assert.equal(h.controller.getSnapshot().acknowledged,1);assert.equal(h.controller.getSnapshot().issue,null);assert.equal(h.controller.getSnapshot().photos.phase,"failed");const rows=await new StudyIntervalOutbox(h.store,h.timer,policy).list(owner);assert.equal(rows[0].entry.state,"acknowledged");assert.ok(rows[0].entry.batchReceipt);}finally{await h.controller.close();}});


test("rebased profile watermark defers candidate hashing until settlement and preserves first ACKs across two photo-enabled ticks",async()=>{
 let settled=false,candidateCalls=0,photoWakes=0,h;
 h=await harness({customizeReady:readyPolicy,extra:{settledThrough:()=>settled,
  candidates:(batch,...args)=>{candidateCalls++;const result=withIntervalEvidenceCandidates(batch,...args);assert.equal(canonicalStudyInterval(result.summary),canonicalStudyInterval(batch.summary));assert.equal(canonicalStudyInterval(result.runs),canonicalStudyInterval(batch.runs));return result;},
  createPhotos:(acknowledged,publish)=>new AcknowledgedIntervalPhotoPass({acknowledged,publish,currentGrant:()=>h.options.currentGrant(),folderReady:async()=>true,now:()=>h.now,retryMs:1000,closeJournal(){},
   coordinator:{resumePending:async()=>[],cancelPending(){},authorizeSelection:async()=>false,afterAcknowledged:async(batch,result)=>{photoWakes++;const row=(await acknowledged()).find(r=>r.document.id===batch.batchId);assert.ok(row?.entry.batchReceipt);assert.ok(await h.store.document(owner,"interval-batch-acks",batch.batchId));assert.equal(result.receipt.contentHash,row.entry.batchContentHash);return batch.candidates.map(c=>({evidenceId:c.evidenceId,status:"stored",reason:null,ack:null}));}}})}});
 try{
  await h.controller.prepare(model);const plan=studyPlan();plan.reading.capturedAt=at(19900);plan.reading.observedMonotonicMs=19900;plan.reading.clockSyncId="initial-clock";h.setNow(base+19900);await h.controller.recordStart(plan,"assigned_study_place");
  for(let i=0;i<44;i++)await phone(h,i,{anchor:19900,renew:true});
  h.setNow(base+900000);await h.controller.tick();assert.equal(candidateCalls,0,"an incomplete prefix must not freeze a candidate or its content hash");assert.equal(h.calls.filter(c=>c.kind==="sync").length,0);
  await phone(h,44,{anchor:19900,renew:true});settled=true;h.setNow(base+900600);await h.controller.tick();await h.controller.retryPhotos();
  const box=new StudyIntervalOutbox(h.store,h.timer,policy),first=await box.list(owner);assert.equal(first.length,2);assert.ok(first[0].entry.submission.batch.candidates.length>0);assert.equal(first[1].entry.submission.batch.clock.clockSyncId,"renewed-clock");
  for(let i=45;i<90;i++)await phone(h,i,{anchor:19900,renew:true});h.setNow(base+1800500);await h.controller.tick();await h.controller.retryPhotos();
  const rows=await box.list(owner);assert.deepEqual(rows.filter(row=>first.some(old=>old.document.id===row.document.id)),first,"photo candidates cannot rewrite the original hash/body/receipt");
  const latest=new Map();for(const row of rows){const batch=row.entry.submission.batch,old=latest.get(batch.intervalId);if(!old||old.revision<batch.revision)latest.set(batch.intervalId,batch);}
  const batches=[...latest.values()].sort((a,b)=>a.window.start.localeCompare(b.window.start));assert.equal(batches.length,3);for(let i=1;i<batches.length;i++)assert.equal(batches[i-1].window.end,batches[i].window.start);
  // Episode context can cause an explicit candidate-only revision; original frozen source/ACK stays intact.
  for(const batch of batches.filter(b=>b.revision>1)){const original=first.find(row=>row.entry.submission.batch.intervalId===batch.intervalId);assert.ok(original);assert.equal(batch.previousRevisionHash,original.entry.batchContentHash);assert.deepEqual(batch.summary,original.entry.submission.batch.summary);assert.deepEqual(batch.runs,original.entry.submission.batch.runs);}
  const merged=mergeStudyIntervals(batches,analysisPolicy());assert.equal(merged.summary.counts.capturesReceived,90);assert.ok(photoWakes>0);assert.equal(h.controller.getSnapshot().phase,"ready");assert.equal(h.controller.getSnapshot().issue,null);assert.notEqual(h.controller.getSnapshot().photos?.phase,"failed");assert.equal(h.controller.getSnapshot().acknowledged,rows.length);
 }finally{await h.controller.close();}
});
