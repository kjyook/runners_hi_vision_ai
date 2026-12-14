import {hasServiceKeys,isServiceId,isServiceInstant,isServiceRecord} from "./identity.js";
import {studyFactorKeys} from "./observation.js";
import {validateStudyPeriod,type ObservationRatio} from "./study-read-models.js";
import {STUDY_INTERVAL_LIMITS} from "./study-interval.js";
import {STUDY_SYNC_LIMITS} from "./study-sync.js";

export function need(ok: unknown): asserts ok { if (!ok) throw new Error("invalid_study_sync"); }
export const object = (v: unknown): Record<string, unknown> => { need(isServiceRecord(v)); return v; };
export function exact(v: unknown, keys: readonly string[]): Record<string, unknown> { const r=object(v); need(hasServiceKeys(r,keys)); return r; }
export const integer=(v: unknown,min=0,max=Number.MAX_SAFE_INTEGER): v is number => typeof v === "number" && Number.isSafeInteger(v) && v>=min && v<=max;
export function n(v: Record<string,unknown>,key:string,max:number=STUDY_INTERVAL_LIMITS.maxMergeSamples): number {need(integer(v[key],0,max));return v[key] as number;}
export function str(v:unknown): string {need(typeof v === "string");return v;}
export const version=(v:unknown):v is string=>typeof v === "string"&&/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(v);
export const member=(v:unknown,...choices:readonly string[])=>typeof v === "string"&&choices.includes(v);
export const ms=(v:string)=>Date.parse(v);
export function utf8(v:string):number {let count=0;for(const c of v){const p=c.codePointAt(0)!;count+=p<128?1:p<2048?2:p<65536?3:4;}return count;}
/** Detached JSON snapshot before any schema access; accessors, hidden fields, sparse arrays and cycles are rejected. */
export interface ScopedSnapshotLimits {
 readonly maxBytes: number;
 /** Trusted schema paths only; all other arrays retain the generic 2048 limit. */
 readonly arrayLimit: (path: readonly (string | number)[]) => number;
}
export function snapshot(v:unknown,depth=0,budget={nodes:0}):unknown {
 return snapshotValue(v,depth,budget,[],undefined,{bytes:0});
}
export function scopedSnapshot(v:unknown,limits:ScopedSnapshotLimits):unknown {
 need(integer(limits.maxBytes,1));return snapshotValue(v,0,{nodes:0},[],limits,{bytes:0});
}
function snapshotValue(v:unknown,depth:number,budget:{nodes:number},path:readonly (string|number)[],limits:ScopedSnapshotLimits|undefined,size:{bytes:number}):unknown {
 const charge=(bytes:number)=>{if(limits)need((size.bytes+=bytes)<=limits.maxBytes);};
 need(++budget.nodes<=500000&&depth<=24);
 if(v===null||typeof v==="boolean"){charge(v===null||v===true?4:5);return v;}
 if(typeof v==="number"){need(Number.isFinite(v));if(limits)charge(JSON.stringify(v).length);return v;}
 if(typeof v==="string") {need(v.length<=2048);for(let i=0;i<v.length;i++){const c=v.charCodeAt(i);if(c>=0xd800&&c<=0xdbff){const low=v.charCodeAt(++i);need(low>=0xdc00&&low<=0xdfff);}else need(c<0xdc00||c>0xdfff);}if(limits)charge(utf8(JSON.stringify(v)));return v;}
 need(typeof v==="object"&&v!==null);const proto=Object.getPrototypeOf(v);
 if(Array.isArray(v)){const max=limits?.arrayLimit(path)??2048;need(integer(max,0)&&proto===Array.prototype&&v.length<=max&&Reflect.ownKeys(v).length===v.length+1);charge(2+Math.max(0,v.length-1));const out=[];
  for(let i=0;i<v.length;i++){const d=Object.getOwnPropertyDescriptor(v,String(i));need(d&&d.enumerable&&"value" in d);out.push(snapshotValue(d.value,depth+1,budget,limits?[...path,i]:path,limits,size));}return Object.freeze(out);}
 need(proto===Object.prototype||proto===null);const keys=Reflect.ownKeys(v);need(keys.length<=128);const out:Record<string,unknown>=Object.create(null) as Record<string,unknown>;
 charge(2+Math.max(0,keys.length-1));for(const key of keys){const d=Object.getOwnPropertyDescriptor(v,key);need(typeof key==="string"&&d&&d.enumerable&&"value" in d);if(limits)charge(utf8(JSON.stringify(key))+1);out[key]=snapshotValue(d.value,depth+1,budget,limits?[...path,key]:path,limits,size);}return Object.freeze({...out});
}
export function strings(v:unknown,max:number,check:(v:unknown)=>boolean=version):string[]{need(Array.isArray(v)&&v.length<=max&&v.every(check));const values=v as string[];need(new Set(values).size===values.length&&values.every((x,i)=>i===0||values[i-1]!<x));return values;}
export function scope(v:unknown){const r=exact(v,["facilityId","studentId","deviceId"]);need(Object.values(r).every(isServiceId));return r;}
export function period(v:unknown){const r=validateStudyPeriod(v);need(r.ok);return r.value;}
export function ratio(v:unknown,max:number=STUDY_INTERVAL_LIMITS.maxMergeSamples):ObservationRatio {const r=exact(v,["numerator","denominator","value"]),a=n(r,"numerator",max),b=n(r,"denominator",max);need(a<=b&&r.value===(b===0?null:a/b));return r as unknown as ObservationRatio;}
export function analysisPolicy(v:unknown):void {
 const p=exact(v,["quality","qualityApproved","attention","absence"]);need(typeof p.qualityApproved==="boolean");
 const q=exact(p.quality,["minPresenceObservations","minReceivedCoverage","minPresenceCoverage","minDistinctPeriods"]);
 n(q,"minPresenceObservations");n(q,"minDistinctPeriods");for(const k of ["minReceivedCoverage","minPresenceCoverage"])need(typeof q[k]==="number"&&q[k]>=0&&q[k]<=1);
 if(p.absence!==null){const a=exact(p.absence,["graceMs","minReturnObservations","minReturnSpanMs"]);need(a.graceMs===900000&&integer(a.minReturnObservations,1)&&integer(a.minReturnSpanMs));}
 if(p.attention!==null){const a=exact(p.attention,["version","rules","stableMinJointObservations","stableMinJointRatio","stableMinPresenceRatio"]);need(version(a.version));n(a,"stableMinJointObservations");
  for(const k of ["stableMinJointRatio","stableMinPresenceRatio"])need(typeof a[k]==="number"&&a[k]>=0&&a[k]<=1);
  const rules=exact(a.rules,["absence_observed","phone_interaction_observed","desk_resting_observed"]);
  for(const value of Object.values(rules)){const r=exact(value,["minObservations","minSpanMs","prolongedSpanMs","minEpisodesForRepeat","minPeriodsForRepeat"]);for(const k of ["minObservations","minEpisodesForRepeat","minPeriodsForRepeat"])need(integer(r[k],1));need(integer(r.minSpanMs)&&integer(r.prolongedSpanMs));}
 }
}
function metricMap(v:unknown){const r=exact(v,studyFactorKeys);for(const k of studyFactorKeys)ratio(r[k]);return r;}
export function summary(v:unknown,serviceDate:string,maxPeriods:number=STUDY_SYNC_LIMITS.maxPeriods):void {
 const r=exact(v,["counts","metrics","captureCoverage","presenceCoverage","absenceRatio","jointStudyObservation","headWithReading","headWithResting","factorUnknownCounts","exclusionCounts","periodMetrics"]);
 const c=exact(r.counts,["capturesReceived","observationsReceived","targetCaptures","presenceKnown","seated","absent","unknownPresence","failed","skipped","pending","missingExpected","excluded","inconsistent"]);for(const k of Object.keys(c))n(c,k);
 need(n(c,"observationsReceived")<=n(c,"capturesReceived")&&n(c,"targetCaptures")<=n(c,"capturesReceived")&&n(c,"presenceKnown")<=Math.min(n(c,"targetCaptures"),n(c,"observationsReceived"))&&n(c,"seated")+n(c,"absent")===n(c,"presenceKnown")&&n(c,"capturesReceived")+n(c,"missingExpected")<=200000);
 need(["failed","skipped","pending","excluded","inconsistent","presenceKnown","unknownPresence"].reduce((a,k)=>a+n(c,k),0)<=n(c,"capturesReceived"));
 const metrics=metricMap(r.metrics),unknown=exact(r.factorUnknownCounts,studyFactorKeys);for(const k of studyFactorKeys)n(unknown,k);
 need(n(unknown,"person_visible")===n(c,"unknownPresence"));
 const presence=ratio(metrics.person_visible);need(presence.numerator===n(c,"seated")&&presence.denominator===n(c,"presenceKnown"));
 for(const k of studyFactorKeys.slice(1)){const m=ratio(metrics[k]);need(m.denominator+n(unknown,k)===n(c,"seated"));}
 const absence=ratio(r.absenceRatio);need(absence.numerator===n(c,"absent")&&absence.denominator===n(c,"presenceKnown"));
 for(const k of ["jointStudyObservation","headWithReading","headWithResting"])need(ratio(r[k]).denominator<=n(c,"seated"));
 if(r.captureCoverage===null)need(r.presenceCoverage===null);else {const a=ratio(r.captureCoverage,262144),b=ratio(r.presenceCoverage,262144);need(a.denominator===b.denominator&&b.numerator<=a.numerator);}
 const exclusions=object(r.exclusionCounts);need(Object.keys(exclusions).length<=STUDY_SYNC_LIMITS.maxExclusionKeys);for(const k of Object.keys(exclusions)){need(version(k));n(exclusions,k,400000);}
 need(Array.isArray(r.periodMetrics)&&r.periodMetrics.length<=maxPeriods);
 const sums=Object.fromEntries(studyFactorKeys.map(k=>[k,[0,0]])) as Record<string,[number,number]>;let known=0,positive=0,prior=-1;
 for(const entry of r.periodMetrics){const p=exact(entry,["periodKey","metrics","presenceKnown","positiveStudyObservations"]),key=str(p.periodKey),prefix=serviceDate+":period:";
  const ordinal=periodIndex(key);need(key.startsWith(prefix)&&ordinal>prior&&ordinal<=2879);prior=ordinal;
  const mm=metricMap(p.metrics);need(n(p,"presenceKnown")===ratio(mm.person_visible).denominator&&n(p,"positiveStudyObservations")<=n(p,"presenceKnown"));known+=n(p,"presenceKnown");positive+=n(p,"positiveStudyObservations");
  for(const k of studyFactorKeys){const m=ratio(mm[k]);sums[k]![0]+=m.numerator;sums[k]![1]+=m.denominator;}
 }
 need(known===n(c,"presenceKnown")&&positive===ratio(r.jointStudyObservation).numerator);for(const k of studyFactorKeys){const m=ratio(metrics[k]);need(m.numerator===sums[k]![0]&&m.denominator===sums[k]![1]);}
}
export function periodIndex(key:string):number {const match=/^\d{4}-\d{2}-\d{2}:period:(0|[1-9]\d*)$/.exec(key);need(match);const n=Number(match[1]);need(Number.isSafeInteger(n));return n;}
export function safeText(v:unknown,max=1024):string{const s=str(v);need(s.length>0&&s.length<=max&&[...s].every(c=>c.charCodeAt(0)>=32&&c.charCodeAt(0)!==127));return s;}
export function instant(v:unknown):string{need(isServiceInstant(v));return v;}
export {isServiceId,isServiceInstant};
