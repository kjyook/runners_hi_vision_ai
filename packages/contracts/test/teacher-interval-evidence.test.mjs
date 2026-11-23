import assert from "node:assert/strict";
import test from "node:test";
import { validateTeacherIntervalEvidenceTarget,validateTeacherIntervalEvidenceRef,validateTeacherIntervalEvidenceList,teacherIntervalEvidenceListPath,teacherIntervalEvidenceAssetPath } from "../dist/service/teacher-interval-evidence.js";
const {structuredClone}=globalThis;
const target={facilityId:"facility",serviceDate:"2026-11-18",studentId:"student"};
const ref={assetId:"asset",evidenceId:"evidence",contentHash:"a".repeat(64),capturedAt:"2026-11-18T01:00:00.000Z",expiresAt:"2026-11-25T01:15:00.000Z"};
const list={schemaVersion:1,status:"available",target,directoryVersion:"directory-v1",refs:[ref]};
test("strict pre-report successful refs preserve exact target, current directory proof and original server expiry",()=>{
 assert.equal(validateTeacherIntervalEvidenceList(list).ok,true);assert.equal(validateTeacherIntervalEvidenceList({...list,refs:[]}).ok,true);
 assert.equal(validateTeacherIntervalEvidenceRef(ref).ok,true);assert.equal(validateTeacherIntervalEvidenceTarget(target).ok,true);
 assert.equal(teacherIntervalEvidenceListPath(target),"/api/interval-evidence/facility/2026-11-18/students/student");
 assert.equal(teacherIntervalEvidenceAssetPath(target,ref),"/api/interval-evidence/facility/2026-11-18/students/student/assets/asset?evidenceId=evidence&contentHash="+ref.contentHash);
 // The date of first server storage is independent of capture; no false seven-days-after-capture promise.
 assert.equal(validateTeacherIntervalEvidenceList({...list,refs:[{...ref,expiresAt:"2026-11-19T01:00:00.000Z"}]}).ok,true);
});
test("unknown fields, duplicate refs, missing proof, invalid day/hash and raw/report locators fail closed",()=>{
 for(const bad of [{...list,rawCaptures:[]},{...list,refs:[ref,ref]},{...list,refs:[ref,{...ref,assetId:"other"}]},{...list,refs:Array.from({length:4},(_,i)=>({...ref,assetId:"a"+i,evidenceId:"e"+i}))},{...list,directoryVersion:"fixture"},{...list,directoryVersion:"directory-v0"},{...list,directoryVersion:"directory-v9007199254740992"},{...list,target:{...target,serviceDate:"2026-02-30"}},{...list,refs:[{...ref,contentHash:"../private"}]},{...list,refs:[{...ref,expiresAt:ref.capturedAt}]},{...list,refs:[{...ref,reportId:"fake"}]}])assert.equal(validateTeacherIntervalEvidenceList(bad).ok,false);
 assert.throws(()=>teacherIntervalEvidenceListPath({...target,studentId:"../other"}));assert.throws(()=>teacherIntervalEvidenceAssetPath(target,{...ref,assetId:"other?x=1"}));
});
test("getters, hidden properties, symbols, prototypes, sparse arrays and caller mutation cannot forge the read DTO",()=>{
 const raw=structuredClone(list),checked=validateTeacherIntervalEvidenceList(raw);assert.equal(checked.ok,true);raw.refs[0].evidenceId="changed";assert.equal(checked.value.refs[0].evidenceId,ref.evidenceId);assert.equal(Object.isFrozen(checked.value.refs),true);
 const hidden=structuredClone(list);Object.defineProperty(hidden,"private",{value:true});assert.equal(validateTeacherIntervalEvidenceList(hidden).ok,false);
 const symbol=structuredClone(list);symbol[Symbol("proof")]=1;assert.equal(validateTeacherIntervalEvidenceList(symbol).ok,false);
 let reads=0;const getter=structuredClone(list);Object.defineProperty(getter,"refs",{enumerable:true,get(){reads++;return [ref];}});assert.equal(validateTeacherIntervalEvidenceList(getter).ok,false);assert.equal(reads,0);
 assert.equal(validateTeacherIntervalEvidenceList(Object.assign(Object.create({}),list)).ok,false);
 assert.equal(validateTeacherIntervalEvidenceList({...list,refs:new Array(1)}).ok,false);
});
