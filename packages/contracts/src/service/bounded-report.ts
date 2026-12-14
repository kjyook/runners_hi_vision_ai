import {hasServiceKeys as keys, isServiceId as id, isServiceInstant as instant,
  isServiceRecord as record, type ServiceValidation} from './identity.js';
import {validateStudyPeriod, validateFocusSummary, type StudyPeriod, type DayFacts} from './study-read-models.js';
import type {RenderedStudentReport, StudentReportTimeline} from './report-content.js';
import type {MergedStudyIntervals, StudyIntervalFinding} from './study-interval-merge.js';
import {canonicalStudyInterval, type StudyIntervalSummary} from './study-interval.js';

export const BOUNDED_REPORT_VERSIONS = Object.freeze({preparation:'bounded-day-prepare-v1',
  renderer:'study-report-interval-ko-v1',semantic:'bounded-day-semantic-v1',payload:'bounded-student-payload-v1'} as const);
export type BoundedReportSourceKind = 'raw-observations-v1'|'interval-v1'|'no-data-v1'|'mixed-unsupported-v1';
export interface BoundedReportTarget {readonly facilityId:string;readonly serviceDate:string;readonly facilityRevision:number;
  readonly studentId:string;readonly reportId:string;readonly revision:number;}
export interface BoundedSourceManifest {readonly dataCutoff:string;readonly selected:readonly Readonly<Record<string,unknown>>[];readonly manifestHash:string;}
export interface BoundedLimitedFacts {readonly studentId:string;readonly period:StudyPeriod;readonly sessionState:'unresolved'|'not_started'|'observed'|'end_unknown';
  readonly quality:'no_data'|'limited';readonly limitations:readonly string[];readonly metrics:null;readonly focusValue:null;
  readonly observationCounts:Readonly<Record<string,number>>|null;readonly expectedObservations:number|null;}
export interface BoundedRenderedReport {readonly templateVersion:typeof BOUNDED_REPORT_VERSIONS.renderer;readonly summary:string;
  readonly priority:'repeated_across_periods'|'single_prolonged'|'limited_observation'|'stable_study_observation'|'observation_only';
  readonly findings:readonly (StudyIntervalFinding & {readonly findingId:string;readonly text:string})[];
  readonly highlightedFindingIds:readonly string[];
  readonly sentences:readonly {readonly kind:'summary'|'metric'|'timeline'|'quality';readonly text:string;readonly factPaths:readonly string[]}[];
  readonly focusValue:null;}
export interface ReportDaySegment {
  readonly index: number;
  readonly start: string;
  readonly end: string;
  readonly status: 'normal' | 'attention' | 'inactive' | 'unknown';
  readonly reason: keyof BoundedReportCounts['byReason'] | null;
  readonly photo: boolean;
  readonly observations?: readonly (keyof BoundedReportCounts['byReason'])[];
}
export interface BoundedIntervalTimeline {readonly schemaVersion:2;readonly resolution:'interval-v1';readonly status:'available'|'limited';
  readonly entries:readonly {readonly window:{readonly start:string;readonly end:string};
    readonly observedRange:{readonly firstObservedAt:string;readonly lastObservedAt:string}|null;readonly summary:StudyIntervalSummary;
    readonly sourceRef:{readonly intervalId:string;readonly batchId:string;readonly revision:number}}[];}
interface StoredBase {readonly schemaVersion:1;readonly target:BoundedReportTarget;readonly supersedes:{readonly reportId:string;readonly revision:number}|null;
  readonly preparationVersion:typeof BOUNDED_REPORT_VERSIONS.preparation;readonly rendererVersion:string;
  readonly semanticVersion:typeof BOUNDED_REPORT_VERSIONS.semantic;readonly ruleVersion:string|null;readonly sourceManifest:BoundedSourceManifest;}
export type BoundedStoredStudent = StoredBase & (
  | {readonly sourceKind:'raw-observations-v1';readonly facts:DayFacts;readonly content:RenderedStudentReport;readonly timeline:StudentReportTimeline|null}
  | {readonly sourceKind:'interval-v1';readonly facts:MergedStudyIntervals;readonly content:BoundedRenderedReport;readonly timeline:BoundedIntervalTimeline}
  | {readonly sourceKind:'no-data-v1'|'mixed-unsupported-v1';readonly facts:BoundedLimitedFacts;readonly content:BoundedRenderedReport;readonly timeline:BoundedIntervalTimeline});
export interface BoundedReportCounts {readonly rosterStudents:number;readonly managementStudents:number;readonly limitedStudents:number;
  readonly processingFailedStudents:number;readonly noDataStudents:number;
  readonly byReason:Readonly<Record<'absence_observed'|'phone_interaction_observed'|'desk_resting_observed',number>>;}
