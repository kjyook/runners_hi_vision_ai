import { parseLoginCsrf, parseRosterManagementError, rosterManagementErrorStatuses, validateRosterPage, assembleRosterPages, parseManagedAccountsResult, isServiceId, type ReadyRosterPage, type ManagedAccountsResult } from '@runners-high/contracts';
export class RosterError extends Error { constructor(readonly code: string) { super(code); } }
export interface RosterTransport {
  cancelPending?(): void;
  load(facilityId: string, admin: boolean, signal?: AbortSignal): Promise<{ roster: Extract<ReturnType<typeof assembleRosterPages>, {status:'ready'}>; managed: ManagedAccountsResult | null }>;
  mutate<T>(path: string, method: string, body: unknown, parser: (v: unknown) => T | null, expectedStatus?: number, signal?: AbortSignal): Promise<T>;
  empty(path: string, body: unknown, signal?: AbortSignal): Promise<void>;
}
async function readJson(response: Response): Promise<unknown> {
  if (!/^application\/json(?:\s*;|$)/i.test(response.headers.get('Content-Type') ?? '') || !response.body) throw new RosterError('invalid_response');
  const reader=response.body.getReader(); const parts: Uint8Array[]=[]; let size=0;
  try { for (;;) { const part=await reader.read(); if(part.done)break; size+=part.value.length; if(size>2*1024*1024){await reader.cancel();throw new RosterError('invalid_response');} parts.push(part.value); }
    const bytes=new Uint8Array(size); let offset=0; for(const part of parts){bytes.set(part,offset);offset+=part.length;}
    try{return JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(bytes));}catch{throw new RosterError('invalid_response');}
  }finally{reader.releaseLock();}
}
export function createRosterTransport(fetcher: typeof fetch=globalThis.fetch.bind(globalThis), timeout=15000): RosterTransport {
  const pending = new Set<AbortController>();
  let generation = 0;
  async function request<T>(path:string, init:RequestInit, consume:(r:Response)=>Promise<T>, signal?:AbortSignal):Promise<T>{
    const abort=new AbortController();pending.add(abort);const cancel=()=>abort.abort();let expired=false;
    if(signal?.aborted){pending.delete(abort);throw new RosterError('aborted');}signal?.addEventListener('abort',cancel,{once:true});
    const timer=setTimeout(()=>{expired=true;abort.abort();},timeout);
    try {const response=await fetcher(path,{...init,signal:abort.signal,credentials:'same-origin',mode:'same-origin',redirect:'error',cache:'no-store'});const value=await consume(response);if(abort.signal.aborted)throw new RosterError(expired?'timeout':'aborted');return value;}
    catch(error){if(abort.signal.aborted)throw new RosterError(expired?'timeout':'aborted');if(error instanceof RosterError)throw error;throw new RosterError('network_error');}
    finally{pending.delete(abort);clearTimeout(timer);signal?.removeEventListener('abort',cancel);}
  }
  async function fail(response:Response):Promise<never>{
    const body=await readJson(response); const parsed=parseRosterManagementError(body);
    if(parsed && rosterManagementErrorStatuses[parsed.code]===response.status)throw new RosterError(parsed.code);
    const page=validateRosterPage(body);
    if(page.ok && page.value.status==='unavailable'){
      const mapping={permission_denied:[403,'forbidden'],snapshot_expired:[409,'snapshot_expired'],provider_error:[503,'temporarily_unavailable'],not_loaded:[503,'temporarily_unavailable']} as const;
      const value=mapping[page.value.reason];if(value[0]===response.status)throw new RosterError(value[1]);
    }throw new RosterError('invalid_response');
  }
  async function token(signal?:AbortSignal){return request('/api/auth/csrf',{method:'GET'},async r=>{if(r.status!==200)return fail(r);const value=parseLoginCsrf(await readJson(r));if(!value)throw new RosterError('invalid_response');return value;},signal);}
  async function send<T>(path:string,method:string,body:unknown,consume:(r:Response)=>Promise<T>,signal?:AbortSignal){
    const operationGeneration=generation;
    const csrf=await token(signal);if(operationGeneration!==generation||signal?.aborted)throw new RosterError('aborted');
    const result=await request(path,{method,headers:{'Content-Type':'application/json',[csrf.headerName]:csrf.token},body:JSON.stringify(body)},consume,signal);
    if(operationGeneration!==generation||signal?.aborted)throw new RosterError('aborted');
    return result;
  }
  return {
    cancelPending(){generation++;for(const request of pending)request.abort();},
    async load(facilityId,admin,signal){
      if(!isServiceId(facilityId))throw new RosterError('invalid_input');const base=`/api/facilities/${encodeURIComponent(facilityId)}`;
      const consume=async(r:Response):Promise<ReadyRosterPage>=>{if(r.status!==200)return fail(r);const checked=validateRosterPage(await readJson(r));if(!checked.ok||checked.value.status!=='ready'||checked.value.facilityId!==facilityId)throw new RosterError('invalid_response');return checked.value;};
      const first=await send(`${base}/roster-snapshots`,'POST',{limit:100},consume,signal);const pages=[first];let next=first.nextOffset;
      while(next!==null){if(pages.length>1000)throw new RosterError('invalid_response');const page=await request(`${base}/roster-snapshots/${encodeURIComponent(first.snapshotId)}?offset=${next}`,{method:'GET'},consume,signal);pages.push(page);const assembled=assembleRosterPages(pages);if(assembled.status==='invalid'||assembled.status==='unavailable')throw new RosterError('invalid_response');next=page.nextOffset;}
      const roster=assembleRosterPages(pages);if(roster.status!=='ready')throw new RosterError('invalid_response');
      const managed=admin?await request(`${base}/managed-accounts`,{method:'GET'},async r=>{if(r.status!==200)return fail(r);const value=parseManagedAccountsResult(await readJson(r));if(!value||value.facilityId!==facilityId)throw new RosterError('invalid_response');return value;},signal):null;
      if(managed && managed.directoryVersion!==roster.rosterVersion)throw new RosterError('version_conflict');return {roster,managed};
    },
    mutate(path,method,body,parser,expectedStatus=200,signal){return send(path,method,body,async r=>{if(r.status!==expectedStatus)return fail(r);const value=parser(await readJson(r));if(value===null)throw new RosterError('invalid_response');return value;},signal);},
    empty(path,body,signal){return send(path,'POST',body,async r=>{if(r.status!==204)return fail(r);},signal);},
  };
}
