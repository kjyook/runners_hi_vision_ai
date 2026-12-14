import { canonicalStudyInterval, INTERVAL_EVIDENCE_RESERVATION_MS } from "@runners-high/contracts";
import type { StudyIntervalBatch, StudyIntervalResult } from "@runners-high/contracts";
import type { DeliveryGrant } from "./delivery-types.ts";
import type { IntervalEvidenceCoordinator, IntervalEvidenceOutcome } from "./interval-evidence-coordinator.ts";
import type { StudyIntervalOutboxRow } from "./study-interval-outbox.ts";
export type IntervalPhotoCoordinator=Pick<IntervalEvidenceCoordinator,"afterAcknowledged"|"resumePending"|"cancelPending"|"authorizeSelection">;
export interface IntervalPhotoSnapshot {
  readonly phase:"idle"|"sending"|"pending"|"stored"|"folder_required"|"failed"|"quota";
  readonly stored:number;readonly pending:number;readonly failed:number;readonly issue:string|null;
}
export interface IntervalPhotoPass {
  request(force?:boolean):Promise<void>;
  suspend():void;
  close():Promise<void>;
}
interface Options {
  readonly coordinator:IntervalPhotoCoordinator;
  readonly acknowledged:()=>Promise<readonly StudyIntervalOutboxRow[]>;
  readonly currentGrant:()=>DeliveryGrant|null;
  readonly folderReady:()=>Promise<boolean>;
  readonly now:()=>number;
  readonly retryMs:number;
  readonly closeJournal:()=>void;
  readonly publish:(state:IntervalPhotoSnapshot)=>void;
}
/** One bounded photo worker owns the coordinator. Every wake rescans durable base ACKs, not only permits.
 * Its errors and retry scheduling never alter the summary outbox or its immutable receipts. */
export class AcknowledgedIntervalPhotoPass implements IntervalPhotoPass {
  private running:Promise<void>|null=null;private requested=false;private closed=false;private generation=0;private nextAttempt=0;
  private readonly terminal=new Map<string,number>();private readonly progress=new Map<string,IntervalEvidenceOutcome>();private closeTask:Promise<void>|null=null;
  constructor(private readonly options:Options){if(!Number.isSafeInteger(options.retryMs)||options.retryMs<1)throw new Error("invalid_input");}
  private emit(phase:IntervalPhotoSnapshot["phase"],issue:string|null=null){if(this.closed)return;const values=[...this.progress.values()];this.options.publish({phase,issue,stored:values.filter(v=>v.status==="stored").length,pending:values.filter(v=>v.status==="pending").length,failed:values.filter(v=>v.status==="failed"||v.status==="unavailable"&&!this.normal(v.reason)).length});}
  private normal(reason:string|null){return reason==="quota_full"||reason==="episode_selected"||reason==="candidate_unavailable"||reason==="source_unavailable";}
  private record(outcomes:readonly IntervalEvidenceOutcome[]):void{for(const result of outcomes){if(this.progress.size>=12288&&!this.progress.has(result.evidenceId))throw new Error("capacity_exceeded");this.progress.set(result.evidenceId,result);}}
  request(force=false):Promise<void> {
    if(this.closed||!this.options.currentGrant()||!force&&this.options.now()<this.nextAttempt)return this.running??Promise.resolve();
    this.requested=true;if(this.running)return this.running;
    const grant=this.options.currentGrant()!,generation=this.generation;
    const current=()=>{const now=this.options.currentGrant();return !this.closed&&this.generation===generation&&now!==null&&now.epoch===grant.epoch&&canonicalStudyInterval(now.owner)===canonicalStudyInterval(grant.owner);};
    const task=Promise.resolve().then(async()=>{
      for(let round=0;round<2&&this.requested&&current();round++) {
        this.requested=false;this.emit("sending");
        try {
          this.record(await this.options.coordinator.resumePending());if(!current())return;
          const folder=await this.options.folderReady();if(!current())return;
          if(!folder){this.emit("folder_required","permission_required");return;}
          const rows=await this.options.acknowledged();if(!current())return;if(rows.length>4096)throw new Error("capacity_exceeded");
          const hashes=new Set(rows.map(r=>r.entry.batchContentHash));
          for(const key of this.terminal.keys())if(!hashes.has(key))this.terminal.delete(key);
          let admitted=0,waiting=false,quota=false;
          for(const row of rows.slice().sort((a,b)=>a.document.firstSavedAt-b.document.firstSavedAt||a.document.id.localeCompare(b.document.id))) {
            if(!current())return;const {entry}=row;const receipt=entry.batchReceipt,batch=entry.submission.batch;
            if(!receipt||batch.candidates.length===0||canonicalStudyInterval(row.document.owner)!==canonicalStudyInterval(grant.owner))continue;
            const key=entry.batchContentHash;if((this.terminal.get(key)??-Infinity)>this.options.now())continue;if(admitted++>=64){waiting=true;this.record(batch.candidates.filter(c=>!this.progress.has(c.evidenceId)).map(c=>({evidenceId:c.evidenceId,status:"pending",reason:"bounded_next_pass",ack:null})));break;}
            const result:StudyIntervalResult={status:"accepted",receipt};
            const outcomes=await this.options.coordinator.afterAcknowledged(batch as StudyIntervalBatch,result);if(!current())return;
            this.record(outcomes);
            if(outcomes.length===0)this.record(batch.candidates.filter(c=>this.progress.get(c.evidenceId)?.status!=="stored").map(c=>({evidenceId:c.evidenceId,status:"pending",reason:"delivery_busy",ack:null})));
            // [] is also a busy coordinator: leave this ACK discoverable on the next pass.
            const complete=outcomes.length>0&&batch.candidates.every(c=>outcomes.some(o=>o.evidenceId===c.evidenceId&&(o.status==="stored"||o.status==="unavailable"&&this.normal(o.reason))));
            if(complete)this.terminal.set(key,outcomes.some(o=>o.status==="unavailable")?this.options.now()+INTERVAL_EVIDENCE_RESERVATION_MS:Infinity);else waiting=true;
            quota ||= outcomes.some(o=>o.reason==="quota_full");
          }
          const failed=[...this.progress.values()].some(v=>v.status==="failed"||v.status==="unavailable"&&!this.normal(v.reason));
          this.emit(quota||[...this.progress.values()].some(v=>v.reason==="quota_full")?"quota":failed?"failed":waiting?"pending":[...this.progress.values()].some(v=>v.status==="stored")?"stored":"idle",failed?"photo_delivery_failed":null);
        }catch{if(current())this.emit("failed","photo_delivery_failed");}
      }
    }).finally(()=>{this.running=null;this.nextAttempt=this.options.now()+this.options.retryMs;if(this.requested&&!this.closed&&this.options.currentGrant())void this.request(true);});
    this.running=task;return task;
  }
  suspend():void {this.generation++;this.requested=false;this.options.coordinator.cancelPending();this.nextAttempt=0;}
  close():Promise<void> {if(this.closeTask)return this.closeTask;this.suspend();this.closed=true;const task=(async()=>{await this.running?.catch(()=>{});this.options.closeJournal();})();this.closeTask=task;return task;}
}
