import test from "node:test";
import assert from "node:assert/strict";
import {fixture,hash} from "./study-sync-fixtures.mjs";
import {interval,at,header,sample,factors,proofBoundaryParts} from "./study-interval-fixtures.mjs";
import {
 validateStudyRecentStateSnapshot,validateStudyIntervalSyncSubmission,validateStudyIntervalSyncResult,
 validateStudyIntervalPrepareRequest,validateStudyIntervalPrepareResult,validateStudyIntervalPreparePolicy,
 studyRecentStateClaimMatches,studyIntervalSyncRetryMatches,studyIntervalSyncResultMatches,buildStudyRecentStateSnapshot,
 studyIntervalPrepareResultMatches,selectStudyRecentStateSources,summarizeStudyInterval,
} from "../dist/index.js";
const {structuredClone}=globalThis;
test("recent cache is independently bound to exact source revisions, trusted policy and body hashes",()=>{
 const f=fixture();assert.equal(validateStudyRecentStateSnapshot(f.recent).ok,true);assert.equal(validateStudyIntervalSyncSubmission(f.envelope).ok,true);
 assert.equal(studyRecentStateClaimMatches(f.recent,f.sources,f.policy,f.policyHash),true);
 assert.equal(studyRecentStateClaimMatches(f.recent,f.sources.map((s,i)=>i===0?{...s,contentHash:"a".repeat(64)}:s),f.policy,f.policyHash),false);
 assert.equal(studyRecentStateClaimMatches(f.recent,f.sources,{...f.policy,qualityApproved:true},f.policyHash),false);
 assert.equal(studyRecentStateClaimMatches(f.recent,f.sources,f.policy,"a".repeat(64)),false);
 assert.equal(f.recent.result.focusValue,null);assert.equal(f.recent.result.quality,"limited");assert.equal(f.recent.result.summary.counts.capturesReceived,90);
 assert.equal("recentState" in f.batch,false);assert.equal(hash(f.envelope.batch),hash(f.batch));
});
test("batch ACK and recent ACK/rejection/defer are independent and body-specific",()=>{
 const f=fixture(),hashes={batchContentHash:hash(f.batch),recentContentHash:hash(f.recent)};
 for(const recentState of [{status:"accepted",receipt:f.snapshotReceipt},{status:"duplicate",receipt:f.snapshotReceipt},{status:"rejected",reason:"claim_mismatch"},{status:"deferred",reason:"sources_unavailable"}]){
  const result={schemaVersion:1,batch:f.batchResult,recentState};assert.equal(validateStudyIntervalSyncResult(result).ok,true);assert.equal(studyIntervalSyncResultMatches(f.envelope,result,hashes),true);
 }
 assert.equal(studyIntervalSyncResultMatches(f.envelope,{schemaVersion:1,batch:f.batchResult,recentState:{status:"accepted",receipt:{...f.snapshotReceipt,contentHash:"a".repeat(64)}}},hashes),false);
 assert.equal(studyIntervalSyncResultMatches(f.envelope,{schemaVersion:1,batch:{...f.batchResult,receipt:{...f.batchResult.receipt,contentHash:"a".repeat(64)}},recentState:{status:"accepted",receipt:f.snapshotReceipt}},hashes),false);
 assert.equal(validateStudyIntervalSyncResult({schemaVersion:1,batch:{status:"rejected",reason:"unauthorized"},recentState:{status:"accepted",receipt:f.snapshotReceipt}}).ok,false);
 assert.equal(validateStudyIntervalSyncResult({schemaVersion:1,batch:f.batchResult,recentState:{status:"not_processed",reason:"batch_not_accepted"}}).ok,false);
 const only={...f.envelope,recentState:null};assert.equal(studyIntervalSyncResultMatches(only,{schemaVersion:1,batch:f.batchResult,recentState:{status:"not_provided"}},{batchContentHash:hash(f.batch),recentContentHash:null}),true);
});
test("fixed retries cannot change batch revision/body, snapshot or policy while keeping an identity",()=>{
 const f=fixture();assert.equal(studyIntervalSyncRetryMatches(f.envelope,structuredClone(f.envelope)),true);
 assert.equal(studyIntervalSyncRetryMatches(f.envelope,{...f.envelope,recentState:null}),false);
 assert.equal(studyIntervalSyncRetryMatches(f.envelope,{...f.envelope,recentState:{...f.recent,policyHash:"a".repeat(64)}}),false);
});
test("prepare has explicit failures, model-unavailable state and bounded sources across student devices",()=>{
 const f=fixture();assert.equal(validateStudyIntervalPrepareRequest(f.request).ok,true);assert.equal(validateStudyIntervalPreparePolicy(f.preparePolicy).ok,true);assert.equal(validateStudyIntervalPrepareResult(f.prepare).ok,true);
 assert.equal(validateStudyIntervalPrepareRequest({...f.request,model:null}).ok,true);assert.equal(validateStudyIntervalPrepareResult({...f.prepare,sources:[]}).ok,true);
 const other=structuredClone(f.prepare);other.sources[0].batch.scope.deviceId="prior-device";other.sources[0].receipt.contentHash=hash(other.sources[0].batch);assert.equal(validateStudyIntervalPrepareResult(other).ok,true);
 other.sources[0].batch.scope.studentId="different-student";assert.equal(validateStudyIntervalPrepareResult(other).ok,false);
 assert.equal(validateStudyIntervalPreparePolicy({...f.preparePolicy,model:null,modelCompatibility:"compatible"}).ok,false);
 for(const input of [{...f.request,accountId:"private"},{...f.request,schemaVersion:"1"},[f.request]])assert.equal(validateStudyIntervalPrepareRequest(input).ok,false);
});
test("strict snapshot rejects forged counters, numeric focus, wrong scope/ref order and future window",()=>{
 const f=fixture();
 for(const mutate of [s=>s.result.focusValue=90,s=>s.result.summary.counts.seated++,s=>s.sourceRefs.reverse(),s=>s.sourceRefs.push(s.sourceRefs[0]),s=>s.asOf=s.window.start,s=>s.result.latestObservedAt=s.window.end,s=>s.result.findings=[],s=>s.accountId="private"]){const s=structuredClone(f.recent);mutate(s);assert.equal(validateStudyRecentStateSnapshot(s).ok,false);}
 assert.equal(validateStudyIntervalSyncSubmission({...f.envelope,recentState:{...f.recent,scope:{...f.scope,deviceId:"other-device"}}}).ok,false);
 assert.equal(validateStudyIntervalSyncSubmission({...f.envelope,recentState:{...f.recent,sourceRefs:f.recent.sourceRefs.slice(0,1)}}).ok,false);
});
test("wire snapshots reject getters, hidden fields, cycles, sparse arrays and oversize without evaluation",()=>{
 const f=fixture();let calls=0;const accessor={...f.envelope};Object.defineProperty(accessor,"recentState",{enumerable:true,get(){calls++;return f.recent;}});assert.equal(validateStudyIntervalSyncSubmission(accessor).ok,false);assert.equal(calls,0);
 const hidden=structuredClone(f.recent);Object.defineProperty(hidden,"privatePath",{value:"secret"});assert.equal(validateStudyRecentStateSnapshot(hidden).ok,false);
 const cycle={};cycle.self=cycle;assert.equal(validateStudyIntervalSyncSubmission(cycle).ok,false);
 const sparse=structuredClone(f.recent);delete sparse.sourceRefs[0];assert.equal(validateStudyRecentStateSnapshot(sparse).ok,false);
 const oversized={...f.prepare,sources:Array(129).fill(f.prepare.sources[0])};assert.equal(validateStudyIntervalPrepareResult(oversized).ok,false);
 const checked=validateStudyRecentStateSnapshot(f.recent);assert.equal(checked.ok,true);assert.ok(Object.isFrozen(checked.value.result.summary.counts));
 const options={snapshotId:"x",scope:f.scope,policyHash:f.policyHash};Object.defineProperty(options,"snapshotId",{enumerable:true,get(){calls++;return "x";}});assert.throws(()=>buildStudyRecentStateSnapshot(options,f.sources,f.policy));assert.equal(calls,0);
});

