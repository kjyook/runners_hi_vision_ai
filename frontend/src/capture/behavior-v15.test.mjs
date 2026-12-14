import test from "node:test";
import assert from "node:assert/strict";
import {setImmediate} from "node:timers/promises";
import {createBrowserBehaviorModelRunner} from "./behavior-v15.ts";
import {deskMarginModel,decisionPolicyJson} from "./desk-resting-policy.ts";
import {validateStudentModelManifest} from "./model-manifest.ts";
import {behaviorImageDimensions} from "./model-image.ts";
import {behaviorFactors,behaviorRaster} from "./model-math.ts";
import {behaviorV15Model,behaviorV15PolicyJson,behaviorV15AssetPins} from "./behavior-v15-policy.ts";
function manifest(){return{schemaVersion:1,manifestVersion:"local-research-v1",researchOnly:true,behavior:{...behaviorV15Model},provider:"wasm",assets:Object.fromEntries(Object.entries(behaviorV15AssetPins).map(([key,pin])=>[key,{url:`/study-models/${key}`, ...pin}])),limits:{maxImageBytes:1000000,maxImagePixels:10000000,prepareTimeoutMs:2000,inferenceTimeoutMs:1000},focus:{status:"unavailable",reason:"model_unavailable"}};}
const {Response,Blob,AbortController,TextEncoder,structuredClone,crypto,ArrayBuffer,Uint8Array,DataView}=globalThis;
const deferred=()=>{let resolve;const promise=new Promise(r=>{resolve=r;});return{promise,resolve};};
const turn=()=>setImmediate();
function fixture(overrides={}){
 const calls={fetch:[],workers:[],posts:[],terminated:0,loads:0};const timers=new Map();let seq=0;
 const factory=()=>{const worker={onmessage:null,onerror:null,postMessage(message){calls.posts.push(message);queueMicrotask(()=>{if(message.kind==="prepare")worker.onmessage?.({data:{kind:"prepared",id:message.id}});else worker.onmessage?.({data:{kind:"result",id:message.id,captureId:message.captureId,factors:behaviorFactors(new Array(68).fill(0))}});});},terminate(){calls.terminated++;}};calls.workers.push(worker);return worker;};
 const options={manifestUrl:"/study-models/manifest.json",origin:"https://app.test",cache:null,fetch:async(url,options)=>{calls.fetch.push({url,options});return new Response(JSON.stringify(manifest()));},loadAssets:async()=>{calls.loads++;return{model:new ArrayBuffer(0),runtimeModule:new ArrayBuffer(0),runtimeLoader:new ArrayBuffer(0),runtimeWasm:new ArrayBuffer(0)};},workerFactory:factory,timer:{set:(fn,ms)=>{const id=++seq;timers.set(id,{fn,ms});return id;},clear:id=>timers.delete(id)},...overrides};
 const runner=createBrowserBehaviorModelRunner(options);return{runner,calls,timers,options};
}
const {queueMicrotask}=globalThis;
test("constructor without manifest is inert and missing configuration never fabricates ready or provenance",async()=>{
 let requests=0;const runner=createBrowserBehaviorModelRunner({manifestUrl:null,fetch:async()=>{requests++;throw Error();}});assert.equal(requests,0);assert.equal(runner.getSnapshot().model,null);assert.equal(await runner.prepare(),false);assert.equal(requests,0);assert.equal(runner.getSnapshot().issue,"model_unconfigured");await assert.rejects(runner.analyze("capture",new Blob(["x"]),new AbortController().signal),/model_unconfigured/);runner.destroy();
});
test("explicit preparation and same immutable Blob route use pinned model and dispose owned worker",async()=>{
 const f=fixture();assert.equal(f.calls.fetch.length,0);assert.equal(f.calls.workers.length,0);assert.equal(await f.runner.prepare(),true);assert.deepEqual(f.runner.getSnapshot().model,behaviorV15Model);assert.equal(f.calls.fetch[0].options.credentials,"omit");
 const image=new Blob(["fixture"],{type:"image/jpeg"}),result=await f.runner.analyze("capture",image,new AbortController().signal);assert.equal(result.status,"success");assert.equal(f.calls.posts.at(-1).image,image);assert.equal(result.captureId,"capture");assert.equal(Object.keys(result.factors).length,5);assert.equal(f.timers.size,0);f.runner.destroy();assert.equal(f.calls.terminated,1);
});
test("preparation installs ownership before reentrant subscribers and shares one flight",async()=>{
 const f=fixture();let nested;f.runner.subscribe(()=>{if(f.runner.getSnapshot().phase==="preparing")nested=f.runner.prepare();});const task=f.runner.prepare();assert.equal(task,nested);assert.equal(await task,true);assert.equal(f.calls.workers.length,1);f.runner.destroy();
});
test("stop during uncooperative manifest fetch resolves preparation and suppresses late worker creation",async()=>{
 const gate=deferred(),f=fixture({fetch:()=>gate.promise});const task=f.runner.prepare();await turn();f.runner.stop();await task;gate.resolve(new Response(JSON.stringify(manifest())));await turn();assert.equal(f.calls.workers.length,0);assert.equal(f.runner.getSnapshot().phase,"idle");assert.equal(f.timers.size,0);f.runner.destroy();
});
test("manifest timeout resolves even if fetch ignores AbortSignal",async()=>{
 const f=fixture({fetch:()=>new Promise(()=>{})}),task=f.runner.prepare();await turn();[...f.timers.values()].find(x=>x.ms===10000).fn();assert.equal(await task,false);assert.equal(f.runner.getSnapshot().issue,"resource_limit");assert.equal(f.timers.size,0);f.runner.destroy();
});
test("external prepare cancellation and late assets do not create a worker or leak timers",async()=>{
 const gate=deferred(),f=fixture({loadAssets:()=>gate.promise}),abort=new AbortController(),task=f.runner.prepare(abort.signal);await turn();abort.abort();assert.equal(await task,false);gate.resolve({});await turn();assert.equal(f.calls.workers.length,0);assert.equal(f.runner.getSnapshot().phase,"idle");assert.equal(f.timers.size,0);f.runner.destroy();
});
test("wrong capture or malformed worker response fails and terminates the owned worker",async()=>{
 const f=fixture();await f.runner.prepare();const worker=f.calls.workers[0];worker.postMessage=message=>queueMicrotask(()=>worker.onmessage?.({data:{kind:"result",id:message.id,captureId:"foreign",factors:{}}}));
 const result=await f.runner.analyze("capture",new Blob(["x"],{type:"image/png"}),new AbortController().signal);assert.equal(result.status,"failed");assert.equal(result.reason,"model_error");assert.equal(f.calls.terminated,1);assert.equal(JSON.stringify(f.runner.getSnapshot()).includes("foreign"),false);f.runner.destroy();
});
test("inference timeout terminates uncooperative worker and stop fences late reply",async()=>{
 const f=fixture();await f.runner.prepare();f.calls.workers[0].postMessage=()=>{};const task=f.runner.analyze("capture",new Blob(["x"],{type:"image/png"}),new AbortController().signal);[...f.timers.values()].find(x=>x.ms===1000).fn();assert.equal((await task).reason,"resource_limit");assert.equal(f.calls.terminated,1);assert.equal(f.timers.size,0);f.runner.destroy();
});
test("one inference at a time; abort never promotes another result",async()=>{
 const f=fixture();await f.runner.prepare();let message;const worker=f.calls.workers[0];worker.postMessage=value=>{message=value;};const abort=new AbortController(),image=new Blob(["x"],{type:"image/png"});const first=f.runner.analyze("one",image,abort.signal);assert.equal((await f.runner.analyze("two",image,new AbortController().signal)).reason,"resource_limit");abort.abort();assert.equal((await first).reason,"cancelled");assert.equal(worker.onmessage,null);assert.ok(message);f.runner.destroy();
});
test("default asset loader refuses wrong-sized or corrupt cached data before worker use",async()=>{
 const f=fixture({loadAssets:undefined,fetch:async url=>new Response(JSON.stringify(url.endsWith("manifest.json")?manifest():{}))});assert.equal(await f.runner.prepare(),false);assert.equal(f.calls.workers.length,0);assert.equal(f.runner.getSnapshot().model.modelId,"v15-spatial-repair");assert.equal(f.runner.getSnapshot().issue,"model_error");assert.equal(f.timers.size,0);f.runner.destroy();
});
test("policy raw bytes bind provenance and raster decisions preserve named service factors",async()=>{
 const hash=Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",new TextEncoder().encode(behaviorV15PolicyJson))),x=>x.toString(16).padStart(2,"0")).join("");assert.equal(hash,behaviorV15Model.decisionPolicyHash);
 const logits=new Array(68).fill(0);logits[0]=3;logits[1]=-4;logits[2]=5;assert.deepEqual(Object.keys(behaviorFactors(logits)),["person_visible","phone_interaction","head_down","reading_or_writing","desk_resting"]);
 for(const [width,height]of[[2,1],[9,16],[16,9]]){const rgba=Uint8ClampedArray.from({length:width*height*4},(_,i)=>i%256),raster=behaviorRaster(rgba,width,height);assert.equal(raster.images.length,3*224*224);assert.equal(raster.details.length,3*224*224);assert.ok(raster.images.every(Number.isFinite));}
 assert.throws(()=>behaviorFactors(new Array(67).fill(0)));assert.throws(()=>behaviorFactors([...new Array(67).fill(0),NaN]));assert.throws(()=>behaviorRaster(new Uint8Array(4),1,1));assert.equal(structuredClone(behaviorFactors(logits)).person_visible,"yes");
});

