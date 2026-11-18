import assert from "node:assert/strict";
import test from "node:test";
import { createTeacherObservationSource } from "./transport.ts";
const target={facilityId:"f",serviceDate:"2026-11-18"};const signal=()=>new globalThis.AbortController().signal;
const json=(body,status=200)=>new globalThis.Response(JSON.stringify(body),{status,headers:{"Content-Type":"application/json"}});
test("exact encoded routes, no-store credentials, and distinct error statuses",async()=>{const cases=[[200,{status:"policy_unavailable"}],[409,{status:"scope_changed"}],[503,{status:"retryable_error",reason:"capacity_exceeded"}]];for(const [status,body] of cases){let url,init;const source=createTeacherObservationSource(async(u,i)=>{url=u;init=i;return json(body,status);});assert.deepEqual(await source.readPage({...target,after:"s1",directoryVersion:"directory-v2",limit:2},signal()),body);assert.equal(url,"/api/study-observations/f/2026-11-18?queryVersion=1&limit=2&after=s1&directoryVersion=directory-v2");assert.equal(init.cache,"no-store");assert.equal(init.credentials,"same-origin");assert.equal(init.redirect,"error");}});
test("forbidden clears independently of response body; status/body mismatch never succeeds",async()=>{for(const code of [401,403]){const source=createTeacherObservationSource(async()=>new globalThis.Response("html",{status:code}));assert.equal((await source.readStudent({...target,studentId:"s1"},signal())).status,"forbidden");}const source=createTeacherObservationSource(async()=>json({status:"policy_unavailable"},503));assert.equal((await source.readPage(target,signal())).status,"retryable_error");});
test("bounded byte stream and malformed payload fail closed",async()=>{for(const response of [new globalThis.Response("{}",{headers:{"Content-Type":"application/json","Content-Length":"5000000"}}),json({status:"available",scope:"facility",students:[]}),new globalThis.Response("{",{headers:{"Content-Type":"application/json"}})]){const source=createTeacherObservationSource(async()=>response);assert.equal((await source.readPage(target,signal())).status,"retryable_error");}});

// The HTTP integration also drives this transport with the exact server JSON via capacity-bridge.mjs.
test("daily detail retains 2160 episodes, findings, summary and independent recent cache",async()=>{
  const {dailyObservationFixture}=await import("../../../packages/contracts/test/teacher-observations-capacity-fixtures.mjs");
  const body=dailyObservationFixture(2160,true),before=JSON.stringify(body),source=createTeacherObservationSource(async()=>json(body));
  const result=await source.readStudent({facilityId:body.period.facilityId,serviceDate:body.period.serviceDate,studentId:body.student.studentId},signal());
  assert.equal(result.status,"available");assert.equal(result.observation.analysis.episodes.length,2160);assert.equal(result.observation.analysis.findings.length,2160);assert.deepEqual(result.observation.analysis.summary,body.observation.analysis.summary);assert.deepEqual(result.observation.recent,body.observation.recent);assert.equal(result.observation.focusValue,null);assert.equal(JSON.stringify(body),before);
});

test("one-minute daily periods beyond generic2048 remain complete through transport",async()=>{
  const {dailyPeriodsFixture}=await import("../../../packages/contracts/test/teacher-observations-capacity-fixtures.mjs");const body=dailyPeriodsFixture(2049),source=createTeacherObservationSource(async()=>json(body));
  const result=await source.readStudent({facilityId:body.period.facilityId,serviceDate:body.period.serviceDate,studentId:body.student.studentId},signal());assert.equal(result.status,"available");assert.equal(result.observation.analysis.summary.periodMetrics.length,2049);assert.equal(result.observation.analysis.episodes[0].periodKeys.length,2049);assert.equal(result.observation.analysis.findings[0].periodKeys.length,2049);assert.deepEqual(result.observation.analysis.summary,body.observation.analysis.summary);assert.deepEqual(result.observation.recent,body.observation.recent);assert.equal(result.observation.focusValue,null);
});
