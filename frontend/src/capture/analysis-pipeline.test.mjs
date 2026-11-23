import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate, setTimeout as delay } from "node:timers/promises";
import { performance } from "node:perf_hooks";
import { StudentAnalysisPipeline, StudentAnalysisError } from "./analysis-pipeline.ts";
import { validateCaptureSubmission, validateObservationEnvelope } from "@runners-high/contracts";
import { openDeliveryStore } from "./delivery-store.ts";
import { createDeliveryIdbFixture } from "./test-support/delivery-idb-fixture.mjs";
const { Blob, AbortController, structuredClone, crypto } = globalThis;
const base=Date.parse("2026-11-04T03:00:00.000Z");
const owner={accountId:"account",facilityId:"facility",studentId:"student",deviceId:"device"};
const binding={facilityId:"facility",studentId:"student",deviceId:"device",clientInstanceId:"tab",sessionId:"session",sessionRevision:1};
const model={modelId:"behavior-v15",modelArtifactSha256:"a".repeat(64),preprocessVersion:"dual224-v1",decisionPolicyHash:"b".repeat(64)};
const factors={person_visible:"yes",phone_interaction:"no",head_down:"yes",reading_or_writing:"yes",desk_resting:"no"};
const clone=structuredClone;
function deferred(){let resolve,reject;const promise=new Promise((a,b)=>{resolve=a;reject=b;});return{promise,resolve,reject};}
async function until(predicate){const deadline=performance.now()+5000;while(performance.now()<deadline){if(predicate())return;await delay(1);}assert.fail("condition not reached");}
async function produced(id="capture") {
 const image=new Blob(["synthetic image bytes"],{type:"image/png"});
 const hash=Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",await image.arrayBuffer())),n=>n.toString(16).padStart(2,"0")).join("");
 return{run:{binding:clone(binding),captureStreamId:"stream",slotIdPrefix:"slot",folderId:"folder",policy:{version:"capture-v1",analysisScheduleVersion:"analysis-v1",cadenceMs:20000,maxLatenessMs:500,frameTimeoutMs:1000,processingTimeoutMs:2000,mimeType:"image/png",targetScope:"assigned_study_place"},storagePolicy:{version:"retention-v1",retentionDays:7,maxLocalImageBytes:100000,minFreeBytes:0,maxTransferGraceMs:1000}},
  capture:{schemaVersion:1,captureId:id,captureSequence:0,...binding,sessionRevision:undefined,clientInstanceId:undefined,capturedAt:new Date(base).toISOString(),captureStreamId:"stream",capturePurpose:"study_analysis",samplingPolicyVersion:"capture-v1",analysisScheduleVersion:"analysis-v1",analysisSlotId:"slot_0",analysisEligibility:"eligible",clockSyncId:null,clockUncertaintyMs:null,targetScope:"assigned_study_place",imageRef:{evidenceId:`evidence-${id}`,contentHash:hash}},
  scheduledAt:new Date(base).toISOString(),image,local:{status:"failed",reason:"storage_full",ref:null}};
}
async function imageInput(id){const p=await produced(id);delete p.capture.sessionRevision;delete p.capture.clientInstanceId;return p;}
function fixture({focus=null,configured=true,omitRawPhotoReferences=false}={}) {
 let authority={owner:clone(owner),binding:clone(binding),epoch:"epoch1"},now=base,id=0;
 const timers=new Map(),events=[],entries=[],hooks={},listeners=new Set();
 const calls={a:0,b:0,prepare:0,stopA:0,stopB:0,destroyA:0,destroyB:0,images:[],captureQueued:0,ids:0};
 let behaviorState={phase:"ready",model:configured?clone(model):null,issue:configured?null:"model_unconfigured"};if(!configured)behaviorState.phase="idle";
 const behavior={getSnapshot:()=>behaviorState,subscribe:fn=>{listeners.add(fn);return()=>listeners.delete(fn);},
  prepare:async()=>{calls.prepare++;if(hooks.prepare)return hooks.prepare();return configured;},
  analyze:async(captureId,image,signal)=>{calls.a++;calls.images.push(image);events.push("A");if(hooks.a)return hooks.a(captureId,image,signal);return{status:"success",captureId,model:clone(model),factors:clone(factors)};},
  stop(){calls.stopA++;},destroy(){calls.destroyA++;}};
 const store={
  async enqueue(kind,own,body){events.push(`enqueue-${kind}`);const stable=clone(body),ownCopy=clone(own);if(hooks.enqueue)await hooks.enqueue(kind,ownCopy,stable);
   assert.equal((kind==="capture"?validateCaptureSubmission(stable):validateObservationEnvelope(stable)).ok,true);
   const key=kind==="capture"?stable.captureId:stable.submission.captureId;
   const prior=entries.find(x=>x.kind===kind&&(kind==="capture"?x.body.captureId:x.body.submission.captureId)===key);
   if(prior){assert.deepEqual(prior.body,stable);return{status:"duplicate",entry:clone(prior)};}
   const entry={key:`${kind}-${key}`,kind,owner:ownCopy,body:stable,revision:1,createdAt:now,updatedAt:now,expiresAt:now+50000,payloadBytes:JSON.stringify(stable).length,attempts:0,nextAttemptAt:now,state:"queued",leaseToken:null,leaseUntil:null,lastError:null,acknowledgedAt:null,receipt:null};entries.push(entry);return{status:"enqueued",entry:clone(entry)};},
  async list(){if(hooks.list)await hooks.list();return clone(entries);},claim:async()=>null,settle:async()=>false,pruneAcknowledged:async()=>0,close(){} };
 const timer={now:()=>now,set:(cb,delay)=>{const key=++id;timers.set(key,{cb,at:now+delay});return key;},clear:key=>timers.delete(key)};
 const options={behavior,focus,store,omitRawPhotoReferences,currentAuthority:()=>authority,nextId:()=>{calls.ids++;return`observation-${calls.ids}`;},timer,analysisTimeoutMs:1000,onCaptureQueued:value=>{events.push("capture-callback");calls.captureQueued++;if(hooks.callback)hooks.callback(value);}};
 const pipeline=new StudentAnalysisPipeline(options);
 return{pipeline,options,behavior,store,events,entries,hooks,calls,timers,listeners,
  setAuthority:a=>{authority=a;},get authority(){return authority;},setBehavior:value=>{behaviorState=value;for(const fn of listeners)fn();},
  advance:ms=>{now+=ms;for(const [key,t]of [...timers])if(t.at<=now){timers.delete(key);t.cb();}},
  analysis:()=>entries.filter(x=>x.kind==="analysis").map(x=>x.body)};
}
const signal=()=>new AbortController();
const failure=(promise,code)=>assert.rejects(promise,e=>e instanceof StudentAnalysisError&&e.code===code&&e.message===code);

