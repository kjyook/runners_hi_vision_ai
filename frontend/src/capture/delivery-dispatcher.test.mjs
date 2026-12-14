import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { DeliveryDispatcher } from "./delivery-dispatcher.ts";
import { openDeliveryStore } from "./delivery-store.ts";
import { CookieJsonError } from "../shared/cookie-json.ts";
import { createDeliveryIdbFixture } from "./test-support/delivery-idb-fixture.mjs";

const { structuredClone, TextEncoder, Object, Promise, JSON } = globalThis;
const base=Date.parse("2026-11-04T03:00:00.000Z");
const owner={accountId:"account",facilityId:"facility",studentId:"student",deviceId:"device"};
const other={accountId:"other",facilityId:"facility",studentId:"other-student",deviceId:"other-device"};
const clone=value=>structuredClone(value);
const equalOwner=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
const at=ms=>new Date(ms).toISOString();
function deferred(){let resolve,reject;const promise=new Promise((a,b)=>{resolve=a;reject=b;});return {promise,resolve,reject};}
async function tick(){for(let i=0;i<5;i++)await setImmediate();}
function capture(id="capture",scope=owner){return {schemaVersion:1,captureId:id,deviceId:scope.deviceId,captureSequence:0,
  facilityId:scope.facilityId,studentId:scope.studentId,sessionId:"session",capturedAt:at(base),captureStreamId:"stream",
  capturePurpose:"study_analysis",samplingPolicyVersion:"capture-v1",analysisScheduleVersion:null,analysisSlotId:null,
  analysisEligibility:"eligible",clockSyncId:null,clockUncertaintyMs:null,targetScope:"assigned_study_place",imageRef:null};}
function analysis(id="analysis",scope=owner){return {scope:{facilityId:scope.facilityId,studentId:scope.studentId,deviceId:scope.deviceId},
  submission:{schemaVersion:1,observationId:id,captureId:"capture",analysisRevision:1,analyzedAt:at(base),inferenceStatus:"success",
    factors:{person_visible:"yes",phone_interaction:"no",head_down:"unknown",reading_or_writing:"yes",desk_resting:"no"},failureReason:null,
    model:{modelId:"model-v1",modelArtifactSha256:"a".repeat(64),preprocessVersion:"preprocess-v1",decisionPolicyHash:"b".repeat(64)},focus:null}};}
