import {preprocessRasterRgba,sha256} from '/legacy-common.mjs';
import {cropRgba} from '/legacy-decisions.mjs';
import {variants} from '/decisions.mjs';
const progress=message=>postMessage({kind:'progress',message});
async function verified(url,digest){const r=await fetch(url);if(!r.ok)throw Error(`${url}: ${r.status}`);const b=await r.arrayBuffer();if(await sha256(b)!==digest)throw Error('SHA mismatch');return b;}
onmessage=async({data})=>{
 let session;
 try{
  const manifest=await (await fetch('/manifest.json')).json();
  if(data.provider==='webgpu'&&!navigator.gpu)throw Error('WebGPU unavailable; no silent fallback');
  const ort=await import('/runtime/ort.webgpu.bundle.min.mjs');ort.env.wasm.numThreads=1;ort.env.wasm.proxy=false;ort.env.wasm.wasmPaths='/runtime/';
  const bytes=await verified(manifest.model.url,manifest.model.sha256);const loadStart=performance.now();
  session=await ort.InferenceSession.create(bytes,{executionProviders:[data.provider]});const sessionCreateMs=performance.now()-loadStart;
  for(let i=0;i<2;i++){
   const f=new ort.Tensor('float32',new Float32Array(3*224*224),[1,3,224,224]),r=new ort.Tensor('float32',new Float32Array(3*224*224),[1,3,224,224]);let o;
   try{o=await session.run({images:f,details:r});}finally{f.dispose();r.dispose();for(const x of Object.values(o??{}))x.dispose();}
  }
  const rows=[];
  for(const s of manifest.samples){
   const raw=await verified(s.url,s.sha256);let bitmap;
   try{
    bitmap=await createImageBitmap(new Blob([raw],{type:'image/png'}),{imageOrientation:'from-image',premultiplyAlpha:'none',colorSpaceConversion:'default'});
    const canvas=new OffscreenCanvas(bitmap.width,bitmap.height),ctx=canvas.getContext('2d',{willReadFrequently:true});if(!ctx)throw Error('Canvas unavailable');
    ctx.drawImage(bitmap,0,0);const rgba=ctx.getImageData(0,0,bitmap.width,bitmap.height).data;
    const crop=cropRgba(rgba,bitmap.width,bitmap.height);const full=preprocessRasterRgba(rgba,bitmap.width,bitmap.height).data;
    const roi=preprocessRasterRgba(crop.rgba,crop.width,crop.height).data;
    const fullHash=await sha256(full.buffer),roiHash=await sha256(roi.buffer);
    const f=new ort.Tensor('float32',full,[1,3,224,224]),r=new ort.Tensor('float32',roi,[1,3,224,224]);let o;
    try{
     const started=performance.now();o=await session.run({images:f,details:r});const inferenceMs=performance.now()-started;
     const p=Array.from(o.logits.data);if(p.length!==46||p.some(x=>!Number.isFinite(x)))throw Error('Invalid output');
     rows.push({sampleId:s.sampleId,sampleSha256:s.sha256,fullInputSha256:fullHash,roiInputSha256:roiHash,logits:p,
       predictions:variants(p,manifest.config),inferenceMs});
    }finally{f.dispose();r.dispose();for(const x of Object.values(o??{}))x.dispose();}
   }finally{bitmap?.close();}
   if(rows.length%32===0)progress(`${data.provider}: ${rows.length}/${manifest.samples.length}장 완료`);
  }
  postMessage({kind:'result',result:{experiment:'v10-protected-dual-reading',at:new Date().toISOString(),provider:data.provider,source:manifest.source,modelSha256:manifest.model.sha256,
   rows,sessionCreateMs,visibleAtStart:data.visibleAtStart,environment:{userAgent:navigator.userAgent,hardwareConcurrency:navigator.hardwareConcurrency,ort:ort.env.versions,wasmThreads:1},warmups:2}});
 }catch(e){postMessage({kind:'error',message:String(e.stack??e)});}
 finally{await session?.release();}
};
