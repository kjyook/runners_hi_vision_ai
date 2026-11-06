import assert from "node:assert/strict";
import test from "node:test";
import { setImmediate } from "node:timers/promises";
import { CaptureProtocolController } from "./protocol-controller.ts";
import { createCaptureTimeSource } from "../../lib/capture/capture-time.ts";

const { structuredClone }=globalThis;
const base=Date.parse("2026-11-04T03:00:00.000Z"),at=ms=>new Date(base+ms).toISOString();
const binding={facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",sessionRevision:1,clientInstanceId:"tab"};
const originalAuthority={accountId:"account",epoch:"auth-1",binding};
function deferred(){let resolve;const promise=new Promise(done=>{resolve=done;});return{promise,resolve};}
async function flush(){await setImmediate();}
function harness(t,config={}) {
  let mono=config.startMono??100,axis=0,sequence=0,cancels=0,current=structuredClone(originalAuthority);
  const initialMono=mono,calls=[],hooks={};
  const time=createCaptureTimeSource({wallNow:()=>base+(config.wallOffset??0)+(mono-initialMono)+100,
    monotonicNow:()=>mono,nextGeneration:()=>`axis-${++axis}`,
    policy:{maxWallJumpMs:5,frameTimingBudgetMs:10,maxUncertaintyMs:10000}});
  const standard={
    issue(request){mono+=10;return{status:"issued",requestId:request.requestId,binding:{schemaVersion:1,
      captureStreamId:`stream-${request.requestId}`,bindingRevision:`binding-v1:${request.requestId}`,
      ...binding,issuedAt:at(110),validUntil:at(config.until??300000)},observedAt:at(110),usable:true};},
    probe(request){mono+=20;return{status:"issued",challenge:{schemaVersion:1,requestId:request.requestId,challengeId:"challenge",
      captureStreamId:request.captureStreamId,clientClockGeneration:request.clientClockGeneration,serverReceivedAt:at(115),serverSentAt:at(120),
      expiresAt:at(30120),nonce:"A".repeat(43)},observedAt:at(130),usable:true};},
    commit(request){mono+=10;return{status:"recorded",requestId:request.requestId,measurement:{schemaVersion:1,clockSyncId:`sync-${request.requestId}`,
      captureStreamId:request.captureStreamId,clientClockGeneration:request.clientClockGeneration,clientReceivedMonoMs:request.clientReceivedMonoMs,
      estimatedServerAtClientReceive:at(130),uncertaintyMs:12,validFrom:at(140),validUntil:at(config.until??300000),policyVersion:"clock-v1",maxDriftPpm:100},
      observedAt:at(140),usable:true};},
  };
  const transport={cancelPending(){cancels++;},capture(){throw Error("not a metadata sender");},analysis(){throw Error("not a metadata sender");}};
  for(const stage of ["issue","probe","commit"])transport[stage]=async(request,signal)=>{
    calls.push({stage,request,signal});return hooks[stage]?hooks[stage](request,signal,standard[stage]):standard[stage](request);
  };
  const controller=new CaptureProtocolController({transport,timeSource:time,currentAuthority:()=>current,nextId:()=>config.nextId?.()??`request-${++sequence}`});
  t.after(()=>controller.destroy());
  return{controller,time,calls,hooks,standard,get mono(){return mono;},set mono(value){mono=value;},get cancels(){return cancels;},
    get current(){return current;},set current(value){current=value;}};
}

test("construction is inert and successful stages produce an immutable ready binding",async t=>{
  const h=harness(t);assert.equal(h.calls.length,0);assert.equal(h.cancels,0);assert.equal(h.time.generation(),"axis-1");
  assert.equal(h.controller.getSnapshot(),h.controller.getSnapshot());
  assert.equal(await h.controller.prepare(),true);assert.deepEqual(h.calls.map(c=>c.stage),["issue","probe","commit"]);
  assert.equal(h.controller.getSnapshot().phase,"ready");assert.ok(Object.isFrozen(h.controller.getSnapshot().binding));
  assert.equal(h.controller.activeBinding().captureStreamId,"stream-request-1");
  assert.equal(h.time.read().clockSyncId,"sync-request-3");
  assert.deepEqual(Object.keys(h.controller.getSnapshot()),["phase","binding","pendingStage","issue"]);
  assert.equal(JSON.stringify(h.controller.getSnapshot()).includes('"nonce"'),false);
  const count=h.calls.length;assert.equal(await h.controller.prepare(),true);assert.equal(h.calls.length,count);
});

test("same-flight prepare and retry coalesce without creating duplicate stages",async t=>{
  const h=harness(t),waiting=deferred();h.hooks.issue=async(request,signal,normal)=>{await waiting.promise;return normal(request);};
  const first=h.controller.prepare(),second=h.controller.prepare();assert.equal(first,second);await flush();
  assert.equal(h.calls.length,1);assert.equal(h.controller.retry(),first);waiting.resolve();assert.equal(await first,true);
  assert.deepEqual(h.calls.map(c=>c.stage),["issue","probe","commit"]);
});

test("unknown issue outcome retains the exact original request and identifier",async t=>{
  const h=harness(t);let tries=0;
  h.hooks.issue=(request,signal,normal)=>{if(++tries===1)throw Error("timeout");return normal(request);};
  assert.equal(await h.controller.prepare(),false);assert.equal(h.controller.getSnapshot().phase,"uncertain");
  assert.equal(h.controller.getSnapshot().pendingStage,"issue");assert.equal(await h.controller.retry(),true);
  const requests=h.calls.filter(c=>c.stage==="issue");assert.equal(requests[0].request,requests[1].request);assert.ok(Object.isFrozen(requests[0].request));
});

test("probe retries preserve c0 and m0 even though local time moved",async t=>{
  const h=harness(t);let tries=0;
  h.hooks.probe=(request,signal,normal)=>{if(++tries===1){h.mono+=50;throw Error("network_error");}return normal(request);};
  assert.equal(await h.controller.prepare(),false);const first=h.calls.find(c=>c.stage==="probe").request;
  assert.equal(await h.controller.retry(),true);const probes=h.calls.filter(c=>c.stage==="probe");assert.equal(probes[1].request,first);
  assert.equal(first.clientSentMonoMs,110);assert.equal(first.clientSentWallAt,at(110));
});

test("lost commit response retries original nonce c1 m1 ID and first measurement",async t=>{
  const h=harness(t);let receipt=null;
  h.hooks.commit=(request,signal,normal)=>{if(receipt===null){receipt=normal(request);throw Error("timeout");}
    return{...receipt,status:"duplicate",observedAt:at(240)};};
  assert.equal(await h.controller.prepare(),false);h.mono=240;
  const first=h.calls.find(c=>c.stage==="commit").request;assert.equal(first.clientReceivedMonoMs,130);
  assert.equal(await h.controller.retry(),true);const commits=h.calls.filter(c=>c.stage==="commit");assert.equal(commits[1].request,first);
  assert.equal(commits[1].request.nonce,"A".repeat(43));assert.equal(commits[1].request.clientReceivedWallAt,at(130));
  assert.equal(h.time.read().clockSyncId,"sync-request-3");
});

test("retryable dependency retains pending but terminal invalid measurement is acknowledged",async t=>{
  const h=harness(t);let tries=0;
  h.hooks.commit=()=>++tries===1?{status:"retryable_error",reason:"dependency_failure"}:{status:"rejected",reason:"invalid_measurement"};
  assert.equal(await h.controller.prepare(),false);assert.equal(h.controller.getSnapshot().pendingStage,"commit");
  assert.equal(await h.controller.retry(),false);assert.equal(h.controller.getSnapshot().phase,"blocked");
  assert.equal(h.controller.getSnapshot().issue,"invalid_measurement");assert.equal(h.controller.getSnapshot().pendingStage,null);
  assert.equal(await h.controller.retry(),false);
  const first=h.calls.filter(c=>c.stage==="commit");assert.equal(first[0].request,first[1].request);
  h.hooks.commit=undefined;assert.equal(await h.controller.prepare(),true);
  assert.equal(h.calls.filter(c=>c.stage==="issue").length,1);assert.notEqual(h.calls.filter(c=>c.stage==="commit").at(-1).request.requestId,first[0].request.requestId);
});

test("unusable duplicate ends an obsolete request without an automatic restart loop",async t=>{
  for(const stage of ["issue","probe","commit"]){
    const h=harness(t);h.hooks[stage]=(request,signal,normal)=>({...normal(request),status:"duplicate",usable:false});
    assert.equal(await h.controller.prepare(),false);assert.equal(h.controller.getSnapshot().pendingStage,null);
    assert.equal(h.controller.getSnapshot().phase,"blocked");const count=h.calls.length;assert.equal(await h.controller.retry(),false);assert.equal(h.calls.length,count);
  }
});

test("authority epoch or account transitions fence every response stage",async t=>{
  for(const stage of ["issue","probe","commit"]){
    const h=harness(t);h.hooks[stage]=(request,signal,normal)=>{const result=normal(request);h.current={...h.current,epoch:"auth-2",accountId:"another-account"};return result;};
    assert.equal(await h.controller.prepare(),false);assert.equal(h.controller.activeBinding(),null);
    assert.equal(h.controller.getSnapshot().pendingStage,null);assert.ok(h.cancels>=1);
    assert.equal(h.calls.length,["issue","probe","commit"].indexOf(stage)+1);
  }
});

test("late old authority response cannot overwrite a newer successful preparation",async t=>{
  const h=harness(t),waiting=deferred();let first=true;
  h.hooks.issue=(request,signal,normal)=>{if(first){first=false;return waiting.promise;}return normal(request);};
  const old=h.controller.prepare();await flush();const request=h.calls[0].request;
  h.current={...h.current,epoch:"auth-2"};h.controller.refresh();assert.equal(h.calls[0].signal.aborted,true);
  assert.equal(await h.controller.prepare(),true);const latest=h.controller.getSnapshot();waiting.resolve(h.standard.issue(request));
  assert.equal(await old,false);assert.equal(h.controller.getSnapshot(),latest);assert.equal(latest.phase,"ready");
});

test("authority transition is published only after replacing the owner, even with a synchronous refresh subscriber",async t=>{
  const h=harness(t),waiting=deferred();h.hooks.issue=()=>waiting.promise;
  const pending=h.controller.prepare();await flush();let notifications=0;
  const unsubscribe=h.controller.subscribe(()=>{notifications++;h.controller.refresh();});
  h.current={...h.current,epoch:"auth-2"};h.controller.refresh();unsubscribe();
  assert.equal(notifications,1);assert.equal(h.controller.getSnapshot().pendingStage,null);
  waiting.resolve(h.standard.issue(h.calls[0].request));assert.equal(await pending,false);
});

test("logout or axis discontinuity cannot commit a mixed generation",async t=>{
  for(const change of ["logout","axis"]){
    const h=harness(t);h.hooks.probe=(request,signal,normal)=>{const result=normal(request);if(change==="logout")h.current=null;else h.time.reset();return result;};
    assert.equal(await h.controller.prepare(),false);assert.equal(h.calls.filter(c=>c.stage==="commit").length,0);
    assert.equal(h.controller.activeBinding(),null);assert.equal(h.controller.getSnapshot().pendingStage,null);
  }
});

test("ready expiry uses the original send monotonic deadline and excludes equality",async t=>{
  const h=harness(t);assert.equal(await h.controller.prepare(),true);
  h.mono=299989;assert.ok(h.controller.activeBinding());h.mono=299990;assert.equal(h.controller.activeBinding(),null);
  assert.equal(h.controller.getSnapshot().issue,"stream_expired");assert.equal(h.calls.length,3);
});

test("response transit and unknown retries cannot extend the server validity period",async t=>{
  const h=harness(t,{until:1000});h.hooks.issue=(request,signal,normal)=>{const result=normal(request);h.mono=1000;return result;};
  assert.equal(await h.controller.prepare(),false);assert.equal(h.controller.getSnapshot().issue,"stream_expired");assert.equal(h.calls.length,1);
  const delayed=harness(t,{until:1000});let tries=0;
  delayed.hooks.issue=(request,signal,normal)=>{if(++tries===1)throw Error("timeout");const result=normal(request);delayed.mono=950;
    return{...result,status:"duplicate",observedAt:at(500)};};
  assert.equal(await delayed.controller.prepare(),false);assert.equal(await delayed.controller.retry(),false);
  assert.equal(delayed.controller.getSnapshot().issue,"stream_expired");assert.equal(delayed.calls.length,2);
});

test("raw local wall may be years away without being used as server UTC expiry",async t=>{
  const h=harness(t,{wallOffset:-365*86400000});assert.equal(await h.controller.prepare(),true);
  assert.ok(h.controller.activeBinding());assert.equal(h.time.read().capturedAt,at(140));
});

test("invalid server JSON or mismatched echo remains unknown with no raw error disclosure",async t=>{
  for(const raw of [()=>({private:()=>"secret"}),request=>({status:"issued",...request}),()=>{throw Error("PRIVATE /Users/local/secret");}]){
    const h=harness(t);h.hooks.issue=raw;assert.equal(await h.controller.prepare(),false);
    assert.equal(h.controller.getSnapshot().phase,"uncertain");assert.equal(h.controller.getSnapshot().pendingStage,"issue");
    assert.equal(JSON.stringify(h.controller.getSnapshot()).includes("PRIVATE"),false);
  }
});

test("duplicate request IDs, invalid authority and monotonic overflow fail without fabricated readiness",async t=>{
  const h=harness(t,{nextId:()=>"repeated"});assert.equal(await h.controller.prepare(),false);
  assert.equal(h.controller.getSnapshot().issue,"invalid_input");assert.equal(h.calls.length,1);
  const invalid=harness(t);invalid.current={...invalid.current,epoch:"bad\n"};assert.equal(await invalid.controller.prepare(),false);assert.equal(invalid.calls.length,0);
  const overflow=harness(t,{startMono:Number.MAX_SAFE_INTEGER-1000});assert.equal(await overflow.controller.prepare(),false);
  assert.equal(overflow.controller.getSnapshot().issue,"clock_invalid");assert.equal(overflow.calls.length,1);
});

test("destroy is terminal and subscriber exceptions cannot retain requests",async t=>{
  const h=harness(t),waiting=deferred();h.hooks.issue=()=>waiting.promise;h.controller.subscribe(()=>{throw Error("render");});
  const pending=h.controller.prepare();await flush();h.controller.destroy();const snapshot=h.controller.getSnapshot();
  waiting.resolve(h.standard.issue(h.calls[0].request));assert.equal(await pending,false);
  assert.equal(h.controller.getSnapshot(),snapshot);assert.equal(snapshot.phase,"destroyed");
  assert.equal(await h.controller.prepare(),false);assert.equal(await h.controller.retry(),false);assert.equal(h.controller.activeBinding(),null);
});