export interface BoundedReportHeader {readonly schemaVersion:1;readonly facilityReportId:string;readonly facilityRevision:number;readonly period:StudyPeriod;
  readonly publicationSlot:'first_22'|'supplement_02';readonly publicationState:'published'|'limited';readonly dataCutoff:string;readonly publishedAt:string;
  readonly policyHash:string;readonly preparationVersion:typeof BOUNDED_REPORT_VERSIONS.preparation;readonly semanticVersion:typeof BOUNDED_REPORT_VERSIONS.semantic;
  readonly publicationKind:'first'|'delayed_first'|'supplement';readonly supersedes:{readonly facilityReportId:string;readonly revision:number}|null;
  readonly counts:BoundedReportCounts;}
export interface BoundedReportDetail {readonly schemaVersion:2;readonly status:'available';readonly header:BoundedReportHeader;readonly target:BoundedReportTarget;
  readonly supersedes:BoundedStoredStudent['supersedes'];readonly document:{readonly sourceKind:BoundedReportSourceKind;readonly ruleVersion:string|null;
    readonly facts:DayFacts|MergedStudyIntervals|BoundedLimitedFacts;readonly content:RenderedStudentReport|BoundedRenderedReport;
    readonly timeline:StudentReportTimeline|BoundedIntervalTimeline|null;readonly dayTimeline?:readonly ReportDaySegment[];readonly timelineStatus?:'expired';readonly sourceManifest:BoundedSourceManifest;
    readonly generatedAt:string;readonly publishedAt:string};}
export type BoundedReportIndexItem = Readonly<{studentId:string;displayName:string;status:'available';sourceKind:BoundedReportSourceKind;
  limited:boolean;reason:string|null;target:BoundedReportTarget}> | Readonly<{studentId:string;displayName:string;status:'failed';
  sourceKind:null;limited:false;reason:string;target:null}>;
export interface BoundedReportIndexPage {readonly schemaVersion:1;readonly status:'available';readonly header:BoundedReportHeader;
  readonly counts:BoundedReportCounts;readonly items:readonly BoundedReportIndexItem[];readonly nextCursor:string|null;}
export type EndReportItem = Readonly<{
  studentId: string; displayName: string; endedAt: string; status: 'processing' | 'limited' | 'ready';
  findingReasons: readonly (keyof BoundedReportCounts['byReason'])[];
}> & (Readonly<{reportId: null; revision: null}> | Readonly<{reportId: string; revision: number}>);
export interface EndReportIndex {
  readonly schemaVersion: 1; readonly status: 'available'; readonly items: readonly EndReportItem[];
  readonly nextStudentId: string | null;
}
export interface EndReportDetail extends Omit<BoundedReportDetail, 'header'> {
  readonly header: Readonly<{
    period: StudyPeriod; publicationKind: 'student_end'; publicationState: 'published' | 'limited'; publishedAt: string;
  }>;
  readonly revisions: readonly Readonly<{revision: number; publishedAt: string}>[];
}
const integer = (n:unknown,min=0):n is number => typeof n==='number'&&Number.isSafeInteger(n)&&n>=min;
const hash=(v:unknown):v is string=>typeof v==='string'&&/^[a-f0-9]{64}$/.test(v);
const text=(v:unknown):v is string=>typeof v==='string'&&v.length>0;
const strings=(v:unknown):v is string[]=>Array.isArray(v)&&v.every(x=>typeof x==='string');
const oneOf=(v:unknown,values:readonly string[])=>typeof v==='string'&&values.includes(v);
const same=(a:unknown,b:unknown)=>canonicalStudyInterval(a)===canonicalStudyInterval(b);
const requireValue=(v:unknown):void=>{if(!v)throw Error('invalid_bounded_report_record');};
const object=(v:unknown):Record<string,unknown>=>{requireValue(record(v));return v as Record<string,unknown>;};
const array=(v:unknown):unknown[]=>{requireValue(Array.isArray(v));return v as unknown[];};
const factors=['person_visible','phone_interaction','head_down','reading_or_writing','desk_resting'] as const;
const reasons=['absence_observed','phone_interaction_observed','desk_resting_observed'] as const;

