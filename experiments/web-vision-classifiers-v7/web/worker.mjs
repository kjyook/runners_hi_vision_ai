import { preprocessImage, sha256 } from '/legacy-common.mjs';

const progress=message=>postMessage({kind:'progress',message});
async function verified(url,expected){
 const response=await fetch(url);if(!response.ok)throw Error(`${url}: ${response.status}`);
 const bytes=await response.arrayBuffer();if(await sha256(bytes)!==expected)throw Error(`SHA mismatch: ${url}`);return bytes;
}
onmessage=async({data})=>{
 try{
  const manifest=await (await fetch('/manifest.json')).json();const start=performance.now();
  const ort=await import('/runtime/ort.webgpu.bundle.min.mjs');
  ort.env.wasm.numThreads=1;ort.env.wasm.proxy=false;ort.env.wasm.wasmPaths='/runtime/';
  if(data.provider==='webgpu'&&!navigator.gpu)throw Error('WebGPU unavailable; no provider substitution');
  const rows=[],preparations=[];
  for(const model of manifest.models){
   progress(`${data.provider}: ${model.id} 모델 준비`);
   const begin=performance.now();const bytes=await verified(model.url,model.sha256);
   const session=await ort.InferenceSession.create(bytes,{executionProviders:[data.provider]});
   try{
    const shape=session.outputMetadata?.find(x=>x.name==='logits')?.shape;
    if(JSON.stringify(shape)!==JSON.stringify([1,model.axes.length]))throw Error('Output shape mismatch');
    for(let warm=0;warm<2;warm++){
     const input=new ort.Tensor('float32',new Float32Array(3*224*224),[1,3,224,224]);let outputs;
     try{outputs=await session.run({images:input});}finally{input.dispose();for(const t of Object.values(outputs??{}))t.dispose();}
    }
    preparations.push({modelId:model.id,prepareMs:performance.now()-begin,modelBytes:bytes.byteLength,warmups:2});
    for(let i=0;i<manifest.samples.length;i++){
     const sample=manifest.samples[i],t0=performance.now();
     const img=await verified(sample.url,sample.sha256);const prepared=await preprocessImage(new Blob([img],{type:'image/png'}));
     const input=new ort.Tensor('float32',prepared.data,[1,3,224,224]);let outputs;
     const t1=performance.now();
     try{
      outputs=await session.run({images:input});const t2=performance.now(),logits=Array.from(outputs.logits.data);
      if(logits.length!==model.axes.length||logits.some(x=>!Number.isFinite(x)))throw Error('Invalid model outputs');
      const scores=logits.map(x=>1/(1+Math.exp(-x)));
      rows.push({sampleId:sample.sampleId,modelId:model.id,provider:data.provider,cohort:sample.cohort,
       sampleSha256:sample.sha256,modelSha256:model.sha256,inputSha256:prepared.inputSha256??await sha256(prepared.data.buffer),
       logits,observations:Object.fromEntries(model.axes.map((a,j)=>[a,scores[j]>=model.thresholds[a]?'yes':'no'])),
       inferenceMs:t2-t1,totalMs:t2-t0});
     }finally{input.dispose();for(const t of Object.values(outputs??{}))t.dispose();}
     if((i+1)%12===0)progress(`${data.provider}: ${model.id} ${i+1}/${manifest.samples.length}`);
    }
   }finally{await session.release();}
  }
  const source=manifest.source;
  const result={schemaVersion:1,experiment:'v7-desk-resting',provider:data.provider,at:new Date().toISOString(),
   visibleAtStart:data.visibleAtStart,elapsedMs:performance.now()-start,preparations,rows,source,
   environment:{userAgent:navigator.userAgent,hardwareConcurrency:navigator.hardwareConcurrency,ort:ort.env.versions?.web,
   wasmThreads:1,crossOriginIsolated,webgpuAvailable:Boolean(navigator.gpu)},
   limitations:['Desktop test; not student tablet.','No complete process RAM, battery or thermal measurement.','Each image once per model/provider; two zero warmups excluded.']};
  postMessage({kind:'result',result});
 }catch(e){postMessage({kind:'error',message:String(e.stack??e)});}
};
