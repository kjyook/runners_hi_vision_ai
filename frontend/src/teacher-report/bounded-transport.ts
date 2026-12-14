import { isServiceId, isServiceInstant, isServiceRecord, hasServiceKeys,
  validateBoundedReportIndexPage, validateBoundedReportDetail, canonicalStudyInterval,
  validateEndReportIndex, validateEndReportDetail } from "@runners-high/contracts";
import type { BoundedReportIndexPage, BoundedReportDetail, BoundedReportTarget, EndReportDetail, EndReportIndex } from "@runners-high/contracts";
import type { DayTarget, ReadFailure, StudentTarget } from "./contract.ts";
export const BOUNDED_REPORT_READ_MAX_BYTES=8_388_608;
const dayTimelineView = { "X-RHV-Report-View": "day-timeline-v1", "X-RHV-Report-Observations": "1" };
export interface BoundedPageQuery extends DayTarget { facilityRevision?:number; facilityReportId?:string; afterStudentId?:string; limit?:number; }
export type BoundedStudentQuery=Omit<BoundedReportTarget,"facilityRevision">&{facilityRevision?:number};
export type BoundedReadFailure={status:ReadFailure;reason?:string;directoryVersion?:string};
export type BoundedIndexResult={status:"available";page:BoundedReportIndexPage;directoryVersion:string}|{status:"legacy"}|BoundedReadFailure;
export type BoundedDetailResult={status:"available";detail:BoundedReportDetail;directoryVersion:string}|BoundedReadFailure;
export interface BoundedReportSource {
  readIndex(target:BoundedPageQuery,signal:AbortSignal):Promise<BoundedIndexResult>;
  readDetail(target:BoundedStudentQuery,signal:AbortSignal):Promise<BoundedDetailResult>;
}
const fail=():BoundedReadFailure=>({status:"retryable_error"});
const positive=(n:unknown):n is number=>typeof n==="number"&&Number.isSafeInteger(n)&&n>=1;
const validDay=(t:DayTarget)=>isServiceId(t.facilityId)&&/^\d{4}-\d{2}-\d{2}$/.test(t.serviceDate)&&isServiceInstant(t.serviceDate+"T00:00:00.000Z");
const sameDay=(period:DayTarget,target:DayTarget)=>period.facilityId===target.facilityId&&period.serviceDate===target.serviceDate;
const base=(t:DayTarget)=>"/api/reports/"+encodeURIComponent(t.facilityId)+"/"+encodeURIComponent(t.serviceDate);
const proof=(r:Response)=>{const v=r.headers.get("X-RHV-Directory-Version");return v&&/^directory-v[1-9][0-9]{0,15}$/.test(v)?v:null;};
async function body(response:Response):Promise<unknown> {
  if(!/^application\/json(?:\s*;|$)/i.test(response.headers.get("Content-Type")??""))return null;
  const declared=response.headers.get("Content-Length");if(declared!==null&&(!/^\d+$/.test(declared)||Number(declared)>BOUNDED_REPORT_READ_MAX_BYTES)){await response.body?.cancel();return null;}
  const reader=response.body?.getReader();if(!reader)return null;const chunks:Uint8Array[]=[];let count=0;
  try{for(;;){const r=await reader.read();if(r.done)break;count+=r.value.length;if(count>BOUNDED_REPORT_READ_MAX_BYTES){await reader.cancel();return null;}chunks.push(r.value);}}finally{reader.releaseLock();}
  const bytes=new Uint8Array(count);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.length;}
  try{return JSON.parse(new TextDecoder("utf-8",{fatal:true}).decode(bytes)) as unknown;}catch{return null;}
}
export function createBoundedReportSource(fetcher:typeof fetch=globalThis.fetch.bind(globalThis)):BoundedReportSource {
  const request=(url:string,signal:AbortSignal,headers?:HeadersInit)=>fetcher(url,{credentials:"same-origin",mode:"same-origin",redirect:"error",cache:"no-store",signal:AbortSignal.any([signal,AbortSignal.timeout(15000)]),headers});
  function failure(response:Response):BoundedReadFailure|undefined {
    const directoryVersion=proof(response)??undefined;
    if(response.status===401||response.status===403)return {status:"forbidden",directoryVersion};
    if(response.status===400)return {status:"invalid_request",directoryVersion};if(response.status===404)return {status:"not_found",directoryVersion};if(response.status!==200)return {...fail(),directoryVersion};
  }
  return {
    async readIndex(target,signal) {
      const limit=target.limit??50;
      if(target.facilityReportId!==undefined&&!isServiceId(target.facilityReportId)||!validDay(target)||!positive(limit)||limit>100||target.facilityRevision!==undefined&&!positive(target.facilityRevision)
        ||target.afterStudentId!==undefined&&(!isServiceId(target.afterStudentId)||target.facilityRevision===undefined))return {status:"invalid_request"};
      const query=new URLSearchParams({limit:String(limit)});if(target.facilityRevision!==undefined)query.set("facilityRevision",String(target.facilityRevision));if(target.afterStudentId!==undefined)query.set("afterStudentId",target.afterStudentId);
      const response=await request(base(target)+"/index?"+query,signal);const failed=failure(response);if(failed)return failed;const raw=await body(response);
      if(isServiceRecord(raw)&&hasServiceKeys(raw,["status"])&&raw.status==="legacy")return {status:"legacy"};
      if(isServiceRecord(raw)&&hasServiceKeys(raw,["status"])&&raw.status==="roster_unavailable")return {status:"roster_unavailable"};
      const result=validateBoundedReportIndexPage(raw),version=proof(response);if(!result.ok||!version)return fail();const p=result.value;
      if(canonicalStudyInterval(p.counts)!==canonicalStudyInterval(p.header.counts)||target.facilityReportId!==undefined&&p.header.facilityReportId!==target.facilityReportId||!sameDay(p.header.period,target)||target.facilityRevision!==undefined&&p.header.facilityRevision!==target.facilityRevision||p.items.length>limit
        ||p.items.some(i=>target.afterStudentId!==undefined&&i.studentId<=target.afterStudentId||!i.displayName.trim()||Array.from(i.displayName).some(c=>c.charCodeAt(0)<32||c.charCodeAt(0)===127))
        ||p.nextCursor!==null&&(!isServiceId(p.nextCursor)||p.items.length!==limit||p.items.at(-1)?.studentId!==p.nextCursor))return fail();
      return {status:"available",page:p,directoryVersion:version};
    },
    async readDetail(target,signal) {
      if(!validDay(target)||!isServiceId(target.studentId)||!isServiceId(target.reportId)||!positive(target.revision)||target.facilityRevision!==undefined&&!positive(target.facilityRevision))return {status:"invalid_request"};
      const url=base(target)+"/students/"+encodeURIComponent(target.studentId)+"/"+encodeURIComponent(target.reportId)+"/revisions/"+target.revision;
      const response=await request(url,signal,dayTimelineView);const failed=failure(response);if(failed)return failed;const result=validateBoundedReportDetail(await body(response)),version=proof(response);if(!result.ok||!version)return fail();const d=result.value,t=d.target;
      if(!sameDay(t,target)||t.studentId!==target.studentId||t.reportId!==target.reportId||t.revision!==target.revision
        ||target.facilityRevision!==undefined&&t.facilityRevision!==target.facilityRevision||d.header.counts.rosterStudents!==1)return fail();
      return {status:"available",detail:d,directoryVersion:version};
    },
  };
}

