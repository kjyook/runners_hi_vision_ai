import type { ModelProvenance } from "./observation.js";
import type { StudyPeriod } from "./study-read-models.js";
import type { StudyIntervalBatch, StudyIntervalReceipt, StudyIntervalResult } from "./study-interval.js";
import type { MergedStudyIntervals, StudyIntervalAnalysisPolicy } from "./study-interval-merge.js";

/** Technical transport/cache limits, not operating thresholds or performance guarantees. */
export const STUDY_INTERVAL_SYNC_PATH = "/api/study-intervals/sync";
export const STUDY_INTERVAL_RECEIPTS_PATH = "/api/study-intervals/deliveries/";
export const STUDY_INTERVAL_PREPARE_PATH = "/api/study-intervals/prepare";
export const STUDY_SYNC_LIMITS = Object.freeze({ maxBytes: 1_048_576, maxSourceRefs: 128,
  maxRecentWindowMs: 1_800_000, maxEpisodes: 512, maxFindings: 512, maxPeriods: 128, maxExclusionKeys: 128 });
export interface StudySyncScope { readonly facilityId: string; readonly studentId: string; readonly deviceId: string; }
export interface StudyRecentSourceRef { readonly intervalId: string; readonly revision: number; readonly batchId: string; readonly contentHash: string; }
export type StudyRecentStateValue = Pick<MergedStudyIntervals,
  "sessionState" | "quality" | "limitations" | "summary" | "episodes" | "findings" | "absence" | "latestObservedAt" | "focusValue">;
/** Nonadditive cache claim. It must never be counted as another day/base contribution. */
export interface StudyRecentStateSnapshot {
  readonly schemaVersion: 1; readonly snapshotId: string; readonly scope: StudySyncScope;
  readonly period: StudyPeriod; readonly asOf: string; readonly window: { readonly start: string; readonly end: string };
  readonly sourceRefs: readonly StudyRecentSourceRef[]; readonly policyHash: string; readonly result: StudyRecentStateValue;
}
/** Hash must originate from a locally computed canonical body or an independently verified stored receipt. */
export interface StudyRecentStateSource { readonly batch: StudyIntervalBatch; readonly contentHash: string; }
export interface StudyIntervalSyncSubmission {
  readonly schemaVersion: 1; readonly batch: StudyIntervalBatch; readonly recentState: StudyRecentStateSnapshot | null;
}
export interface StudyRecentStateReceipt { readonly schemaVersion: 1; readonly snapshotId: string; readonly contentHash: string; readonly receivedAt: string; }
export type StudyRecentStateResult =
  | { readonly status: "not_provided" }
  | { readonly status: "not_processed"; readonly reason: "batch_not_accepted" }
  | { readonly status: "accepted" | "duplicate"; readonly receipt: StudyRecentStateReceipt }
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "scope_mismatch" | "policy_mismatch" | "source_conflict" | "claim_mismatch" | "identity_conflict" }
  | { readonly status: "deferred"; readonly reason: "sources_unavailable" | "policy_unavailable" | "dependency_failure" | "capacity_exceeded" };
/** Recent receipt confirms immutable storage, not mutable latest-cache application. */
export interface StudyIntervalSyncResult { readonly schemaVersion: 1; readonly batch: StudyIntervalResult; readonly recentState: StudyRecentStateResult; }
/** Confirmed broker acceptance, with no committed interval receipt yet. */
export interface StudyIntervalQueued {
  readonly schemaVersion: 1;
  readonly status: "queued";
  readonly batchId: string;
  readonly submissionHash: string;
}
export type StudyIntervalDeliveryResult = StudyIntervalSyncResult | StudyIntervalQueued;
export interface StudyIntervalReceiptPending {
  readonly schemaVersion: 1;
  readonly status: "pending" | "retry_submission";
}
export type StudyIntervalReceiptLookup = StudyIntervalSyncResult | StudyIntervalReceiptPending;
export const validateStudyIntervalReceiptPending = (input: unknown) => checked<StudyIntervalReceiptPending>(input, r => {
  v.exact(r, ["schemaVersion", "status"]);
  v.need(r.schemaVersion === 1 && v.member(r.status, "pending", "retry_submission"));
});
export interface StudyIntervalPrepareRequest extends StudySyncScope { readonly schemaVersion: 1; readonly model: ModelProvenance | null; }
export interface StudyIntervalPreparePolicy {
  readonly scope: StudySyncScope; readonly period: StudyPeriod; readonly aggregationVersion: string; readonly qualityPeriodMinutes: number;
  readonly recentAnalysisPolicy: StudyIntervalAnalysisPolicy; readonly modelRegistryVersion: string;
  readonly model: ModelProvenance | null; readonly modelCompatibility: "compatible" | "incompatible" | "unverified";
}
export interface StudyIntervalPreparedSource { readonly batch: StudyIntervalBatch; readonly receipt: StudyIntervalReceipt; }
export type StudyIntervalPrepareResult =
  | { readonly status: "ready"; readonly policy: StudyIntervalPreparePolicy; readonly policyHash: string; readonly sources: readonly StudyIntervalPreparedSource[] }
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" | "device_denied" | "policy_unavailable" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" | "capacity_exceeded" };

