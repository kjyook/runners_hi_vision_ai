import assert from "node:assert/strict";
import test from "node:test";
const { structuredClone } = globalThis;
import {createHash} from "node:crypto";
import {
 canonicalStudyInterval,decodeStudyFactorState,encodeStudyFactorState,summarizeStudyInterval,validateStudyIntervalBatch,
 validateStudyIntervalResult,studyIntervalReceiptMatches,mergeStudyIntervals,mergeStudyIntervalsForEvidence,STUDY_INTERVAL_LIMITS,summarizeStudyIntervalRuns,hasInconsistentStudyFactors,
} from "../dist/index.js";
import {at,header,sample,interval,analysisPolicy,factors,wireCases,proofBoundaryParts} from "./study-interval-fixtures.mjs";

test("all five-factor joint states round-trip without losing unknown",()=>{
 for(let code=0;code<243;code++)assert.equal(encodeStudyFactorState(decodeStudyFactorState(code)),code);
 for(const code of [-1,243,NaN,0.5])assert.throws(()=>decodeStudyFactorState(code));
});
test("45 A observations become one exact run retaining every count and denominator",()=>{
 const b=interval();assert.equal(b.runs.length,1);assert.equal(b.runs[0].count,45);
 assert.deepEqual(b.summary.metrics.reading_or_writing,{numerator:45,denominator:45,value:1});
 assert.deepEqual(b.summary.jointStudyObservation,{numerator:45,denominator:45,value:1});
 assert.equal(b.summary.counts.capturesReceived,45);assert.equal(b.summary.counts.seated,45);
 assert.equal(b.summary.captureCoverage.denominator,45);assert.equal(validateStudyIntervalBatch(b).ok,true);
 assert.equal("captureIds" in b,false);assert.equal("observations" in b,false);assert.ok(JSON.stringify(b).length<5000);
});
test("joint co-occurrence is not the product of separate marginals",()=>{
 const h=header(0,900,2);
 const a=summarizeStudyInterval(h,[sample(0,0,{factors:{...factors,phone_interaction:"yes"}}),sample(20,1,{factors:{...factors,reading_or_writing:"no"}})]);
 const b=summarizeStudyInterval(h,[sample(0,0),sample(20,1,{factors:{...factors,phone_interaction:"yes",reading_or_writing:"no"}})]);
 assert.deepEqual(a.summary.metrics.phone_interaction,b.summary.metrics.phone_interaction);
 assert.deepEqual(a.summary.metrics.reading_or_writing,b.summary.metrics.reading_or_writing);
 assert.equal(a.summary.jointStudyObservation.numerator,0);assert.equal(b.summary.jointStudyObservation.numerator,1);
});
test("authorized phone study remains in ordinary metrics and leaves joint-study denominator",()=>{
 const b=summarizeStudyInterval(header(0,900,2),[sample(0,0),sample(20,1,{authorizedPhoneStudy:true,factors:{...factors,phone_interaction:"yes"}})]);
 assert.equal(b.summary.metrics.phone_interaction.numerator,1);assert.equal(b.summary.jointStudyObservation.denominator,1);
 assert.equal(b.summary.exclusionCounts.focus_authorized_phone_study,1);
});
test("strict wire keeps unavailable model, failure, missing and five unknowns distinct",()=>{
 for(const c of wireCases())assert.equal(validateStudyIntervalBatch(c.input).ok,["normal","missing-pending","unavailable-model"].includes(c.name),c.name);
 const h=header(0,900,1);h.coverage.coveredPresenceObservations=0;
 const b=summarizeStudyInterval(h,[sample(0,0,{status:"unknown",factors:Object.fromEntries(Object.keys(factors).map(k=>[k,"unknown"]))})]);
 assert.equal(b.summary.counts.unknownPresence,1);assert.equal(b.summary.counts.failed,0);assert.equal(b.summary.metrics.person_visible.denominator,0);
});
test("jitter, explicit discontinuity and quality-period boundaries split runs",()=>{
 const b=summarizeStudyInterval(header(0,900,4),[sample(0,0),sample(20,1),sample(41,2),sample(61,3,{contiguousToPrevious:false})]);
 assert.equal(b.runs.length,3);
 const h=header(0,900,45);h.policy.qualityPeriodMinutes=10;
 const split=summarizeStudyInterval(h,Array.from({length:45},(_,i)=>sample(i*20,i)));
 assert.equal(split.runs.length,2);assert.deepEqual(split.summary.periodMetrics.map(p=>p.presenceKnown),[30,15]);
 assert.throws(()=>summarizeStudyInterval(header(),[sample(0,0),sample(0,1)]));
 assert.throws(()=>summarizeStudyInterval(header(),[sample(0,0),sample(20,0)]));
});
test("scheduled-slot coverage is distinct from actual-time capture count",()=>{
 const b=summarizeStudyInterval(header(),Array.from({length:44},(_,i)=>sample(i*20,i)));
 assert.equal(b.summary.counts.capturesReceived,44);assert.equal(b.summary.captureCoverage.numerator,45);assert.equal(b.summary.presenceCoverage.numerator,45);
});
test("wire snapshots reject getters, sparse arrays, cycles, hidden or oversized data and detach aliases",()=>{
 const normal=interval();let reads=0;
 const getter={...normal};Object.defineProperty(getter,"scope",{enumerable:true,get(){reads++;return normal.scope;}});
 assert.equal(validateStudyIntervalBatch(getter).ok,false);assert.equal(reads,0);
 const hidden={...normal};Object.defineProperty(hidden,"secret",{value:1});assert.equal(validateStudyIntervalBatch(hidden).ok,false);
 const cycle={...normal};cycle.summary=cycle;assert.equal(validateStudyIntervalBatch(cycle).ok,false);
 assert.equal(validateStudyIntervalBatch({...normal,runs:new Array(1)}).ok,false);
 assert.equal(validateStudyIntervalBatch({...normal,runs:Array(STUDY_INTERVAL_LIMITS.maxRuns+1).fill(normal.runs[0])}).ok,false);
 const copy=structuredClone(normal),result=validateStudyIntervalBatch(copy);assert.equal(result.ok,true);
 copy.scope.studentId="other";assert.equal(result.value.scope.studentId,"student");assert.ok(Object.isFrozen(result.value));
 assert.throws(()=>{result.value.summary.counts.seated=999;},TypeError);
});
test("receipt matching requires the exact canonical body hash",()=>{
 const b=interval(),hash=createHash("sha256").update(canonicalStudyInterval(b)).digest("hex");
 const receipt={schemaVersion:1,batchId:b.batchId,intervalId:b.intervalId,revision:b.revision,contentHash:hash,receivedAt:at(901)};
 for(const status of ["accepted","duplicate"]){
  const r={status,receipt};assert.equal(validateStudyIntervalResult(r).ok,true);assert.equal(studyIntervalReceiptMatches(b,r,hash),true);
  assert.equal(studyIntervalReceiptMatches(b,{status,receipt:{...receipt,contentHash:"c".repeat(64)}},hash),false);
  assert.equal(studyIntervalReceiptMatches(b,r,"not-a-hash"),false);
 }
 assert.equal(validateStudyIntervalResult({status:"accepted",receipt:{...receipt,untrusted:true}}).ok,false);
 assert.equal(validateStudyIntervalResult({status:"rejected",reason:"outside_session"}).ok,true);
 assert.equal(validateStudyIntervalResult({status:"conflict",reason:"made_up"}).ok,false);
});
test("merge is permutation/duplicate invariant and rejects overlap, wrong scope and unselected revisions",()=>{
 const a=interval(),b=interval(900),x=mergeStudyIntervals([a,b],analysisPolicy());
 assert.deepEqual(x,mergeStudyIntervals([b,a,a],analysisPolicy()));assert.equal(x.summary.counts.capturesReceived,90);
 assert.equal(x.summary.jointStudyObservation.numerator,90);assert.equal(x.focusValue,null);assert.equal(x.quality,"sufficient");assert.equal(x.latestObservedAt,at(1780));
 const rev=summarizeStudyInterval({...header(),revision:2,previousRevisionHash:"a".repeat(64),batchId:"revised"},Array.from({length:45},(_,i)=>sample(i*20,i)));
 assert.throws(()=>mergeStudyIntervals([a,rev]),/revision_selection_required/);
 const overlap=summarizeStudyInterval({...header(),batchId:"overlap",intervalId:"overlap"},Array.from({length:45},(_,i)=>sample(i*20,i)));
 assert.throws(()=>mergeStudyIntervals([a,overlap]),/overlapping_interval/);
 assert.throws(()=>mergeStudyIntervals([a,interval(900,45,{scope:{...a.scope,studentId:"other"}})]),/scope_mismatch/);
});
test("absence grace spans interval boundaries and exact 15-minute equality is grace",()=>{
 const points=Array.from({length:60},(_,i)=>sample(i*20,i,i<4?{}:{factors:{person_visible:"no",phone_interaction:"no",head_down:"no",reading_or_writing:"no",desk_resting:"no"}}));
 const a=summarizeStudyInterval(header(),points.slice(0,45)),b=summarizeStudyInterval(header(900,1200,15),points.slice(45));
 const result=mergeStudyIntervals([a,b],analysisPolicy());assert.deepEqual(result.absence,{grace:46,charged:10,unknown:0});
 assert.equal(result.episodes.length,1);assert.equal(result.episodes[0].observationCount,56);
 assert.equal(result.episodes[0].firstObservedAt,at(80));assert.equal(result.episodes[0].lastObservedAt,at(1180));
 assert.equal(result.findings.some(f=>f.kind==="single_prolonged"),true);assert.equal(result.findings.some(f=>f.kind==="repeated_across_periods"),false);
});
function renewedAbsence({ attested = true, gap = 0, missingBoundary = false } = {}) {
 const absent = Object.fromEntries(Object.keys(factors).map(key => [key, "no"]));
 const blocks = [];
 for (let index = 0; index < 4; index++) {
  const begin = index * 300 + (index === 1 ? gap : 0);
  const end = (index + 1) * 300;
  const count = Math.ceil((end - begin) / 20);
  const scope = { ...header().scope, captureStreamId: "stream-" + index, planId: "plan-" + index, policyReceiptId: "policy-" + index };
  const renewal = index && attested ? { previousCaptureStreamId: blocks.at(-1).scope.captureStreamId,
   previousPlanId: blocks.at(-1).scope.planId, previousPlanStoppedAt: blocks.at(-1).window.end } : undefined;
  const uncovered = missingBoundary && index === 0;
  const points = Array.from({ length: count }, (_, ordinal) => {
   if (uncovered && ordinal === count - 1) return sample(begin + ordinal * 20, ordinal, {
    status: "missing", factors: null, captured: false, received: false, compatible: false,
    historyOriginKnown: false, contiguousToPrevious: false, exclusionReasons: ["missing_expected_capture"],
   });
   return sample(begin + ordinal * 20, ordinal, index === 0 && ordinal < 4 ? {} : { factors: absent });
  });
  blocks.push(summarizeStudyInterval(header(begin, end, count, { scope, ...(renewal && { renewal }),
   coverage: { expectedFirstSlotOrdinal: 0, expectedObservations: count,
    expectedCapturedObservations: count - Number(uncovered), coveredPresenceObservations: count - Number(uncovered) } }), points));
 }
 return blocks;
}
test("verified lease boundaries preserve the same 15-minute absence and source-local evidence keys", () => {
 const batches = renewedAbsence();
 const merged = mergeStudyIntervals(batches, analysisPolicy());
 assert.deepEqual(merged.absence, { grace: 46, charged: 10, unknown: 0 });
 assert.equal(merged.episodes.length, 1);
 assert.equal(merged.episodes[0].observationCount, 56);
 assert.equal(merged.quality, "sufficient");
 assert.ok(merged.findings.some(finding => finding.kind === "single_prolonged"));
 const evidence = mergeStudyIntervalsForEvidence(batches, analysisPolicy());
 assert.equal(evidence.quality, "sufficient");
 assert.deepEqual(evidence.episodes.map(episode => episode.captureStreamId), ["stream-0","stream-1","stream-2","stream-3"]);
});
test("automatic renewal tolerates its bounded handover gap and never fills missing observations", () => {
 const withGap = mergeStudyIntervals(renewedAbsence({ gap: 4 }), analysisPolicy());
 assert.equal(withGap.episodes.length, 1);
 assert.equal(withGap.summary.counts.observationsReceived, 60);
 assert.equal(withGap.summary.captureCoverage.denominator, 60);
 assert.ok(!withGap.limitations.includes("interval_gap"));
 const aged = mergeStudyIntervals(renewedAbsence({ gap: 21 }), analysisPolicy());
 assert.ok(aged.limitations.includes("interval_gap"));
 assert.equal(aged.absence.charged, 0);
 const missing = mergeStudyIntervals(renewedAbsence({ missingBoundary: true }), analysisPolicy());
 assert.equal(missing.absence.charged, 0);
 const manual = mergeStudyIntervals(renewedAbsence({ attested: false }), analysisPolicy());
 assert.equal(manual.absence.charged, 0);
 assert.equal(manual.episodes.length, 4);
});
test("renewal marker rejects nonzero first slots, self reference, or stop after the new start", () => {
 const successor = renewedAbsence()[1];
 for (const patch of [{ renewal: null },
  { renewal: { ...successor.renewal, previousCaptureStreamId: successor.scope.captureStreamId } },
  { renewal: { ...successor.renewal, previousPlanStoppedAt: at(301) } },
  { coverage: { ...successor.coverage, expectedFirstSlotOrdinal: 1 } }]) {
  assert.equal(validateStudyIntervalBatch({ ...successor, ...patch }).ok, false);
 }
});