/** Portable SHA-256: synchronous boundary integrity checks do not depend on Node or browser APIs. */
export function boundedReportHash(value:unknown):string {
  const input=canonicalStudyInterval(value), bytes:number[]=[];
  for(let i=0;i<input.length;i++){let c=input.charCodeAt(i);if(c>=0xd800&&c<=0xdbff){const d=input.charCodeAt(i+1);if(d>=0xdc00&&d<=0xdfff){c=0x10000+((c-0xd800)<<10)+(d-0xdc00);i++;}else c=0xfffd;}else if(c>=0xdc00&&c<=0xdfff)c=0xfffd;
    if(c<0x80)bytes.push(c);else if(c<0x800)bytes.push(0xc0|(c>>6),0x80|(c&63));else if(c<0x10000)bytes.push(0xe0|(c>>12),0x80|((c>>6)&63),0x80|(c&63));else bytes.push(0xf0|(c>>18),0x80|((c>>12)&63),0x80|((c>>6)&63),0x80|(c&63));}
  const length=bytes.length*8;bytes.push(128);while(bytes.length%64!==56)bytes.push(0);for(let i=7;i>=0;i--)bytes.push(Math.floor(length/2**(i*8))&255);
  const k=[0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];
  const h=[0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19],r=(x:number,n:number)=>(x>>>n)|(x<<(32-n));
  for(let start=0;start<bytes.length;start+=64){const w=new Array<number>(64);for(let i=0;i<16;i++)w[i]=((bytes[start+4*i]!<<24)|(bytes[start+4*i+1]!<<16)|(bytes[start+4*i+2]!<<8)|bytes[start+4*i+3]!)>>>0;for(let i=16;i<64;i++){const a=w[i-15]!,b=w[i-2]!;w[i]=((r(a,7)^r(a,18)^(a>>>3))+w[i-16]!+(r(b,17)^r(b,19)^(b>>>10))+w[i-7]!)>>>0;}
    let [a,b,c,d,e,f,g,z]=h as [number,number,number,number,number,number,number,number];for(let i=0;i<64;i++){const t1=(z+(r(e,6)^r(e,11)^r(e,25))+((e&f)^(~e&g))+k[i]!+w[i]!)>>>0,t2=((r(a,2)^r(a,13)^r(a,22))+((a&b)^(a&c)^(b&c)))>>>0;z=g;g=f;f=e;e=(d+t1)>>>0;d=c;c=b;b=a;a=(t1+t2)>>>0;}[a,b,c,d,e,f,g,z].forEach((v,i)=>{h[i]=(h[i]!+v)>>>0;});}
  return h.map(x=>x.toString(16).padStart(8,'0')).join('');
}
function target(v:unknown):void {const t=object(v);requireValue(keys(t,['facilityId','serviceDate','facilityRevision','studentId','reportId','revision'])&&id(t.facilityId)&&id(t.studentId)&&typeof t.serviceDate==='string'&&instant(t.serviceDate+'T00:00:00.000Z')&&integer(t.facilityRevision,1)&&integer(t.revision,1)&&t.reportId==='student-report-'+boundedReportHash([t.facilityId,t.serviceDate,t.studentId]));}
function ratio(v:unknown):void {const q=object(v);requireValue(keys(q,['numerator','denominator','value'])&&integer(q.numerator)&&integer(q.denominator)&&q.numerator<=q.denominator&&(q.denominator===0?q.value===null:q.value===q.numerator/q.denominator));}
function metrics(v:unknown):void {const m=object(v);requireValue(keys(m,factors));Object.values(m).forEach(ratio);}
function summary(v:unknown):void {const s=object(v);requireValue(keys(s,['counts','metrics','captureCoverage','presenceCoverage','absenceRatio','jointStudyObservation','headWithReading','headWithResting','factorUnknownCounts','exclusionCounts','periodMetrics']));metrics(s.metrics);for(const k of ['captureCoverage','presenceCoverage'])if(s[k]!==null)ratio(s[k]);for(const k of ['absenceRatio','jointStudyObservation','headWithReading','headWithResting'])ratio(s[k]);for(const k of ['counts','factorUnknownCounts','exclusionCounts'])requireValue(Object.values(object(s[k])).every(x=>integer(x)));for(const v of array(s.periodMetrics)){const p=object(v);requireValue(keys(p,['periodKey','metrics','presenceKnown','positiveStudyObservations'])&&text(p.periodKey)&&integer(p.presenceKnown)&&integer(p.positiveStudyObservations));metrics(p.metrics);}}
function intervalFacts(f:Record<string,unknown>,manifest:Record<string,unknown>):void {requireValue(keys(f,['schemaVersion','mode','period','studentId','window','summary','policySegments','samplingPolicyVersions','sessionState','quality','limitations','episodes','findings','absence','intervalRefs','latestObservedAt','focusValue'])&&f.schemaVersion===1&&f.mode==='interval-v1'&&f.focusValue===null&&strings(f.samplingPolicyVersions)&&oneOf(f.sessionState,['observed','not_started','end_unknown','unresolved']));const window=object(f.window),period=object(f.period);requireValue(keys(window,['start','end'])&&instant(window.start)&&instant(window.end)&&window.start<window.end&&(period.start as string)<=window.start&&window.end<=(period.end as string)&&(f.latestObservedAt===null||instant(f.latestObservedAt)&&window.start<=f.latestObservedAt&&f.latestObservedAt<window.end));const absence=object(f.absence);requireValue(keys(absence,['grace','charged','unknown'])&&integer(absence.grace)&&integer(absence.charged)&&integer(absence.unknown));summary(f.summary);for(const v of array(f.policySegments)){const segment=object(v);requireValue(keys(segment,['samplingPolicyVersion','cadenceMs','aggregationVersion','model','summary'])&&text(segment.samplingPolicyVersion)&&text(segment.aggregationVersion)&&integer(segment.cadenceMs,1));summary(segment.summary);}const ids=new Set<unknown>();for(const v of array(f.episodes)){const e=object(v);requireValue(keys(e,['episodeKey','sessionId','captureStreamId','reason','firstObservedAt','lastObservedAt','observationCount','maxObservedGapMs','originPeriodKey','periodKeys','status'])&&text(e.episodeKey)&&!ids.has(e.episodeKey)&&id(e.sessionId)&&id(e.captureStreamId)&&oneOf(e.reason,reasons)&&instant(e.firstObservedAt)&&instant(e.lastObservedAt)&&e.firstObservedAt<=e.lastObservedAt&&integer(e.observationCount,1)&&integer(e.maxObservedGapMs)&&oneOf(e.status,['candidate','limited'])&&strings(e.periodKeys));ids.add(e.episodeKey);}
  for(const v of array(f.findings)){const x=object(v);requireValue(keys(x,['reason','kind','episodeKeys','periodKeys'])&&oneOf(x.reason,[...reasons,'stable_study_observation','limited_observation'])&&oneOf(x.kind,['repeated_across_periods','single_prolonged','stable_study_observation','limited_observation'])&&strings(x.episodeKeys)&&x.episodeKeys.every(k=>ids.has(k))&&strings(x.periodKeys));}for(const v of array(f.intervalRefs)){const ref=object(v);requireValue(keys(ref,['intervalId','batchId','revision'])&&id(ref.intervalId)&&id(ref.batchId)&&integer(ref.revision,1));requireValue(array(manifest.selected).some(v=>{const s=object(v);return s.intervalId===ref.intervalId&&s.batchId===ref.batchId&&s.revision===ref.revision;}));}}
