import fs from "node:fs";
import crypto from "node:crypto";
import { createRequire } from "node:module";
import { URL } from "node:url";
const require=createRequire(import.meta.url);
// Expectations come exclusively from the actual compiled TypeScript contract validators.
const api=require("../../packages/contracts/dist/service/evidence.js");
const validators={binding:api.validateEvidenceBinding,target:api.validateEvidenceTargetRef,requester:api.validateEvidenceRequesterScope,
 usage:api.validateEvidenceUsageRef,selection:api.validateEvidenceSelectionCommand,ack:api.validateEvidenceStorageAck,
 local:api.validateLocalEvidenceRef,request:api.validateEvidenceFetchRequest,asset:api.validateEvidenceAsset,cleanup:api.validateLocalCleanupRecord};
for(const [kind,fn]of Object.entries(validators))if(typeof fn!=="function")throw Error(`Missing actual TypeScript validator: ${kind}`);
const at="2026-11-04T03:00:00.000Z",later="2026-11-11T03:00:00.000Z";
const binding={facilityId:"facility",studentId:"student",captureId:"capture",deviceId:"device",evidenceId:"evidence",contentHash:"a".repeat(64)};
const target={kind:"report",reportId:"report",revision:1};
const requester={kind:"service_job",facilityId:"facility",studentId:"student",jobId:"job"};
const usage={purpose:"report_evidence",targetRef:target};
const selection={requestKey:"selection",binding,usage};
const ack={requestId:"request",assetId:"asset",contentHash:binding.contentHash,storedAt:at,serverExpiresAt:later};
const local={...binding,schemaVersion:1,capturedAt:at,captureTimeTrust:"unverified",retentionAnchor:{startedAt:at,basis:"device_storage",reason:"unverified_capture_time"},mimeType:"image/jpeg",byteSize:128,localState:"stored",localExpiresAt:later,lastConfirmedAt:at,retentionPolicyVersion:"local-v1"};
const request={schemaVersion:1,facilityId:"facility",studentId:"student",captureId:"capture",deviceId:"device",evidenceId:"evidence",requestId:"request",expectedHash:binding.contentHash,capturedAt:at,captureTimeTrust:"verified",mimeType:"image/jpeg",byteSize:128,...usage,requesterScope:requester,requestedAt:at,expiresAt:later,status:"requested",assetId:null};
const asset={...binding,schemaVersion:1,assetId:"asset",capturedAt:at,captureTimeTrust:"verified",byteSize:128,mimeType:"image/jpeg",storedAt:at,serverExpiresAt:later,serverRetentionPolicyVersion:"server-v1",storageStatus:"available",usageRefs:[usage]};
const cleanup={...binding,schemaVersion:1,cleanupId:"cleanup",state:"pending",requestedAt:at,startedAt:null,completedAt:null,lastError:null,retentionPolicyVersion:"local-v1"};
const bases={binding,target,requester,usage,selection,ack,local,request,asset,cleanup},cases=[];
const clone=value=>JSON.parse(JSON.stringify(value));
function add(kind,input,name=`${kind}-${cases.length}`){const jsonInput=clone(input);cases.push({name,kind,input:jsonInput,expected:validators[kind](jsonInput)});}
function change(kind,path,value){const v=clone(bases[kind]);let nested=v;for(const key of path.slice(0,-1))nested=nested[key];nested[path.at(-1)]=value;add(kind,v);}
function paths(value,prefix=[]){return Object.entries(value).flatMap(([key,item])=>[[...prefix,key],...(item&&typeof item==="object"?paths(item,[...prefix,key]):[])]);}
for(const[kind,base]of Object.entries(bases)){
 add(kind,base,`valid-${kind}`);
 for(const input of [null,[],"private",1,true,{}])add(kind,input);
 for(const path of paths(base)){
  const deleted=clone(base);let nested=deleted;for(const key of path.slice(0,-1))nested=nested[key];if(Array.isArray(nested))nested.splice(Number(path.at(-1)),1);else delete nested[path.at(-1)];add(kind,deleted);
  for(const value of [null,[],{},true,false,"","private\n",[nested[path.at(-1)]]])change(kind,path,value);
 }
 for(const path of [[],...paths(base).filter(path=>{let v=base;for(const key of path)v=v[key];return v&&typeof v==="object"&&!Array.isArray(v);})])for(const key of ["localPath","imageBytes","nonce","credential","__proto__"]){const v=clone(base);let nested=v;for(const part of path)nested=nested[part];Object.defineProperty(nested,key,{value:"private-canary",enumerable:true});add(kind,v);}
 for(const path of paths(base)){
  let v=base;for(const key of path)v=v[key];
  if(typeof v==="number")for(const n of [-9007199254740992,-1,-0,0,Number.MIN_VALUE,.5,1,1.5,9007199254740991,9007199254740992,1e100])change(kind,path,n);
  if(typeof v==="string")for(const text of ["a\n","a\r\n","a\u2028","a".repeat(128),"a".repeat(129),"a.b","-a","학생"])change(kind,path,text);
 }
}
for(const kind of ["local","request","asset"])for(const trust of ["verified","unverified","quarantined"]){
 const v=clone(bases[kind]);v.captureTimeTrust=trust;if(kind==="local")v.retentionAnchor={startedAt:at,basis:trust==="verified"?"verified_capture":"device_storage",reason:`${trust}_capture_time`};add(kind,v,`${kind}-trust-${trust}`);
}
for(const mime of ["image/jpeg","image/png","image/webp","image/jpg","image/jpeg\n"]){for(const kind of ["local","request","asset"])change(kind,["mimeType"],mime);}
for(const date of ["0000-01-01T00:00:00.000Z","9999-12-31T23:59:59.999Z","2026-02-30T00:00:00.000Z","2026-11-04T03:00:00Z","2026-11-04T12:00:00.000+09:00",at+"\n"]){for(const[kind,key]of [["local","capturedAt"],["request","requestedAt"],["asset","storedAt"],["cleanup","startedAt"],["ack","storedAt"]])change(kind,[key],date);}
for(const kind of ["local","request","asset","ack"])for(const expiry of [at,"2026-11-03T03:00:00.000Z","2026-11-04T03:00:00.001Z"]){change(kind,[kind==="local"?"localExpiresAt":kind==="request"?"expiresAt":"serverExpiresAt"],expiry);}
for(const status of ["requested","waiting_device","transferring","storing","ready","failed","expired"]){const v=clone(request);v.status=status;v.assetId=status==="ready"?"asset":null;add("request",v);}
for(const status of ["pending","storing","available","failed","expired","deleted"]){const v=clone(asset);v.storageStatus=status;v.storedAt=["available","expired","deleted"].includes(status)?at:null;add("asset",v);}
for(const state of ["pending","running","succeeded","failed"]){const v=clone(cleanup);v.state=state;v.startedAt=state==="pending"?null:at;v.completedAt=["succeeded","failed"].includes(state)?later:null;v.lastError=state==="failed"?"delete_failed":null;add("cleanup",v);}
for(const purpose of ["report_evidence","attention_evidence","teacher_evidence"])for(const targetRef of [target,{kind:"episode",episodeId:"episode",policyVersion:"policy-v1"}]){add("usage",{purpose,targetRef});const v=clone(request);v.purpose=purpose;v.targetRef=targetRef;v.requesterScope=purpose==="teacher_evidence"?{kind:"teacher",facilityId:"facility",studentId:"student",accountId:"teacher"}:requester;add("request",v);}
for(const list of [[],[usage,usage],[usage,{purpose:"attention_evidence",targetRef:{kind:"episode",episodeId:"episode",policyVersion:"p1"}}],[usage,{purpose:"report_evidence",targetRef:{kind:"episode",episodeId:"episode",policyVersion:"p1"}}]])change("asset",["usageRefs"],list);
const output=JSON.stringify(cases,null,2)+"\n";
fs.writeFileSync(new URL("../../backend/src/test/resources/evidence-golden.json",import.meta.url),output);
console.log(JSON.stringify({generatedBy:"actual TypeScript evidence validators only",total:cases.length,counts:Object.fromEntries(Object.keys(validators).map(k=>[k,cases.filter(c=>c.kind===k).length])),sha256:crypto.createHash("sha256").update(output).digest("hex"),jsonOnly:true,nonJsonBoundaries:"direct Java tests kept separate"}));
