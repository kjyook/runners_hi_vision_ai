import type { ServiceValidation } from "./identity.js";
import type { StudyPeriod } from "./study-read-models.js";
import type { StudyIntervalBatch, StudyIntervalCandidate, StudyIntervalReceipt, StudyIntervalSummary } from "./study-interval.js";
import type { StudyRecentStateReceipt, StudyRecentStateSnapshot, StudyRecentStateValue } from "./study-sync.js";
import { validateStudyRecentStateSnapshot, validateStudyRecentStateResult } from "./study-sync.js";
import { canonicalStudyInterval, validateStudyIntervalResult, STUDY_INTERVAL_LIMITS, STUDY_INTERVAL_REASONS } from "./study-interval.js";
import { isObservationHash } from "./observation.js";
import * as v from "./study-sync-validation.js";

/** Bounded interactive read protocol. Recent cache is never an additive base contribution. */
export const TEACHER_OBSERVATIONS_PATH = "/api/study-observations";
// Each existing merge sample can start at most one episode per supported reason.
// Findings select either repeated episodes or individual prolonged episodes, plus one quality finding.
const maxDailyEpisodes=STUDY_INTERVAL_LIMITS.maxMergeSamples*STUDY_INTERVAL_REASONS.length;
export const TEACHER_OBSERVATIONS_LIMITS = Object.freeze({ maxPage: 50, maxParts: 1024, maxBytes: 4_194_304, maxBuckets: 192,
  maxDailyEpisodes, maxDailyFindings: maxDailyEpisodes+1, maxDailyPeriods: 172_800_000/60_000 });
