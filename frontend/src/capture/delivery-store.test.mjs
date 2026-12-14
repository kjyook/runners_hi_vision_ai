import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { openDeliveryStore, DeliveryStoreError } from "./delivery-store.ts";
import { createDeliveryIdbFixture } from "./test-support/delivery-idb-fixture.mjs";
const { structuredClone }=globalThis;
const base=Date.parse("2026-11-04T03:00:00.000Z"),at=n=>new Date(base+n).toISOString();
const owner={accountId:"account",facilityId:"facility",studentId:"student",deviceId:"device"};
const policy={maxRecords:100,maxPayloadBytes:1000000,maxAttempts:3,retryDelayMs:100,entryTtlMs:1000,ackRetentionMs:100,leaseMs:200};
const clone=value=>structuredClone(value);
const capture=(id="capture")=>({schemaVersion:1,captureId:id,captureSequence:0,facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",
  capturedAt:at(0),captureStreamId:"stream",capturePurpose:"study_analysis",samplingPolicyVersion:"capture-v1",analysisScheduleVersion:null,analysisSlotId:null,
  analysisEligibility:"eligible",clockSyncId:null,clockUncertaintyMs:null,targetScope:"assigned_study_place",imageRef:null});
const planStart=()=>({schemaVersion:1,kind:"start",planId:"plan",facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",
  sessionRevision:1,clientInstanceId:"client",captureStreamId:"stream",bindingRevision:"binding",settingsVersion:"settings-v1",
  policyReceiptId:"policy",policyHash:"a".repeat(64),samplingPolicyVersion:"capture-v1",analysisScheduleVersion:"schedule-v1",cadenceMs:20000,
  reading:{capturedAt:at(120000),generation:"clock-generation",observedMonotonicMs:301.25,clockSyncId:"clock",clockUncertaintyMs:40}});
const analysis=(id="analysis")=>({scope:{facilityId:"facility",studentId:"student",deviceId:"device"},submission:{schemaVersion:1,observationId:id,captureId:"capture",
  analysisRevision:1,analyzedAt:at(0),inferenceStatus:"success",factors:{person_visible:"yes",phone_interaction:"no",head_down:"no",reading_or_writing:"yes",desk_resting:"no"},
  failureReason:null,model:{modelId:"model-v1",modelArtifactSha256:"a".repeat(64),preprocessVersion:"preprocess-v1",decisionPolicyHash:"b".repeat(64)},focus:null}});
const ack=(body)=>({status:"accepted",record:{submission:clone(body),receivedAt:at(5),associationStatus:"unresolved",assignmentRevision:null,timeTrust:"unverified"}});
const analysisAck=(body,status="accepted",id=body.submission.observationId)=>{const submission=clone(body.submission);submission.observationId=id;return {status,
  record:{scope:clone(body.scope),revision:{submission,receivedAt:at(5),compatibility:"unverified"},captureLink:"pending_capture",captureReceivedAt:null}};};
const rejected=(promise,code)=>assert.rejects(promise,error=>error instanceof DeliveryStoreError&&error.code===code&&error.message===code&&error.cause===undefined);
async function setup(t,changes={}) {
  const f=createDeliveryIdbFixture();let time=base;const p={...policy,...changes};
  const options={name:"delivery-fixture",factory:f.factory,policy:p,clock:{now:()=>time}};
  const stores=[];const open=async()=>{const s=await openDeliveryStore(options);stores.push(s);return s;};const store=await open();
  t.after(()=>stores.forEach(s=>s.close()));
  return {f,store,open,options,set:n=>{time=base+n;},owner:clone(owner)};
}

test("explicit valid settings and IndexedDB are required without volatile fallback",async()=>{
  const f=createDeliveryIdbFixture();const options={name:"delivery-fixture",factory:f.factory,policy,clock:{now:()=>base}};
  for(const change of [{maxRecords:0},{maxPayloadBytes:-1},{maxAttempts:1.5},{retryDelayMs:0},{entryTtlMs:NaN},{ackRetentionMs:-1},{leaseMs:Infinity},{extra:1}])
    await rejected(openDeliveryStore({...options,policy:{...policy,...change}}),"invalid_input");
  await rejected(openDeliveryStore({...options,name:"bad.id"}),"invalid_input");
  await rejected(openDeliveryStore({...options,extra:"private"}),"invalid_input");
  assert.equal(f.connections.length,0);
  await rejected(openDeliveryStore({name:"delivery-fixture",policy,clock:{now:()=>base}}),"store_unavailable");
});

