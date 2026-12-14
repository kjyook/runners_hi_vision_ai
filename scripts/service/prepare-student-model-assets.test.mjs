import { Buffer } from "node:buffer";
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import { createHash } from "node:crypto";
import { fileURLToPath } from "node:url";
import { parseStudentModelAssetArgs, prepareStudentModelAssets, installVerifiedModelFile } from "./prepare-student-model-assets.mjs";
import { behaviorV15PolicyJson, behaviorV15Model } from "../../frontend/src/capture/behavior-v15-policy.ts";

const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),"../..");
const policy=JSON.parse(behaviorV15PolicyJson);
const hash=value=>createHash("sha256").update(value).digest("hex");
const baseArgs=["--source-root",root,"--output",path.join(root,"frontend/public/study-models"),"--max-image-bytes","8000000","--max-image-pixels","16777216","--prepare-timeout-ms","60000","--inference-timeout-ms","5000"];
async function fixture(t){
 const base=await fs.realpath(await fs.mkdtemp(path.join(os.tmpdir(),"student-model-assets-")));
 t.after(()=>fs.rm(base,{recursive:true,force:true}));
 const workspace=path.join(base,"workspace"),source=path.join(base,"source"),output=path.join(workspace,"frontend/public/study-models");
 await fs.mkdir(workspace);await fs.mkdir(source);
 return{base,workspace,source,output,options:{sourceRoot:source,output,manifestVersion:"test-research-v1",limits:{maxImageBytes:8000000,maxImagePixels:16777216,prepareTimeoutMs:60000,inferenceTimeoutMs:5000}}};
}
async function seedSources(f){
 for(const relative of Object.keys(policy.sources)){
  const target=path.join(f.source,relative);await fs.mkdir(path.dirname(target),{recursive:true});await fs.copyFile(path.join(root,relative),target);
 }
}
async function noOutput(f){await assert.rejects(fs.lstat(f.output),error=>error.code==="ENOENT");}