test("default cache integrity rejects same-length corruption without loading a native worker",async()=>{
 let removed=0;const f=fixture({loadAssets:undefined,fetch:async url=>url.endsWith("manifest.json")?new Response(JSON.stringify(manifest())):new Promise(()=>{}),cache:{match:async url=>url.endsWith("runtimeModule")?new Response(new Uint8Array(behaviorV15AssetPins.runtimeModule.byteLength)):undefined,put:async()=>{},delete:async()=>{removed++;return true;}}});
 assert.equal(await f.runner.prepare(),false);assert.equal(f.runner.getSnapshot().issue,"model_error");assert.equal(removed,1);assert.equal(f.calls.workers.length,0);assert.equal(f.timers.size,0);f.runner.destroy();
});
test("stop before preparation microtask performs no network and worker factory failure preserves truthful provenance",async()=>{
 const f=fixture(),task=f.runner.prepare();f.runner.stop();assert.equal(await task,false);assert.equal(f.calls.fetch.length,0);assert.equal(f.timers.size,0);f.runner.destroy();
 const g=fixture({workerFactory(){throw Error("/private/native-details");}});assert.equal(await g.runner.prepare(),false);assert.equal(g.runner.getSnapshot().issue,"model_error");assert.deepEqual(g.runner.getSnapshot().model,behaviorV15Model);assert.equal(JSON.stringify(g.runner.getSnapshot()).includes("private"),false);g.runner.destroy();
});
test("malformed manifest cannot fetch model assets or retain response secrets",async()=>{
 const f=fixture({fetch:async()=>new Response(JSON.stringify({...manifest(),localPath:"private-canary"}))});assert.equal(await f.runner.prepare(),false);assert.equal(f.calls.loads,0);assert.equal(f.calls.workers.length,0);assert.equal(f.runner.getSnapshot().model,null);assert.equal(f.timers.size,0);f.runner.destroy();
});