test("enqueue freezes original content and duplicate preserves first expiry and all state",async t=>{
  const h=await setup(t);const body=capture(),who=clone(owner);const pending=h.store.enqueue("capture",who,body);
  body.capturedAt=at(999);who.studentId="other";const original=(await pending).entry;
  assert.equal(original.body.capturedAt,at(0));assert.equal(original.owner.studentId,"student");assert.equal(original.expiresAt,base+1000);
  h.set(99);const duplicate=await h.store.enqueue("capture",owner,capture());assert.equal(duplicate.status,"duplicate");assert.deepEqual(duplicate.entry,original);
  await rejected(h.store.enqueue("capture",owner,{...capture(),capturedAt:at(1)}),"content_conflict");
  assert.throws(()=>{duplicate.entry.body.capturedAt="changed";},TypeError);
  assert.deepEqual((await h.store.list(owner))[0],original);
});

test("owner partition rejects forged scope and never lists or claims another student",async t=>{
  const h=await setup(t);await h.store.enqueue("capture",owner,capture());
  const other={...owner,accountId:"other-account",studentId:"other-student",deviceId:"other-device"};
  await rejected(h.store.enqueue("capture",other,capture()),"invalid_input");
  const body={...capture(),studentId:other.studentId,deviceId:other.deviceId};await h.store.enqueue("capture",other,body);
  assert.equal((await h.store.list(owner)).length,1);assert.equal((await h.store.list(other)).length,1);
  const claimed=await h.store.claim(other,"other-token");assert.deepEqual(claimed.owner,other);
  assert.equal((await h.store.list(owner))[0].state,"queued");
  for(const extra of [{...capture(),imageBytes:"private"},{...capture(),localPath:"/private"}])await rejected(h.store.enqueue("capture",owner,extra),"invalid_input");
});

test("two connections serialize duplicate enqueue and row capacity without evicting pending data",async t=>{
  const h=await setup(t,{maxRecords:1});const second=await h.open();
  const duplicates=await Promise.all([h.store.enqueue("capture",owner,capture()),second.enqueue("capture",owner,capture())]);
  assert.deepEqual(duplicates.map(v=>v.status).sort(),["duplicate","enqueued"]);
  const outcomes=await Promise.allSettled([h.store.enqueue("capture",owner,capture("second")),second.enqueue("capture",owner,capture("third"))]);
  assert.ok(outcomes.every(v=>v.status==="rejected"&&v.reason.code==="capacity_exceeded"));
  assert.equal((await second.list(owner)).length,1);
});

test("payload byte ceiling is exact and independent of seven-day photo retention",async t=>{
  const first=await setup(t);const entry=(await first.store.enqueue("capture",owner,capture())).entry;
  const h=await setup(t,{maxPayloadBytes:entry.payloadBytes});await h.store.enqueue("capture",owner,capture());
  await rejected(h.store.enqueue("capture",owner,capture("second")),"capacity_exceeded");
  assert.equal((await h.store.list(owner))[0].expiresAt,base+1000);
});

test("only one live lease exists across handles and expired lease replay retains original body",async t=>{
  const h=await setup(t);const other=await h.open();const original=(await h.store.enqueue("capture",owner,capture())).entry;
  const claims=await Promise.all([h.store.claim(owner,"token-a"),other.claim(owner,"token-b")]);
  const first=claims.find(Boolean);assert.equal(claims.filter(Boolean).length,1);assert.equal(first.attempts,1);
  h.store.close();h.set(199);assert.equal(await other.claim(owner,"too-early"),null);
  h.set(200);const retry=await other.claim(owner,"retry-token");assert.equal(retry.attempts,2);assert.ok(retry.revision>first.revision);
  assert.deepEqual(retry.body,original.body);assert.equal(retry.expiresAt,original.expiresAt);
  assert.equal(await other.settle(first.key,first.revision,first.leaseToken,{kind:"acknowledged",receipt:ack(capture())}),false);
  assert.equal(await other.settle(retry.key,retry.revision,retry.leaseToken,{kind:"acknowledged",receipt:ack(capture())}),true);
});