function timeline(v:unknown,period:StudyPeriod,manifest:Record<string,unknown>):void {const t=object(v);requireValue(keys(t,['schemaVersion','resolution','status','entries'])&&t.schemaVersion===2&&t.resolution==='interval-v1'&&oneOf(t.status,['available','limited']));let previous=period.start;for(const v of array(t.entries)){const e=object(v),w=object(e.window),ref=object(e.sourceRef);requireValue(keys(ref,['intervalId','batchId','revision'])&&id(ref.intervalId)&&id(ref.batchId)&&integer(ref.revision,1));requireValue(keys(e,['window','observedRange','summary','sourceRef'])&&keys(w,['start','end'])&&instant(w.start)&&instant(w.end)&&w.start>=previous&&w.start<w.end&&w.end<=period.end);previous=w.end as string;summary(e.summary);requireValue(array(manifest.selected).some(v=>{const s=object(v);return s.intervalId===ref.intervalId&&s.batchId===ref.batchId&&s.revision===ref.revision;}));if(e.observedRange!==null){const range=object(e.observedRange);requireValue(keys(range,['firstObservedAt','lastObservedAt'])&&instant(range.firstObservedAt)&&instant(range.lastObservedAt)&&range.firstObservedAt<=range.lastObservedAt&&w.start!<=range.firstObservedAt&&range.lastObservedAt<w.end!);}}}
function dayTimeline(value: unknown, period: Record<string, unknown>, hasIntervals: boolean): void {
  const segments = array(value);
  requireValue(segments.length > 0 && typeof period.start === 'string' && typeof period.end === 'string'
    && instant(period.start) && instant(period.end));
  let cursor = period.start as string;
  segments.forEach((raw, index) => {
    const segment = object(raw);
    const fields = ['index', 'start', 'end', 'status', 'reason', 'photo'];
    if ('observations' in segment) {
      fields.push('observations');
      const observed = array(segment.observations);
      requireValue(hasIntervals && segment.photo === true && segment.status !== 'inactive'
        && observed.length > 0 && observed.length <= reasons.length && new Set(observed).size === observed.length
        && observed.every(value => oneOf(value, reasons)));
    }
    requireValue(keys(segment, fields)
      && segment.index === index && segment.start === cursor && instant(segment.end) && segment.end > cursor
      && oneOf(segment.status, ['normal', 'attention', 'inactive', 'unknown'])
      && typeof segment.photo === 'boolean'
      && (hasIntervals || (!segment.photo && (segment.status === 'inactive' || segment.status === 'unknown')))
      && (segment.status === 'inactive' ? !segment.photo : true)
      && (segment.status === 'attention' ? oneOf(segment.reason, reasons) : segment.reason === null));
    cursor = segment.end as string;
  });
  requireValue(cursor === period.end);
}
function rendered(v:unknown):void {const c=object(v);requireValue(keys(c,['templateVersion','summary','priority','findings','highlightedFindingIds','sentences','focusValue'])&&c.templateVersion===BOUNDED_REPORT_VERSIONS.renderer&&text(c.summary)&&oneOf(c.priority,['repeated_across_periods','single_prolonged','limited_observation','stable_study_observation','observation_only'])&&c.focusValue===null&&strings(c.highlightedFindingIds)&&c.highlightedFindingIds.length<=3);const ids=new Set<string>();for(const v of array(c.findings)){const f=object(v);requireValue(keys(f,['findingId','reason','kind','episodeKeys','periodKeys','text'])&&id(f.findingId)&&text(f.text)&&strings(f.episodeKeys)&&strings(f.periodKeys)&&oneOf(f.reason,[...reasons,'stable_study_observation','limited_observation'])&&oneOf(f.kind,['repeated_across_periods','single_prolonged','stable_study_observation','limited_observation'])&&!ids.has(f.findingId as string));ids.add(f.findingId as string);}requireValue((c.highlightedFindingIds as string[]).every(x=>ids.has(x)));for(const v of array(c.sentences)){const s=object(v);requireValue(keys(s,['kind','text','factPaths'])&&oneOf(s.kind,['summary','metric','timeline','quality'])&&text(s.text)&&strings(s.factPaths)&&s.factPaths.every(p=>p.startsWith('facts.')));}}
/** Same deterministic template as the Java server; input is already checked sufficient statistics. */
export function renderBoundedReport(facts:MergedStudyIntervals|BoundedLimitedFacts,sourceKind:Exclude<BoundedReportSourceKind,'raw-observations-v1'>):BoundedRenderedReport {
  const f=facts as MergedStudyIntervals,interval=sourceKind==='interval-v1',sufficient=facts.quality==='sufficient';
  const labels:Record<string,string>={absence_observed:'자리비움으로 분류된 관찰',phone_interaction_observed:'휴대전화 상호작용',desk_resting_observed:'엎드린 모습'};
  const order:Record<string,number>={repeated_across_periods:0,single_prolonged:1,limited_observation:2,stable_study_observation:3};
  const findings:BoundedRenderedReport['findings'][number][]=interval?f.findings.map(x=>({...x,
    findingId:'interval-finding-'+boundedReportHash([f.studentId,x.reason,x.kind,x.episodeKeys,x.periodKeys]),
    text:labels[x.reason]?(x.kind==='repeated_across_periods'?`${labels[x.reason]}이 서로 다른 시간대에 반복됐습니다.`:`한 구간에서 ${labels[x.reason]}이 이어졌습니다. 반복 발생과는 구분해 확인해 주세요.`):x.reason==='stable_study_observation'?'오늘 관찰된 학습 모습은 안정적입니다.':'자료가 부족해 하루 종합 판단을 유보합니다.'})):[];
  findings.sort((a,b)=>order[a.kind]!-order[b.kind]!||(a.findingId<b.findingId?-1:a.findingId>b.findingId?1:0));const management=findings.filter(x=>labels[x.reason]);
  const priority:BoundedRenderedReport['priority']=management.length?management[0]!.kind:!sufficient?'limited_observation':findings.some(x=>x.kind==='stable_study_observation')?'stable_study_observation':'observation_only';
  let summary=management.length?(priority==='repeated_across_periods'?'여러 시간대에 반복된 관찰이 있어 확인이 필요합니다.':'한 구간에서 이어진 관찰이 있어 확인이 필요합니다.'):sourceKind==='mixed-unsupported-v1'?'서로 다른 입력 자료의 연결을 확인할 수 없어 하루 종합 판단을 유보합니다.':facts.sessionState==='not_started'?'학습 시작 기록이 없어 학습 중 관찰을 확인할 수 없습니다.':facts.sessionState==='unresolved'?'학습 구간을 확인할 수 없어 하루 종합 판단을 유보합니다.':facts.sessionState==='end_unknown'?'학습 종료가 확인되지 않아 하루 종합 판단을 유보합니다.':facts.quality==='no_data'?'학습 기록은 있으나 분석 결과가 없어 하루 종합 판단을 유보합니다.':!sufficient?'자료가 부족해 하루 종합 판단을 유보합니다.':priority==='stable_study_observation'?'오늘 관찰된 학습 모습은 안정적입니다.':'관찰 결과를 요약했습니다. 하루 학습 태도를 단정할 근거는 부족합니다.';
  if(management.length&&!sufficient)summary+=' 자료가 부족해 하루 종합 판단은 유보합니다.';
  const sentences:BoundedRenderedReport['sentences'][number][]=[{kind:'summary',text:summary,factPaths:['facts.quality']}];
  if(interval){const names:Record<string,string>={person_visible:'재석',reading_or_writing:'읽기·필기',phone_interaction:'휴대전화 상호작용',desk_resting:'엎드린 모습',head_down:'머리 숙임'};
    for(const key of ['person_visible','reading_or_writing','phone_interaction','desk_resting','head_down'] as const){const q=f.summary.metrics[key];sentences.push({kind:'metric',text:`${names[key]} 관찰: ${q.numerator}/${q.denominator}회. 사진 관찰 비율이며 실제 행동 시간은 아닙니다.`,factPaths:['facts.summary.metrics.'+key]});}
    const koreanTime=(at:string)=>{const x=new Date(Date.parse(at)+9*3600000).toISOString();return x.slice(0,10)+' '+x.slice(11,19);};for(const e of f.episodes)sentences.push({kind:'timeline',text:`${koreanTime(e.firstObservedAt)}~${koreanTime(e.lastObservedAt)}(한국 시간)의 ${e.observationCount}개 관찰 시점에서 ${labels[e.reason]}이 확인됐습니다.`,factPaths:['facts.episodes']});
    sentences.push({kind:'quality',text:'수신·누락·실패·판독 불가·제외 건수와 분모를 함께 확인해 주세요.',factPaths:['facts.summary.counts']});}
  sentences.push({kind:'quality',text:'자료가 없는 구간을 자리비움이나 정상 관찰로 판정하지 않습니다.',factPaths:['facts.limitations']});
  return {templateVersion:BOUNDED_REPORT_VERSIONS.renderer,summary,priority,findings,highlightedFindingIds:findings.slice(0,3).map(x=>x.findingId),sentences,focusValue:null};
}
function stored(v:unknown):void {const p=object(v);requireValue(keys(p,['schemaVersion','target','supersedes','sourceKind','preparationVersion','rendererVersion','semanticVersion','ruleVersion','sourceManifest','facts','content','timeline'])&&p.schemaVersion===1&&p.preparationVersion===BOUNDED_REPORT_VERSIONS.preparation&&p.semanticVersion===BOUNDED_REPORT_VERSIONS.semantic&&(p.ruleVersion===null||typeof p.ruleVersion==='string'&&/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(p.ruleVersion))&&oneOf(p.sourceKind,['raw-observations-v1','interval-v1','no-data-v1','mixed-unsupported-v1']));target(p.target);const t=object(p.target);if(p.supersedes!==null){const prev=object(p.supersedes);requireValue(keys(prev,['reportId','revision'])&&prev.reportId===t.reportId&&integer(prev.revision,1)&&prev.revision<(t.revision as number));}
  const m=object(p.sourceManifest),f=object(p.facts);requireValue(keys(m,['dataCutoff','selected','manifestHash'])&&instant(m.dataCutoff)&&Array.isArray(m.selected)&&m.selected.every(record)&&m.manifestHash===boundedReportHash(m.selected));const period=validateStudyPeriod(f.period);requireValue(period.ok);if(!period.ok)return;requireValue(period.value.facilityId===t.facilityId&&period.value.serviceDate===t.serviceDate&&f.studentId===t.studentId&&oneOf(f.quality,['sufficient','limited','no_data'])&&strings(f.limitations));
  if(p.sourceKind==='raw-observations-v1'){const focus=validateFocusSummary(f.focus),c=object(p.content);requireValue(keys(f,['studentId','period','input','sessionState','quality','limitations','metrics','focus','episodes'])&&focus.ok&&object(f.focus).value===null&&p.rendererVersion==='study-report-ko-v2'&&keys(c,['templateVersion','supportingFacts','summary','findings','highlightedFindingIds','sentences','evidenceRefs','priority'])&&c.templateVersion===p.rendererVersion&&text(c.summary));metrics(f.metrics);}
  else {requireValue(p.rendererVersion===BOUNDED_REPORT_VERSIONS.renderer);rendered(p.content);if(p.sourceKind==='interval-v1')intervalFacts(f,m);else requireValue(keys(f,['studentId','period','sessionState','quality','limitations','metrics','focusValue','observationCounts','expectedObservations'])&&f.metrics===null&&f.focusValue===null&&f.quality!=='sufficient'&&oneOf(f.sessionState,['not_started','observed','end_unknown','unresolved'])&&(f.expectedObservations===null||integer(f.expectedObservations))&&(f.observationCounts===null||Object.values(object(f.observationCounts)).every(v=>integer(v))));requireValue(same(p.content,renderBoundedReport(f as unknown as MergedStudyIntervals|BoundedLimitedFacts,p.sourceKind as Exclude<BoundedReportSourceKind,'raw-observations-v1'>)));timeline(p.timeline,period.value,m);}}