function entry(id="capture",scope=owner,kind="capture"){
  const body=kind==="capture"?capture(id,scope):analysis(id,scope);
  return {key:JSON.stringify([scope.accountId,scope.facilityId,scope.studentId,scope.deviceId,kind,id]),kind,owner:clone(scope),body,
    revision:1,createdAt:base,updatedAt:base,expiresAt:base+100000,payloadBytes:new TextEncoder().encode(JSON.stringify(body)).byteLength,
    attempts:0,nextAttemptAt:base,state:"queued",leaseToken:null,leaseUntil:null,lastError:null,acknowledgedAt:null,receipt:null};
}
function captureAck(body,status="accepted"){return {status,record:{submission:clone(body),receivedAt:at(base+1),associationStatus:"unresolved",assignmentRevision:null,timeTrust:"unverified"}};}
function analysisAck(body,status="accepted"){return {status,record:{scope:clone(body.scope),revision:{submission:clone(body.submission),receivedAt:at(base+1),compatibility:"unverified"},captureLink:"pending_capture",captureReceivedAt:null}};}
function harness(t,initial=[entry()],options={}){
  let now=base,sequence=0,timerId=0,grant={owner:clone(owner),epoch:"epoch-1"};
  const rows=clone(initial),calls=[],sends=[],settlements=[],timers=new Map();let closed=0,cancelled=0,reads=0;
  const store={
    async enqueue(){throw Error("unused");},
    async claim(scope,token){calls.push({op:"claim",scope:clone(scope),token});
      for(const row of rows){
        if(!equalOwner(row.owner,scope)||!["queued","sending"].includes(row.state))continue;
        if(now>=row.expiresAt){row.state="expired";row.lastError="delivery_expired";row.leaseToken=null;row.leaseUntil=null;continue;}
        if(row.state==="sending"&&now<row.leaseUntil||row.state==="queued"&&row.nextAttemptAt>now)continue;
        if(row.attempts>=3){row.state="failed";row.lastError="attempts_exhausted";row.leaseToken=null;row.leaseUntil=null;continue;}
        row.state="sending";row.revision++;row.attempts++;row.updatedAt=now;row.leaseToken=token;row.leaseUntil=now+1000;return clone(row);
      }return null;
    },
    async settle(key,revision,token,completion){settlements.push({key,revision,token,completion:clone(completion)});
      const row=rows.find(value=>value.key===key);
      if(!row||row.state!=="sending"||row.revision!==revision||row.leaseToken!==token)return false;
      row.revision++;row.updatedAt=now;row.leaseToken=null;row.leaseUntil=null;
      if(completion.kind==="acknowledged"){row.state="acknowledged";row.receipt=clone(completion.receipt);row.acknowledgedAt=now;row.lastError=null;}
      else {row.state=completion.kind==="failed"?"failed":now>=row.expiresAt?"expired":"queued";row.lastError=completion.reason;row.nextAttemptAt=now+100;}
      return true;
    },
    async list(scope){calls.push({op:"list",scope:clone(scope)});return clone(rows.filter(row=>equalOwner(row.owner,scope)));},
    async pruneAcknowledged(){throw Error("dispatcher must not prune");},close(){closed++;},
  };
  const transport={
    async issue(){throw Error("unused");},async probe(){throw Error("unused");},async commit(){throw Error("unused");},
    async capture(body,signal){sends.push({kind:"capture",body:clone(body),signal});return captureAck(body);},
    async analysis(body,signal){sends.push({kind:"analysis",body:clone(body),signal});return analysisAck(body);},cancelPending(){cancelled++;},
  };
  Object.assign(store,options.store);Object.assign(transport,options.transport);
  const timer={now:()=>now,set(callback,delay){const id=++timerId;timers.set(id,{callback,delay,due:now+delay});return id;},clear(id){timers.delete(id);}};
  const dispatcher=new DeliveryDispatcher({store,transport,currentGrant:()=>{reads++;return grant;},nextLeaseToken:()=>`lease-${++sequence}`,timer,pollMs:options.pollMs??10,onCaptureAcknowledged:options.onCaptureAcknowledged});
  t.after(()=>dispatcher.stop());
  return {dispatcher,store,transport,rows,calls,sends,settlements,timers,timer,get closed(){return closed;},get cancelled(){return cancelled;},get reads(){return reads;},
    setGrant(value){grant=value;},getGrant:()=>grant,
    async advance(ms){now+=ms;for(const [key,value]of [...timers])if(value.due<=now){timers.delete(key);value.callback();}await tick();}};
}

