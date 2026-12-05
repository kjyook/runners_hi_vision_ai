import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { PhotoRetentionController } from "./retention-controller.ts";
import { createLocalPhotoStore } from "../../lib/capture/photo-store.ts";
const { File, DOMException, Buffer, crypto, structuredClone, TextEncoder } = globalThis;
const base=Date.parse("2026-11-04T03:00:00.000Z"),day=86400000;
const owner={facilityId:"facility",studentId:"student",deviceId:"device"};
const member={membershipId:"membership",facilityId:"facility",facilityName:"가상 학습관",role:"student",studentId:"student"};
const png=Uint8Array.from(Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQAAAABJRU5ErkJggg==","base64"));
function source(state){const listeners=new Set();return{getSnapshot:()=>state,subscribe(fn){listeners.add(fn);return()=>listeners.delete(fn);},set(next){state=next;for(const fn of listeners)fn();},listeners};}
async function until(predicate){for(let i=0;i<1000;i++){if(predicate())return;await setImmediate();}assert.fail("pipeline did not settle");}
async function fixture(){
 let now=base,permission="granted",requestPermissions=0,closed=0,cleanupCalls=0;
 const rows=new Map(),files=new Map(),locks=new Set(),opened=[],ports=[],observedOwners=[];
 const directory={kind:"directory",queryPermission:async()=>permission,requestPermission:async()=>{requestPermissions++;return permission;},
  async getFileHandle(name,options){if(!files.has(name)){if(!options?.create)throw new DOMException("missing","NotFoundError");files.set(name,new Uint8Array());}
   return{kind:"file",getFile:async()=>new File([files.get(name)],name,{type:"image/png"}),createWritable:async()=>{let bytes;return{write:async value=>{bytes=new Uint8Array(value);},close:async()=>files.set(name,bytes),abort:async()=>{}};}};},
  removeEntry:async name=>{files.delete(name);}};
 const index={get:async id=>structuredClone(rows.get(id)??null),list:async()=>structuredClone([...rows.values()]),
  put:async(row,expected)=>{if((rows.get(row.ref.evidenceId)?.revision??null)!==expected)return false;rows.set(row.ref.evidenceId,structuredClone(row));return true;},
  rememberFolder:async()=>{},getFolder:async id=>id==="folder"?{folderId:id,owner,handle:directory}:null,close(){closed++;}};
 const lockPort={tryAcquire:async key=>{if(locks.has(key))return null;locks.add(key);return{release(){locks.delete(key);}};}};
 const store=createLocalPhotoStore({index,locks:lockPort,clock:{now:()=>now},currentOwner:()=>owner,authorizeRequest:async()=>false,freeBytes:async()=>null});
 const hash=Buffer.from(await crypto.subtle.digest("SHA-256",png)).toString("hex");
 async function save(id){const capture={schemaVersion:1,...owner,sessionId:"session",captureId:`capture-${id}`,captureSequence:1,capturedAt:new Date(now).toISOString(),captureStreamId:"stream",capturePurpose:"study_analysis",samplingPolicyVersion:"sampling-v1",analysisScheduleVersion:"analysis-v1",analysisSlotId:`slot-${id}`,analysisEligibility:"eligible",clockSyncId:null,clockUncertaintyMs:null,targetScope:"assigned_study_place",imageRef:{evidenceId:`evidence-${id}`,contentHash:hash}};
  const result=await store.save({capture,evidenceId:`evidence-${id}`,captureTimeTrust:"unverified",bytes:png,mimeType:"image/png",folderId:"folder",policy:{version:"retention-v1",retentionDays:7,maxLocalImageBytes:100000,minFreeBytes:0,maxTransferGraceMs:2000}});assert.equal(result.status,"stored");return result.ref;}
 const expired=await save("old");now=base+day;const fresh=await save("new");now=base+7*day;
 const auth=source({phase:"signed_in",session:{schemaVersion:1,accountId:"account",loginId:"synthetic",authenticatedAt:new Date(now).toISOString(),expiresAt:new Date(now+day).toISOString(),memberships:[member]},issue:null,retryAfterSeconds:null});
 const connection={schemaVersion:1,...owner,registrationRevision:1,connectionRevision:1,connectedAt:new Date(base).toISOString(),checkedAt:new Date(base).toISOString(),expiresAt:new Date(base+1000).toISOString(),disconnectedAt:new Date(base+1000).toISOString(),status:"disconnected"};
 const study=source({phase:"disconnected",memberships:[member],selectedMembershipId:"membership",issue:null,connection,study:{phase:"idle"}});
 const runtime={now:()=>now,digestOwner:async value=>Buffer.from(await crypto.subtle.digest("SHA-256",new TextEncoder().encode(JSON.stringify([value.accountId,value.facilityId,value.studentId,value.deviceId])))).toString("hex"),
  openPhotos:async name=>{opened.push(name);return index;},createLocks:()=>lockPort,
  createStore:value=>{ports.push(value);observedOwners.push(value.currentOwner());const actual=createLocalPhotoStore(value);return{...actual,cleanup:async signal=>{cleanupCalls++;return actual.cleanup(signal);}};}};
 return{auth,study,runtime,index,rows,files,locks,opened,ports,observedOwners,expired,fresh,save,setNow:value=>{now=value;},setPermission:value=>{permission=value;},get requestPermissions(){return requestPermissions;},get closed(){return closed;},get cleanupCalls(){return cleanupCalls;}};
}

test("startup controller uses actual photo store before capture prepare and preserves original expiry",async()=>{
 const f=await fixture();const controller=new PhotoRetentionController({auth:f.auth,study:f.study,runtime:f.runtime});
 try{
  await until(()=>controller.getSnapshot().phase==="ready");
  assert.equal(f.cleanupCalls,1);assert.equal(controller.getSnapshot().deleted,1);assert.equal(f.files.size,1);
  assert.equal(f.rows.get("evidence-old").ref.localState,"deleted");assert.equal(f.rows.get("evidence-old").ref.localExpiresAt,f.expired.localExpiresAt);
  assert.equal(f.rows.get("evidence-new").ref.localState,"stored");assert.equal(f.rows.get("evidence-new").ref.localExpiresAt,f.fresh.localExpiresAt);
  assert.deepEqual(f.observedOwners[0],owner);assert.equal(f.ports[0].currentOwner(),null);assert.deepEqual(Object.keys(f.observedOwners[0]).sort(),["deviceId","facilityId","studentId"]);
  assert.equal(await f.ports[0].authorizeRequest({}),false);assert.equal(await f.ports[0].freeBytes({}),null);
  assert.match(f.opened[0],/^rhv-photos-v1-[a-f0-9]{64}$/);assert.equal(f.requestPermissions,0);assert.equal(f.locks.size,0);
  f.auth.set({phase:"signed_out",session:null,issue:null,retryAfterSeconds:null});assert.equal(f.ports[0].currentOwner(),null);assert.equal(f.closed,1);
 }finally{controller.destroy();}
});

test("denied permission and modified original stay visible failures with no automatic permission prompt",async()=>{
 const f=await fixture();f.setPermission("denied");const controller=new PhotoRetentionController({auth:f.auth,study:f.study,runtime:f.runtime});
 try{
  await until(()=>controller.getSnapshot().issue==="permission_required");assert.equal(f.files.size,2);assert.equal(f.requestPermissions,0);
  f.setPermission("granted");const row=f.rows.get("evidence-old");f.files.set(row.fileName,new Uint8Array([1,2,3]));
  await controller.run();assert.equal(f.files.size,2);assert.equal(controller.getSnapshot().issue,"cleanup_failed");
  assert.equal(f.rows.get("evidence-old").lastFailure,"file_conflict");assert.equal(f.rows.get("evidence-old").ref.localExpiresAt,f.expired.localExpiresAt);assert.equal(f.locks.size,0);assert.equal(f.requestPermissions,0);
 }finally{controller.destroy();}
});

test("same-day and multi-day returns drain every due indexed photo and preserve newer files", async () => {
 const originalDocument = globalThis.document;
 const doc = Object.assign(new globalThis.EventTarget(), {visibilityState:"visible"});
 globalThis.document = doc;
 let controller;
 try {
  const f = await fixture();
  const auth = f.auth.getSnapshot();
  f.auth.set({...auth,session:{...auth.session,authenticatedAt:new Date(base).toISOString(),expiresAt:new Date(base+30*day).toISOString()}});
  const boundary = base + 7 * day;
  f.setNow(boundary - 60000);
  controller = new PhotoRetentionController({auth:f.auth, study:f.study, runtime:f.runtime});
  await until(() => controller.getSnapshot().phase === "ready");
  assert.equal(f.files.size, 2);
  async function returnAt(time) {
   doc.visibilityState = "hidden";
   doc.dispatchEvent(new globalThis.Event("visibilitychange"));
   f.setNow(time);
   doc.visibilityState = "visible";
   doc.dispatchEvent(new globalThis.Event("visibilitychange"));
   await until(() => controller.getSnapshot().phase === "ready");
  }
  await returnAt(boundary);
  assert.equal(f.rows.get("evidence-old").ref.localState, "deleted");
  assert.equal(f.rows.get("evidence-new").ref.localState, "stored");
  await f.save("after-return");
  f.setNow(base + 14 * day);
  await f.save("still-fresh");
  assert.equal(f.files.size, 3, "a save may check capacity but must not purge expired files");
  await returnAt(base + 15 * day);
  assert.equal(controller.getSnapshot().deleted, 2);
  assert.equal(f.rows.get("evidence-new").ref.localState, "deleted");
  assert.equal(f.rows.get("evidence-after-return").ref.localState, "deleted");
  assert.equal(f.rows.get("evidence-still-fresh").ref.localState, "stored");
  assert.equal(f.files.size, 1);
  assert.equal(f.cleanupCalls, 3);
 } finally {
  controller?.destroy();
  if (originalDocument === undefined) delete globalThis.document; else globalThis.document = originalDocument;
 }
});
