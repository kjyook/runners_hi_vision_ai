import { SCHEMA, AXES, CANDIDATES, planRows, qualitySummary, percentile, toCsv } from './contract.mjs';
import { CandidateController, codedError, sha256 } from './common.mjs';
const $ = id => document.getElementById(id);
const state = { schemaVersion: SCHEMA, spec: 'SPEC-002 v1', startedAt: new Date().toISOString(), updatedAt: null, environment: { userAgent:navigator.userAgent, hardwareConcurrency:navigator.hardwareConcurrency, deviceMemoryHintGB:navigator.deviceMemory ?? null, secureContext:isSecureContext, crossOriginIsolated, webgpuApiAvailable:!!navigator.gpu }, dataset:null, source:null, preparations:[], batches:[], rows:[], lifecycle:[], evaluationSeals:[], finalActiveCandidate:null };
let busy=false, cancelRequested=false, currentPreparation=null, serial=0, visibilityResume=null;
const log=(type,detail={})=>{state.lifecycle.push({at:new Date().toISOString(),type,...detail});render();};
const controller=new CandidateController(()=>new Worker('./worker.mjs',{type:'module'}),value=>{$('progress').textContent=typeof value==='string'?value:JSON.stringify(value);});
const label={person_visible:'사람',head_down:'머리 숙임',phone_interaction:'전화 사용',reading_or_writing:'읽기/필기'};
const translated={yes:'예',no:'아니오',unknown:'보류'};
function render(){
  state.updatedAt=new Date().toISOString();state.finalActiveCandidate=controller.activeId;
  $('candidate').disabled=busy||!!controller.activeId;$('prepare').disabled=busy||!!controller.activeId||!state.dataset;
  $('dispose').disabled=busy||!controller.activeId;$('run').disabled=busy||!controller.ready;$('cancel').disabled=!busy;
  $('phase').disabled=busy;$('repetitions').disabled=busy;
  const counts=Object.fromEntries(['ok','parse_error','runtime_error','input_error','cancelled','timeout'].map(k=>[k,state.rows.filter(r=>r.status===k).length]));
  const notStarted=state.batches.reduce((n,b)=>n+b.notStartedCount,0);
  $('summary').textContent=`실제 ${state.rows.length}회 · 성공 ${counts.ok} · 파싱 실패 ${counts.parse_error} · 실행/입력 실패 ${counts.runtime_error+counts.input_error} · 취소 ${counts.cancelled} · 시간 초과 ${counts.timeout} · 미시작 ${notStarted} · 활성 후보 ${controller.activeId??'없음'}`;
  const table=document.createElement('table');const head=table.createTHead().insertRow();['후보/정답 종류','축','일치/알려진 참조','오답','보류','실패/미시작','미지원','지연 p50/p95 ms'].forEach(x=>{const th=document.createElement('th');th.textContent=x;head.append(th);});
  const body=table.createTBody();
  if(state.dataset)for(const id of CANDIDATES)for(const phase of ['human','synthetic']){
    if(!state.rows.some(r=>r.candidateId===id&&r.phase===phase))continue;
    const samples=state.dataset.samples.filter(s=>s.phase===phase);const quality=qualitySummary(state.rows,samples,id,phase);
    const timings=state.rows.filter(r=>r.candidateId===id&&r.phase===phase&&r.status==='ok').map(r=>r.pipelineMs);
    for(const axis of AXES){const q=quality[axis];const row=body.insertRow();[`${id}/${phase==='human'?'사람 정답':'생성 참조'}`,label[axis],`${q.correct}/${q.referenceKnown}`,q.incorrect,q.abstained,`${q.failed}/${q.notStarted}`,q.unsupported,`${percentile(timings,.5)?.toFixed(1)??'—'}/${percentile(timings,.95)?.toFixed(1)??'—'} (N=${timings.length})`].forEach(x=>{const cell=row.insertCell();cell.textContent=x;});}
  }
  $('quality').replaceChildren(table);
  const rows=state.rows.slice(-40).map(r=>{const tr=document.createElement('tr');[`${r.candidateId}/${r.phase}`,`${r.sampleId}/${r.repetition}`,r.status,...AXES.map(a=>r.observations?translated[r.observations[a]]:'—'),r.pipelineMs?.toFixed(1)??'—'].forEach(x=>{const td=document.createElement('td');td.textContent=x;tr.append(td);});return tr;});$('rows').replaceChildren(...rows);
  $('raw-json').value=JSON.stringify(state,null,2);$('raw-csv').value=toCsv(state);
  $('log').textContent=state.lifecycle.slice(-40).map(e=>JSON.stringify(e)).join('\n');
}
function setStatus(text){$('status').textContent=text;render();}
async function prepare(){
  busy=true;cancelRequested=false;currentPreparation=null;const candidateId=$('candidate').value;
  const entry={preparationId:`prepare-${++serial}`,candidateId,startedAt:new Date().toISOString(),status:'preparing'};state.preparations.push(entry);
  setStatus(`${candidateId} 모델 준비 중`);log('prepare-start',{candidateId,activeBefore:controller.activeId});
  try{
    state.source=await(await fetch('/experiment-manifest.json',{cache:'no-store'})).json();
    entry.metadata=await controller.prepare(candidateId,'/assets/');
    entry.profileHash=await sha256(new TextEncoder().encode(JSON.stringify(entry.metadata.profile)));entry.status='ok';currentPreparation=entry;
    setStatus(`${candidateId} 준비 완료 · 프로파일 ${entry.profileHash.slice(0,12)}`);log('prepare-complete',{candidateId,profileHash:entry.profileHash,prepareMs:entry.metadata.prepareMs});
  }catch(error){entry.status=error.code??'runtime_error';entry.error=error.message;entry.errorDetail=error.detail??null;setStatus(`준비 실패: ${error.message}`);log('prepare-failed',{candidateId,code:entry.status});}
  finally{entry.finishedAt=new Date().toISOString();busy=false;render();}
}
async function run(){
  const candidateId=controller.activeId;const phase=$('phase').value;const repetitions=Number($('repetitions').value);
  const samples=state.dataset.samples.filter(s=>s.phase===phase);let plan;try{plan=planRows(samples,repetitions);}catch(error){setStatus(error.message);return;}
  busy=true;cancelRequested=false;
  const batch={batchId:`batch-${++serial}`,candidateId,phase,repetitions,preparationId:currentPreparation.preparationId,profileHash:currentPreparation.profileHash,sourceAggregate:state.source.aggregate,startedAt:new Date().toISOString(),status:'running',plannedCount:plan.length,actualCount:0,notStartedCount:plan.length};state.batches.push(batch);
  if(phase!=='preparation'&&!state.evaluationSeals.some(s=>s.candidateId===candidateId&&s.profileHash===batch.profileHash)){
    const seal={candidateId,profileHash:batch.profileHash,sourceAggregate:batch.sourceAggregate,sealedAt:new Date().toISOString(),profile:currentPreparation.metadata.profile,datasetHash:state.dataset.manifestHash,priorOutputsExposed:true};state.evaluationSeals.push(seal);log('evaluation-profile-sealed',seal);
  }
  log('batch-start',{candidateId,phase,plannedCount:plan.length});
  for(const {sample,repetition} of plan){
    if(cancelRequested||!controller.ready)break;
    if(document.visibilityState==='hidden'){
      log('batch-paused-hidden',{candidateId});setStatus('탭이 숨겨져 다음 사진 실행을 대기합니다');
      await new Promise(resolve=>{const resume=()=>{if(document.visibilityState==='visible'||cancelRequested){document.removeEventListener('visibilitychange',resume);visibilityResume=null;resolve();}};visibilityResume=resume;document.addEventListener('visibilitychange',resume);});
      if(cancelRequested)break;log('batch-resumed-visible',{candidateId});
    }
    const started=performance.now();const row={batchId:batch.batchId,candidateId,phase,sampleId:sample.sampleId,inputSHA256:sample.sha256,repetition,startedAt:new Date().toISOString(),profileHash:batch.profileHash,status:'running'};
    state.rows.push(row);batch.actualCount++;batch.notStartedCount--;setStatus(`${candidateId} ${phase} ${batch.actualCount}/${batch.plannedCount}`);$('current-image').src=sample.imageUrl;
    try{
      const fetchStart=performance.now();const response=await fetch(sample.imageUrl,{cache:'no-store'});if(!response.ok)throw codedError(`Input HTTP ${response.status}`,'input_error');
      const imageBlob=await response.blob();row.imageFetchMs=performance.now()-fetchStart;
      if(await sha256(imageBlob)!==sample.sha256)throw codedError('Input SHA256 mismatch','input_error');
      if(cancelRequested)throw codedError('Cancelled before inference','cancelled');
      const result=await controller.analyze({imageBlob,sampleId:sample.sampleId,profile:currentPreparation.metadata.profile});
      Object.assign(row,result,{status:result.runStatus});
    }catch(error){row.status=error.code??'runtime_error';row.error=error.message;row.errorDetail=error.detail??null;row.observations=null;row.localRawText=error.detail?.localRawText??null;}
    row.pipelineMs=performance.now()-started;row.finishedAt=new Date().toISOString();$('current-result').textContent=(row.status==='ok'?JSON.stringify({observations:row.observations,rawEvidence:row.rawEvidence}):`${row.status}: ${row.error??row.localRawText}`).slice(0,700);render();
    if(['cancelled','timeout'].includes(row.status))break;
  }
  batch.status=cancelRequested?'cancelled':batch.notStartedCount?'stopped':'complete';batch.finishedAt=new Date().toISOString();busy=false;
  log('batch-finished',{candidateId,phase,status:batch.status,actualCount:batch.actualCount,notStartedCount:batch.notStartedCount});setStatus(`${candidateId} ${phase} ${batch.status} · 실제 ${batch.actualCount}/${batch.plannedCount}`);
}
async function dispose(){const candidateId=controller.activeId;busy=true;setStatus('모델 해제 중');try{const result=await controller.dispose();log('dispose-complete',{candidateId,result,activeAfter:controller.activeId});setStatus('모델 해제 완료');}catch(error){log('dispose-failed',{candidateId,error:error.message,activeAfter:controller.activeId});setStatus(`해제 오류: ${error.message}`);}finally{busy=false;currentPreparation=null;render();}}
$('prepare').addEventListener('click',prepare);$('run').addEventListener('click',run);$('dispose').addEventListener('click',dispose);
$('cancel').addEventListener('click',()=>{cancelRequested=true;controller.terminate('cancelled');visibilityResume?.();log('cancel-worker-terminated',{activeAfter:controller.activeId});setStatus('중지 요청됨');});
$('phase').addEventListener('change',()=>{$('repetitions').value=$('phase').value==='preparation'?'1':'3';});
document.addEventListener('visibilitychange',()=>log('visibility',{visibilityState:document.visibilityState}));
for(const type of ['json','csv'])$(`download-${type}`).addEventListener('click',()=>{const blob=new Blob([$(`raw-${type}`).value],{type:type==='json'?'application/json':'text/csv;charset=utf-8'});const url=URL.createObjectURL(blob);const link=document.createElement('a');link.href=url;link.download=`vision-candidates-${type==='json'?'actual.json':'actual.csv'}`;link.click();setTimeout(()=>URL.revokeObjectURL(url),10000);});
try{
  state.dataset=await(await fetch('/assets/dataset/manifest.json',{cache:'no-store'})).json();
  const samples=state.dataset.samples.map(s=>{const f=document.createElement('figure');const img=document.createElement('img');img.src=s.imageUrl;img.alt=s.sampleId;const caption=document.createElement('figcaption');caption.textContent=`${s.phase}: ${s.sampleId}`;f.append(img,caption);return f;});$('sample-grid').replaceChildren(...samples);
  $('environment').textContent=`${navigator.userAgent} · Worker · WebGPU API ${!!navigator.gpu} · RAM 실측 없음`;
  setStatus('입력 16장을 확인했습니다. 후보를 선택하고 모델을 준비하세요');
}catch(error){setStatus(`入力確認失敗: ${error.message}`);}
