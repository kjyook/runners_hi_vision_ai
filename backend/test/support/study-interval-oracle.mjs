import assert from "node:assert/strict";
import { summarizeStudyInterval,mergeStudyIntervals } from "@runners-high/contracts";
import { aggregationFixture } from "./aggregation-fixtures.mjs";
import { prepareStudent } from "../../dist/aggregation/preparation.js";
import { aggregateStudentMetrics } from "../../dist/aggregation/metrics.js";
import { analyzeEpisodes } from "../../dist/aggregation/episodes.js";
const {structuredClone}=globalThis;
const yes={person_visible:"yes",phone_interaction:"no",head_down:"yes",reading_or_writing:"yes",desk_resting:"no"};
const no=Object.fromEntries(Object.keys(yes).map(k=>[k,"no"]));
const valid=r=>r.targetEligible&&r.status==="eligible"&&r.factors!==null&&r.hasReceivedObservation&&r.revision?.compatibility==="compatible"&&r.revision.submission.inferenceStatus==="success";
/** Test adapter for the actual preserved preparation output, one known scheduled stream. Not an intake authority. */
export function normalizePrepared(prepared,input) {
 const plan=input.plans[0], rows=prepared.rows.filter(r=>r.inWindow).sort((a,b)=>a.at.localeCompare(b.at)||a.key.localeCompare(b.key));
 const output=[], start=Date.parse(prepared.window.start), end=Date.parse(prepared.window.end), anchor=Date.parse(prepared.period.start);
 for(let from=start;from<end;){
  const to=Math.min(end,anchor+(Math.floor((from-anchor)/900000)+1)*900000);
  const selected=rows.map((r,i)=>({r,i})).filter(({r})=>Date.parse(r.at)>=from&&Date.parse(r.at)<to);
  const keys=new Set(prepared.expectedSlotIdsInWindow.filter(k=>{const ordinal=Number(k.slice(k.lastIndexOf(":")+1));const at=Date.parse(plan.anchorAt)+ordinal*plan.cadenceMs;return at>=from&&at<to;}));
  const captured=new Set(prepared.rows.filter(r=>r.capture!==null&&r.targetEligible&&keys.has(r.expectedSlotId)).map(r=>r.expectedSlotId)).size;
  const presence=new Set(prepared.rows.filter(r=>valid(r)&&["yes","no"].includes(r.factors.person_visible)&&keys.has(r.expectedSlotId)).map(r=>r.expectedSlotId)).size;
  const model=prepared.rows.find(r=>r.revision?.submission.model)?.revision.submission.model??null;
  const scope={facilityId:prepared.period.facilityId,studentId:prepared.studentId,deviceId:plan.deviceId,sessionId:plan.sessionId,captureStreamId:plan.captureStreamId,planId:plan.planId,policyReceiptId:"fixture-policy-receipt"};
  const header={schemaVersion:1,mode:"interval-v1",batchId:"oracle-batch-"+from,intervalId:"oracle-interval-"+from,revision:1,previousRevisionHash:null,scope,period:prepared.period,
   window:{start:new Date(from).toISOString(),end:new Date(to).toISOString()},policy:{aggregationVersion:prepared.policy.version,samplingPolicyVersion:plan.samplingPolicyVersion,analysisScheduleVersion:plan.analysisScheduleVersion,cadenceMs:plan.cadenceMs,qualityPeriodMinutes:prepared.policy.periodMinutes,model},
   clock:{clockSyncId:"fixture-clock-a",clockUncertaintyMs:0},coverage:{expectedObservations:prepared.expectedObservations===null?null:keys.size,expectedCapturedObservations:captured,coveredPresenceObservations:presence},
   sessionState:prepared.sessionState,candidates:[],limitations:prepared.limitations};
  output.push(summarizeStudyInterval(header,selected.map(({r,i})=>({at:r.at,slotOrdinal:i,status:r.status,factors:r.factors,captured:r.capture!==null,
   received:r.hasReceivedObservation,targetEligible:r.targetEligible,compatible:r.revision?.compatibility==="compatible",authorizedPhoneStudy:r.authorizedPhoneStudy,
   contiguousToPrevious:r.contiguousToPrevious,historyOriginKnown:r.historyOriginKnown,exclusionReasons:[...new Set(r.exclusionReasons)].sort()}))));
  from=to;
 }
 return output;
}
export function policyFor(prepared){return {quality:prepared.policy.quality,qualityApproved:prepared.policy.qualityEvidenceRef!==null&&(prepared.policy.modelQuality==="field_validated"||prepared.policy.mode==="research"&&prepared.policy.modelQuality==="research_validated"),attention:prepared.policy.attention,absence:prepared.policy.focus===null?null:{graceMs:prepared.policy.focus.graceMs,minReturnObservations:prepared.policy.focus.minReturnObservations,minReturnSpanMs:prepared.policy.focus.minReturnSpanMs}};}
export function preparedCases(){
 const cases=[];
 const add=(name,states,mutate=()=>{})=>{const input=aggregationFixture(states);const prepared=structuredClone(prepareStudent(input,"student-a"));mutate(prepared,input);cases.push({name,input,prepared});};
 add("stable-60-minutes",Array(60).fill("yes"));
 add("single-absence-over-15-minute-boundaries",[...Array(2).fill("yes"),...Array(43).fill("no")]);
 add("short-isolated-return-does-not-renew-grace",[...Array(2).fill("yes"),...Array(18).fill("no"),"yes",...Array(25).fill("no")]);
 add("confirmed-return-renews-grace",[...Array(2).fill("yes"),...Array(18).fill("no"),"yes","yes",...Array(25).fill("no")]);
 add("missing-breaks-absence-chain",[...Array(2).fill("yes"),...Array(18).fill("no"),"missing",...Array(25).fill("no")]);
 add("unknown-separate-from-failure",["yes","unknown",...Array(28).fill("yes")],p=>{for(const [i,status] of [[4,"failed"],[5,"skipped"],[6,"pending"]]){const r=p.rows[i];r.status=status;r.factors=null;if(status==="pending"){r.revision=null;r.hasReceivedObservation=false;}else{r.revision.submission.inferenceStatus=status;r.revision.submission.factors=null;}}});
 add("joint-behavior-and-inconsistent",Array(45).fill("yes"),p=>{for(let i=0;i<p.rows.length;i++){const r=p.rows[i];r.factors={...yes,phone_interaction:i%4===0?"yes":"no",reading_or_writing:i%3===0?"no":"yes",desk_resting:i%5===0?"yes":"no",head_down:i%7===0?"unknown":"yes"};r.revision.submission.factors=r.factors;}p.rows[2].status="inconsistent";p.rows[2].factors={...no,reading_or_writing:"yes"};p.rows[2].exclusionReasons=["inconsistent_observation"];});
 add("repeated-phone-in-distinct-periods",Array(45).fill("yes"),p=>{for(const r of p.rows){const minute=(Date.parse(r.at)-Date.parse(p.period.start))/60000;if(minute<4||minute>=20&&minute<24)r.factors={...yes,phone_interaction:"yes"};}});
 add("single-long-rest-is-not-repetition",Array(45).fill("yes"),p=>{for(const r of p.rows)r.factors={...yes,desk_resting:"yes",reading_or_writing:"no"};});
 add("authorized-phone-study-context",Array(45).fill("yes"),p=>{for(const r of p.rows){r.factors={...yes,phone_interaction:"yes"};r.authorizedPhoneStudy=true;}});
 add("nonanalysis-rows-ignored-by-episodes",Array(45).fill("no"),p=>{for(const i of [10,20]){p.rows[i].targetEligible=false;p.rows[i].status="excluded";p.rows[i].exclusionReasons=["not_analysis_target"];}
  // Prepared coverage is authoritative for the fixture; no eligible capture occupies these expected slots.
  p.expectedCapturedObservations-=2;});
 add("source-gap-breaks-episodes",Array(45).fill("no"),p=>{p.rows[16].contiguousToPrevious=false;p.rows[16].historyOriginKnown=false;});
 add("unverified-quality-stays-limited",Array(45).fill("yes"),p=>{p.policy.modelQuality="unverified";p.policy.qualityEvidenceRef=null;});
 add("unconfigured-attention-and-absence",["yes","no","no"],p=>{p.policy.attention=null;p.policy.focus=null;});
 // Actual 20-second cadence, preserving source preparation and scheduled/actual coverage independently.
 for(const jitter of [false,true]){
  const original=aggregationFixture([...Array(6).fill("yes"),...Array(174).fill("no")]);
  const origin=Date.parse(original.period.start);
  const scale=v=>Array.isArray(v)?v.map(scale):v!==null&&typeof v==="object"?Object.fromEntries(Object.entries(v).map(([k,x])=>[k,scale(x)])):
   typeof v==="string"&&/^2026-11-03T/.test(v)?new Date(origin+Math.round((Date.parse(v)-origin)/3)).toISOString():v;
  const input=scale(original);input.plans[0].cadenceMs=20000;
  if(jitter)for(let i=0;i<input.captures.length;i++){if(i%5===3)input.captures[i].submission.capturedAt=new Date(Date.parse(input.captures[i].submission.capturedAt)+100).toISOString();}
  cases.push({name:jitter?"20-second-jitter-max-gap-preserved":"20-second-sustained-absence",input,prepared:prepareStudent(input,"student-a")});
 }
 return cases;
}
function episodeView(e){return {reason:e.reason,sessionId:e.sessionId,firstObservedAt:e.firstObservedAt,lastObservedAt:e.lastObservedAt,observationCount:e.observationCount??e.captureIds.length,maxObservedGapMs:e.maxObservedGapMs,status:e.status};}
function findingView(e){return {reason:e.reason,kind:e.kind,periodKeys:e.periodKeys};}
export function compareToPreservedSource(item){
 const {prepared,input}=item, sourceEpisodes=analyzeEpisodes(prepared), source=aggregateStudentMetrics(prepared,sourceEpisodes),batches=normalizePrepared(prepared,input),policy=policyFor(prepared),merged=mergeStudyIntervals(batches,policy);
 const shared=["counts","captureCoverage","presenceCoverage","absenceRatio","jointStudyObservation","headWithReading","headWithResting","factorUnknownCounts","exclusionCounts"];
 for(const key of shared)assert.deepEqual(merged.summary[key],source[key],item.name+":"+key);
 assert.deepEqual(merged.summary.metrics,source.facts.metrics,item.name+":metrics");
 assert.deepEqual(merged.summary.periodMetrics.map(v=>({periodKey:v.periodKey,metrics:v.metrics,presenceKnown:v.presenceKnown})),source.periodMetrics,item.name+":periodMetrics");
 assert.deepEqual(merged.episodes.map(episodeView),sourceEpisodes.episodes.map(episodeView),item.name+":episodes");
 assert.deepEqual(merged.findings.map(findingView),source.findings.map(findingView),item.name+":findings");
 assert.deepEqual(merged.absence,{grace:sourceEpisodes.absence.filter(v=>v.disposition==="grace").length,charged:sourceEpisodes.absence.filter(v=>v.disposition==="charged").length,unknown:sourceEpisodes.absence.filter(v=>v.disposition==="unknown").length},item.name+":absence");
 assert.equal(merged.focusValue,null);
 return {batches,policy,merged,source};
}
