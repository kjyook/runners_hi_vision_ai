import assert from "node:assert/strict";
import test from "node:test";
import {execFileSync} from "node:child_process";
import {URL,fileURLToPath} from "node:url";
import process from "node:process";
// Root script tests precede workspace builds. Compile current contracts before importing their generated codec.
execFileSync(process.execPath,[fileURLToPath(new URL("../node_modules/typescript/bin/tsc",import.meta.url)),"-p",fileURLToPath(new URL("../packages/contracts/tsconfig.json",import.meta.url))],{stdio:"pipe"});
const {measure,studentReplay,compactBatch,rawBodies,boundaries,factorCode,semanticVector,scenario}=await import("./service/measure-device-first-storage.mjs");
const {validateStudyIntervalBatch,mergeStudyIntervals}=await import("../packages/contracts/dist/index.js");
test("all replay records are actually counted per cadence with stable serialization digests",async()=>{
 const options={students:2,hours:0.5,cadences:[20,60],yieldEvery:1};const a=await measure(options),b=await measure(options);
 assert.equal(a.processedObservations,240);assert.equal(a.rawBodies,480);assert.equal(a.compactIntervals,8);assert.equal(a.status,"complete");assert.deepEqual(a.results.map(r=>[r.captures.sha256,r.analyses.sha256,r.syncEnvelopes.sha256]),b.results.map(r=>[r.captures.sha256,r.analyses.sha256,r.syncEnvelopes.sha256]));assert.ok(a.elapsedMs>0&&a.sampledMaxRssAtStudentCompletion>0);
});
test("unrounded START creates actual partial windows and uses common valid summary",()=>{const r=studentReplay(0,20,{hours:0.5,anchor:Date.parse("2026-11-18T04:59:30.000Z")});assert.equal(r.windows.length,3);assert.equal(boundaries(r.anchor,r.end,Date.parse(r.period.start)).length,3);let sum=0;for(let i=0;i<r.windows.length;i++){const b=compactBatch(r,i);assert.equal(validateStudyIntervalBatch(b).ok,true);sum+=b.summary.counts.observationsReceived;}assert.equal(sum,90);assert.equal(rawBodies(r,6)[1].submission.factors.phone_interaction,"yes");assert.equal(factorCode(360),242);});
test("interruption is partial rather than a multiplied success count",async()=>{const controller=new globalThis.AbortController();const result=await measure({students:3,hours:0.25,cadences:[20,60],yieldEvery:1,signal:controller.signal,onProgress:()=>controller.abort()});assert.equal(result.status,"partial");assert.equal(result.processedObservations,45);assert.equal(result.rawBodies,90);});
test("invalid scales and out-of-period data cannot be reported as complete",async()=>{await assert.rejects(()=>measure({students:10001}));assert.throws(()=>studentReplay(0,20,{anchor:Date.parse("2026-11-18T12:00:00.000Z")}));});

test("unknown observations retain captures while reducing only known-presence coverage",()=>{const r=studentReplay(0,20,{hours:0.25}),b=compactBatch(r,0);assert.equal(b.summary.counts.capturesReceived,45);assert.equal(b.summary.counts.unknownPresence,9);assert.equal(b.coverage.expectedCapturedObservations,45);assert.equal(b.coverage.coveredPresenceObservations,36);});

test("full8h20s/60s replay preserves absent known, unknown, phone and common sufficient statistics",()=>{
 const vectors=semanticVector();assert.deepEqual(vectors.codes,scenario.vectorCodes);assert.equal(vectors.sha256.length,64);
 for(const [cadence,total,unknown,seated,known] of [[20,1440,360,720,1080],[60,480,120,240,360]]){const r=studentReplay(0,cadence),batches=r.windows.map((_,i)=>compactBatch(r,i));
  for(const b of batches){assert.equal(validateStudyIntervalBatch(b).ok,true);assert.equal(b.coverage.coveredPresenceObservations,b.summary.counts.presenceKnown);assert.equal(b.coverage.expectedCapturedObservations,b.summary.counts.capturesReceived);}
  const merged=mergeStudyIntervals(batches,{quality:{minPresenceObservations:1,minReceivedCoverage:0.5,minPresenceCoverage:0.5,minDistinctPeriods:1},qualityApproved:false,attention:null,absence:null});
  assert.equal(merged.summary.counts.observationsReceived,total);assert.equal(merged.summary.counts.unknownPresence,unknown);assert.equal(merged.summary.counts.absent,unknown);assert.equal(merged.summary.counts.seated,seated);assert.equal(merged.summary.counts.presenceKnown,known);assert.equal(merged.summary.captureCoverage.numerator,total);assert.equal(merged.summary.presenceCoverage.numerator,known);assert.equal(merged.summary.presenceCoverage.denominator,total);assert.equal(merged.summary.metrics.phone_interaction.numerator,unknown);assert.equal(merged.summary.metrics.phone_interaction.denominator,seated);assert.equal(merged.focusValue,null);
  const rawFactors=Array.from({length:total},(_,i)=>rawBodies(r,i)[1].submission.factors);assert.equal(rawFactors.filter(f=>f.person_visible==="unknown").length,unknown);assert.equal(rawFactors.filter(f=>f.person_visible==="no").length,unknown);assert.equal(rawFactors.filter(f=>f.phone_interaction==="yes").length,unknown);
 }
});
