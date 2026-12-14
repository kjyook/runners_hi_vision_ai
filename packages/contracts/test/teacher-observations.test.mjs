import assert from "node:assert/strict";
import test from "node:test";
import { validateTeacherObservationResult } from "../dist/service/teacher-observations.js";
const period={facilityId:"f",serviceDate:"2026-11-18",start:"2026-11-18T00:00:00.000Z",end:"2026-11-18T00:30:00.000Z",timezone:"Asia/Seoul",dayPolicyVersion:"day-v1"};
const header={status:"available",schemaVersion:1,queryVersion:1,mode:"interval-v1",period,queryAt:"2026-11-18T00:20:00.000Z",directoryVersion:"directory-v1"};
const page={...header,scope:"assigned_students",page:{after:null,limit:2,nextAfter:null},students:[{studentId:"s1",displayName:"실제 명부 이름",status:"active"}]};
const empty={...header,scope:"student",student:page.students[0],observation:{baseStatus:"not_received",buckets:[{start:period.start,end:"2026-11-18T00:15:00.000Z",status:"not_received",parts:[]},{start:"2026-11-18T00:15:00.000Z",end:period.end,status:"not_received",parts:[]}],analysis:null,latestObservedAt:null,latestReceivedAt:null,recent:{status:"not_received"},focusValue:null}};
const clone=x=>globalThis.structuredClone(x);
test("named no-observation detail differs from normal empty assigned roster",()=>{assert.equal(validateTeacherObservationResult(page).ok,true);assert.equal(validateTeacherObservationResult({...page,students:[]}).ok,true);assert.equal(validateTeacherObservationResult(empty).ok,true);});
test("strict scope, keyset, version, focus and boundary rejection",()=>{const changes=[r=>r.students.reverse().push(r.students[0]),r=>r.students[0].displayName=" ",r=>r.page.nextAfter="s2",r=>r.queryVersion=2,r=>r.scope="all",r=>r.period.end="2026-11-21T00:30:00.000Z",r=>r.unexpected="leak"];
  for(const change of changes){const r=clone(page);change(r);assert.equal(validateTeacherObservationResult(r).ok,false);}
  for(const change of [r=>r.observation.focusValue=99,r=>r.observation.buckets[0].status="received",r=>r.observation.buckets.pop(),r=>r.observation.latestReceivedAt=r.queryAt,r=>r.observation.buckets[1].status="not_yet_due"]){const r=clone(empty);change(r);assert.equal(validateTeacherObservationResult(r).ok,false);}
});
test("detaches and refuses accessors or sparse arrays without evaluating getters",()=>{const r=clone(page);let reads=0;Object.defineProperty(r.students[0],"displayName",{enumerable:true,get(){reads++;return "wrong";}});assert.equal(validateTeacherObservationResult(r).ok,false);assert.equal(reads,0);const sparse=clone(page);sparse.students=new Array(1);assert.equal(validateTeacherObservationResult(sparse).ok,false);});
test("failure shapes retain scope changes and capacity explicitly",()=>{for(const r of [{status:"scope_changed"},{status:"policy_unavailable"},{status:"forbidden",reason:"forbidden"},{status:"retryable_error",reason:"capacity_exceeded"}])assert.equal(validateTeacherObservationResult(r).ok,true);assert.equal(validateTeacherObservationResult({status:"retryable_error"}).ok,false);});

test("received base and independent recent snapshot validate with full source revisions and tamper rejection",async()=>{
  const {fixture}=await import("./study-sync-fixtures.mjs");const {mergeStudyIntervals}=await import("../dist/index.js");const f=fixture();
  const queryAt="2026-11-18T01:00:00.000Z";
  const base=f.prepare.sources.map(s=>({source:s.receipt,window:s.batch.window,summary:s.batch.summary,sessionState:s.batch.sessionState,limitations:s.batch.limitations,latestObservedAt:s.batch.runs.at(-1).firstAt===s.batch.window.start?new Date(Date.parse(s.batch.window.end)-20000).toISOString():null,candidates:[]}));
  const merged=mergeStudyIntervals(f.sources.map(s=>s.batch),f.policy);
  const valueKeys=["sessionState","quality","limitations","summary","episodes","findings","absence","latestObservedAt","focusValue"];
  const detail={...header,period:f.batch.period,queryAt,scope:"student",student:{studentId:f.batch.scope.studentId,displayName:"담당 학생",status:"active"},observation:{baseStatus:"received",buckets:Array.from({length:32},(_,i)=>({start:new Date(Date.parse(f.batch.period.start)+i*900000).toISOString(),end:new Date(Date.parse(f.batch.period.start)+(i+1)*900000).toISOString(),status:i<2?"received":i<4?"not_received":"not_yet_due",parts:i<2?[base[i]]:[]})),analysis:Object.fromEntries(valueKeys.map(k=>[k,merged[k]])),latestObservedAt:merged.latestObservedAt,latestReceivedAt:f.batchResult.receipt.receivedAt,recent:{status:"available",snapshot:f.recent,receipt:f.snapshotReceipt,sourceStale:false,ageMs:1800000},focusValue:null}};
  assert.equal(validateTeacherObservationResult(detail).ok,true);
  for(const change of [r=>r.observation.recent.ageMs=0,r=>r.observation.recent.snapshot.scope.studentId="other",r=>r.observation.recent.receipt.snapshotId="other",r=>r.observation.analysis.summary.metrics.person_visible.denominator++,r=>r.observation.buckets[0].parts[0].source.revision=0,r=>r.observation.buckets[0].parts[0].latestObservedAt=r.period.end,r=>r.observation.analysis.focusValue=42]){const r=clone(detail);change(r);assert.equal(validateTeacherObservationResult(r).ok,false);}
});