test("retry due time is persisted and duplicate cannot extend TTL or reset attempts",async t=>{
  const h=await setup(t);await h.store.enqueue("capture",owner,capture());const first=await h.store.claim(owner,"first");
  h.set(10);assert.equal(await h.store.settle(first.key,first.revision,"first",{kind:"retry",reason:"timeout"}),true);
  const pending=(await h.store.list(owner))[0];assert.equal(pending.nextAttemptAt,base+110);assert.equal(pending.attempts,1);
  h.set(109);assert.equal(await h.store.claim(owner,"early"),null);
  h.set(110);const retry=await h.store.claim(owner,"retry");assert.equal(retry.attempts,2);assert.equal(retry.body.captureId,"capture");
  const duplicate=await h.store.enqueue("capture",owner,capture());assert.deepEqual(duplicate.entry,retry);assert.equal(duplicate.entry.expiresAt,base+1000);
});

test("calibrated first send uses relative time and holds only its own analysis through the live lease",async t=>{
  const h=await setup(t);
  const corrected={...capture(),capturedAt:at(120_000),clockSyncId:"clock",clockUncertaintyMs:68};
  const {entry}=await h.store.enqueue("capture",owner,corrected);
  assert.equal(entry.nextAttemptAt,base+138);
  await h.store.enqueue("analysis",owner,analysis());
  const independent=analysis("independent");independent.submission.captureId="other-capture";
  await h.store.enqueue("analysis",owner,independent);
  h.store.close();
  const resumed=await h.open(),other=await h.open();
  h.set(137);
  assert.deepEqual((await resumed.claim(owner,"independent")).body,independent);
  assert.equal(await other.claim(owner,"early"),null);
  assert.deepEqual((await other.enqueue("capture",owner,corrected)).entry,entry);
  h.set(138);
  const first=await resumed.claim(owner,"capture-first");
  assert.equal(first.attempts,1);
  assert.deepEqual(first.body,corrected);
  assert.equal(await other.claim(owner,"during-first-lease"),null);
  assert.equal(await resumed.settle(first.key,first.revision,"capture-first",{kind:"retry",reason:"timeout"}),true);
  assert.equal((await other.claim(owner,"analysis-after-first")).kind,"analysis");
  h.set(237);assert.equal(await other.claim(owner,"retry-too-early"),null);
  h.set(238);
  const retry=await other.claim(owner,"normal-retry");
  assert.equal(retry.attempts,2);
  assert.deepEqual(retry.body,corrected);
  assert.equal(retry.expiresAt,entry.expiresAt);
});

test("legacy unattempted capture adopts its original relative deadline on reopen",async t=>{
  const h=await setup(t);
  const body={...capture(),capturedAt:at(-120_000),clockSyncId:"clock",clockUncertaintyMs:40};
  const {entry}=await h.store.enqueue("capture",owner,body);
  h.f.corrupt(entry.key,{...clone(entry),nextAttemptAt:entry.createdAt});
  await h.store.enqueue("analysis",owner,analysis());
  h.store.close();
  const reopened=await h.open();
  h.set(81);
  assert.equal(await reopened.claim(owner,"legacy-early"),null);
  const repaired=(await reopened.list(owner)).find(row=>row.kind==="capture");
  assert.equal(repaired.nextAttemptAt,base+82);
  assert.equal(repaired.attempts,0);
  assert.equal(repaired.expiresAt,entry.expiresAt);
  h.set(82);
  const first=await reopened.claim(owner,"legacy-first");
  assert.equal(first.kind,"capture");
  assert.deepEqual(first.body,body);
});