function result<T>(v:unknown,check:(v:unknown)=>void):ServiceValidation<T>{try{check(v);return {ok:true,value:structuredCopy(v) as T};}catch{return {ok:false,issues:[{code:'invalid_shape',path:'boundedReport'}]};}}
function structuredCopy(v:unknown):unknown {if(Array.isArray(v))return v.map(structuredCopy);if(record(v))return Object.fromEntries(Object.entries(v).map(([k,x])=>[k,structuredCopy(x)]));return v;}
export function validateBoundedStoredStudent(v:unknown):ServiceValidation<BoundedStoredStudent>{return result(v,stored);}
function counts(v:unknown):void {const c=object(v);requireValue(keys(c,['rosterStudents','managementStudents','limitedStudents','processingFailedStudents','noDataStudents','byReason'])&&['rosterStudents','managementStudents','limitedStudents','processingFailedStudents','noDataStudents'].every(k=>integer(c[k])));const total=c.rosterStudents as number,failed=c.processingFailedStudents as number;requireValue(failed<=total&&(c.limitedStudents as number)<=total-failed&&(c.noDataStudents as number)<=(c.limitedStudents as number)&&(c.managementStudents as number)<=total-failed);const r=object(c.byReason);requireValue(keys(r,reasons)&&Object.values(r).every(x=>integer(x)&&x<=total-failed));}
function header(v:unknown):void {const h=object(v);requireValue(keys(h,['schemaVersion','facilityReportId','facilityRevision','period','publicationSlot','publicationState','dataCutoff','publishedAt','policyHash','preparationVersion','semanticVersion','publicationKind','supersedes','counts'])&&h.schemaVersion===1&&id(h.facilityReportId)&&integer(h.facilityRevision,1)&&validateStudyPeriod(h.period).ok&&oneOf(h.publicationSlot,['first_22','supplement_02'])&&oneOf(h.publicationState,['published','limited'])&&instant(h.dataCutoff)&&instant(h.publishedAt)&&h.dataCutoff<=h.publishedAt&&hash(h.policyHash)&&h.preparationVersion===BOUNDED_REPORT_VERSIONS.preparation&&h.semanticVersion===BOUNDED_REPORT_VERSIONS.semantic&&oneOf(h.publicationKind,['first','delayed_first','supplement']));counts(h.counts);if(h.supersedes!==null){const prev=object(h.supersedes);requireValue(keys(prev,['facilityReportId','revision'])&&prev.facilityReportId===h.facilityReportId&&integer(prev.revision,1)&&prev.revision<(h.facilityRevision as number));}}
export function validateBoundedReportDetail(v: unknown): ServiceValidation<BoundedReportDetail> {
  return result(v, value => {
    const detail = object(value);
    requireValue(keys(detail, ['schemaVersion', 'status', 'header', 'target', 'supersedes', 'document'])
      && detail.schemaVersion === 2 && detail.status === 'available');
    header(detail.header);
    target(detail.target);
    const h = object(detail.header), document = object(detail.document), t = object(detail.target);
    const fields = ['sourceKind', 'ruleVersion', 'facts', 'content', 'timeline', 'sourceManifest', 'generatedAt', 'publishedAt'];
    const expired = Object.prototype.hasOwnProperty.call(document, 'timelineStatus');
    if ('dayTimeline' in document) {
      requireValue(!expired && oneOf(document.sourceKind, ['interval-v1', 'no-data-v1']));
      fields.push('dayTimeline');
      dayTimeline(document.dayTimeline, object(h.period), document.sourceKind === 'interval-v1');
    }
    if (expired) {
      fields.push('timelineStatus');
      requireValue(document.timelineStatus === 'expired' && document.timeline === null);
    }
    requireValue(keys(document, fields)
      && document.generatedAt === h.publishedAt && document.publishedAt === h.publishedAt
      && h.facilityRevision === t.facilityRevision && same(h.period, object(document.facts).period)
      && object(document.sourceManifest).dataCutoff === h.dataCutoff);
    const timelineForValidation = expired && document.sourceKind !== 'raw-observations-v1'
      ? { schemaVersion: 2, resolution: 'interval-v1', status: 'available', entries: [] }
      : document.timeline;
    stored({
      schemaVersion: 1, target: t, supersedes: detail.supersedes, sourceKind: document.sourceKind,
      preparationVersion: h.preparationVersion, rendererVersion: object(document.content).templateVersion,
      semanticVersion: h.semanticVersion, ruleVersion: document.ruleVersion,
      sourceManifest: document.sourceManifest, facts: document.facts, content: document.content,
      timeline: timelineForValidation,
    });
  });
}