test("missing and isolated presence never issue a fresh absence grace",()=>{
 const absent={person_visible:"no",phone_interaction:"no",head_down:"no",reading_or_writing:"no",desk_resting:"no"};
 const points=Array.from({length:45},(_,i)=>sample(i*20,i,{factors:absent}));
 points[20]=sample(400,20,{factors:null,status:"missing",captured:false,received:false,compatible:false,contiguousToPrevious:false,historyOriginKnown:false,exclusionReasons:["missing_expected_capture"]});
 points[25]=sample(500,25);
 const h=header();h.coverage={expectedObservations:45,expectedCapturedObservations:44,coveredPresenceObservations:44};
 const result=mergeStudyIntervals([summarizeStudyInterval(h,points)],analysisPolicy());
 assert.equal(result.absence.charged,0);assert.equal(result.absence.grace,20);assert.equal(result.absence.unknown,23);assert.equal(result.episodes.length,3);
});
test("quality stays unverified without trusted policy and incompatible period mixing is rejected",()=>{
 const a=interval(),b=interval(900),unverified=mergeStudyIntervals([a,b]);
 assert.equal(unverified.quality,"limited");assert.ok(unverified.limitations.includes("quality_unverified"));
 assert.equal(unverified.findings.some(f=>f.kind==="stable_study_observation"),false);
 assert.throws(()=>mergeStudyIntervals([a,interval(900,45,{policy:{...b.policy,qualityPeriodMinutes:15}})]),/quality_period_mismatch/);
});

