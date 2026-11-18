import test, {after} from "node:test";
import assert from "node:assert/strict";
import {execFileSync} from "node:child_process";
import {createHash} from "node:crypto";
import {mkdtempSync, writeFileSync, rmSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {URL, fileURLToPath, pathToFileURL} from "node:url";
import process from "node:process";
import {assertActualAnalysis, assertClosedQuarter, freezeOutbox, assertFrozenRecovery,
  materializeIntervalOutbox, hasCompleteIntervalAck} from "./service/rehearse-device-first-sync.mjs";

// Pure synthetic metadata only: no camera, model, native IDB, filesystem photo or runtime evidence.
// Root wildcard tests run concurrently. Never build/import the shared contracts/dist here.
const temporary = mkdtempSync(join(tmpdir(), "rhv-rehearsal-contract-tests-"));
after(() => rmSync(temporary, {recursive: true, force: true}));
let contract;
try {
  writeFileSync(join(temporary, "package.json"), JSON.stringify({type: "module"}));
  execFileSync(process.execPath, [fileURLToPath(new URL("../node_modules/typescript/bin/tsc", import.meta.url)),
    "-p", fileURLToPath(new URL("../packages/contracts/tsconfig.json", import.meta.url)),
    "--outDir", join(temporary, "dist"), "--module", "ESNext", "--moduleResolution", "Bundler",
    "--declaration", "false", "--declarationMap", "false", "--sourceMap", "false", "--incremental", "false"], {stdio: "pipe"});
  contract = await import(pathToFileURL(join(temporary, "dist/index.js")));
} catch (error) {
  rmSync(temporary, {recursive: true, force: true});
  throw error;
}
const {structuredClone} = globalThis;
const clone = structuredClone, studyBase = Date.parse("2026-11-18T00:00:00.000Z");
const at = n => new Date(studyBase + n).toISOString();
const hash = value => createHash("sha256").update(contract.canonicalStudyInterval(value)).digest("hex");
const studyOwner = {accountId: "account", facilityId: "facility", studentId: "student", deviceId: "device"};
const studyModel = {modelId: "fixture-behavior", modelArtifactSha256: "a".repeat(64), preprocessVersion: "fixture-v1", decisionPolicyHash: "b".repeat(64)};
const studyFactors = {person_visible: "yes", phone_interaction: "no", head_down: "yes", reading_or_writing: "yes", desk_resting: "no"};
// These policy values define the synthetic scene; they do not approve operating thresholds or quality.
const policy = {scope: {facilityId: "facility", studentId: "student", deviceId: "device"},
  period: {facilityId: "facility", serviceDate: "2026-11-18", start: at(0), end: at(46800000), timezone: "Asia/Seoul", dayPolicyVersion: "fixture-day-v1"},
  recentAnalysisPolicy: {quality: {minPresenceObservations: 2, minReceivedCoverage: 0.5, minPresenceCoverage: 0.5, minDistinctPeriods: 1}, qualityApproved: false, attention: null, absence: {graceMs: 900000, minReturnObservations: 2, minReturnSpanMs: 20000}}};
const focus = captureId => ({schemaVersion: 1, captureId, status: "not_run", model: null, labelSchemaVersion: null,
  calibrationVersion: null, studyVisualSupport: null, rawScore: null, calibratedScore: null, knownProbability: null,
  headDirection: null, gazeDirection: null, visibility: null, reason: "model_unavailable"});
const imageHash = createHash("sha256").update("synthetic metadata image, no photograph").digest("hex");
const rows = Array.from({length: 45}, (_, i) => {
  const captureId = "capture-" + i, capturedAt = at(i * 20000);
  const capture = {schemaVersion: 1, captureId, captureSequence: i + 100, facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", capturedAt,
    captureStreamId: "stream", capturePurpose: "study_analysis", samplingPolicyVersion: "fixture-capture-v1", analysisScheduleVersion: "fixture-analysis-v1",
    analysisSlotId: "plan_" + i, analysisEligibility: "eligible", clockSyncId: "clock", clockUncertaintyMs: 1, targetScope: "assigned_study_place",
    imageRef: {evidenceId: "evidence-" + i, contentHash: imageHash}};
  assert.equal(contract.validateCaptureSubmission(capture).ok, true);
  return {capture, owner: studyOwner, key: "detail-" + i, ownerKey: "owner", run: {slotIdPrefix: "plan"}, slotOrdinal: i, scheduledAt: capturedAt,
    expectedModel: studyModel, firstSavedAt: studyBase, expiresAt: studyBase + 604800000, unavailableReason: null,
    local: {status: "stored", ref: {captureId, mimeType: "image/jpeg", contentHash: imageHash}},
    analysis: {scope: policy.scope, submission: {schemaVersion: 1, observationId: "observation-" + i, captureId, analysisRevision: 1, analyzedAt: at(i * 20000 + 10),
      inferenceStatus: "success", factors: studyFactors, failureReason: null, model: studyModel, focus: focus(captureId)}}};
});
const batch = contract.summarizeStudyInterval({schemaVersion: 1, mode: "interval-v1", intervalId: "interval", batchId: "batch", revision: 1, previousRevisionHash: null,
  scope: {facilityId: "facility", studentId: "student", deviceId: "device", sessionId: "session", captureStreamId: "stream", planId: "plan", policyReceiptId: "policy"},
  period: policy.period, window: {start: at(0), end: at(900000)}, policy: {aggregationVersion: "fixture-aggregate-v1", samplingPolicyVersion: "fixture-capture-v1",
    analysisScheduleVersion: "fixture-analysis-v1", cadenceMs: 20000, qualityPeriodMinutes: 30, model: studyModel},
  clock: {clockSyncId: "clock", clockUncertaintyMs: 1}, coverage: {expectedObservations: 45, expectedCapturedObservations: 45, coveredPresenceObservations: 45},
  sessionState: "observed", candidates: [], limitations: []}, rows.map((row, i) => ({at: row.capture.capturedAt, slotOrdinal: i, status: "eligible", factors: studyFactors,
    captured: true, received: true, targetEligible: true, compatible: true, authorizedPhoneStudy: false, contiguousToPrevious: i > 0, historyOriginKnown: i === 0, exclusionReasons: []})));
const submission = {schemaVersion: 1, batch, recentState: null};
const row = {owner: studyOwner, value: {submission, state: "acknowledged", recentContentHash: null, recentReceipt: null, batchContentHash: hash(batch), bodyHash: hash(submission),
  batchReceipt: {schemaVersion: 1, batchId: "batch", intervalId: "interval", revision: 1, contentHash: hash(batch), receivedAt: at(900100)}}};
test('synthetic success envelope and its exact45 quarter witness pass',()=>{assertActualAnalysis(rows[0],studyModel,contract);assert.equal(assertClosedQuarter(row,rows,studyModel,contract).captureCount,45);});
test('ordinary failed non-null envelope is rejected',()=>{const bad=clone(rows[0]);bad.analysis.submission.inferenceStatus='failed';bad.analysis.submission.failureReason='model_error';bad.analysis.submission.factors=null;assert.equal(contract.validateObservationEnvelope(bad.analysis).ok,true);assert.throws(()=>assertActualAnalysis(bad,studyModel,contract),/actual_A_inference/);});
test('wrong model, missing factor and non-null B never pass actual success',()=>{for(const change of [r=>r.analysis.submission.model.modelId='other-model',r=>delete r.analysis.submission.factors.desk_resting,r=>r.analysis.submission.focus.rawScore=.5]){const bad=clone(rows[0]);change(bad);assert.throws(()=>assertActualAnalysis(bad,studyModel,contract));}});
test('global45 from a foreign or partial window cannot fill the chosen quarter',()=>{for(const change of [r=>r.capture.studentId='foreign',r=>r.capture.capturedAt=at(900001)]){const bad=clone(rows);change(bad[0]);assert.equal(bad.length,45);assert.throws(()=>assertClosedQuarter(row,bad,studyModel,contract),/exact_closed_quarter/);}});
test('wrong actual20s plan/duplicate slot cannot pass',()=>{for(const change of [r=>r.slotOrdinal=1,r=>r.scheduledAt=at(1)]){const bad=clone(rows);change(bad[0]);assert.throws(()=>assertClosedQuarter(row,bad,studyModel,contract));}});
test('changed frozen hash or missing/different receipt cannot pass',()=>{for(const change of [r=>r.value.batchContentHash='f'.repeat(64),r=>r.value.batchReceipt=null,r=>r.value.batchReceipt.batchId='foreign']){const bad=clone(row);change(bad);assert.throws(()=>assertClosedQuarter(bad,rows,studyModel,contract));}});
function recoveredScene(){
 const ack=clone(row);ack.id=ack.value.submission.batch.batchId;ack.owner=clone(studyOwner);ack.value.state='acknowledged';ack.value.deliveryExpiresAt=studyBase+86400000;
 const pending=clone(ack);pending.id='late-batch';pending.value.submission.batch.batchId='late-batch';pending.value.submission.batch.intervalId='late-interval';pending.value.batchContentHash=hash(pending.value.submission.batch);pending.value.bodyHash=hash(pending.value.submission);pending.value.batchReceipt=null;pending.value.state='queued';
 const original=freezeOutbox([ack,pending],contract),late=clone(pending);late.value.state='acknowledged';late.value.batchReceipt={schemaVersion:1,batchId:'late-batch',intervalId:'late-interval',revision:1,contentHash:late.value.batchContentHash,receivedAt:'2026-11-18T23:59:00.000Z'};
 const options={firstCutoff:'2026-11-18T22:00:00.000Z',secondCutoff:'2026-11-19T02:00:00.000Z',profileValidUntil:'2026-11-18T21:00:00.000Z',lost:{request:clone(ack.value.submission),response:{batch:{receipt:clone(ack.value.batchReceipt)}}},requests:[0,1].map(()=>({batchId:ack.id,body:JSON.stringify(ack.value.submission)}))};
 return {original,current:[ack,late],options};
}
test('nonempty frozen sameowner/body originalACK and firstlate window pass',()=>{const x=recoveredScene();assertFrozenRecovery(x.original,x.current,x.options,contract);});
test('empty original or current outbox never passes vacuously',()=>{const x=recoveredScene();assert.throws(()=>freezeOutbox([],contract));assert.throws(()=>assertFrozenRecovery([],x.current,x.options,contract));assert.throws(()=>assertFrozenRecovery(x.original,[],x.options,contract));});
test('different owner or rewritten frozen body are rejected',()=>{for(const change of [x=>x.current[1].owner.studentId='foreign',x=>x.current[1].value.submission.batch.batchId='rewritten']){const x=recoveredScene();change(x);assert.throws(()=>assertFrozenRecovery(x.original,x.current,x.options,contract));}});
test('pre22/post02 firstlate or unexpired originalprofile are rejected',()=>{for(const change of [x=>x.current[1].value.batchReceipt.receivedAt='2026-11-18T21:59:59.000Z',x=>x.current[1].value.batchReceipt.receivedAt='2026-11-19T02:00:00.000Z',x=>x.options.profileValidUntil='2026-11-19T01:00:00.000Z']){const x=recoveredScene();change(x);assert.throws(()=>assertFrozenRecovery(x.original,x.current,x.options,contract));}});
test('lostACK originalreceipt cannot be silently replaced or asserted without retry',()=>{for(const change of [x=>x.options.lost.response.batch.receipt.receivedAt=at(12345),x=>x.options.requests.pop()]){const x=recoveredScene();change(x);assert.throws(()=>assertFrozenRecovery(x.original,x.current,x.options,contract));}});

const rawOwnerKey=owner=>JSON.stringify(['accountId','facilityId','studentId','deviceId'].map(key=>owner[key]));
function rawDocument(namespace,id,value,owner=studyOwner){
 const ownerKey=rawOwnerKey(owner);return {key:JSON.stringify([ownerKey,namespace+'/'+id]),ownerKey,owner:clone(owner),namespace,id,value:clone(value),revision:1,firstSavedAt:studyBase,expiresAt:studyBase+604800000};
}
function separateScene(withRecent=false){
 const source=clone(row),s=source.value.submission;
 if(withRecent)s.recentState=contract.buildStudyRecentStateSnapshot({snapshotId:'recent',scope:policy.scope,policyHash:hash(policy)},[{batch:s.batch,contentHash:hash(s.batch)}],policy.recentAnalysisPolicy);
 const entry={submission:s,bodyHash:hash(s),batchContentHash:hash(s.batch),recentContentHash:s.recentState===null?null:hash(s.recentState),state:'acknowledged',attempts:2,deliveryExpiresAt:studyBase+86400000,nextAttemptAt:studyBase+60000,leaseToken:null,leaseUntil:null,batchReceipt:null,recentReceipt:null,lastError:null};
 const batchAck=rawDocument('interval-batch-acks',s.batch.batchId,source.value.batchReceipt);
 const docs=[rawDocument('interval-outbox',s.batch.batchId,entry),batchAck];
 if(withRecent)docs.push(rawDocument('interval-recent-acks',s.recentState.snapshotId,{schemaVersion:1,snapshotId:s.recentState.snapshotId,contentHash:hash(s.recentState),receivedAt:at(900100)}));
 return {'rhv-study-details-v1-fixture':{documents:docs}};
}
const docsOf=state=>state['rhv-study-details-v1-fixture'].documents;
test('separate durable ACK materializes exact quarter/frozen receipt while raw snapshot remains unchanged',()=>{
 const state=separateScene(),before=clone(state),projected=materializeIntervalOutbox(state,contract);assert.equal(projected.length,1);const actual=projected[0];
 assert.equal(docsOf(state)[0].value.batchReceipt,null);assert.deepEqual(actual.value.batchReceipt,row.value.batchReceipt);assert.equal(actual.rawDocument,docsOf(state)[0]);assert.equal(actual.receiptDocuments.batch,docsOf(state)[1]);
 assert.equal(assertClosedQuarter(actual,rows,studyModel,contract).captureCount,45);assert.deepEqual(freezeOutbox(projected,contract)[0].originalReceipt,row.value.batchReceipt);assert.deepEqual(state,before);
});
test('missing separate archive never makes acknowledged queue a receipt witness',()=>{
 const state=separateScene();docsOf(state).pop();const actual=materializeIntervalOutbox(state,contract)[0];assert.equal(actual.value.state,'acknowledged');assert.equal(actual.value.batchReceipt,null);assert.equal(actual.receiptDocuments.batch,null);
 assert.equal(freezeOutbox([actual],contract)[0].originalReceipt,null);assert.throws(()=>assertClosedQuarter(actual,rows,studyModel,contract));assert.equal([actual].every(r=>r.value.state==='acknowledged'&&r.value.batchReceipt),false);
 docsOf(state)[0].value.state='expired';docsOf(state)[0].value.lastError='delivery_expired';const expired=materializeIntervalOutbox(state,contract)[0];assert.equal(expired.value.batchReceipt,null);assert.equal(hasCompleteIntervalAck(expired,contract),false);assert.equal(freezeOutbox([expired],contract)[0].originalReceipt,null);
});
test('foreign-owner archive with internally consistent metadata cannot join this owner',()=>{
 const state=separateScene(),archive=docsOf(state)[1];docsOf(state)[1]=rawDocument(archive.namespace,archive.id,archive.value,{...studyOwner,accountId:'foreign'});assert.throws(()=>materializeIntervalOutbox(state,contract),/owner_mismatch/);
});
test('wrong archive hash, interval, revision or receipt schema fails closed',()=>{
 for(const change of [a=>a.value.contentHash='f'.repeat(64),a=>a.value.intervalId='foreign',a=>a.value.revision=2,a=>a.value.receivedAt='not-an-instant',a=>a.value.extra='invalid']){
  const state=separateScene();change(docsOf(state)[1]);assert.throws(()=>materializeIntervalOutbox(state,contract),/ACK_binding_invalid/);
 }
});
test('archive lookup uses exact ID and database, never a different batch or another DB archive',()=>{
 const state=separateScene(),archive=docsOf(state).pop();state['rhv-study-details-v1-foreign']={documents:[archive]};assert.equal(materializeIntervalOutbox(state,contract)[0].value.batchReceipt,null);
 const other=separateScene();docsOf(other)[1]=rawDocument('interval-batch-acks','other-batch',archive.value);assert.equal(materializeIntervalOutbox(other,contract)[0].value.batchReceipt,null);
});
test('ambiguous archives, mismatched document ownerKey and forged inline receipts fail closed',()=>{
 for(const change of [d=>d.push(clone(d[1])),d=>d[1].ownerKey='foreign',d=>d[0].value.batchReceipt=clone(d[1].value)]){const state=separateScene();change(docsOf(state));assert.throws(()=>materializeIntervalOutbox(state,contract));}
});
test('valid independent recent archive materializes separately; absent recent remains missing',()=>{
 const state=separateScene(true),before=clone(state),actual=materializeIntervalOutbox(state,contract)[0];assert.ok(actual.value.batchReceipt);assert.deepEqual(actual.value.recentReceipt,docsOf(state)[2].value);assert.deepEqual(state,before);
 docsOf(state).pop();const missing=materializeIntervalOutbox(state,contract)[0];assert.deepEqual(missing.value.batchReceipt,actual.value.batchReceipt);assert.equal(missing.value.recentReceipt,null);
});
test('wrong recent hash, snapshot identity or owner cannot become a recent ACK',()=>{
 for(const change of [a=>a.value.contentHash='f'.repeat(64),a=>a.value.snapshotId='foreign',a=>a.value.receivedAt='invalid']){const state=separateScene(true);change(docsOf(state)[2]);assert.throws(()=>materializeIntervalOutbox(state,contract),/recent_ACK_binding_invalid/);}
 const state=separateScene(true),a=docsOf(state)[2];docsOf(state)[2]=rawDocument(a.namespace,a.id,a.value,{...studyOwner,deviceId:'other-device'});assert.throws(()=>materializeIntervalOutbox(state,contract),/owner_mismatch/);
});
test('rewritten raw body/hash or scope binding is rejected before ACK materialization',()=>{
 for(const change of [v=>v.bodyHash='f'.repeat(64),v=>v.batchContentHash='f'.repeat(64),v=>v.submission.batch.scope.studentId='foreign']){const state=separateScene();change(docsOf(state)[0].value);assert.throws(()=>materializeIntervalOutbox(state,contract));}
});

test('whole completion requires independently validated recent ACK when submitted',()=>{
 const state=separateScene(true),complete=materializeIntervalOutbox(state,contract)[0];assert.equal(hasCompleteIntervalAck(complete,contract),true);
 docsOf(state).pop();const partial=materializeIntervalOutbox(state,contract)[0];assert.ok(partial.value.batchReceipt);assert.equal(partial.value.recentReceipt,null);assert.equal(hasCompleteIntervalAck(partial,contract),false);assert.throws(()=>assertClosedQuarter(partial,rows,studyModel,contract),/all_submitted_ACK_lanes/);
 const frozen=freezeOutbox([partial],contract)[0];assert.equal(frozen.recentRequired,true);assert.equal(frozen.recentSnapshotId,partial.value.submission.recentState.snapshotId);assert.equal(frozen.recentContentHash,partial.value.recentContentHash);assert.equal(frozen.originalRecentReceipt,null);
 docsOf(state)[0].value.state='expired';const expiredRecent=materializeIntervalOutbox(state,contract)[0];assert.ok(expiredRecent.value.batchReceipt);assert.equal(expiredRecent.value.recentReceipt,null);assert.equal(hasCompleteIntervalAck(expiredRecent,contract),false);
});
test('whole completion rejects present but invalid recent ACK without changing batch success',()=>{
 for(const change of [r=>r.value.recentReceipt.contentHash='f'.repeat(64),r=>r.value.recentReceipt.snapshotId='foreign',r=>r.value.recentReceipt.receivedAt='invalid']){const r=materializeIntervalOutbox(separateScene(true),contract)[0];change(r);assert.ok(r.value.batchReceipt);assert.equal(hasCompleteIntervalAck(r,contract),false);assert.throws(()=>freezeOutbox([r],contract));}
 assert.equal(hasCompleteIntervalAck(materializeIntervalOutbox(separateScene(),contract)[0],contract),true);
});
function recentRecoveredScene(){
 const scene=recoveredScene();
 for(const [i,r] of scene.current.entries()){
  const s=r.value.submission;s.recentState=contract.buildStudyRecentStateSnapshot({snapshotId:'recovered-recent-'+i,scope:policy.scope,policyHash:hash(policy)},[{batch:s.batch,contentHash:hash(s.batch)}],policy.recentAnalysisPolicy);
  r.value.bodyHash=hash(s);r.value.recentContentHash=hash(s.recentState);r.value.recentReceipt={schemaVersion:1,snapshotId:s.recentState.snapshotId,contentHash:r.value.recentContentHash,receivedAt:r.value.batchReceipt.receivedAt};
 }
 const original=clone(scene.current);original[1].value.state='queued';original[1].value.batchReceipt=null;original[1].value.recentReceipt=null;scene.original=freezeOutbox(original,contract);
 const ack=scene.current[0];scene.options.lost={request:clone(ack.value.submission),response:{batch:{receipt:clone(ack.value.batchReceipt)},recentState:{receipt:clone(ack.value.recentReceipt)}}};scene.options.requests=[0,1].map(()=>({batchId:ack.id,body:JSON.stringify(ack.value.submission)}));return scene;
}
test('frozen recovery retains exact original recent receipt plus required firstlate recent binding',()=>{
 const scene=recentRecoveredScene();assert.equal(scene.original[0].recentRequired,true);assert.deepEqual(scene.original[0].originalRecentReceipt,scene.current[0].value.recentReceipt);assert.equal(scene.original[1].originalRecentReceipt,null);assertFrozenRecovery(scene.original,scene.current,scene.options,contract);
});
test('missing recent archive cannot pass whole recovery even with acknowledged batch receipt',()=>{
 for(const i of [0,1]){const scene=recentRecoveredScene();scene.current[i].value.recentReceipt=null;assert.ok(scene.current[i].value.batchReceipt);assert.equal(scene.current[i].value.state,'acknowledged');assert.throws(()=>assertFrozenRecovery(scene.original,scene.current,scene.options,contract),/all_submitted_ACK_lanes/);}
});
test('rewritten original or dropped-response recent receipt is rejected despite valid hash and batch ACK',()=>{
 for(const change of [s=>s.current[0].value.recentReceipt.receivedAt=at(900101),s=>s.options.lost.response.recentState.receipt.receivedAt=at(900101)]){const scene=recentRecoveredScene();change(scene);assert.throws(()=>assertFrozenRecovery(scene.original,scene.current,scene.options,contract));}
});
test('firstlate recent ACK must also land after profile expiry and between cutoffs',()=>{
 for(const at of ['2026-11-18T21:59:59.000Z','2026-11-19T02:00:00.000Z']){const scene=recentRecoveredScene();scene.current[1].value.recentReceipt.receivedAt=at;assert.throws(()=>assertFrozenRecovery(scene.original,scene.current,scene.options,contract),/first_late_recent_ACK/);}
});