export function validateEndReportIndex(value: unknown): ServiceValidation<EndReportIndex> {
  return result(value, raw => {
    const index = object(raw), items = array(index.items);
    requireValue(keys(index, ['schemaVersion', 'status', 'items', 'nextStudentId']) &&
      index.schemaVersion === 1 && index.status === 'available' && items.length <= 50);
    let previous = '';
    for (const rawItem of items) {
      const item = object(rawItem);
      requireValue(keys(item, ['studentId', 'displayName', 'endedAt', 'status', 'reportId', 'revision', 'findingReasons'])
        && id(item.studentId) && (item.studentId as string) > previous && text(item.displayName) &&
        instant(item.endedAt) && oneOf(item.status, ['processing', 'limited', 'ready']) &&
        (item.reportId === null ? item.revision === null && item.status !== 'ready' : id(item.reportId) && integer(item.revision, 1)) &&
        array(item.findingReasons).every(reason => oneOf(reason, reasons)));
      previous = item.studentId as string;
    }
    requireValue(index.nextStudentId === null || items.length === 50 && index.nextStudentId === previous);
  });
}

export function validateEndReportDetail(value: unknown): ServiceValidation<EndReportDetail> {
  return result(value, raw => {
    const detail = object(raw), header = object(detail.header), document = object(detail.document);
    const facts = object(document.facts);
    const revisions = array(detail.revisions);
    requireValue(keys(detail, ['schemaVersion', 'status', 'header', 'target', 'supersedes', 'document', 'revisions'])
      && detail.schemaVersion === 2 && detail.status === 'available'
      && keys(header, ['period', 'publicationKind', 'publicationState', 'publishedAt'])
      && header.publicationKind === 'student_end' && instant(header.publishedAt)
      && header.publicationState === (facts.quality === 'sufficient' ? 'published' : 'limited')
      && same(header.period, facts.period)
      && revisions.length > 0 && revisions.length <= 100);
    let previous = Number.POSITIVE_INFINITY;
    for (const rawRevision of revisions) {
      const revision = object(rawRevision);
      requireValue(keys(revision, ['revision', 'publishedAt']) && integer(revision.revision, 1)
        && (revision.revision as number) < previous && instant(revision.publishedAt));
      previous = revision.revision as number;
    }
    const fields = ['sourceKind', 'ruleVersion', 'facts', 'content', 'timeline', 'sourceManifest', 'generatedAt', 'publishedAt'];
    const expired = Object.prototype.hasOwnProperty.call(document, 'timelineStatus');
    if ('dayTimeline' in document) {
      requireValue(!expired && oneOf(document.sourceKind, ['interval-v1', 'no-data-v1']));
      fields.push('dayTimeline');
      dayTimeline(document.dayTimeline, object(header.period), document.sourceKind === 'interval-v1');
    }
    if (expired) fields.push('timelineStatus');
    requireValue(keys(document, fields) && oneOf(document.sourceKind, ['interval-v1', 'no-data-v1'])
      && (!expired || document.timelineStatus === 'expired' && document.timeline === null)
      && document.generatedAt === header.publishedAt && document.publishedAt === header.publishedAt
      && (object(document.sourceManifest).dataCutoff as string) <= (header.publishedAt as string));
    stored({
      schemaVersion: 1, target: detail.target, supersedes: detail.supersedes, sourceKind: document.sourceKind,
      preparationVersion: BOUNDED_REPORT_VERSIONS.preparation, rendererVersion: BOUNDED_REPORT_VERSIONS.renderer,
      semanticVersion: BOUNDED_REPORT_VERSIONS.semantic, ruleVersion: document.ruleVersion,
      sourceManifest: document.sourceManifest, facts, content: document.content,
      timeline: expired ? { schemaVersion: 2, resolution: 'interval-v1', status: 'available', entries: [] } : document.timeline,
    });
  });
}
export function validateBoundedReportIndexPage(v:unknown):ServiceValidation<BoundedReportIndexPage>{return result(v,v=>{const p=object(v);requireValue(keys(p,['schemaVersion','status','header','counts','items','nextCursor'])&&p.schemaVersion===1&&p.status==='available'&&(p.nextCursor===null||text(p.nextCursor)));header(p.header);counts(p.counts);let previous='';for(const v of array(p.items)){const i=object(v);requireValue(keys(i,['studentId','displayName','status','sourceKind','limited','reason','target'])&&id(i.studentId)&&(i.studentId as string)>previous&&text(i.displayName)&&typeof i.limited==='boolean'&&(i.reason===null||text(i.reason)));previous=i.studentId as string;if(i.status==='failed')requireValue(i.target===null&&i.sourceKind===null&&i.limited===false&&text(i.reason));else{requireValue(i.status==='available'&&oneOf(i.sourceKind,['raw-observations-v1','interval-v1','no-data-v1','mixed-unsupported-v1']));target(i.target);const t=object(i.target),h=object(p.header);requireValue(t.studentId===i.studentId&&t.facilityRevision===h.facilityRevision&&t.facilityId===object(h.period).facilityId&&t.serviceDate===object(h.period).serviceDate);}}});}
