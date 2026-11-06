import type { RosterTransport } from './transport.ts';
import { RosterError } from './transport.ts';
export type RosterData = Awaited<ReturnType<RosterTransport['load']>>;
export interface RosterState { phase:'loading'|'ready'|'error'; data:RosterData|null; issue:string|null; busy:boolean; notice:string|null }
export class RosterController {
 private state:RosterState=Object.freeze({phase:'loading',data:null,issue:null,busy:false,notice:null});private epoch=0;private disposed=false;private abort:AbortController|null=null;private listeners=new Set<()=>void>();private writing=false;private writeAbort:AbortController|null=null;
 constructor(private transport:RosterTransport,private facilityId:string,private admin:boolean){}
 getSnapshot=()=>this.state;
 subscribe=(listener:()=>void)=>{this.listeners.add(listener);return()=>{this.listeners.delete(listener);};};
 private publish(state:RosterState){if(this.disposed)return;this.state=Object.freeze(state);for(const l of this.listeners){try{l();}catch{/* View failures do not change server outcomes. */}}}
 async refresh():Promise<boolean>{if(this.disposed||this.writing)return false;const epoch=++this.epoch;this.abort?.abort();const abort=new AbortController();this.abort=abort;this.publish({phase:'loading',data:null,issue:null,busy:false,notice:null});
  try{const data=await this.transport.load(this.facilityId,this.admin,abort.signal);if(this.disposed||epoch!==this.epoch)return false;this.publish({phase:'ready',data:structuredClone(data),issue:null,busy:false,notice:null});return true;}catch(e){if(this.disposed||epoch!==this.epoch)return false;this.publish({phase:'error',data:null,issue:e instanceof RosterError?e.code:'network_error',busy:false,notice:null});return false;}}
 async mutate(operation:(signal:AbortSignal)=>Promise<unknown>):Promise<boolean>{if(this.disposed||this.writing||this.state.phase!=='ready')return false;this.writing=true;const writeAbort=new AbortController();this.writeAbort=writeAbort;const epoch=++this.epoch;this.abort?.abort();this.publish({...this.state,busy:true,issue:null,notice:null});let issue:string|null=null;let success=false;
  if(this.disposed||epoch!==this.epoch){this.writing=false;return false;}
  try{await operation(writeAbort.signal);success=true;}catch(e){issue=e instanceof RosterError?e.code:'network_error';}
  finally{this.writing=false;if(this.writeAbort===writeAbort)this.writeAbort=null;}
  if(this.disposed||epoch!==this.epoch)return false;
  // Reload even after ambiguous writes; never resubmit an old draft against a new revision.
  const loaded=await this.refresh();if(!this.disposed && epoch+1===this.epoch)this.publish({...this.state,issue:issue??this.state.issue,notice:success?'저장했습니다.':null});return success&&loaded;
 }
 destroy(){this.transport.cancelPending?.();this.writeAbort?.abort();this.writeAbort=null;this.disposed=true;this.epoch++;this.abort?.abort();this.listeners.clear();}
}
