// Explicit regeneration only; Java consumes the checked-in output without executing this generator.
import {createHash} from "node:crypto";
import {readFile,writeFile} from "node:fs/promises";
import {fileURLToPath,URL} from "node:url";
import {Buffer} from "node:buffer";
import {canonicalStudyInterval,validateStudyIntervalBatch,validateStudyIntervalResult,summarizeStudyInterval,mergeStudyIntervals,createObservationInputFixtures,summarizeStudyIntervalRuns,encodeStudyFactorState} from "@runners-high/contracts";
import {interval,header,sample,at,analysisPolicy,wireCases,factors,proofBoundaryParts} from "../../../packages/contracts/test/study-interval-fixtures.mjs";
import {preparedCases,boundaryProofCases,compareToPreservedSource,compareSparseClaimsToSource} from "./study-interval-oracle.mjs";
const {structuredClone}=globalThis;
const hash=v=>createHash("sha256").update(canonicalStudyInterval(v)).digest("hex");
const cases=wireCases().map(({name,input})=>{const result=validateStudyIntervalBatch(input);return {name,kind:"batch",input,...(result.ok?{expected:result.value,contentHash:hash(result.value)}:{invalid:true})};});
const unicode=summarizeStudyInterval(header(0,900,1,{clock:{clockSyncId:"clock",clockUncertaintyMs:0.125},candidates:[{evidenceId:"evidence",captureId:"capture",contentHash:"a".repeat(64),mimeType:"image/jpeg",byteSize:123,capturedAt:at(0),reason:"phone_interaction_observed",episodeKey:"학습/😀"}]}),[sample(0,0)]);
cases.push({name:"unicode-and-fractional-clock",kind:"batch",input:unicode,expected:unicode,contentHash:hash(unicode)});
const prototypeReasons=summarizeStudyInterval(header(0,900,1),[sample(0,0,{exclusionReasons:["constructor","toString"]})]);
cases.push({name:"prototype-named-reasons",kind:"batch",input:prototypeReasons,expected:prototypeReasons,contentHash:hash(prototypeReasons)});
for(const [name,mutation] of [["pending-no-model","pending"],["skipped-no-model","skipped"]]){const input=summarizeStudyInterval(header(0,900,1,{policy:{...header().policy,model:null},coverage:{expectedObservations:1,expectedCapturedObservations:1,coveredPresenceObservations:0}}),[sample(0,0,{status:mutation,compatible:false,received:mutation!=="pending",factors:null})]);cases.push({name,kind:"batch",input,expected:input,contentHash:hash(input)});}
for(const status of ["accepted","duplicate"]){const input={status,receipt:{schemaVersion:1,batchId:unicode.batchId,intervalId:unicode.intervalId,revision:unicode.revision,contentHash:hash(unicode),receivedAt:at(901)}};cases.push({name:"receipt-"+status,kind:"result",input,expected:validateStudyIntervalResult(input).value});}
for(const [status,reasons] of Object.entries({conflict:["identity_conflict","content_conflict","revision_conflict","overlapping_interval","input_mode_conflict"],rejected:["invalid_payload","unauthorized","device_denied","unverified_time","unsupported_policy","outside_session"],retryable_error:["dependency_failure","capacity_exceeded"]}))for(const reason of reasons){const input={status,reason};cases.push({name:status+":"+reason,kind:"result",input,expected:validateStudyIntervalResult(input).value});}
cases.push({name:"receipt-invalid-hash",kind:"result",input:{status:"accepted",receipt:{schemaVersion:1,batchId:unicode.batchId,intervalId:unicode.intervalId,revision:1,contentHash:"bad",receivedAt:at(901)}},invalid:true});
for(const item of preparedCases()){const {batches,policy,merged}=compareToPreservedSource(item);cases.push({name:"legacy:"+item.name,kind:"merge",input:batches,policy,expected:merged});}
for(const item of preparedCases().filter(v=>v.name.startsWith("raw-two-"))){const {batch,policy,merged}=compareSparseClaimsToSource(item);cases.push({name:"sparse-claims:"+item.name,kind:"merge",input:[batch],policy,expected:merged});}
const noBehavior=Object.fromEntries(Object.keys(factors).map(k=>[k,"no"]));
for(const key of ["phone_interaction","head_down","reading_or_writing","desk_resting"]){
 const observed={...noBehavior,[key]:"yes"},h=header(0,900,1);
 const safe=summarizeStudyInterval(h,[sample(0,0,{factors:noBehavior})]);
 const runs=safe.runs.map(r=>({...r,code:encodeStudyFactorState(observed)}));
 const forged={...safe,runs,summary:summarizeStudyIntervalRuns(h,runs)};
 if(validateStudyIntervalBatch(forged).ok)throw Error("eligible_contradiction_accepted");
 cases.push({name:"eligible-contradiction:"+key,kind:"batch",input:forged,invalid:true});
 const inconsistent=summarizeStudyInterval(h,[sample(0,0,{factors:observed,status:"inconsistent",exclusionReasons:["inconsistent_observation"]})]);
 cases.push({name:"explicit-inconsistent:"+key,kind:"batch",input:inconsistent,expected:inconsistent,contentHash:hash(inconsistent)});
}
const generalHeader=header(0,900,2),generalSamples=[sample(0,0,{factors:{...factors,phone_interaction:"yes"}}),sample(10,null,{status:"excluded",targetEligible:false,contiguousToPrevious:false,historyOriginKnown:false,exclusionReasons:["not_analysis_target"]}),sample(20,1,{factors:{...factors,phone_interaction:"yes"}})];
const general=summarizeStudyInterval(generalHeader,generalSamples);
cases.push({name:"nonanalysis-null-ordinal",kind:"batch",input:general,expected:general,contentHash:hash(general)});
cases.push({name:"merge:nonanalysis-null-ordinal",kind:"merge",input:[general],policy:analysisPolicy(),expected:mergeStudyIntervals([general],analysisPolicy())});
for(const [name,index,mutation] of [["analysis-null-ordinal",0,{firstSlotOrdinal:null}],["general-fake-ordinal",1,{firstSlotOrdinal:1}],["general-claimed-continuity",1,{contiguousToPrevious:true}],["general-target-eligible",1,{targetEligible:true}]]){
 const runs=general.runs.map((r,i)=>i===index?{...r,...mutation}:r),input={...general,runs,summary:summarizeStudyIntervalRuns(general,runs)};
 if(validateStudyIntervalBatch(input).ok)throw Error("invalid_null_ordinal_accepted");cases.push({name,kind:"batch",input,invalid:true});
}
// No analysis point is neutral only when the expected analysis count is known zero and the session is observed.
const neutralCase=preparedCases().find(v=>v.name==="empty-zero-expected-partial-block-preserves-analysis-continuity");
const neutral=compareToPreservedSource(neutralCase);
for(const [label,expectedObservations] of [["missing",1],["unknown",null]]){
 const middle=neutral.batches[1],coverage={expectedObservations,expectedCapturedObservations:0,coveredPresenceObservations:0};
 const altered={...middle,coverage,summary:summarizeStudyIntervalRuns({...middle,coverage},middle.runs)};
 const input=[neutral.batches[0],altered,neutral.batches[2]];
 const expected=mergeStudyIntervals(input,neutral.policy);if(expected.episodes.length!==2||expected.quality!=="limited")throw Error("nonneutral_empty_block_was_joined");
 cases.push({name:"merge:nonneutral-empty-"+label,kind:"merge",input,policy:neutral.policy,expected});
}
const unavailable=cases.find(c=>c.name==="unavailable-model").input;
cases.push({name:"merge:unavailable-model",kind:"merge",input:[unavailable],policy:analysisPolicy(),expected:mergeStudyIntervals([unavailable],analysisPolicy())});
const gaps=[interval(0,15),interval(900,15)];cases.push({name:"merge:explicit-gap",kind:"merge",input:gaps,policy:analysisPolicy(),expected:mergeStudyIntervals(gaps,analysisPolicy())});
const first=interval(), next=interval(900), partialClock=[summarizeStudyInterval(header(0,300,15),Array.from({length:15},(_,i)=>sample(i*20,i))),summarizeStudyInterval(header(300,900,30,{clock:{clockSyncId:"clock-next",clockUncertaintyMs:0.5}}),Array.from({length:30},(_,i)=>sample(300+i*20,15+i)))];
cases.push({name:"merge:partial-clock-boundary",kind:"merge",input:partialClock,policy:analysisPolicy(),expected:mergeStudyIntervals(partialClock,analysisPolicy())});
const absenceFactors=Object.fromEntries(Object.keys(factors).map(k=>[k,"no"]));
const absentFirst=summarizeStudyInterval(header(),Array.from({length:45},(_,i)=>sample(i*20,i,{factors:absenceFactors})));
for(const [name,override] of [["session-boundary",{scope:{...header().scope,sessionId:"session-next"}}],["source-policy-boundary",{policy:{...header().policy,analysisScheduleVersion:"schedule-next"}}]]){
 const second=summarizeStudyInterval(header(900,1800,45,override),Array.from({length:45},(_,i)=>sample(900+i*20,45+i,{factors:absenceFactors})));
 const input=[absentFirst,second];cases.push({name:"merge:"+name,kind:"merge",input,policy:analysisPolicy(),expected:mergeStudyIntervals(input,analysisPolicy())});
}
for(const [name,input,error] of [["conflict-same-revision",[first,{...first,limitations:["testing"]}],"interval_content_conflict"],["different-revision",[first,{...first,revision:2,previousRevisionHash:"a".repeat(64)}],"interval_revision_selection_required"],["overlap",[first,{...next,window:first.window,runs:first.runs}],"overlapping_interval"],["ordinal-replay",[first,{...next,runs:next.runs.map(r=>({...r,firstSlotOrdinal:0}))}],"overlapping_source_ordinal"]]){try{mergeStudyIntervals(input);throw Error("expected_failure_missing:"+name);}catch(e){if(e.message!==error)throw e;}cases.push({name:"merge:"+name,kind:"merge",input,error});}
const canonicalCases=[{b:2,a:1.0},[-0,0.0000001,1e21,1e-6,0.125],{"😀":"학습\u2028\u2029",a:"\\\"\b\f\n\r\t"},["e\u0301","é"]].map((input,i)=>({name:"canonical-"+i,kind:"canonical",input,expected:canonicalStudyInterval(input),contentHash:hash(input)}));cases.push(...canonicalCases);
// Append proof cases: all legacy inputs, outputs and hash bytes above remain unchanged.
for(const item of boundaryProofCases()){const {batches,policy,merged}=compareToPreservedSource(item);cases.push({name:item.name,kind:"merge",input:batches,policy,expected:merged});}
const proof=proofBoundaryParts();
for(const [name,input] of [["proof-before-actual-outside-window",[proof[0]]],["proof-recent-scheduled-before-window",proof.slice(1)],
 ["proof-mixed-conservative",proof.map((b,i)=>{if(i>0)return b;const coverage={...b.coverage};delete coverage.expectedFirstSlotOrdinal;return {...b,coverage};})],
 ["proof-other-plan-cannot-fill-empty",proof.map((b,i)=>i===0?b:{...b,scope:{...b.scope,planId:"other-plan"}})]])cases.push({name,kind:"merge",input,policy:analysisPolicy(),expected:mergeStudyIntervals(input,analysisPolicy())});
