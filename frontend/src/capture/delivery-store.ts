import {
  isServiceId, isServiceInstant, validateCaptureSubmission, validateObservationEnvelope,
  validateCaptureIntakeResult, validateObservationIntakeResult, validateCapturePlanEventSubmission, validateCapturePlanEventResult,
  type CaptureSubmission, type ObservationEnvelope, type CapturePlanEventSubmission,
} from "@runners-high/contracts";
import { captureJsonSnapshot, captureReceiptMatches, analysisReceiptMatches, planReceiptMatches } from "./transport.ts";
import type { DeliveryBody, DeliveryEntry, DeliveryKind, DeliveryOwner, DeliveryReason, DeliveryStore, DeliveryStorePolicy } from "./delivery-types.ts";

export type DeliveryStoreErrorCode = "invalid_input" | "content_conflict" | "capacity_exceeded" | "store_unavailable"
  | "store_blocked" | "store_closed" | "store_corrupt" | "schema_mismatch" | "invalid_receipt" | "clock_invalid";
export class DeliveryStoreError extends Error {
  constructor(readonly code: DeliveryStoreErrorCode) { super(code);this.name="DeliveryStoreError"; }
}
const fail=(code:DeliveryStoreErrorCode)=>new DeliveryStoreError(code);
const VERSION=1, TABLE="entries", MAX=Number.MAX_SAFE_INTEGER;
const fields=["key","kind","owner","body","revision","createdAt","updatedAt","expiresAt","payloadBytes","attempts","nextAttemptAt","state","leaseToken","leaseUntil","lastError","acknowledgedAt","receipt"];
const reasons:readonly DeliveryReason[]=["network_error","timeout","dependency_failure","invalid_response","aborted","unauthorized","device_denied","csrf_rejected",
  "invalid_payload","identity_conflict","content_conflict","sequence_conflict","idempotency_conflict","device_unverified","device_scope_mismatch","forbidden","invalid_input","session_expired",
  "temporarily_unavailable","attempts_exhausted","delivery_expired","untrusted_context","invalid_request","stale_context","unauthenticated","session_not_started",
  "session_revoked","account_disabled","facility_unavailable","student_inactive"];