test("START and STOP wait for the first causal receipt without changing the event or actual retry deadline",async t=>{
  const h=await setup(t);
  const start=planStart(), stop={...start,kind:"stop",reason:"student_stop",captureEnabled:true};
  const a=(await h.store.enqueue("plan",owner,start)).entry;
  assert.equal(a.nextAttemptAt,base+82);
  h.set(10);
  const b=(await h.store.enqueue("plan",owner,stop)).entry;
  assert.equal(b.nextAttemptAt,base+92);
  h.f.corrupt(b.key,{...clone(b),nextAttemptAt:b.createdAt});
  h.store.close();
  const reopened=await h.open();
  h.set(81); assert.equal(await reopened.claim(owner,"before-start"),null);
  assert.equal((await reopened.list(owner)).find(row=>row.key===b.key).nextAttemptAt,base+92);
  h.set(82);
  const first=await reopened.claim(owner,"start");
  assert.deepEqual(first.body,start);
  assert.equal(await reopened.claim(owner,"before-stop"),null);
  await reopened.settle(first.key,first.revision,"start",{kind:"retry",reason:"timeout"});
  h.set(92); assert.deepEqual((await reopened.claim(owner,"stop")).body,stop);
  h.set(182);
  const retry=await reopened.claim(owner,"retry");
  assert.equal(retry.attempts,2);
  assert.equal(retry.expiresAt,a.expiresAt);
  assert.deepEqual(retry.body,start);
});

test("NO clock proof or insufficient TTL does not delay plan events",async t=>{
  const h=await setup(t,{entryTtlMs:40});
  const start=planStart();
  for(const body of [start,{...start,planId:"no-policy",policyReceiptId:null,policyHash:null},
    {...start,planId:"no-clock",reading:{...start.reading,clockSyncId:null,clockUncertaintyMs:null}},
    {...start,planId:"cancelled",kind:"stop",reading:null,reason:"permission_required",captureEnabled:false}]) {
    const {entry}=await h.store.enqueue("plan",owner,body);
    assert.equal(entry.nextAttemptAt,base);
    assert.equal(entry.expiresAt,base+40);
  }
});

test("an existing pending-capture analysis retry retains its own deadline",async t=>{
  const h=await setup(t);
  await h.store.enqueue("analysis",owner,analysis());
  const first=await h.store.claim(owner,"analysis-first");
  await h.store.settle(first.key,first.revision,"analysis-first",{kind:"retry",reason:"timeout"});
  const corrected={...capture(),clockSyncId:"clock",clockUncertaintyMs:30};
  await h.store.enqueue("capture",owner,corrected);
  h.set(62);
  assert.equal((await h.store.claim(owner,"capture")).kind,"capture");
  h.set(99);assert.equal(await h.store.claim(owner,"early-analysis-retry"),null);
  h.set(100);
  const retry=await h.store.claim(owner,"analysis-retry");
  assert.equal(retry.kind,"analysis");
  assert.equal(retry.attempts,2);
  assert.deepEqual(retry.body,first.body);
});

test("an out-of-budget first-send wait preserves immediate delivery and the original TTL",async t=>{
  const h=await setup(t,{entryTtlMs:100});
  const corrected={...capture(),clockSyncId:"clock",clockUncertaintyMs:49};
  for(const body of [corrected,
    {...corrected,captureId:"large",clockUncertaintyMs:Number.MAX_SAFE_INTEGER},
    {...corrected,captureId:"outside",clockUncertaintyMs:12,sessionId:null}]) {
    const {entry}=await h.store.enqueue("capture",owner,body);
    assert.equal(entry.nextAttemptAt,base);
    assert.equal(entry.expiresAt,base+100);
    assert.deepEqual((await h.store.claim(owner,body.captureId)).body,body);
  }
});

test("attempt exhaustion is a visible permanent row and no automatic new ID delivery",async t=>{
  const h=await setup(t,{maxAttempts:1});await h.store.enqueue("capture",owner,capture());const claimed=await h.store.claim(owner,"one");
  await h.store.settle(claimed.key,claimed.revision,"one",{kind:"retry",reason:"network_error"});h.set(100);
  assert.equal(await h.store.claim(owner,"two"),null);const row=(await h.store.list(owner))[0];assert.equal(row.state,"failed");assert.equal(row.lastError,"attempts_exhausted");
  h.set(5000);assert.equal(await h.store.pruneAcknowledged(owner),0);assert.equal((await h.store.list(owner)).length,1);
});