for(const [name,input] of [["proof-overlap",[proof[0],{...proof[1],coverage:{...proof[1].coverage,expectedFirstSlotOrdinal:0}}]],
 ["proof-reversal",[proof[0],{...proof[1],coverage:{...proof[1].coverage,expectedFirstSlotOrdinal:10000}},...proof.slice(2)]]]){
 let error;try{mergeStudyIntervals(input,analysisPolicy());throw Error("expected_proof_rejection_missing");}catch(e){error=e.message;}if(error!=="overlapping_expected_source_ordinal")throw Error(error);cases.push({name,kind:"merge",input,policy:analysisPolicy(),error});
}
const legacy=interval();for(const [name,coverage] of [["proof-null",{...legacy.coverage,expectedFirstSlotOrdinal:null}],["proof-negative",{...legacy.coverage,expectedFirstSlotOrdinal:-1}],["proof-fraction",{...legacy.coverage,expectedFirstSlotOrdinal:0.5}],["proof-overflow",{...legacy.coverage,expectedFirstSlotOrdinal:Number.MAX_SAFE_INTEGER}],["proof-unknown-denominator",{...legacy.coverage,expectedFirstSlotOrdinal:0,expectedObservations:null}]])cases.push({name,kind:"batch",input:{...legacy,coverage},invalid:true});
const safeProof=summarizeStudyInterval(header(0,1,0,{coverage:{expectedFirstSlotOrdinal:Number.MAX_SAFE_INTEGER,expectedObservations:0,expectedCapturedObservations:0,coveredPresenceObservations:0}}),[]);cases.push({name:"proof-safe-empty-max-ordinal",kind:"batch",input:safeProof,expected:safeProof,contentHash:hash(safeProof)});
// Byte comparison uses real raw contract fields with focus(B) removed, never an invented 1KB row.
const template=createObservationInputFixtures().success;
const raw={captures:[],observations:[]};
for(let i=0;i<45;i++){const capture=structuredClone(template.capture),observation=structuredClone(template.observation);capture.submission.captureId="capture-"+i;capture.submission.captureSequence=i;capture.submission.capturedAt=at(i*20);observation.submission.captureId=capture.submission.captureId;observation.submission.observationId="observation-"+i;observation.submission.focus=null;raw.captures.push(capture);raw.observations.push(observation);}
const steady=interval(), changing=summarizeStudyInterval(header(),Array.from({length:45},(_,i)=>sample(i*20,i,{factors:{...factors,phone_interaction:i%2===0?"yes":"no"}})));
const bytes=v=>Buffer.byteLength(JSON.stringify(v));
const measurements={rawAOnlyBytes:bytes(raw),steadyIntervalBytes:bytes(steady),alternatingIntervalBytes:bytes(changing),steadyRuns:steady.runs.length,alternatingRuns:changing.runs.length};
const oracleFiles=["backend/src/aggregation/preparation.ts","backend/src/aggregation/episodes.ts","backend/src/aggregation/metrics.ts"];
const sourceHashes=Object.fromEntries(await Promise.all(oracleFiles.map(async p=>[p,createHash("sha256").update(await readFile(new URL("../../../"+p,import.meta.url))).digest("hex")])));
const corpus={schemaVersion:1,provenance:{kind:"actual-typescript-common-contract-and-preserved-A-oracle",sourceHashes,comparison:"counts/denominators/coverage/cooccurrence/unknown/exclusions/period-distribution/episode-times-count-gap-status/findings/absence-dispositions; excludes raw-capture IDs, raw manifest hash, evidence arrays and B focus scores"},measurements,cases};
await writeFile(fileURLToPath(new URL("../../src/test/resources/study-interval-golden.json",import.meta.url)),JSON.stringify(corpus,null,2)+"\n");
console.log(JSON.stringify({cases:cases.length,measurements}));
