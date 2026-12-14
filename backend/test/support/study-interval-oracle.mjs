import assert from "node:assert/strict";
import { summarizeStudyInterval,mergeStudyIntervals } from "@runners-high/contracts";
import { aggregationFixture,at } from "./aggregation-fixtures.mjs";
import { prepareStudent } from "../../dist/aggregation/preparation.js";
import { aggregateStudentMetrics } from "../../dist/aggregation/metrics.js";
import { analyzeEpisodes } from "../../dist/aggregation/episodes.js";
const {structuredClone}=globalThis;
const yes={person_visible:"yes",phone_interaction:"no",head_down:"yes",reading_or_writing:"yes",desk_resting:"no"};
const no=Object.fromEntries(Object.keys(yes).map(k=>[k,"no"]));
const valid=r=>r.targetEligible&&r.status==="eligible"&&r.factors!==null&&r.hasReceivedObservation&&r.revision?.compatibility==="compatible"&&r.revision.submission.inferenceStatus==="success";
/** Test adapter for one scheduled stream. Ordinals come from actual expected slots, never raw row order or captureSequence. */
function scheduledOrdinal(row) {
 if(row.capture!==null&&row.exclusionReasons.includes("not_analysis_target"))return null;
 assert.ok(row.expectedSlotId!==null,"fixture_requires_actual_scheduled_analysis_slot");
 const ordinal=Number(row.expectedSlotId.slice(row.expectedSlotId.lastIndexOf(":")+1));
 assert.ok(Number.isSafeInteger(ordinal)&&ordinal>=0,"fixture_requires_valid_scheduled_analysis_ordinal");
 return ordinal;
}
function twentySecond(input) {
 const origin=Date.parse(input.period.start);
 const scale=v=>Array.isArray(v)?v.map(scale):v!==null&&typeof v==="object"?Object.fromEntries(Object.entries(v).map(([k,x])=>[k,scale(x)])):
  typeof v==="string"&&/^2026-11-03T/.test(v)?new Date(origin+Math.round((Date.parse(v)-origin)/3)).toISOString():v;
 const result=scale(input);result.plans[0].cadenceMs=20000;return result;
}
function addGeneralCapture(input,minute) {
 const capture=structuredClone(input.captures[0]),observation=structuredClone(input.observations[0]);
 const captureId="general-capture-"+minute;
 Object.assign(capture,{receivedAt:at(minute+0.01)});
 Object.assign(capture.submission,{captureId,captureSequence:1000+Math.round(minute*60000),capturedAt:at(minute),capturePurpose:"general",analysisEligibility:"ineligible",analysisSlotId:null});
 capture.submission.imageRef.evidenceId="general-evidence-"+minute;
 observation.captureReceivedAt=capture.receivedAt;observation.revision.receivedAt=at(minute+0.02);
 Object.assign(observation.revision.submission,{captureId,observationId:"general-observation-"+minute,analyzedAt:at(minute+0.01)});
 observation.revision.submission.focus.captureId=captureId;
 input.captures.push(capture);input.observations.push(observation);
}
export function normalizePrepared(prepared,input,cuts=[],withProof=false) {
 const rows=prepared.rows.filter(r=>r.inWindow).sort((a,b)=>a.at.localeCompare(b.at)||a.key.localeCompare(b.key));
 const output=[], start=Date.parse(prepared.window.start), end=Date.parse(prepared.window.end), anchor=Date.parse(prepared.period.start);
 for(let from=start;from<end;){
  const to=Math.min(end,anchor+(Math.floor((from-anchor)/900000)+1)*900000,...cuts.filter(at=>at>from));
  const matchingPlans=input.plans.filter(p=>Date.parse(p.start)<=from&&Date.parse(p.end)>=to);
  assert.equal(matchingPlans.length,1,"fixture_requires_one_plan_for_each_partial_window");const plan=matchingPlans[0];
  const selected=rows.filter(r=>Date.parse(r.at)>=from&&Date.parse(r.at)<to);
  const keys=new Set(prepared.expectedSlotIdsInWindow.filter(k=>{if(!k.startsWith(plan.planId+":"))return false;const ordinal=Number(k.slice(k.lastIndexOf(":")+1));const at=Date.parse(plan.anchorAt)+ordinal*plan.cadenceMs;return at>=from&&at<to;}));
  const captured=new Set((withProof?selected:prepared.rows).filter(r=>r.capture!==null&&r.targetEligible&&keys.has(r.expectedSlotId)).map(r=>r.expectedSlotId)).size;
  const presence=new Set((withProof?selected:prepared.rows).filter(r=>valid(r)&&["yes","no"].includes(r.factors.person_visible)&&keys.has(r.expectedSlotId)).map(r=>r.expectedSlotId)).size;
  const model=prepared.rows.find(r=>r.revision?.submission.model)?.revision.submission.model??null;
  const scope={facilityId:prepared.period.facilityId,studentId:prepared.studentId,deviceId:plan.deviceId,sessionId:plan.sessionId,captureStreamId:plan.captureStreamId,planId:plan.planId,policyReceiptId:"fixture-policy-receipt"};
  const header={schemaVersion:1,mode:"interval-v1",batchId:"oracle-batch-"+from,intervalId:"oracle-interval-"+from,revision:1,previousRevisionHash:null,scope,period:prepared.period,
   window:{start:new Date(from).toISOString(),end:new Date(to).toISOString()},policy:{aggregationVersion:prepared.policy.version,samplingPolicyVersion:plan.samplingPolicyVersion,analysisScheduleVersion:plan.analysisScheduleVersion,cadenceMs:plan.cadenceMs,qualityPeriodMinutes:prepared.policy.periodMinutes,model},
   clock:{clockSyncId:"fixture-clock-a",clockUncertaintyMs:0},coverage:{expectedObservations:prepared.expectedObservations===null?null:keys.size,expectedCapturedObservations:captured,coveredPresenceObservations:presence,...(withProof?{expectedFirstSlotOrdinal:Math.max(0,Math.ceil((from-Date.parse(plan.anchorAt))/plan.cadenceMs))}:{})},
   sessionState:prepared.sessionState,candidates:[],limitations:prepared.limitations};
  output.push(summarizeStudyInterval(header,selected.map(r=>({at:r.at,slotOrdinal:scheduledOrdinal(r),status:r.status,factors:r.factors,captured:r.capture!==null,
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
 // Real input: extra general photos consume no expected analysis slots. Full analysis capture coverage remains 45/45.
 const generalInput=aggregationFixture(Array(45).fill("no"));for(const minute of [10.5,14.5,20.5])addGeneralCapture(generalInput,minute);
 cases.push({name:"nonanalysis-rows-ignored-by-episodes",input:generalInput,prepared:prepareStudent(generalInput,"student-a")});
 // A general photo cannot replace an expected analysis photo: source preparation must produce missing slot 10.
 const missingInput=aggregationFixture(Array.from({length:45},(_,i)=>i===10?"missing":"no"));addGeneralCapture(missingInput,10.5);
 cases.push({name:"nonanalysis-photo-does-not-fill-missing-analysis-slot",input:missingInput,prepared:prepareStudent(missingInput,"student-a")});
 // A partial interval consisting only of a general photo is neither an expected nor a missing analysis slot.
 const partialGeneral=aggregationFixture(["yes","yes"]);for(const row of partialGeneral.observations)row.revision.submission.factors.phone_interaction="yes";addGeneralCapture(partialGeneral,1/6);
 cases.push({name:"general-only-partial-block-preserves-analysis-continuity",input:partialGeneral,prepared:prepareStudent(partialGeneral,"student-a"),cuts:[Date.parse(partialGeneral.period.start)+5000,Date.parse(partialGeneral.period.start)+15000]});
 const partialEmpty=aggregationFixture(["yes","yes"]);for(const row of partialEmpty.observations)row.revision.submission.factors.phone_interaction="yes";
 cases.push({name:"empty-zero-expected-partial-block-preserves-analysis-continuity",input:partialEmpty,prepared:prepareStudent(partialEmpty,"student-a"),cuts:[Date.parse(partialEmpty.period.start)+5000,Date.parse(partialEmpty.period.start)+15000]});
 add("source-gap-breaks-episodes",Array(45).fill("no"),p=>{p.rows[16].contiguousToPrevious=false;p.rows[16].historyOriginKnown=false;});
 add("unverified-quality-stays-limited",Array(45).fill("yes"),p=>{p.policy.modelQuality="unverified";p.policy.qualityEvidenceRef=null;});
 add("unconfigured-attention-and-absence",["yes","no","no"],p=>{p.policy.attention=null;p.policy.focus=null;});
 // Actual 20-second cadence, preserving source preparation and scheduled/actual coverage independently.
 for(const jitter of [false,true]){
  const original=aggregationFixture([...Array(6).fill("yes"),...Array(174).fill("no")]);
  const input=twentySecond(original);
  if(jitter)for(let i=0;i<input.captures.length;i++){if(i%5===3)input.captures[i].submission.capturedAt=new Date(Date.parse(input.captures[i].submission.capturedAt)+100).toISOString();}
  cases.push({name:jitter?"20-second-jitter-max-gap-preserved":"20-second-sustained-absence",input,prepared:prepareStudent(input,"student-a")});
 }
 // Review regressions originate in real raw capture/observation inputs, then use untouched preparation.
 for(const reason of ["phone","absence"]){
  const input=twentySecond(aggregationFixture(Array.from({length:45},(_,i)=>i===0||i===44?reason==="phone"?"yes":"no":"missing")));
  if(reason==="phone")for(const row of input.observations)row.revision.submission.factors.phone_interaction="yes";
  cases.push({name:"raw-two-"+reason+"-observations-have-43-missing-slots",input,prepared:prepareStudent(input,"student-a")});
 }
 const inconsistent=aggregationFixture(Array(6).fill("no"));
 for(const [i,key] of ["head_down","phone_interaction","reading_or_writing","desk_resting"].entries())inconsistent.observations[i].revision.submission.factors[key]="yes";
 inconsistent.observations[4].revision.submission.factors={...no,head_down:"unknown",reading_or_writing:"unknown"};
 inconsistent.observations[5].revision.submission.factors={...yes,person_visible:"unknown"};
 cases.push({name:"raw-absent-positive-behavior-normalizes-to-inconsistent",input:inconsistent,prepared:prepareStudent(inconsistent,"student-a")});
 // Same stream/session, two nonoverlapping plans: expected ordinals are local to each plan.
 const plans=aggregationFixture(Array(30).fill("no"));plans.plans[0].end=at(15);
 plans.plans.push({...plans.plans[0],planId:"plan-next",start:at(15),end:at(30),anchorAt:at(15),slotIdPrefix:"slot-next"});
 for(let i=15;i<plans.captures.length;i++)plans.captures[i].submission.analysisSlotId="slot-next_"+(i-15);
 cases.push({name:"new-plan-in-same-stream-restarts-analysis-ordinal",input:plans,prepared:prepareStudent(plans,"student-a")});
 return cases;
}
function episodeView(e){return {reason:e.reason,sessionId:e.sessionId,firstObservedAt:e.firstObservedAt,lastObservedAt:e.lastObservedAt,observationCount:e.observationCount??e.captureIds.length,maxObservedGapMs:e.maxObservedGapMs,status:e.status};}
function findingView(e){return {reason:e.reason,kind:e.kind,periodKeys:e.periodKeys};}
export function compareToPreservedSource(item){
 const {prepared,input}=item, sourceEpisodes=analyzeEpisodes(prepared), source=aggregateStudentMetrics(prepared,sourceEpisodes),batches=normalizePrepared(prepared,input,item.cuts,item.withProof),policy=policyFor(prepared),merged=mergeStudyIntervals(batches,policy);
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

/** Deliberately sparse intake claims retain real ordinals but lie about continuity; compare behavior to the source's explicit missing rows. */
export function compareSparseClaimsToSource(item) {
 const {prepared,input}=item;
 const full=normalizePrepared(prepared,input);assert.equal(full.length,1,"review_fixture_is_one_15_minute_bucket");
 const h=Object.fromEntries(Object.entries(full[0]).filter(([key])=>key!=="runs"&&key!=="summary"));
 const captured=prepared.rows.filter(r=>r.capture!==null);
 const batch=summarizeStudyInterval(h,captured.map((r,i)=>({at:r.at,slotOrdinal:scheduledOrdinal(r),status:r.status,factors:r.factors,captured:true,received:r.hasReceivedObservation,targetEligible:r.targetEligible,
  compatible:r.revision?.compatibility==="compatible",authorizedPhoneStudy:r.authorizedPhoneStudy,contiguousToPrevious:i>0,historyOriginKnown:r.historyOriginKnown,exclusionReasons:r.exclusionReasons})));
 const policy=policyFor(prepared),merged=mergeStudyIntervals([batch],policy),source=analyzeEpisodes(prepared);
 assert.deepEqual(merged.episodes.map(episodeView),source.episodes.map(episodeView),item.name+":sparse-claimed-gap-episodes");
 assert.deepEqual(merged.absence,{grace:source.absence.filter(v=>v.disposition==="grace").length,charged:source.absence.filter(v=>v.disposition==="charged").length,unknown:source.absence.filter(v=>v.disposition==="unknown").length},item.name+":sparse-claimed-gap-absence");
 // Omitted missing rows are not synthesized into raw row counters; expected-slot coverage and ordinal gaps remain explicit.
 assert.equal(batch.summary.counts.missingExpected,0);assert.equal(prepared.rows.filter(r=>r.kind==="missing").length,43);
 return {batch,policy,merged};
}

/** Real plan START 100ms before a base boundary; actual capture is 200ms after each scheduled instant. */
export function boundaryProofCases(){
 const shift=899900,origin=Date.parse(at(0));
 const shifted=value=>Array.isArray(value)?value.map(shifted):value!==null&&typeof value==="object"?Object.fromEntries(Object.entries(value).map(([k,v])=>[k,shifted(v)])):
  typeof value==="string"&&/^2026-11-03T/.test(value)?new Date(Date.parse(value)+shift).toISOString():value;
 const make=(name,mutation=()=>{})=>{
  const input=shifted(twentySecond(aggregationFixture(Array(60).fill("no"))));input.period.start=at(0);
  for(const capture of input.captures)capture.submission.capturedAt=new Date(Date.parse(capture.submission.capturedAt)+200).toISOString();
  mutation(input);const cuts=Array.from({length:3},(_,i)=>origin+shift+(i+1)*300000);
  return {name,input,prepared:prepareStudent(input,"student-a"),cuts,withProof:true};
 };
 return [make("proof-base-and-five-minute-profile-boundaries"),
  make("proof-confirmed-prefix-excludes-external-actual",input=>{
   const cutoff=new Date(origin+900000).toISOString();input.window.end=cutoff;
   input.captures=input.captures.filter(v=>v.submission.capturedAt<cutoff);const known=new Set(input.captures.map(v=>v.submission.captureId));input.observations=input.observations.filter(v=>known.has(v.revision.submission.captureId));
  }),
  make("proof-recent-start-excludes-previous-scheduled-slot",input=>{input.window.start=new Date(origin+900000).toISOString();}),
  make("proof-missing-boundary-slot-stays-missing",input=>{input.captures=input.captures.filter(v=>v.submission.captureSequence!==45);input.observations=input.observations.filter(v=>v.revision.submission.captureId!=="capture-45");}),
  make("proof-unknown-boundary-slot-stays-unknown",input=>{input.observations[45].revision.submission.factors=Object.fromEntries(Object.keys(yes).map(k=>[k,"unknown"]));}),
  make("proof-failed-boundary-slot-has-capture-only",input=>{const s=input.observations[45].revision.submission;s.inferenceStatus="failed";s.factors=null;s.focus=null;}),
  make("proof-pending-boundary-slot-has-capture-only",input=>{input.observations=input.observations.filter(v=>v.revision.submission.captureId!=="capture-45");})];
}
