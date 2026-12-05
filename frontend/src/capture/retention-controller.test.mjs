import test from "node:test";
import assert from "node:assert/strict";
import { PhotoRetentionController } from "./retention-controller.ts";
const { setImmediate, structuredClone } = globalThis;
const NOW=Date.parse("2026-11-04T03:00:00.000Z");
const member={membershipId:"membership",facilityId:"facility",facilityName:"학습관",role:"student",studentId:"student"};
const owner={accountId:"account",facilityId:"facility",studentId:"student",deviceId:"device"};
const connection={schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device",registrationRevision:1,connectionRevision:1,
 connectedAt:new Date(NOW-600000).toISOString(),expiresAt:new Date(NOW-1).toISOString(),disconnectedAt:new Date(NOW-100).toISOString(),checkedAt:new Date(NOW).toISOString(),status:"disconnected"};
const authState=()=>({phase:"signed_in",session:{schemaVersion:1,accountId:"account",loginId:"student",authenticatedAt:new Date(NOW-10000).toISOString(),expiresAt:new Date(NOW+100000).toISOString(),memberships:[member]},issue:null,retryAfterSeconds:null});
const hostState=()=>({phase:"disconnected",memberships:[member],selectedMembershipId:"membership",connection,issue:null,study:{phase:"stopped"}});
function source(state){const listeners=new Set();return{state,getSnapshot(){return this.state;},subscribe(fn){listeners.add(fn);return()=>listeners.delete(fn);},set(next){this.state=next;for(const fn of listeners)fn();},listeners};}
function deferred(){let resolve,reject;const promise=new Promise((yes,no)=>{resolve=yes;reject=no;});return{promise,resolve,reject};}
const turn=()=>new Promise(resolve=>setImmediate(resolve));
function fixture(overrides={},states={}){
 const auth=source(states.auth??authState()),study=source(states.host??hostState());
 const calls={digests:[],names:[],opens:0,closes:0,cleanup:0,ports:[],signals:[],factories:0};let now=NOW;
 const index={get:async()=>null,put:async()=>true,list:async()=>[],rememberFolder:async()=>{},getFolder:async()=>null,close(){calls.closes++;}};
 const runtime={now:()=>now,digestOwner:async value=>{calls.digests.push(value);return "a".repeat(64);},
  openPhotos:async name=>{calls.opens++;calls.names.push(name);return index;},createLocks:()=>({tryAcquire:async()=>null}),
  createStore:ports=>{calls.factories++;calls.ports.push(ports);return{save:async()=>{},read:async()=>{},cleanup:async signal=>{calls.cleanup++;calls.signals.push(signal);return[];}};},...overrides};
 const controller=new PhotoRetentionController({auth,study,runtime});
 if(states.cleanupOffline)controller.bindOfflineCleanup(states.cleanupOffline);
 return{auth,study,calls,runtime,index,controller,setNow(value){now=value;}};
}
async function done(f){await f.controller.run();return f.controller.getSnapshot();}

