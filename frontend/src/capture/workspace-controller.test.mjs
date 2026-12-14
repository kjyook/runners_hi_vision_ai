import test from "node:test";
import assert from "node:assert/strict";
import { CaptureWorkspaceController } from "./workspace-controller.ts";
import { behaviorV15Model } from "./behavior-v15-policy.ts";
import { createLocalPhotoStore } from "../../lib/capture/photo-store.ts";
import { createCaptureTimeSource } from "../../lib/capture/capture-time.ts";
import { StudyCaptureProducer } from "../../lib/capture/scheduler.ts";
import { StudentStudyController } from "../../lib/study/controller.ts";
import { endStudySession } from "../student-ui/study-end.ts";
import { DeliveryDispatcher } from "./delivery-dispatcher.ts";
import { openDeliveryStore } from "./delivery-store.ts";
import { openStudyDetailStore } from "./study-detail-store.ts";
import { createDeliveryIdbFixture, deliveryIdbKeyRanges } from "./test-support/delivery-idb-fixture.mjs";
import { studyReady, studyHash, studyModel } from "./test-support/study-interval-fixture.mjs";
const { structuredClone, setImmediate, setTimeout, clearTimeout, Blob, AbortController, File, DOMException, Buffer, crypto } = globalThis;
const now=Date.parse("2026-11-04T03:00:00.000Z");
const owner={accountId:"account",facilityId:"facility",studentId:"student",deviceId:"device"};
const member={membershipId:"membership",facilityId:"facility",facilityName:"학습관",role:"student",studentId:"student"};
const binding={facilityId:"facility",studentId:"student",deviceId:"device",clientInstanceId:"tab",sessionId:"session",sessionRevision:1};
const connection={schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device",registrationRevision:1,connectionRevision:1,connectedAt:new Date(now).toISOString(),expiresAt:new Date(now+300000).toISOString(),disconnectedAt:null,checkedAt:new Date(now).toISOString(),status:"connected"};
const settings={schemaVersion:1,policyVersion:"settings-v1",facilityId:"facility",studentId:"student",deviceId:"device",capture:{version:"sampling-v1",analysisScheduleVersion:"analysis-v1",cadenceMs:20000,maxLatenessMs:500,frameTimeoutMs:5000,processingTimeoutMs:10000,mimeType:"image/jpeg",targetScope:"assigned_study_place"},storage:{version:"retention-v1",retentionDays:7,maxLocalImageBytes:100000,minFreeBytes:0,maxTransferGraceMs:5000},camera:{width:640,height:480,jpegQuality:.8},clock:{maxWallJumpMs:10,frameTimingBudgetMs:10,maxUncertaintyMs:10000},delivery:{maxRecords:100,maxPayloadBytes:100000,maxAttempts:10,retryDelayMs:5000,entryTtlMs:86400000,ackRetentionMs:3600000,leaseMs:30000,pollMs:1000},maintenanceIntervalMs:3600000};
const ready={status:"ready",settings,observedAt:new Date(now).toISOString()};
const deferred=()=>{let resolve;const promise=new Promise(r=>{resolve=r;});return{promise,resolve};};
function source(state){const listeners=new Set();return{state,getSnapshot(){return this.state;},subscribe(fn){listeners.add(fn);return()=>listeners.delete(fn);},set(next){this.state=next;for(const fn of listeners)fn();},listeners};}
function observable(initial){const s=source(initial);return{getSnapshot:()=>s.state,subscribe:fn=>s.subscribe(fn),set:v=>s.set(v)};}
function fixture(overrides={}, options={}){
 const auth=source({phase:"signed_in",session:{schemaVersion:1,accountId:"account",loginId:"student",authenticatedAt:new Date(now).toISOString(),expiresAt:new Date(now+86400000).toISOString(),memberships:[member]},issue:null,retryAfterSeconds:null});
 const host=source({phase:"connected",memberships:[member],selectedMembershipId:"membership",connection,issue:null,study:{phase:"ready"}});
 const renewals=new Set();
 host.subscribeBeforeLeaseRenewal=listener=>{renewals.add(listener);return()=>renewals.delete(listener);};
 const renew=async next=>{await Promise.all([...renewals].map(listener=>listener(new AbortController().signal)));host.set({...host.state,connection:next});};
 let currentBinding=binding;host.captureBinding=()=>host.state.phase==="connected"?currentBinding:null;
 const calls={settings:0,photos:0,delivery:0,choose:0,camera:0,closedPhotos:0,closedDelivery:0,maintenanceStop:0,flush:[],enqueues:[],remember:[],storePorts:null,producerPorts:null,protocolOptions:null,dbNames:[],transportCancelled:0,cameraStops:0,protocolDestroyed:0,producerStops:0,dispatcherStops:0};
 let id=0,mono=100,permission="granted";const timers=new Map();
 const folder={kind:"directory",queryPermission:async()=>permission,requestPermission:async()=>{permission="granted";return permission;},getFileHandle:async()=>{throw Error();},removeEntry:async()=>{}};
 const photoIndex={get:async()=>null,put:async()=>true,list:async()=>[],rememberFolder:async f=>{calls.remember.push(f);},getFolder:async()=>null,close(){calls.closedPhotos++;}};
 const queuedEntries=new Map();
 const delivery={enqueue:async(kind,own,body)=>{calls.enqueues.push({kind,owner:own,body});const identity=kind==="capture"?body.captureId:kind==="analysis"?body.submission.observationId:body.planId+"-"+body.kind;const key=`${kind}:${identity}`;const entry={key,kind,owner:structuredClone(own),body:structuredClone(body),revision:1,createdAt:now,updatedAt:now,expiresAt:now+86400000,payloadBytes:Buffer.byteLength(JSON.stringify(body)),attempts:0,nextAttemptAt:now,state:"queued",leaseToken:null,leaseUntil:null,lastError:null,acknowledgedAt:null,receipt:null};queuedEntries.set(key,entry);return{status:"enqueued",entry};},claim:async()=>null,settle:async()=>false,list:async()=>[...queuedEntries.values()],pruneAcknowledged:async()=>0,close(){calls.closedDelivery++;}};
 let cameraState={status:"idle",failure:null};const cameraObs=observable(cameraState);
 const camera={getState:()=>cameraState,subscribe:cameraObs.subscribe,async start(){calls.camera++;cameraState={status:"ready",failure:null};cameraObs.set(cameraState);},stop(){calls.cameraStops++;cameraState={status:"idle",failure:null};cameraObs.set(cameraState);},capture:async()=>{throw Error();}};
 const producer=observable({phase:"idle",streamId:null,issue:null,inFlight:false});
 producer.start=async run=>{if(!calls.producerPorts.currentBinding())return false;producer.run=run;producer.set({phase:"running",streamId:run.captureStreamId,issue:null,inFlight:false});return true;};
 producer.stop=reason=>{calls.producerStops++;producer.set({phase:"stopped",streamId:producer.getSnapshot().streamId,issue:reason??null,inFlight:false});};
 producer.whenPlanSettled=async()=>{};
 const protocol=observable({phase:"idle",binding:null,pendingStage:null,issue:null});let activeStream=null,streamId="stream";
 protocol.prepare=async()=>{const authority=calls.protocolOptions.currentAuthority();if(!authority)return false;activeStream={...authority.binding,schemaVersion:1,captureStreamId:streamId,bindingRevision:"binding-v1",issuedAt:new Date(now).toISOString(),validUntil:new Date(now+300000).toISOString()};protocol.set({phase:"ready",binding:activeStream,pendingStage:null,issue:null});return true;};
 protocol.retry=protocol.prepare;protocol.activeBinding=()=>activeStream;
 protocol.refresh=()=>{if(!calls.protocolOptions.currentAuthority()){activeStream=null;protocol.set({phase:"idle",binding:null,pendingStage:null,issue:null});}};
 protocol.destroy=()=>{calls.protocolDestroyed++;activeStream=null;};
 const dispatch=observable({phase:"idle",issue:null,queued:0,acknowledged:0,failed:0,expired:0});let dispatcherOptions;
 dispatch.flush=async()=>{calls.flush.push(dispatcherOptions.currentGrant());};dispatch.refresh=()=>{};dispatch.stop=()=>{calls.dispatcherStops++;};
 const behavior=observable({phase:"idle",model:null,issue:"model_unconfigured"});
 behavior.prepare=async()=>false;behavior.analyze=async()=>{throw Error("model_unconfigured");};behavior.stop=()=>{};behavior.destroy=()=>{};
 const runtime={
  settings:{read:async()=>{calls.settings++;return structuredClone(ready);},cancelPending(){}},
  timer:{now:()=>now,set:(cb,delay)=>{const token=++id;timers.set(token,{cb,delay});return token;},clear:token=>timers.delete(token)},
  monotonicNow:()=>mono,nextId:()=>`id_${++id}`,digestOwner:async o=>{assert.deepEqual(o,owner);return "a".repeat(64);},
  openPhotos:async name=>{calls.photos++;calls.dbNames.push(name);return photoIndex;},openDelivery:async name=>{calls.delivery++;calls.dbNames.push(name);return delivery;},
  openPlans:async name=>{calls.dbNames.push(name);return{start:async()=>{},stop:async()=>{},close(){}};},
  createTransport:()=>({issue:async()=>{},probe:async()=>{},commit:async()=>{},capture:async()=>{},analysis:async()=>{},cancelPending(){calls.transportCancelled++;}}),
  createTime:createCaptureTimeSource,createProtocol:opts=>{calls.protocolOptions=opts;return protocol;},createCamera:()=>camera,
  createStore:ports=>{calls.storePorts=ports;return{save:async()=>{},cleanup:async()=>[],read:async()=>{}};},createLocks:()=>({tryAcquire:async()=>null}),
  createProducer:ports=>{calls.producerPorts=ports;return producer;},createBehaviorModel:()=>behavior,createDispatcher:opts=>{dispatcherOptions=opts;calls.dispatcherOptions=opts;return dispatch;},
  maintenance:()=>({run:async()=>{},stop(){calls.maintenanceStop++;}}),chooseFolder:async()=>{calls.choose++;return folder;},...overrides,
 };
 const controller=new CaptureWorkspaceController({auth,study:host,video:{},runtime,available:true,...options});
 return{controller,auth,host,calls,runtime,photoIndex,delivery,folder,camera,producer,protocol,dispatch,behavior,timers,setBinding(v){currentBinding=v;host.set({...host.state});},setPermission(v){permission=v;},setStreamId(value){streamId=value;},renew,advance(ms){mono+=ms;for(const [id,t] of [...timers]){timers.delete(id);t.cb();}}};
}
const turn=()=>new Promise(resolve=>setImmediate(resolve));
function intervalRuntime(idb, hooks = {}) {
 return {
  openStudyDetails:name=>openStudyDetailStore({name,clock:{now:()=>now},factory:idb.factory,ranges:deliveryIdbKeyRanges}),
  inspectStudyStorage:async()=>({persistence:"denied",estimate:"available",usageBytes:5,quotaBytes:10}),
  openPlans:async()=>({start:async()=>{},stop:async()=>{},pending:async()=>[],markQueued:async()=>{},close(){}}),
  createTransport:()=>({plan:async()=>{},issue:async()=>{},probe:async()=>{},commit:async()=>{},capture:async()=>{throw Error("raw_capture_forbidden");},analysis:async()=>{throw Error("raw_analysis_forbidden");},cancelPending(){}}),
  createEvidenceTransport:()=>{throw Error("legacy_evidence_poll_forbidden");},
  createPlanPolicyTransport:()=>({prepare:async q=>({status:"ready",requestId:q.requestId,usable:true,observedAt:new Date(now).toISOString(),
   policy:{...binding,schemaVersion:1,policyReceiptId:"policy-receipt",captureStreamId:q.captureStreamId,bindingRevision:"binding-v1",settingsVersion:"settings-v1",capture:settings.capture,policyHash:"a".repeat(64),issuedAt:new Date(now).toISOString(),validUntil:new Date(now+300000).toISOString()}}),cancelPending(){}}),
  createIntervalTransport:()=>({prepare:async request=>{
   if(hooks.prepare)return hooks.prepare(request);
   const ready=await studyReady();ready.policy.model=request.model;ready.policy.modelCompatibility=request.model?"compatible":"unverified";
   ready.policy.period={...ready.policy.period,serviceDate:"2026-11-04",start:new Date(now).toISOString(),end:new Date(now+46800000).toISOString()};
   ready.policyHash=await studyHash(ready.policy);return ready;
  },sync:async()=>{throw Error("unexpected_sync");},cancelPending(){}}),
  createBehaviorModel:()=>({getSnapshot:()=>({phase:"ready",model:studyModel,issue:null}),subscribe:()=>()=>{},prepare:async()=>true,
   analyze:async captureId=>({status:"success",captureId,model:studyModel,factors:{person_visible:"yes",phone_interaction:"no",head_down:"yes",reading_or_writing:"yes",desk_resting:"no"}}),stop(){},destroy(){}}),
 };
}
test("interval workspace stores detail/A locally, uses separate control DB, and never enqueues raw HTTP or legacy evidence polls",async()=>{
 const idb=createDeliveryIdbFixture(),f=fixture(intervalRuntime(idb),{intervalSync:true,deliverEvidence:true});
 try{
  assert.equal(await f.controller.prepare(),true);assert.ok(f.calls.dbNames.some(name=>name.startsWith("rhv-interval-control-v1-")));
  await f.calls.producerPorts.consume(await producedFixture({status:"failed",reason:"storage_full",ref:null}),new AbortController().signal);
  assert.deepEqual(f.calls.enqueues,[]);assert.equal(idb.rows.get("details").size,1);
  const detail=[...idb.rows.get("details").values()][0];assert.equal(detail.analysis.submission.inferenceStatus,"success");
  assert.equal(f.controller.getSnapshot().interval.detailSaved,1);assert.equal(f.controller.getSnapshot().interval.analysisSaved,1);
  assert.equal(f.controller.getSnapshot().interval.storage.persistence,"denied");
 }finally{f.controller.destroy();await turn();}
});
test("interval prepare failure remains blocked with no per-photo/raw fallback",async()=>{
 const idb=createDeliveryIdbFixture(),f=fixture(intervalRuntime(idb,{prepare:async()=>({status:"rejected",reason:"policy_unavailable"})}),{intervalSync:true});
 try{
  assert.equal(await f.controller.prepare(),false);assert.equal(f.controller.getSnapshot().interval.phase,"blocked");
  assert.equal(f.controller.getSnapshot().canCapture,false);assert.deepEqual(f.calls.enqueues,[]);
 }finally{f.controller.destroy();await turn();}
});
async function producedFixture(local={status:"stored",ref:null}){
 const image=new Blob(["synthetic-frame"],{type:"image/jpeg"});const hash=Buffer.from(await crypto.subtle.digest("SHA-256",await image.arrayBuffer())).toString("hex");
 const capture={schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",captureId:"capture",captureSequence:1,capturedAt:new Date(now).toISOString(),captureStreamId:"stream",capturePurpose:"study_analysis",samplingPolicyVersion:settings.capture.version,analysisScheduleVersion:settings.capture.analysisScheduleVersion,analysisSlotId:"slot_0",analysisEligibility:"eligible",clockSyncId:null,clockUncertaintyMs:null,targetScope:"assigned_study_place",imageRef:{evidenceId:"evidence",contentHash:hash}};
 if(local.status==="stored"&&local.ref===null)local={...local,ref:{schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device",captureId:capture.captureId,evidenceId:"evidence",contentHash:hash,capturedAt:capture.capturedAt,captureTimeTrust:"unverified",retentionAnchor:{startedAt:capture.capturedAt,basis:"device_storage",reason:"unverified_capture_time"},mimeType:image.type,byteSize:image.size,localState:"stored",localExpiresAt:new Date(now+7*86400000).toISOString(),lastConfirmedAt:capture.capturedAt,retentionPolicyVersion:settings.storage.version}};
 return{capture,run:{binding,captureStreamId:"stream",slotIdPrefix:"slot",policy:settings.capture,folderId:"folder",storagePolicy:settings.storage},local,image,scheduledAt:new Date(now).toISOString()};
}
test("constructor is inert; actual-shaped settings prepare owner stores, never camera or chooser",async()=>{
 const f=fixture();assert.equal(f.calls.settings,0);assert.equal(f.calls.photos,0);assert.equal(f.calls.choose,0);assert.equal(f.calls.camera,0);
 assert.equal(await f.controller.prepare(),true);assert.equal(f.calls.settings,1);assert.equal(f.calls.photos,1);assert.equal(f.calls.delivery,1);
 assert.equal(f.calls.choose,0);assert.equal(f.calls.camera,0);assert.equal(f.controller.getSnapshot().canCapture,false);
 assert.deepEqual(f.calls.dbNames,[`rhv-photos-v1-${"a".repeat(64)}`,`rhv-delivery-v1-${"a".repeat(64)}`,`rhv-capture-plans-v1-${"a".repeat(64)}`]);
 assert.equal(await f.calls.storePorts.freeBytes({}),null);assert.equal(await f.calls.storePorts.authorizeRequest({}),false);
 f.controller.destroy();assert.equal(f.calls.closedPhotos,1);assert.equal(f.calls.closedDelivery,1);assert.equal(f.timers.size,0);assert.equal(f.auth.listeners.size,0);assert.equal(f.host.listeners.size,0);
});
test("camera preparation waits until an owned study session START is acknowledged", async () => {
 const f = fixture();
 try {
  f.setBinding(null);
  await f.controller.prepare();
  assert.equal(f.controller.getSnapshot().phase, "ready");
  assert.equal(f.controller.getSnapshot().canPrepareCamera, false);
  assert.equal(await f.controller.prepareCamera(), false);
  assert.equal(f.calls.camera, 0);

  f.setBinding(binding);
  assert.equal(f.controller.getSnapshot().canPrepareCamera, true);
  assert.equal(await f.controller.prepareCamera(), true);
  assert.equal(f.controller.getSnapshot().camera, "ready");
  assert.equal(f.calls.camera, 1);
  f.controller.stop();
  assert.equal(f.controller.getSnapshot().camera, "idle");
 } finally { f.controller.destroy(); }
});
test("explicit folder/camera plus matching active protocol required to start; stop releases camera",async()=>{
 const f=fixture();await f.controller.prepare();assert.equal(await f.controller.start(),false);
 assert.equal(await f.controller.chooseFolder(),true);assert.equal(f.calls.remember.length,1);assert.equal(await f.controller.start(),false);
 assert.equal(await f.controller.prepareCamera(),true);assert.equal(f.controller.getSnapshot().canCapture,true);
 assert.equal(await f.controller.start(),true);assert.equal(f.producer.run.captureStreamId,"stream");assert.deepEqual(f.producer.run.binding,binding);
 f.controller.stop();assert.equal(f.controller.getSnapshot().camera,"idle");assert.equal(f.controller.getSnapshot().canCapture,false);f.controller.destroy();
});
function renewedConnection(revision = 2) {
 return { ...connection, connectionRevision: revision, connectedAt: new Date(now + 120000).toISOString(),
  checkedAt: new Date(now + 120000).toISOString(), expiresAt: new Date(now + 420000).toISOString() };
}

test("an active recording continues on a newly authorized stream after same-device lease renewal", async () => {
 const f = fixture();
 try {
  assert.equal(await f.controller.prepare(), true);
  assert.equal(await f.controller.chooseFolder(), true);
  assert.equal(await f.controller.prepareCamera(), true);
  assert.equal(await f.controller.start(), true);
  const oldRun = f.producer.run, oldGrant = f.controller.captureDeliveryScope();
  f.setStreamId("renewed-stream");
  await f.renew(renewedConnection());
  await turn();
  assert.equal(oldGrant.signal.aborted, true);
  assert.equal(f.producer.getSnapshot().phase, "running");
  assert.equal(f.producer.run.captureStreamId, "renewed-stream");
  assert.notEqual(f.producer.run.slotIdPrefix, oldRun.slotIdPrefix);
  assert.equal(f.calls.choose, 1);
 } finally { f.controller.destroy(); }
});

test("renewal can keep the same expiry when the session or registration has a fixed expiry", async () => {
 const f = fixture();
 try {
  await f.controller.prepare(); await f.controller.chooseFolder(); await f.controller.prepareCamera();
  assert.equal(await f.controller.start(), true);
  f.setStreamId("renewed-capped-stream");
  await f.renew({ ...renewedConnection(), expiresAt: connection.expiresAt });
  await turn();
  assert.equal(f.producer.getSnapshot().phase, "running");
  assert.equal(f.producer.run.captureStreamId, "renewed-capped-stream");
 } finally { f.controller.destroy(); }
});

test("the prior plan stops before the lease rotates and the replacement waits for the old frame and STOP", async () => {
 const f = fixture();
 const oldWork = deferred(), draining = deferred(), continued = deferred();
 const unsubscribe = f.controller.subscribe(() => {
  if (!f.controller.getSnapshot().renewingCapture && f.producer.run?.captureStreamId === "renewed-stream") continued.resolve();
 });
 try {
  await f.controller.prepare(); await f.controller.chooseFolder(); await f.controller.prepareCamera();
  assert.equal(await f.controller.start(), true);
  f.producer.whenWorkSettled = () => { draining.resolve(); return oldWork.promise; };
  f.setStreamId("renewed-stream");
  await f.renew(renewedConnection());
  await draining.promise;
  assert.equal(f.controller.getSnapshot().renewingCapture, true);
  assert.equal(f.producer.getSnapshot().phase, "stopped");
  assert.equal(f.calls.camera, 1);
  oldWork.resolve();
  await continued.promise;
  assert.equal(f.producer.getSnapshot().phase, "running");
 } finally { oldWork.resolve(); unsubscribe(); f.controller.destroy(); }
});

test("an old STOP's uncertainty must pass before the request can rotate the device lease", async () => {
 const f = fixture();
 try {
  await f.controller.prepare(); await f.controller.chooseFolder(); await f.controller.prepareCamera();
  assert.equal(await f.controller.start(), true);
  const stop = f.producer.stop;
  f.producer.stop = reason => { stop(reason); return { clockUncertaintyMs: 19 }; };
  const renewing = f.renew(renewedConnection());
  assert.equal(f.host.state.connection.connectionRevision, 1);
  assert.equal(f.producer.getSnapshot().issue, "connection_renewed");
  assert.ok([...f.timers.values()].some(timer => timer.delay === 40));
  f.advance(40);
  await renewing;
  assert.equal(f.host.state.connection.connectionRevision, 2);
 } finally { f.controller.destroy(); }
});

test("stopping during a renewal cancels the pending restart before opening another camera", async () => {
 const f = fixture();
 const replacement = deferred(), preparing = deferred();
 try {
  await f.controller.prepare(); await f.controller.chooseFolder(); await f.controller.prepareCamera();
  assert.equal(await f.controller.start(), true);
  const prepare = f.protocol.prepare;
  f.protocol.prepare = async () => { preparing.resolve(); await replacement.promise; return prepare(); };
  await f.renew(renewedConnection());
  await preparing.promise;
  f.controller.stop();
  replacement.resolve();
  await turn();
  assert.equal(f.controller.getSnapshot().renewingCapture, false);
  assert.equal(f.producer.getSnapshot().phase, "stopped");
  assert.equal(f.calls.camera, 1);
 } finally { replacement.resolve(); f.controller.destroy(); }
});

test("idle, newer registrations, revision gaps, and expired connections never auto-start", async () => {
 for (const situation of ["idle", "paused", "registration", "revision_gap", "expired", "folder_revoked"]) {
  const f = fixture();
  try {
   await f.controller.prepare(); await f.controller.chooseFolder(); await f.controller.prepareCamera();
   if (situation !== "idle") assert.equal(await f.controller.start(), true);
   if (situation === "paused") f.setBinding(null);
   if (situation === "expired") f.advance(300001);
   if (situation === "folder_revoked") f.setPermission("denied");
   const renewed = renewedConnection(situation === "revision_gap" ? 4 : 2);
   await f.renew({ ...renewed, registrationRevision: situation === "registration" ? 2 : 1 });
   await turn();
   assert.notEqual(f.producer.getSnapshot().phase, "running", situation);
   assert.equal(f.calls.camera, 1, situation);
   if (situation === "folder_revoked") assert.equal(f.controller.getSnapshot().folder, "permission_required");
  } finally { f.controller.destroy(); }
 }
});

test("policy changes during an automatic renewal keep the next interval as a new observation source", async () => {
 for (const changePolicy of [false, true]) {
  const idb = createDeliveryIdbFixture(), runtime = intervalRuntime(idb);
  const policyTransport = runtime.createPlanPolicyTransport;
  runtime.createPlanPolicyTransport = () => {
   const original = policyTransport();
   return { ...original, async prepare(query) {
    const response = await original.prepare(query);
    if (changePolicy && query.captureStreamId === "renewed-stream") {
     response.policy.capture = { ...response.policy.capture, frameTimeoutMs: 6000 };
     response.policy.policyHash = "b".repeat(64);
    }
    return response;
   } };
  };
  const f = fixture(runtime, { intervalSync: true });
  const measure = offset => ({
   capturedAt: new Date(now + offset).toISOString(), clockSyncId: "clock", clockUncertaintyMs: 1,
   generation: "generation", observedMonotonicMs: offset,
  });
  let currentPlan, stopPending;
  const start = f.producer.start, stop = f.producer.stop;
  f.producer.start = async (run, planLifecycle) => {
   await planLifecycle.recordStart(measure(run.captureStreamId === "stream" ? 500 : 1700));
   currentPlan = planLifecycle;
   return start(run);
  };
  f.producer.stop = reason => {
   stop(reason);
   if (reason === "connection_renewed") {
    const reading = measure(1500);
    stopPending = currentPlan.recordStop(reading, reason, true);
    return reading;
   }
   return null;
  };
  f.producer.whenPlanSettled = () => stopPending ?? Promise.resolve();
  const finished = deferred();
  const unsubscribe = f.controller.subscribe(() => {
   if (!f.controller.getSnapshot().renewingCapture && f.producer.run?.captureStreamId === "renewed-stream") finished.resolve();
  });
  try {
   assert.equal(await f.controller.prepare(), true);
   assert.equal(await f.controller.chooseFolder(), true);
   assert.equal(await f.controller.prepareCamera(), true);
   assert.equal(await f.controller.start(), true);
   f.setStreamId("renewed-stream");
   const renewed = f.renew(renewedConnection());
   f.advance(4);
   await renewed;
   await finished.promise;
   const [previous, successor] = [...idb.rows.get("plans").values()].map(row => row.start);
   assert.ok(previous && successor);
   assert.equal(successor.captureStreamId, "renewed-stream");
   assert.deepEqual(successor.renewal, changePolicy ? undefined : {
    previousCaptureStreamId: previous.captureStreamId, previousPlanId: previous.planId, previousPlanStoppedAt: measure(1500).capturedAt,
   });
  } finally { unsubscribe(); f.controller.destroy(); }
 }
});

test("pause ends capture but keeps same-owner delivery store and can flush historical metadata",async()=>{
 const f=fixture();await f.controller.prepare();await f.controller.chooseFolder();await f.controller.prepareCamera();await f.controller.start();
 f.setBinding(null);assert.equal(f.controller.getSnapshot().canCapture,false);assert.equal(f.producer.getSnapshot().phase,"stopped");assert.equal(f.calls.closedDelivery,0);
 await f.controller.flush();assert.deepEqual(f.calls.flush.at(-1).owner,owner);f.controller.destroy();
});
test("offline immediately stops camera/capture and suspends dispatcher; own cleanup remains scoped",async()=>{
 const f=fixture();await f.controller.prepare();await f.controller.chooseFolder();await f.controller.prepareCamera();await f.controller.start();f.controller.setAvailable(false);
 assert.equal(f.controller.getSnapshot().camera,"idle");assert.equal(f.controller.getSnapshot().canCapture,false);assert.equal(f.calls.closedPhotos,0);assert.deepEqual(f.calls.storePorts.currentOwner(),{facilityId:owner.facilityId,studentId:owner.studentId,deviceId:owner.deviceId});
 const count=f.calls.flush.length;await f.controller.flush();assert.equal(f.calls.flush.length,count);f.controller.destroy();
});
test("logout while settings pending opens nothing and cannot report ready",async()=>{
 const gate=deferred();const f=fixture({settings:{read:()=>gate.promise,cancelPending(){}}});const pending=f.controller.prepare();await turn();
 f.auth.set({...f.auth.state,phase:"signed_out",session:null});gate.resolve(ready);assert.equal(await pending,false);assert.equal(f.calls.photos,0);assert.equal(f.controller.getSnapshot().visible,false);f.controller.destroy();
});
test("old owner digest or IndexedDB open completion is discarded and late handle closed",async()=>{
 const gate=deferred();const f=fixture({openPhotos:()=>gate.promise});const pending=f.controller.prepare();await turn();f.auth.set({...f.auth.state,phase:"checking",session:null});
 gate.resolve(f.photoIndex);assert.equal(await pending,false);assert.equal(f.calls.closedPhotos,1);assert.equal(f.calls.delivery,0);f.controller.destroy();
 const digest=deferred(),g=fixture({digestOwner:()=>digest.promise});const second=g.controller.prepare();await turn();g.setBinding(null);digest.resolve("a".repeat(64));assert.equal(await second,false);assert.equal(g.calls.photos,0);assert.notEqual(g.controller.getSnapshot().phase,"preparing");g.controller.destroy();
});
test("late folder chooser never remembers a handle after student scope change",async()=>{
 const f=fixture();await f.controller.prepare();const gate=deferred();f.runtime.chooseFolder=()=>gate.promise;
 const choosing=f.controller.chooseFolder();f.host.set({...f.host.state,selectedMembershipId:"other",memberships:[{...member,membershipId:"other",studentId:"other"}],connection:null});gate.resolve(f.folder);
 assert.equal(await choosing,false);assert.equal(f.calls.remember.length,0);assert.equal(f.controller.getSnapshot().canCapture,false);f.controller.destroy();
});
test("folder permission revoked between ready and start blocks capture without silently selecting a new folder",async()=>{
 const f=fixture();await f.controller.prepare();await f.controller.chooseFolder();await f.controller.prepareCamera();f.setPermission("denied");
 assert.equal(await f.controller.start(),false);assert.equal(f.controller.getSnapshot().folder,"permission_required");assert.equal(f.controller.getSnapshot().issue,"permission_required");assert.equal(f.calls.choose,1);
 assert.equal(await f.controller.grantFolderPermission(),true);assert.equal(await f.controller.start(),true);f.controller.destroy();
});
test("stored folder restore only queries permission and never prompts",async()=>{
 const f=fixture();f.photoIndex.list=async()=>[{folderId:"old-folder",ref:owner}];let requested=0;f.folder.requestPermission=async()=>{requested++;return"granted";};
 f.photoIndex.getFolder=async()=>({folderId:"old-folder",owner,handle:f.folder});f.setPermission("prompt");await f.controller.prepare();
 assert.equal(f.controller.getSnapshot().folder,"permission_required");assert.equal(requested,0);assert.equal(f.calls.choose,0);f.controller.destroy();
});
test("producer with unconfigured model enqueues immutable capture only; queue failure stops capture",async()=>{
 const f=fixture();await f.controller.prepare();await f.controller.chooseFolder();await f.controller.prepareCamera();await f.controller.start();
 const produced=await producedFixture();
 await f.calls.producerPorts.consume(produced,new AbortController().signal);assert.equal(f.calls.enqueues.length,1);assert.equal(f.calls.enqueues[0].kind,"capture");assert.deepEqual(f.calls.enqueues[0].owner,owner);
 assert.equal(f.controller.getSnapshot().localSaved,1);f.delivery.enqueue=async()=>{throw Error("capacity_exceeded");};
 await assert.rejects(f.calls.producerPorts.consume(produced,new AbortController().signal),/delivery_queue_failed/);assert.equal(f.producer.getSnapshot().phase,"stopped");assert.equal(f.controller.getSnapshot().issue,"delivery_queue_failed");f.controller.destroy();
});
test("legitimate enqueue begun for old owner may finish there but never affects new owner UI or dispatch",async()=>{
 const f=fixture();await f.controller.prepare();const gate=deferred();f.delivery.enqueue=()=>gate.promise;
 const pending=f.calls.producerPorts.consume(await producedFixture(),new AbortController().signal);await turn();
 const count=f.calls.flush.length;f.auth.set({...f.auth.state,phase:"signed_out",session:null});gate.resolve({status:"enqueued"});await pending;
 assert.equal(f.controller.getSnapshot().localSaved,0);assert.equal(f.calls.flush.length,count);f.controller.destroy();
});
test("connection expiry refresh immediately stops capture and camera without bursts",async()=>{
 const f=fixture();await f.controller.prepare();await f.controller.chooseFolder();await f.controller.prepareCamera();await f.controller.start();
 f.advance(300001);assert.equal(f.controller.getSnapshot().canCapture,false);assert.equal(f.controller.getSnapshot().camera,"idle");assert.equal(f.producer.getSnapshot().phase,"stopped");f.controller.destroy();
});
test("unconfigured settings and foreign policy never open stores or supply default cadence",async()=>{
 for(const result of [{status:"unavailable",reason:"settings_not_configured"},{...ready,settings:{...settings,studentId:"foreign"}}]){
  const f=fixture({settings:{read:async()=>result,cancelPending(){}}});assert.equal(await f.controller.prepare(),false);assert.equal(f.calls.photos,0);assert.equal(f.controller.getSnapshot().phase,"error");f.controller.destroy();
 }
});
test("late camera preparation stops the old stream after logout without updating new UI",async()=>{
 const f=fixture();await f.controller.prepare();const gate=deferred(),original=f.camera.start;f.camera.start=async()=>{await gate.promise;await original();};
 const pending=f.controller.prepareCamera();f.auth.set({...f.auth.state,phase:"signed_out",session:null});gate.resolve();
 assert.equal(await pending,false);assert.equal(f.camera.getState().status,"idle");assert.equal(f.controller.getSnapshot().camera,"idle");f.controller.destroy();
});
test("late delivery open closes both original stores after authority invalidation",async()=>{
 const gate=deferred(),f=fixture({openDelivery:()=>gate.promise});const pending=f.controller.prepare();await turn();
 f.auth.set({...f.auth.state,phase:"signed_out",session:null});gate.resolve(f.delivery);assert.equal(await pending,false);
 assert.equal(f.calls.closedPhotos,1);assert.equal(f.calls.closedDelivery,1);f.controller.destroy();
});
test("pending chooser permission can be granted by explicit button, then persisted once",async()=>{
 const f=fixture();await f.controller.prepare();f.setPermission("prompt");assert.equal(await f.controller.chooseFolder(),false);
 assert.equal(f.calls.remember.length,0);assert.equal(f.controller.getSnapshot().folder,"permission_required");assert.equal(await f.controller.grantFolderPermission(),true);
 assert.equal(f.calls.remember.length,1);assert.equal(f.controller.getSnapshot().folder,"ready");f.controller.destroy();
});
test("selected folder is not persisted when scope changes during permission query",async()=>{
 const f=fixture();await f.controller.prepare();const gate=deferred();f.folder.queryPermission=()=>gate.promise;
 const pending=f.controller.chooseFolder();await turn();f.setBinding(null);gate.resolve("granted");assert.equal(await pending,false);
 assert.equal(f.calls.remember.length,0);assert.equal(f.controller.getSnapshot().folder,"missing");f.controller.destroy();
});
test("start resolves false and exposes permission_required when native permission query rejects",async()=>{
 const f=fixture();await f.controller.prepare();await f.controller.chooseFolder();await f.controller.prepareCamera();await f.controller.start();
 f.folder.queryPermission=async()=>{throw new Error("/private/native/path must not display");};
 assert.equal(await f.controller.start(),false);assert.equal(f.controller.getSnapshot().issue,"permission_required");
 assert.equal(f.controller.getSnapshot().folder,"permission_required");assert.equal(f.controller.getSnapshot().canCapture,false);
 assert.equal(f.producer.getSnapshot().phase,"stopped");f.controller.destroy();
});
test("late rejected start permission does not set new owner permission state",async()=>{
 const f=fixture();await f.controller.prepare();await f.controller.chooseFolder();await f.controller.prepareCamera();
 let reject;f.folder.queryPermission=()=>new Promise((_,failed)=>{reject=failed;});const pending=f.controller.start();
 f.auth.set({...f.auth.state,phase:"signed_out",session:null});reject(new Error("native permission failure"));
 assert.equal(await pending,false);assert.equal(f.controller.getSnapshot().folder,"missing");assert.equal(f.controller.getSnapshot().issue,null);assert.equal(f.controller.getSnapshot().visible,false);f.controller.destroy();
});
test("every partial construction boundary releases earlier resources and both stores",async()=>{
 for(const stage of ["createCamera","createProducer","createDispatcher","maintenance"]){
  const f=fixture();f.runtime[stage]=()=>{throw new Error("unsupported");};
  assert.equal(await f.controller.prepare(),false,stage);assert.equal(f.controller.getSnapshot().phase,"error",stage);assert.equal(f.controller.getSnapshot().canCapture,false);
  assert.equal(f.calls.closedPhotos,1,stage);assert.equal(f.calls.closedDelivery,1,stage);assert.equal(f.calls.transportCancelled,1,stage);assert.equal(f.calls.protocolDestroyed,1,stage);
  assert.equal(f.calls.cameraStops,stage==="createCamera"?0:1,stage);
  assert.equal(f.calls.producerStops,["createDispatcher","maintenance"].includes(stage)?1:0,stage);
  assert.equal(f.calls.dispatcherStops,stage==="maintenance"?1:0,stage);
  assert.equal(f.timers.size,0,stage);assert.equal(await f.controller.prepareCamera(),false,stage);f.controller.destroy();
 }
});
test("subscription failure after full construction cancels maintenance and earlier resources even if one cleanup throws",async()=>{
 const f=fixture();f.camera.subscribe=()=>{throw new Error("subscription_failed");};f.dispatch.stop=()=>{f.calls.dispatcherStops++;throw new Error("cleanup_failed");};
 assert.equal(await f.controller.prepare(),false);assert.equal(f.calls.maintenanceStop,1);assert.equal(f.calls.cameraStops,1);assert.equal(f.calls.protocolDestroyed,1);
 assert.equal(f.calls.producerStops,1);assert.equal(f.calls.dispatcherStops,1);assert.equal(f.calls.closedPhotos,1);assert.equal(f.calls.closedDelivery,1);
 assert.equal(f.calls.transportCancelled,1);assert.equal(f.timers.size,0);assert.equal(await f.controller.prepareCamera(),false);f.controller.destroy();
});

// Real LocalPhotoStore boundary; native file/index objects remain synthetic fixtures.
test("workspace gives actual photo store exact owner fields and can save then clean only while authenticated",async()=>{
 let store;const held=new Set();
 const f=fixture({createStore:ports=>{store=createLocalPhotoStore(ports);return store;},createLocks:()=>({tryAcquire:async key=>{if(held.has(key))return null;held.add(key);return{release(){held.delete(key);}};}})});
 const rows=new Map(),files=new Map();let wall=now;
 f.runtime.timer.now=()=>wall;
 f.photoIndex.get=async id=>structuredClone(rows.get(id)??null);
 f.photoIndex.list=async()=>structuredClone([...rows.values()]);
 f.photoIndex.put=async(row,expected)=>{if((rows.get(row.ref.evidenceId)?.revision??null)!==expected)return false;rows.set(row.ref.evidenceId,structuredClone(row));return true;};
 f.photoIndex.getFolder=async id=>f.calls.remember.find(x=>x.folderId===id)??null;
 f.folder.getFileHandle=async(name,options)=>{
  if(!files.has(name)){if(!options?.create)throw new DOMException("missing","NotFoundError");files.set(name,new Uint8Array());}
  return{kind:"file",getFile:async()=>new File([files.get(name)],name,{type:"image/png"}),createWritable:async()=>{let pending;return{write:async bytes=>{pending=new Uint8Array(bytes);},close:async()=>files.set(name,pending),abort:async()=>{}};}};
 };
 f.folder.removeEntry=async name=>{files.delete(name);};
 try {
  assert.equal(await f.controller.prepare(),true);assert.equal(await f.controller.chooseFolder(),true);
  const bytes=Uint8Array.from(Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQAAAABJRU5ErkJggg==","base64"));
  const hash=Buffer.from(await crypto.subtle.digest("SHA-256",bytes)).toString("hex");
  const capture={schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",captureId:"capture-real-store",captureSequence:1,capturedAt:new Date(now).toISOString(),captureStreamId:"stream",capturePurpose:"study_analysis",samplingPolicyVersion:"sampling-v1",analysisScheduleVersion:"analysis-v1",analysisSlotId:"slot_0",analysisEligibility:"eligible",clockSyncId:null,clockUncertaintyMs:null,targetScope:"assigned_study_place",imageRef:{evidenceId:"evidence-real-store",contentHash:hash}};
  const saved=await store.save({capture,evidenceId:"evidence-real-store",captureTimeTrust:"unverified",bytes,mimeType:"image/png",folderId:f.calls.remember[0].folderId,policy:settings.storage});
  assert.equal(saved.status,"stored");assert.equal(files.size,1);const expires=saved.ref.localExpiresAt;
  assert.deepEqual(await store.cleanup(),[]);assert.equal(files.size,1);
  wall=Date.parse(expires);await assert.rejects(store.cleanup(),error=>error.message==="unauthorized");assert.equal(files.size,1);assert.equal(rows.get("evidence-real-store").ref.localExpiresAt,expires);assert.equal(held.size,0);
  f.auth.set({...f.auth.state,phase:"signed_out",session:null});
  await assert.rejects(store.cleanup(),error=>error.message==="unauthorized");
 }finally{f.controller.destroy();}
});

test("actual photo-store owner port directly fences silent auth expiry and selected device changes",async()=>{
 const f=fixture();try{
  await f.controller.prepare();assert.deepEqual(f.calls.storePorts.currentOwner(),{facilityId:"facility",studentId:"student",deviceId:"device"});
  const session=f.auth.state.session;
  f.auth.state={...f.auth.state,session:{...session,expiresAt:new Date(now).toISOString()}};
  assert.equal(f.calls.storePorts.currentOwner(),null);
  f.auth.state={...f.auth.state,session};assert.notEqual(f.calls.storePorts.currentOwner(),null);
  f.host.state={...f.host.state,connection:{...connection,deviceId:"other-device"}};assert.equal(f.calls.storePorts.currentOwner(),null);
  f.host.state={...f.host.state,connection};f.auth.state={...f.auth.state,session:{...session,authenticatedAt:new Date(now-1).toISOString()}};
  assert.equal(f.calls.storePorts.currentOwner(),null);
 }finally{f.controller.destroy();}
});

const fiveFactors={person_visible:"yes",phone_interaction:"no",head_down:"yes",reading_or_writing:"yes",desk_resting:"no"};
function configuredModel(){
 const value=observable({phase:"idle",model:behaviorV15Model,issue:null});
 value.prepare=async()=>{value.set({phase:"ready",model:behaviorV15Model,issue:null});return true;};
 value.analyze=async captureId=>({captureId,status:"success",model:behaviorV15Model,factors:fiveFactors});value.stop=()=>{};value.destroy=()=>{};return value;
}
test("configured A joins actual pipeline and durable-shaped capture then analysis even when local save failed",async()=>{
 const model=configuredModel(),f=fixture({createBehaviorModel:()=>model});try{
  await f.controller.prepare();await f.controller.chooseFolder();await f.controller.prepareCamera();await f.controller.start();
  const produced=await producedFixture({status:"failed",reason:"storage_full",ref:null});
  await f.calls.producerPorts.consume(produced,new AbortController().signal);
  assert.deepEqual(f.calls.enqueues.map(row=>row.kind),["capture","analysis"]);
  const payload=f.calls.enqueues[1].body;assert.deepEqual(payload.submission.factors,fiveFactors);
  assert.equal(payload.submission.captureId,produced.capture.captureId);assert.equal(payload.submission.focus.status,"not_run");
  assert.equal(payload.submission.focus.reason,"model_unavailable");assert.equal(payload.submission.focus.calibratedScore,null);
  assert.equal(f.controller.getSnapshot().analysis.analysisQueued,1);assert.equal(f.controller.getSnapshot().localSaved,0);
  assert.equal(f.producer.getSnapshot().phase,"running");assert.equal(JSON.stringify(payload).includes("synthetic-frame"),false);
 }finally{f.controller.destroy();}
});
test("explicit restart prepares a stopped model while keeping the existing stream",async()=>{
 const model=configuredModel();let preparations=0;const prepare=model.prepare;
 model.prepare=async()=>{preparations++;return prepare();};
 model.stop=()=>model.set({phase:"idle",model:behaviorV15Model,issue:"cancelled"});
 const f=fixture({createBehaviorModel:()=>model});try{
  assert.equal(await f.controller.prepare(),true);assert.equal(await f.controller.chooseFolder(),true);
  assert.equal(await f.controller.prepareCamera(),true);assert.equal(await f.controller.start(),true);
  f.controller.stop();assert.equal(model.getSnapshot().phase,"idle");
  assert.equal(await f.controller.prepareCamera(),true);assert.equal(await f.controller.start(),true);
  assert.equal(preparations,2);assert.equal(f.producer.run.captureStreamId,"stream");
  await f.calls.producerPorts.consume(await producedFixture(),new AbortController().signal);
  assert.equal(f.calls.enqueues.at(-1).body.submission.inferenceStatus,"success");
 }finally{f.controller.destroy();}
});
test("late configured A completion after logout cannot enqueue analysis or update replacement UI",{timeout:5000},async()=>{
 const started=deferred(),gate=deferred(),model=configuredModel();
 model.analyze=async captureId=>{started.resolve();await gate.promise;return{captureId,status:"success",model:behaviorV15Model,factors:fiveFactors};};
 const f=fixture({createBehaviorModel:()=>model});try{
  await f.controller.prepare();const pending=f.calls.producerPorts.consume(await producedFixture(),new AbortController().signal);
  await Promise.race([started.promise,pending.then(()=>assert.fail("analysis ended before the model started"))]);
  f.auth.set({...f.auth.state,phase:"signed_out",session:null});gate.resolve();await pending;
  assert.deepEqual(f.calls.enqueues.map(row=>row.kind),["capture"]);assert.equal(f.controller.getSnapshot().analysis.analysisQueued,0);assert.equal(f.controller.getSnapshot().localSaved,0);
 }finally{gate.resolve();f.controller.destroy();}
});

test("required policy prevents fallback and uses the server cadence with the same retry request", async () => {
 const requests = [];
 const f = fixture({createPlanPolicyTransport: () => ({
  async prepare(q) {
   requests.push(q);
   if (requests.length === 1) return {status:"retryable_error", requestId:q.requestId, reason:"dependency_failure"};
   return {
    status:"ready", requestId:q.requestId, usable:true, observedAt:new Date(now).toISOString(),
    policy:{...binding, schemaVersion:1, policyReceiptId:"policy-"+q.captureStreamId, captureStreamId:q.captureStreamId, bindingRevision:"binding-v1",
     settingsVersion:"settings-v2", capture:{...settings.capture, cadenceMs:60000}, policyHash:"a".repeat(64),
     issuedAt:new Date(now).toISOString(), validUntil:new Date(now+300000).toISOString()},
   };
  },
  cancelPending(){},
 })}, {requirePlanPolicy:true});
 assert.equal(await f.controller.prepare(), false);
 assert.equal(f.controller.getSnapshot().planPolicy, "uncertain");
 assert.equal(await f.controller.chooseFolder(), true);
 assert.equal(await f.controller.prepareCamera(), true);
 assert.equal(await f.controller.start(), false);
 assert.equal(f.producer.run, undefined);
 assert.equal(await f.controller.prepare(), true);
 assert.equal(requests.length, 2);
 assert.deepEqual(requests[1], requests[0]);
 assert.equal(await f.controller.start(), true);
 assert.deepEqual(f.producer.run.policy, {...settings.capture, cadenceMs:60000});
 assert.deepEqual(f.producer.run.storagePolicy, settings.storage);
 f.controller.stop();
 assert.equal(f.producer.getSnapshot().streamId,"stream");
 f.setStreamId("replacement-stream");
 assert.equal(await f.controller.prepare(), true);
 assert.equal(await f.controller.prepareCamera(), true);
 assert.equal(await f.controller.start(), true);
 assert.equal(f.producer.run.captureStreamId,"replacement-stream");
 f.advance(300000);
 assert.equal(f.controller.getSnapshot().canCapture, false);
 assert.equal(f.producer.getSnapshot().phase, "stopped");
 f.controller.destroy();
});

test("required policy without its transport fails preparation and closes the stores", async () => {
 const f = fixture({}, {requirePlanPolicy:true});
 assert.equal(await f.controller.prepare(), false);
 assert.equal(f.controller.getSnapshot().issue, "plan_policy_unavailable");
 assert.equal(await f.controller.start(), false);
 assert.equal(f.calls.closedPhotos, 1);
 assert.equal(f.calls.closedDelivery, 1);
 f.controller.destroy();
});

function calibratedTime(options) {
 const time = createCaptureTimeSource(options), sample = time.sample();
 assert.equal(time.install({schemaVersion:1,clockSyncId:"clock-receipt",captureStreamId:"stream",clientClockGeneration:sample.generation,
  clientReceivedMonoMs:sample.monotonicMs,estimatedServerAtClientReceive:new Date(now+1000).toISOString(),uncertaintyMs:5,
  validFrom:new Date(now+1000).toISOString(),validUntil:new Date(now+300000).toISOString(),policyVersion:"clock-v1",maxDriftPpm:10},sample,"stream"),true);
 return time;
}

async function endCaptureFixture(t, result, observeStop = true) {
 const stopSent = deferred(), stopAck = deferred(), posted = [];
 let expireStopWait;
 const idb = createDeliveryIdbFixture(), rows = [];
 const startTime = Date.now();
 const interval = intervalRuntime(idb);
 const timer = { now: () => now + (Date.now() - startTime), set(cb, delay) {
  if (delay === 3500) expireStopWait = cb;
  return setTimeout(cb, delay);
 }, clear: clearTimeout };
 function journalEvent(plan, kind, endpoint) {
  const event = { ...plan, ...plan.binding, kind, ...endpoint };
  for (const name of ["accountId", "binding", "renewal"]) delete event[name];
  rows.push(event);
 }
 const f = fixture({
  timer, monotonicNow: () => Date.now() - startTime,
  createProducer: ports => new StudyCaptureProducer(ports), createTime: calibratedTime,
  createLocks: () => ({tryAcquire: async () => ({release() {}})}),
  createPlanPolicyTransport: interval.createPlanPolicyTransport,
  openDelivery: name => openDeliveryStore({name, factory:idb.factory, policy: {
   maxRecords: 100, maxPayloadBytes: 100_000, maxAttempts: 5, retryDelayMs: 30,
   entryTtlMs: 50_000, ackRetentionMs: 36_000, leaseMs: 5_000,
  }, clock: {now: timer.now}}),
  openPlans: async () => ({
   async start(plan) { journalEvent(plan, "start"); },
   async stop(plan, endpoint) { journalEvent(plan, "stop", endpoint); },
   async pending() { return rows.slice(); },
   async markQueued(_, event) { rows.splice(rows.indexOf(event), 1); }, close() {},
  }),
  createDispatcher: options => {
   f.calls.dispatcherOptions = options;
   return new DeliveryDispatcher(observeStop ? options : {...options, onPlanAcknowledged: undefined});
  },
  createTransport: () => ({
   async capture() { throw new Error("unexpected capture upload"); },
   async analysis() { throw new Error("unexpected analysis upload"); },
   async plan(event) {
    if (event.kind === "stop") { stopSent.resolve(event); await stopAck.promise; }
    posted.push(event.kind);
    return {status: "accepted", receipt: {schemaVersion: 1, receiptId: `receipt-${event.planId}-${event.kind}`,
     planId: event.planId, kind: event.kind, verification: "verified", occurredAt: event.reading.capturedAt,
     receivedAt: new Date(Date.parse(event.reading.capturedAt) + 100).toISOString()}};
   }, cancelPending() {},
  }),
 }, {requirePlanPolicy: true, deliverPlanEvents: true});
 const at = new Date(now).toISOString(), initial = {
  schemaVersion: 1, facilityId: owner.facilityId, studentId: owner.studentId, revision: 1, observedAt: at,
  session: {sessionId: binding.sessionId, deviceId: owner.deviceId, writerInstanceId: binding.clientInstanceId,
   state: "active", lastSequence: 1, startedAt: at, updatedAt: at, endedAt: null},
 };
 const snapshot = state => ({...initial, revision: 2, session: {...initial.session, state, lastSequence: 2,
  endedAt: state === "ended" ? at : null}});
 let serverSnapshot = initial;
 const student = new StudentStudyController({nextCommandId: () => "end-command", transport: {
  async read() { return {status: "ok", snapshot: serverSnapshot}; },
  async command(input) {
   posted.push("end");
   if (result === "conflict") return {status: "conflict", reason: "revision_conflict", snapshot: initial};
   if (result === "rejected") return {status: "rejected", reason: "invalid_payload"};
   if (result === "paused") return {status: "conflict", reason: "revision_conflict", snapshot: snapshot("paused")};
   if (result === "uncertain") throw new Error("response_lost");
   return {status: "applied", commandId: input.commandId, appliedRevision: 2, sessionId: binding.sessionId,
    eventId: "end-event", snapshot: snapshot("ended")};
  },
 }});
 f.host.captureBinding = () => student.captureBinding();
 const unsubscribe = student.subscribe(() => f.host.set({...f.host.state, study: student.getSnapshot()}));
 t.after(() => { stopAck.resolve(); unsubscribe(); f.controller.destroy(); student.destroy(); });
 student.bindIdentity({facilityId: owner.facilityId, studentId: owner.studentId, deviceId: owner.deviceId, clientInstanceId: binding.clientInstanceId});
 await student.refresh();
 const prepared = await f.controller.prepare();
 assert.equal(prepared, true, JSON.stringify({capture:f.controller.getSnapshot(), study: student.getSnapshot()}));
 assert.equal(await f.controller.chooseFolder(), true);
 assert.equal(await f.controller.prepareCamera(), true);
 assert.equal(await f.controller.start(), true);
 const study = {getSnapshot: () => f.host.state, command: kind => student.command(kind)};
 return {f, study, student, stopSent, stopAck, posted, expireStopWait: () => expireStopWait(), replace: async () => {
  serverSnapshot = {...initial, revision: 3, session: {...initial.session, sessionId: "next-session"}};
  await student.refresh();
 }};
}

test("the study END action waits for the exact server STOP receipt, then closes the original session", {timeout: 8_000}, async t => {
 const {f, study, stopSent, stopAck, posted} = await endCaptureFixture(t, "applied");
 const end = endStudySession(study, binding.sessionId, () => f.controller.stopBeforeSessionEnd());
 const stop = await stopSent.promise;
 assert.deepEqual(posted, ["start"]);
 assert.equal(f.controller.getSnapshot().canPrepareCamera, false);
 const scope = f.controller.captureDeliveryScope();
 f.calls.dispatcherOptions.onPlanAcknowledged(scope.currentGrant(), {kind: "stop", planId: "different-plan",
  verification: "verified", occurredAt: stop.reading.capturedAt});
 f.calls.dispatcherOptions.onPlanAcknowledged(scope.currentGrant(), {kind: "stop", planId: stop.planId,
  verification: "verified", occurredAt: new Date(now - 1).toISOString()});
 await turn();
 assert.deepEqual(posted, ["start"]);
 stopAck.resolve();
 assert.equal(await end, "ended");
 assert.deepEqual(posted, ["start", "stop", "end"]);
 assert.equal(f.controller.getSnapshot().producer.phase, "stopped");
});

test("a confirmed rejected END restores only the original live capture, and an ambiguous END stays pending", async t => {
 for (const [result, expected, resumed] of [
  ["conflict", "restored", true], ["rejected", "rejected", false], ["paused", "rejected", false],
  ["uncertain", "pending", false], ["replace", "changed", false],
 ]) {
  await t.test(result, {timeout: 8_000}, async t => {
   const {f, study, student, stopSent, stopAck, posted, replace} = await endCaptureFixture(t, result);
   const end = endStudySession(study, binding.sessionId, () => f.controller.stopBeforeSessionEnd());
   await stopSent.promise;
   if (result === "replace") await replace();
   stopAck.resolve();
   assert.equal(await end, expected);
   assert.equal(f.controller.getSnapshot().producer.phase === "running", resumed);
   assert.equal(f.calls.camera, resumed ? 2 : 1);
   assert.equal(posted.filter(kind => kind === "end").length, result === "replace" ? 0 : 1);
   assert.equal(student.getSnapshot().pendingCommand?.commandId, result === "uncertain" ? "end-command" : undefined);
  });
 }
});

test("a manually stopped plan keeps its already verified anchor and does not restart when END is rejected", {timeout: 8_000}, async t => {
 const {f, study, stopSent, stopAck, posted} = await endCaptureFixture(t, "conflict", false);
 f.controller.stop();
 await stopSent.promise;
 stopAck.resolve();
 await f.controller.flush();
 const result = await endStudySession(study, binding.sessionId, () => f.controller.stopBeforeSessionEnd());
 assert.equal(result, "rejected");
 assert.deepEqual(posted, ["start", "stop", "end"]);
 assert.equal(f.calls.camera, 1);
});

test("the bounded STOP wait can proceed with END when the exact server receipt is unavailable", {timeout: 8_000}, async t => {
 const {f, study, stopSent, expireStopWait, posted} = await endCaptureFixture(t, "applied");
 const end = endStudySession(study, binding.sessionId, () => f.controller.stopBeforeSessionEnd());
 await stopSent.promise;
 assert.deepEqual(posted, ["start"]);
 expireStopWait();
 assert.equal(await end, "ended");
 assert.deepEqual(posted, ["start", "end"]);
 assert.equal(f.controller.getSnapshot().producer.phase, "stopped");
});

test("old student's START and STOP settle in their original journal after logout, without a first frame", async () => {
 const startEntered=deferred(), startCommit=deferred(), stopEntered=deferred(), stopCommit=deferred();
 let closed=0, frames=0;
 const f=fixture({createProducer:ports=>new StudyCaptureProducer(ports), createTime:calibratedTime,
  openPlans:async()=>({
   start(record) { startEntered.resolve(record); return startCommit.promise; },
   stop(record, endpoint) { stopEntered.resolve({record,endpoint}); return stopCommit.promise; },
   close() { closed++; },
  }),
  createPlanPolicyTransport:()=>({
   async prepare(q) { return {status:"ready",requestId:q.requestId,usable:true,observedAt:new Date(now).toISOString(),
    policy:{...binding,schemaVersion:1,policyReceiptId:"prepared-policy",captureStreamId:q.captureStreamId,bindingRevision:"binding-v1",
     settingsVersion:"settings-v2",capture:{...settings.capture,cadenceMs:60000},policyHash:"b".repeat(64),
     issuedAt:new Date(now).toISOString(),validUntil:new Date(now+300000).toISOString()}}; },
   cancelPending(){},
  }),
  createLocks:()=>({tryAcquire:async()=>({release(){}})}),
 },{requirePlanPolicy:true});
 f.camera.capture=async()=>{frames++;throw Error();};
 assert.equal(await f.controller.prepare(),true);
 assert.equal(await f.controller.chooseFolder(),true);
 assert.equal(await f.controller.prepareCamera(),true);
 const starting=f.controller.start(), start=await startEntered.promise;
 assert.equal(frames,0);
 assert.equal(f.controller.getSnapshot().producer.phase,"acquiring");
 assert.deepEqual(start.binding,binding);
 assert.equal(start.accountId,"account");
 assert.equal(start.policyReceiptId,"prepared-policy");
 assert.equal(start.settingsVersion,"settings-v2");
 assert.equal(start.cadenceMs,60000);
 assert.equal(start.reading.capturedAt,new Date(now+1000).toISOString());
 assert.equal(Object.hasOwn(start,"folderId"),false);
 f.auth.set({...f.auth.state,phase:"signed_out",session:null});
 assert.equal(f.camera.getState().status,"idle");
 assert.equal(closed,0);
 startCommit.resolve();
 const stopped=await stopEntered.promise;
 assert.equal(await starting,false);
 assert.deepEqual(stopped.record,start);
 assert.equal(stopped.endpoint.reason,"workspace_changed");
 assert.equal(stopped.endpoint.captureEnabled,false);
 assert.equal(stopped.endpoint.reading.generation,start.reading.generation);
 assert.equal(stopped.endpoint.reading.clockSyncId,"clock-receipt");
 assert.equal(closed,0);
 stopCommit.resolve(); await turn();
 assert.equal(closed,1);
 assert.equal(frames,0);
 assert.deepEqual(f.calls.enqueues,[]);
 assert.equal(f.controller.getSnapshot().visible,false);
 f.controller.destroy();
});

test("explicit STOP invalidates START while folder permission is still pending", async () => {
 const f=fixture();
 assert.equal(await f.controller.prepare(),true);
 assert.equal(await f.controller.chooseFolder(),true);
 assert.equal(await f.controller.prepareCamera(),true);
 const permission=deferred();
 f.folder.queryPermission=()=>permission.promise;
 const oldStart=f.controller.start();
 f.controller.stop();
 assert.equal(await f.controller.prepareCamera(),true);
 permission.resolve("granted");
 assert.equal(await oldStart,false);
 assert.equal(f.producer.run,undefined);
 assert.equal(await f.controller.start(),true);
 f.controller.destroy();
});

test("folder permission revoked while START commits prevents the first frame and records STOP", async () => {
 const startEntered=deferred(), startCommit=deferred(), stopped=deferred();
 let frames=0;
 const f=fixture({createProducer:ports=>new StudyCaptureProducer(ports), createTime:calibratedTime,
  openPlans:async()=>({
   start(record) { startEntered.resolve(record); return startCommit.promise; },
   async stop(record, endpoint) { stopped.resolve({record,endpoint}); },
   close() {},
  }),
  createLocks:()=>({tryAcquire:async()=>({release(){}})}),
 });
 f.camera.capture=async()=>{frames++;throw Error();};
 assert.equal(await f.controller.prepare(),true);
 assert.equal(await f.controller.chooseFolder(),true);
 assert.equal(await f.controller.prepareCamera(),true);
 const starting=f.controller.start(), start=await startEntered.promise;
 f.setPermission("denied");
 startCommit.resolve();
 assert.equal(await starting,false);
 const stop=await stopped.promise;
 assert.deepEqual(stop.record,start);
 assert.equal(stop.endpoint.reason,"permission_required");
 assert.equal(stop.endpoint.captureEnabled,false);
 assert.equal(frames,0);
 assert.deepEqual(f.calls.enqueues,[]);
 assert.equal(f.controller.getSnapshot().folder,"permission_required");
 assert.equal(f.camera.getState().status,"idle");
 f.controller.destroy();
});

test("only the confirmed live folder can be cleaned offline, without restoring capture authority",async()=>{
 const original=Object.getOwnPropertyDescriptor(globalThis,"navigator");
 const network={onLine:true};
 Object.defineProperty(globalThis,"navigator",{configurable:true,value:network});
 let cleanup, normalPorts, offlinePorts, wall=now;
 const f=fixture({
  createStore:ports=>{
   if(!normalPorts)normalPorts=ports;else offlinePorts=ports;
   return{cleanup:async()=>{if(!ports.currentOwner())throw Error("unauthorized");return ports.index.list();}};
  },
  maintenance:store=>{cleanup=store.cleanup;return{run:store.cleanup,stop(){}};},
 });
 f.runtime.timer.now=()=>wall;
 try{
  assert.equal(await f.controller.prepare(),true);
  assert.equal(await f.controller.chooseFolder(),true);
  const folder=f.calls.remember[0];
  const storedFolder={...folder,handle:{...folder.handle,isSameEntry:async other=>other===folder.handle}};
  f.photoIndex.getFolder=async id=>id===folder.folderId?storedFolder:null;
  const old={folderId:folder.folderId,storedAt:new Date(now-1).toISOString()};
  const unmanaged={folderId:"other-folder",storedAt:old.storedAt};
  const later={folderId:folder.folderId,storedAt:new Date(now+1).toISOString()};
  f.photoIndex.list=async()=>[old,unmanaged,later,{folderId:folder.folderId,storedAt:null}];
  network.onLine=false;
  f.host.set({...f.host.state,phase:"disconnected",connection:null});
  f.controller.setAvailable(false);
  assert.deepEqual(await cleanup(),[old]);
  assert.equal(normalPorts.currentOwner(),null);
  assert.equal(await offlinePorts.index.getFolder(folder.folderId),storedFolder);
  assert.equal(await offlinePorts.index.getFolder("other-folder"),null);
  assert.equal(await offlinePorts.authorizeRequest({}),false);
  assert.equal(await f.controller.start(),false);
  const flushes=f.calls.flush.length;await f.controller.flush();assert.equal(f.calls.flush.length,flushes);
  f.advance(300000);
  assert.deepEqual(await cleanup(),[old]);
  assert.equal(await f.controller.start(),false);
  wall=Date.parse(f.auth.state.session.expiresAt);
  await assert.rejects(cleanup(),/unauthorized/);
  wall=now;
  await assert.rejects(cleanup(),/unauthorized/);
  f.auth.set({...f.auth.state,phase:"signed_out",session:null});
  await assert.rejects(cleanup(),/unauthorized/);
  const cold=fixture({}, {available:false});
  try{assert.equal(await cold.controller.prepare(),false);assert.equal(cold.calls.photos,0);}
  finally{cold.controller.destroy();}
 }finally{
  f.controller.destroy();
  if(original)Object.defineProperty(globalThis,"navigator",original);else delete globalThis.navigator;
 }
});

test("pagehide before going offline preserves only the confirmed cleanup scope",async()=>{
 const network={onLine:true};
 const browserDocument=Object.assign(new globalThis.EventTarget(),{visibilityState:"visible"});
 const browserWindow=new globalThis.EventTarget();
 const environment={navigator:network,document:browserDocument,window:browserWindow};
 const originals=Object.keys(environment).map(key=>[key,Object.getOwnPropertyDescriptor(globalThis,key)]);
 for(const [key,value] of Object.entries(environment))Object.defineProperty(globalThis,key,{configurable:true,value});
 let cleanup, offlinePorts;
 const f=fixture({
  createStore:ports=>{
   if(!f.calls.storePorts)f.calls.storePorts=ports;else offlinePorts=ports;
   return{cleanup:async()=>{if(!ports.currentOwner())throw Error("unauthorized");return ports.index.list();}};
  },
  maintenance:store=>{cleanup=store.cleanup;return{run:store.cleanup,stop(){}};},
 },{available:undefined});
 try{
  assert.equal(await f.controller.prepare(),true);
  assert.equal(await f.controller.chooseFolder(),true);
  const folder=f.calls.remember[0];
  const previous={folderId:folder.folderId,storedAt:new Date(now-1).toISOString()};
  f.photoIndex.list=async()=>[previous];

  browserWindow.dispatchEvent(new globalThis.Event("pagehide"));
  f.host.set({...f.host.state,phase:"disconnected",connection:null});
  browserDocument.visibilityState="hidden";
  browserDocument.dispatchEvent(new globalThis.Event("visibilitychange"));
  network.onLine=false;
  browserWindow.dispatchEvent(new globalThis.Event("offline"));
  browserDocument.visibilityState="visible";
  browserDocument.dispatchEvent(new globalThis.Event("visibilitychange"));
  browserWindow.dispatchEvent(new globalThis.Event("pageshow"));

  assert.deepEqual(await cleanup(),[previous]);
  assert.equal(f.calls.storePorts.currentOwner(),null);
  assert.equal(await offlinePorts.authorizeRequest({}),false);
  assert.equal(await f.controller.start(),false);
  const flushes=f.calls.flush.length;
  await f.controller.flush();
  assert.equal(f.calls.flush.length,flushes);
  f.auth.set({...f.auth.state,phase:"signed_out",session:null});
  await assert.rejects(cleanup(),/unauthorized/);
 }finally{
  f.controller.destroy();
  for(const [key,descriptor] of originals){
   if(descriptor)Object.defineProperty(globalThis,key,descriptor);else delete globalThis[key];
  }
 }
});

test("offline cleanup loses its confirmed owner after switching student or registered device",async()=>{
 const original=Object.getOwnPropertyDescriptor(globalThis,"navigator");
 const otherStudent={...member,membershipId:"other-membership",studentId:"other-student"};
 const changes=[
  {selectedMembershipId:otherStudent.membershipId},
  {phase:"connected",connection:{...connection,deviceId:"other-device"}},
  {phase:"connected",connection:{...connection,registrationRevision:2}},
  {issue:"registration_revoked"},
 ];
 try{
  for(const change of changes){
   const network={onLine:true};
   Object.defineProperty(globalThis,"navigator",{configurable:true,value:network});
   let cleanup;
   const f=fixture({
    createStore:createLocalPhotoStore,
    maintenance:store=>{cleanup=store.cleanup;return{run:store.cleanup,stop(){}};},
   });
   try{
    const memberships=[member,otherStudent];
    f.auth.set({...f.auth.state,session:{...f.auth.state.session,memberships}});
    f.host.set({...f.host.state,memberships});
    assert.equal(await f.controller.prepare(),true);
    assert.equal(await f.controller.chooseFolder(),true);
    network.onLine=false;
    f.host.set({...f.host.state,phase:"disconnected",connection:null});
    f.controller.setAvailable(false);
    assert.deepEqual(await cleanup(),[]);
    const disconnected=f.host.state;
    f.host.set({...disconnected,...change});
    await assert.rejects(cleanup(),/unauthorized/);
    f.host.set(disconnected);
    await assert.rejects(cleanup(),/unauthorized/);
   }finally{f.controller.destroy();}
  }
 }finally{
  if(original)Object.defineProperty(globalThis,"navigator",original);else delete globalThis.navigator;
 }
});

test("offline cleanup requires the remembered folder and its current readwrite permission",async()=>{
 const original=Object.getOwnPropertyDescriptor(globalThis,"navigator");
 const network={onLine:true};
 Object.defineProperty(globalThis,"navigator",{configurable:true,value:network});
 let cleanup, folder, row, fileReads=0, removals=0, permissionReads=0;
 const f=fixture({
  createStore:createLocalPhotoStore,
  createLocks:()=>({tryAcquire:async()=>({release(){}})}),
  maintenance:store=>{cleanup=store.cleanup;return{run:store.cleanup,stop(){}};},
 });
 const queryPermission=f.folder.queryPermission;
 f.folder.queryPermission=options=>{assert.deepEqual(options,{mode:"readwrite"});permissionReads++;return queryPermission(options);};
 f.folder.getFileHandle=async()=>{fileReads++;throw Error("unexpected file access");};
 f.folder.removeEntry=async()=>{removals++;};
 f.photoIndex.getFolder=async id=>folder?.folderId===id?folder:null;
 f.photoIndex.list=async()=>row?[row]:[];
 f.photoIndex.get=async()=>row;
 f.photoIndex.put=async next=>{row=next;return true;};
 try{
  assert.equal(await f.controller.prepare(),true);
  assert.equal(await f.controller.chooseFolder(),true);
  const verified=f.calls.remember[0], {local}=await producedFixture();
  const startedAt=new Date(now-7*86400000).toISOString();
  row={revision:1,storedAt:startedAt,sessionId:binding.sessionId,folderId:verified.folderId,
   fileName:`rhv-${"b".repeat(64)}.jpg`,policy:settings.storage,lastFailure:null,
   ref:{...local.ref,capturedAt:startedAt,retentionAnchor:{...local.ref.retentionAnchor,startedAt},
    localExpiresAt:new Date(now).toISOString(),lastConfirmedAt:startedAt}};
  network.onLine=false;
  f.host.set({...f.host.state,phase:"disconnected",connection:null});
  f.controller.setAvailable(false);
  const failed=[{evidenceId:local.ref.evidenceId,status:"failed",reason:"permission_required"}];
  const priorPermissionReads=permissionReads;
  assert.deepEqual(await cleanup(),failed);
  assert.equal(permissionReads,priorPermissionReads);
  folder=verified;
  f.setPermission("denied");
  assert.deepEqual(await cleanup(),failed);
  assert.equal(permissionReads,priorPermissionReads+1);
  assert.equal(fileReads,0);
  assert.equal(removals,0);
  assert.equal(row.ref.localState,"permission_required");
 }finally{
  f.controller.destroy();
  if(original)Object.defineProperty(globalThis,"navigator",original);else delete globalThis.navigator;
 }
});

test("evidence ACK and periodic work share one live scope while label delivery remains independent", async () => {
 const signals=[], storage=new Map();
 const pendingKey="rhv.student-evidence.pending.v1";
 const f=fixture({
  createEvidenceTransport:()=>({
   poll:async(_owner,signal)=>{
    signals.push(signal);
    return new Promise(resolve=>signal.addEventListener("abort",()=>resolve([]),{once:true}));
   },
   register:async()=>{throw Error("unexpected_reference");}, receipt:async()=>null,
   upload:async()=>{throw Error("unexpected_upload");}, cancelPending(){},
  }),
  evidenceStorage:{getItem:key=>storage.get(key)??null,setItem:(key,value)=>storage.set(key,value),removeItem:key=>storage.delete(key)},
 },{deliverEvidence:true});
 try {
  assert.equal(await f.controller.prepare(),true);
  assert.equal(f.controller.getSnapshot().protocol.phase,"ready");
  assert.equal(f.calls.camera,0);
  assert.equal(f.calls.choose,0);
  assert.equal(await f.controller.chooseFolder(),true);
  await turn();
  assert.equal(signals.length,1);
  const scope=f.controller.captureDeliveryScope(), grant=scope.currentGrant();
  const receipt={associationStatus:"matched",submission:{imageRef:{evidenceId:"evidence"}}};
  f.calls.dispatcherOptions.onCaptureAcknowledged({kind:"capture",grant,receipt});
  f.advance(settings.delivery.pollMs);
  await turn();
  assert.equal(signals.length,1);
  const prior=f.calls.flush.length;
  await f.controller.flush();
  assert.equal(f.calls.flush.length,prior+1);
  f.setBinding(null);
  assert.equal(scope.signal.aborted,true);
  assert.equal(signals[0].aborted,true);
  await turn();
  f.controller.stop();
  const next=f.controller.captureDeliveryScope().currentGrant();
  f.calls.dispatcherOptions.onCaptureAcknowledged({kind:"capture",grant:next,receipt});
  await turn();
  assert.equal(signals.length,2);
  storage.set(pendingKey,"pending-test-record");
  f.controller.setAvailable(false);
  assert.equal(signals[1].aborted,true);
  assert.equal(storage.has(pendingKey),true);
  f.advance(settings.delivery.pollMs);
  await turn();
  assert.equal(signals.length,2);
  f.auth.set({...f.auth.state,phase:"signed_out",session:null});
  assert.equal(storage.has(pendingKey),false);
 } finally { f.controller.destroy(); }
});

test("evidence refresh checks folder permission and session expiry without asking for access", async () => {
 let polls=0, prompts=0;
 const f=fixture({
  createEvidenceTransport:()=>({
   poll:async()=>{polls++;return [];}, register:async()=>{throw Error("unexpected_reference");},
   receipt:async()=>null,upload:async()=>{throw Error("unexpected_upload");},cancelPending(){},
  }),
  evidenceStorage:{getItem:()=>null,setItem(){},removeItem(){}},
 },{deliverEvidence:true});
 f.folder.requestPermission=async()=>{prompts++;return "granted";};
 try {
  await f.controller.prepare();
  await f.controller.chooseFolder();
  await turn();
  assert.equal(polls,1);
  f.controller.stop();
  f.advance(15_000);
  await turn();
  assert.equal(polls,2);
  assert.equal(await f.calls.storePorts.authorizeRequest({}),false);
  f.setPermission("denied");
  f.advance(15_000);
  await turn();
  assert.equal(polls,2);
  assert.equal(f.controller.getSnapshot().folder,"permission_required");
  assert.equal(prompts,0);
  f.setPermission("granted");
  await f.controller.grantFolderPermission();
  await turn();
  assert.equal(prompts,1);
  assert.equal(polls,3);
  f.auth.state={...f.auth.state,session:{...f.auth.state.session,expiresAt:new Date(now).toISOString()}};
  f.advance(15_000);
  await turn();
  assert.equal(polls,3);
 } finally { f.controller.destroy(); }
});

test("idle evidence polls and whole-index scans have separate limits and reconnect wakes promptly", async () => {
 let polls=0, scans=0, outboxLists=0;
 const f=fixture({
  createEvidenceTransport:()=>({
   poll:async()=>{polls++;return [];}, register:async()=>{throw Error("unexpected_reference");},
   receipt:async()=>null,upload:async()=>{throw Error("unexpected_upload");},cancelPending(){},
  }),
  evidenceStorage:{getItem:()=>null,setItem(){},removeItem(){}},
 },{deliverEvidence:true});
 f.photoIndex.list=async()=>{scans++;return [];};
 f.delivery.list=async()=>{outboxLists++;return [];};
 try {
  await f.controller.prepare();
  await f.controller.chooseFolder();
  await turn();
  f.controller.stop();
  const before=[scans,outboxLists];
  for(let second=0;second<14;second++){ f.advance(1000); await turn(); }
  assert.equal(polls,1);
  assert.deepEqual([scans,outboxLists],before);
  f.advance(1000);
  await turn();
  assert.equal(polls,2);
  assert.deepEqual([scans,outboxLists],before);
  f.advance(45_000);
  await turn();
  assert.equal(polls,3);
  assert.deepEqual([scans,outboxLists],before.map(n=>n+1));
  f.controller.setAvailable(false);
  f.advance(1000);
  await turn();
  assert.equal(polls,3);
  f.controller.setAvailable(true);
  await turn();
  assert.equal(polls,4);
  assert.deepEqual([scans,outboxLists],before.map(n=>n+1));
  const grant=f.controller.captureDeliveryScope().currentGrant();
  const receipt={associationStatus:"matched",submission:{imageRef:{evidenceId:"evidence"}}};
  f.calls.dispatcherOptions.onCaptureAcknowledged({kind:"capture",grant,receipt});
  await turn();
  assert.deepEqual([scans,outboxLists],before.map(n=>n+1));
  f.advance(4000);
  await turn();
  assert.equal(polls,4);
  assert.deepEqual([scans,outboxLists],before.map(n=>n+2));
 } finally { f.controller.destroy(); }
});

test("same login and device recover only a pending receipt after auth revalidation with folder access denied", async () => {
 const { local: { ref } } = await producedFixture();
 const pendingKey = "rhv.student-evidence.pending.v1";
 const storage = new Map(), calls = [];
 const request = {
  schemaVersion: 1, facilityId: ref.facilityId, studentId: ref.studentId, deviceId: ref.deviceId,
  captureId: ref.captureId, evidenceId: ref.evidenceId, expectedHash: ref.contentHash, capturedAt: ref.capturedAt,
  captureTimeTrust: ref.captureTimeTrust, mimeType: ref.mimeType, byteSize: ref.byteSize,
  requestId: "request", requesterScope: { kind: "service_job", facilityId: ref.facilityId, studentId: ref.studentId, jobId: "selection" },
  purpose: "report_evidence", targetRef: { kind: "report", reportId: "report", revision: 1 },
  requestedAt: ref.capturedAt, expiresAt: new Date(now + 60_000).toISOString(), status: "waiting_device", assetId: null,
 };
 const f = fixture({
  createEvidenceTransport: () => ({
   register: async () => { calls.push("register"); },
   poll: async () => { calls.push("poll"); return []; },
   upload: async () => { calls.push("upload"); },
   receipt: async selected => {
    calls.push("receipt");
    assert.deepEqual(selected, request);
    return { requestId: selected.requestId, assetId: "asset", contentHash: ref.contentHash,
      storedAt: ref.capturedAt, serverExpiresAt: ref.localExpiresAt };
   },
   cancelPending() {},
  }),
  evidenceStorage: { getItem: key => storage.get(key) ?? null, setItem: (key, value) => storage.set(key, value),
   removeItem: key => storage.delete(key) },
 }, { deliverEvidence: true });
 try {
  assert.equal(await f.controller.prepare(), true);
  assert.equal(await f.controller.chooseFolder(), true);
  await turn();
  calls.length = 0;
  const auth = f.auth.state, host = f.host.state;
  const scope = f.controller.captureDeliveryScope();
  const sessionScope = JSON.stringify([owner.accountId, auth.session.authenticatedAt, member.membershipId, owner.facilityId, owner.studentId]);
  storage.set(pendingKey, JSON.stringify({ scope: sessionScope, accountId: owner.accountId, request }));
  f.controller.setAvailable(false);
  f.host.set({ ...host, phase: "disconnected", connection: null });
  f.setPermission("denied");
  f.auth.set({ ...auth, phase: "checking", session: null });
  f.controller.setAvailable(true);
  await turn();
  assert.equal(scope.signal.aborted, true);
  assert.equal(f.controller.captureDeliveryScope(), null);
  assert.equal(storage.has(pendingKey), true);
  assert.deepEqual(calls, []);
  f.auth.set(auth);
  await turn();
  assert.equal(f.controller.captureDeliveryScope(), null);
  assert.deepEqual(calls, []);
  f.host.set({ ...host, connection: { ...connection, connectionRevision: 2 } });
  await turn();
  assert.equal(f.controller.getSnapshot().folder, "permission_required");
  assert.deepEqual(calls, ["receipt"]);
  assert.equal(storage.has(pendingKey), false);
 } finally { f.controller.destroy(); }
});

test("plan-only remount restores a prior STOP on confirmed reconnect without preparing a camera", async () => {
 const submitted={schemaVersion:1,kind:"stop",planId:"prior-plan",...binding,captureStreamId:"prior-stream",
  bindingRevision:"prior-binding",settingsVersion:"settings",policyReceiptId:null,policyHash:null,
  samplingPolicyVersion:"sampling",analysisScheduleVersion:"schedule",cadenceMs:20000,reading:null,reason:"user_stopped",captureEnabled:false};
 const marked=[];
 const journal={start:async()=>{},stop:async()=>{},close(){},pending:async()=>marked.length?[]:[submitted],
  markQueued:async(own,event)=>marked.push({own,event})};
 const f=fixture({openPlans:async()=>journal,createTransport:()=>({plan:async()=>{},cancelPending(){}})},
  {available:false,deliverPlanEvents:true,deliverEvidence:false});
 try {
  f.setBinding(null);
  await turn();
  assert.equal(f.calls.settings,0);
  assert.deepEqual(f.calls.enqueues,[]);
  f.controller.setAvailable(true);
  await turn();
  assert.equal(f.calls.settings,1);
  assert.deepEqual(f.calls.enqueues,[{kind:"plan",owner,body:submitted}]);
  assert.deepEqual(marked,[{own:owner,event:submitted}]);
  assert.equal(f.calls.flush.at(-1).owner.accountId,owner.accountId);
  assert.equal(f.calls.choose,0);
  assert.equal(f.calls.camera,0);
  assert.equal(f.controller.getSnapshot().protocol.phase,"idle");
 } finally { f.controller.destroy(); }
});

test("prepared workspace recovers original plan events and hands off only a live grant generation", async () => {
 const submitted={schemaVersion:1,kind:"stop",planId:"prior-plan",...binding,captureStreamId:"prior-stream",
  bindingRevision:"prior-binding",settingsVersion:"settings",policyReceiptId:null,policyHash:null,
  samplingPolicyVersion:"sampling",analysisScheduleVersion:"schedule",cadenceMs:20000,reading:null,reason:"user_stopped",captureEnabled:false};
 const enqueued=[],seen=[];
 const journal={start:async()=>{},stop:async()=>{},close(){},
  pending:async own=>{assert.deepEqual(own,owner);return enqueued.length?[]:[submitted];},
  markQueued:async(own,event)=>{assert.deepEqual(own,owner);assert.deepEqual(event,submitted);enqueued.push(event);}};
 const f=fixture({openPlans:async()=>journal,createTransport:()=>({plan:async()=>{},cancelPending(){}})},
  {deliverPlanEvents:true,onCaptureAcknowledged:(event,scope)=>seen.push({event,scope})});
 assert.equal(await f.controller.prepare(),true);
 assert.deepEqual(f.calls.enqueues,[{kind:"plan",owner,body:submitted}]);
 assert.deepEqual(enqueued,[submitted]);
 const scope=f.controller.captureDeliveryScope(),grant=scope.currentGrant();
 assert.deepEqual(grant.owner,owner);
 f.calls.dispatcherOptions.onCaptureAcknowledged({kind:"capture",grant,receipt:{fixture:true}});
 assert.equal(seen.length,1);
 f.setBinding(null);
 assert.equal(scope.signal.aborted,true);
 assert.equal(scope.currentGrant(),null);
 f.calls.dispatcherOptions.onCaptureAcknowledged({kind:"capture",grant,receipt:{fixture:true}});
 assert.equal(seen.length,1);
 const next=f.controller.captureDeliveryScope();
 assert.notEqual(next.currentGrant().epoch,grant.epoch);
 f.controller.destroy();
 assert.equal(next.signal.aborted,true);
});

test("remote review: automatic interval restoration prepares recovery without camera or model preparation", {timeout:5_000}, async t => {
  const idb = createDeliveryIdbFixture();
  const runtime = intervalRuntime(idb);
  const entered = deferred(), release = deferred(), recovery = deferred();
  let prepares = 0, modelPrepares = 0;
  const original = runtime.createIntervalTransport();
  runtime.createIntervalTransport = () => ({
    ...original,
    async prepare(request) {
      prepares++;
      entered.resolve();
      await release.promise;
      return original.prepare(request);
    },
  });
  runtime.createBehaviorModel=()=>({getSnapshot:()=>({phase:"idle",model:null,issue:"model_unconfigured"}),subscribe:()=>()=>{},prepare:async()=>{modelPrepares++;return false;},analyze:async()=>{throw Error("unexpected_inference");},stop(){},destroy(){}});
  const f = fixture(runtime, {intervalSync:true});
  const unsubscribe = f.controller.subscribe(() => {
    const interval = f.controller.getSnapshot().interval;
    if (interval && (interval.phase === "ready" || interval.phase === "blocked")) recovery.resolve(interval);
  });
  t.after(async () => {
    release.resolve();
    unsubscribe();
    f.controller.destroy();
    await turn();
  });

  f.host.set({...f.host.state});
  await entered.promise;
  assert.equal(f.controller.getSnapshot().interval.phase, "preparing");
  release.resolve();
  const restored = await recovery.promise;
  assert.equal(restored.phase, "ready", restored.issue ?? undefined);
  assert.equal(prepares, 1, "authorized automatic restoration must initialize interval recovery");
  assert.equal(modelPrepares, 0);
  assert.equal(f.calls.camera, 0);
  assert.equal(f.calls.choose, 0);
  assert.equal(f.controller.getSnapshot().canCapture, false);
});

test("remote review: explicit preparation joining automatic interval recovery still prepares capture protocol", async () => {
  const idb=createDeliveryIdbFixture(),runtime=intervalRuntime(idb),original=runtime.createIntervalTransport();
  const entered=deferred(),release=deferred();let prepares=0;
  runtime.createIntervalTransport=()=>({...original,prepare:async q=>{if(++prepares===1){entered.resolve();await release.promise;}return original.prepare(q);}});
  const f=fixture(runtime,{intervalSync:true});
  try {
    f.host.set({...f.host.state});await entered.promise;
    const explicit=f.controller.prepare();release.resolve();assert.equal(await explicit,true);
    assert.equal(f.protocol.getSnapshot().phase,"ready");
    assert.equal(f.calls.camera,0);assert.equal(f.calls.choose,0);
  } finally {release.resolve();f.controller.destroy();await turn();}
});

function lifecycleProducer(f, { proof, drain } = {}) {
 let lifecycle = null, settlement = Promise.resolve(), stopped = true;
 const start = f.producer.start;
 f.producer.start = async (run, plan) => {
  lifecycle = plan; stopped = false;
  await plan.recordStart({ capturedAt:new Date(now+1_000).toISOString(), clockSyncId:"clock-receipt", clockUncertaintyMs:1, generation:"generation", observedMonotonicMs:100 });
  return start(run);
 };
 const stop = f.producer.stop;
 f.producer.stop = () => {
  if(lifecycle && !stopped){stopped=true;settlement=lifecycle.recordStop({capturedAt:new Date(now+21_000).toISOString(),clockSyncId:"clock-receipt",clockUncertaintyMs:1,generation:"generation",observedMonotonicMs:20_100},"user_stopped",true);}
  stop();
 };
 f.producer.whenPlanSettled = () => settlement;
 if(proof) f.producer.settledThrough = proof;
 if(drain) f.producer.whenWorkSettled = () => drain.promise;
}
function recordingIntervalRuntime(idb, calls) {
 const runtime=intervalRuntime(idb), transport=runtime.createIntervalTransport();
 runtime.createTime=calibratedTime;runtime.createLocks=()=>({tryAcquire:async()=>({release(){}})});
 runtime.createIntervalTransport=()=>({...transport,async sync(submission){
  calls.push(structuredClone(submission));
  const batch=submission.batch;
  return{schemaVersion:1,batch:{status:"accepted",receipt:{schemaVersion:1,batchId:batch.batchId,intervalId:batch.intervalId,revision:batch.revision,contentHash:await studyHash(batch),receivedAt:new Date(now+30_000).toISOString()}},recentState:submission.recentState?{status:"accepted",receipt:{schemaVersion:1,snapshotId:submission.recentState.snapshotId,contentHash:await studyHash(submission.recentState),receivedAt:new Date(now+30_000).toISOString()}}:{status:"not_provided"}};
 }});
 return runtime;
}
test("interval workspace forwards the producer watermark and waits for real work after STOP journal settlement",async()=>{
 const idb=createDeliveryIdbFixture(),sends=[],drain=deferred(),proofs=[],f=fixture(recordingIntervalRuntime(idb,sends),{intervalSync:true});let settled=false;
 lifecycleProducer(f,{drain,proof:(planId,cutoff)=>{proofs.push({planId,cutoff});return settled;}});
 try{
  assert.equal(await f.controller.prepare(),true);assert.equal(await f.controller.chooseFolder(),true);assert.equal(await f.controller.prepareCamera(),true);assert.equal(await f.controller.start(),true);
  f.controller.stop();await f.producer.whenPlanSettled();await turn();assert.equal(sends.length,0,"STOP journal settlement alone cannot seal while file/consume is still draining");assert.equal(proofs.length,0);
  settled=true;drain.resolve();for(let i=0;i<2_000&&f.controller.getSnapshot().interval.acknowledged!==1;i++)await turn();
  await f.controller.flush();
  assert.equal(sends.length,1);assert.deepEqual(proofs.at(-1),{planId:f.producer.run.slotIdPrefix,cutoff:new Date(now+21_000).toISOString()});
  assert.deepEqual(sends[0].batch.window,{start:new Date(now+1_000).toISOString(),end:new Date(now+21_000).toISOString()});
  assert.equal(f.controller.getSnapshot().interval.phase,"ready");assert.equal(f.controller.getSnapshot().interval.acknowledged,1);
 }finally{drain.resolve();f.controller.destroy();await turn();}
});
test("interval workspace fails closed when a custom producer cannot attest its scheduled prefix",async()=>{
 const idb=createDeliveryIdbFixture(),sends=[],f=fixture(recordingIntervalRuntime(idb,sends),{intervalSync:true});
 lifecycleProducer(f);
 try{
  assert.equal(await f.controller.prepare(),true);assert.equal(await f.controller.chooseFolder(),true);assert.equal(await f.controller.prepareCamera(),true);assert.equal(await f.controller.start(),true);
  f.controller.stop();await f.producer.whenPlanSettled();for(let i=0;i<200;i++)await turn();
  await f.controller.flush();
  assert.equal(sends.length,0);assert.equal(idb.rows.get("documents").size>0,true);assert.equal(f.controller.getSnapshot().interval.phase,"ready");
 }finally{f.controller.destroy();await turn();}
});
test("interval logout drains the original producer before final local seal and closes its detail/journal stores without sending",{timeout:5_000},async t=>{
 for(const delayFinalSeal of [false,true])await t.test(delayFinalSeal?"delayed terminal persistence":"normal terminal persistence",async()=>{
  const idb=createDeliveryIdbFixture(),sends=[],drain=deferred(),sealEntered=deferred(),persistSeal=deferred();
  const detailCloseCompleted=deferred(),planCloseCompleted=deferred(),runtime=recordingIntervalRuntime(idb,sends);
  let detailsClosed=0,plansClosed=0,settled=false;
  const openDetails=runtime.openStudyDetails,openPlans=runtime.openPlans;
  runtime.openStudyDetails=async name=>{
   const store=await openDetails(name),close=store.close.bind(store),put=store.putDocument.bind(store);
   store.putDocument=async(...args)=>{
    if(delayFinalSeal&&args[1]==="interval-outbox"){sealEntered.resolve();await persistSeal.promise;}
    return put(...args);
   };
   store.close=()=>{close();detailsClosed++;detailCloseCompleted.resolve();};
   return store;
  };
  runtime.openPlans=async()=>{
   const store=await openPlans(),close=store.close.bind(store);
   store.close=()=>{close();plansClosed++;planCloseCompleted.resolve();};
   return store;
  };
  const f=fixture(runtime,{intervalSync:true});lifecycleProducer(f,{drain,proof:()=>settled});
  try{
   assert.equal(await f.controller.prepare(),true);assert.equal(await f.controller.chooseFolder(),true);assert.equal(await f.controller.prepareCamera(),true);assert.equal(await f.controller.start(),true);
   f.auth.set({...f.auth.state,phase:"signed_out",session:null});await f.producer.whenPlanSettled();await turn();
   assert.equal(detailsClosed,0);assert.equal(plansClosed,0);assert.equal(sends.length,0);assert.equal(f.controller.getSnapshot().visible,false);
   settled=true;drain.resolve();
   if(delayFinalSeal){
    await sealEntered.promise;
    assert.equal(detailsClosed,0,"details must remain open until the terminal outbox write completes");
    assert.equal(plansClosed,0,"the plan journal must remain open until the terminal outbox write completes");
    assert.equal(sends.length,0);persistSeal.resolve();
   }
   // IDB and WebCrypto completion are independent of the number of setImmediate turns.
   await Promise.all([detailCloseCompleted.promise,planCloseCompleted.promise]);
   assert.equal(detailsClosed,1);assert.equal(plansClosed,1);assert.equal(sends.length,0);
   assert.ok([...idb.rows.get("documents").values()].some(row=>row.namespace==="interval-outbox"),"the old owner retains its unsent terminal partial");
  }finally{persistSeal.resolve();drain.resolve();f.controller.destroy();await turn();}
 });
});


test("interval photo runtime requires real folder/owner authority and drains before closing journal/index",async()=>{
 const idb=createDeliveryIdbFixture(),busy=deferred();let journalClosed=0,cancelled=0,photoOptions,selected=true;const journal={get:async()=>null,put:async()=>{},pending:async()=>[],close(){journalClosed++;}};
 const runtime={...intervalRuntime(idb),openIntervalEvidenceJournal:async name=>{assert.match(name,/^rhv-interval-evidence-v1-/);return journal;},createIntervalEvidenceTransport:()=>({cancelPending(){}}),createIntervalEvidenceCoordinator:options=>{photoOptions=options;return {resumePending:async()=>busy.promise,afterAcknowledged:async()=>[],cancelPending(){cancelled++;},authorizeSelection:async()=>selected&&photoOptions.currentGrant()!==null};}};
 const f=fixture(runtime,{intervalSync:true});try{
  assert.equal(await f.controller.prepare(),true);await turn();assert.ok(photoOptions);assert.equal(await f.calls.storePorts.authorizeSelection({}),false);
  await f.controller.chooseFolder();assert.equal(await f.calls.storePorts.authorizeSelection({}),true);selected=false;assert.equal(await f.calls.storePorts.authorizeSelection({}),false);selected=true;
  f.setPermission("denied");assert.equal(await f.calls.storePorts.authorizeSelection({}),false);f.setPermission("granted");
  const oldPorts=f.calls.storePorts;f.producer.whenPlanSettled=async()=>{throw Error("STOP drain failed");};f.auth.set({phase:"signed_out",session:null});await turn();assert.equal(await oldPorts.authorizeSelection({}),false);assert.ok(cancelled>0);assert.equal(journalClosed,0);assert.equal(f.calls.closedPhotos,0);
  busy.resolve([]);for(let i=0;i<8&&journalClosed===0;i++)await turn();assert.equal(journalClosed,1);assert.equal(f.calls.closedPhotos,1);
 }finally{busy.resolve([]);f.controller.destroy();await turn();}
});
test("interval photo journal or factory failure is visible but never blocks summary preparation",async()=>{
 for(const factoryFailure of [false,true]){const idb=createDeliveryIdbFixture();let closed=0;const f=fixture({...intervalRuntime(idb),openIntervalEvidenceJournal:async()=>{if(!factoryFailure)throw Error("journal blocked");return {get:async()=>null,put:async()=>{},pending:async()=>[],close(){closed++;}};},createIntervalEvidenceTransport:()=>{throw Error("photo factory unavailable");}},{intervalSync:true});
  try{assert.equal(await f.controller.prepare(),true);assert.equal(f.controller.getSnapshot().interval.phase,"ready");assert.equal(f.controller.getSnapshot().interval.photos.phase,"failed");assert.equal(f.controller.getSnapshot().interval.photos.issue,"interval_evidence_storage_unavailable");assert.deepEqual(f.calls.enqueues,[]);if(factoryFailure)assert.equal(closed,1);}finally{f.controller.destroy();await turn();}}
});


test("rebased logout waits for both the real producer work barrier and photo pass even after STOP journal failure",async()=>{
 const idb=createDeliveryIdbFixture(),producerDrain=deferred(),photoDrain=deferred();let journalClosed=0,cancelled=0;
 const f=fixture({...intervalRuntime(idb),openIntervalEvidenceJournal:async()=>({get:async()=>null,put:async()=>{},pending:async()=>[],close(){journalClosed++;}}),createIntervalEvidenceTransport:()=>({cancelPending(){}}),createIntervalEvidenceCoordinator:()=>({resumePending:async()=>photoDrain.promise,afterAcknowledged:async()=>[],cancelPending(){cancelled++;},authorizeSelection:async()=>false})},{intervalSync:true});
 try{
  assert.equal(await f.controller.prepare(),true);await turn();f.producer.whenPlanSettled=async()=>{throw Error("STOP journal failed");};f.producer.whenWorkSettled=()=>producerDrain.promise;
  f.auth.set({phase:"signed_out",session:null});await turn();assert.ok(cancelled>0);assert.equal(journalClosed,0);assert.equal(f.calls.closedPhotos,0);
  photoDrain.resolve([]);for(let i=0;i<8;i++)await turn();assert.equal(journalClosed,0,"photo settlement cannot skip the original producer file/consume barrier");assert.equal(f.calls.closedPhotos,0);
  producerDrain.resolve();for(let i=0;i<100&&journalClosed===0;i++)await turn();assert.equal(journalClosed,1);assert.equal(f.calls.closedPhotos,1);assert.deepEqual(f.calls.enqueues,[]);
 }finally{photoDrain.resolve([]);producerDrain.resolve();f.controller.destroy();await turn();}
});

test("product capture resumes its owned study after a fresh connection without prompting again", async () => {
 const f=fixture({}, {automaticCapture:true});
 try {
  f.setBinding(null);
  await turn();
  assert.equal(f.controller.isStudyStartReady(),true);
  assert.equal(f.calls.camera,0);
  assert.equal(await f.controller.prepareStudyStart(),true);
  assert.equal(f.calls.choose,1);
  f.setBinding(binding);
  await turn();
  assert.equal(f.producer.getSnapshot().phase,"running");
  f.host.set({...f.host.state,phase:"disconnected",connection:null});
  assert.equal(f.producer.getSnapshot().phase,"stopped");
  f.setStreamId("reconnected-stream");
  f.host.set({...f.host.state,phase:"connected",connection:{...connection,connectionRevision:3}});
  await turn();
  assert.equal(f.producer.getSnapshot().streamId,"reconnected-stream");
  assert.equal(f.producer.getSnapshot().phase,"running");
  assert.equal(f.calls.choose,1);
  assert.equal(f.producer.run.renewal,undefined);
  f.setBinding(null);
  f.advance(10_000);
  await turn();
  assert.equal(f.producer.getSnapshot().phase,"stopped");
 } finally { f.controller.destroy(); }
});

test("temporary settings failures restore the Start control without another student action", async () => {
 let reads=0;
 const f=fixture({
  settings:{read:async()=>++reads===1 ? {status:"retryable_error",reason:"dependency_failure"} : structuredClone(ready),cancelPending(){}},
 }, {automaticCapture:true});
 try {
  f.setBinding(null);
  await turn();
  assert.equal(f.controller.isStudyStartReady(),false);
  assert.equal(f.controller.getSnapshot().issue,"dependency_failure");
  f.advance(5_000);
  await turn();
  assert.equal(f.controller.isStudyStartReady(),true);
  assert.equal(reads,2);
  assert.equal(f.calls.camera,0);
  assert.equal(f.calls.choose,0);
 } finally { f.controller.destroy(); }
});

test("an explicitly denied camera is reopened only after browser permission is granted", async () => {
 let cameraAllowed=false, attempts=0;
 const f=fixture({
  cameraPermissionGranted:async()=>cameraAllowed,
  createCamera:()=>({ ...f.camera, start:async()=>{
   attempts++;
   if (!cameraAllowed) throw Error("permission_denied");
   await f.camera.start();
  }}),
 }, {automaticCapture:true});
 try {
  f.setBinding(null);
  await turn();
  assert.equal(await f.controller.prepareStudyStart(),true);
  f.setBinding(binding);
  await turn();
  assert.equal(f.controller.getSnapshot().issue,"permission_denied");
  f.advance(5_000);
  await turn();
  assert.equal(attempts,1);
  cameraAllowed=true;
  f.advance(5_000);
  await turn();
  assert.equal(attempts,2);
  assert.equal(f.producer.getSnapshot().phase,"running");
 } finally { f.controller.destroy(); }
});
