import test from "node:test";
import assert from "node:assert/strict";
import { createStudyIntervalTransport } from "./study-interval-transport.ts";
import { studyReady, studyModel, studyProduced, studyPlan, studyOwner, studyFactors, studyBase, studyHash } from "./test-support/study-interval-fixture.mjs";
import { studyIntervalParts, buildStudyIntervalPart } from "./study-interval-builder.ts";
import { buildStudyRecentStateSnapshot } from "@runners-high/contracts";
const { Response, AbortController, structuredClone } = globalThis;
const request={schemaVersion:1,facilityId:"facility",studentId:"student",deviceId:"device",model:studyModel};
const json=(body,status=200)=>new Response(JSON.stringify(body),{status,headers:{"Content-Type":"application/json"}});
test("prepare uses same-origin cookie/CSRF and independently verifies the canonical policy hash",async()=>{
 const ready=await studyReady(),calls=[];
 const transport=createStudyIntervalTransport({fetch:async(path,init)=>{calls.push({path,init});return path.endsWith("/csrf")?json({headerName:"X-CSRF-TOKEN",token:"fixture-token"}):json(ready);}});
 assert.deepEqual(await transport.prepare(request,new AbortController().signal),ready);
 assert.deepEqual(calls.map(call=>call.path),["/api/auth/csrf","/api/study-intervals/prepare"]);
 assert.equal(calls[1].init.credentials,"same-origin");assert.equal(calls[1].init.headers.Authorization,undefined);
 assert.equal(calls[1].init.headers["X-CSRF-TOKEN"],"fixture-token");assert.deepEqual(JSON.parse(calls[1].init.body),request);
});
test("shape-valid forged policy hash and foreign scope fail rather than creating a raw fallback",async()=>{
 for(const mutate of [ready=>{ready.policyHash="f".repeat(64);},ready=>{ready.policy.scope.studentId="other";}]){
  const ready=structuredClone(await studyReady());mutate(ready);
  const transport=createStudyIntervalTransport({fetch:async path=>path.endsWith("/csrf")?json({headerName:"X-CSRF-TOKEN",token:"fixture-token"}):json(ready)});
  await assert.rejects(transport.prepare(request,new AbortController().signal),e=>e.code==="invalid_response");
 }
});
test("prepare canonical rejected outcomes use 403 while retryable outcomes use 503",async()=>{
 for(const reason of ["policy_unavailable","unauthorized","device_denied","invalid_payload"]){
  const result={status:"rejected",reason};
  assert.deepEqual(await replyTransport(result,403).prepare(request,new AbortController().signal),result);
  await assert.rejects(replyTransport(result,503).prepare(request,new AbortController().signal),e=>e.code==="invalid_response");
 }
 const retry={status:"retryable_error",reason:"dependency_failure"};
 assert.deepEqual(await replyTransport(retry,503).prepare(request,new AbortController().signal),retry);
 await assert.rejects(replyTransport(retry,403).prepare(request,new AbortController().signal),e=>e.code==="invalid_response");
});
async function syncFixture(){
 const ready=await studyReady(),produced=await studyProduced(0),source={owner:studyOwner,start:studyPlan(),stop:null,targetScope:"assigned_study_place"};
 const detail={...produced,slotOrdinal:0,expectedModel:studyModel,unavailableReason:null,analysis:{scope:ready.policy.scope,submission:{model:studyModel,inferenceStatus:"success",factors:studyFactors,failureReason:null}}};
 const part=studyIntervalParts(source,[detail],ready.policy,new Date(studyBase+20000).toISOString(),true)[0];
 const batch=buildStudyIntervalPart(source,ready.policy,part,{intervalId:"transport-interval",batchId:"transport-batch",revision:1,previousRevisionHash:null});
 const recentState=buildStudyRecentStateSnapshot({snapshotId:"transport-recent",scope:ready.policy.scope,policyHash:ready.policyHash},[{batch,contentHash:await studyHash(batch)}],ready.policy.recentAnalysisPolicy);
 const receivedAt=new Date(studyBase+21000).toISOString();
 return {submission:{schemaVersion:1,batch,recentState},batchReceipt:{schemaVersion:1,batchId:batch.batchId,intervalId:batch.intervalId,revision:1,contentHash:await studyHash(batch),receivedAt},recentReceipt:{schemaVersion:1,snapshotId:recentState.snapshotId,contentHash:await studyHash(recentState),receivedAt}};
}
const replyTransport=(result,status)=>createStudyIntervalTransport({fetch:async path=>path.endsWith("/csrf")?json({headerName:"X-CSRF-TOKEN",token:"fixture-token"}):json(result,status)});
test("sync first acceptance requires 201, duplicate requires 200, and mismatching HTTP/body cannot become acknowledgement",async()=>{
 const f=await syncFixture();
 for(const [state,status] of [["accepted",201],["duplicate",200]]){
  const result={schemaVersion:1,batch:{status:state,receipt:f.batchReceipt},recentState:{status:state,receipt:f.recentReceipt}};
  assert.deepEqual(await replyTransport(result,status).sync(f.submission,new AbortController().signal),result);
  await assert.rejects(replyTransport(result,status===201?200:201).sync(f.submission,new AbortController().signal),e=>e.code==="invalid_response");
 }
});
test("sync accepts only a matching confirmed admission on HTTP 202", async () => {
  const f = await syncFixture();
  const queued = { schemaVersion: 1, status: "queued", batchId: f.submission.batch.batchId,
    submissionHash: await studyHash(f.submission) };
  const signal = new AbortController().signal;
  assert.deepEqual(await replyTransport(queued, 202).sync(f.submission, signal), queued);
  await assert.rejects(replyTransport(queued, 200).sync(f.submission, signal), e => e.code === "invalid_response");
  await assert.rejects(replyTransport({ ...queued, batchId: "another-batch" }, 202).sync(f.submission, signal),
    e => e.code === "invalid_response");
  await assert.rejects(replyTransport({ ...queued, submissionHash: "f".repeat(64) }, 202).sync(f.submission, signal),
    e => e.code === "invalid_response");
});
test("sync accepted base remains successful when recent is deferred or rejected; failure HTTP codes follow base outcome",async()=>{
 const f=await syncFixture();
 for(const recentState of [{status:"deferred",reason:"dependency_failure"},{status:"rejected",reason:"policy_mismatch"}]){
  const result={schemaVersion:1,batch:{status:"accepted",receipt:f.batchReceipt},recentState};
  const value=await replyTransport(result,201).sync(f.submission,new AbortController().signal);
  assert.equal(value.batch.status,"accepted");assert.deepEqual(value.recentState,recentState);
 }
 for(const [batch,status] of [[{status:"conflict",reason:"content_conflict"},409],[{status:"rejected",reason:"invalid_payload"},400],[{status:"rejected",reason:"unauthorized"},403],[{status:"retryable_error",reason:"dependency_failure"},503]]){
  const result={schemaVersion:1,batch,recentState:{status:"not_processed",reason:"batch_not_accepted"}};
  assert.deepEqual(await replyTransport(result,status).sync(f.submission,new AbortController().signal),result);
  await assert.rejects(replyTransport(result,200).sync(f.submission,new AbortController().signal),e=>e.code==="invalid_response");
 }
});