function exact(value:unknown,keys:readonly string[]):value is Record<string,unknown> {
  if(typeof value!=="object"||value===null||Array.isArray(value))return false;
  const proto=Object.getPrototypeOf(value);
  return (proto===Object.prototype||proto===null)&&Reflect.ownKeys(value).length===keys.length&&keys.every(key=>{
    const d=Object.getOwnPropertyDescriptor(value,key);return d?.enumerable===true&&"value" in d;
  });
}
const integer=(value:unknown,min=0):value is number=>typeof value==="number"&&Number.isSafeInteger(value)&&value>=min&&value<=MAX;
function epoch(value:unknown):value is number {
  if(!integer(value,-MAX))return false;
  try{return isServiceInstant(new Date(value).toISOString());}catch{return false;}
}
function canonicalOwner(input:unknown):DeliveryOwner {
  if(!exact(input,["accountId","facilityId","studentId","deviceId"])||!Object.values(input).every(isServiceId))throw fail("invalid_input");
  return captureJsonSnapshot(input) as DeliveryOwner;
}
function sameOwner(a:DeliveryOwner,b:DeliveryOwner):boolean {
  return a.accountId===b.accountId&&a.facilityId===b.facilityId&&a.studentId===b.studentId&&a.deviceId===b.deviceId;
}
function stable(value:unknown):string {
  if(Array.isArray(value))return `[${value.map(stable).join(",")}]`;
  if(value!==null&&typeof value==="object")return `{${Object.keys(value).sort().map(key=>`${JSON.stringify(key)}:${stable((value as Record<string,unknown>)[key])}`).join(",")}}`;
  return JSON.stringify(value);
}
function bodyFor(kind:DeliveryKind,owner:DeliveryOwner,input:unknown):DeliveryBody {
  const snap=captureJsonSnapshot(input);
  if(kind==="capture") {
    const result=validateCaptureSubmission(snap);if(!result.ok)throw fail("invalid_input");
    if(!["facilityId","studentId","deviceId"].every(key=>result.value[key as keyof CaptureSubmission]===owner[key as keyof DeliveryOwner]))throw fail("invalid_input");
    return captureJsonSnapshot(result.value) as CaptureSubmission;
  }
  if(kind==="plan") {
    const result=validateCapturePlanEventSubmission(snap);if(!result.ok)throw fail("invalid_input");
    if(!(["facilityId","studentId","deviceId"] as const).every(key=>result.value[key]===owner[key]))throw fail("invalid_input");
    return result.value;
  }
  if(kind!=="analysis")throw fail("invalid_input");
  const result=validateObservationEnvelope(snap);if(!result.ok)throw fail("invalid_input");
  if(!["facilityId","studentId","deviceId"].every(key=>result.value.scope[key as keyof typeof result.value.scope]===owner[key as keyof DeliveryOwner]))throw fail("invalid_input");
  return captureJsonSnapshot(result.value) as ObservationEnvelope;
}
export function keyFor(kind:DeliveryKind,owner:DeliveryOwner,body:DeliveryBody):string {
  if(kind==="plan") {
    const event=body as CapturePlanEventSubmission;
    return JSON.stringify([owner.accountId,owner.facilityId,owner.studentId,owner.deviceId,kind,event.planId,event.kind]);
  }
  const id=kind==="capture"?(body as CaptureSubmission).captureId:(body as ObservationEnvelope).submission.observationId;
  return JSON.stringify([owner.accountId,owner.facilityId,owner.studentId,owner.deviceId,kind,id]);
}
function firstCaptureDue(capture:CaptureSubmission,createdAt:number,expiresAt:number):number {
  return causalFirstDue(capture.sessionId===null?null:capture.clockUncertaintyMs,createdAt,expiresAt);
}
function firstDeliveryDue(kind:DeliveryKind,body:DeliveryBody,createdAt:number,expiresAt:number):number {
  if(kind==="capture")return firstCaptureDue(body as CaptureSubmission,createdAt,expiresAt);
  if(kind!=="plan")return createdAt;
  const plan=body as CapturePlanEventSubmission;
  return causalFirstDue(plan.policyReceiptId===null?null:plan.reading?.clockUncertaintyMs??null,createdAt,expiresAt);
}
function causalFirstDue(uncertaintyMs:number|null,createdAt:number,expiresAt:number):number {
  if(uncertaintyMs===null)return createdAt;
  // A sample's server-time estimate can already be ahead by one uncertainty interval.
  // Wait from local enqueue time for both intervals and allow for millisecond rounding.
  const delay=Math.ceil(2*uncertaintyMs)+2;
  // If the wait cannot fit, keep the original delivery opportunity and let intake assess it.
  return delay<expiresAt-createdAt?createdAt+delay:createdAt;
}
function bytes(body:unknown):number{return new TextEncoder().encode(stable(body)).byteLength;}
function receiptFor(kind:DeliveryKind,body:DeliveryBody,input:unknown):DeliveryEntry["receipt"] {
  try {
    const snap=captureJsonSnapshot(input);
    if(kind==="capture") {
      const result=validateCaptureIntakeResult(snap);
      if(!result.ok||!captureReceiptMatches(body as CaptureSubmission,result.value))throw fail("invalid_receipt");
      return captureJsonSnapshot(result.value) as DeliveryEntry["receipt"];
    }
    if(kind==="plan") {
      const result=validateCapturePlanEventResult(snap);
      if(!result.ok||!planReceiptMatches(body as CapturePlanEventSubmission,result.value))throw fail("invalid_receipt");
      return result.value;
    }
    const result=validateObservationIntakeResult(snap);
    if(!result.ok||!analysisReceiptMatches(body as ObservationEnvelope,result.value))throw fail("invalid_receipt");
    return captureJsonSnapshot(result.value) as DeliveryEntry["receipt"];
  }catch{throw fail("invalid_receipt");}
}
function row(input:unknown):DeliveryEntry {
  try {
    const v=captureJsonSnapshot(input);
    if(!exact(v,fields)||!(v.kind==="capture"||v.kind==="analysis"||v.kind==="plan"))throw fail("store_corrupt");
    const owner=canonicalOwner(v.owner),body=bodyFor(v.kind,owner,v.body);
    if(v.key!==keyFor(v.kind,owner,body)||!integer(v.revision,1)||!integer(v.attempts)||v.attempts>=v.revision
      ||!epoch(v.createdAt)||!epoch(v.updatedAt)||!epoch(v.expiresAt)||!epoch(v.nextAttemptAt)
      ||v.updatedAt<v.createdAt||v.expiresAt<=v.createdAt||v.nextAttemptAt<v.createdAt||v.nextAttemptAt>v.expiresAt
      ||!integer(v.payloadBytes,1)||v.payloadBytes!==bytes(body)
      ||!(v.lastError===null||typeof v.lastError==="string"&&reasons.includes(v.lastError as DeliveryReason)))throw fail("store_corrupt");
    if(v.state==="sending") {
      if(!isServiceId(v.leaseToken)||!epoch(v.leaseUntil)||v.attempts<1||v.leaseUntil<=v.updatedAt||v.leaseUntil>v.expiresAt
        ||v.receipt!==null||v.acknowledgedAt!==null)throw fail("store_corrupt");
    }else {
      if(v.leaseToken!==null||v.leaseUntil!==null)throw fail("store_corrupt");
      if(v.state==="acknowledged") {
        if(v.attempts<1||v.lastError!==null||!epoch(v.acknowledgedAt)||v.acknowledgedAt!==v.updatedAt)throw fail("store_corrupt");
        receiptFor(v.kind,body,v.receipt);
      }else {
        if(v.receipt!==null||v.acknowledgedAt!==null)throw fail("store_corrupt");
        if(v.state==="queued") {if(v.updatedAt>=v.expiresAt||v.attempts===0&&v.lastError!==null)throw fail("store_corrupt");}
        else if(v.state==="expired") {if(v.lastError!=="delivery_expired"||v.updatedAt<v.expiresAt)throw fail("store_corrupt");}
        else if(v.state==="failed") {if(v.attempts<1||v.lastError===null)throw fail("store_corrupt");}
        else throw fail("store_corrupt");
      }
    }
    return captureJsonSnapshot(v) as unknown as DeliveryEntry;
  }catch{throw fail("store_corrupt");}
}
function policyFor(input:unknown):DeliveryStorePolicy {
  const keys=["maxRecords","maxPayloadBytes","maxAttempts","retryDelayMs","entryTtlMs","ackRetentionMs","leaseMs"];
  if(!exact(input,keys)||!keys.every(key=>integer(input[key],key==="ackRetentionMs"?0:1)))throw fail("invalid_input");
  return captureJsonSnapshot(input) as unknown as DeliveryStorePolicy;
}
function errorCode(error:unknown):DeliveryStoreErrorCode {
  if(error instanceof DeliveryStoreError)return error.code;
  if(typeof error==="object"&&error!==null&&"name" in error) {
    if(error.name==="VersionError")return "schema_mismatch";
    if(error.name==="QuotaExceededError")return "capacity_exceeded";
  }
  return "store_unavailable";
}
function schema(db:IDBDatabase):void {
  if(db.version!==VERSION||db.objectStoreNames.length!==1||!db.objectStoreNames.contains(TABLE))throw fail("schema_mismatch");
  const table=db.transaction([TABLE],"readonly").objectStore(TABLE);
  if(table.keyPath!=="key"||table.autoIncrement||table.indexNames.length!==0)throw fail("schema_mismatch");
}
export interface OpenDeliveryStoreOptions {readonly name:string;readonly policy:DeliveryStorePolicy;readonly clock:{now():number};readonly factory?:IDBFactory}

