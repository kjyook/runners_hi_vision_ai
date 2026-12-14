import { parseChangeOwnPasswordRequest } from '@runners-high/contracts';
import { RosterError, type RosterTransport } from '../roster/transport.ts';
export interface PasswordState { readonly busy:boolean; readonly issue:string|null }
/** Bound to one mounted identity. Late credential responses never log out a later account. */
export class PasswordController {
 private state:PasswordState=Object.freeze({busy:false,issue:null});private abort:AbortController|null=null;private disposed=false;private epoch=0;private listeners=new Set<()=>void>();
 constructor(private transport:Pick<RosterTransport,'empty'|'cancelPending'>,private relogin:()=>void){}
 getSnapshot=()=>this.state;
 subscribe=(listener:()=>void)=>{this.listeners.add(listener);return()=>{this.listeners.delete(listener);};};
 private publish(state:PasswordState){if(this.disposed)return;this.state=Object.freeze(state);for(const listener of this.listeners){try{listener();}catch{/* View errors cannot confirm a credential write. */}}}
 async change(currentPassword:string,newPassword:string):Promise<boolean>{
  if(this.disposed||this.state.busy)return false;const body=parseChangeOwnPasswordRequest({currentPassword,newPassword});if(!body){this.publish({busy:false,issue:'invalid_input'});return false;}
  const epoch=++this.epoch;const abort=new AbortController();this.abort=abort;this.publish({busy:true,issue:null});if(this.disposed||this.epoch!==epoch)return false;
  let success=false;let issue:string|null=null;
  try{await this.transport.empty('/api/auth/change-password',body,abort.signal);success=true;}catch(e){issue=e instanceof RosterError?e.code:'network_error';}finally{if(this.abort===abort)this.abort=null;}
  if(this.disposed||epoch!==this.epoch)return false;
  this.publish({busy:false,issue});
  if(!this.disposed&&epoch===this.epoch&&(success||['network_error','timeout','unauthenticated','temporarily_unavailable'].includes(issue??'')))this.relogin();
  return success;
 }
 destroy(){this.transport.cancelPending?.();this.abort?.abort();this.abort=null;this.disposed=true;this.epoch++;this.listeners.clear();}
}
