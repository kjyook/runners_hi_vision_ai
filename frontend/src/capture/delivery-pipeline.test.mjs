import assert from "node:assert/strict";
import test from "node:test";
import { createCaptureTimeSource } from "../../lib/capture/capture-time.ts";
import { CaptureProtocolController } from "./protocol-controller.ts";
import { createCaptureCookieTransport } from "./transport.ts";
import { openDeliveryStore } from "./delivery-store.ts";
import { DeliveryDispatcher } from "./delivery-dispatcher.ts";
import { createDeliveryIdbFixture } from "./test-support/delivery-idb-fixture.mjs";

// Actual client modules and IndexedDB transaction code; fake IDB/network is not browser/server proof.
const { Response, JSON }=globalThis;
const base=Date.parse("2026-11-04T03:00:00.000Z");
const at=value=>new Date(base+value).toISOString();
const owner={accountId:"account",facilityId:"facility",studentId:"student",deviceId:"device"};
const binding={facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",sessionRevision:1,clientInstanceId:"tab"};
const policy={maxRecords:20,maxPayloadBytes:100000,maxAttempts:5,retryDelayMs:50,entryTtlMs:3600000,ackRetentionMs:10000,leaseMs:100};
const json=(body,status=200)=>new Response(JSON.stringify(body),{status,headers:{"Content-Type":"application/json"}});
function serverFixture({loseCommit=false,loseCapture=false}={}) {
  let mono=0,axis=0,id=0,lostCommit=false,lostCapture=false;
  const calls=[],measurements=new Map(),captures=new Map();
  const clock=createCaptureTimeSource({wallNow:()=>base+8*3600000+mono,monotonicNow:()=>mono,nextGeneration:()=>`axis-${++axis}`,
    policy:{maxWallJumpMs:5,frameTimingBudgetMs:10,maxUncertaintyMs:10000}});
  const fetcher=async(path,init)=>{
    mono+=path==="/api/auth/csrf"?2:3;
    if(path==="/api/auth/csrf")return json({headerName:"X-CSRF-TOKEN",token:"fixture-token"});
    const body=JSON.parse(init.body);calls.push({path,body});const observedAt=at(mono+100);
    if(path==="/api/observations/capture-streams")return json({status:"issued",requestId:body.requestId,observedAt,usable:true,
      binding:{schemaVersion:1,captureStreamId:"stream",bindingRevision:"binding-v1",...binding,issuedAt:observedAt,validUntil:at(60105)}});
    if(path==="/api/observations/clock/probe")return json({status:"issued",observedAt,usable:true,challenge:{schemaVersion:1,
      requestId:body.requestId,challengeId:"challenge",captureStreamId:"stream",clientClockGeneration:body.clientClockGeneration,
      serverReceivedAt:observedAt,serverSentAt:observedAt,expiresAt:at(mono+30100),nonce:"A".repeat(43)}});
    if(path==="/api/observations/clock/commit") {
      const duplicate=measurements.has(body.requestId);
      if(!duplicate)measurements.set(body.requestId,{schemaVersion:1,clockSyncId:"sync",captureStreamId:"stream",
        clientClockGeneration:body.clientClockGeneration,clientReceivedMonoMs:body.clientReceivedMonoMs,
        estimatedServerAtClientReceive:at(body.clientReceivedMonoMs+100),uncertaintyMs:50,validFrom:observedAt,
        validUntil:at(60105),policyVersion:"clock-v1",maxDriftPpm:0});
      if(loseCommit&&!lostCommit){lostCommit=true;throw new Error("fixture response lost after storing receipt");}
      return json({status:duplicate?"duplicate":"recorded",requestId:body.requestId,measurement:measurements.get(body.requestId),observedAt,usable:true});
    }
    assert.equal(path,"/api/observations/captures");const duplicate=captures.has(body.captureId);
    if(!duplicate)captures.set(body.captureId,{submission:body,receivedAt:observedAt,associationStatus:"unresolved",assignmentRevision:null,timeTrust:"unverified"});
    if(loseCapture&&!lostCapture){lostCapture=true;throw new Error("fixture response lost after storing metadata");}
    return json({status:duplicate?"duplicate":"accepted",record:captures.get(body.captureId)},duplicate?200:201);
  };
  return {clock,calls,measurements,captures,transport:()=>createCaptureCookieTransport({fetch:fetcher}),nextId:()=>`request-${++id}`,
    now:()=>base+mono,mono:()=>mono,advance:value=>{mono+=value;}};
}
function metadata(reading) {return {schemaVersion:1,captureId:"capture",captureSequence:0,facilityId:"facility",studentId:"student",deviceId:"device",
  sessionId:"session",captureStreamId:"stream",capturedAt:reading.capturedAt,clockSyncId:reading.clockSyncId,clockUncertaintyMs:reading.clockUncertaintyMs,
  capturePurpose:"study_analysis",samplingPolicyVersion:"capture-v1",analysisScheduleVersion:null,analysisSlotId:null,
  analysisEligibility:"eligible",targetScope:"assigned_study_place",imageRef:null};}

test("protocol through actual cookie transport retries the original lost commit and never uses local wall as server expiry",async t=>{
  const server=serverFixture({loseCommit:true});let authority={accountId:"account",epoch:"epoch-1",binding};
  const transport=server.transport();const controller=new CaptureProtocolController({transport,timeSource:server.clock,
    currentAuthority:()=>authority,nextId:server.nextId});t.after(()=>controller.destroy());
  assert.equal(server.calls.length,0);assert.equal(await controller.prepare(),false);
  assert.equal(controller.getSnapshot().phase,"uncertain");assert.equal(controller.getSnapshot().pendingStage,"commit");
  assert.equal(await controller.retry(),true);assert.equal(controller.activeBinding().captureStreamId,"stream");
  const commits=server.calls.filter(call=>call.path.endsWith("/commit"));assert.equal(commits.length,2);
  assert.deepEqual(commits[0].body,commits[1].body);assert.equal(server.measurements.size,1);
  assert.equal(server.clock.read().clockSyncId,"sync");assert.equal("nonce" in controller.getSnapshot(),false);
  authority=null;controller.refresh();assert.equal(controller.activeBinding(),null);
  assert.equal(controller.getSnapshot().pendingStage,null);
});

test("production IDB outbox and dispatcher replay original metadata after reopen and a lost ACK",async t=>{
  const server=serverFixture({loseCapture:true});const authority={accountId:"account",epoch:"epoch-1",binding};
  const protocol=new CaptureProtocolController({transport:server.transport(),timeSource:server.clock,currentAuthority:()=>authority,nextId:server.nextId});
  t.after(()=>protocol.destroy());assert.equal(await protocol.prepare(),true);
  const fixture=createDeliveryIdbFixture();let store=await openDeliveryStore({name:"delivery-fixture",policy,clock:{now:server.now},factory:fixture.factory});
  const original=metadata(server.clock.read());const created=await store.enqueue("capture",owner,original);
  let grant={owner,epoch:"epoch-1"};const timers=new Map();let timerId=0,leaseId=0;
  const timer={now:server.now,set(callback,delay){const id=++timerId;timers.set(id,{callback,delay});return id;},clear(id){timers.delete(id);}};
  let transport=server.transport();let dispatcher=new DeliveryDispatcher({store,transport,currentGrant:()=>grant,nextLeaseToken:()=>`lease-${++leaseId}`,timer,pollMs:20});
  t.after(()=>{dispatcher.stop();store.close();});await dispatcher.flush();
  assert.equal(server.captures.size,0);
  server.advance(created.entry.nextAttemptAt-server.now()-1);await dispatcher.flush();
  assert.equal(server.captures.size,0);
  server.advance(1);await dispatcher.flush();
  const pending=(await store.list(owner))[0];assert.equal(pending.state,"queued");assert.equal(pending.attempts,1);
  assert.equal(server.captures.size,1);dispatcher.stop();store.close();server.advance(100);
  store=await openDeliveryStore({name:"delivery-fixture",policy:{...policy,entryTtlMs:7200000},clock:{now:server.now},factory:fixture.factory});
  const duplicate=await store.enqueue("capture",owner,original);assert.equal(duplicate.status,"duplicate");
  assert.equal(duplicate.entry.createdAt,created.entry.createdAt);assert.equal(duplicate.entry.expiresAt,created.entry.expiresAt);
  grant={owner,epoch:"epoch-2"};transport=server.transport();dispatcher=new DeliveryDispatcher({store,transport,currentGrant:()=>grant,
    nextLeaseToken:()=>`lease-${++leaseId}`,timer,pollMs:20});await dispatcher.flush();
  const acknowledged=(await store.list(owner))[0];assert.equal(acknowledged.state,"acknowledged");assert.equal(acknowledged.attempts,2);
  assert.equal(acknowledged.receipt.status,"duplicate");assert.equal(acknowledged.expiresAt,created.entry.expiresAt);
  assert.equal(server.captures.size,1);const attempts=server.calls.filter(call=>call.path.endsWith("/captures"));
  assert.equal(attempts.length,2);assert.deepEqual(attempts[0].body,attempts[1].body);
  assert.equal(acknowledged.receipt.record.receivedAt,server.captures.get("capture").receivedAt);
  assert.equal((await store.list({...owner,studentId:"different-student"})).length,0);
});
