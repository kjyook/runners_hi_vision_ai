import assert from "node:assert/strict";
import test from "node:test";
import { summarizeStudyInterval, canonicalStudyInterval, studyIntervalEpisodeKey } from "@runners-high/contracts";
import { header,sample,analysisPolicy,at,factors } from "../../../packages/contracts/test/study-interval-fixtures.mjs";
import { withIntervalEvidenceCandidates } from "./interval-evidence-candidates.ts";
const phone={...factors,phone_interaction:"yes",head_down:"no",reading_or_writing:"no"};
const rest={...factors,phone_interaction:"no",head_down:"yes",reading_or_writing:"no",desk_resting:"yes"};
function batch(start,count,choose=()=>phone){return summarizeStudyInterval(header(start,start+count*20,count),Array.from({length:count},(_,i)=>sample(start+i*20,start/20+i,{factors:choose(i)})));}
function local(b){return b.runs.flatMap(run=>Array.from({length:run.count},(_,i)=>{
 const capturedAt=new Date(Date.parse(run.firstAt)+i*run.stepMs).toISOString(),ordinal=run.firstSlotOrdinal+i,captureId="capture-"+ordinal,evidenceId="evidence-"+ordinal,hash="a".repeat(64),expires=new Date(Date.parse(capturedAt)+604800000).toISOString();
 const binding={facilityId:b.scope.facilityId,studentId:b.scope.studentId,deviceId:b.scope.deviceId,captureId,evidenceId,contentHash:hash};
 return {capture:{schemaVersion:1,...b.scope,captureId,captureSequence:ordinal,capturedAt,capturePurpose:"study_analysis",samplingPolicyVersion:b.policy.samplingPolicyVersion,analysisScheduleVersion:b.policy.analysisScheduleVersion,analysisSlotId:"plan_"+ordinal,analysisEligibility:"eligible",clockSyncId:b.clock.clockSyncId,clockUncertaintyMs:0,targetScope:"assigned_study_place",imageRef:{evidenceId,contentHash:hash}},local:{status:"stored",ref:{schemaVersion:1,...binding,capturedAt,captureTimeTrust:"verified",retentionAnchor:{startedAt:capturedAt,basis:"verified_capture",reason:"verified_capture_time"},mimeType:"image/jpeg",byteSize:5,localState:"stored",localExpiresAt:expires,lastConfirmedAt:capturedAt,retentionPolicyVersion:"retention-v1"}}};
}));}
test("production structural {capture,local} input selects only repeated visible behavior and preserves summary/run bytes",()=>{
 const b=batch(0,4),refs=local(b),original=canonicalStudyInterval(b),chosen=withIntervalEvidenceCandidates(b,[],refs,analysisPolicy(),Date.parse(at(900)));
 assert.equal(chosen.candidates.length,1);assert.equal(chosen.candidates[0].captureId,"capture-0");assert.equal(chosen.candidates[0].episodeKey,studyIntervalEpisodeKey(b.scope,"phone_interaction_observed",0));
 assert.equal(canonicalStudyInterval(chosen.summary),canonicalStudyInterval(b.summary));assert.equal(canonicalStudyInterval(chosen.runs),canonicalStudyInterval(b.runs));assert.equal(canonicalStudyInterval(b),original);assert.equal("localRefs" in chosen,false);
});
test("an episode crossing partial interval/clock boundaries keeps its original shared key",()=>{
 const first=batch(0,4),second=batch(80,4);const chosen=withIntervalEvidenceCandidates(second,[first],local(second),analysisPolicy(),Date.parse(at(900)));
 assert.equal(chosen.candidates.length,1);assert.equal(chosen.candidates[0].episodeKey,studyIntervalEpisodeKey(first.scope,"phone_interaction_observed",0));assert.equal(chosen.candidates[0].captureId,"capture-4");
});
test("genuine renewal keeps candidate quality and the new photo's own plan key across a short gap",()=>{
 const first=summarizeStudyInterval(header(0,80,4,{coverage:{...header(0,80,4).coverage,expectedFirstSlotOrdinal:0}}),
  Array.from({length:4},(_,i)=>sample(i*20,i,{factors:phone})));
 const successor=header(84,184,5);
 const newBatch=summarizeStudyInterval({...successor,
  scope:{...successor.scope,captureStreamId:"next-stream",planId:"next-plan",policyReceiptId:"next-policy"},
  renewal:{previousCaptureStreamId:first.scope.captureStreamId,previousPlanId:first.scope.planId,previousPlanStoppedAt:first.window.end},
  coverage:{...successor.coverage,expectedFirstSlotOrdinal:0},
 },Array.from({length:5},(_,i)=>sample(84+i*20,i,{factors:phone})));
 const chosen=withIntervalEvidenceCandidates(newBatch,[first],local(newBatch),analysisPolicy(),Date.parse(at(900)));
 assert.equal(chosen.candidates.length,1);
 assert.equal(chosen.candidates[0].episodeKey,studyIntervalEpisodeKey(newBatch.scope,"phone_interaction_observed",0));
 const unverified={...newBatch};delete unverified.renewal;
 assert.equal(withIntervalEvidenceCandidates(unverified,[first],local(newBatch),analysisPolicy(),Date.parse(at(900))).candidates.length,0);
});
test("single phone, head alone, unknown quality, missing/denied/wrong hash/expired local photo yield no upload candidates",()=>{
 const lone=batch(0,1);assert.equal(withIntervalEvidenceCandidates(lone,[],local(lone),analysisPolicy(),Date.parse(at(900))).candidates.length,0);
 const head=batch(0,4,()=>factors);assert.equal(withIntervalEvidenceCandidates(head,[],local(head),analysisPolicy(),Date.parse(at(900))).candidates.length,0);
 const good=batch(0,4);assert.equal(withIntervalEvidenceCandidates(good,[],local(good),{...analysisPolicy(),qualityApproved:false},Date.parse(at(900))).candidates.length,0);
 for(const reason of ["missing","permission_required","hash","expired","not-observed"]){const refs=local(good);for(const row of refs){if(reason==="missing"||reason==="permission_required")row.local={status:"failed",reason,ref:null};if(reason==="hash")row.capture.imageRef.contentHash="b".repeat(64);if(reason==="expired")row.local.ref.localExpiresAt=at(0);if(reason==="not-observed"){row.capture.capturedAt=new Date(Date.parse(row.capture.capturedAt)+1).toISOString();row.local.ref.capturedAt=row.capture.capturedAt;row.local.ref.retentionAnchor.startedAt=row.capture.capturedAt;row.local.ref.lastConfirmedAt=row.capture.capturedAt;}}assert.equal(withIntervalEvidenceCandidates(good,[],refs,analysisPolicy(),Date.parse(at(900))).candidates.length,0,reason);}
});
test("at most three distinct episode/photo candidates prefer another reason without claiming a client-wide daily quota",()=>{
 const b=batch(0,14,i=>i<4||i>=5&&i<9?phone:i>=10?rest:factors);const chosen=withIntervalEvidenceCandidates(b,[],local(b),analysisPolicy(),Date.parse(at(900)));
 assert.equal(chosen.candidates.length,3);assert.deepEqual(chosen.candidates.map(c=>c.reason),["phone_interaction_observed","desk_resting_observed","phone_interaction_observed"]);assert.equal(new Set(chosen.candidates.map(c=>c.episodeKey)).size,3);
});
