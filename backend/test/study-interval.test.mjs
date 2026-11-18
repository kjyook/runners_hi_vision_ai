import test from "node:test";
import assert from "node:assert/strict";
import {preparedCases,boundaryProofCases,compareToPreservedSource,compareSparseClaimsToSource} from "./support/study-interval-oracle.mjs";
for(const item of preparedCases())test("compact intervals agree with preserved raw A oracle: "+item.name,()=>{compareToPreservedSource(item);});

for(const item of preparedCases().filter(v=>v.name.startsWith("raw-two-")))test("sparse claimed ordinal gap agrees with real source missing observations: "+item.name,()=>{compareSparseClaimsToSource(item);});
test("raw preparation classifies all absent positive behaviors as inconsistent while preserving unknown",()=>{
 const item=preparedCases().find(v=>v.name==="raw-absent-positive-behavior-normalizes-to-inconsistent");
 assert.deepEqual(item.prepared.rows.map(r=>r.status),["inconsistent","inconsistent","inconsistent","inconsistent","eligible","unknown"]);
 const {merged}=compareToPreservedSource(item);assert.equal(merged.summary.counts.inconsistent,4);assert.equal(merged.summary.counts.presenceKnown,1);assert.equal(merged.summary.counts.unknownPresence,1);
});

for(const item of boundaryProofCases())test("schedule-proof intervals agree with actual raw A oracle: "+item.name,()=>{
 const {merged,batches}=compareToPreservedSource(item);
 if(item.name==="proof-base-and-five-minute-profile-boundaries"){
  assert.equal(merged.summary.captureCoverage.numerator,60);assert.equal(merged.summary.captureCoverage.denominator,60);
  assert.equal(merged.episodes.length,1);assert.equal(merged.absence.charged,14);
  assert.ok(batches.some(b=>b.coverage.expectedObservations===1&&b.runs.length===0));
 }
});
