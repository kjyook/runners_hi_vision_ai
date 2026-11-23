import { summarizeStudyInterval } from "../dist/index.js";
export const base = Date.parse("2026-11-18T00:00:00.000Z");
export const at = seconds => new Date(base + seconds * 1000).toISOString();
export const model = { modelId:"fixture-a",modelArtifactSha256:"a".repeat(64),preprocessVersion:"fixture-preprocess",decisionPolicyHash:"b".repeat(64) };
export const factors = {person_visible:"yes",phone_interaction:"no",head_down:"yes",reading_or_writing:"yes",desk_resting:"no"};
export function header(start=0,end=900, expected=45, overrides={}) {
 return {schemaVersion:1,mode:"interval-v1",batchId:"batch-"+start,intervalId:"interval-"+start,revision:1,previousRevisionHash:null,
  scope:{facilityId:"facility",studentId:"student",deviceId:"device",sessionId:"session",captureStreamId:"stream",planId:"plan",policyReceiptId:"policy"},
  period:{facilityId:"facility",serviceDate:"2026-11-18",start:at(0),end:at(28800),timezone:"Asia/Seoul",dayPolicyVersion:"day-v1"},
  window:{start:at(start),end:at(end)},
  policy:{aggregationVersion:"interval-a-v1",samplingPolicyVersion:"sampling-v1",analysisScheduleVersion:"schedule-v1",cadenceMs:20000,qualityPeriodMinutes:30,model},
  clock:{clockSyncId:"clock",clockUncertaintyMs:0},
  coverage:{expectedObservations:expected,expectedCapturedObservations:expected,coveredPresenceObservations:expected},
  sessionState:"observed",candidates:[],limitations:[],...overrides};
}
export function sample(seconds, ordinal, overrides={}) {
 return {at:at(seconds),slotOrdinal:ordinal,status:"eligible",factors:{...factors},
  captured:true,received:true,targetEligible:true,compatible:true,authorizedPhoneStudy:false,
  contiguousToPrevious:ordinal>0,historyOriginKnown:ordinal===0,exclusionReasons:[],...overrides};
}
export function interval(start=0, count=45, overrides={}) {
 const samples=Array.from({length:count},(_,i)=>sample(start+i*20,start/20+i));
 return summarizeStudyInterval(header(start,start+count*20,count,overrides),samples);
}
export function analysisPolicy() {
 // Test-only permissive quality, never a field policy default.
 const rule={minObservations:2,minSpanMs:60000,prolongedSpanMs:900000,minEpisodesForRepeat:2,minPeriodsForRepeat:2};
 return {quality:{minPresenceObservations:1,minReceivedCoverage:0,minPresenceCoverage:0,minDistinctPeriods:1},
  qualityApproved:true,
  attention:{version:"fixture-attention",rules:Object.fromEntries(["absence_observed","phone_interaction_observed","desk_resting_observed"].map(reason=>[reason,{...rule}])),
   stableMinJointObservations:2,stableMinJointRatio:0.8,stableMinPresenceRatio:0.8},
  absence:{graceMs:900000,minReturnObservations:2,minReturnSpanMs:60000}};
}
export function wireCases() {
 const normal=interval();
 const missing=summarizeStudyInterval(header(0,900,3,{coverage:{expectedObservations:3,expectedCapturedObservations:1,coveredPresenceObservations:1}}),
  [sample(0,0),sample(20,1,{captured:false,received:false,compatible:false,status:"missing",factors:null,historyOriginKnown:false,contiguousToPrevious:false,exclusionReasons:["missing_expected_capture"]}),
   sample(40,2,{captured:true,received:false,compatible:false,status:"pending",factors:null,historyOriginKnown:false,contiguousToPrevious:false})]);
 const unavailable=summarizeStudyInterval(header(0,900,1,{policy:{...header().policy,model:null},coverage:{expectedObservations:1,expectedCapturedObservations:1,coveredPresenceObservations:0}}),
  [sample(0,0,{compatible:false,status:"failed",factors:null})]);
 const bads=[
  ["extra-field",{...normal,accountId:"other"}],["invalid-clock-pair",{...normal,clock:{clockSyncId:null,clockUncertaintyMs:0}}],
  ["invalid-model",{...normal,policy:{...normal.policy,model:null}}],["forged-summary",{...normal,summary:{...normal.summary,counts:{...normal.summary.counts,seated:46}}}],
  ["bad-run-time",{...normal,runs:[{...normal.runs[0],stepMs:0}]}],
  ["bad-ordinal",{...normal,runs:[{...normal.runs[0],firstSlotOrdinal:Number.MAX_SAFE_INTEGER}]}],
  ["bad-window",{...normal,window:{start:at(0),end:at(901)}}],
  ["bad-revision",{...normal,revision:2}],
  ["sparse-hash",{...normal,previousRevisionHash:"a".repeat(64)}],
 ];
 return [["normal",normal],["missing-pending",missing],["unavailable-model",unavailable],...bads].map(([name,input])=>({name,input}));
}

/** Test-only late captures split by actual base buckets and five-minute clock profiles. */
export function proofBoundaryParts(){
 const anchor=899.9,end=anchor+1200,absent=Object.fromEntries(Object.keys(factors).map(k=>[k,"no"]));
 const points=Array.from({length:60},(_,i)=>sample(anchor+i*20+0.2,i,{factors:absent}));
 const cuts=[anchor,900,anchor+300,anchor+600,anchor+900,1800,end].sort((a,b)=>a-b);
 return cuts.slice(0,-1).map((start,index)=>{
  const stop=cuts[index+1],first=Math.max(0,Math.ceil((Math.round(start*1000)-Math.round(anchor*1000))/20000)),after=Math.max(first,Math.ceil((Math.round(stop*1000)-Math.round(anchor*1000))/20000));
  const selected=points.filter(v=>v.at>=at(start)&&v.at<at(stop)),covered=selected.filter(v=>v.slotOrdinal>=first&&v.slotOrdinal<after).length;
  return summarizeStudyInterval(header(start,stop,after-first,{batchId:"proof-batch-"+index,intervalId:"proof-interval-"+index,clock:{clockSyncId:"profile-"+index,clockUncertaintyMs:0},coverage:{expectedFirstSlotOrdinal:first,expectedObservations:after-first,expectedCapturedObservations:covered,coveredPresenceObservations:covered}}),selected);
 });
}
