import test from "node:test";
import assert from "node:assert/strict";
import { createStudentCaptureSettingsTransport } from "./settings-transport.ts";
const { Response, AbortController, structuredClone } = globalThis;
const query = { schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device" };
const settings = { ...query, policyVersion:"settings-v1", capture:{version:"capture-v1",analysisScheduleVersion:"analysis-v1",cadenceMs:20000,maxLatenessMs:500,frameTimeoutMs:5000,processingTimeoutMs:10000,mimeType:"image/jpeg",targetScope:"assigned_study_place"},storage:{version:"retention-v1",retentionDays:7,maxLocalImageBytes:100000,minFreeBytes:0,maxTransferGraceMs:5000},camera:{width:640,height:480,jpegQuality:.8},clock:{maxWallJumpMs:10,frameTimingBudgetMs:10,maxUncertaintyMs:10000},delivery:{maxRecords:100,maxPayloadBytes:100000,maxAttempts:10,retryDelayMs:5000,entryTtlMs:86400000,ackRetentionMs:3600000,leaseMs:30000,pollMs:1000},maintenanceIntervalMs:3600000 };
const ready = {status:"ready",settings,observedAt:"2026-11-04T03:00:00.000Z"};
const json = (body,status=200)=>new Response(JSON.stringify(body),{status,headers:{"Content-Type":"application/json"}});
const csrf=()=>json({headerName:"X-CSRF-TOKEN",token:"fixture-token"});
const signal=()=>new AbortController().signal;
const fixture=(body,status=200)=>({fetch:async path=>path.endsWith("/csrf")?csrf():json(body,status)});
const deferred=()=>{let resolve;const promise=new Promise(r=>{resolve=r;});return {promise,resolve};};
test("settings uses actual CSRF cookie metadata route, immutable scoped result and inert construction",async()=>{
 const calls=[];const transport=createStudentCaptureSettingsTransport({fetch:async(path,init)=>{calls.push([path,init]);return path.endsWith("/csrf")?csrf():json(ready);}});
 assert.equal(calls.length,0);const result=await transport.read(query,signal());assert.deepEqual(result,ready);
 assert.equal(calls[1][0],"/api/observations/capture-settings");assert.equal(calls[1][1].credentials,"same-origin");assert.equal(calls[1][1].headers["X-CSRF-TOKEN"],"fixture-token");
 assert.deepEqual(JSON.parse(calls[1][1].body),query);assert.ok(Object.isFrozen(result.settings.capture));assert.ok(Object.isFrozen(result.settings.storage));
});
test("settings reject foreign scope, unknown keys, invalid nested policy and wrong HTTP status",async()=>{
 for(const field of ["facilityId","studentId","deviceId"]){const body=structuredClone(ready);body.settings[field]="foreign";await assert.rejects(createStudentCaptureSettingsTransport(fixture(body)).read(query,signal()),{code:"invalid_response"});}
 for(const change of [v=>{v.privatePath="secret";},v=>{v.settings.storage.retentionDays=1;},v=>{v.settings.camera.jpegQuality=2;}]){const body=structuredClone(ready);change(body);await assert.rejects(createStudentCaptureSettingsTransport(fixture(body)).read(query,signal()),{code:"invalid_response"});}
 await assert.rejects(createStudentCaptureSettingsTransport(fixture(ready,503)).read(query,signal()),{code:"invalid_response"});
});
test("settings invalid nonJSON query makes zero requests or getter invocations",async()=>{
 let calls=0,getters=0;const transport=createStudentCaptureSettingsTransport({fetch:async()=>{calls++;throw Error();}});
 const accessor={...query};Object.defineProperty(accessor,"studentId",{enumerable:true,get(){getters++;return "student";}});
 const hidden={...query};Object.defineProperty(hidden,"localPath",{value:"secret"});
 for(const bad of [null,accessor,hidden,{...query,imageBytes:"secret"}])assert.deepEqual(await transport.read(bad,signal()),{status:"rejected",reason:"invalid_payload"});
 assert.equal(calls,0);assert.equal(getters,0);
});
test("settings cancellation and abort fence delayed old response",async()=>{
 const gate=deferred();const t=createStudentCaptureSettingsTransport({fetch:async path=>path.endsWith("/csrf")?csrf():gate.promise});
 const result=t.read(query,signal());await Promise.resolve();t.cancelPending();gate.resolve(json(ready));await assert.rejects(result,{code:"aborted"});
 const abort=new AbortController();abort.abort();await assert.rejects(t.read(query,abort.signal),{code:"aborted"});
});
test("unconfigured, security and retryable outcomes stay separate without fabricated policy",async()=>{
 for(const [body,status] of [[{status:"unavailable",reason:"settings_not_configured"},503],[{status:"rejected",reason:"device_denied"},403],[{status:"retryable_error",reason:"dependency_failure"},503]])assert.deepEqual(await createStudentCaptureSettingsTransport(fixture(body,status)).read(query,signal()),body);
 assert.deepEqual(await createStudentCaptureSettingsTransport(fixture({code:"unauthenticated"},401)).read(query,signal()),{status:"rejected",reason:"unauthorized"});
 await assert.rejects(createStudentCaptureSettingsTransport(fixture({code:"csrf_rejected"},403)).read(query,signal()),{code:"csrf_rejected"});
});