test("CLI requires explicit budgets, rejects duplicates and unknown flags without implicit execution",()=>{
 const parsed=parseStudentModelAssetArgs(baseArgs);assert.equal(parsed.limits.maxImageBytes,8000000);assert.equal(parsed.manifestVersion,"behavior-v15-local-research-v1");assert.equal(Object.isFrozen(parsed.limits),true);
 for(const args of [[],baseArgs.slice(0,-2),[...baseArgs,"--source-root",root],[...baseArgs,"--unknown","1"],[...baseArgs,"toString","private"],[...baseArgs,"__proto__","private"],baseArgs.slice(0,-1),[...baseArgs.slice(0,-1),"0"],[...baseArgs.slice(0,-1),"2147483648"],[...baseArgs,"--manifest-version","bad\n"]])
  assert.throws(()=>parseStudentModelAssetArgs(args),/^Error: invalid_asset_arguments$/);
});
test("CLI numeric fields reject coercions, unsafe counters and credentials-like private values",()=>{
 for(const value of ["1.5","1e3","Infinity","-1","01","9007199254740992","--missing","private-secret"]){
  assert.throws(()=>parseStudentModelAssetArgs([...baseArgs.slice(0,-1),value]),/^Error: invalid_asset_arguments$/);
 }
 assert.throws(()=>parseStudentModelAssetArgs(["--source-root","relative",...baseArgs.slice(2)]),/^Error: invalid_asset_arguments$/);
});
test("fixed policy provenance binds exact retained config and seven source hashes",()=>{
 assert.equal(hash(Buffer.from(behaviorV15PolicyJson)),behaviorV15Model.decisionPolicyHash);assert.equal(Object.keys(policy.sources).length,7);assert.equal(policy.modelId,behaviorV15Model.modelId);
});
test("pack refuses an output outside the designated workspace public folder before source access",async t=>{
 const f=await fixture(t);
 for(const output of [f.base,path.join(f.workspace,"study-models"),path.join(f.workspace,"frontend/public/study-models-elsewhere")])
  await assert.rejects(prepareStudentModelAssets({...f.options,output},{workspaceRoot:f.workspace}),/^Error: unsafe_asset_output$/);
 await noOutput(f);
});
test("pack rejects malformed option descriptors and retains finite sanitized failures",async t=>{
 const f=await fixture(t);let reads=0;
 const privateLimits={...f.options.limits};Object.defineProperty(privateLimits,"maxImageBytes",{enumerable:true,get(){reads++;throw Error("private-path-canary");}});
 for(const options of [{...f.options,limits:privateLimits},{...f.options,extra:"private-path-canary"},{...f.options,limits:{...f.options.limits,maxImageBytes:0}}])
  await assert.rejects(prepareStudentModelAssets(options,{workspaceRoot:f.workspace}),error=>error.message==="invalid_asset_arguments");
 assert.equal(reads,0);await noOutput(f);
});
test("tampered retained decision source prevents any output or artifact installation",async t=>{
 const f=await fixture(t);await seedSources(f);await fs.appendFile(path.join(f.source,Object.keys(policy.sources)[0]),"\n// modified\n");
 await assert.rejects(prepareStudentModelAssets(f.options,{workspaceRoot:f.workspace}),/^Error: invalid_asset_policy$/);await noOutput(f);
});
test("source artifact wrong size is rejected before creating the public output",async t=>{
 const f=await fixture(t);await seedSources(f);const model=path.join(f.source,".local/vision-classifiers-v15/training/run1/v15-selected.onnx");await fs.mkdir(path.dirname(model),{recursive:true});await fs.writeFile(model,"invalid");
 await assert.rejects(prepareStudentModelAssets(f.options,{workspaceRoot:f.workspace}),/^Error: invalid_asset_source$/);await noOutput(f);
});
test("a present but changed vendor copy cannot silently diverge from decision provenance",async t=>{
 const f=await fixture(t);await seedSources(f);const relative=Object.keys(policy.sources)[0];const vendor=path.join(f.workspace,"frontend/src/capture/model-vendor",relative.slice("experiments/".length));await fs.mkdir(path.dirname(vendor),{recursive:true});await fs.writeFile(vendor,"private-canary");
 await assert.rejects(prepareStudentModelAssets(f.options,{workspaceRoot:f.workspace}),/^Error: invalid_asset_policy$/);await noOutput(f);
});
test("symlinked output directory or ancestor is refused without following it",async t=>{
 const f=await fixture(t);const external=path.join(f.base,"external");await fs.mkdir(external);await fs.mkdir(path.join(f.workspace,"frontend"));await fs.symlink(external,path.join(f.workspace,"frontend/public"));
 await assert.rejects(prepareStudentModelAssets(f.options,{workspaceRoot:f.workspace}),/^Error: unsafe_asset_directory$/);assert.deepEqual(await fs.readdir(external),[]);
});
test("source symlink never imports bytes from an arbitrary local target",async t=>{
 const f=await fixture(t);await seedSources(f);const relative=Object.keys(policy.sources)[0],target=path.join(f.source,relative);await fs.unlink(target);await fs.symlink(path.join(root,relative),target);
 await assert.rejects(prepareStudentModelAssets(f.options,{workspaceRoot:f.workspace}),error=>["asset_packaging_failed","unsafe_asset_directory"].includes(error.message));await noOutput(f);
});
test("atomic verified install is idempotent and does not overwrite a conflicting entry",async t=>{
 const f=await fixture(t);await fs.mkdir(f.output,{recursive:true});const bytes=Buffer.from("synthetic-model-asset"),sha=hash(bytes),name=`${sha}-asset.bin`;
 assert.equal(await installVerifiedModelFile(f.output,name,bytes,sha),"installed");assert.equal(await installVerifiedModelFile(f.output,name,bytes,sha),"reused");assert.deepEqual(await fs.readFile(path.join(f.output,name)),bytes);
 await fs.writeFile(path.join(f.output,name),"manual-change");await assert.rejects(installVerifiedModelFile(f.output,name,bytes,sha),/^Error: asset_output_conflict$/);assert.equal(await fs.readFile(path.join(f.output,name),"utf8"),"manual-change");assert.equal((await fs.readdir(f.output)).some(x=>x.startsWith(".asset-")),false);
});
test("atomic install refuses destination symlinks and malformed content-addressed identities",async t=>{
 const f=await fixture(t);await fs.mkdir(f.output,{recursive:true});const bytes=Buffer.from("synthetic"),sha=hash(bytes),name=`${sha}-asset.bin`,external=path.join(f.base,"external-file");await fs.writeFile(external,"untouched");await fs.symlink(external,path.join(f.output,name));
 await assert.rejects(installVerifiedModelFile(f.output,name,bytes,sha),/^Error: asset_output_conflict$/);assert.equal(await fs.readFile(external,"utf8"),"untouched");
 for(const [badName,badHash] of [["../escape",sha],[`${"0".repeat(64)}-asset.bin`,sha],[name,"0".repeat(64)]])
  await assert.rejects(installVerifiedModelFile(f.output,badName,bytes,badHash),/^Error: invalid_asset_install$/);
 assert.equal((await fs.readdir(f.output)).some(x=>x.startsWith(".asset-")),false);
});
test("concurrent verified installers reuse one immutable target and remove all temporary files",async t=>{
 const f=await fixture(t);await fs.mkdir(f.output,{recursive:true});const bytes=Buffer.from("same-synthetic-content"),sha=hash(bytes),name=`${sha}-asset.bin`;
 const result=await Promise.all([installVerifiedModelFile(f.output,name,bytes,sha),installVerifiedModelFile(f.output,name,bytes,sha)]);
 assert.deepEqual(result.sort(),["installed","reused"]);assert.deepEqual(await fs.readdir(f.output),[name]);
});
test("invalid bytes never publish a named asset or a partial temporary file",async t=>{
 const f=await fixture(t);await fs.mkdir(f.output,{recursive:true});const sha=hash(Buffer.from("expected"));
 await assert.rejects(installVerifiedModelFile(f.output,`${sha}-asset.bin`,Buffer.from("unexpected"),sha),/^Error: invalid_asset_install$/);assert.deepEqual(await fs.readdir(f.output),[]);
});

test("native install failure after temporary write leaves no published or partial file",async t=>{
 const f=await fixture(t);await fs.mkdir(f.output,{recursive:true});const bytes=Buffer.from("synthetic-native-failure"),sha=hash(bytes),name=`${sha}-asset.bin`;
 t.mock.method(fs,"link",async()=>{throw Object.assign(new Error("private-native-detail"),{code:"EIO"});});
 await assert.rejects(installVerifiedModelFile(f.output,name,bytes,sha),/^Error: asset_output_conflict$/);
 assert.deepEqual(await fs.readdir(f.output),[]);
});

test("desk margin requires the explicit pinned policy and rejects arbitrary thresholds", async t => {
  const flag = "--decision-policy";
  assert.equal(parseStudentModelAssetArgs([...baseArgs,flag,"desk-margin-v2"]).decisionPolicy,"desk-margin-v2");
  assert.throws(()=>parseStudentModelAssetArgs([...baseArgs,flag,"0.7"]), /invalid_asset_arguments/);
  const f = await fixture(t);
  await assert.rejects(prepareStudentModelAssets({...f.options,decisionPolicy:"unknown"},{workspaceRoot:f.workspace}), /invalid_asset_arguments/);
  await noOutput(f);
});