test("constructor is inert and same immutable Blob feeds valid A after durable capture even when photo save failed",async()=>{
 const f=fixture(),p=await imageInput();assert.equal(f.calls.prepare,0);assert.equal(f.entries.length,0);
 try{await f.pipeline.consume(p,signal().signal);assert.deepEqual(f.events,["enqueue-capture","capture-callback","A","enqueue-analysis"]);
  const a=f.analysis()[0];assert.equal(validateObservationEnvelope(a).ok,true);assert.deepEqual(a.submission.factors,factors);assert.equal(a.submission.inferenceStatus,"success");assert.equal(a.submission.analysisRevision,1);
  assert.equal(a.submission.focus.status,"not_run");assert.equal(a.submission.focus.reason,"model_unavailable");
  for(const key of["model","labelSchemaVersion","calibrationVersion","studyVisualSupport","rawScore","calibratedScore","knownProbability","headDirection","gazeDirection","visibility"])assert.equal(a.submission.focus[key],null);
  assert.equal(f.calls.images[0],p.image);assert.equal(f.pipeline.getSnapshot().analysisQueued,1);assert.equal(f.timers.size,0);
 }finally{f.pipeline.destroy();}assert.equal(f.listeners.size,0);
});
test("missing model configuration preserves capture without invented provenance or analysis",async()=>{
 const f=fixture({configured:false});try{await f.pipeline.consume(await imageInput(),signal().signal);assert.equal(f.entries.length,1);assert.equal(f.calls.a,0);assert.equal(f.calls.ids,0);assert.equal(f.pipeline.getSnapshot().issue,"model_unconfigured");}finally{f.pipeline.destroy();}
});
test("capture without provenance preserves its preparation error even if the runner changes during enqueue",async()=>{
 const f=fixture({configured:false}),gate=deferred();
 f.hooks.prepare=()=>{f.setBehavior({phase:"error",model:null,issue:"model_error"});return false;};
 try{
  assert.equal(await f.pipeline.prepare(),false);assert.equal(f.pipeline.getSnapshot().issue,"model_error");
  f.hooks.enqueue=kind=>kind==="capture"?gate.promise:undefined;
  const task=f.pipeline.consume(await imageInput(),signal().signal);await until(()=>f.events.includes("enqueue-capture"));
  f.setBehavior({phase:"ready",model:clone(model),issue:null});gate.resolve();await task;
  assert.deepEqual(f.entries.map(entry=>entry.kind),["capture"]);assert.equal(f.calls.captureQueued,1);
  assert.equal(f.calls.a,0);assert.equal(f.calls.ids,0);assert.equal(f.pipeline.getSnapshot().issue,"model_error");
 }finally{f.pipeline.destroy();}
});
test("replacement authority does not inherit the old capture's model preparation error",async()=>{
 const f=fixture({configured:false}),gate=deferred();
 f.setBehavior({phase:"error",model:null,issue:"model_error"});
 f.hooks.enqueue=kind=>kind==="capture"?gate.promise:undefined;
 f.store.list=async own=>clone(f.entries.filter(entry=>entry.owner.accountId===own.accountId));
 try{
  const task=f.pipeline.consume(await imageInput("old-capture"),signal().signal);await until(()=>f.events.includes("enqueue-capture"));
  const replacement={...owner,accountId:"other"};
  f.setAuthority({...f.authority,owner:replacement,epoch:"epoch2"});
  f.setBehavior({phase:"idle",model:null,issue:"model_unconfigured"});gate.resolve();await task;
  assert.equal(f.pipeline.getSnapshot().issue,null);assert.equal(f.calls.captureQueued,0);
  await f.pipeline.consume(await imageInput("new-capture"),signal().signal);
  assert.equal(f.pipeline.getSnapshot().issue,"model_unconfigured");
  assert.deepEqual(f.entries.map(({kind,owner,body})=>[kind,owner.accountId,body.captureId]),
   [["capture","account","old-capture"],["capture","other","new-capture"]]);
  assert.equal(f.calls.a,0);assert.equal(f.calls.ids,0);
 }finally{f.pipeline.destroy();}
});
test("B errors, mismatched capture and private extras retain exact A and cannot fabricate direction",async()=>{
 for(const make of[()=>{throw Error("/private/path");},()=>({...goodFocus("foreign")}),()=>({...goodFocus("capture"),localPath:"secret"})]){
  const focus={analyze:async(...args)=>make(...args),stop(){},destroy(){}};const f=fixture({focus});try{await f.pipeline.consume(await imageInput(),signal().signal);const a=f.analysis()[0].submission;assert.deepEqual(a.factors,factors);assert.equal(a.focus.status,"failed");assert.equal(a.focus.reason,"model_error");assert.equal(a.focus.headDirection,null);assert.equal(JSON.stringify(a).includes("secret"),false);}finally{f.pipeline.destroy();}
 }
});
function goodFocus(captureId){return{schemaVersion:1,captureId,status:"success",model:{...model,modelId:"focus-research"},labelSchemaVersion:"focus-v1",calibrationVersion:null,studyVisualSupport:"unknown",rawScore:.7,calibratedScore:null,knownProbability:.2,headDirection:{horizontal:"unknown",vertical:"unknown"},gazeDirection:"unknown",visibility:{eyes:"unknown",face:"unknown",hands:"unknown",book:"unknown"},reason:"insufficient_visibility"};}
test("a valid optional B receives A factors and same Blob but does not imply calibration approval",async()=>{
 let received;const f=fixture({focus:{analyze:async(id,image,a)=>{received={image,a};return goodFocus(id);},stop(){},destroy(){}}}),p=await imageInput();try{await f.pipeline.consume(p,signal().signal);assert.equal(received.image,p.image);assert.deepEqual(received.a,factors);assert.equal(f.analysis()[0].submission.focus.calibratedScore,null);assert.equal(f.pipeline.getSnapshot().focusStatus,"available");}finally{f.pipeline.destroy();}
});
test("A malformed result, wrong identity or changed model is recorded as configured failure, never positive labels",async()=>{
 for(const result of[{status:"success",captureId:"foreign",model,factors},{status:"success",captureId:"capture",model:{...model,modelId:"new"},factors},{status:"success",captureId:"capture",model,factors:{...factors,person_visible:.9}}]){
  const f=fixture();f.hooks.a=async()=>result;try{await f.pipeline.consume(await imageInput(),signal().signal);const a=f.analysis()[0].submission;assert.equal(a.inferenceStatus,"failed");assert.equal(a.failureReason,"model_error");assert.equal(a.factors,null);assert.deepEqual(a.model,model);}finally{f.pipeline.destroy();}
 }
});
test("A model provenance is pinned before capture commit and cannot silently switch mid-frame",async()=>{
 const f=fixture(),gate=deferred();f.hooks.enqueue=kind=>kind==="capture"?gate.promise:undefined;const task=f.pipeline.consume(await imageInput(),signal().signal);await until(()=>f.events.includes("enqueue-capture"));
 const next={...model,modelId:"replacement"};f.setBehavior({phase:"ready",model:next,issue:null});f.hooks.a=async id=>({captureId:id,status:"success",model:next,factors});gate.resolve();try{await task;assert.deepEqual(f.analysis()[0].submission.model,model);assert.equal(f.analysis()[0].submission.inferenceStatus,"failed");}finally{f.pipeline.destroy();}
});
test("mismatching Blob hash or unsupported image records unsupported input while retaining capture",async()=>{
 for(const change of[p=>{p.capture.imageRef.contentHash="0".repeat(64);},p=>{p.image=new Blob(["x"],{type:"text/plain"});}]){
  const f=fixture(),p=await imageInput();change(p);try{await f.pipeline.consume(p,signal().signal);assert.equal(f.calls.a,0);assert.equal(f.analysis()[0].submission.failureReason,"unsupported_input");assert.equal(f.analysis()[0].submission.factors,null);assert.equal(f.entries[0].kind,"capture");}finally{f.pipeline.destroy();}
 }
});
test("queued analysis retry reuses original ID/time/body and never infers or extends TTL",async()=>{
 const f=fixture(),p=await imageInput();try{await f.pipeline.consume(p,signal().signal);const first=clone(f.entries);f.advance(100);await f.pipeline.consume(p,signal().signal);assert.equal(f.calls.a,1);assert.equal(f.calls.ids,1);assert.equal(f.calls.captureQueued,1);assert.deepEqual(f.entries,first);assert.equal(f.pipeline.getSnapshot().analysisQueued,1);}finally{f.pipeline.destroy();}
});
test("owner changes while capture enqueue is already pending allow only original-scope commit",async()=>{
 const f=fixture(),gate=deferred();f.hooks.enqueue=()=>gate.promise;const task=f.pipeline.consume(await imageInput(),signal().signal);await until(()=>f.events.includes("enqueue-capture"));
 f.setAuthority({...clone(f.authority),owner:{...owner,accountId:"other"},epoch:"epoch2"});gate.resolve();try{await task;assert.equal(f.entries.length,1);assert.equal(f.entries[0].owner.accountId,"account");assert.equal(f.calls.a,0);assert.equal(f.calls.captureQueued,0);assert.equal(f.pipeline.getSnapshot().analysisQueued,0);}finally{f.pipeline.destroy();}
});
test("owner or revision changes during A suppress new analysis and late UI counts",async()=>{
 for(const change of[a=>({...a,epoch:"new"}),a=>({...a,binding:{...a.binding,sessionRevision:2}})]){
  const f=fixture(),gate=deferred();f.hooks.a=()=>gate.promise;const task=f.pipeline.consume(await imageInput(),signal().signal);await until(()=>f.calls.a===1);f.setAuthority(change(clone(f.authority)));gate.resolve({captureId:"capture",status:"success",model,factors});try{await task;assert.equal(f.analysis().length,0);assert.equal(f.pipeline.getSnapshot().analysisQueued,0);}finally{f.pipeline.destroy();}
 }
});
test("external abort and stop settle an uncooperative model without new analysis",async()=>{
 for(const cancel of[(f,a)=>a.abort(),f=>f.pipeline.stop()]){
  const f=fixture(),a=signal();f.hooks.a=()=>new Promise(()=>{});const task=f.pipeline.consume(await imageInput(),a.signal);await until(()=>f.calls.a===1);cancel(f,a);await task;
  assert.equal(f.analysis().length,0);assert.equal(f.timers.size,0);assert.equal(f.pipeline.getSnapshot().phase,"idle");assert.ok(f.calls.stopA>=1);f.pipeline.destroy();
 }
});
test("stage-local A deadline queues a truthful failed observation while authority remains valid",async()=>{
 const f=fixture();f.hooks.a=()=>new Promise(()=>{});const task=f.pipeline.consume(await imageInput(),signal().signal);await until(()=>f.calls.a===1);f.advance(1000);try{await task;assert.equal(f.analysis()[0].submission.failureReason,"resource_limit");assert.equal(f.analysis()[0].submission.factors,null);assert.equal(f.calls.stopA,1);}finally{f.pipeline.destroy();}
});
test("elapsed capture work leaves time to enqueue an inference timeout before producer abort",{timeout:5000},async()=>{
 const f=fixture(),a=signal(),started=deferred();const deadline=f.options.timer.now()+300;
 f.hooks.enqueue=kind=>{if(kind==="capture")f.advance(100);};
 f.hooks.a=()=>{started.resolve();return new Promise(()=>{});};
 f.options.timer.set(()=>a.abort(),300);
 try{
  const task=f.pipeline.consume(await imageInput(),a.signal,()=>deadline-f.options.timer.now());
  await started.promise;f.advance(149);assert.equal(f.analysis().length,0);
  f.advance(1);await task;
  assert.equal(a.signal.aborted,false);assert.equal(f.analysis()[0].submission.failureReason,"resource_limit");
 }finally{f.pipeline.destroy();}
});
test("stage-local B deadline stops B and still queues completed A; external cutoff remains separate",async()=>{
 let calls=0,stops=0;const f=fixture({focus:{analyze:()=>{calls++;return new Promise(()=>{});},stop(){stops++;},destroy(){}}});const task=f.pipeline.consume(await imageInput(),signal().signal);await until(()=>calls===1);f.advance(1000);try{await task;const a=f.analysis()[0].submission;assert.deepEqual(a.factors,factors);assert.equal(a.inferenceStatus,"success");assert.equal(a.focus.status,"failed");assert.equal(a.focus.reason,"resource_limit");assert.equal(stops,1);assert.equal(f.calls.stopA,0);}finally{f.pipeline.destroy();}
});
test("queue failures and incomplete receipts surface finite error and do not infer more",async()=>{
 for(const mode of["reject","missing-receipt","foreign"]){
  const f=fixture();if(mode==="reject")f.hooks.enqueue=()=>{throw Error("private-quota-details");};else f.options.store.enqueue=async()=>mode==="missing-receipt"?{status:"enqueued"}:{status:"enqueued",entry:{kind:"capture",owner:{...owner,accountId:"other"},body:{}}};
  try{await failure(f.pipeline.consume(await imageInput(),signal().signal),"delivery_queue_failed");assert.equal(f.calls.a,0);assert.equal(f.pipeline.getSnapshot().issue,"delivery_queue_failed");assert.equal(JSON.stringify(f.pipeline.getSnapshot()).includes("private"),false);}finally{f.pipeline.destroy();}
 }
});
test("analysis enqueue can commit only original owner after revoke, without queued success on new UI",{timeout:5000},async()=>{
 const f=fixture(),gate=deferred(),entered=deferred();
 f.hooks.enqueue=kind=>{if(kind==="analysis"){entered.resolve();return gate.promise;}};
 const task=f.pipeline.consume(await imageInput(),signal().signal);
 try{await Promise.race([entered.promise,task.then(()=>assert.fail("analysis enqueue was not reached"))]);f.setAuthority(null);gate.resolve();await task;assert.equal(f.analysis().length,1);assert.deepEqual(f.entries[1].owner,owner);assert.equal(f.pipeline.getSnapshot().analysisQueued,0);}finally{gate.resolve();f.pipeline.destroy();}
});
test("concurrent consume is bounded and reentrant subscribers cannot start another frame",async()=>{
 const f=fixture(),gate=deferred(),p=await imageInput();f.hooks.a=()=>gate.promise;let reentrant;
 f.pipeline.subscribe(()=>{if(f.pipeline.getSnapshot().phase==="analyzing"&&!reentrant)reentrant=f.pipeline.consume(p,signal().signal).catch(e=>e);});
 const task=f.pipeline.consume(p,signal().signal);await until(()=>f.calls.a===1);assert.equal((await reentrant).code,"resource_limit");gate.resolve({captureId:"capture",status:"success",model,factors});try{await task;assert.equal(f.calls.a,1);assert.equal(f.entries.length,2);}finally{f.pipeline.destroy();}
});
test("explicit prepare is single-flight and abortable without a camera, queue or inference",async()=>{
 const f=fixture(),gate=deferred(),a=signal();f.hooks.prepare=()=>gate.promise;const first=f.pipeline.prepare(a.signal),second=f.pipeline.prepare();await until(()=>f.calls.prepare===1);a.abort();assert.equal(await first,false);assert.equal(await second,false);assert.equal(f.entries.length,0);assert.equal(f.calls.a,0);assert.equal(f.pipeline.getSnapshot().phase,"idle");f.pipeline.destroy();
});
test("destroy unsubscribes and settles pending ports even if model teardown throws",async()=>{
 const f=fixture(),gate=deferred();f.hooks.a=()=>gate.promise;f.behavior.destroy=()=>{f.calls.destroyA++;throw Error("private");};const task=f.pipeline.consume(await imageInput(),signal().signal);await until(()=>f.calls.a===1);f.pipeline.destroy();await task;gate.resolve({captureId:"capture",status:"success",model,factors});await setImmediate();assert.equal(f.listeners.size,0);assert.equal(f.timers.size,0);assert.equal(f.pipeline.getSnapshot().phase,"destroyed");assert.equal(f.analysis().length,0);
});
test("actual DeliveryStore module commits capture and common observation to synthetic IndexedDB",async()=>{
 const f=fixture(),idb=createDeliveryIdbFixture();const store=await openDeliveryStore({name:"pipeline-synthetic-idb",factory:idb.factory,clock:{now:()=>base},policy:{maxRecords:10,maxPayloadBytes:100000,maxAttempts:3,retryDelayMs:100,entryTtlMs:10000,ackRetentionMs:0,leaseMs:1000}});
 f.pipeline.destroy();const pipeline=new StudentAnalysisPipeline({...f.options,store});try{await pipeline.consume(await imageInput(),signal().signal);const rows=await store.list(owner);assert.equal(rows.length,2);assert.equal(rows[0].owner.accountId,"account");assert.equal(rows.filter(x=>x.kind==="analysis").length,1);assert.equal(validateObservationEnvelope(rows.find(x=>x.kind==="analysis").body).ok,true);}finally{pipeline.destroy();store.close();}
});

