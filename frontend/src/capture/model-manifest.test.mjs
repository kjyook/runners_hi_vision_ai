import test from "node:test";
import assert from "node:assert/strict";
import {validateStudentModelManifest,validateStudyModelUrl,isStudyModelPath} from "./model-manifest.ts";
import {behaviorV15Model,behaviorV15AssetPins} from "./behavior-v15-policy.ts";
const {structuredClone}=globalThis;
export function manifest(){return{schemaVersion:1,manifestVersion:"local-research-v1",researchOnly:true,behavior:{...behaviorV15Model},provider:"wasm",
 assets:Object.fromEntries(Object.entries(behaviorV15AssetPins).map(([key,pin])=>[key,{url:`/study-models/${key}`, ...pin}])),limits:{maxImageBytes:1000000,maxImagePixels:10000000,prepareTimeoutMs:2000,inferenceTimeoutMs:1000},focus:{status:"unavailable",reason:"model_unavailable"}};}
test("manifest pins exact research model/runtime/policy and takes detached immutable snapshot",()=>{
 const raw=manifest(),value=validateStudentModelManifest(raw);raw.limits.maxImageBytes=1;assert.equal(value.limits.maxImageBytes,1000000);assert.equal(Object.isFrozen(value.assets.model),true);assert.equal(Object.isFrozen(raw),false);
 assert.equal(value.behavior.decisionPolicyHash,behaviorV15Model.decisionPolicyHash);assert.equal(value.focus.status,"unavailable");
});
test("unselected B, alternate policy/runtime, missing explicit limits or hidden private fields are rejected",()=>{
 const mutations=[v=>{v.focus.status="success";},v=>{v.behavior.modelArtifactSha256="0".repeat(64);},v=>{v.behavior.decisionPolicyHash="0".repeat(64);},v=>{v.provider="webgpu";},v=>{v.researchOnly=false;},v=>{delete v.limits.maxImageBytes;},v=>{v.limits.maxImagePixels=0;},v=>{v.limits.prepareTimeoutMs=2147483648;},v=>{v.manifestVersion="valid\n";},v=>{v.assets.model.byteLength++;},v=>{v.assets.runtimeLoader.sha256="0".repeat(64);},v=>{Object.defineProperty(v,"localPath",{value:"private-canary"});},v=>{v.assets.model.url=v.assets.runtimeModule.url;}];
 for(const mutate of mutations){const raw=manifest();mutate(raw);assert.throws(()=>validateStudentModelManifest(raw),error=>error.message==="invalid_model_manifest"&&!error.message.includes("private"));}
});
test("paths never admit network alternatives, traversal, encoded paths, credentials or query strings",()=>{
 for(const path of ["/study-models/a/../model","/study-models/./model","/study-models//model","/study-models/%2e%2e/key","/study-models/model?key=1","/study-models/model#x","//evil.test/study-models/x","/study-models/secret\\path","/other/model"]){const raw=manifest();raw.assets.model.url=path;assert.throws(()=>validateStudentModelManifest(raw));assert.equal(isStudyModelPath(path),false);}
 for(const value of ["https://evil.test/study-models/a","https://user:pass@app.test/study-models/a","/study-models/a/../b","/study-models/%61"]){assert.throws(()=>validateStudyModelUrl(value,"https://app.test"));}
 assert.equal(validateStudyModelUrl("/study-models/a.onnx","https://app.test"),"https://app.test/study-models/a.onnx");assert.equal(validateStudyModelUrl("https://app.test/study-models/a","https://app.test"),"https://app.test/study-models/a");
});
test("accessors cycles symbols and nonJSON never disappear through serialization",()=>{
 let invoked=false;const accessor=manifest();Object.defineProperty(accessor.assets.model,"url",{enumerable:true,get(){invoked=true;return "/study-models/model";}});assert.throws(()=>validateStudentModelManifest(accessor),/invalid_model_manifest/);assert.equal(invoked,false);
 const cyclic=manifest();cyclic.focus=cyclic;assert.throws(()=>validateStudentModelManifest(cyclic));const symbol=manifest();symbol[Symbol("secret")]=1;assert.throws(()=>validateStudentModelManifest(symbol));
 const raw=manifest();raw.limits.maxImageBytes=NaN;assert.throws(()=>validateStudentModelManifest(raw));assert.deepEqual(structuredClone(manifest()).behavior,behaviorV15Model);
});
