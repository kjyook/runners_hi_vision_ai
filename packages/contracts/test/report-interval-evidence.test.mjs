import assert from "node:assert/strict";
import test from "node:test";
import {boundedReportHash} from "../dist/service/bounded-report.js";
import {validateReportIntervalEvidenceTarget,validateReportIntervalEvidenceList,reportIntervalEvidenceListPath,reportIntervalEvidenceAssetPath} from "../dist/service/report-interval-evidence.js";
const {structuredClone}=globalThis;
const target={facilityId:"facility",serviceDate:"2026-11-18",facilityRevision:2,studentId:"student",reportId:"student-report-"+boundedReportHash(["facility","2026-11-18","student"]),revision:3};
const ref={assetId:"asset",evidenceId:"evidence",contentHash:"a".repeat(64),capturedAt:"2026-11-18T01:00:00.000Z",expiresAt:"2026-11-25T01:15:00.000Z"};
const list={schemaVersion:1,status:"available",target,directoryVersion:"directory-v2",refs:[ref]};
test("exact immutable target reuses bounded identity and shared photo ref/proof while URLs carry both revisions",()=>{
 assert.equal(validateReportIntervalEvidenceTarget(target).ok,true);assert.equal(validateReportIntervalEvidenceList(list).ok,true);assert.equal(validateReportIntervalEvidenceList({...list,refs:[]}).ok,true);
 const root="/api/reports/facility/2026-11-18/students/student/"+target.reportId+"/revisions/3/evidence";
 assert.equal(reportIntervalEvidenceListPath(target),root+"?facilityRevision=2");assert.equal(reportIntervalEvidenceAssetPath(target,ref),root+"/assets/asset?facilityRevision=2&evidenceId=evidence&contentHash="+ref.contentHash);
});
test("missing/wrong/unsafe full target fields, conflicting refs and invented report locators fail closed",()=>{
 for(const patch of [{facilityRevision:0},{facilityRevision:Number.MAX_SAFE_INTEGER+1},{revision:-1},{revision:1.5},{reportId:"fake-report"},{reportId:"student-report-"+boundedReportHash(["facility","2026-11-18","other"])},{serviceDate:"2026-02-30"},{studentId:"other"}]){assert.equal(validateReportIntervalEvidenceTarget({...target,...patch}).ok,false);assert.throws(()=>reportIntervalEvidenceListPath({...target,...patch}));}
 const missing=structuredClone(target);delete missing.facilityRevision;assert.equal(validateReportIntervalEvidenceTarget(missing).ok,false);assert.equal(validateReportIntervalEvidenceTarget({...target,latest:true}).ok,false);
 for(const bad of [{...list,refs:[ref,ref]},{...list,directoryVersion:"stale-fixture"},{...list,refs:[{...ref,contentHash:"../private"}]},{...list,refs:[{...ref,expiresAt:ref.capturedAt}]},{...list,sourceManifest:[]},{...list,status:"ready"}])assert.equal(validateReportIntervalEvidenceList(bad).ok,false);
});
test("the codec snapshots without executing getters, accepting hidden data or mutating frozen target identity",()=>{
 const raw=structuredClone(list),checked=validateReportIntervalEvidenceList(raw);assert.equal(checked.ok,true);raw.target.facilityRevision=8;raw.refs[0].assetId="other";assert.equal(checked.value.target.facilityRevision,2);assert.equal(checked.value.refs[0].assetId,"asset");assert.equal(Object.isFrozen(checked.value.target),true);
 const getter=structuredClone(list);let reads=0;Object.defineProperty(getter,"target",{enumerable:true,get(){reads++;return target;}});assert.equal(validateReportIntervalEvidenceList(getter).ok,false);assert.equal(reads,0);
 const hidden=structuredClone(target);Object.defineProperty(hidden,"secret",{value:1});assert.equal(validateReportIntervalEvidenceTarget(hidden).ok,false);
 const symbol=structuredClone(target);symbol[Symbol("id")]=1;assert.equal(validateReportIntervalEvidenceTarget(symbol).ok,false);
 assert.equal(validateReportIntervalEvidenceList({...list,refs:new Array(1)}).ok,false);
});