test("last two base buckets include their actual parts and never interpolate an arbitrary cutoff",()=>{
 const f=fixture(),all=[interval(0),interval(900),interval(1800)].map(batch=>({batch,contentHash:hash(batch)}));
 assert.throws(()=>buildStudyRecentStateSnapshot({snapshotId:"too-wide",scope:f.scope,policyHash:f.policyHash},all,f.policy));
 const selected=selectStudyRecentStateSources(all,at(2700));assert.equal(selected.length,2);
 assert.deepEqual(new Set(selected.map(s=>s.batch.window.start)),new Set([at(900),at(1800)]));
 const built=buildStudyRecentStateSnapshot({snapshotId:"selected",scope:f.scope,policyHash:f.policyHash},selected,f.policy);assert.equal(built.window.start,at(900));assert.equal(built.window.end,at(2700));
 assert.throws(()=>selectStudyRecentStateSources(all,at(2690)));
});
test("prepare response needs independent canonical policy/source digests and exact request binding",()=>{
 const f=fixture(),computed={policyHash:hash(f.prepare.policy),sourceContentHashes:f.sources.map(({batch,contentHash})=>({intervalId:batch.intervalId,revision:batch.revision,batchId:batch.batchId,contentHash}))};
 assert.equal(studyIntervalPrepareResultMatches(f.request,f.prepare,computed),true);
 assert.equal(studyIntervalPrepareResultMatches({...f.request,deviceId:"wrong-device"},f.prepare,computed),false);
 const changed=structuredClone(f.prepare);changed.policy.modelRegistryVersion="changed-registry";
 assert.equal(studyIntervalPrepareResultMatches(f.request,changed,{...computed,policyHash:hash(changed.policy)}),false);
 const tampered=structuredClone(f.prepare);tampered.sources[0].batch.scope.deviceId="tampered-device";
 const sourceContentHashes=tampered.sources.map(({batch})=>({intervalId:batch.intervalId,revision:batch.revision,batchId:batch.batchId,contentHash:hash(batch)}));
 assert.equal(studyIntervalPrepareResultMatches(f.request,tampered,{...computed,sourceContentHashes}),false);
 assert.equal(validateStudyIntervalPreparePolicy({...f.preparePolicy,recentAnalysisPolicy:{...f.policy,qualityApproved:true}}).ok,false);
});
test("failure, pending and successful unknown stay distinct, and empty partial is neutral",()=>{
 const f=fixture(),h=header(0,30,1,{policy:{...header().policy,model:null},coverage:{expectedObservations:1,expectedCapturedObservations:1,coveredPresenceObservations:0}});
 const batch=summarizeStudyInterval(h,[sample(0,0,{status:"failed",compatible:false,factors:null})]);
 const snapshot=buildStudyRecentStateSnapshot({snapshotId:"failed-source",scope:f.scope,policyHash:f.policyHash},[{batch,contentHash:hash(batch)}],f.policy);
 assert.equal(snapshot.result.quality,"limited");assert.equal(snapshot.result.summary.counts.observationsReceived,1);assert.equal(snapshot.result.summary.counts.failed,1);assert.equal(snapshot.result.summary.counts.unknownPresence,0);
 const pending=summarizeStudyInterval(h,[sample(0,0,{status:"pending",compatible:false,received:false,factors:null})]);
 const pendingSnapshot=buildStudyRecentStateSnapshot({snapshotId:"pending-source",scope:f.scope,policyHash:f.policyHash},[{batch:pending,contentHash:hash(pending)}],f.policy);
 assert.equal(pendingSnapshot.result.quality,"no_data");assert.equal(pendingSnapshot.result.summary.counts.pending,1);
 const phone={...factors,phone_interaction:"yes"},a=summarizeStudyInterval(header(0,5,1),[sample(0,0,{factors:phone})]),empty=summarizeStudyInterval(header(5,15,0),[]),b=summarizeStudyInterval(header(15,90,1),[sample(60,1,{factors:phone})]);
 const result=buildStudyRecentStateSnapshot({snapshotId:"empty-part",scope:f.scope,policyHash:f.policyHash},[a,empty,b].map(batch=>({batch,contentHash:hash(batch)})),f.policy);
 assert.equal(result.result.episodes.length,1);assert.equal(result.result.episodes[0].observationCount,2);
});

