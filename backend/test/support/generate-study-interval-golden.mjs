// Explicit regeneration only; Java consumes the checked-in output without executing this generator.
import {createHash} from "node:crypto";
import {readFile,writeFile} from "node:fs/promises";
import {fileURLToPath,URL} from "node:url";
import {Buffer} from "node:buffer";
import {canonicalStudyInterval,validateStudyIntervalBatch,validateStudyIntervalResult,summarizeStudyInterval,mergeStudyIntervals,createObservationInputFixtures} from "@runners-high/contracts";
import {interval,header,sample,at,analysisPolicy,wireCases,factors} from "../../../packages/contracts/test/study-interval-fixtures.mjs";
import {preparedCases,compareToPreservedSource} from "./study-interval-oracle.mjs";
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
