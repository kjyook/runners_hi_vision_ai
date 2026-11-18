import {URL} from "node:url";
import {readFileSync} from "node:fs";
import {boundedReportHash} from "@runners-high/contracts";
const corpus=JSON.parse(readFileSync(new URL("../../../backend/src/test/resources/bounded-report-golden.json",import.meta.url),"utf8"));
const clone=v=>JSON.parse(JSON.stringify(v));
export function detail(student="student-a",revision=1,facilityRevision=1,name="no-data") {
  const p=clone(corpus.cases.find(c=>c.name===name).payload);const t={...p.target,studentId:student,reportId:"student-report-"+boundedReportHash([p.target.facilityId,p.target.serviceDate,student]),revision,facilityRevision};p.facts.studentId=student;
  const at=new Date(Date.parse(p.sourceManifest.dataCutoff)+1000).toISOString();const counts={rosterStudents:1,managementStudents:0,limitedStudents:1,processingFailedStudents:0,noDataStudents:1,byReason:{absence_observed:0,phone_interaction_observed:0,desk_resting_observed:0}};
  const header={schemaVersion:1,facilityReportId:"facility-report-"+boundedReportHash([t.facilityId,t.serviceDate,null]),facilityRevision,period:p.facts.period,publicationSlot:"first_22",publicationState:"limited",dataCutoff:p.sourceManifest.dataCutoff,publishedAt:at,policyHash:"a".repeat(64),preparationVersion:p.preparationVersion,semanticVersion:p.semanticVersion,publicationKind:"first",supersedes:facilityRevision>1?{facilityReportId:"facility-report-"+boundedReportHash([t.facilityId,t.serviceDate,null]),revision:facilityRevision-1}:null,counts};
  return {schemaVersion:2,status:"available",header,target:t,supersedes:revision>1?{reportId:t.reportId,revision:revision-1}:null,document:{sourceKind:p.sourceKind,ruleVersion:p.ruleVersion,facts:p.facts,content:p.content,timeline:p.timeline,sourceManifest:p.sourceManifest,generatedAt:at,publishedAt:at}};
}
export function page(students=["student-a"],facilityRevision=1) {const d=detail(students[0]??"student-a",1,facilityRevision);const counts={...d.header.counts,rosterStudents:students.length,limitedStudents:students.length,noDataStudents:students.length};return {schemaVersion:1,status:"available",header:{...d.header,counts},counts,items:students.map(s=>({studentId:s,displayName:"이름 "+s,status:"available",sourceKind:"no-data-v1",limited:true,reason:null,target:detail(s,1,facilityRevision).target})),nextCursor:null};}
export const availablePage=(p=page(),directoryVersion="directory-v1")=>({status:"available",page:p,directoryVersion});
export const availableDetail=(d=detail(),directoryVersion="directory-v1")=>({status:"available",detail:d,directoryVersion});
export const query=()=>({facilityId:detail().target.facilityId,serviceDate:detail().target.serviceDate});
export const receipt=(target,account="teacher")=>({status:"confirmed",confirmation:{schemaVersion:1,confirmationId:"confirmation",target:{facilityId:target.facilityId,studentId:target.studentId,reportId:target.reportId,revision:target.revision},confirmedByAccountId:account,confirmedAt:"2026-11-04T00:00:00.000Z"}});
export const deferred=()=>{let resolve;const promise=new Promise(r=>{resolve=r;});return {promise,resolve};};