test("clock profile changes split partial blocks and preserve the episode across them",()=>{
 const phone={...factors,phone_interaction:"yes"};
 const a=summarizeStudyInterval(header(0,300,15),Array.from({length:15},(_,i)=>sample(i*20,i,{factors:phone})));
 const b=summarizeStudyInterval(header(300,900,30,{clock:{clockSyncId:"clock-next",clockUncertaintyMs:0.125}}),Array.from({length:30},(_,i)=>sample(300+i*20,15+i,{factors:phone})));
 const merged=mergeStudyIntervals([a,b],analysisPolicy());
 assert.equal(merged.episodes.length,1);assert.equal(merged.episodes[0].observationCount,45);
 assert.equal(merged.episodes[0].maxObservedGapMs,20000);assert.equal(merged.summary.captureCoverage.denominator,45);
 assert.equal(validateStudyIntervalBatch({...b,clock:{clockSyncId:null,clockUncertaintyMs:0.125}}).ok,false);
});
test("a session or source policy boundary does not join episodes or renew known absence",()=>{
 const absent=Object.fromEntries(Object.keys(factors).map(k=>[k,"no"]));
 const a=summarizeStudyInterval(header(),Array.from({length:45},(_,i)=>sample(i*20,i,{factors:absent})));
 const original=header(900,1800,45);
 const b=summarizeStudyInterval({...original,scope:{...original.scope,sessionId:"session-next"}},Array.from({length:45},(_,i)=>sample(900+i*20,45+i,{factors:absent})));
 const merged=mergeStudyIntervals([a,b],analysisPolicy());assert.equal(merged.episodes.length,2);
 assert.deepEqual(merged.absence,{grace:45,charged:0,unknown:45});assert.ok(merged.limitations.includes("absence_continuity_unknown"));
 const p=summarizeStudyInterval({...original,policy:{...original.policy,analysisScheduleVersion:"new-schedule"}},Array.from({length:45},(_,i)=>sample(900+i*20,45+i,{factors:absent})));
 assert.equal(mergeStudyIntervals([a,p],analysisPolicy()).episodes.length,2);
});
test("clock unavailable and failed/pending summaries stay distinct from successful five-axis unknown",()=>{
 for(const status of ["failed","skipped","pending"]){
  const b=summarizeStudyInterval(header(0,900,1,{policy:{...header().policy,model:null},clock:{clockSyncId:null,clockUncertaintyMs:null},coverage:{expectedObservations:1,expectedCapturedObservations:1,coveredPresenceObservations:0}}),
   [sample(0,0,{status,compatible:false,received:status!=="pending",factors:null})]);
  assert.equal(b.summary.counts[status],1);assert.equal(b.summary.counts.unknownPresence,0);assert.equal(b.summary.metrics.person_visible.denominator,0);
 }
});
test("merged output is detached and deeply frozen",()=>{
 const b=structuredClone(interval()),merged=mergeStudyIntervals([b],analysisPolicy());b.scope.studentId="mutated";
 assert.equal(merged.studentId,"student");assert.ok(Object.isFrozen(merged));assert.ok(Object.isFrozen(merged.summary.counts));
 assert.ok(Object.isFrozen(merged.episodes));assert.ok(Object.isFrozen(merged.policySegments));assert.throws(()=>{merged.summary.counts.seated=0;});
});
test("Unicode/canonical numbers and prototype-named exclusion keys retain exact hash semantics",()=>{
 const a={"😀":"학습",b:[-0,1.0,1e-7,1e21]},b={b:[0,1,0.0000001,1e21],"😀":"학습"};
 const digest=v=>createHash("sha256").update(canonicalStudyInterval(v)).digest("hex");assert.equal(digest(a),digest(b));
 const body=summarizeStudyInterval(header(0,900,1),[sample(0,0,{exclusionReasons:["constructor","toString"]})]);
 assert.deepEqual(body.summary.exclusionCounts,{constructor:1,toString:1});
 const malformed=structuredClone(body);malformed.candidates=[{evidenceId:"evidence",captureId:"capture",contentHash:"a".repeat(64),mimeType:"image/jpeg",byteSize:10,capturedAt:at(0),reason:"phone_interaction_observed",episodeKey:"\ud800"}];
 assert.equal(validateStudyIntervalBatch(malformed).ok,false);
});

