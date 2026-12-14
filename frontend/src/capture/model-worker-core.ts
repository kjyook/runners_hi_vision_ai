import { behaviorImageDimensions } from "./model-image.ts";
import { behaviorRaster, behaviorFactors } from "./model-math.ts";
import { decisionPolicyJson } from "./desk-resting-policy.ts";
import { behaviorV15PolicyJson, behaviorV15Model } from "./behavior-v15-policy.ts";
import { validateStudentModelManifest, type StudentModelManifest, type ModelAssetKey } from "./model-manifest.ts";

export interface OrtTensor { readonly type: string; readonly dims: readonly number[]; readonly data: Float32Array; dispose(): void }
export interface OrtSession { readonly inputNames: readonly string[]; readonly outputNames: readonly string[]; run(feeds: Record<string,OrtTensor>): Promise<Record<string,OrtTensor>>; release(): Promise<void> }
export interface BehaviorOrt { env: {wasm: {numThreads:number;proxy:boolean;wasmPaths: {mjs:string;wasm:string}}}; Tensor: new (type:"float32", data: Float32Array, dims: number[]) => OrtTensor; InferenceSession: {create(bytes:ArrayBuffer,options:{executionProviders:string[]}):Promise<OrtSession>} }
export interface DecodedBehaviorRaster { readonly rgba: Uint8ClampedArray; readonly width:number; readonly height:number; close():void }
export interface BehaviorWorkerPorts {
  readonly post: (value: unknown) => void;
  readonly loadRuntime?: (assets: Record<ModelAssetKey, ArrayBuffer>,urls:string[]) => Promise<BehaviorOrt>;
  readonly decode?: (image:Blob,maxPixels:number) => Promise<DecodedBehaviorRaster>;
}
const hash = async (bytes: ArrayBuffer) => Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",bytes)),x=>x.toString(16).padStart(2,"0")).join("");
async function loadRuntime(assets:Record<ModelAssetKey,ArrayBuffer>,urls:string[]):Promise<BehaviorOrt> {
  const url=(key:ModelAssetKey,type:string)=>{const value=URL.createObjectURL(new Blob([assets[key]],{type}));urls.push(value);return value;};
  const moduleUrl=url("runtimeModule","text/javascript"),loader=url("runtimeLoader","text/javascript"),wasm=url("runtimeWasm","application/wasm");
  const ort: unknown=await import(/* @vite-ignore */ moduleUrl);
  if(!ort||typeof ort!=="object"||!("env" in ort)||!("Tensor" in ort)||!("InferenceSession" in ort))throw Error("model_error");
  const runtime=ort as BehaviorOrt;
  runtime.env.wasm.numThreads=1;runtime.env.wasm.proxy=false;runtime.env.wasm.wasmPaths={mjs:loader,wasm};return runtime;
}
async function decode(image:Blob,maxPixels:number):Promise<DecodedBehaviorRaster> {
  const dimensions=behaviorImageDimensions(new Uint8Array(await image.arrayBuffer()),image.type,maxPixels);
  const bitmap=await createImageBitmap(image,{imageOrientation:"from-image",premultiplyAlpha:"none",colorSpaceConversion:"default"});
  try {
    if(!Number.isSafeInteger(bitmap.width*bitmap.height)||bitmap.width<2||bitmap.height<1||bitmap.width*bitmap.height>maxPixels)throw Error("resource_limit");
    if(bitmap.width*bitmap.height!==dimensions.width*dimensions.height)throw Error("unsupported_input");
    const canvas=new OffscreenCanvas(bitmap.width,bitmap.height),context=canvas.getContext("2d",{willReadFrequently:true});
    if(!context)throw Error("unsupported_input");context.drawImage(bitmap,0,0);
    const rgba=context.getImageData(0,0,bitmap.width,bitmap.height).data;
    return{rgba,width:bitmap.width,height:bitmap.height,close(){canvas.width=0;canvas.height=0;}};
  }finally{bitmap.close();}
}
/** Single capture only. No dataset loop, server calls, credentials or student scope inside the worker. */
export function createBehaviorWorkerHandler(ports:BehaviorWorkerPorts):{receive(value:unknown):Promise<void>;dispose():Promise<void>} {
  let session:OrtSession|null=null,ort:BehaviorOrt|null=null,manifest:StudentModelManifest|null=null,busy=false,generation=0;
  const urls:string[]=[];
  const release=async()=>{const owned=session;session=null;ort=null;manifest=null;try{await owned?.release();}finally{for(const url of urls.splice(0))URL.revokeObjectURL(url);}};
  const dispose=async()=>{generation++;if(!busy)await release();};
  async function receive(value:unknown):Promise<void>{
    if(!value||typeof value!=="object")return;
    const message=value as Record<string,unknown>,id=message.id;
    if(typeof id!=="string"||!/^[A-Za-z0-9._:-]{1,128}$/.test(id))return;
    if(message.kind==="dispose"){await dispose();return;}
    if(busy){ports.post({kind:"error",id,reason:"resource_limit"});return;}
    busy=true;const run=++generation;let raster:DecodedBehaviorRaster|null=null;const tensors:OrtTensor[]=[];
    try{
      if(message.kind==="prepare"){
        await release();if(run!==generation)return;
        const checked=validateStudentModelManifest(message.manifest),assets=message.assets as Record<ModelAssetKey,ArrayBuffer>;
        if(await hash(new TextEncoder().encode(behaviorV15PolicyJson).buffer)!==behaviorV15Model.decisionPolicyHash)throw Error("model_error");
        const policyHash = checked.behavior.decisionPolicyHash;
        if (policyHash !== behaviorV15Model.decisionPolicyHash &&
            await hash(new TextEncoder().encode(decisionPolicyJson(policyHash)).buffer) !== policyHash) throw Error("model_error");
        for(const key of Object.keys(checked.assets) as ModelAssetKey[]){
          if(!(assets?.[key] instanceof ArrayBuffer)||assets[key].byteLength!==checked.assets[key].byteLength||await hash(assets[key])!==checked.assets[key].sha256)throw Error("model_error");
          if(run!==generation)return;
        }
        const runtime=await(ports.loadRuntime??loadRuntime)(assets,urls);if(run!==generation)return;
        runtime.env.wasm.numThreads=1;runtime.env.wasm.proxy=false;
        const created=await runtime.InferenceSession.create(assets.model,{executionProviders:["wasm"]});
        if(run!==generation){await created.release();return;}
        session=created;ort=runtime;manifest=checked;
        if(JSON.stringify(created.inputNames)!==JSON.stringify(["images","details"])||JSON.stringify(created.outputNames)!==JSON.stringify(["logits"]))throw Error("model_error");
        ports.post({kind:"prepared",id});
      }else if(message.kind==="analyze"){
        if(!session||!ort||!manifest)throw Error("model_unavailable");
        const captureId=message.captureId,image=message.image;
        if(typeof captureId!=="string"||!/^[A-Za-z0-9._:-]{1,128}$/.test(captureId)||!(image instanceof Blob)
          || !["image/jpeg","image/png","image/webp"].includes(image.type)||image.size<1)throw Error("unsupported_input");
        if(image.size>manifest.limits.maxImageBytes)throw Error("resource_limit");
        raster=await(ports.decode??decode)(image,manifest.limits.maxImagePixels);if(run!==generation)return;
        if(raster.width*raster.height>manifest.limits.maxImagePixels)throw Error("resource_limit");
        const inputs=behaviorRaster(raster.rgba,raster.width,raster.height);
        const images=new ort.Tensor("float32",inputs.images,[1,3,224,224]);tensors.push(images);
        const details=new ort.Tensor("float32",inputs.details,[1,3,224,224]);tensors.push(details);
        const output=await session.run({images,details});tensors.push(...Object.values(output));if(run!==generation)return;
        if(Object.keys(output).length!==1||!output.logits||output.logits.type!=="float32"||JSON.stringify(output.logits.dims)!=="[1,68]"
          ||!(output.logits.data instanceof Float32Array))throw Error("model_error");
        ports.post({kind:"result",id,captureId,factors:behaviorFactors(output.logits.data, manifest.behavior.decisionPolicyHash)});
      }else throw Error("unsupported_input");
    }catch(error){
      if(run===generation){const reason=error instanceof Error&&["resource_limit","unsupported_input","model_unavailable"].includes(error.message)?error.message:"model_error";
        try{await release();}catch{/* Main thread terminates failed workers. */}ports.post({kind:"error",id,reason});}
    }finally{for(const tensor of new Set(tensors)){try{tensor.dispose();}catch{/* Dispose the rest. */}}try{raster?.close();}catch{/* Continue session cleanup. */}if(run!==generation)await release();busy=false;}
  }
  return{receive,dispose};
}
