import assert from "node:assert/strict";
import test from "node:test";
import {readFile} from "node:fs/promises";
import {URL} from "node:url";
import {
 mergeStudyIntervals,summarizeStudyIntervalRuns,validateStudyIntervalBatch,
} from "../dist/index.js";
import {header,interval,at} from "./study-interval-fixtures.mjs";

// Shared small scenarios; expanded claims are test-only technical-limit stress, not operating cadence policy.
const scenarios=JSON.parse(await readFile(new URL("../../../backend/src/test/resources/study-interval-capacity-cases.json",import.meta.url),"utf8"));
assert.equal(scenarios.schemaVersion,1);
assert.equal(scenarios.cases.length,6);
function batchesFor(scenario) {
 const normal=interval().runs[0],batches=[];
 for(let remaining=scenario.samples,index=0;remaining>0;index++){
  const count=Math.min(remaining,scenarios.batchSamples),target=Math.min(count,scenario.targetPerBatch),general=count-target;
  const h=header(index*scenarios.windowMs/1000,(index+1)*scenarios.windowMs/1000,target),runs=[];
  if(target>0)runs.push({...normal,firstAt:at(index*scenarios.windowMs/1000),firstSlotOrdinal:index*scenario.targetPerBatch,
   count:target,stepMs:target>1?scenarios.stepMs:0,contiguousToPrevious:index>0,historyOriginKnown:index===0});
  if(general>0)runs.push({...normal,firstAt:at((index*scenarios.windowMs+target*scenarios.stepMs)/1000),firstSlotOrdinal:null,
   count:general,stepMs:general>1?scenarios.stepMs:0,status:"excluded",targetEligible:false,
   contiguousToPrevious:false,historyOriginKnown:false,exclusionReasons:["not_analysis_target"]});
  const checked=validateStudyIntervalBatch({...h,runs,summary:summarizeStudyIntervalRuns(h,runs)});
  assert.equal(checked.ok,true,"each stress claim must independently pass the public wire");
  batches.push(checked.value);remaining-=count;
 }
 return batches;
}
for(const scenario of scenarios.cases)test("all captures share the merge capacity budget: "+scenario.name,()=>{
 const batches=batchesFor(scenario);
 if(!scenario.accepted){assert.throws(()=>mergeStudyIntervals(batches),/^Error: interval_merge_capacity_exceeded$/);return;}
 const merged=mergeStudyIntervals(batches),counts=merged.summary.counts;
 assert.equal(counts.capturesReceived,scenario.samples);assert.equal(counts.observationsReceived,scenario.samples);
 assert.equal(counts.targetCaptures,scenario.targetSamples);assert.equal(counts.excluded,scenario.samples-scenario.targetSamples);
 assert.equal(merged.summary.metrics.person_visible.denominator,scenario.targetSamples);
 assert.equal(merged.summary.metrics.reading_or_writing.denominator,scenario.targetSamples);
});
