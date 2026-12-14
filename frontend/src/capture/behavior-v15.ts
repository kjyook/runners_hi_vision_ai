import { isFiveFactorObservation, type FiveFactorObservation, type ObservationFailureReason } from "@runners-high/contracts";
import { captureJsonSnapshot } from "./transport.ts";
import { validateStudentModelManifest, validateStudyModelUrl, type StudentModelManifest, type ModelAssetKey } from "./model-manifest.ts";
import type { BehaviorModelRunner, BehaviorModelSnapshot, BehaviorModelResult, BehaviorModelIssue } from "./model-types.ts";
export interface BehaviorWorkerPort {
  onmessage: ((event: MessageEvent<unknown>) => void) | null;
  onerror: ((event: Event) => void) | null;
  postMessage(value: unknown, transfer?: ArrayBuffer[]): void;
  terminate(): void;
}
export interface BehaviorRunnerOptions {
  readonly manifestUrl?: string | null;
  readonly origin?: string;
  readonly fetch?: typeof fetch;
  readonly workerFactory?: () => BehaviorWorkerPort;
  readonly timer?: { set(callback: () => void, ms: number): unknown; clear(handle: unknown): void };
  /** Explicit test/host port; the actual worker independently verifies every asset before native use. */
  readonly loadAssets?: (manifest: StudentModelManifest, signal: AbortSignal) => Promise<Record<ModelAssetKey,ArrayBuffer>>;
  readonly cache?: Pick<Cache,"match"|"put"|"delete"> | null;
}
const assetKeys: readonly ModelAssetKey[]=["model","runtimeModule","runtimeLoader","runtimeWasm"];
const digest=async(bytes:ArrayBuffer)=>Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",bytes)),x=>x.toString(16).padStart(2,"0")).join("");
const issueOf=(error:unknown):BehaviorModelIssue=>{try{const value=error instanceof Error?error.message:null;return value&&["model_unconfigured","model_unavailable","unsupported_input","resource_limit","cancelled"].includes(value)?value as BehaviorModelIssue:"model_error";}catch{return"model_error";}};
async function boundedBody(response:Response,limit:number,signal:AbortSignal):Promise<ArrayBuffer>{
  const declared=response.headers.get("Content-Length");
  if(declared!==null&&(!/^\d+$/.test(declared)||Number(declared)>limit))throw Error("resource_limit");
  if(!response.body)throw Error("model_error");const reader=response.body.getReader(),chunks:Uint8Array[]=[];let count=0;
  try{while(true){if(signal.aborted)throw Error("cancelled");const item=await reader.read();if(signal.aborted)throw Error("cancelled");if(item.done)break;
    count+=item.value.byteLength;if(count>limit)throw Error("resource_limit");chunks.push(item.value);}
    const bytes=new Uint8Array(count);let at=0;for(const part of chunks){bytes.set(part,at);at+=part.length;}return bytes.buffer;
  }finally{try{await reader.cancel();}catch{/* Already closed or aborted. */}reader.releaseLock();}
}
/** The constructor is inert. Public model assets are the only URLs requested. */
export function createBrowserBehaviorModelRunner(options:BehaviorRunnerOptions={}):BehaviorModelRunner {
  const manifestUrl=options.manifestUrl===undefined?(import.meta.env?.VITE_STUDY_MODEL_MANIFEST_URL??null):options.manifestUrl;
  const origin=options.origin??(typeof location==="undefined"?"http://localhost":location.origin);
  const fetcher=options.fetch??globalThis.fetch;
  const timer=options.timer??{set:(callback:()=>void,ms:number)=>setTimeout(callback,ms),clear:(handle:unknown)=>clearTimeout(handle as ReturnType<typeof setTimeout>)};
  let state:BehaviorModelSnapshot=Object.freeze({phase:"idle",model:null,issue:manifestUrl?null:"model_unconfigured"});
  const listeners=new Set<()=>void>();let generation=0,requestSequence=0,destroyed=false,stopping=false,worker:BehaviorWorkerPort|null=null;
  let manifest:StudentModelManifest|null=null,preparing:Promise<boolean>|null=null,analyzing=false,abort:AbortController|null=null;
  let cancelRequest:((issue:BehaviorModelIssue)=>void)|null=null;
  const publish=(next:BehaviorModelSnapshot)=>{if(destroyed)return;state=Object.freeze(next);for(const fn of listeners){try{fn();}catch{/* View cannot grant model authority. */}}};
  const terminate=()=>{const owned=worker;worker=null;cancelRequest?.("cancelled");cancelRequest=null;if(owned){try{owned.onmessage=null;}catch{/* Teardown continues. */}try{owned.onerror=null;}catch{/* Teardown continues. */}try{owned.terminate();}catch{/* Continue teardown. */}}};
  const cancelWork=()=>{generation++;abort?.abort();abort=null;preparing=null;analyzing=false;terminate();};
  const stop=()=>{
    if(destroyed||stopping)return;
    if(state.phase==="idle"&&state.issue==="cancelled"&&!abort&&!preparing&&!analyzing&&!worker)return;
    // Fence synchronous listeners and resource callbacks before exposing cancellation.
    stopping=true;
    try{cancelWork();publish({phase:"idle",model:state.model,issue:"cancelled"});}
    finally{stopping=false;}
  };
  const current=(epoch:number,signal?:AbortSignal)=>!destroyed&&generation===epoch&&!signal?.aborted;
  function request(kind:"prepare"|"analyze",body:Record<string,unknown>,timeout:number,signal:AbortSignal,transfer?:ArrayBuffer[]):Promise<unknown>{
    const owned=worker;if(!owned)return Promise.reject(Error("model_unavailable"));
    const id=`model_request_${++requestSequence}`;
    return new Promise((resolve,reject)=>{
      let done=false;const timerHandle:{handle:unknown}={handle:null};const finish=(error:BehaviorModelIssue|null,value?:unknown)=>{if(done)return;done=true;timer.clear(timerHandle.handle);signal.removeEventListener("abort",cancel);try{owned.onmessage=null;}catch{/* Still settle the request. */}try{owned.onerror=null;}catch{/* Still settle the request. */}cancelRequest=null;if(error)reject(Error(error));else resolve(value);};
      const cancel=()=>finish("cancelled");cancelRequest=reason=>finish(reason);
      owned.onmessage=event=>{
        try{const value=captureJsonSnapshot(event.data) as Record<string,unknown>;
          if(!value||value.id!==id)throw Error();
          if(value.kind==="error"&&Reflect.ownKeys(value).length===3&&typeof value.reason==="string"){finish(issueOf(Error(value.reason)));return;}
          if(kind==="prepare"&&value.kind==="prepared"&&Reflect.ownKeys(value).length===2){finish(null,value);return;}
          if(kind==="analyze"&&value.kind==="result"&&Reflect.ownKeys(value).length===4&&value.captureId===body.captureId&&isFiveFactorObservation(value.factors)){finish(null,value);return;}
          throw Error();
        }catch{finish("model_error");}
      };
      owned.onerror=()=>finish("model_error");signal.addEventListener("abort",cancel,{once:true});timerHandle.handle=timer.set(()=>finish("resource_limit"),timeout);
      if(signal.aborted){cancel();return;}
      try{owned.postMessage({kind,id,...body},transfer);}catch{finish("model_error");}
    });
  }
  async function cachePort():Promise<Pick<Cache,"match"|"put"|"delete">|null>{
    if(options.cache!==undefined)return options.cache;
    try{return typeof caches==="undefined"?null:await caches.open("rhv-study-model-assets-v1");}catch{return null;}
  }
  async function read(url:string,limit:number,signal:AbortSignal):Promise<ArrayBuffer>{
    const response=await fetcher(url,{method:"GET",credentials:"omit",redirect:"error",cache:"no-store",signal});
    if(!response.ok||response.type==="opaque"||response.redirected)throw Error("model_error");
    return boundedBody(response,limit,signal);
  }
  async function prepareWork(epoch:number,signal:AbortSignal):Promise<boolean>{
    if(!current(epoch,signal))return false;
    let deadline:unknown=null;let detach:()=>void=()=>undefined;
    // A finite 10s transport admission cap applies before the manifest's explicit preparation budget is known.
    const timed=new AbortController();const cancel=()=>timed.abort();signal.addEventListener("abort",cancel,{once:true});
    const transportDeadline=timer.set(()=>timed.abort(),10000);
    const cancelled=new Promise<never>((_,reject)=>{const failed=()=>reject(Error(signal.aborted?"cancelled":"resource_limit"));timed.signal.addEventListener("abort",failed,{once:true});detach=()=>timed.signal.removeEventListener("abort",failed);if(timed.signal.aborted)failed();});
    void cancelled.catch(()=>undefined);
    try{
      if(!manifestUrl)throw Error("model_unconfigured");
      const address=validateStudyModelUrl(manifestUrl,origin);
      const raw=await Promise.race([read(address,65536,timed.signal),cancelled]);if(!current(epoch,signal))return false;
      timer.clear(transportDeadline);
      const checked=validateStudentModelManifest(JSON.parse(new TextDecoder("utf-8",{fatal:true}).decode(raw)));
      manifest=checked;publish({phase:"preparing",model:checked.behavior,issue:null});if(!current(epoch,signal))return false;
      deadline=timer.set(()=>timed.abort(),checked.limits.prepareTimeoutMs);
      const load=async()=>{
        const cache=await cachePort();if(!current(epoch,timed.signal))throw Error("cancelled");
        const assets=options.loadAssets?await options.loadAssets(checked,timed.signal):Object.fromEntries(await Promise.all(assetKeys.map(async key=>{
          const asset=checked.assets[key],url=validateStudyModelUrl(asset.url,origin);
          let cached:Response|undefined;try{cached=await cache?.match(url);}catch{/* Cache unavailable; use pinned public asset. */}
          const bytes=cached?await boundedBody(cached,asset.byteLength,timed.signal):await read(url,asset.byteLength,timed.signal);
          if(!current(epoch,timed.signal))throw Error("cancelled");
          if(bytes.byteLength!==asset.byteLength||await digest(bytes)!==asset.sha256){try{await cache?.delete(url);}catch{/* Report corruption. */}throw Error("model_error");}
          if(!current(epoch,timed.signal))throw Error("cancelled");
          if(!cached){try{await cache?.put(url,new Response(bytes));}catch{/* Cache quota does not fabricate model load failure. */}}
          if(!current(epoch,timed.signal))throw Error("cancelled");return[key,bytes] as const;
        }))) as Record<ModelAssetKey,ArrayBuffer>;
        if(!current(epoch,timed.signal))throw Error("cancelled");
        worker=(options.workerFactory??(()=>new Worker(new URL("./behavior-worker.ts",import.meta.url),{type:"module"}) as unknown as BehaviorWorkerPort))();
        if(!current(epoch,timed.signal)){terminate();throw Error("cancelled");}
        await request("prepare",{manifest:checked,assets},checked.limits.prepareTimeoutMs,timed.signal,Object.values(assets));
        if(!current(epoch,timed.signal))throw Error("cancelled");
      };
      await Promise.race([load(),cancelled]);if(!current(epoch,signal))return false;
      publish({phase:"ready",model:checked.behavior,issue:null});return current(epoch,signal)&&state.phase==="ready";
    }catch(error){const issue=issueOf(error);timed.abort();if(current(epoch,signal)){terminate();publish({phase:"error",model:state.model,issue});}return false;
    }finally{timer.clear(transportDeadline);if(deadline!==null)timer.clear(deadline);detach();signal.removeEventListener("abort",cancel);}
  }
  const prepare=(signal?:AbortSignal):Promise<boolean>=>{
    if(destroyed||stopping||signal?.aborted)return Promise.resolve(false);if(preparing)return preparing;if(state.phase==="ready")return Promise.resolve(true);
    const epoch=++generation,owned=new AbortController();abort=owned;const cancel=()=>{owned.abort();if(generation===epoch)stop();};signal?.addEventListener("abort",cancel,{once:true});
    const task=Promise.resolve().then(()=>prepareWork(epoch,owned.signal)).finally(()=>{signal?.removeEventListener("abort",cancel);if(preparing===task){preparing=null;abort=null;}});
    preparing=task;publish({phase:"preparing",model:state.model,issue:null});return task;
  };
  async function analyze(captureId:string,image:Blob,signal:AbortSignal):Promise<BehaviorModelResult>{
    const model=state.model;
    if(!model)throw Error(destroyed||stopping?"cancelled":"model_unconfigured");
    const failed=(reason:ObservationFailureReason):BehaviorModelResult=>Object.freeze({captureId,status:"failed",model,reason});
    if(destroyed||stopping||signal.aborted)return failed("cancelled");if(analyzing)return failed("resource_limit");if(state.phase!=="ready"||!manifest||!worker)return failed("model_unavailable");
    if(typeof captureId!=="string"||!/^[A-Za-z0-9._:-]{1,128}$/.test(captureId)||!(image instanceof Blob)||!["image/jpeg","image/png","image/webp"].includes(image.type)||image.size<1)return failed("unsupported_input");
    if(image.size>manifest.limits.maxImageBytes)return failed("resource_limit");
    analyzing=true;const epoch=generation,owned=new AbortController();abort=owned;const cancel=()=>owned.abort();signal.addEventListener("abort",cancel,{once:true});
    try{
      const raw=await request("analyze",{captureId,image},manifest.limits.inferenceTimeoutMs,owned.signal) as {factors:FiveFactorObservation};
      if(!current(epoch,owned.signal))return failed("cancelled");
      return captureJsonSnapshot({captureId,status:"success",model,factors:raw.factors}) as BehaviorModelResult;
    }catch(error){const issue=issueOf(error);if(current(epoch)){terminate();publish({phase:"error",model,issue});}return failed(issue==="model_unconfigured"?"model_unavailable":issue);}
    finally{signal.removeEventListener("abort",cancel);if(generation===epoch){analyzing=false;if(abort===owned)abort=null;}}
  }
  return{getSnapshot:()=>state,subscribe(fn){listeners.add(fn);return()=>listeners.delete(fn);},prepare,analyze,stop,
    destroy(){
      if(destroyed)return;
      // A dispose callback cannot restart preparation while workers are being torn down.
      destroyed=true;cancelWork();state=Object.freeze({phase:"destroyed",model:state.model,issue:null});listeners.clear();
    }};
}