import {type ServiceValidation} from "./identity.js";
import {isModelProvenance,isObservationHash} from "./observation.js";
import {STUDY_INTERVAL_LIMITS,canonicalStudyInterval,validateStudyIntervalBatch,validateStudyIntervalResult,studyIntervalReceiptMatches} from "./study-interval.js";
import {mergeStudyIntervals} from "./study-interval-merge.js";
import * as v from "./study-sync-validation.js";
const bad=<T>():ServiceValidation<T>=>({ok:false,issues:[{code:"invalid_shape",path:"studySync"}]});
function checked<T>(input:unknown,validate:(r:Record<string,unknown>)=>void):ServiceValidation<T>{try{const value=v.object(v.snapshot(input));v.need(v.utf8(canonicalStudyInterval(value))<=STUDY_SYNC_LIMITS.maxBytes);validate(value);return {ok:true,value:value as unknown as T};}catch{return bad();}}
const same=(a:unknown,b:unknown)=>canonicalStudyInterval(a)===canonicalStudyInterval(b);
const success=(result:StudyIntervalResult)=>result.status==="accepted"||result.status==="duplicate";
const resultKeys=["sessionState","quality","limitations","summary","episodes","findings","absence","latestObservedAt","focusValue"];
function refs(input:unknown):void {
 v.need(Array.isArray(input)&&input.length>0&&input.length<=STUDY_SYNC_LIMITS.maxSourceRefs);const intervals=new Set(),batches=new Set();let prior="";
 for(const x of input){const r=v.exact(x,["intervalId","revision","batchId","contentHash"]);v.need(v.isServiceId(r.intervalId)&&v.isServiceId(r.batchId)&&v.integer(r.revision,1)&&isObservationHash(r.contentHash)&&prior<r.intervalId&&!intervals.has(r.intervalId)&&!batches.has(r.batchId));prior=r.intervalId;intervals.add(r.intervalId);batches.add(r.batchId);}
}
function recentValue(input:unknown,period:StudyPeriod,window:{start:string;end:string}):void {
 const r=v.exact(input,resultKeys);v.need(v.member(r.sessionState,"observed","not_started","end_unknown","unresolved")&&v.member(r.quality,"sufficient","limited","no_data")&&r.focusValue===null);
 const limitations=v.strings(r.limitations,128);v.summary(r.summary,period.serviceDate);const summary=v.object(r.summary),counts=v.object(summary.counts);
 v.need((r.quality==="no_data")===(v.n(counts,"observationsReceived")===0));if(r.quality==="sufficient")v.need(r.sessionState==="observed"&&limitations.every(x=>x==="attention_policy_unconfigured"));else v.need(limitations.length>0);
 if(r.latestObservedAt===null)v.need(v.n(counts,"capturesReceived")===0);else {const at=v.instant(r.latestObservedAt);v.need(v.n(counts,"capturesReceived")>0&&at>=window.start&&at<window.end);}
 const absence=v.exact(r.absence,["grace","charged","unknown"]);v.need(v.n(absence,"grace")+v.n(absence,"charged")+v.n(absence,"unknown")===v.n(counts,"absent"));
 v.need(Array.isArray(r.episodes)&&r.episodes.length<=STUDY_SYNC_LIMITS.maxEpisodes);const episodes=new Map<string,Record<string,unknown>>();let priorEpisode="";
 for(const raw of r.episodes){const e=v.exact(raw,["episodeKey","sessionId","captureStreamId","reason","firstObservedAt","lastObservedAt","observationCount","maxObservedGapMs","originPeriodKey","periodKeys","status"]);
  const key=v.safeText(e.episodeKey),first=v.instant(e.firstObservedAt),last=v.instant(e.lastObservedAt),count=v.n(e,"observationCount"),gap=v.n(e,"maxObservedGapMs",STUDY_SYNC_LIMITS.maxRecentWindowMs);
  v.need(!episodes.has(key)&&v.isServiceId(e.sessionId)&&v.isServiceId(e.captureStreamId)&&v.member(e.reason,"absence_observed","phone_interaction_observed","desk_resting_observed")&&v.member(e.status,"candidate","limited")&&count>0&&first>=window.start&&first<=last&&last<window.end&&gap<=v.ms(last)-v.ms(first));
  v.need(count===1?first===last&&gap===0:first<last&&gap>0&&gap*(count-1)>=v.ms(last)-v.ms(first));
  const sortKey=[first,e.reason,key].join("\u0000");v.need(priorEpisode===""||priorEpisode.localeCompare(sortKey)<=0);priorEpisode=sortKey;
  const periods=v.strings(e.periodKeys,STUDY_SYNC_LIMITS.maxPeriods,x=>typeof x==="string"&&x.startsWith(period.serviceDate+":period:")&&v.periodIndex(x)<=2879);v.need(periods.length>0&&periods.includes(v.str(e.originPeriodKey)));episodes.set(key,e);
 }
 v.need(Array.isArray(r.findings)&&r.findings.length<=STUDY_SYNC_LIMITS.maxFindings);let limited=0;const seen=new Set<string>();
 for(const raw of r.findings){const f=v.exact(raw,["reason","kind","episodeKeys","periodKeys"]);v.need(Array.isArray(f.episodeKeys)&&f.episodeKeys.length<=STUDY_SYNC_LIMITS.maxEpisodes&&new Set(f.episodeKeys).size===f.episodeKeys.length);const keys=f.episodeKeys as unknown[];
  const periods=v.strings(f.periodKeys,STUDY_SYNC_LIMITS.maxPeriods,x=>typeof x==="string"&&x.startsWith(period.serviceDate+":period:")&&v.periodIndex(x)<=2879);
  if(f.reason==="limited_observation"){v.need(f.kind===f.reason&&keys.length===0&&periods.length===0&&r.quality!=="sufficient");limited++;}
  else if(f.reason==="stable_study_observation")v.need(f.kind===f.reason&&keys.length===0&&periods.length>0&&r.quality==="sufficient");
  else {v.need(v.member(f.reason,"absence_observed","phone_interaction_observed","desk_resting_observed")&&v.member(f.kind,"repeated_across_periods","single_prolonged")&&keys.length>0&&periods.length>0);for(const key of keys){v.need(typeof key==="string");const e=episodes.get(key);v.need(e&&e.reason===f.reason&&e.status==="candidate");}v.need(f.kind==="single_prolonged"?keys.length===1:keys.length>=2);}
  const key=canonicalStudyInterval(f);v.need(!seen.has(key));seen.add(key);
 }
 v.need(limited===(r.quality==="sufficient"?0:1));
}
function recent(r:Record<string,unknown>):void {
 v.exact(r,["schemaVersion","snapshotId","scope","period","asOf","window","sourceRefs","policyHash","result"]);v.need(r.schemaVersion===1&&v.isServiceId(r.snapshotId)&&isObservationHash(r.policyHash));const scope=v.scope(r.scope),period=v.period(r.period),w=v.exact(r.window,["start","end"]);
 const start=v.instant(w.start),end=v.instant(w.end);v.need(scope.facilityId===period.facilityId&&start<end&&start>=period.start&&end<=period.end&&v.ms(period.end)-v.ms(period.start)<=172800000&&v.ms(end)-v.ms(start)<=STUDY_SYNC_LIMITS.maxRecentWindowMs&&r.asOf===end);
 const bucket=Math.floor((v.ms(end)-v.ms(period.start)-1)/900000);v.need(v.ms(start)>=v.ms(period.start)+Math.max(0,bucket-1)*900000);
 refs(r.sourceRefs);recentValue(r.result,period,{start,end});
}
export const validateStudyRecentStateSnapshot=(input:unknown)=>checked<StudyRecentStateSnapshot>(input,recent);
function submission(r:Record<string,unknown>):void {
 v.exact(r,["schemaVersion","batch","recentState"]);v.need(r.schemaVersion===1);const batch=validateStudyIntervalBatch(r.batch);v.need(batch.ok);
 if(r.recentState!==null){const s=validateStudyRecentStateSnapshot(r.recentState);v.need(s.ok);const scope=batch.value.scope;v.need(s.value.scope.facilityId===scope.facilityId&&s.value.scope.studentId===scope.studentId&&s.value.scope.deviceId===scope.deviceId&&same(s.value.period,batch.value.period));
  const ref=s.value.sourceRefs.find(x=>x.intervalId===batch.value.intervalId);v.need(ref&&ref.batchId===batch.value.batchId&&ref.revision===batch.value.revision);}
}
export const validateStudyIntervalSyncSubmission=(input:unknown)=>checked<StudyIntervalSyncSubmission>(input,submission);
function recentResult(input:unknown):void {
 const r=v.object(input);
 if(r.status==="not_provided"){v.exact(r,["status"]);return;}
 if(r.status==="accepted"||r.status==="duplicate"){v.exact(r,["status","receipt"]);const x=v.exact(r.receipt,["schemaVersion","snapshotId","contentHash","receivedAt"]);v.need(x.schemaVersion===1&&v.isServiceId(x.snapshotId)&&isObservationHash(x.contentHash)&&v.isServiceInstant(x.receivedAt));return;}
 v.exact(r,["status","reason"]);v.need(r.status==="not_processed"?r.reason==="batch_not_accepted":r.status==="rejected"?v.member(r.reason,"invalid_payload","scope_mismatch","policy_mismatch","source_conflict","claim_mismatch","identity_conflict"):r.status==="deferred"&&v.member(r.reason,"sources_unavailable","policy_unavailable","dependency_failure","capacity_exceeded"));
}
export const validateStudyRecentStateResult=(input:unknown)=>checked<StudyRecentStateResult>(input,recentResult);
export const validateStudyIntervalQueued = (input: unknown) => checked<StudyIntervalQueued>(input, r => {
  v.exact(r, ["schemaVersion", "status", "batchId", "submissionHash"]);
  v.need(r.schemaVersion === 1 && r.status === "queued" && v.isServiceId(r.batchId) && isObservationHash(r.submissionHash));
});
export const validateStudyIntervalSyncResult=(input:unknown)=>checked<StudyIntervalSyncResult>(input,r=>{
 v.exact(r,["schemaVersion","batch","recentState"]);v.need(r.schemaVersion===1);const b=validateStudyIntervalResult(r.batch);v.need(b.ok);recentResult(r.recentState);const recent=v.object(r.recentState);v.need(success(b.value)?recent.status!=="not_processed":v.member(recent.status,"not_processed","not_provided"));
});
function preparePolicy(input:unknown):void {const p=v.exact(input,["scope","period","aggregationVersion","qualityPeriodMinutes","recentAnalysisPolicy","modelRegistryVersion","model","modelCompatibility"]),scope=v.scope(p.scope),period=v.period(p.period);v.need(scope.facilityId===period.facilityId&&v.ms(period.end)-v.ms(period.start)<=172800000&&v.version(p.aggregationVersion)&&v.integer(p.qualityPeriodMinutes,1,1440)&&v.version(p.modelRegistryVersion)&&v.member(p.modelCompatibility,"compatible","incompatible","unverified")&&(p.model===null||isModelProvenance(p.model))&&(p.model!==null||p.modelCompatibility==="unverified"));v.analysisPolicy(p.recentAnalysisPolicy);v.need(p.modelCompatibility==="compatible"||v.object(p.recentAnalysisPolicy).qualityApproved===false);}
export const validateStudyIntervalPreparePolicy=(input:unknown)=>checked<StudyIntervalPreparePolicy>(input,preparePolicy);
export const validateStudyIntervalPrepareRequest=(input:unknown)=>checked<StudyIntervalPrepareRequest>(input,r=>{v.exact(r,["schemaVersion","facilityId","studentId","deviceId","model"]);v.need(r.schemaVersion===1&&v.isServiceId(r.facilityId)&&v.isServiceId(r.studentId)&&v.isServiceId(r.deviceId)&&(r.model===null||isModelProvenance(r.model)));});
export const validateStudyIntervalPrepareResult=(input:unknown)=>checked<StudyIntervalPrepareResult>(input,r=>{
 if(r.status!=="ready"){v.exact(r,["status","reason"]);v.need(r.status==="rejected"?v.member(r.reason,"invalid_payload","unauthorized","device_denied","policy_unavailable"):r.status==="retryable_error"&&v.member(r.reason,"dependency_failure","capacity_exceeded"));return;}
 v.exact(r,["status","policy","policyHash","sources"]);preparePolicy(r.policy);v.need(isObservationHash(r.policyHash)&&Array.isArray(r.sources)&&r.sources.length<=STUDY_SYNC_LIMITS.maxSourceRefs);const policy=r.policy as unknown as StudyIntervalPreparePolicy;let prior="";const ids=new Set();
 for(const raw of r.sources){const s=v.exact(raw,["batch","receipt"]),b=validateStudyIntervalBatch(s.batch),receipt=validateStudyIntervalResult({status:"accepted",receipt:s.receipt});v.need(b.ok&&receipt.ok&&success(receipt.value));const rec=(receipt.value as {status:"accepted";receipt:StudyIntervalReceipt}).receipt;v.need(studyIntervalReceiptMatches(b.value,receipt.value,rec.contentHash)&&b.value.scope.facilityId===policy.scope.facilityId&&b.value.scope.studentId===policy.scope.studentId&&same(b.value.period,policy.period)&&prior<b.value.intervalId&&!ids.has(b.value.batchId));prior=b.value.intervalId;ids.add(b.value.batchId);}
});
function recentSources(input:readonly StudyRecentStateSource[],limit:number=STUDY_SYNC_LIMITS.maxSourceRefs):StudyRecentStateSource[]{
 v.need(Array.isArray(input)&&input.length>0&&input.length<=limit&&Object.getPrototypeOf(input)===Array.prototype&&Reflect.ownKeys(input).length===input.length+1);
 const sources:StudyRecentStateSource[]=[];
 for(let i=0;i<input.length;i++){
  const descriptor=Object.getOwnPropertyDescriptor(input,String(i));v.need(descriptor&&descriptor.enumerable&&"value" in descriptor);
  // The local selector may inspect a whole day. Apply the JSON budget per compact part rather than copying a huge history tree.
  const s=v.exact(v.snapshot(descriptor.value),["batch","contentHash"]),batch=validateStudyIntervalBatch(s.batch);v.need(batch.ok&&isObservationHash(s.contentHash));sources.push({batch:batch.value,contentHash:s.contentHash});
 }
 sources.sort((a,b)=>a.batch.intervalId<b.batch.intervalId?-1:a.batch.intervalId>b.batch.intervalId?1:0);v.need(new Set(sources.map(s=>s.batch.intervalId)).size===sources.length);return sources;
}
/** All source hashes must be independently computed/receipt-verified before calling; hash syntax alone is not authority. */
export function buildStudyRecentStateSnapshot(options:{snapshotId:string;scope:StudySyncScope;policyHash:string},input:readonly StudyRecentStateSource[],policy:StudyIntervalAnalysisPolicy):StudyRecentStateSnapshot {
 const detachedOptions=v.exact(v.snapshot(options),["snapshotId","scope","policyHash"]);v.scope(detachedOptions.scope);v.need(v.isServiceId(detachedOptions.snapshotId)&&isObservationHash(detachedOptions.policyHash));
 const safeOptions=detachedOptions as unknown as typeof options;
 const sources=recentSources(input),safePolicy=v.snapshot(policy);v.analysisPolicy(safePolicy);const merged=mergeStudyIntervals(sources.map(s=>s.batch),safePolicy as StudyIntervalAnalysisPolicy);const result=Object.fromEntries(resultKeys.map(k=>[k,merged[k as keyof MergedStudyIntervals]]));
 const snapshot={schemaVersion:1,snapshotId:safeOptions.snapshotId,scope:safeOptions.scope,period:merged.period,asOf:merged.window.end,window:merged.window,sourceRefs:sources.map(({batch,contentHash})=>({intervalId:batch.intervalId,revision:batch.revision,batchId:batch.batchId,contentHash})),policyHash:safeOptions.policyHash,result};
 const checked=validateStudyRecentStateSnapshot(snapshot);v.need(checked.ok);v.need(sources.every(s=>s.batch.scope.facilityId===safeOptions.scope.facilityId&&s.batch.scope.studentId===safeOptions.scope.studentId));return checked.value;
}
export function studyRecentStateClaimMatches(snapshot:unknown,sources:readonly StudyRecentStateSource[],policy:StudyIntervalAnalysisPolicy,expectedPolicyHash:string):boolean {try{const s=validateStudyRecentStateSnapshot(snapshot);if(!s.ok||!isObservationHash(expectedPolicyHash)||s.value.policyHash!==expectedPolicyHash)return false;return same(s.value,buildStudyRecentStateSnapshot({snapshotId:s.value.snapshotId,scope:s.value.scope,policyHash:expectedPolicyHash},sources,policy));}catch{return false;}}
export function studyIntervalSyncRetryMatches(original:unknown,retry:unknown):boolean {const a=validateStudyIntervalSyncSubmission(original),b=validateStudyIntervalSyncSubmission(retry);return a.ok&&b.ok&&same(a.value,b.value);}
export function studyIntervalSyncResultMatches(input:StudyIntervalSyncSubmission,result:unknown,hashes:{batchContentHash:string;recentContentHash:string|null}):boolean {
 let h:typeof hashes;try{h=v.exact(v.snapshot(hashes),["batchContentHash","recentContentHash"]) as unknown as typeof hashes;}catch{return false;}
 const a=validateStudyIntervalSyncSubmission(input),b=validateStudyIntervalSyncResult(result);if(!a.ok||!b.ok||!isObservationHash(h.batchContentHash))return false;
 const r=b.value;if(success(r.batch)&&!studyIntervalReceiptMatches(a.value.batch,r.batch,h.batchContentHash))return false;
 if(a.value.recentState===null)return r.recentState.status==="not_provided"&&h.recentContentHash===null;
 if(!success(r.batch))return r.recentState.status==="not_processed";
 if(r.recentState.status==="accepted"||r.recentState.status==="duplicate")return isObservationHash(h.recentContentHash)&&r.recentState.receipt.snapshotId===a.value.recentState.snapshotId&&r.recentState.receipt.contentHash===h.recentContentHash;
 return r.recentState.status==="rejected"||r.recentState.status==="deferred";
}