test("external producer cutoff during B fences new queue even though A already completed",async()=>{
 let calls=0,stops=0;const f=fixture({focus:{analyze:()=>{calls++;return new Promise(()=>{});},stop(){stops++;},destroy(){}}}),abort=signal();
 const task=f.pipeline.consume(await imageInput(),abort.signal);await until(()=>calls===1);abort.abort();await task;
 assert.equal(f.calls.a,1);assert.equal(f.analysis().length,0);assert.ok(stops>=1);assert.equal(f.timers.size,0);f.pipeline.destroy();
});
test("capture notification failure cannot erase A and sanitized structured model errors retain their reason",async()=>{
 const f=fixture();f.hooks.callback=()=>{throw Error("private-ui");};f.hooks.a=()=>{throw{code:"model_unavailable",detail:"private-model-path"};};
 try{await f.pipeline.consume(await imageInput(),signal().signal);const a=f.analysis()[0].submission;assert.equal(a.failureReason,"model_unavailable");assert.equal(a.factors,null);assert.equal(JSON.stringify(a).includes("private"),false);}finally{f.pipeline.destroy();}
});
test("caller mutation during async queue cannot change pinned capture or its model input",async()=>{
 const f=fixture(),gate=deferred(),p=await imageInput();f.hooks.enqueue=kind=>kind==="capture"?gate.promise:undefined;const task=f.pipeline.consume(p,signal().signal);await until(()=>f.events.includes("enqueue-capture"));
 p.capture.captureId="tampered";p.run.binding.studentId="other";p.local.reason="private-raw-error";gate.resolve();
 try{await task;assert.equal(f.entries[0].body.captureId,"capture");assert.equal(f.analysis()[0].submission.captureId,"capture");assert.equal(f.calls.images[0],p.image);}finally{f.pipeline.destroy();}
});
test("input scope/accessors and incomplete local state fail before any metadata mutation",async()=>{
 for(const change of[p=>{p.run.binding.studentId="foreign";},p=>{p.local={status:"stored",ref:null};},p=>{p.local={status:"failed",reason:"/private/path",ref:null};},p=>{Object.defineProperty(p,"capture",{get(){throw Error("private getter");},enumerable:true});}]){
  const f=fixture(),p=await imageInput();change(p);try{await failure(f.pipeline.consume(p,signal().signal),"invalid_input");assert.equal(f.entries.length,0);assert.equal(f.calls.a,0);}finally{f.pipeline.destroy();}
 }
});
test("existing foreign or malformed analysis cannot become a retry acknowledgement",async()=>{
 for(const value of[{kind:"analysis",owner:{...owner,accountId:"other"},body:{}},{kind:"analysis",owner,body:{scope:{},submission:{captureId:"capture"}}}]){
  const f=fixture();f.options.store.list=async()=>[value];try{await failure(f.pipeline.consume(await imageInput(),signal().signal),"delivery_queue_failed");assert.equal(f.calls.a,0);assert.equal(f.entries.length,1);}finally{f.pipeline.destroy();}
 }
});
test("store that never settles is bounded and a late commit cannot manufacture analysis success",async()=>{
 const f=fixture(),gate=deferred();f.hooks.enqueue=()=>gate.promise;const task=f.pipeline.consume(await imageInput(),signal().signal);await until(()=>f.events.includes("enqueue-capture"));f.advance(1000);
 await failure(task,"resource_limit");assert.equal(f.pipeline.getSnapshot().issue,"resource_limit");gate.resolve();await setImmediate();assert.equal(f.entries.length,1);assert.equal(f.analysis().length,0);assert.equal(f.calls.captureQueued,0);assert.equal(f.timers.size,0);f.pipeline.destroy();
});