test("claimed continuity cannot bridge missing analysis ordinals within or across intervals",()=>{
 const no=Object.fromEntries(Object.keys(factors).map(k=>[k,"no"]));
 for(const observed of [{...factors,phone_interaction:"yes"},no]){
  const b=summarizeStudyInterval(header(0,900,45,{coverage:{expectedObservations:45,expectedCapturedObservations:2,coveredPresenceObservations:2}}),
   [sample(0,0,{factors:observed}),sample(880,44,{factors:observed,contiguousToPrevious:true})]);
  const merged=mergeStudyIntervals([b],analysisPolicy());assert.equal(merged.episodes.length,2);
  assert.ok(merged.episodes.every(e=>e.observationCount===1&&e.maxObservedGapMs===0&&e.status==="limited"));
  assert.equal(merged.findings.filter(f=>f.kind==="single_prolonged"||f.kind==="repeated_across_periods").length,0);
  if(observed.person_visible==="no")assert.deepEqual(merged.absence,{grace:1,charged:0,unknown:1});
  const first=summarizeStudyInterval(header(0,900,45,{coverage:{expectedObservations:45,expectedCapturedObservations:1,coveredPresenceObservations:1}}),[sample(0,0,{factors:observed})]);
  const next=summarizeStudyInterval(header(900,1800,45,{coverage:{expectedObservations:45,expectedCapturedObservations:1,coveredPresenceObservations:1}}),[sample(900,45,{factors:observed,contiguousToPrevious:true})]);
  const across=mergeStudyIntervals([first,next],analysisPolicy());assert.equal(across.episodes.length,2);
  if(observed.person_visible==="no")assert.deepEqual(across.absence,{grace:1,charged:0,unknown:1});
 }
});
test("absent positive behavior is rejected even with a self-consistent forged eligible summary",()=>{
 const absent=Object.fromEntries(Object.keys(factors).map(k=>[k,"no"]));
 for(const key of ["phone_interaction","head_down","reading_or_writing","desk_resting"]){
  const observed={...absent,[key]:"yes"},h=header(0,900,1);
  assert.equal(hasInconsistentStudyFactors(observed),true);
  assert.throws(()=>summarizeStudyInterval(h,[sample(0,0,{factors:observed})]));
  const b=summarizeStudyInterval(h,[sample(0,0,{factors:absent})]);
  const runs=b.runs.map(r=>({...r,code:encodeStudyFactorState(observed)}));
  const forged={...b,runs,summary:summarizeStudyIntervalRuns(h,runs)};
  assert.equal(forged.summary.counts.presenceKnown,1);assert.equal(forged.summary.counts.absent,1);
  assert.equal(validateStudyIntervalBatch(forged).ok,false);
  const inconsistent=summarizeStudyInterval(h,[sample(0,0,{factors:observed,status:"inconsistent",exclusionReasons:["inconsistent_observation"]})]);
  assert.equal(inconsistent.summary.counts.inconsistent,1);assert.equal(inconsistent.summary.counts.presenceKnown,0);
  assert.equal(mergeStudyIntervals([inconsistent],analysisPolicy()).episodes.length,0);
 }
 for(const observed of [absent,{...absent,head_down:"unknown",reading_or_writing:"unknown"},{...factors,person_visible:"unknown"}]){
  assert.equal(hasInconsistentStudyFactors(observed),false);
  const b=summarizeStudyInterval(header(0,900,1),[sample(0,0,{factors:observed,status:observed.person_visible==="unknown"?"unknown":"eligible"})]);
  assert.equal(validateStudyIntervalBatch(b).ok,true);
 }
});
test("general captures occupy no analysis ordinal and cannot interrupt consecutive analysis slots",()=>{
 const phone={...factors,phone_interaction:"yes"};
 const general=sample(10,null,{status:"excluded",targetEligible:false,contiguousToPrevious:false,historyOriginKnown:false,exclusionReasons:["not_analysis_target"]});
 const b=summarizeStudyInterval(header(0,900,2),[sample(0,0,{factors:phone}),general,sample(20,1,{factors:phone})]);
 assert.equal(b.runs[1].firstSlotOrdinal,null);assert.equal(b.summary.counts.capturesReceived,3);assert.equal(b.summary.counts.excluded,1);
 const merged=mergeStudyIntervals([b],analysisPolicy());assert.equal(merged.episodes.length,1);assert.equal(merged.episodes[0].observationCount,2);
 for(const mutation of [{firstSlotOrdinal:1},{targetEligible:true},{contiguousToPrevious:true},{historyOriginKnown:true}]){
  const runs=b.runs.map((r,i)=>i===1?{...r,...mutation}:r);
  assert.equal(validateStudyIntervalBatch({...b,runs,summary:summarizeStudyIntervalRuns(b,runs)}).ok,false);
 }
 const runs=b.runs.map((r,i)=>i===0?{...r,firstSlotOrdinal:null}:r);
 assert.equal(validateStudyIntervalBatch({...b,runs,summary:summarizeStudyIntervalRuns(b,runs)}).ok,false);
});

