import { TEACHER_OBSERVATIONS_PATH, TEACHER_OBSERVATIONS_LIMITS, validateTeacherObservationResult } from "@runners-high/contracts";
import type { TeacherObservationResult } from "@runners-high/contracts";
export interface ObservationTarget { facilityId:string; serviceDate:string; }
export interface ObservationPageTarget extends ObservationTarget { after?:string; directoryVersion?:string; limit?:number; }
export interface ObservationStudentTarget extends ObservationTarget { studentId:string; }
export interface TeacherObservationSource {
  readPage(target:ObservationPageTarget,signal:AbortSignal):Promise<TeacherObservationResult>;
  readStudent(target:ObservationStudentTarget,signal:AbortSignal):Promise<TeacherObservationResult>;
}
const path=(target:ObservationTarget)=>TEACHER_OBSERVATIONS_PATH+"/"+encodeURIComponent(target.facilityId)+"/"+encodeURIComponent(target.serviceDate);
const failure=():TeacherObservationResult=>({status:"retryable_error",reason:"dependency_failure"});
export function createTeacherObservationSource(fetcher:typeof fetch=globalThis.fetch.bind(globalThis)):TeacherObservationSource {
  async function read(url:string,signal:AbortSignal):Promise<TeacherObservationResult> {
    const response=await fetcher(url,{credentials:"same-origin",mode:"same-origin",cache:"no-store",redirect:"error",signal:AbortSignal.any([signal,AbortSignal.timeout(15000)])});
    if(response.status===401||response.status===403)return {status:"forbidden",reason:response.status===401?"unauthenticated":"forbidden"};
    if(!/^application\/json(?:\s*;|$)/i.test(response.headers.get("Content-Type")??""))return failure();
    const declared=response.headers.get("Content-Length");if(declared!==null&&Number(declared)>TEACHER_OBSERVATIONS_LIMITS.maxBytes){await response.body?.cancel();return {status:"retryable_error",reason:"capacity_exceeded"};}
    const reader=response.body?.getReader();if(!reader)return failure();const chunks:Uint8Array[]=[];let length=0;
    try {for(;;){const next=await reader.read();if(next.done)break;length+=next.value.length;if(length>TEACHER_OBSERVATIONS_LIMITS.maxBytes){await reader.cancel();return {status:"retryable_error",reason:"capacity_exceeded"};}chunks.push(next.value);}}finally{reader.releaseLock();}
    const bytes=new Uint8Array(length);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.length;}
    let raw:unknown;try{raw=JSON.parse(new TextDecoder("utf-8",{fatal:true}).decode(bytes));}catch{return failure();}
    const result=validateTeacherObservationResult(raw);if(!result.ok)return failure();
    const expected=result.value.status==="available"||result.value.status==="policy_unavailable"?200:result.value.status==="invalid_request"?400:result.value.status==="not_found"?404:result.value.status==="scope_changed"?409:503;
    return response.status===expected?result.value:failure();
  }
  return {
    readPage(target,signal){const q=new URLSearchParams({queryVersion:"1"});if(target.limit!==undefined)q.set("limit",String(target.limit));if(target.after!==undefined)q.set("after",target.after);if(target.directoryVersion!==undefined)q.set("directoryVersion",target.directoryVersion);return read(path(target)+"?"+q,signal);},
    readStudent(target,signal){return read(path(target)+"/students/"+encodeURIComponent(target.studentId)+"?queryVersion=1",signal);},
  };
}