test("PNG JPEG and WebP headers bound pixel allocation before a native decoder is called",()=>{
 const png=new Uint8Array(33);png.set([137,80,78,71,13,10,26,10]);const pv=new DataView(png.buffer);pv.setUint32(8,13);png.set([73,72,68,82],12);pv.setUint32(16,640);pv.setUint32(20,480);
 assert.deepEqual(behaviorImageDimensions(png,"image/png",640*480),{width:640,height:480});assert.throws(()=>behaviorImageDimensions(png,"image/png",640*480-1),/resource_limit/);
 const jpeg=Uint8Array.from([255,216,255,192,0,11,8,1,224,2,128,1,1,17,0]);assert.deepEqual(behaviorImageDimensions(jpeg,"image/jpeg",640*480),{width:640,height:480});
 assert.throws(()=>behaviorImageDimensions(jpeg.subarray(0,12),"image/jpeg",1e7),/unsupported_input/);
 const webp=new Uint8Array(26);webp.set([82,73,70,70],0);const wv=new DataView(webp.buffer);wv.setUint32(4,18,true);webp.set([87,69,66,80,86,80,56,76],8);wv.setUint32(16,5,true);webp[20]=47;wv.setUint32(21,(479<<14)|639,true);
 assert.deepEqual(behaviorImageDimensions(webp,"image/webp",640*480),{width:640,height:480});assert.throws(()=>behaviorImageDimensions(webp,"image/webp",1000),/resource_limit/);
 for(const mime of ["image/png","image/jpeg","image/webp","image/gif"]){assert.throws(()=>behaviorImageDimensions(new Uint8Array(0),mime,1000),/unsupported_input/);}
});

