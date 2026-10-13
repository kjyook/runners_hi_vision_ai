import fs from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
const repo=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../..');
const root=path.join(repo,'.local/vision-candidates-v1');
const sha=b=>crypto.createHash('sha256').update(b).digest('hex');
const read=async rel=>JSON.parse(await fs.readFile(path.join(repo,rel),'utf8'));
const input=await read('.local/vision-assets/front-desk-evaluation-v1/dataset/manifest.json');
const synthetic=await read('.local/vision-synthetic-v1/sealed-synthetic-reference.json');
const originalHuman=await read('.local/vision-evaluation/front-desk-v1/human-label-record.json');
const samples=[];
await fs.mkdir(path.join(root,'assets/dataset/samples'),{recursive:true});
for(const sample of input.samples){
  const relative=`.local/vision-assets/dataset/samples/${sample.sampleId}.jpg`;
  const bytes=await fs.readFile(path.join(repo,relative));if(sha(bytes)!==sample.sha256)throw new Error(`Changed input ${sample.sampleId}`);
  const human=sample.split==='evaluation';
  if(human&&!originalHuman.entries.some(x=>x.sampleId===sample.sampleId&&x.sha256===sample.sha256))throw new Error(`Unbound human label ${sample.sampleId}`);
  await fs.writeFile(path.join(root,`assets/dataset/samples/${sample.sampleId}.jpg`),bytes);
  samples.push({sampleId:sample.sampleId,phase:human?'human':'preparation',groupId:sample.groupId,sha256:sample.sha256,bytes:bytes.length,imageUrl:`/assets/dataset/samples/${sample.sampleId}.jpg`,reference:sample.groundTruth,referenceAvailability:sample.labelAvailability,referenceProvenance:sample.labelProvenance,humanReviewed:human,history:{priorAnalysisStarted:true,priorOutputExposed:true,preparationReserved:!human}});
}
for(const sample of synthetic.samples){
  const bytes=await fs.readFile(sample.imagePath);if(sha(bytes)!==sample.sha256)throw new Error(`Changed synthetic input ${sample.sampleId}`);
  await fs.writeFile(path.join(root,`assets/dataset/samples/${sample.sampleId}.png`),bytes);
  samples.push({sampleId:sample.sampleId,phase:'synthetic',groupId:'synthetic-generation-family-v1',sha256:sample.sha256,bytes:bytes.length,imageUrl:`/assets/dataset/samples/${sample.sampleId}.png`,reference:sample.reference,referenceAvailability:sample.referenceAvailability,referenceProvenance:sample.referenceProvenance,humanReviewed:false,history:{priorAnalysisStarted:true,priorOutputExposed:true,preparationReserved:false}});
}
const manifest={schema:'candidate-input-v1',createdAt:new Date().toISOString(),policy:'Regression comparison on previously exposed images; no new unseen holdout. First repetition is photo-quality unit. Human and generated-agent references remain separate.',samples,sourceReferences:['.local/vision-assets/front-desk-evaluation-v1/dataset/manifest.json','.local/vision-evaluation/front-desk-v1/human-label-record.json','.local/vision-synthetic-v1/sealed-synthetic-reference.json'],prespecifiedSensitivity:{phase:'synthetic',excludeSampleId:'synthetic-004',axis:'reading_or_writing',reason:'Prior supplement documented ambiguous passive reading; no relabel'},planned:{warmupPerCandidate:4,humanPerCandidate:12,syntheticPerCandidate:24,uniqueEvaluatedPhotos:12,candidates:2,totalActual:80}};
manifest.manifestHash=sha(Buffer.from(JSON.stringify(manifest)));await fs.writeFile(path.join(root,'assets/dataset/manifest.json'),JSON.stringify(manifest,null,2)+'\n');
const transformers=path.join(repo,'frontend/node_modules/@huggingface/transformers/dist/transformers.web.js');
const pnpm=path.join(repo,'node_modules/.pnpm');const ortFolder=(await fs.readdir(pnpm)).find(x=>x==='onnxruntime-web@1.31.0-dev.20260914-8d85527a0');if(!ortFolder)throw new Error('Expected installed ORT build missing');
const ort=path.join(pnpm,ortFolder,'node_modules/onnxruntime-web/dist');await fs.mkdir(path.join(root,'runtime/ort'),{recursive:true});
const runtime=[];
for(const name of ['ort.webgpu.bundle.min.mjs','ort-wasm-simd-threaded.jsep.mjs','ort-wasm-simd-threaded.jsep.wasm','ort-wasm-simd-threaded.asyncify.mjs','ort-wasm-simd-threaded.asyncify.wasm','ort-wasm-simd-threaded.mjs','ort-wasm-simd-threaded.wasm']){const bytes=await fs.readFile(path.join(ort,name));await fs.writeFile(path.join(root,'runtime/ort',name),bytes);runtime.push({name,bytes:bytes.length,sha256:sha(bytes),originalPath:path.relative(repo,path.join(ort,name)),changed:false});}
const original=await fs.readFile(transformers,'utf8');
const replacements=[['from "onnxruntime-web/webgpu"','from "/runtime/ort/ort.webgpu.bundle.min.mjs"'],['from "onnxruntime-common"','from "/runtime/ort/ort.webgpu.bundle.min.mjs"']];
let copied=original;for(const [from,to]of replacements){if(copied.split(from).length!==2)throw new Error(`Unexpected bare import count ${from}`);copied=copied.replace(from,to);}
await fs.writeFile(path.join(root,'runtime/transformers.web.js'),copied);
runtime.push({name:'transformers.web.js',bytes:Buffer.byteLength(copied),sha256:sha(Buffer.from(copied)),originalSHA256:sha(Buffer.from(original)),originalPath:path.relative(repo,transformers),changed:true,changes:replacements});
await fs.writeFile(path.join(root,'runtime/receipt.json'),JSON.stringify({createdAt:new Date().toISOString(),transformersVersion:'4.3.1',ortVersion:'1.31.0-dev.20260914-8d85527a0',runtime},null,2)+'\n');
console.log(JSON.stringify({inputPhotos:samples.length,manifestHash:manifest.manifestHash,runtimeFiles:runtime.length,imagesAltered:false}));