test("expired and failed confirmations stay visible and ack prune never discards them",async t=>{
  const h=await setup(t,{maxRecords:2});await h.store.enqueue("capture",owner,capture());await h.store.enqueue("capture",owner,capture("permanent"));
  const first=await h.store.claim(owner,"one");await h.store.settle(first.key,first.revision,"one",{kind:"failed",reason:"invalid_payload"});
  h.set(1000);assert.equal(await h.store.claim(owner,"expire"),null);
  const rows=await h.store.list(owner);assert.deepEqual(rows.map(v=>v.state).sort(),["expired","failed"]);
  h.set(10000);assert.equal(await h.store.pruneAcknowledged(owner),0);await rejected(h.store.enqueue("capture",owner,capture("new")),"capacity_exceeded");
});

test("late exact ACK is persisted if its original lease token/revision is still current",async t=>{
  const h=await setup(t);await h.store.enqueue("capture",owner,capture());const claimed=await h.store.claim(owner,"one");
  h.set(1100);assert.equal(await h.store.settle(claimed.key,claimed.revision,"one",{kind:"acknowledged",receipt:ack(capture())}),true);
  const acknowledged=(await h.store.list(owner))[0];assert.equal(acknowledged.state,"acknowledged");assert.equal(acknowledged.acknowledgedAt,base+1100);assert.equal(acknowledged.expiresAt,base+1000);
  h.set(1199);assert.equal(await h.store.pruneAcknowledged(owner),0);h.set(1200);assert.equal(await h.store.pruneAcknowledged(owner),1);
});

test("enqueue after reopening reclaims only this owner's elapsed acknowledgments",async t=>{
  const h=await setup(t,{maxRecords:2});
  const other={...owner,accountId:"other-account"};
  const previous=capture(),foreign=capture("foreign");
  for(const [who,body,token] of [[owner,previous,"own-token"],[other,foreign,"foreign-token"]]) {
    await h.store.enqueue("capture",who,body);
    const claimed=await h.store.claim(who,token);
    assert.equal(await h.store.settle(claimed.key,claimed.revision,token,{kind:"acknowledged",receipt:ack(body)}),true);
  }
  h.store.close();
  const reopened=await h.open();
  h.set(99);await rejected(reopened.enqueue("capture",owner,capture("next")),"capacity_exceeded");
  assert.equal((await reopened.list(owner))[0].state,"acknowledged");
  h.set(100);assert.equal((await reopened.enqueue("capture",owner,capture("next"))).status,"enqueued");
  assert.deepEqual((await reopened.list(owner)).map(row=>[row.body.captureId,row.state]),[["next","queued"]]);
  assert.deepEqual((await reopened.list(other)).map(row=>[row.body.captureId,row.state]),[["foreign","acknowledged"]]);
});

test("ACK validates complete source content and malformed receipt never updates sending row",async t=>{
  const h=await setup(t);await h.store.enqueue("capture",owner,capture());const claimed=await h.store.claim(owner,"token");
  for(const mutation of [body=>{body.record.submission.capturedAt=at(1);},body=>{body.record.submission.deviceId="other";},body=>{body.localPath="/secret";},body=>{body.status="rejected";body.reason="invalid_payload";}]) {
    const bad=ack(capture());mutation(bad);await rejected(h.store.settle(claimed.key,claimed.revision,"token",{kind:"acknowledged",receipt:bad}),"invalid_receipt");
    assert.deepEqual((await h.store.list(owner))[0],claimed);
  }
  assert.equal(await h.store.settle(claimed.key,claimed.revision+1,"token",{kind:"acknowledged",receipt:null}),false);
  assert.equal(await h.store.settle(claimed.key,claimed.revision,"wrong-token",{kind:"acknowledged",receipt:null}),false);
});

