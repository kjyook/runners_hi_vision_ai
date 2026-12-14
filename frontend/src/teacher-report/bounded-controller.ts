import { validateReportConfirmation, canonicalStudyInterval } from "@runners-high/contracts";
import type { BoundedReportIndexPage, BoundedReportDetail, BoundedReportTarget } from "@runners-high/contracts";
import type { BoundedReportSource, BoundedPageQuery, BoundedStudentQuery } from "./bounded-transport.ts";
import type { TeacherReportSource, ConfirmationResponse, DayReport, ReadFailure, StudentTarget } from "./contract.ts";
import type { ConfirmationAssignment } from "./confirmation-access.ts";
type Load<T>={status:"idle"|"loading"}|{status:ReadFailure}|{status:"ready";value:T};
type Page={document:BoundedReportIndexPage;directoryVersion:string;query:BoundedPageQuery};
type Confirmation=ConfirmationResponse|{status:"loading"|"saving"|"read_failed"|"save_failed"};
export interface BoundedDetailState { document:BoundedReportDetail;name:string;confirmation:Confirmation;confirmationAccess:"allowed"|"read_only"|"denied"|"unchecked"; }
interface State { mode:"idle"|"bounded"|"legacy";page:Load<Page>;detail:Load<BoundedDetailState>;notice?:"scope_changed"; }
const sameDay=(a:{facilityId:string;serviceDate:string},b:{facilityId:string;serviceDate:string})=>a.facilityId===b.facilityId&&a.serviceDate===b.serviceDate;
const sameTarget=(a:StudentTarget,b:StudentTarget)=>sameDay(a,b)&&a.studentId===b.studentId&&a.reportId===b.reportId&&a.revision===b.revision;
const confirmationTarget=(t:StudentTarget)=>({facilityId:t.facilityId,studentId:t.studentId,reportId:t.reportId,revision:t.revision});
export class BoundedReportController {
  private state:State={mode:"idle",page:{status:"idle"},detail:{status:"idle"}};private readonly listeners=new Set<()=>void>();
  private pageRequest:AbortController|undefined;private detailRequest:AbortController|undefined;private accessRequest:AbortController|undefined;
  constructor(private readonly source:BoundedReportSource,private readonly confirmations:Pick<TeacherReportSource,"readConfirmation"|"confirm">,
    private readonly assignment:ConfirmationAssignment,private readonly accountId:string,private readonly confirmationScope:DayReport["scope"]){ }
  snapshot=()=>this.state;
  subscribe=(fn:()=>void)=>{this.listeners.add(fn);return()=>{this.listeners.delete(fn);};};
  private publish(update:Partial<State>){this.state={...this.state,...update};this.listeners.forEach(fn=>fn());}
  cancel=()=>{this.pageRequest?.abort();this.detailRequest?.abort();this.accessRequest?.abort();this.pageRequest=this.detailRequest=this.accessRequest=undefined;this.assignment.cancel();};
  reset=()=>{this.cancel();this.publish({mode:"idle",page:{status:"idle"},detail:{status:"idle"},notice:undefined});};
  deny=()=>{this.cancel();this.publish({mode:"bounded",page:{status:"forbidden"},detail:{status:"idle"}});};
  private async recover(query:BoundedPageQuery){await this.openDay({facilityId:query.facilityId,serviceDate:query.serviceDate,facilityRevision:query.facilityRevision,facilityReportId:query.facilityReportId},true);}
  async openDay(query:BoundedPageQuery,recovering=false) {
    const previous=this.state.page;const expected=query.afterStudentId!==undefined&&previous.status==="ready"?previous.value.directoryVersion:undefined;
    if(query.afterStudentId!==undefined&&(previous.status!=="ready"||!sameDay(previous.value.document.header.period,query)||previous.value.document.header.facilityRevision!==query.facilityRevision||previous.value.document.nextCursor!==query.afterStudentId))return;
    this.cancel();const request=new AbortController();this.pageRequest=request;this.publish({mode:"bounded",page:{status:"loading"},detail:{status:"idle"},notice:recovering?"scope_changed":undefined});
    try{const response=await this.source.readIndex(query,request.signal);if(this.pageRequest!==request||request.signal.aborted)return;
      if(response.status==="legacy"){this.publish({mode:"legacy",page:{status:"idle"}});return;}
      if(response.status!=="available"){if(expected!==undefined&&response.directoryVersion!==undefined&&response.directoryVersion!==expected){await this.recover(query);return;}if(response.status==="forbidden")this.deny();else this.publish({page:{status:response.status}});return;}
      if(!sameDay(response.page.header.period,query)||query.facilityRevision!==undefined&&query.facilityRevision!==response.page.header.facilityRevision){this.publish({page:{status:"retryable_error"}});return;}
      if(expected!==undefined&&response.directoryVersion!==expected){await this.recover(query);return;}
      this.publish({page:{status:"ready",value:{document:response.page,directoryVersion:response.directoryVersion,query:{...query,facilityRevision:response.page.header.facilityRevision,facilityReportId:response.page.header.facilityReportId}}}});
    }catch{if(this.pageRequest===request&&!request.signal.aborted)this.publish({page:{status:"retryable_error"}});}
  }
  async nextPage(){const p=this.state.page;if(p.status==="ready"&&p.value.document.nextCursor)await this.openDay({...p.value.query,afterStudentId:p.value.document.nextCursor});}
  async openStudent(target:BoundedReportTarget){const p=this.state.page;if(p.status!=="ready")return;
    const row=p.value.document.items.find(i=>i.status==="available"&&sameTarget(i.target,target)&&i.target.facilityRevision===target.facilityRevision);if(!row)return;
    await this.loadStudent(target,row.displayName,p.value.directoryVersion);
  }
  private async loadStudent(target:BoundedStudentQuery,name:string,expectedVersion:string) {
    this.detailRequest?.abort();const request=new AbortController();this.detailRequest=request;this.assignment.cancel();this.publish({detail:{status:"loading"}});
    try{const response=await this.source.readDetail(target,request.signal);if(!this.current(request))return;
      if(response.status!=="available"){if(response.directoryVersion!==undefined&&response.directoryVersion!==expectedVersion){const page=this.state.page;if(page.status==="ready")await this.recover(page.value.query);return;}if(response.status==="forbidden")this.deny();else this.publish({detail:{status:response.status}});return;}
      if(!sameTarget(response.detail.target,target)||target.facilityRevision!==undefined&&response.detail.target.facilityRevision!==target.facilityRevision){this.publish({detail:{status:"retryable_error"}});return;}
      if(response.directoryVersion!==expectedVersion){const page=this.state.page;if(page.status==="ready")await this.recover(page.value.query);return;}
      const value:BoundedDetailState={document:response.detail,name,confirmation:{status:"loading"},confirmationAccess:"unchecked"};this.publish({detail:{status:"ready",value}});await this.resolveConfirmation(value,request,false);
    }catch{if(this.current(request))this.publish({detail:{status:"retryable_error"}});}
  }
  async previousStudent(){const d=this.state.detail,p=this.state.page;if(d.status!=="ready"||p.status!=="ready"||!d.value.document.supersedes)return;const {target,supersedes}=d.value.document;
    await this.loadStudent({facilityId:target.facilityId,serviceDate:target.serviceDate,studentId:target.studentId,...supersedes},d.value.name,p.value.directoryVersion);
  }
  private current(request:AbortController){return this.detailRequest===request&&!request.signal.aborted;}
  private update(value:BoundedDetailState,request:AbortController,confirmation:Confirmation,access=value.confirmationAccess){const d=this.state.detail;if(this.current(request)&&d.status==="ready"&&sameTarget(d.value.document.target,value.document.target))this.publish({detail:{status:"ready",value:{...d.value,confirmation,confirmationAccess:access}}});}
  private async assigned(value:BoundedDetailState,request:AbortController){try{return await this.assignment.check(value.document.target,{scope:this.confirmationScope,fresh:true},request.signal);}catch{return false;}}
  async retryConfirmation(){const d=this.state.detail;if(d.status==="ready"&&d.value.confirmation.status==="read_failed"&&this.detailRequest)await this.resolveConfirmation(d.value,this.detailRequest,false);}
  async confirm(){const d=this.state.detail;if(d.status!=="ready"||d.value.confirmationAccess!=="allowed"||!this.detailRequest||!["unconfirmed","save_failed"].includes(d.value.confirmation.status))return;await this.resolveConfirmation(d.value,this.detailRequest,true);}
  private async resolveConfirmation(value:BoundedDetailState,request:AbortController,write:boolean) {
    if(!this.current(request))return;this.update(value,request,{status:write?"saving":"loading"});
    try{if(write&&!await this.assigned(value,request)){this.update(value,request,{status:"unconfirmed"},"read_only");return;}if(!this.current(request))return;
      const target=confirmationTarget(value.document.target);const response=await(write?this.confirmations.confirm(target,request.signal):this.confirmations.readConfirmation(target,request.signal));if(!this.current(request))return;
      if(response.status==="forbidden"){this.deny();return;}if(response.status==="target_not_found"){this.publish({detail:{status:"not_found"}});return;}
      if(response.status==="confirmed"){const checked=validateReportConfirmation(response.confirmation);if(checked.ok&&checked.value.confirmedByAccountId===this.accountId
          &&checked.value.target.facilityId===target.facilityId&&checked.value.target.studentId===target.studentId&&checked.value.target.reportId===target.reportId&&checked.value.target.revision===target.revision) {this.update(value,request,{status:"confirmed",confirmation:checked.value});return;}}
      else if(response.status==="unconfirmed"&&!write){const allowed=await this.assigned(value,request);if(this.current(request))this.update(value,request,response,allowed?"allowed":"read_only");return;}
      this.update(value,request,{status:write?"save_failed":"read_failed"});
    }catch{if(this.current(request))this.update(value,request,{status:write?"save_failed":"read_failed"});}
  }
  async revalidate(){const p=this.state.page;if(p.status!=="ready"||this.accessRequest)return;const request=new AbortController();this.accessRequest=request;
    try{const r=await this.source.readIndex(p.value.query,request.signal);if(this.accessRequest!==request||request.signal.aborted||this.state.page!==p)return;
      if(r.status!=="available"){if(r.status!=="legacy"&&r.directoryVersion!==undefined&&r.directoryVersion!==p.value.directoryVersion){await this.recover(p.value.query);return;}if(r.status==="forbidden")this.deny();else {this.cancel();this.publish({page:{status:r.status==="legacy"?"retryable_error":r.status},detail:{status:"idle"}});}return;}
      if(r.directoryVersion!==p.value.directoryVersion||canonicalStudyInterval(r.page.counts)!==canonicalStudyInterval(p.value.document.counts)){await this.recover(p.value.query);return;}
      if(!sameDay(r.page.header.period,p.value.document.header.period)||r.page.header.facilityRevision!==p.value.document.header.facilityRevision||canonicalStudyInterval(r.page.items)!==canonicalStudyInterval(p.value.document.items)) {this.cancel();this.publish({page:{status:"retryable_error"},detail:{status:"idle"}});}
    }catch{if(this.accessRequest===request&&!request.signal.aborted){this.cancel();this.publish({page:{status:"retryable_error"},detail:{status:"idle"}});}}
    finally{if(this.accessRequest===request)this.accessRequest=undefined;}
  }
}
