import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
import {URL} from 'node:url';
import {canonicalStudyInterval} from '../dist/service/study-interval.js';
import {boundedReportHash,validateBoundedStoredStudent,validateBoundedReportDetail,
  validateBoundedReportIndexPage} from '../dist/service/bounded-report.js';
const corpus=JSON.parse(readFileSync(new URL('../../../backend/src/test/resources/bounded-report-golden.json',import.meta.url),'utf8'));
const clone=v=>JSON.parse(JSON.stringify(v));
function counts(){return {rosterStudents:1,managementStudents:0,limitedStudents:1,processingFailedStudents:0,noDataStudents:1,byReason:{absence_observed:0,phone_interaction_observed:0,desk_resting_observed:0}};}
function detail(name='no-data'){const p=clone(corpus.cases.find(c=>c.name===name).payload),t=p.target,at=new Date(Date.parse(p.sourceManifest.dataCutoff)+1000).toISOString();
  const header={schemaVersion:1,facilityReportId:'facility-report-'+boundedReportHash([t.facilityId,t.serviceDate,null]),facilityRevision:t.facilityRevision,period:p.facts.period,publicationSlot:'first_22',publicationState:'limited',dataCutoff:p.sourceManifest.dataCutoff,publishedAt:at,policyHash:'a'.repeat(64),preparationVersion:p.preparationVersion,semanticVersion:p.semanticVersion,publicationKind:'first',supersedes:null,counts:counts()};
  return {schemaVersion:2,status:'available',header,target:t,supersedes:p.supersedes,document:{sourceKind:p.sourceKind,ruleVersion:p.ruleVersion,facts:p.facts,content:p.content,timeline:p.timeline,sourceManifest:p.sourceManifest,generatedAt:at,publishedAt:at}};}
test('portable hash agrees with SHA-256 over canonical Unicode and numeric JSON',()=>{
  for(const value of [null,{},[],['가상 학생','😀',-0,1e-7,1e21],{z:1,a:'x'.repeat(1000)}])assert.equal(boundedReportHash(value),createHash('sha256').update(canonicalStudyInterval(value)).digest('hex'));
});
for(const c of corpus.cases)test('strict stored cross-language fixture: '+c.name,()=>{
  assert.equal(validateBoundedStoredStudent(c.payload).ok,true);assert.equal(boundedReportHash(c.payload),c.hash);
  const changed=clone(c.payload);changed.unexpected=true;assert.equal(validateBoundedStoredStudent(changed).ok,false);
});
test('target, numeric focus, source hash and deterministic wording tampering fail',()=>{
  const base=corpus.cases.find(c=>c.name==='no-data').payload;
  for(const change of [p=>p.target.studentId='other',p=>p.sourceManifest.manifestHash='0'.repeat(64),p=>p.facts.focusValue=100,p=>p.content.summary='좋은 학생입니다',p=>p.timeline.resolution='capture-v1']){const p=clone(base);change(p);assert.equal(validateBoundedStoredStudent(p).ok,false);}
});
test('public document joins the parent final time and exact immutable target',()=>{
  const d=detail();assert.equal(validateBoundedReportDetail(d).ok,true);
  for(const change of [d=>d.document.generatedAt=d.header.dataCutoff,d=>d.header.publishedAt=null,d=>d.target.facilityRevision=2,d=>d.header.period.facilityId='other']){const changed=clone(d);change(changed);assert.equal(validateBoundedReportDetail(changed).ok,false);}
});
test('day timeline covers the whole report period without overlap, gaps, or inactive photo requests', () => {
  const report = detail();
  const { start, end } = report.header.period;
  const middle = new Date((Date.parse(start) + Date.parse(end)) / 2).toISOString();
  report.document.dayTimeline = [
    { index: 0, start, end: middle, status: 'unknown', reason: null, photo: false },
    { index: 1, start: middle, end, status: 'inactive', reason: null, photo: false },
  ];
  assert.equal(validateBoundedReportDetail(report).ok, true);
  for (const change of [
    segments => { segments[1].start = start; },
    segments => { segments[0].end = new Date(Date.parse(middle) - 1).toISOString(); },
    segments => { segments[0].photo = true; },
    segments => { segments[0].status = 'normal'; },
    segments => { segments[1].photo = true; },
    segments => { segments[0].status = 'attention'; },
    segments => { segments[1].index = 0; },
    segments => { segments.pop(); },
  ]) {
    const changed = clone(report);
    change(changed.document.dayTimeline);
    assert.equal(validateBoundedReportDetail(changed).ok, false);
  }
});
test('report timeline accepts multiple captured behavior observations independently of a management reason', () => {
  const report = detail('legacy:repeated-phone-in-distinct-periods');
  const { start, end } = report.header.period;
  const observations = ['phone_interaction_observed', 'desk_resting_observed'];
  report.document.dayTimeline = [{ index: 0, start, end, status: 'unknown', reason: null, photo: true, observations }];
  assert.equal(validateBoundedReportDetail(report).ok, true);
  for (const change of [
    part => { part.photo = false; },
    part => { part.observations = []; },
    part => { part.observations = [observations[0], observations[0]]; },
    part => { part.observations = ['sleeping']; },
  ]) {
    const invalid = clone(report);
    change(invalid.document.dayTimeline[0]);
    assert.equal(validateBoundedReportDetail(invalid).ok, false);
  }
});
test('index exposes a bounded typed list and never hides failed members',()=>{
  const d=detail();const page={schemaVersion:1,status:'available',header:d.header,counts:counts(),items:[{studentId:d.target.studentId,displayName:'가상 학생',status:'available',sourceKind:'no-data-v1',limited:true,reason:null,target:d.target}],nextCursor:null};assert.equal(validateBoundedReportIndexPage(page).ok,true);
  const failed=clone(page);failed.items=[{studentId:d.target.studentId,displayName:'가상 학생',status:'failed',sourceKind:null,limited:false,reason:'processing_failed',target:null}];assert.equal(validateBoundedReportIndexPage(failed).ok,true);
  failed.items[0].target=d.target;assert.equal(validateBoundedReportIndexPage(failed).ok,false);
  const wrong=clone(page);wrong.items[0].target.studentId='other';assert.equal(validateBoundedReportIndexPage(wrong).ok,false);
});