test("initial signed-in device auto-cleans without capture preparation even paused/disconnected/lease-expired",async()=>{
 const f=fixture();assert.equal(f.controller.getSnapshot().phase,"cleaning");await turn();
 assert.equal(f.calls.cleanup,1);assert.equal(f.controller.getSnapshot().phase,"ready");assert.deepEqual(f.calls.digests,[owner]);
 assert.deepEqual(f.calls.names,[`rhv-photos-v1-${"a".repeat(64)}`]);assert.equal(f.calls.closes,1);
 const ports=f.calls.ports[0];assert.deepEqual(Object.keys(ports).sort(),["authorizeRequest","clock","currentOwner","freeBytes","index","locks"].sort());
 assert.equal(await ports.authorizeRequest({}),false);assert.equal(await ports.freeBytes({}),null);
 assert.equal(ports.currentOwner(),null,"finished capability cannot be reused");f.controller.destroy();
});
test("current owner is exact three-key photo identity while cleanup capability is active",async()=>{
 const gate=deferred(),f=fixture({createStore:ports=>({cleanup:async()=>{f.captured=ports;await gate.promise;return[];}})});await turn();
 assert.deepEqual(f.captured.currentOwner(),{facilityId:"facility",studentId:"student",deviceId:"device"});
 assert.deepEqual(Object.keys(f.captured.currentOwner()).sort(),["deviceId","facilityId","studentId"]);
 gate.resolve();await f.controller.run();f.controller.destroy();
});
test("signed-out, checking, expired auth, teacher, mismatched membership or missing device never open storage",async()=>{
 const invalid=[];invalid.push({auth:{...authState(),phase:"checking",session:null}},{auth:{...authState(),phase:"signed_out",session:null}});
 for(const change of [{expiresAt:new Date(NOW).toISOString()},{authenticatedAt:new Date(NOW+1).toISOString()},{accountId:"invalid\n"}])invalid.push({auth:{...authState(),session:{...authState().session,...change}}});
 invalid.push({host:{...hostState(),connection:null}},{host:{...hostState(),phase:"destroyed"}},
 {host:{...hostState(),connection:{...connection,studentId:"foreign"}}},{host:{...hostState(),memberships:[{...member,role:"teacher",studentId:null}]}},
 {host:{...hostState(),memberships:[{...member,studentId:"foreign"}]}},{host:{...hostState(),memberships:[member,member]}},
 {auth:{...authState(),session:{...authState().session,memberships:[]}}});
 for(const states of invalid){const f=fixture({},states);await done(f);assert.equal(f.calls.opens,0);assert.equal(f.calls.cleanup,0);assert.equal(f.controller.getSnapshot().phase,"unavailable");f.controller.destroy();}
});
test("stable host updates never trigger another scan; explicit retries do",async()=>{
 const f=fixture();await done(f);for(let i=0;i<5;i++)f.study.set({...f.study.state,study:{phase:"idle",revision:i}});await turn();assert.equal(f.calls.cleanup,1);
 await f.controller.run();assert.equal(f.calls.cleanup,2);f.controller.destroy();assert.equal(f.auth.listeners.size,0);assert.equal(f.study.listeners.size,0);
});
test("single-flight is installed before cleaning notification and repeated run returns same promise",async()=>{
 const gate=deferred();const f=fixture({digestOwner:()=>gate.promise});
 const first=f.controller.run(),second=f.controller.run();assert.equal(first,second);let reentered;
 f.controller.subscribe(()=>{if(f.controller.getSnapshot().phase==="cleaning")reentered=f.controller.run();});
 gate.resolve("a".repeat(64));await first;const next=f.controller.run();assert.equal(reentered,next);await next;assert.equal(f.calls.opens,2);f.controller.destroy();
});
test("logout during digest cannot open a late database or publish ready",async()=>{
 const gate=deferred(),f=fixture({digestOwner:()=>gate.promise}),pending=f.controller.run();await turn();
 f.auth.set({...authState(),phase:"signed_out",session:null});gate.resolve("a".repeat(64));await pending;
 assert.equal(f.calls.opens,0);assert.equal(f.controller.getSnapshot().phase,"unavailable");f.controller.destroy();
});
test("selection, device and same-account new-login changes close old late handles",async()=>{
 for(const kind of ["selection","device","login"]){
  const gate=deferred();let opens=0;const closed=[];const f=fixture({openPhotos:async()=>{opens++;if(opens===1)return gate.promise;return{close(){closed.push("new");}};}});
  const pending=f.controller.run();await turn();
  if(kind==="selection")f.study.set({...hostState(),selectedMembershipId:"other",memberships:[]});
  if(kind==="device")f.study.set({...hostState(),connection:{...connection,deviceId:"other-device"}});
  if(kind==="login")f.auth.set({...authState(),session:{...authState().session,authenticatedAt:new Date(NOW-1).toISOString()}});
  gate.resolve({close(){closed.push("old");}});await pending;await turn();assert.ok(closed.includes("old"));
  assert.notEqual(f.controller.getSnapshot().phase,"cleaning");f.controller.destroy();
 }
});
test("direct authority reads fence expiry and owner changes without host events",async()=>{
 for(const kind of ["expiry","account","membership","device"]){
  const gate=deferred(),f=fixture({createStore:ports=>({cleanup:async()=>{f.ports=ports;await gate.promise;return[{evidenceId:"old",status:"deleted",reason:null}];}})});
  const pending=f.controller.run();await turn();assert.notEqual(f.ports.currentOwner(),null);
  if(kind==="expiry")f.setNow(NOW+100000);
  if(kind==="account")f.auth.state={...authState(),session:{...authState().session,accountId:"new-account"}};
  if(kind==="membership")f.study.state={...hostState(),memberships:[]};
  if(kind==="device")f.study.state={...hostState(),connection:null};
  assert.equal(f.ports.currentOwner(),null);gate.resolve();await pending;
  assert.equal(f.controller.getSnapshot().deleted,0);assert.notEqual(f.controller.getSnapshot().phase,"ready");f.controller.destroy();
 }
});
test("logout aborts existing cleanup and old completion cannot change the next student snapshot",async()=>{
 const gate=deferred();let signal,ports;const f=fixture({createStore:input=>{ports=input;return{cleanup:async passed=>{signal=passed;await gate.promise;return[{evidenceId:"old",status:"deleted",reason:null}];}};}});
 const pending=f.controller.run();await turn();f.auth.set({...authState(),phase:"checking",session:null});assert.equal(signal.aborted,true);assert.equal(ports.currentOwner(),null);assert.equal(f.calls.closes,1);
 gate.resolve();await pending;assert.equal(f.controller.getSnapshot().deleted,0);assert.equal(f.controller.getSnapshot().phase,"unavailable");assert.equal(f.calls.closes,1);f.controller.destroy();
});
test("cleanup permission failure is visible and retry never requests new permission itself",async()=>{
 const result=[{evidenceId:"one",status:"failed",reason:"permission_required"},{evidenceId:"two",status:"deleted",reason:null},
 {evidenceId:"three",status:"missing",reason:"missing"},{evidenceId:"four",status:"skipped",reason:"busy"}];
 const f=fixture({createStore:()=>({cleanup:async()=>structuredClone(result)})});const state=await done(f);
 assert.deepEqual(state,{phase:"error",issue:"permission_required",deleted:1,missing:1,failed:1,skipped:1});
 assert.equal(JSON.stringify(state).includes("evidenceId"),false);f.controller.destroy();
});
test("unsupported adapter and arbitrary native error details expose finite sanitized issues",async()=>{
 for(const [error,expected] of [[{code:"unsupported"},"unsupported"],[new Error("/private/student/name.jpg"),"cleanup_failed"],[{code:"private-token"},"cleanup_failed"]]){
  const f=fixture({openPhotos:async()=>{throw error;}});const state=await done(f);assert.equal(state.phase,"error");assert.equal(state.issue,expected);assert.equal(JSON.stringify(state).includes("private"),false);f.controller.destroy();
 }
});
test("partial lock/store factory failures close only their acquired index and settle without leaked rejection",async()=>{
 for(const which of ["createLocks","createStore"]){const f=fixture({[which]:()=>{throw new Error("private-path");}});const state=await done(f);assert.equal(state.issue,"cleanup_failed");assert.equal(f.calls.closes,1);f.controller.destroy();assert.equal(f.calls.closes,1);}
});
test("invalid digest and incomplete cleanup runtime never falsely report ready",async()=>{
 for(const overrides of [{digestOwner:async()=>"x"},{digestOwner:async()=>"a".repeat(64)+"\n"},{createStore:()=>({})},{createStore:()=>({cleanup:async()=>undefined})},
 {createStore:()=>({cleanup:async()=>[{evidenceId:"same",status:"deleted"},{evidenceId:"same",status:"deleted"}]})}]){
  const f=fixture(overrides);assert.equal((await done(f)).phase,"error");assert.equal(f.controller.getSnapshot().issue,"cleanup_failed");f.controller.destroy();
 }
});
test("destroy while opening closes late handle, aborts work and prevents reentrant restart",async()=>{
 const gate=deferred(),f=fixture({openPhotos:()=>gate.promise}),pending=f.controller.run();await turn();let runs=0;
 f.controller.subscribe(()=>{if(f.controller.getSnapshot().phase==="destroyed"){runs++;void f.controller.run();}});
 f.controller.destroy();gate.resolve(f.index);await pending;assert.equal(f.calls.closes,1);assert.equal(f.calls.cleanup,0);assert.equal(runs,1);assert.equal(f.controller.getSnapshot().phase,"destroyed");
 assert.equal(f.auth.listeners.size,0);assert.equal(f.study.listeners.size,0);
});
test("resume events trigger cleanup with no capture setup; destruction removes all listeners",async()=>{
 const previousDocument=globalThis.document,previousWindow=globalThis.window;const documentListeners=new Map(),windowListeners=new Map();
 const doc={visibilityState:"visible",addEventListener:(key,fn)=>documentListeners.set(key,fn),removeEventListener:(key,fn)=>{if(documentListeners.get(key)===fn)documentListeners.delete(key);}};
 const win={addEventListener:(key,fn)=>windowListeners.set(key,fn),removeEventListener:(key,fn)=>{if(windowListeners.get(key)===fn)windowListeners.delete(key);}};
 globalThis.document=doc;globalThis.window=win;
 try {
  const f = fixture();
  await turn();
  windowListeners.get("pageshow")();
  await turn();
  assert.equal(f.calls.cleanup, 1, "initial pageshow must not repeat the login scan");
  doc.visibilityState = "hidden";
  documentListeners.get("visibilitychange")();
  await turn();
  assert.equal(f.calls.cleanup, 1);
  windowListeners.get("pagehide")();
  doc.visibilityState = "visible";
  documentListeners.get("visibilitychange")();
  await turn();
  windowListeners.get("pageshow")();
  await turn();
  assert.equal(f.calls.cleanup, 2, "paired events still coalesce after the first scan finished");
  f.study.set({...hostState(),connection:null});
  f.study.set(hostState());
  await turn();
  assert.equal(f.calls.cleanup, 2, "a device reconnect alone is not a new login");
  windowListeners.get("pagehide")();
  f.study.set({...hostState(),connection:null});
  windowListeners.get("pageshow")();
  f.study.set(hostState());
  await turn();
  assert.equal(f.calls.cleanup, 3, "a pending return runs after device confirmation");
  f.controller.destroy();
  assert.equal(documentListeners.size, 0);
  assert.equal(windowListeners.size, 0);
 }finally{if(previousDocument===undefined)delete globalThis.document;else globalThis.document=previousDocument;if(previousWindow===undefined)delete globalThis.window;else globalThis.window=previousWindow;}
});
test("offline returns use only the live folder path, even if a stale device snapshot remains", async () => {
 const original = Object.getOwnPropertyDescriptor(globalThis, "navigator");
 const network = {onLine:true};
 Object.defineProperty(globalThis, "navigator", {configurable:true, value:network});
 let offlineCalls = 0;
 const f = fixture({}, {cleanupOffline:async () => { offlineCalls++; }});
 try {
  await turn();
  network.onLine = false;
  await f.controller.run();
  assert.equal(offlineCalls, 1);
  assert.equal(f.calls.opens, 1);
 } finally {
  f.controller.destroy();
  if (original) Object.defineProperty(globalThis, "navigator", original); else delete globalThis.navigator;
 }
});
test("partial constructor subscription failure releases the first subscription",()=>{
 const auth=source(authState());assert.throws(()=>new PhotoRetentionController({auth,study:{getSnapshot:()=>hostState(),subscribe(){throw Error("private");}}}),/cleanup_failed/);
 assert.equal(auth.listeners.size,0);
});

test("throwing private error accessors cannot escape automatic cleanup as an unhandled rejection",async()=>{
 const error={get code(){throw new Error("private-canary");}};const f=fixture({openPhotos:async()=>{throw error;}});
 const state=await done(f);assert.equal(state.phase,"error");assert.equal(state.issue,"cleanup_failed");assert.equal(JSON.stringify(state).includes("private"),false);f.controller.destroy();
});
