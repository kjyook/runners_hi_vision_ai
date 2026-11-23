import {preprocessRasterRgba,sha256} from '/legacy-common.mjs';
import {predict,cropRgba} from '/decisions.mjs';
const progress=message=>postMessage({kind:'progress',message});
async function verified(url,expected){const r=await fetch(url);if(!r.ok)throw Error(`${url}: ${r.status}`);const b=await r.arrayBuffer();if(await sha256(b)!==expected)throw Error('SHA mismatch');return b;}
onmessage=async({data})=>{
 let session;
 try{
  const manifest=await (await fetch('/manifest.json')).json();
  if(data.provider==='webgpu'&&!navigator.gpu)throw Error('WebGPU unavailable; no silent fallback');
  const ort=await import('/runtime/ort.webgpu.bundle.min.mjs');ort.env.wasm.numThreads=1;ort.env.wasm.proxy=false;ort.env.wasm.wasmPaths='/runtime/';
  const bytes=await verified(manifest.model.url,manifest.model.sha256);
  session=await ort.InferenceSession.create(bytes,{executionProviders:[data.provider]});
  for(let i=0;i<2;i++){const x=new ort.Tensor('float32',new Float32Array(3*224*224),[1,3,224,224]);let o;try{o=await session.run({images:x});}finally{x.dispose();for(const t of Object.values(o??{}))t.dispose();}}
  const rows=[];
  for(const sample of manifest.samples){
   const image=await verified(sample.url,sample.sha256);let bitmap;
   try{
    bitmap=await createImageBitmap(new Blob([image],{type:'image/png'}),{imageOrientation:'from-image',premultiplyAlpha:'none',colorSpaceConversion:'default'});
    const canvas=new OffscreenCanvas(bitmap.width,bitmap.height),ctx=canvas.getContext('2d',{willReadFrequently:true});if(!ctx)throw Error('Canvas unavailable');
    ctx.drawImage(bitmap,0,0);const rgba=ctx.getImageData(0,0,bitmap.width,bitmap.height).data;
    const cropped=cropRgba(rgba,bitmap.width,bitmap.height);const outputs={};const hashes={};
    for(const view of ['full','roi']){
     const p=view==='full'?preprocessRasterRgba(rgba,bitmap.width,bitmap.height):preprocessRasterRgba(cropped.rgba,cropped.width,cropped.height);
     hashes[view]=await sha256(p.data.buffer);const x=new ort.Tensor('float32',p.data,[1,3,224,224]);let o;
     try{o=await session.run({images:x});outputs[view]=Array.from(o.logits.data);if(outputs[view].length!==15||outputs[view].some(v=>!Number.isFinite(v)))throw Error('Invalid logits');}
     finally{x.dispose();for(const t of Object.values(o??{}))t.dispose();}
    }
    const f=outputs.full,r=outputs.roi,t=manifest.gateThresholds;
    rows.push({sampleId:sample.sampleId,sampleSha256:sample.sha256,fullInputSha256:hashes.full,roiInputSha256:hashes.roi,
     fullLogits:f,roiLogits:r,predictions:{'A-full':predict(f.slice(0,5)),'B-roi':predict(r.slice(0,5)),
      'C-roi-gate':predict(r.slice(0,5),r.slice(10),t),'D-trained-roi-gate':predict(r.slice(5,10),r.slice(10),t),
      'E-trained-roi':predict(r.slice(5,10)),'F-trained-full':predict(f.slice(5,10))}});
   }finally{bitmap?.close();}
   if(rows.length%32===0)progress(`${data.provider}: ${rows.length}/${manifest.samples.length}장 완료`);
  }
  postMessage({kind:'result',result:{experiment:'v8-robustness',at:new Date().toISOString(),provider:data.provider,source:manifest.source,modelSha256:manifest.model.sha256,
   rows,visibleAtStart:data.visibleAtStart,environment:{userAgent:navigator.userAgent,hardwareConcurrency:navigator.hardwareConcurrency,ort:ort.env.versions,wasmThreads:1},warmups:2}});
 }catch(e){postMessage({kind:'error',message:String(e.stack??e)});}
 finally{await session?.release();}
};