test("construction and absent grant are inert, snapshot stable, stop never closes shared store",async t=>{
  const h=harness(t);assert.equal(h.reads,0);assert.equal(h.calls.length,0);assert.equal(h.timers.size,0);
  assert.equal(h.dispatcher.getSnapshot(),h.dispatcher.getSnapshot());h.setGrant(null);await h.dispatcher.flush();
  assert.equal(h.calls.length,0);assert.equal(h.sends.length,0);h.dispatcher.stop();await h.dispatcher.flush();
  assert.equal(h.closed,0);assert.equal(h.dispatcher.getSnapshot().phase,"stopped");
});
test("coalesced flushes deliver capture and canonical analysis ACKs serially without changing IDs",async t=>{
  const h=harness(t,[entry("one"),entry("alias",owner,"analysis"),entry("two")]);
  let active=0,max=0;
  h.transport.capture=async(body,signal)=>{active++;max=Math.max(max,active);h.sends.push({kind:"capture",body:clone(body),signal});await setImmediate();active--;return captureAck(body);};
  h.transport.analysis=async(body,signal)=>{active++;max=Math.max(max,active);h.sends.push({kind:"analysis",body:clone(body),signal});const ack=analysisAck(body,"duplicate");ack.record.revision.submission.observationId="canonical";active--;return ack;};
  const first=h.dispatcher.flush();assert.equal(h.dispatcher.flush(),first);await first;
  assert.equal(max,1);assert.deepEqual(h.rows.map(row=>row.state),["acknowledged","acknowledged","acknowledged"]);
  assert.equal(h.rows[1].body.submission.observationId,"alias");assert.equal(h.rows[1].receipt.record.revision.submission.observationId,"canonical");
  assert.equal(h.dispatcher.getSnapshot().acknowledged,3);assert.equal(h.timers.size,0);assert.equal(h.closed,0);
});
test("unknown timeout waits persisted due time and retries the exact original payload",async t=>{
  const h=harness(t);const original=clone(h.rows[0]);let attempt=0;
  h.transport.capture=async(body,signal)=>{h.sends.push({body:clone(body),signal});if(++attempt===1)throw new CookieJsonError("timeout");return captureAck(body,"duplicate");};
  await h.dispatcher.flush();assert.equal(h.rows[0].state,"queued");assert.equal(h.rows[0].lastError,"timeout");
  assert.equal(h.rows[0].expiresAt,original.expiresAt);assert.equal(h.rows[0].createdAt,original.createdAt);assert.equal(h.dispatcher.getSnapshot().queued,1);
  await h.advance(50);assert.equal(h.sends.length,1);await h.advance(50);assert.equal(h.sends.length,2);
  assert.deepEqual(h.sends[0].body,h.sends[1].body);assert.equal(h.rows[0].state,"acknowledged");assert.equal(h.rows[0].attempts,2);
});
test("an analysis ready now does not hide its capture's earlier dispatcher wake-up",async t=>{
  let store;
  const h=harness(t,[],{pollMs:1000,store:{
    claim:(...args)=>store.claim(...args),settle:(...args)=>store.settle(...args),list:(...args)=>store.list(...args),
  }});
  store=await openDeliveryStore({name:"first-capture",factory:createDeliveryIdbFixture().factory,clock:{now:h.timer.now},
    policy:{maxRecords:5,maxPayloadBytes:10000,maxAttempts:3,retryDelayMs:100,entryTtlMs:10000,ackRetentionMs:100,leaseMs:200}});
  t.after(()=>store.close());
  const corrected={...capture(),clockSyncId:"clock",clockUncertaintyMs:68};
  await store.enqueue("capture",owner,corrected);
  await store.enqueue("analysis",owner,analysis());
  await h.dispatcher.flush();
  assert.equal(h.sends.length,0);
  assert.deepEqual([...h.timers.values()].map(timer=>timer.delay),[138]);
  await h.advance(137);
  assert.equal(h.sends.length,0);
  await h.advance(1);
  await h.dispatcher.flush();
  assert.deepEqual(h.sends.map(send=>send.kind),["capture","analysis"]);
  assert.deepEqual(h.sends[0].body,corrected);
  assert.equal(h.dispatcher.getSnapshot().acknowledged,2);
});
test("dependency results and opaque errors remain retryable without raw error disclosure",async t=>{
  for(const value of [{status:"retryable_error",reason:"dependency_failure"},Error("PRIVATE/local/path")]){
    const h=harness(t);h.transport.capture=async()=>{if(value instanceof Error)throw value;return value;};await h.dispatcher.flush();
    assert.equal(h.rows[0].state,"queued");assert.ok(["dependency_failure","network_error"].includes(h.rows[0].lastError));
    assert.equal(JSON.stringify(h.dispatcher.getSnapshot()).includes("PRIVATE"),false);h.dispatcher.stop();
  }
});
test("content conflicts and invalid payloads become visible failures, never fresh public IDs",async t=>{
  const h=harness(t,[entry("conflict"),entry("invalid"),entry("good")]);
  h.transport.capture=async body=>{h.sends.push(clone(body));return body.captureId==="conflict"?{status:"conflict",reason:"content_conflict"}:body.captureId==="invalid"?{status:"rejected",reason:"invalid_payload"}:captureAck(body);};
  await h.dispatcher.flush();assert.deepEqual(h.rows.map(row=>row.state),["failed","failed","acknowledged"]);
  await h.dispatcher.flush();assert.equal(h.sends.length,3);assert.equal(h.dispatcher.getSnapshot().failed,2);assert.equal(h.timers.size,0);
});
test("authorization denial blocks its epoch including after null, and refreshed epoch alone can resume",async t=>{
  const h=harness(t);let denied=true;h.transport.capture=async body=>{h.sends.push(clone(body));return denied?{status:"rejected",reason:"device_denied"}:captureAck(body);};
  await h.dispatcher.flush();assert.equal(h.dispatcher.getSnapshot().phase,"blocked");assert.equal(h.timers.size,0);
  await h.dispatcher.flush();h.setGrant(null);h.dispatcher.refresh();h.setGrant({owner:clone(owner),epoch:"epoch-1"});await h.dispatcher.flush();assert.equal(h.sends.length,1);
  denied=false;await h.advance(100);h.setGrant({owner:clone(owner),epoch:"epoch-2"});await h.dispatcher.flush();
  assert.equal(h.sends.length,2);assert.equal(h.rows[0].state,"acknowledged");
});
test("CSRF failure also blocks the same epoch and preserves its original queued row",async t=>{
  const h=harness(t);h.transport.capture=async()=>{h.sends.push("send");throw new CookieJsonError("csrf_rejected",403);};
  await h.dispatcher.flush();assert.equal(h.rows[0].state,"queued");assert.equal(h.rows[0].lastError,"csrf_rejected");
  assert.equal(h.dispatcher.getSnapshot().phase,"blocked");await h.advance(1000);await h.dispatcher.flush();assert.equal(h.sends.length,1);
});
test("scope replacement during claim cannot send or settle the old row",async t=>{
  const h=harness(t,[entry(),entry("other-capture",other)]);const gate=deferred();const original=h.store.claim;let first=true;
  h.store.claim=async(...args)=>{const row=await original(...args);if(first){first=false;await gate.promise;}return row;};
  const work=h.dispatcher.flush();await tick();h.setGrant({owner:clone(other),epoch:"epoch-2"});h.dispatcher.refresh();
  assert.equal(h.dispatcher.getSnapshot().acknowledged,0);gate.resolve();await work;await tick();
  assert.deepEqual(h.sends.map(send=>send.body.studentId),[other.studentId]);assert.equal(h.rows[0].state,"sending");
  assert.equal(h.settlements.length,1);assert.equal(h.settlements[0].key,h.rows[1].key);assert.equal(h.dispatcher.getSnapshot().acknowledged,1);
});
test("logout during ignored abort rejects late ACK without inventing a store confirmation",async t=>{
  const h=harness(t);const gate=deferred();h.transport.capture=async(body,signal)=>{h.sends.push({body:clone(body),signal});await gate.promise;return captureAck(body);};
  const work=h.dispatcher.flush();await tick();h.setGrant(null);h.dispatcher.refresh();assert.equal(h.sends[0].signal.aborted,true);
  gate.resolve();await work;await tick();assert.equal(h.settlements.length,0);assert.equal(h.rows[0].state,"sending");
  assert.equal(h.dispatcher.getSnapshot().acknowledged,0);assert.equal(h.dispatcher.getSnapshot().queued,0);assert.equal(h.timers.size,0);
});
test("mutable authority source is re-read after transport even without an explicit refresh",async t=>{
  const h=harness(t);const gate=deferred();h.transport.capture=async body=>{await gate.promise;return captureAck(body);};
  const work=h.dispatcher.flush();await tick();h.getGrant().owner.accountId="replaced";gate.resolve();await work;await tick();
  assert.equal(h.settlements.length,0);assert.equal(h.rows[0].owner.accountId,"account");assert.equal(h.dispatcher.getSnapshot().acknowledged,0);
});
test("already-started original-owner settle may commit after switch but cannot become current-owner UI ACK",async t=>{
  const h=harness(t);const gate=deferred(),started=deferred();const original=h.store.settle;
  h.store.settle=async(...args)=>{started.resolve();await gate.promise;return original(...args);};
  const work=h.dispatcher.flush();await started.promise;h.setGrant({owner:clone(other),epoch:"other-epoch"});h.dispatcher.refresh();gate.resolve();await work;await tick();
  assert.equal(h.rows[0].state,"acknowledged");assert.equal(h.rows[0].owner.accountId,owner.accountId);
  assert.equal(h.dispatcher.getSnapshot().acknowledged,0);assert.equal(h.dispatcher.getSnapshot().queued,0);
});
test("old-owner list resolving after switch cannot publish old counts",async t=>{
  const h=harness(t);const gate=deferred(),started=deferred();const original=h.store.list;let first=true;
  h.store.list=async scope=>{const rows=await original(scope);if(first){first=false;started.resolve();await gate.promise;}return rows;};
  const work=h.dispatcher.flush();await started.promise;h.setGrant({owner:clone(other),epoch:"other-epoch"});h.dispatcher.refresh();gate.resolve();await work;await tick();
  assert.equal(h.dispatcher.getSnapshot().acknowledged,0);assert.equal(h.dispatcher.getSnapshot().queued,0);
});
test("wrong complete ACK content is retried as unknown outcome, not persisted as a confirmation",async t=>{
  const h=harness(t);h.transport.capture=async body=>{const ack=captureAck(body);ack.record.submission.captureSequence=9;return ack;};
  await h.dispatcher.flush();assert.equal(h.rows[0].state,"queued");assert.equal(h.rows[0].lastError,"invalid_response");assert.equal(h.rows[0].receipt,null);
});
test("foreign claims and opaque store failures fail closed with sanitized view issues",async t=>{
  const h=harness(t);h.store.claim=async()=>{const row=entry("foreign",other);row.state="sending";row.leaseToken="lease-1";return row;};
  await h.dispatcher.flush();assert.equal(h.sends.length,0);assert.equal(h.dispatcher.getSnapshot().phase,"error");assert.equal(h.dispatcher.getSnapshot().issue,"store_corrupt");
  const failed=harness(t);failed.store.claim=async()=>{throw Error("PRIVATE DATABASE/path");};await failed.dispatcher.flush();
  assert.equal(failed.dispatcher.getSnapshot().issue,"store_unavailable");assert.equal(failed.timers.size,0);
});
test("stop is terminal and late transport result does not settle or close a shared store",async t=>{
  const h=harness(t);const gate=deferred();h.transport.capture=async body=>{await gate.promise;return captureAck(body);};
  const work=h.dispatcher.flush();await tick();h.dispatcher.stop();gate.resolve();await work;h.dispatcher.refresh();await h.dispatcher.flush();
  assert.equal(h.settlements.length,0);assert.equal(h.closed,0);assert.equal(h.timers.size,0);assert.equal(h.dispatcher.getSnapshot().phase,"stopped");
});
test("failed expired and exhausted records remain visible without automatic resurrection or pruning",async t=>{
  const failed=entry("failed"),expired=entry("expired"),exhausted=entry("exhausted");failed.state="failed";expired.createdAt=base-100;expired.expiresAt=base;exhausted.attempts=3;
  const h=harness(t,[failed,expired,exhausted]);await h.dispatcher.flush();assert.equal(h.sends.length,0);assert.equal(h.rows.length,3);
  assert.equal(h.dispatcher.getSnapshot().failed,2);assert.equal(h.dispatcher.getSnapshot().expired,1);assert.equal(h.timers.size,0);
});
test("a lost lease cannot produce a local ACK and only its safe reclaim sends again",async t=>{
  const h=harness(t);const original=h.store.settle;let lost=true;
  h.store.settle=async(...args)=>{if(lost){lost=false;return false;}return original(...args);};await h.dispatcher.flush();
  assert.equal(h.rows[0].state,"sending");assert.equal(h.dispatcher.getSnapshot().acknowledged,0);assert.equal(h.dispatcher.getSnapshot().queued,1);
  await h.advance(1000);assert.equal(h.sends.length,2);assert.deepEqual(h.sends[0].body,h.sends[1].body);assert.equal(h.rows[0].state,"acknowledged");
});
test("invalid grant and timer settings cannot cause storage or network access",async t=>{
  const h=harness(t);h.setGrant({owner:clone(owner),epoch:"invalid\n"});await h.dispatcher.flush();assert.equal(h.calls.length,0);assert.equal(h.sends.length,0);
  assert.equal(h.dispatcher.getSnapshot().issue,"invalid_input");
  assert.throws(()=>new DeliveryDispatcher({store:h.store,transport:h.transport,currentGrant:()=>null,nextLeaseToken:()=>"lease",timer:h.timer,pollMs:0}),/invalid_delivery_dispatcher_options/);
});
test("active sending row is included in the current pending count and malformed leases never send",async t=>{
  const h=harness(t);const gate=deferred();h.transport.capture=async body=>{await gate.promise;return captureAck(body);};
  const work=h.dispatcher.flush();await tick();assert.equal(h.dispatcher.getSnapshot().phase,"sending");assert.equal(h.dispatcher.getSnapshot().queued,1);
  gate.resolve();await work;assert.equal(h.dispatcher.getSnapshot().queued,0);assert.equal(h.dispatcher.getSnapshot().acknowledged,1);
  const malformed=harness(t);const original=malformed.store.claim;malformed.store.claim=async(...args)=>{const row=await original(...args);delete row.leaseUntil;return row;};
  await malformed.dispatcher.flush();assert.equal(malformed.sends.length,0);assert.equal(malformed.dispatcher.getSnapshot().issue,"store_corrupt");
});
test("expiry wakes before a later persisted retry even when the polling budget is coarse",async t=>{
  const row=entry();row.expiresAt=base+50;const h=harness(t,[row],{pollMs:1000});
  h.transport.capture=async()=>{h.sends.push("send");throw new CookieJsonError("network_error");};
  // Keep this store fixture lease bounded like the production store.
  const original=h.store.claim;h.store.claim=async(...args)=>{const result=await original(...args);if(result){const stored=h.rows[0];stored.leaseUntil=Math.min(stored.leaseUntil,stored.expiresAt);return clone(stored);}return result;};
  await h.dispatcher.flush();assert.equal([...h.timers.values()][0].delay,50);await h.advance(50);
  assert.equal(h.rows[0].state,"expired");assert.equal(h.sends.length,1);assert.equal(h.dispatcher.getSnapshot().expired,1);assert.equal(h.timers.size,0);
});

test("capture ACK hook runs only after committing its current-grant capture row", async t => {
 const calls=[];
 const h=harness(t,[entry("photo"),entry("analysis",owner,"analysis")],{
  onCaptureAcknowledged(event){assert.equal(h.rows[0].state,"acknowledged");calls.push(event);},
 });
 await h.dispatcher.flush();
 assert.deepEqual(calls,[{kind:"capture",grant:h.getGrant(),receipt:h.rows[0].receipt.record}]);
 const late=harness(t,[entry("late")],{onCaptureAcknowledged:event=>calls.push(event)});
 const settle=late.store.settle;
 late.store.settle=async(...args)=>{const done=await settle(...args);late.setGrant({owner:other,epoch:"other-epoch"});return done;};
 await late.dispatcher.flush();
 assert.equal(late.rows[0].state,"acknowledged");
 assert.equal(calls.length,1);
});