function dailyArrayLimit(path:readonly (string|number)[]):number {
  if(path[0]!=="observation"||path[1]!=="analysis")return 2048;
  // Existing maximum operating span / minimum supported quality period: 48h / 1min.
  if(path.length===4&&path[2]==="summary"&&path[3]==="periodMetrics")return TEACHER_OBSERVATIONS_LIMITS.maxDailyPeriods;
  if(path.length===5&&(path[2]==="episodes"||path[2]==="findings")&&typeof path[3]==="number"&&path[4]==="periodKeys")return TEACHER_OBSERVATIONS_LIMITS.maxDailyPeriods;
  if(path.length===3&&path[2]==="episodes")return TEACHER_OBSERVATIONS_LIMITS.maxDailyEpisodes;
  if(path.length===3&&path[2]==="findings")return TEACHER_OBSERVATIONS_LIMITS.maxDailyFindings;
  if(path.length===5&&path[2]==="findings"&&typeof path[3]==="number"&&path[4]==="episodeKeys")return TEACHER_OBSERVATIONS_LIMITS.maxDailyEpisodes;
  return 2048;
}
export interface TeacherObservationStudent { readonly studentId: string; readonly displayName: string; readonly status: "active" | "inactive"; }
export interface TeacherObservationPart {
  readonly source: StudyIntervalReceipt;
  readonly window: StudyIntervalBatch["window"];
  readonly summary: StudyIntervalSummary;
  readonly sessionState: StudyIntervalBatch["sessionState"];
  readonly limitations: readonly string[];
  readonly latestObservedAt: string | null;
  readonly candidates: readonly StudyIntervalCandidate[];
}
export interface TeacherObservationBucket {
  readonly start: string; readonly end: string;
  readonly status: "received" | "not_received" | "not_yet_due";
  readonly parts: readonly TeacherObservationPart[];
}
export type TeacherObservationRecent = { readonly status: "not_received" } | {
  readonly status: "available"; readonly snapshot: StudyRecentStateSnapshot; readonly receipt: StudyRecentStateReceipt;
  readonly sourceStale: boolean; readonly ageMs: number;
};
export interface TeacherStudentObservation {
  readonly baseStatus: "received" | "not_received";
  readonly buckets: readonly TeacherObservationBucket[];
  readonly analysis: StudyRecentStateValue | null;
  readonly latestObservedAt: string | null; readonly latestReceivedAt: string | null;
  readonly recent: TeacherObservationRecent; readonly focusValue: null;
}
interface Header {
  readonly status: "available"; readonly schemaVersion: 1; readonly queryVersion: 1; readonly mode: "interval-v1";
  readonly period: StudyPeriod; readonly queryAt: string; readonly directoryVersion: string;
}
export interface TeacherObservationPage extends Header {
  readonly scope: "facility" | "assigned_students";
  readonly page: { readonly after: string | null; readonly limit: number; readonly nextAfter: string | null };
  readonly students: readonly TeacherObservationStudent[];
}
export interface TeacherObservationDetail extends Header {
  readonly scope: "student"; readonly student: TeacherObservationStudent; readonly observation: TeacherStudentObservation;
}
export type TeacherObservationFailure = "forbidden" | "invalid_request" | "not_found" | "policy_unavailable" | "scope_changed" | "retryable_error";
export type TeacherObservationResult = TeacherObservationPage | TeacherObservationDetail
  | { readonly status: "forbidden"; readonly reason: "unauthenticated" | "forbidden" }
  | { readonly status: "invalid_request" | "not_found" | "policy_unavailable" | "scope_changed" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" | "capacity_exceeded" };
const same = (a: unknown,b: unknown) => canonicalStudyInterval(a) === canonicalStudyInterval(b);
const nullableAt = (input: unknown): string | null => input === null ? null : v.instant(input);
function student(raw:unknown) {
  const s=v.exact(raw,["studentId","displayName","status"]);
  v.need(v.isServiceId(s.studentId)&&v.member(s.status,"active","inactive"));v.need(v.safeText(s.displayName,200).trim().length>0);return s;
}
function window(raw:unknown,period:StudyPeriod) {
  const w=v.exact(raw,["start","end"]),start=v.instant(w.start),end=v.instant(w.end);
  v.need(start<end&&start>=period.start&&end<=period.end);return {start,end};
}
function analysis(raw:unknown,period:StudyPeriod,start:string,end:string):void {
  const r=v.exact(raw,["sessionState","quality","limitations","summary","episodes","findings","absence","latestObservedAt","focusValue"]);
  v.need(v.member(r.sessionState,"observed","not_started","end_unknown","unresolved")&&v.member(r.quality,"sufficient","limited","no_data")&&r.focusValue===null);
  const limits=v.strings(r.limitations,128);v.summary(r.summary,period.serviceDate,TEACHER_OBSERVATIONS_LIMITS.maxDailyPeriods);const counts=v.object(v.object(r.summary).counts);
  v.need((r.quality==="no_data")===(v.n(counts,"observationsReceived")===0));
  v.need(r.quality==="sufficient"?r.sessionState==="observed"&&limits.every(x=>x==="attention_policy_unconfigured"):limits.length>0);
  const at=nullableAt(r.latestObservedAt);v.need(at===null?v.n(counts,"capturesReceived")===0:v.n(counts,"capturesReceived")>0&&at>=start&&at<end);
  const a=v.exact(r.absence,["grace","charged","unknown"]);v.need(v.n(a,"grace")+v.n(a,"charged")+v.n(a,"unknown")===v.n(counts,"absent"));
  v.need(Array.isArray(r.episodes)&&r.episodes.length<=TEACHER_OBSERVATIONS_LIMITS.maxDailyEpisodes);const episodes=new Map<string,Record<string,unknown>>();let prior="";
  for(const raw of r.episodes){const e=v.exact(raw,["episodeKey","sessionId","captureStreamId","reason","firstObservedAt","lastObservedAt","observationCount","maxObservedGapMs","originPeriodKey","periodKeys","status"]);
    const key=v.safeText(e.episodeKey),first=v.instant(e.firstObservedAt),last=v.instant(e.lastObservedAt),count=v.n(e,"observationCount"),gap=v.n(e,"maxObservedGapMs",172800000);
    v.need(v.isServiceId(e.sessionId)&&v.isServiceId(e.captureStreamId)&&v.member(e.reason,"absence_observed","phone_interaction_observed","desk_resting_observed")&&v.member(e.status,"candidate","limited")&&!episodes.has(key)&&count>0&&first>=start&&first<=last&&last<end);
    v.need(count===1?first===last&&gap===0:first<last&&gap>0&&gap<=v.ms(last)-v.ms(first)&&gap*(count-1)>=v.ms(last)-v.ms(first));
    const order=[first,e.reason,key].join("\u0000");v.need(prior===""||prior.localeCompare(order)<=0);prior=order;
    const periods=v.strings(e.periodKeys,TEACHER_OBSERVATIONS_LIMITS.maxDailyPeriods,x=>typeof x==="string"&&x.startsWith(period.serviceDate+":period:")&&v.periodIndex(x)<=2879);v.need(periods.includes(v.str(e.originPeriodKey)));episodes.set(key,e);
  }
  v.need(Array.isArray(r.findings)&&r.findings.length<=TEACHER_OBSERVATIONS_LIMITS.maxDailyFindings);const seen=new Set<string>();let limited=0;
  for(const raw of r.findings){const f=v.exact(raw,["reason","kind","episodeKeys","periodKeys"]);v.need(Array.isArray(f.episodeKeys)&&f.episodeKeys.length<=TEACHER_OBSERVATIONS_LIMITS.maxDailyEpisodes&&new Set(f.episodeKeys).size===f.episodeKeys.length);
    const periods=v.strings(f.periodKeys,TEACHER_OBSERVATIONS_LIMITS.maxDailyPeriods,x=>typeof x==="string"&&x.startsWith(period.serviceDate+":period:")&&v.periodIndex(x)<=2879);
    if(f.reason==="limited_observation"){v.need(f.kind===f.reason&&f.episodeKeys.length===0&&periods.length===0&&r.quality!=="sufficient");limited++;}
    else if(f.reason==="stable_study_observation")v.need(f.kind===f.reason&&f.episodeKeys.length===0&&periods.length>0&&r.quality==="sufficient");
    else {v.need(v.member(f.reason,"absence_observed","phone_interaction_observed","desk_resting_observed")&&v.member(f.kind,"repeated_across_periods","single_prolonged")&&periods.length>0&&f.episodeKeys.length>0);
      for(const key of f.episodeKeys){v.need(typeof key==="string");const e=episodes.get(key);v.need(e&&e.reason===f.reason&&e.status==="candidate");}v.need(f.kind==="single_prolonged"?f.episodeKeys.length===1:f.episodeKeys.length>=2);}
    const key=canonicalStudyInterval(f);v.need(!seen.has(key));seen.add(key);
  }v.need(limited===(r.quality==="sufficient"?0:1));
}
function observation(raw:unknown,period:StudyPeriod,studentId:string,queryAt:string):void {
  const r=v.exact(raw,["baseStatus","buckets","analysis","latestObservedAt","latestReceivedAt","recent","focusValue"]);v.need(v.member(r.baseStatus,"received","not_received")&&r.focusValue===null);
  v.need(Array.isArray(r.buckets)&&r.buckets.length===Math.ceil((v.ms(period.end)-v.ms(period.start))/900000)&&r.buckets.length<=192);
  const ids=new Set<string>();let partCount=0;let latest:string|null=null,received:string|null=null;
  for(let i=0;i<r.buckets.length;i++){const bucket=v.exact(r.buckets[i],["start","end","status","parts"]),start=v.instant(bucket.start),end=v.instant(bucket.end);
    v.need(v.ms(start)===v.ms(period.start)+i*900000&&v.ms(end)===Math.min(v.ms(start)+900000,v.ms(period.end))&&Array.isArray(bucket.parts));
    v.need(bucket.status===(bucket.parts.length>0?"received":start>=queryAt?"not_yet_due":"not_received"));let priorEnd=start;
    for(const raw of bucket.parts){v.need(++partCount<=1024);const p=v.exact(raw,["source","window","summary","sessionState","limitations","latestObservedAt","candidates"]),w=window(p.window,period);
      v.need(w.start>=priorEnd&&w.end<=end);priorEnd=w.end;v.summary(p.summary,period.serviceDate);v.need(v.member(p.sessionState,"observed","not_started","end_unknown","unresolved"));v.strings(p.limitations,128);
      const receipt=validateStudyIntervalResult({status:"accepted",receipt:p.source});v.need(receipt.ok&&receipt.value.status==="accepted");const ref=receipt.value.receipt;v.need(!ids.has(ref.intervalId)&&ref.receivedAt<=queryAt);ids.add(ref.intervalId);if(received===null||ref.receivedAt>received)received=ref.receivedAt;
      const at=nullableAt(p.latestObservedAt);const counts=v.object(v.object(p.summary).counts);v.need(at===null?v.n(counts,"capturesReceived")===0:v.n(counts,"capturesReceived")>0&&at>=w.start&&at<w.end);if(at!==null&&(latest===null||at>latest))latest=at;
      v.need(Array.isArray(p.candidates)&&p.candidates.length<=3);const evidence=new Set<string>();
      for(const raw of p.candidates){const c=v.exact(raw,["evidenceId","captureId","contentHash","mimeType","byteSize","capturedAt","reason","episodeKey"]);
        v.need(v.isServiceId(c.evidenceId)&&v.isServiceId(c.captureId)&&isObservationHash(c.contentHash)&&c.mimeType==="image/jpeg"&&v.integer(c.byteSize,1)&&v.member(c.reason,"absence_observed","phone_interaction_observed","desk_resting_observed"));const time=v.instant(c.capturedAt);v.need(time>=w.start&&time<w.end&&!evidence.has(c.evidenceId));evidence.add(c.evidenceId);v.safeText(c.episodeKey);}
    }
  }
  v.need((r.baseStatus==="not_received")===(partCount===0)&&r.latestObservedAt===latest&&r.latestReceivedAt===received);
  if(partCount===0)v.need(r.analysis===null);else {analysis(r.analysis,period,period.start,period.end);v.need(v.object(r.analysis).latestObservedAt===latest);}
  const recent=v.object(r.recent);
  if(recent.status==="not_received")v.exact(recent,["status"]);else {v.exact(recent,["status","snapshot","receipt","sourceStale","ageMs"]);v.need(recent.status==="available"&&typeof recent.sourceStale==="boolean");
    const snapshot=validateStudyRecentStateSnapshot(recent.snapshot),receipt=validateStudyRecentStateResult({status:"accepted",receipt:recent.receipt});v.need(snapshot.ok&&receipt.ok&&receipt.value.status==="accepted");
    v.need(same(snapshot.value.period,period)&&snapshot.value.scope.studentId===studentId&&snapshot.value.asOf<=queryAt&&receipt.value.receipt.snapshotId===snapshot.value.snapshotId&&receipt.value.receipt.receivedAt<=queryAt&&recent.ageMs===v.ms(queryAt)-v.ms(snapshot.value.asOf));}
}
export function validateTeacherObservationResult(input:unknown):ServiceValidation<TeacherObservationResult> {
  try {const r=v.object(v.scopedSnapshot(input,{maxBytes:TEACHER_OBSERVATIONS_LIMITS.maxBytes,arrayLimit:dailyArrayLimit}));
    if(r.status!=="available") {
      if(r.status==="forbidden"){v.exact(r,["status","reason"]);v.need(v.member(r.reason,"unauthenticated","forbidden"));}
      else if(r.status==="retryable_error"){v.exact(r,["status","reason"]);v.need(v.member(r.reason,"dependency_failure","capacity_exceeded"));}
      else {v.exact(r,["status"]);v.need(v.member(r.status,"invalid_request","not_found","policy_unavailable","scope_changed"));}
    }else {
      const keys=["status","schemaVersion","queryVersion","mode","period","queryAt","directoryVersion","scope"];
      v.need(r.schemaVersion===1&&r.queryVersion===1&&r.mode==="interval-v1"&&typeof r.directoryVersion==="string"&&/^directory-v[1-9][0-9]{0,15}$/.test(r.directoryVersion));const period=v.period(r.period),queryAt=v.instant(r.queryAt);v.need(v.ms(period.end)-v.ms(period.start)<=172800000);
      if(r.scope==="student"){v.exact(r,[...keys,"student","observation"]);const s=student(r.student);observation(r.observation,period,v.str(s.studentId),queryAt);}
      else {v.exact(r,[...keys,"page","students"]);v.need(v.member(r.scope,"facility","assigned_students"));const p=v.exact(r.page,["after","limit","nextAfter"]);v.need((p.after===null||v.isServiceId(p.after))&&(p.nextAfter===null||v.isServiceId(p.nextAfter))&&v.integer(p.limit,1,50)&&Array.isArray(r.students)&&r.students.length<=p.limit);let prior=p.after===null?"":v.str(p.after);
        for(const raw of r.students){const s=student(raw);v.need(prior<v.str(s.studentId));prior=v.str(s.studentId);}v.need(p.nextAfter===null||r.students.length===p.limit&&p.nextAfter===prior);}
    }return {ok:true,value:r as unknown as TeacherObservationResult};
  }catch{return {ok:false,issues:[{code:"invalid_shape",path:"teacherObservations"}]};}
}
