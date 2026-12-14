import {
  isServiceId, validateCaptureStreamIssueResult, validateCaptureClockProbeResult, validateCaptureClockCommitResult,
  type CaptureStreamBinding, type CaptureStreamIssueRequest, type CaptureClockProbeRequest, type CaptureClockCommitRequest,
} from "@runners-high/contracts";
import { isCaptureBinding } from "../../lib/capture/policy.ts";
import type { CaptureSessionBinding } from "../../lib/capture/types.ts";
import type { CaptureClientSample, CaptureTimeSource } from "../../lib/capture/capture-time.ts";
import { captureJsonSnapshot, type CaptureApiTransport } from "./transport.ts";

export interface CaptureProtocolAuthority {
  readonly epoch: string;
  readonly accountId: string;
  readonly binding: CaptureSessionBinding;
}
export interface CaptureProtocolSnapshot {
  readonly phase: "idle" | "issuing" | "probing" | "committing" | "ready" | "uncertain" | "blocked" | "destroyed";
  readonly binding: CaptureStreamBinding | null;
  readonly pendingStage: "issue" | "probe" | "commit" | null;
  readonly issue: string | null;
}
interface Options {
  readonly transport: CaptureApiTransport;
  readonly timeSource: CaptureTimeSource;
  readonly currentAuthority: () => CaptureProtocolAuthority | null;
  readonly nextId: () => string;
}
type Pending = { readonly stage: "issue"; readonly request: CaptureStreamIssueRequest; readonly sent: CaptureClientSample }
  | { readonly stage: "probe"; readonly request: CaptureClockProbeRequest; readonly sent: CaptureClientSample }
  | { readonly stage: "commit"; readonly request: CaptureClockCommitRequest; readonly sent: CaptureClientSample; readonly receipt: CaptureClientSample };
const initial: CaptureProtocolSnapshot = Object.freeze({ phase: "idle", binding: null, pendingStage: null, issue: null });
const maximum = Number.MAX_SAFE_INTEGER;
function identifier(value: unknown): value is string { return isServiceId(value); }
function epoch(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 256
    && !Array.from(value).some(char => { const n=char.charCodeAt(0);return n<=31||(n>=127&&n<=159)||n===0x2028||n===0x2029; });
}
function same(first: CaptureProtocolAuthority | null, second: CaptureProtocolAuthority | null): boolean {
  return first === null || second === null ? first === second : first.accountId === second.accountId && first.epoch === second.epoch
    && Object.keys(first.binding).every(key => first.binding[key as keyof CaptureSessionBinding] === second.binding[key as keyof CaptureSessionBinding]);
}
function authority(input: unknown): CaptureProtocolAuthority | null {
  try {
    const raw=captureJsonSnapshot(input);
    if(raw===null||typeof raw!=="object"||Array.isArray(raw))return null;
    const value=raw as CaptureProtocolAuthority;
    return Reflect.ownKeys(value).length===3 && Object.hasOwn(value,"epoch") && Object.hasOwn(value,"accountId") && Object.hasOwn(value,"binding")
      && epoch(value.epoch)&&identifier(value.accountId)&&isCaptureBinding(value.binding)?value:null;
  }catch{return null;}
}
function number(value: number): boolean {return Number.isFinite(value)&&value>=0&&value<=maximum;}
function responseSnapshot(value:unknown):unknown {
  try{return captureJsonSnapshot(value);}catch{throw new Error("invalid_response");}
}
function deadline(sent: CaptureClientSample, validUntil: string, observedAt: string): number {
  const remaining=Date.parse(validUntil)-Date.parse(observedAt), end=sent.monotonicMs+remaining;
  if(!number(sent.monotonicMs)||!Number.isSafeInteger(remaining)||remaining<=0||!number(end))throw new Error("clock_invalid");
  return end;
}