test("prepare cannot publish ready if authority disappears while reading the returned model snapshot",async()=>{
 const f=fixture();f.behavior.getSnapshot=()=>{f.setAuthority(null);return{phase:"ready",model:clone(model),issue:null};};
 try{assert.equal(await f.pipeline.prepare(),false);assert.notEqual(f.pipeline.getSnapshot().phase,"ready");assert.equal(f.entries.length,0);}finally{f.pipeline.destroy();}
});
test("stop suppresses reentrant consume while model stop publishes a final snapshot",async()=>{
 const f=fixture(),p=await imageInput();let reentered;
 f.behavior.stop=()=>{f.calls.stopA++;f.setBehavior({phase:"idle",model:clone(model),issue:null});};
 f.pipeline.subscribe(()=>{if(!reentered)reentered=f.pipeline.consume(p,signal().signal);});f.pipeline.stop();await reentered;
 assert.equal(f.entries.length,0);assert.equal(f.calls.a,0);assert.equal(f.pipeline.getSnapshot().phase,"idle");f.pipeline.destroy();
});
test("deadline firing before action microtask does not start metadata mutation afterward",async()=>{
 const f=fixture();f.options.timer.set=cb=>{cb();return 1;};
 try{await failure(f.pipeline.consume(await imageInput(),signal().signal),"resource_limit");await setImmediate();assert.equal(f.entries.length,0);assert.equal(f.events.length,0);}finally{f.pipeline.destroy();}
});


test("local-only raw delivery enqueues no photo pointer and still runs A on the local image",async()=>{
 const f=fixture({omitRawPhotoReferences:true}),p=await imageInput();let localPointer;
 f.hooks.callback=value=>{localPointer=value.capture.imageRef;};
 try {
  await f.pipeline.consume(p,signal().signal);
  assert.equal(f.entries.find(entry=>entry.kind==="capture").body.imageRef,null);
  assert.deepEqual(localPointer,p.capture.imageRef);
  assert.equal(f.calls.images[0],p.image);
  assert.deepEqual(f.analysis()[0].submission.factors,factors);
 } finally {f.pipeline.destroy();}
});