test("accepted location enables bounded authenticated GET responses without reuploading the submission", async () => {
  const fixture = await syncFixture(), {submission} = fixture;
  const receiptId = await studyHash({batchId: submission.batch.batchId, snapshotId: submission.recentState.snapshotId});
  const location = "/api/study-intervals/deliveries/" + receiptId;
  const queued = {schemaVersion: 1, status: "queued", batchId: submission.batch.batchId, submissionHash: await studyHash(submission)};
  const pending = {schemaVersion: 1, status: "pending"};
  const completed = {schemaVersion: 1, batch: {status: "accepted", receipt: fixture.batchReceipt},
    recentState: {status: "accepted", receipt: fixture.recentReceipt}};
  const calls = [];
  let receipt = json(pending, 202);
  const transport = createStudyIntervalTransport({fetch: async (path, init) => {
    calls.push([path, init.method, init.body]);
    if (path.endsWith("/csrf")) return json({headerName: "X-CSRF-TOKEN", token: "fixture-token"});
    if (path === location) return receipt;
    const response = json(queued, 202);
    response.headers.set("Location", location);
    return response;
  }});
  const {signal} = new AbortController();
  assert.deepEqual(await transport.sync(submission, signal), {...queued, receiptId});
  assert.deepEqual(await transport.receipt(receiptId, signal), pending);
  receipt = json(completed);
  assert.deepEqual(await transport.receipt(receiptId, signal), completed);
  receipt = new Response("Old server", {status: 404});
  assert.equal((await transport.receipt(receiptId, signal)).status, "retry_submission");
  assert.equal(calls.filter(([, method]) => method === "POST").length, 1);
  assert.ok(calls.filter(([path]) => path === location).every(([, method, body]) => method === "GET" && body === undefined));
});
