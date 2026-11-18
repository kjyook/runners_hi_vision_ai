import assert from "node:assert/strict";
import test from "node:test";
import { Buffer } from "node:buffer";
import { validateTeacherObservationResult, TEACHER_OBSERVATIONS_LIMITS } from "../dist/service/teacher-observations.js";
import { snapshot, scopedSnapshot } from "../dist/service/study-sync-validation.js";
import { dailyObservationFixture } from "./teacher-observations-capacity-fixtures.mjs";
const clone=globalThis.structuredClone;

test("daily 2048/2049/2160 episodes survive with original summary and separate recent cache",()=>{
  for(const count of [2048,2049,2160]){const detail=dailyObservationFixture(count),before=JSON.stringify(detail),checked=validateTeacherObservationResult(detail);
    assert.equal(checked.ok,true,String(count));assert.equal(checked.value.observation.analysis.episodes.length,count);assert.deepEqual(checked.value.observation.analysis.summary,detail.observation.analysis.summary);assert.deepEqual(checked.value.observation.recent,detail.observation.recent);assert.equal(checked.value.observation.focusValue,null);assert.equal(JSON.stringify(detail),before);assert.ok(Buffer.byteLength(before)<TEACHER_OBSERVATIONS_LIMITS.maxBytes);}
});
test("daily findings and repeated finding episodeKeys share the scoped episode capacity",()=>{
  const individual=dailyObservationFixture(2160,true);assert.equal(individual.observation.analysis.findings.length,2160);assert.equal(validateTeacherObservationResult(individual).ok,true);
  const repeated=dailyObservationFixture(4200);assert.ok(repeated.observation.analysis.findings.some(f=>f.episodeKeys.length>2048));assert.equal(validateTeacherObservationResult(repeated).ok,true);
});
test("generic arrays remain 2048 and daily paths do not enlarge snapshots or other sync arrays",()=>{
  assert.equal(snapshot(Array(2048).fill(null)).length,2048);assert.throws(()=>snapshot(Array(2049).fill(null)));
  const detail=dailyObservationFixture();for(const change of [r=>r.observation.recent.snapshot.result.episodes=Array(2049).fill(null),r=>r.observation.analysis.episodes[0].periodKeys=Array(2049).fill("x"),r=>r.students=Array(2049).fill(null)]){const r=clone(detail);change(r);assert.equal(validateTeacherObservationResult(r).ok,false);}
});
test("scoped snapshots keep generic node/depth, dense data descriptors, UTF16 and finite JSON limits",()=>{
  const limits={maxBytes:4194304,arrayLimit:()=>2048},take=v=>scopedSnapshot(v,limits);
  const nodes=Array.from({length:244},()=>Array(2048).fill(null));nodes.push(Array(42).fill(null));assert.equal(take(nodes).length,245);nodes.at(-1).push(null);assert.throws(()=>take(nodes));
  let deep=null;for(let i=0;i<25;i++)deep=[deep];assert.throws(()=>take(deep));
  let reads=0;const accessor={};Object.defineProperty(accessor,"x",{enumerable:true,get(){reads++;return "x";}});for(const invalid of [accessor,new Array(2),[Infinity],["\ud800"],Object.assign([1],{extra:1})])assert.throws(()=>take(invalid));assert.equal(reads,0);
  assert.equal(take("한😀"),"한😀");assert.throws(()=>scopedSnapshot("한😀",{...limits,maxBytes:8}));assert.equal(scopedSnapshot("한😀",{...limits,maxBytes:9}),"한😀");
  const exact=Array(2048).fill("a".repeat(2045));exact[0]="a".repeat(2044);assert.equal(Buffer.byteLength(JSON.stringify(exact)),4194304);assert.equal(take(exact).length,2048);exact[0]+="a";assert.throws(()=>take(exact));
});
test("daily UTF8 and 4MiB bounds, sparse/accessor input and source tampering still fail closed",()=>{
  const detail=dailyObservationFixture();
  for(const change of [r=>r.observation.analysis.episodes[0].episodeKey="한".repeat(2048),r=>r.observation.analysis.episodes[0].observationCount=0,r=>r.observation.recent.snapshot.result.episodes.push(...Array(513).fill(null)),r=>r.observation.analysis.episodes[0].periodKeys=new Array(1)]){const r=clone(detail);change(r);assert.equal(validateTeacherObservationResult(r).ok,false);}
  const large=clone(detail);for(const e of large.observation.analysis.episodes)e.episodeKey="한".repeat(1020)+e.episodeKey;assert.ok(Buffer.byteLength(JSON.stringify(large))>4194304);assert.equal(validateTeacherObservationResult(large).ok,false);
  let reads=0;const accessed=clone(detail);Object.defineProperty(accessed.observation.analysis.episodes[2048],"reason",{enumerable:true,get(){reads++;return "absence_observed";}});assert.equal(validateTeacherObservationResult(accessed).ok,false);assert.equal(reads,0);
});
