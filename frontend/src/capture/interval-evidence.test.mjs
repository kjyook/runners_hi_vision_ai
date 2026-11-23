/* global AbortController,Response,structuredClone */
import assert from "node:assert/strict";
import test from "node:test";
import {createHash} from "node:crypto";
import {canonicalStudyInterval} from "@runners-high/contracts";
import {interval,at} from "../../../packages/contracts/test/study-interval-fixtures.mjs";
import {IntervalEvidenceCoordinator} from "./interval-evidence-coordinator.ts";
import {createIntervalEvidenceTransport} from "./interval-evidence-transport.ts";
const bytes=Uint8Array.of(255,216,255,255,217),hash=createHash("sha256").update(bytes).digest("hex");
const candidate={evidenceId:"evidence",captureId:"capture",contentHash:hash,capturedAt:at(0),mimeType:"image/jpeg",byteSize:5,reason:"phone_interaction_observed",episodeKey:"facility/student/session/stream/plan/phone_interaction_observed/0"};
function fixture(){
 const batch=interval(0,45,{candidates:[candidate]});const scope={facilityId:"facility",studentId:"student",deviceId:"device"};const source={intervalId:batch.intervalId,revision:1,batchId:batch.batchId,contentHash:createHash("sha256").update(canonicalStudyInterval(batch)).digest("hex")};
 const accepted={status:"accepted",receipt:{schemaVersion:1,...source,receivedAt:at(900)}};
 const permit={schemaVersion:1,permitId:"permit",fence:1,source,...scope,...candidate,requestedAt:at(900),expiresAt:at(1020)};
 const ack={permitId:"permit",assetId:"asset",evidenceId:candidate.evidenceId,contentHash:hash,storedAt:at(900),serverExpiresAt:new Date(Date.parse(at(900))+604800000).toISOString()};
 const state={grant:{owner:{...scope,accountId:"account"},epoch:"epoch"},now:Date.parse(at(900)),online:true,selects:0,reads:[],uploads:0,releases:0,ready:false,lost:false,fail:null,progress:new Map()};
 const journal={async pending(){return structuredClone([...state.progress.values()].filter(v=>v.ack===null));},async get(key){return structuredClone(state.progress.get(key)??null);},async put(key,v){state.progress.set(key,structuredClone(v));},close(){}};
 const transport={async select(input){state.selects++;assert.deepEqual(input,{schemaVersion:1,scope,source,evidenceId:candidate.evidenceId});return {status:"permitted",permit};},async receipt(){return state.ready?{status:"stored",ack}:{status:"unavailable",reason:"receipt_pending"};},async release(){state.releases++;return {status:"released"};},async upload(p,b){state.uploads++;assert.deepEqual(b,bytes);assert.equal(p.contentHash,hash);state.ready=true;if(state.lost)throw new Error("lost_ack");return {status:"stored",ack};},cancelPending(){}};
 let coordinator;const photos={async read(selected,consume,signal,before){state.reads.push(structuredClone(selected));assert.equal("requesterScope" in selected,false);assert.equal("targetRef" in selected,false);assert.equal(selected.expectedHash,hash);assert.equal(await coordinator.authorizeSelection(selected),true);if(state.fail)return {status:"failed",reason:state.fail};if(before&&!await before(signal))return {status:"failed",reason:"unauthorized"};await consume(bytes,signal);return {status:"consumed"};}};
 coordinator=new IntervalEvidenceCoordinator({transport,journal,photos,currentGrant:()=>state.grant,online:()=>state.online,now:()=>state.now});
 return {batch,accepted,permit,ack,scope,state,journal,transport,photos,coordinator};
}
test("summary ACK is required; only the server permitted exact JPEG is read and photo ACK stays independent",async()=>{
 const f=fixture();assert.deepEqual(await f.coordinator.afterAcknowledged(f.batch,f.accepted),[{evidenceId:"evidence",status:"stored",reason:null,ack:f.ack}]);assert.equal(f.state.reads.length,1);assert.equal(f.state.uploads,1);
 assert.equal(f.batch.candidates.length,1);assert.equal(f.accepted.status,"accepted");
 assert.equal((await f.coordinator.afterAcknowledged(f.batch,f.accepted))[0].status,"stored");assert.equal(f.state.reads.length,1);assert.equal(f.state.uploads,1);
 const bad=fixture();await assert.rejects(bad.coordinator.afterAcknowledged(bad.batch,{...bad.accepted,receipt:{...bad.accepted.receipt,contentHash:"a".repeat(64)}}));assert.equal(bad.state.selects,0);
});
test("storage ACK loss recovers original durable permit without reading/uploading file again",async()=>{
 const f=fixture();f.state.lost=true;assert.equal((await f.coordinator.afterAcknowledged(f.batch,f.accepted))[0].status,"failed");assert.equal(f.state.uploads,1);assert.equal(f.state.progress.size,1);
 const recovered=await f.coordinator.resumePending();assert.deepEqual(recovered[0].ack,f.ack);assert.equal(f.state.reads.length,1);assert.equal(f.state.uploads,1);
});
test("folder missing/denied is an independent photo failure and releases an unused reservation",async()=>{
 for(const reason of ["missing","permission_required","expired","index_conflict"]){const f=fixture();f.state.fail=reason;const original=canonicalStudyInterval(f.batch),ack=canonicalStudyInterval(f.accepted);assert.equal((await f.coordinator.afterAcknowledged(f.batch,f.accepted))[0].reason,reason);assert.equal(f.state.releases,1);assert.equal(f.state.uploads,0);assert.equal(canonicalStudyInterval(f.batch),original);assert.equal(canonicalStudyInterval(f.accepted),ack);}
});
test("same-student account/session epoch change aborts authority and never sends bytes",async()=>{
 const f=fixture();f.photos.read=async(selected,consume,signal)=>{f.state.grant={...f.state.grant,epoch:"new-login"};assert.equal(await f.coordinator.authorizeSelection(selected),false);await assert.rejects(consume(bytes,signal));return {status:"failed",reason:"owner_changed"};};assert.deepEqual(await f.coordinator.afterAcknowledged(f.batch,f.accepted),[]);assert.equal(f.state.uploads,0);
});
test("journal failure denies photo IO rather than reporting persistent success",async()=>{
 const f=fixture();f.journal.put=async()=>{throw new Error("private-path-not-for-ui");};const result=await f.coordinator.afterAcknowledged(f.batch,f.accepted);assert.equal(result[0].reason,"dependency_failure");assert.equal(f.state.reads.length,0);assert.equal(f.state.uploads,0);
});
test("cookie/CSRF transport carries exact permit fence and enforces original ACK binding",async()=>{
 const f=fixture(),calls=[],csrf={headerName:"X-CSRF-TOKEN",token:"fixture"};let wrong=false;
 const transport=createIntervalEvidenceTransport({fetch:async(path,init)=>{calls.push([path,init]);if(path.endsWith("/csrf"))return Response.json(csrf);if(path.endsWith("/select"))return Response.json({status:"permitted",permit:f.permit});if(path.endsWith("/content"))return Response.json({status:"stored",ack:wrong?{...f.ack,contentHash:"a".repeat(64)}:f.ack});return Response.json({status:"unavailable",reason:"receipt_pending"},{status:409});}});
 const signal=new AbortController().signal;assert.equal((await transport.select({schemaVersion:1,scope:f.scope,source:f.permit.source,evidenceId:candidate.evidenceId},signal)).status,"permitted");assert.equal((await transport.upload(f.permit,bytes,signal)).status,"stored");
 const upload=calls.find(([path])=>path.endsWith("/content"));assert.equal(upload[1].credentials,"same-origin");assert.equal(upload[1].headers.get("X-RHV-Evidence-Fence"),"1");assert.equal(upload[1].headers.get("X-RHV-Evidence-Permit"),"permit");assert.equal(upload[1].headers.get("X-CSRF-TOKEN"),"fixture");assert.deepEqual(new Uint8Array(await upload[1].body.arrayBuffer()),bytes);
 wrong=true;await assert.rejects(transport.upload(f.permit,bytes,signal),{code:"invalid_response"});
});

