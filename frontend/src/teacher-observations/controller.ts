import type { TeacherObservationPage, TeacherObservationDetail, TeacherObservationFailure } from "@runners-high/contracts";
import type { ObservationTarget, ObservationStudentTarget, TeacherObservationSource } from "./transport.ts";
type Load<T>={status:"idle"|"loading"}|{status:TeacherObservationFailure;reason?:string}|{status:"ready";value:T};
interface State { page:Load<TeacherObservationPage>; detail:Load<TeacherObservationDetail>; }
const same=(a:ObservationTarget,b:ObservationTarget)=>a.facilityId===b.facilityId&&a.serviceDate===b.serviceDate;
export class TeacherObservationsController {
  private state:State={page:{status:"idle"},detail:{status:"idle"}};
  private readonly listeners=new Set<()=>void>();private pageRequest:AbortController|undefined;private detailRequest:AbortController|undefined;private accessRequest:AbortController|undefined;
  constructor(private readonly source:TeacherObservationSource){}
  snapshot=()=>this.state;
  subscribe=(listener:()=>void)=>{this.listeners.add(listener);return()=>{this.listeners.delete(listener);};};
  cancel=()=>{this.pageRequest?.abort();this.detailRequest?.abort();this.accessRequest?.abort();this.pageRequest=this.detailRequest=this.accessRequest=undefined;};
  reset=()=>{this.cancel();this.publish({page:{status:"idle"},detail:{status:"idle"}});};
  deny=()=>{this.cancel();this.publish({page:{status:"forbidden"},detail:{status:"idle"}});};
  private publish(update:Partial<State>){this.state={...this.state,...update};this.listeners.forEach(fn=>fn());}
  async openDay(target:ObservationTarget,after?:string) {
    const prior=this.state.page;const version=after&&prior.status==="ready"?prior.value.directoryVersion:undefined;
    this.cancel();const request=new AbortController();this.pageRequest=request;this.publish({page:{status:"loading"},detail:{status:"idle"}});
    try {const r=await this.source.readPage({...target,after,directoryVersion:version},request.signal);if(this.pageRequest!==request||request.signal.aborted)return;
      if(r.status!=="available"){if(r.status==="forbidden")this.deny();else this.publish({page:{status:r.status,...("reason" in r?{reason:r.reason}:{})}});return;}
      const valid=r.scope!=="student"&&same(r.period,target)&&r.page.after===(after??null)&&(version===undefined||r.directoryVersion===version);
      this.publish({page:valid?{status:"ready",value:r}:{status:"retryable_error"}});
    }catch{if(this.pageRequest===request&&!request.signal.aborted)this.publish({page:{status:"retryable_error"}});}
  }
  async openStudent(studentId:string) {
    const page=this.state.page;if(page.status!=="ready"||!page.value.students.some(s=>s.studentId===studentId))return;
    this.detailRequest?.abort();const request=new AbortController();this.detailRequest=request;this.publish({detail:{status:"loading"}});
    const target={facilityId:page.value.period.facilityId,serviceDate:page.value.period.serviceDate,studentId};
    try {const r=await this.source.readStudent(target,request.signal);if(this.detailRequest!==request||request.signal.aborted)return;
      if(r.status!=="available"){if(r.status==="forbidden")this.deny();else this.publish({detail:{status:r.status}});return;}
      if(r.scope!=="student"||!same(r.period,target)||r.student.studentId!==studentId){this.publish({detail:{status:"retryable_error"}});return;}
      if(r.directoryVersion!==page.value.directoryVersion){this.cancel();this.publish({page:{status:"scope_changed"},detail:{status:"idle"}});return;}
      this.publish({detail:{status:"ready",value:r}});
    }catch{if(this.detailRequest===request&&!request.signal.aborted)this.publish({detail:{status:"retryable_error"}});}
  }
  denyPhoto=(target:ObservationStudentTarget)=>{const d=this.state.detail;if(d.status==="ready"&&same(d.value.period,target)&&d.value.student.studentId===target.studentId)this.deny();};
  async revalidate() {
    const page=this.state.page;if(page.status!=="ready"||this.accessRequest)return;const request=new AbortController();this.accessRequest=request;
    try {const p=page.value;const r=await this.source.readPage({facilityId:p.period.facilityId,serviceDate:p.period.serviceDate,after:p.page.after??undefined,directoryVersion:p.directoryVersion,limit:p.page.limit},request.signal);
      if(this.accessRequest!==request||request.signal.aborted||this.state.page!==page)return;
      if(r.status!=="available"||r.scope==="student"||r.directoryVersion!==p.directoryVersion||!same(r.period,p.period)||JSON.stringify(r.students)!==JSON.stringify(p.students)) {
        this.cancel();this.publish({page:{status:r.status==="available"?"scope_changed":r.status},detail:{status:"idle"}});
      }
    }catch{if(this.accessRequest===request&&!request.signal.aborted){this.cancel();this.publish({page:{status:"retryable_error"},detail:{status:"idle"}});}}
    finally{if(this.accessRequest===request)this.accessRequest=undefined;}
  }
}