/** Separate metadata persistence. No photograph bytes, filesystem handles or volatile storage fallback. */
export async function openDeliveryStore(options:OpenDeliveryStoreOptions):Promise<DeliveryStore> {
  let factory:IDBFactory,policy:DeliveryStorePolicy,clockNow:()=>number;
  try {
    if(!options||typeof options!=="object"||!isServiceId(options.name)||!Object.hasOwn(options,"clock")
      ||Reflect.ownKeys(options).some(key=>!["name","policy","clock","factory"].includes(String(key)))
      ||!exact(options.clock,["now"])||typeof options.clock.now!=="function")throw fail("invalid_input");
    policy=policyFor(options.policy);clockNow=options.clock.now.bind(options.clock);factory=options.factory??globalThis.indexedDB;
    if(!factory||typeof factory.open!=="function")throw fail("store_unavailable");
  }catch(error){throw fail(errorCode(error));}
  const now=()=>{let n:number;try{n=clockNow();}catch{throw fail("clock_invalid");}if(!epoch(n))throw fail("clock_invalid");return n;};
  return new Promise((resolve,reject)=>{
    let settled=false;let request:IDBOpenDBRequest;
    const rejectOnce=(code:DeliveryStoreErrorCode)=>{if(!settled){settled=true;reject(fail(code));}};
    try{request=factory.open(options.name,VERSION);}catch(error){rejectOnce(errorCode(error));return;}
    request.onblocked=()=>rejectOnce("store_blocked");request.onerror=()=>rejectOnce(errorCode(request.error));
    request.onupgradeneeded=event=>{
      try {
        if(settled||event.oldVersion!==0||request.result.objectStoreNames.length!==0)throw fail("schema_mismatch");
        request.result.createObjectStore(TABLE,{keyPath:"key"});
      }catch(error){try{request.transaction?.abort();}catch{/* Already aborted; still close the late connection. */}request.result.close();rejectOnce(errorCode(error));}
    };
    request.onsuccess=()=>{
      const db=request.result;if(settled){db.close();return;}
      try{schema(db);}catch(error){db.close();rejectOnce(errorCode(error));return;}
      settled=true;resolve(createStore(db,policy,now));
    };
  });
}
function createStore(db:IDBDatabase,policy:DeliveryStorePolicy,now:()=>number):DeliveryStore {
  let closed=false;const pending=new Set<IDBTransaction>();
  const close=()=>{if(closed)return;closed=true;for(const tx of pending){try{tx.abort();}catch{/* Completed transactions cannot be aborted. */}}db.close();};
  db.onversionchange=close;db.onclose=close;
  function transaction<T>(mode:IDBTransactionMode,action:(entries:DeliveryEntry[],table:IDBObjectStore,at:number)=>T):Promise<T> {
    return new Promise((resolve,reject)=>{
      if(closed){reject(fail("store_closed"));return;}
      let tx:IDBTransaction;
      try{tx=mode==="readwrite"?db.transaction([TABLE],mode,{durability:"strict"}):db.transaction([TABLE],mode);}catch(error){reject(fail(errorCode(error)));return;}
      pending.add(tx);let result:T,received=false,problem:DeliveryStoreErrorCode|null=null;
      const abort=(error:unknown)=>{problem=errorCode(error);try{tx.abort();}catch{pending.delete(tx);reject(fail(closed?"store_closed":problem));}};
      tx.onabort=()=>{pending.delete(tx);reject(fail(closed?"store_closed":problem??errorCode(tx.error)));};
      tx.oncomplete=()=>{pending.delete(tx);if(closed||problem||!received)reject(fail(closed?"store_closed":problem??"store_corrupt"));else resolve(result);};
      try {
        const table=tx.objectStore(TABLE),request=table.getAll();
        request.onsuccess=()=>{try{
          if(!Array.isArray(request.result))throw fail("store_corrupt");
          const entries=(request.result as unknown[]).map(row),keys=new Set(entries.map(v=>v.key));
          if(keys.size!==entries.length)throw fail("store_corrupt");
          const at=now();if(entries.some(v=>at<v.updatedAt))throw fail("clock_invalid");
          result=action(entries,table,at);received=true;
        }catch(error){abort(error);}};
      }catch(error){abort(error);}
    });
  }
  const checkedOwner=(input:DeliveryOwner)=>{try{return canonicalOwner(input);}catch{throw fail("invalid_input");}};
  const bump=(entry:DeliveryEntry,changes:Partial<DeliveryEntry>):DeliveryEntry=>{
    if(entry.revision>=MAX)throw fail("capacity_exceeded");return row({...entry,...changes,revision:entry.revision+1});
  };
  const canPrune=(entry:DeliveryEntry,owner:DeliveryOwner,at:number):boolean=>
    sameOwner(entry.owner,owner)&&entry.state==="acknowledged"&&entry.acknowledgedAt!==null
      &&at-entry.acknowledgedAt>=policy.ackRetentionMs;
  return {
    close,
    async enqueue(kind,ownerInput,input) {
      let owner:DeliveryOwner,body:DeliveryBody;
      try{owner=checkedOwner(ownerInput);body=bodyFor(kind,owner,input);}catch{throw fail("invalid_input");}
      const key=keyFor(kind,owner,body),payloadBytes=bytes(body);
      return transaction("readwrite",(entries,table,at)=>{
        const prior=entries.find(v=>v.key===key);
        if(prior){if(stable(prior.body)!==stable(body)||prior.kind!==kind||!sameOwner(prior.owner,owner))throw fail("content_conflict");return {status:"duplicate" as const,entry:prior};}
        let total=BigInt(payloadBytes),retained=0;
        for(const entry of entries) {
          // Reclaim eligible ACKs in the same transaction as the capacity check and new write.
          if(canPrune(entry,owner,at)){table.delete(entry.key);continue;}
          total+=BigInt(entry.payloadBytes);retained++;
        }
        if(retained>=policy.maxRecords||total>BigInt(policy.maxPayloadBytes))throw fail("capacity_exceeded");
        const expiresAt=at+policy.entryTtlMs;if(!epoch(expiresAt)||expiresAt<=at)throw fail("clock_invalid");
        const nextAttemptAt=firstDeliveryDue(kind,body,at,expiresAt);
        const entry=row({key,kind,owner,body,revision:1,createdAt:at,updatedAt:at,expiresAt,payloadBytes,attempts:0,nextAttemptAt,
          state:"queued",leaseToken:null,leaseUntil:null,lastError:null,acknowledgedAt:null,receipt:null});
        table.add(entry);return {status:"enqueued" as const,entry};
      });
    },
    async claim(ownerInput,token) {
      const owner=checkedOwner(ownerInput);if(!isServiceId(token))throw fail("invalid_input");
      return transaction("readwrite",(entries,table,at)=>{
        const owned=entries.filter(v=>sameOwner(v.owner,owner)).sort((a,b)=>a.createdAt-b.createdAt||(a.key<b.key?-1:a.key>b.key?1:0));
        const capturesAheadOfAnalysis=new Set<string>();
        for(const entry of owned) {
          if(entry.kind!=="capture"||at>=entry.expiresAt)continue;
          const capture=entry.body as CaptureSubmission;
          if((entry.state==="sending"||entry.state==="queued"&&entry.attempts===0)
            &&firstCaptureDue(capture,entry.createdAt,entry.expiresAt)>entry.createdAt)
            capturesAheadOfAnalysis.add(capture.captureId);
        }
        for(const entry of owned) {
          if(entry.state!=="queued"&&entry.state!=="sending")continue;
          if(entry.state==="sending"&&entry.leaseUntil!>at)continue;
          if(at>=entry.expiresAt){table.put(bump(entry,{state:"expired",updatedAt:at,leaseToken:null,leaseUntil:null,lastError:"delivery_expired"}));continue;}
          if(entry.attempts>=policy.maxAttempts){table.put(bump(entry,{state:"failed",updatedAt:at,leaseToken:null,leaseUntil:null,lastError:"attempts_exhausted"}));continue;}
          // Adopt the first-send due time for untouched entries written before this rule.
          if(entry.attempts===0&&entry.nextAttemptAt===entry.createdAt) {
            const due=firstDeliveryDue(entry.kind,entry.body,entry.createdAt,entry.expiresAt);
            if(due>at){table.put(bump(entry,{nextAttemptAt:due,updatedAt:at}));continue;}
          }
          if(entry.nextAttemptAt>at)continue;
          if(entry.kind==="analysis"&&entry.attempts===0
            &&capturesAheadOfAnalysis.has((entry.body as ObservationEnvelope).submission.captureId))continue;
          const leaseUntil=at+Math.min(policy.leaseMs,entry.expiresAt-at);
          const claimed=bump(entry,{state:"sending",updatedAt:at,attempts:entry.attempts+1,leaseToken:token,leaseUntil});
          table.put(claimed);return claimed;
        }
        return null;
      });
    },
    async settle(key,revision,token,completion) {
      if(typeof key!=="string"||key.length<1||key.length>2048||!integer(revision,1)||!isServiceId(token))throw fail("invalid_input");
      return transaction("readwrite",(entries,table,at)=>{
        const entry=entries.find(v=>v.key===key);
        if(!entry||entry.state!=="sending"||entry.revision!==revision||entry.leaseToken!==token)return false;
        let changes:Partial<DeliveryEntry>;
        if(exact(completion,["kind","receipt"])&&completion.kind==="acknowledged") {
          const receipt=receiptFor(entry.kind,entry.body,completion.receipt);
          changes={state:"acknowledged",receipt,acknowledgedAt:at,lastError:null};
        }else if(exact(completion,["kind","reason"])&&(completion.kind==="retry"||completion.kind==="failed")
          &&typeof completion.reason==="string"&&reasons.includes(completion.reason as DeliveryReason)) {
          if(completion.kind==="retry")changes=at>=entry.expiresAt?{state:"expired",lastError:"delivery_expired"}:
            {state:"queued",lastError:completion.reason,nextAttemptAt:at+Math.min(policy.retryDelayMs,entry.expiresAt-at)};
          else changes={state:"failed",lastError:completion.reason};
        }else throw fail("invalid_input");
        table.put(bump(entry,{...changes,updatedAt:at,leaseToken:null,leaseUntil:null}));return true;
      });
    },
    async list(ownerInput) {const owner=checkedOwner(ownerInput);return transaction("readonly",entries=>Object.freeze(entries.filter(v=>sameOwner(v.owner,owner))));},
    async pruneAcknowledged(ownerInput) {
      const owner=checkedOwner(ownerInput);return transaction("readwrite",(entries,table,at)=>{
        let count=0;for(const entry of entries)if(canPrune(entry,owner,at)){table.delete(entry.key);count++;}return count;
      });
    },
  };
}