test("stop subscriber reentry publishes cancellation once and repeated stop is inert",()=>{
 const f=fixture();let notices=0;f.runner.subscribe(()=>{if(f.runner.getSnapshot().phase==="idle"){notices++;f.runner.stop();}});
 f.runner.stop();f.runner.stop();assert.equal(notices,1);assert.equal(f.calls.fetch.length,0);assert.equal(f.calls.workers.length,0);f.runner.destroy();
});
test("stop callbacks cannot restart prepare or analyze before teardown finishes",async()=>{
 const f=fixture();await f.runner.prepare();let restart,analysis,notices=0;
 f.runner.subscribe(()=>{if(f.runner.getSnapshot().phase==="idle"){notices++;restart=f.runner.prepare();analysis=f.runner.analyze("capture",new Blob(["x"],{type:"image/png"}),new AbortController().signal);}});
 const fetched=f.calls.fetch.length;f.runner.stop();assert.equal(await restart,false);assert.equal((await analysis).reason,"cancelled");assert.equal(notices,1);assert.equal(f.calls.fetch.length,fetched);assert.equal(f.calls.terminated,1);assert.equal(f.timers.size,0);
 assert.equal(await f.runner.prepare(),true);assert.equal(f.calls.workers.length,2);f.runner.destroy();
});
test("destroy closes authority before resource and idle callbacks can prepare again",async()=>{
 const f=fixture();await f.runner.prepare();let restarted,notices=0;const worker=f.calls.workers[0];
 worker.terminate=()=>{f.calls.terminated++;restarted=f.runner.prepare();};
 f.runner.subscribe(()=>{notices++;void f.runner.prepare();});const fetched=f.calls.fetch.length;
 f.runner.destroy();assert.equal(await restarted,false);await turn();assert.equal(f.runner.getSnapshot().phase,"destroyed");assert.equal(f.calls.fetch.length,fetched);assert.equal(f.calls.workers.length,1);assert.equal(f.calls.terminated,1);assert.equal(notices,0);assert.equal(f.timers.size,0);assert.equal(await f.runner.prepare(),false);
});

test("desk margin is separately pinned and cannot be selected by changing the manifest label", async () => {
  const hash = deskMarginModel.decisionPolicyHash;
  const policy = decisionPolicyJson(hash);
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(policy));
  assert.equal(Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, "0")).join(""), hash);
  assert.equal(JSON.parse(policy).parentPolicyHash, behaviorV15Model.decisionPolicyHash);
  assert.notEqual(hash, behaviorV15Model.decisionPolicyHash);
  const original = manifest();
  original.manifestVersion = "v15-desk-margin-v2";
  assert.deepEqual(validateStudentModelManifest(original).behavior, behaviorV15Model);
  assert.deepEqual(validateStudentModelManifest({...original,behavior: deskMarginModel}).behavior, deskMarginModel);
  assert.throws(() => decisionPolicyJson("0".repeat(64)));
  assert.throws(() => validateStudentModelManifest({...original,behavior: {...deskMarginModel,modelId:"other"}}));
});

test("only weak visible desk positives are deferred, including when writing is not detected", () => {
  const hash = deskMarginModel.decisionPolicyHash;
  for (const writing of [-2, 2]) {
    for (const [score, expected] of [[-1,"no"],[0,"unknown"],[0.75,"unknown"],[1.38,"unknown"],[1.39,"yes"],[7,"yes"]]) {
      const p = new Float32Array(68);
      p[3] = p[40] = writing;
      p[4] = p[19] = 5;
      p[47] = -1;
      p[53] = score - 4;
      const before = behaviorFactors(p);
      assert.equal(before.desk_resting, score < 0 ? "no" : "yes");
      assert.equal(before.reading_or_writing, writing > 0 ? "yes" : "no");
      assert.deepEqual(behaviorFactors(p,hash), {...before,desk_resting:expected});
      p[61] = -8;
      assert.equal(behaviorFactors(p,hash).desk_resting, "unknown");
    }
  }
});