type EndReadResult<T> = {status: "available"; value: T; directoryVersion: string} | BoundedReadFailure;
export interface EndReportSource {
  index(target: DayTarget, after: string | null, signal: AbortSignal): Promise<EndReadResult<EndReportIndex>>;
  detail(target: StudentTarget, signal: AbortSignal): Promise<EndReadResult<EndReportDetail>>;
}
export function createEndReportSource(fetcher: typeof fetch = globalThis.fetch.bind(globalThis)): EndReportSource {
  async function get<T>(url: string, signal: AbortSignal, parse: (raw: unknown) => T | null,
    headers?: HeadersInit): Promise<EndReadResult<T>> {
    try {
      const response = await fetcher(url, {credentials: "same-origin", mode: "same-origin", redirect: "error",
        cache: "no-store", signal: AbortSignal.any([signal, AbortSignal.timeout(15_000)]), headers});
      if (response.status === 401 || response.status === 403) return {status: "forbidden"};
      if (response.status === 404) {
        const error = await body(response);
        return isServiceRecord(error) && error.reason === "end_report_disabled"
          ? {status: "not_found", reason: "end_report_disabled"} : {status: "not_found"};
      }
      if (response.status !== 200) return fail();
      const directoryVersion = proof(response), value = parse(await body(response));
      return directoryVersion && value ? {status: "available", value, directoryVersion} : fail();
    } catch {
      return fail();
    }
  }
  return {
    async index(target, after, signal) {
      if (!validDay(target) || after !== null && !isServiceId(after)) return {status: "invalid_request"};
      const query = after ? "?" + new URLSearchParams({afterStudentId: after}) : "";
      return get(base(target) + "/end-reports" + query, signal, raw => {
        const parsed = validateEndReportIndex(raw);
        return parsed.ok && (after === null || parsed.value.items.every(item => item.studentId > after)) ? parsed.value : null;
      });
    },
    async detail(target, signal) {
      if (!validDay(target) || !isServiceId(target.studentId) || !isServiceId(target.reportId) || !positive(target.revision)) {
        return {status: "invalid_request"};
      }
      const url = base(target) + "/students/" + encodeURIComponent(target.studentId) + "/"
        + encodeURIComponent(target.reportId) + "/revisions/" + target.revision;
      return get(url, signal, raw => {
        const parsed = validateEndReportDetail(raw);
        if (!parsed.ok) return null;
        const actual = parsed.value.target;
        return sameDay(actual, target) && actual.studentId === target.studentId && actual.reportId === target.reportId
          && actual.revision === target.revision ? parsed.value : null;
      }, dayTimelineView);
    },
  };
}