test("only known zero-expected partial blocks are neutral between consecutive analysis slots",()=>{
 const phone={...factors,phone_interaction:"yes"};
 const a=summarizeStudyInterval(header(0,5,1),[sample(0,0,{factors:phone})]);
 const c=summarizeStudyInterval(header(15,90,1),[sample(60,1,{factors:phone})]);
 for(const includeGeneral of [false,true]){
  const rows=includeGeneral?[sample(10,null,{status:"excluded",targetEligible:false,contiguousToPrevious:false,historyOriginKnown:false,exclusionReasons:["not_analysis_target"]})]:[];
  const middle=summarizeStudyInterval(header(5,15,0),rows);
  assert.equal(mergeStudyIntervals([a,middle,c],analysisPolicy()).episodes.length,1);
  for(const expectedObservations of [1,null]){
   const coverage={expectedObservations,expectedCapturedObservations:0,coveredPresenceObservations:0};
   const gap=summarizeStudyInterval(header(5,15,0,{coverage}),rows);
   const merged=mergeStudyIntervals([a,gap,c],analysisPolicy());assert.equal(merged.episodes.length,2);assert.equal(merged.quality,"limited");
  }
  const unresolved=summarizeStudyInterval(header(5,15,0,{sessionState:"unresolved"}),rows);
  const merged=mergeStudyIntervals([a,unresolved,c],analysisPolicy());assert.equal(merged.episodes.length,2);assert.equal(merged.quality,"limited");
 }
});