/** Caller computes these canonical hashes using its platform SHA-256, separately from wire syntax checks. */
export function studyIntervalPrepareResultMatches(request:unknown,result:unknown,computed:{policyHash:string;sourceContentHashes:readonly StudyRecentSourceRef[]}):boolean {
 try {const req=validateStudyIntervalPrepareRequest(request),res=validateStudyIntervalPrepareResult(result),h=v.exact(v.snapshot(computed),["policyHash","sourceContentHashes"]);
  if(!req.ok||!res.ok||res.value.status!=="ready"||!isObservationHash(h.policyHash)||res.value.policyHash!==h.policyHash)return false;
  v.need(Array.isArray(h.sourceContentHashes)&&h.sourceContentHashes.length<=STUDY_SYNC_LIMITS.maxSourceRefs);
  if(h.sourceContentHashes.length>0)refs(h.sourceContentHashes);
  const p=res.value.policy,r=req.value;v.need(p.scope.facilityId===r.facilityId&&p.scope.studentId===r.studentId&&p.scope.deviceId===r.deviceId&&same(p.model,r.model));
  const actual=res.value.sources.map(({batch,receipt})=>({intervalId:batch.intervalId,revision:batch.revision,batchId:batch.batchId,contentHash:receipt.contentHash}));
  return same(actual,h.sourceContentHashes);
 }catch{return false;}
}
/** Select complete immutable parts from the final two base buckets; never synthesize a rolling cutoff. */
export function selectStudyRecentStateSources(input:readonly StudyRecentStateSource[],asOf:string):readonly StudyRecentStateSource[] {
 const sources=recentSources(input,STUDY_INTERVAL_LIMITS.maxMergeIntervals),period=sources[0]!.batch.period;v.need(v.isServiceInstant(asOf)&&asOf>period.start&&asOf<=period.end&&sources.every(s=>same(s.batch.period,period)));
 const bucket=Math.floor((v.ms(asOf)-v.ms(period.start)-1)/900000),start=v.ms(period.start)+Math.max(0,bucket-1)*900000;
 const selected=sources.filter(s=>v.ms(s.batch.window.start)>=start&&s.batch.window.end<=asOf);
 v.need(selected.length>0&&selected.length<=STUDY_SYNC_LIMITS.maxSourceRefs&&selected.some(s=>s.batch.window.end===asOf));return Object.freeze(selected.map(s=>Object.freeze(s)));
}