test("whole prepare body obeys one MiB even when all 128 compact sources individually pass",()=>{
 const f=fixture(),period={...f.batch.period,end:at(172800)},sources=[];
 for(let i=0;i<128;i++){
  const h=header(i*900,(i+1)*900,45,{period}),batch=summarizeStudyInterval(h,Array.from({length:45},(_,j)=>sample(i*900+j*20,i*45+j,{factors:{...factors,phone_interaction:j%2===0?"yes":"no"}})));
  sources.push({batch,receipt:{schemaVersion:1,batchId:batch.batchId,intervalId:batch.intervalId,revision:batch.revision,contentHash:hash(batch),receivedAt:at(120000)}});
 }
 sources.sort((a,b)=>a.batch.intervalId<b.batch.intervalId?-1:1);const policy={...f.preparePolicy,period},payload={status:"ready",policy,policyHash:hash(policy),sources};
 assert.ok(JSON.stringify(payload).length>1048576);assert.equal(validateStudyIntervalPrepareResult(payload).ok,false);
});

test("local history may exceed 128 parts while selected refs remain bounded",()=>{
 const all=Array.from({length:200},(_,i)=>{const batch=interval(i*20,1);return {batch,contentHash:hash(batch)};});
 const selected=selectStudyRecentStateSources(all,at(4000));assert.ok(selected.length>0&&selected.length<=128);assert.ok(selected.every(s=>s.batch.window.start>=at(2700)));
 let calls=0;const accessor=all.slice();Object.defineProperty(accessor,"0",{enumerable:true,get(){calls++;return all[0];}});assert.throws(()=>selectStudyRecentStateSources(accessor,at(4000)));assert.equal(calls,0);
 assert.throws(()=>selectStudyRecentStateSources(Array(1025).fill(all[0]),at(4000)));
 const tooManyRecent=Array.from({length:129},(_,i)=>{const batch=summarizeStudyInterval(header(i,i+1,0),[]);return {batch,contentHash:hash(batch)};});
 assert.throws(()=>selectStudyRecentStateSources(tooManyRecent,at(129)));
});

test("new optional slot proof survives sync hashes and rebuilds a bounded recent snapshot",()=>{
 const f=fixture(),parts=proofBoundaryParts(),sources=selectStudyRecentStateSources(parts.map(batch=>({batch,contentHash:hash(batch)})),parts.at(-1).window.end);
 const recent=buildStudyRecentStateSnapshot({snapshotId:"proof-snapshot",scope:f.scope,policyHash:f.policyHash},sources,f.policy),batch=parts.at(-1),envelope={schemaVersion:1,batch,recentState:recent};
 assert.equal(validateStudyIntervalSyncSubmission(envelope).ok,true);assert.equal(studyRecentStateClaimMatches(recent,sources,f.policy,f.policyHash),true);
 assert.equal(recent.result.summary.counts.capturesReceived,60);assert.equal(recent.result.summary.captureCoverage.numerator,59);assert.equal(recent.result.summary.captureCoverage.denominator,59);
 assert.equal(studyIntervalSyncRetryMatches(envelope,structuredClone(envelope)),true);
 const old={...batch,coverage:{...batch.coverage}};delete old.coverage.expectedFirstSlotOrdinal;assert.notEqual(hash(old),hash(batch));
});