/** Private preparation state, not a producer or a durable queue. Requests keep their original axis and IDs. */
export class CaptureProtocolController {
  private state: CaptureProtocolSnapshot=initial;
  private readonly listeners=new Set<()=>void>();
  private readonly usedIds=new Set<string>();
  private owner: CaptureProtocolAuthority|null=null;
  private pending: Pending|null=null;
  private binding: CaptureStreamBinding|null=null;
  private issueDeadline=0;
  private readyDeadline=0;
  private axis: string|null=null;
  private revision=0;
  private running: Promise<boolean>|null=null;
  private abort: AbortController|null=null;
  private destroyed=false;
  constructor(private readonly options: Options) {
    if(!options||typeof options.currentAuthority!=="function"||typeof options.nextId!=="function"
      ||!options.transport||!options.timeSource
      ||![options.transport.issue,options.transport.probe,options.transport.commit,options.transport.cancelPending,
        options.timeSource.sample,options.timeSource.generation,options.timeSource.reset,options.timeSource.install].every(value=>typeof value==="function"))
      throw new Error("invalid_capture_protocol_options");
  }
  getSnapshot=():CaptureProtocolSnapshot=>this.state;
  subscribe=(listener:()=>void):(()=>void)=>{this.listeners.add(listener);return()=>{this.listeners.delete(listener);};};
  private publish(phase:CaptureProtocolSnapshot["phase"],issue:string|null=null):void {
    this.state=Object.freeze({phase,binding:this.binding,pendingStage:this.pending?.stage??null,issue});
    for(const listener of this.listeners){try{listener();}catch{/* Rendering does not own the protocol. */}}
  }
  private readAuthority():CaptureProtocolAuthority|null {
    try{return authority(this.options.currentAuthority());}catch{return null;}
  }
  private clear(phase:CaptureProtocolSnapshot["phase"],issue:string|null,reset=true):void {
    this.revision++;this.abort?.abort();this.abort=null;this.running=null;
    try{this.options.transport.cancelPending();}catch{/* Still clear all local capability state. */}
    this.pending=null;this.binding=null;this.axis=null;this.issueDeadline=0;this.readyDeadline=0;
    if(reset){try{this.options.timeSource.reset();}catch{issue="clock_invalid";}}
    this.publish(phase,issue);
  }
  private syncAuthority():boolean {
    const current=this.readAuthority();
    if(!same(this.owner,current)) {
      const empty=this.owner===null&&this.pending===null&&this.binding===null&&this.running===null;
      // A subscriber may synchronously refresh again; publish only after the new capability is installed.
      this.owner=current;
      if(!empty)this.clear("idle",current?"authority_changed":"unauthorized");
    }
    return current!==null;
  }
  private valid(operation:number):boolean {
    if(this.destroyed||operation!==this.revision)return false;
    if(!same(this.owner,this.readAuthority())){this.syncAuthority();return false;}
    return this.owner!==null;
  }
  private sample(operation:number):CaptureClientSample|null {
    if(!this.valid(operation))return null;
    const sampled=this.options.timeSource.sample();
    if(this.axis!==null&&sampled.generation!==this.axis){this.clear("blocked","clock_discontinuity");return null;}
    return sampled;
  }
  refresh():void {
    if(this.destroyed)return;
    if(!this.syncAuthority())return;
    try {
      const sampled=this.sample(this.revision);if(!sampled)return;
      // Unknown outcomes retain the original request until a matching receipt resolves it.
      if(this.state.phase==="ready"&&sampled.monotonicMs>=this.readyDeadline)this.clear("blocked","stream_expired");
    }catch{this.clear("blocked","clock_invalid");}
  }
  activeBinding():CaptureStreamBinding|null {
    this.refresh();return this.state.phase==="ready"?this.binding:null;
  }
  prepare():Promise<boolean> {
    if(this.destroyed)return Promise.resolve(false);
    this.refresh();
    if(!this.owner){this.publish("blocked","unauthorized");return Promise.resolve(false);}
    if(this.state.phase==="ready")return Promise.resolve(true);
    if(this.running)return this.running;
    const operation=this.revision;
    const task=Promise.resolve().then(()=>this.run(operation)).finally(()=>{if(this.running===task)this.running=null;});
    this.running=task;return task;
  }
  retry():Promise<boolean> {
    if(this.destroyed||!this.pending)return Promise.resolve(false);
    return this.prepare();
  }
  destroy():void {
    if(this.destroyed)return;this.destroyed=true;this.owner=null;this.clear("destroyed",null);this.listeners.clear();
  }
  private nextId():string {
    const id=this.options.nextId();if(!identifier(id)||this.usedIds.has(id))throw new Error("invalid_input");
    this.usedIds.add(id);return id;
  }
  private newIssue():void {
    if(!this.owner)throw new Error("unauthorized");
    this.options.timeSource.reset();const sent=this.options.timeSource.sample();this.axis=sent.generation;
    this.pending=Object.freeze({stage:"issue",sent,request:captureJsonSnapshot({schemaVersion:1,requestId:this.nextId(),...this.owner.binding}) as CaptureStreamIssueRequest});
  }
  private newProbe(operation:number):boolean {
    if(!this.owner||!this.binding)return false;
    const sent=this.sample(operation);if(!sent)return false;
    if(sent.monotonicMs>=this.issueDeadline){this.clear("blocked","stream_expired");return false;}
    this.pending=Object.freeze({stage:"probe",sent,request:captureJsonSnapshot({schemaVersion:1,requestId:this.nextId(),
      facilityId:this.owner.binding.facilityId,studentId:this.owner.binding.studentId,deviceId:this.owner.binding.deviceId,
      captureStreamId:this.binding.captureStreamId,clientClockGeneration:sent.generation,clientSentWallAt:sent.wallAt,clientSentMonoMs:sent.monotonicMs}) as CaptureClockProbeRequest});
    return true;
  }
  private terminal(reason:string,clearBinding=false):false {
    this.pending=null;
    if(clearBinding){this.binding=null;this.axis=null;this.issueDeadline=0;this.readyDeadline=0;try{this.options.timeSource.reset();}catch{reason="clock_invalid";}}
    this.publish("blocked",reason);return false;
  }
  private uncertain(reason:string):false {this.publish("uncertain",reason);return false;}
  private async run(operation:number):Promise<boolean> {
    if(!this.valid(operation))return false;
    this.abort=new AbortController();const signal=this.abort.signal;
    try {
      if(!this.pending) {
        if(!this.binding)this.newIssue();
        else if(!this.newProbe(operation))return false;
      }
      // Exactly three bounded stages; no automatic restart of a terminal/obsolete receipt.
      while(this.pending&&this.valid(operation)) {
        const item=this.pending;
        this.publish(item.stage==="issue"?"issuing":item.stage==="probe"?"probing":"committing");
        if(item.stage==="issue") {
          const raw=await this.options.transport.issue(item.request,signal);
          const now=this.sample(operation);if(!now)return false;
          const checked=validateCaptureStreamIssueResult(responseSnapshot(raw));if(!checked.ok)return this.uncertain("invalid_response");
          const result=checked.value;
          if(result.status==="retryable_error")return this.uncertain(result.reason);
          if(result.status==="rejected"||result.status==="conflict")return this.terminal(result.reason,true);
          if(result.requestId!==item.request.requestId||!["facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId"]
            .every(key=>result.binding[key as keyof CaptureStreamBinding]===item.request[key as keyof CaptureStreamIssueRequest]))return this.uncertain("invalid_response");
          if(!result.usable)return this.terminal("stream_inactive",true);
          const end=deadline(item.sent,result.binding.validUntil,result.observedAt);
          if(now.monotonicMs>=end)return this.terminal("stream_expired",true);
          this.binding=captureJsonSnapshot(result.binding) as CaptureStreamBinding;this.issueDeadline=end;this.pending=null;
          if(!this.newProbe(operation))return false;
        } else if(item.stage==="probe") {
          const raw=await this.options.transport.probe(item.request,signal);
          const receipt=this.sample(operation);if(!receipt)return false;
          const checked=validateCaptureClockProbeResult(responseSnapshot(raw));if(!checked.ok)return this.uncertain("invalid_response");
          const result=checked.value;
          if(result.status==="retryable_error")return this.uncertain(result.reason);
          if(result.status==="rejected"||result.status==="conflict")return this.terminal(result.reason,["stream_inactive","identity_conflict"].includes(result.reason));
          const challenge=result.challenge;
          if(challenge.requestId!==item.request.requestId||challenge.captureStreamId!==item.request.captureStreamId
            ||challenge.clientClockGeneration!==item.request.clientClockGeneration)return this.uncertain("invalid_response");
          if(!result.usable)return this.terminal("challenge_expired");
          if(receipt.monotonicMs>=this.issueDeadline)return this.terminal("stream_expired",true);
          if(receipt.generation!==item.request.clientClockGeneration)return this.terminal("clock_discontinuity",true);
          this.pending=Object.freeze({stage:"commit",receipt,sent:receipt,request:captureJsonSnapshot({schemaVersion:1,requestId:this.nextId(),
            facilityId:item.request.facilityId,studentId:item.request.studentId,deviceId:item.request.deviceId,captureStreamId:item.request.captureStreamId,
            challengeId:challenge.challengeId,nonce:challenge.nonce,clientClockGeneration:receipt.generation,
            clientReceivedWallAt:receipt.wallAt,clientReceivedMonoMs:receipt.monotonicMs}) as CaptureClockCommitRequest});
        } else {
          const raw=await this.options.transport.commit(item.request,signal);
          const now=this.sample(operation);if(!now)return false;
          const checked=validateCaptureClockCommitResult(responseSnapshot(raw));if(!checked.ok)return this.uncertain("invalid_response");
          const result=checked.value;
          if(result.status==="retryable_error")return this.uncertain(result.reason);
          if(result.status==="rejected"||result.status==="conflict")return this.terminal(result.reason,["stream_inactive","identity_conflict"].includes(result.reason));
          const measurement=result.measurement;
          if(result.requestId!==item.request.requestId||measurement.captureStreamId!==item.request.captureStreamId
            ||measurement.clientClockGeneration!==item.request.clientClockGeneration||measurement.clientReceivedMonoMs!==item.request.clientReceivedMonoMs)
            return this.uncertain("invalid_response");
          if(!result.usable)return this.terminal("clock_expired");
          const end=Math.min(this.issueDeadline,deadline(item.sent,measurement.validUntil,result.observedAt));
          if(now.monotonicMs>=end)return this.terminal("stream_expired",true);
          if(!this.options.timeSource.install(measurement,item.receipt,item.request.captureStreamId))return this.terminal("clock_discontinuity");
          if(!this.valid(operation))return false;
          this.pending=null;this.readyDeadline=end;this.publish("ready");return true;
        }
      }
      return false;
    }catch(error) {
      if(!this.valid(operation))return false;
      const code=error instanceof Error?error.message:"network_error";
      if(["capture_clock_invalid","clock_invalid","invalid_input"].includes(code))return this.terminal(code==="invalid_input"?code:"clock_invalid",true);
      return this.uncertain(["network_error","timeout","aborted","invalid_response","csrf_rejected"].includes(code)?code:"network_error");
    }finally {if(operation===this.revision)this.abort=null;}
  }
}
