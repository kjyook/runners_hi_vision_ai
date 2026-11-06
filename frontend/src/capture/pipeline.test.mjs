import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { createHash } from "node:crypto";
import { createCaptureTimeSource } from "../../lib/capture/capture-time.ts";
import { createBrowserCamera } from "../../lib/capture/browser-camera.ts";
import { StudyCaptureProducer } from "../../lib/capture/scheduler.ts";
import { createCaptureCookieTransport } from "./transport.ts";

// The modules are real; video/canvas, filesystem and HTTP responses are controlled fixtures.
const { EventTarget, Blob, Response, structuredClone, JSON } = globalThis;
const base=Date.parse("2026-11-04T03:00:00.000Z");
const at=ms=>new Date(base+ms).toISOString();
const binding={facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",sessionRevision:1,clientInstanceId:"tab"};
const run={binding,captureStreamId:"stream",slotIdPrefix:"slot",folderId:"folder",
  policy:{version:"capture-v1",analysisScheduleVersion:"analysis-v1",cadenceMs:20000,maxLatenessMs:500,
    frameTimeoutMs:5000,processingTimeoutMs:10000,mimeType:"image/jpeg",targetScope:"assigned_study_place"},
  storagePolicy:{version:"retention-v1",retentionDays:7,maxLocalImageBytes:1000000,minFreeBytes:0,maxTransferGraceMs:5000}};
class Track extends EventTarget {
  readyState="live";enabled=true;muted=false;stops=0;
  stop(){this.readyState="ended";this.stops++;}
}
class Video extends EventTarget {
  srcObject=null;readyState=4;videoWidth=640;videoHeight=480;
  play(){return Promise.resolve();}pause(){}
}
async function harness(t,drawDuration=2) {
  let mono=100,axis=0,id=0,encode=null,resolveCaptured;
  const calls=[],saves=[],events=[],timers=new Map();let timerId=0;
  const completed=new Promise(resolve=>{resolveCaptured=resolve;});
  const time=createCaptureTimeSource({wallNow:()=>base+mono,monotonicNow:()=>mono,nextGeneration:()=>`axis-${++axis}`,
    policy:{maxWallJumpMs:5,frameTimingBudgetMs:10,maxUncertaintyMs:10000}});
  const receipt=time.sample();mono=500;
  assert.equal(time.install({schemaVersion:1,clockSyncId:"sync-original",captureStreamId:"stream",clientClockGeneration:receipt.generation,
    clientReceivedMonoMs:100,estimatedServerAtClientReceive:at(0),uncertaintyMs:102,validFrom:at(100),validUntil:at(300000),
    policyVersion:"clock-v1",maxDriftPpm:100},receipt,"stream"),true);
  const track=new Track();const video=new Video();
  const camera=createBrowserCamera({video,mimeType:"image/jpeg",jpegQuality:.8,width:640,height:480,timeReader:time,
    mediaDevices:{getUserMedia:async()=>({getTracks:()=>[track],getVideoTracks:()=>[track],getAudioTracks:()=>[]})},
    createCanvas:()=>({width:0,height:0,getContext:()=>({drawImage(){mono+=drawDuration;}}),toBlob(callback,type){encode=()=>callback(new Blob(["synthetic-frame"],{type}));}})});
  const transport=createCaptureCookieTransport({fetch:async(path,options)=>{
    calls.push({path,options});
    if(path==="/api/auth/csrf")return new Response(JSON.stringify({headerName:"X-CSRF-TOKEN",token:"csrf-fixture"}),{headers:{"Content-Type":"application/json"}});
    assert.equal(path,"/api/observations/captures");const submission=JSON.parse(options.body);
    return new Response(JSON.stringify({status:"accepted",record:{submission,receivedAt:at(10000),associationStatus:"unresolved",
      assignmentRevision:null,timeTrust:"unverified"}}),{status:201,headers:{"Content-Type":"application/json"}});
  }});
  const producer=new StudyCaptureProducer({camera,clock:{now:()=>base+mono},currentBinding:()=>binding,nextId:()=>`id-${++id}`,
    locks:{tryAcquire:async()=>({release(){}})},
    timer:{monotonicNow:()=>mono,set(callback,delay){const key=++timerId;timers.set(key,{callback,delay});return key;},clear(key){timers.delete(key);}},
    store:{save:async input=>{saves.push(structuredClone(input));return {status:"failed",reason:"storage_full",ref:null};}},
    consume:async(value,signal)=>{const result=await transport.capture(value.capture,signal);resolveCaptured({value,result});},onEvent:event=>events.push(event)});
  t.after(()=>{producer.stop();camera.stop();transport.cancelPending();});
  await camera.start();assert.equal(await producer.start(run),true);
  for(let i=0;i<10&&encode===null;i++)await setImmediate();assert.equal(typeof encode,"function");
  return {time,producer,track,calls,saves,timers,completed,finish(){mono=10000;encode();}};
}

test("actual clock/camera/scheduler/cookie modules preserve the sampled frame across reset and delayed encoding",{timeout:2500},async t=>{
  const h=await harness(t);h.time.reset();assert.equal(h.time.generation(),"axis-2");h.finish();
  const {value,result}=await h.completed;
  assert.equal(value.capture.capturedAt,at(400));assert.equal(value.capture.clockSyncId,"sync-original");
  assert.ok(value.capture.clockUncertaintyMs>=113);assert.equal(value.capture.captureStreamId,"stream");
  assert.equal(value.capture.imageRef.contentHash,createHash("sha256").update("synthetic-frame").digest("hex"));
  assert.equal(h.saves[0].captureTimeTrust,"unverified");assert.equal(h.saves[0].policy.retentionDays,7);
  assert.equal(result.status,"accepted");assert.equal(result.record.timeTrust,"unverified");
  const post=h.calls.find(call=>call.path==="/api/observations/captures");
  assert.deepEqual(JSON.parse(post.options.body),value.capture);
  assert.equal(post.options.credentials,"same-origin");assert.equal(post.options.headers["X-CSRF-TOKEN"],"csrf-fixture");
  assert.equal("image" in JSON.parse(post.options.body),false);assert.equal("localPath" in JSON.parse(post.options.body),false);
  h.producer.stop();await setImmediate();assert.equal(h.timers.size,0);assert.ok(h.track.stops>=1);
});

test("over-budget draw sends the original timestamp with explicitly unverified clock fields",{timeout:2500},async t=>{
  const h=await harness(t,20);h.finish();const {value}=await h.completed;
  assert.equal(value.capture.capturedAt,at(400));assert.equal(value.capture.clockSyncId,null);assert.equal(value.capture.clockUncertaintyMs,null);
  assert.equal(h.saves[0].capture.capturedAt,at(400));assert.equal(h.saves[0].captureTimeTrust,"unverified");
});