test("analysis ACK permits canonical alias only for duplicate and preserves all model content",async t=>{
  const h=await setup(t);const body=analysis();await h.store.enqueue("analysis",owner,body);const claim=await h.store.claim(owner,"analysis-token");
  await rejected(h.store.settle(claim.key,claim.revision,"analysis-token",{kind:"acknowledged",receipt:analysisAck(body,"accepted","canonical")}),"invalid_receipt");
  const bad=analysisAck(body,"duplicate","canonical");bad.record.revision.submission.model.modelId="changed";
  await rejected(h.store.settle(claim.key,claim.revision,"analysis-token",{kind:"acknowledged",receipt:bad}),"invalid_receipt");
  assert.equal(await h.store.settle(claim.key,claim.revision,"analysis-token",{kind:"acknowledged",receipt:analysisAck(body,"duplicate","canonical")}),true);
  const row=(await h.store.list(owner))[0];assert.equal(row.body.submission.observationId,"analysis");assert.equal(row.receipt.record.revision.submission.observationId,"canonical");
  assert.throws(()=>{row.receipt.record.scope.studentId="other";},TypeError);
});

test("malformed stored fields fail closed rather than silently disappearing from another owner's list",async t=>{
  const h=await setup(t);const original=(await h.store.enqueue("capture",owner,capture())).entry;
  for(const mutate of [v=>{v.payloadBytes++;},v=>{v.key="wrong";},v=>{v.owner.accountId="changed";},v=>{v.revision=0;},v=>{v.attempts=v.revision;},v=>{v.updatedAt=v.createdAt-1;},v=>{v.body.imageBytes="secret";},v=>{v.lastError="SQL /private";},v=>{v.receipt=ack(capture());},v=>{v.extra="private";}]) {
    const bad=clone(original);mutate(bad);h.f.corrupt(original.key,bad);await rejected(h.store.list(owner),"store_corrupt");
    await rejected(h.store.list({...owner,accountId:"different"}),"store_corrupt");h.f.corrupt(original.key,clone(original));
  }
  assert.equal((await h.store.list(owner)).length,1);
});

test("clock reversal fails without rebasing expiry and policy mutation cannot change the original budget",async t=>{
  const h=await setup(t);h.options.policy.entryTtlMs=5000;h.set(100);const original=(await h.store.enqueue("capture",owner,capture())).entry;
  assert.equal(original.expiresAt,base+1100);h.set(99);await rejected(h.store.list(owner),"clock_invalid");h.set(100);
  assert.deepEqual((await h.store.list(owner))[0],original);h.options.clock={now:()=>NaN};assert.equal((await h.store.list(owner)).length,1);
});

test("request completion is not transaction completion and abort rolls back queued writes",async t=>{
  const h=await setup(t);h.f.holdNext();let resolved=false;const pending=h.store.enqueue("capture",owner,capture()).then(v=>{resolved=true;return v;});
  await h.f.untilHeld();await setImmediate();assert.equal(resolved,false);await h.f.release();await pending;assert.equal(resolved,true);
  h.f.faultNext("QuotaExceededError");await rejected(h.store.enqueue("capture",owner,capture("second")),"capacity_exceeded");
  assert.equal((await h.store.list(owner)).length,1);
});

test("close and versionchange abort in-flight work and cannot report late committed success",async t=>{
  const h=await setup(t);h.f.holdNext();const pending=h.store.enqueue("capture",owner,capture());await h.f.untilHeld();
  h.f.connections[0].onversionchange();await rejected(pending,"store_closed");await rejected(h.store.list(owner),"store_closed");
  const reopened=await h.open();assert.equal((await reopened.list(owner)).length,0);
});

test("blocked late open never creates a schema, and wrong version/schema are explicit failures",async()=>{
  const f=createDeliveryIdbFixture();f.block();const pending=openDeliveryStore({name:"delivery-fixture",factory:f.factory,policy,clock:{now:()=>base}});
  await rejected(pending,"store_blocked");f.unblock();await setImmediate();assert.equal(f.definitions.size,0);
  const v=createDeliveryIdbFixture();v.setVersion(2);await rejected(openDeliveryStore({name:"delivery-fixture",factory:v.factory,policy,clock:{now:()=>base}}),"schema_mismatch");
  const h=createDeliveryIdbFixture();const opened=await openDeliveryStore({name:"delivery-fixture",factory:h.factory,policy,clock:{now:()=>base}});opened.close();
  h.definitions.get("entries").keyPath="wrong";await rejected(openDeliveryStore({name:"delivery-fixture",factory:h.factory,policy,clock:{now:()=>base}}),"schema_mismatch");
});
