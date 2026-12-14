import test from "node:test";
import assert from "node:assert/strict";
import { StudentAnalysisPipeline } from "./analysis-pipeline.ts";
import { behaviorV15Model } from "./behavior-v15-policy.ts";
import { openDeliveryStore } from "./delivery-store.ts";
import { DeliveryDispatcher } from "./delivery-dispatcher.ts";
import { createCaptureCookieTransport } from "./transport.ts";
import { createDeliveryIdbFixture } from "./test-support/delivery-idb-fixture.mjs";
const { Blob, Buffer, crypto, Response, AbortController, structuredClone }=globalThis;
const base=Date.parse("2026-11-04T03:00:00.000Z");
const owner={accountId:"account",facilityId:"facility",studentId:"student",deviceId:"device"};
const binding={facilityId:"facility",studentId:"student",deviceId:"device",clientInstanceId:"tab",sessionId:"session",sessionRevision:1};
const factors={person_visible:"yes",head_down:"yes",phone_interaction:"no",reading_or_writing:"yes",desk_resting:"no"};
// Real pipeline/outbox/dispatcher/cookie/common modules. IDB/native inference/HTTP remain controlled fixtures.
test("actual delivery modules retry original analysis after lost ACK without rerunning model or inventing B",async t=>{
 let now=base,id=0,inferences=0,analysisLost=false;const timers=new Map(),calls=[],captured=new Map(),analyzed=new Map();
 const timer={now:()=>now,set(fn,delay){const key=++id;timers.set(key,{fn,delay});return key;},clear:key=>timers.delete(key)};
 const store=await openDeliveryStore({name:"analysis-pipeline-fixture",factory:createDeliveryIdbFixture().factory,clock:{now:()=>now},policy:{maxRecords:20,maxPayloadBytes:100000,maxAttempts:5,retryDelayMs:10,entryTtlMs:3600000,ackRetentionMs:1000,leaseMs:100}});
 const behavior={getSnapshot:()=>({phase:"ready",model:behaviorV15Model,issue:null}),subscribe:()=>()=>{},prepare:async()=>true,
  analyze:async captureId=>{inferences++;return{captureId,status:"success",model:behaviorV15Model,factors};},stop(){},destroy(){}};
 const pipeline=new StudentAnalysisPipeline({behavior,focus:null,store,currentAuthority:()=>({owner,epoch:"epoch",binding}),nextId:()=>`observation-${++id}`,timer,analysisTimeoutMs:5000});
 let grant={owner,epoch:"epoch"};
 const json=(value,status)=>new Response(JSON.stringify(value),{status,headers:{"Content-Type":"application/json"}});
 const transport=createCaptureCookieTransport({fetch:async(url,init)=>{
  if(url==="/api/auth/csrf")return json({headerName:"X-CSRF-TOKEN",token:"synthetic-token"},200);
  const body=JSON.parse(init.body);calls.push({url,body:structuredClone(body)});
  if(url==="/api/observations/captures"){
   const duplicate=captured.has(body.captureId);if(!duplicate)captured.set(body.captureId,{submission:body,receivedAt:new Date(now).toISOString(),associationStatus:"unresolved",assignmentRevision:null,timeTrust:"unverified"});
   return json({status:duplicate?"duplicate":"accepted",record:captured.get(body.captureId)},duplicate?200:201);
  }
  assert.equal(url,"/api/observations/analyses");const duplicate=analyzed.has(body.submission.observationId);
  if(!duplicate)analyzed.set(body.submission.observationId,{scope:body.scope,revision:{submission:body.submission,receivedAt:new Date(now).toISOString(),compatibility:"unverified"},captureLink:"pending_capture",captureReceivedAt:null});
  if(!analysisLost){analysisLost=true;throw new Error("synthetic lost response after receipt");}
  return json({status:duplicate?"duplicate":"accepted",record:analyzed.get(body.submission.observationId)},duplicate?200:201);
 }});
 const dispatcher=new DeliveryDispatcher({store,transport,currentGrant:()=>grant,nextLeaseToken:()=>`lease-${++id}`,timer,pollMs:10});
 t.after(()=>{grant=null;dispatcher.stop();pipeline.destroy();store.close();});
 const image=new Blob(["synthetic-frame"],{type:"image/jpeg"}),hash=Buffer.from(await crypto.subtle.digest("SHA-256",await image.arrayBuffer())).toString("hex");
 const capture={schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",captureId:"capture",captureSequence:1,capturedAt:new Date(base).toISOString(),captureStreamId:"stream",capturePurpose:"study_analysis",samplingPolicyVersion:"sampling-v1",analysisScheduleVersion:"analysis-v1",analysisSlotId:"slot_0",analysisEligibility:"eligible",clockSyncId:null,clockUncertaintyMs:null,targetScope:"assigned_study_place",imageRef:{evidenceId:"evidence",contentHash:hash}};
 const produced={capture,image,scheduledAt:capture.capturedAt,local:{status:"failed",reason:"storage_full",ref:null},run:{binding,captureStreamId:"stream",slotIdPrefix:"slot",folderId:"folder",policy:{version:"sampling-v1",analysisScheduleVersion:"analysis-v1",cadenceMs:20000,maxLatenessMs:500,frameTimeoutMs:5000,processingTimeoutMs:10000,mimeType:"image/jpeg",targetScope:"assigned_study_place"},storagePolicy:{version:"retention-v1",retentionDays:7,maxLocalImageBytes:100000,minFreeBytes:0,maxTransferGraceMs:5000}}};
 await pipeline.consume(produced,new AbortController().signal);assert.equal(inferences,1);
 const queued=(await store.list(owner)).find(row=>row.kind==="analysis");assert.ok(queued);assert.deepEqual(queued.body.submission.factors,factors);
 assert.equal(queued.body.submission.focus.status,"not_run");assert.equal(queued.body.submission.focus.model,null);assert.equal(queued.body.submission.focus.calibratedScore,null);
 await dispatcher.flush();assert.equal(analysisLost,true);
 now+=20;await pipeline.consume(produced,new AbortController().signal);assert.equal(inferences,1);assert.equal((await store.list(owner)).length,2);
 await dispatcher.flush();const final=await store.list(owner);assert.equal(final.filter(row=>row.state==="acknowledged").length,2);
 const tries=calls.filter(call=>call.url.endsWith("/analyses"));assert.equal(tries.length,2);assert.deepEqual(tries[0].body,tries[1].body);
 const acknowledged=final.find(row=>row.kind==="analysis");assert.deepEqual(acknowledged.body,queued.body);assert.equal(acknowledged.createdAt,queued.createdAt);assert.equal(acknowledged.expiresAt,queued.expiresAt);
 assert.equal(acknowledged.receipt.record.revision.compatibility,"unverified");assert.equal(JSON.stringify(tries).includes("synthetic-frame"),false);
 assert.equal((await store.list({...owner,studentId:"foreign"})).length,0);
});