test("ordinal ranges and episode identities are local to the actual analysis plan",()=>{
 const phone={...factors,phone_interaction:"yes"};
 const a=summarizeStudyInterval(header(),[sample(0,0,{factors:phone})]);
 const h=header(900,1800,45), b=summarizeStudyInterval({...h,scope:{...h.scope,planId:"plan-next"}},[sample(900,0,{factors:phone,historyOriginKnown:false,contiguousToPrevious:true})]);
 const merged=mergeStudyIntervals([a,b],analysisPolicy());assert.equal(merged.episodes.length,2);
 assert.notEqual(merged.episodes[0].episodeKey,merged.episodes[1].episodeKey);
 const samePlan={...b,scope:{...b.scope,planId:a.scope.planId}};
 assert.throws(()=>mergeStudyIntervals([a,samePlan],analysisPolicy()),/overlapping_source_ordinal/);
});

test("optional expected slot proof is bounded and leaves legacy bodies and hashes unchanged",()=>{
 const old=interval(),bytes=canonicalStudyInterval(old);assert.equal(validateStudyIntervalBatch(old).ok,true);assert.equal(canonicalStudyInterval(validateStudyIntervalBatch(old).value),bytes);
 for(const coverage of [
  {...old.coverage,expectedFirstSlotOrdinal:null},{...old.coverage,expectedFirstSlotOrdinal:-1},
  {...old.coverage,expectedFirstSlotOrdinal:1.5},{...old.coverage,expectedFirstSlotOrdinal:Number.MAX_SAFE_INTEGER},
  {...old.coverage,expectedFirstSlotOrdinal:0,expectedObservations:null},
  {...old.coverage,expectedFirstSlotOrdinal:0,unknown:true},
 ])assert.equal(validateStudyIntervalBatch({...old,coverage}).ok,false);
 const safe=summarizeStudyInterval(header(0,1,0,{coverage:{expectedFirstSlotOrdinal:Number.MAX_SAFE_INTEGER,expectedObservations:0,expectedCapturedObservations:0,coveredPresenceObservations:0}}),[]);
 assert.equal(validateStudyIntervalBatch(safe).ok,true);
});
test("schedule proof restores late captures across base and clock boundaries without restarting absence grace",()=>{
 const parts=proofBoundaryParts(),merged=mergeStudyIntervals(parts,analysisPolicy());
 assert.equal(parts.reduce((n,b)=>n+b.coverage.expectedCapturedObservations,0),58);
 assert.equal(merged.summary.captureCoverage.numerator,60);assert.equal(merged.summary.captureCoverage.denominator,60);assert.equal(merged.summary.presenceCoverage.numerator,60);
 assert.equal(merged.episodes.length,1);assert.equal(merged.episodes[0].observationCount,60);assert.equal(merged.absence.charged,14);assert.ok(!merged.limitations.includes("missing_interval_analysis"));
 const legacy=parts.map(b=>{const coverage={...b.coverage};delete coverage.expectedFirstSlotOrdinal;return {...b,coverage};});
 assert.equal(mergeStudyIntervals(legacy,analysisPolicy()).summary.captureCoverage.numerator,58);assert.equal(mergeStudyIntervals(legacy,analysisPolicy()).episodes.length,2);
 const mixed=mergeStudyIntervals([legacy[0],...parts.slice(1)],analysisPolicy());assert.ok(mixed.limitations.includes("mixed_expected_slot_proof"));assert.equal(mixed.summary.captureCoverage.numerator,58);
});
test("proof only counts selected actual captures and the selected window's scheduled slots",()=>{
 const parts=proofBoundaryParts();
 const beforeActual=mergeStudyIntervals([parts[0]],analysisPolicy());assert.equal(beforeActual.summary.captureCoverage.numerator,0);assert.equal(beforeActual.summary.captureCoverage.denominator,1);assert.ok(beforeActual.limitations.includes("missing_interval_analysis"));
 const recent=mergeStudyIntervals(parts.slice(1),analysisPolicy());assert.equal(recent.summary.counts.capturesReceived,60);assert.equal(recent.summary.captureCoverage.numerator,59);assert.equal(recent.summary.captureCoverage.denominator,59);
});
test("overlapping or reversed expected ordinal ranges reject and separate plans do not share coverage",()=>{
 const parts=proofBoundaryParts(),second=parts[1];
 for(const start of [0,Number.MAX_SAFE_INTEGER-100]){
  const changed={...second,coverage:{...second.coverage,expectedFirstSlotOrdinal:start}};
  assert.equal(validateStudyIntervalBatch(changed).ok,true);
  const input=start===0?[parts[0],changed]:[parts[0],changed,...parts.slice(2)];
  assert.throws(()=>mergeStudyIntervals(input,analysisPolicy()),/overlapping_expected_source_ordinal/);
 }
 const changed=parts.slice(1).map(b=>({...b,scope:{...b.scope,planId:"other-plan"}}));
 const separated=mergeStudyIntervals([parts[0],...changed],analysisPolicy());assert.equal(separated.summary.captureCoverage.numerator,59);assert.equal(separated.summary.captureCoverage.denominator,60);assert.ok(separated.limitations.includes("missing_interval_analysis"));
});