test("cancelled old flight cannot borrow a newer active epoch for a late photo continuation", {timeout:10000}, async()=>{
 const f=fixture();
 const oldRead=Promise.withResolvers(),newRead=Promise.withResolvers();
 const releaseOld=Promise.withResolvers(),releaseNew=Promise.withResolvers();
 let reads=0;
 f.photos.read=async(_selected,consume,signal)=>{
  reads++;
  if(reads===1){
   oldRead.resolve();
   await releaseOld.promise;
   await assert.rejects(consume(bytes,signal));
   return {status:"failed",reason:"cancelled"};
  }
  newRead.resolve();
  await releaseNew.promise;
  await consume(bytes,signal);
  return {status:"consumed"};
 };
 try{
  const old=f.coordinator.afterAcknowledged(f.batch,f.accepted);
  await oldRead.promise;
  assert.equal(reads,1);
  f.coordinator.cancelPending();
  f.state.grant={...f.state.grant,epoch:"replacement"};
  const next=f.coordinator.afterAcknowledged(f.batch,f.accepted);
  await newRead.promise;
  assert.equal(reads,2);
  releaseOld.resolve();
  await old;
  assert.equal(f.state.uploads,0);
  releaseNew.resolve();
  assert.equal((await next)[0].status,"stored");
  assert.equal(f.state.uploads,1);
 }finally{
  releaseOld.resolve();
  releaseNew.resolve();
 }
});
