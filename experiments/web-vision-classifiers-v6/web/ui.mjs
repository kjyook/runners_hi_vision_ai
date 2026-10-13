import { AXES, SPLITS, recordsToCsv, sha256, summarize } from './common.mjs';
import { compareProviderBatches } from './parity.mjs';
import { createMemorySampler } from './memory.mjs';
const EXPERIMENT_VERSION = 'vision-classifiers-v6';

const $ = id => document.getElementById(id);
const state = { dataset: null, models: [], modelManifest: null, runtime: null, running: false, cancelled: false, worker: null,
  calls: new Map(), sequence: 0, final: null, workerFailed: false, savedResults: [] };
const status = message => { $('status').textContent = message; };
const getJson = async url => { const response = await fetch(url, { cache: 'no-store' }); if (!response.ok) throw new Error(`${url}: HTTP ${response.status}`); return response.json(); };
const splitLabel = { train: '학습', validation: '검증', evaluation: '새 생성 평가', 'external-human': '기존 사람 정답', 'external-synthetic': '기존 생성 사진' };
for (const split of SPLITS) {
  const label = document.createElement('label'), input = document.createElement('input');
  input.type = 'checkbox'; input.value = split; input.className = 'split'; input.checked = true;
  label.append(input, ` ${splitLabel[split]} (${split})`); $('splits').append(label);
}
function updateControls() {
  $('model').disabled = state.running; $('phase').disabled = state.running;
  $('run').disabled = state.running || !state.dataset || !$('model').value;
  $('refresh').disabled = state.running; $('cancel').disabled = !state.running;
  for (const id of ['provider', 'repeats', 'warmups', 'batchLabel', 'sequenceIndex', 'parityCpu', 'parityGpu', 'parityRefresh', 'parityCompare']) $(id).disabled = state.running;
  for (const input of document.querySelectorAll('.split')) {
    const diagnostic = $('phase').value === 'diagnostic';
    input.disabled = state.running || (!diagnostic && ['train', 'validation'].includes(input.value));
    if (!diagnostic && ['train', 'validation'].includes(input.value)) input.checked = false;
  }
}
async function refresh() {
  status('고정 manifest를 읽습니다.');
  const outcomes = await Promise.allSettled([getJson('/dataset/manifest.json'), getJson('/models/manifest.json'), getJson('/runtime-manifest.json')]);
  state.dataset = outcomes[0].status === 'fulfilled' ? outcomes[0].value : null;
  state.modelManifest = outcomes[1].status === 'fulfilled' ? outcomes[1].value : null;
  state.models = state.modelManifest?.models ?? [];
  state.runtime = outcomes[2].status === 'fulfilled' ? outcomes[2].value : null;
  $('model').replaceChildren();
  for (const model of state.models) { const option = document.createElement('option'); option.value = model.modelId; option.textContent = model.modelId; $('model').append(option); }
  const errors = outcomes.flatMap((outcome, index) => outcome.status === 'rejected' ? [`${['dataset', 'models', 'runtime'][index]} 미준비: ${outcome.reason.message}`] : []);
  $('inventory').textContent = `${state.dataset?.samples.length ?? 0}장 / 학습 모델 ${state.models.length}개`;
  status(errors.length ? errors.join('\n') : 'manifest 준비 완료'); updateControls();
}
function createWorker() {
  if (state.worker) throw new Error('One active Worker allowed');
  state.workerFailed = false;
  state.worker = new Worker('/worker.mjs', { type: 'module' });
  state.worker.onmessage = ({ data }) => {
    if (data.type === 'progress') { status(`모델 준비: ${data.value.stage} / ${data.value.task ?? data.value.modelId ?? data.value.asset ?? ''}`); return; }
    const call = state.calls.get(data.id); if (!call) return;
    state.calls.delete(data.id); data.error ? call.reject(Object.assign(new Error(data.error.message), data.error)) : call.resolve(data.value);
  };
  state.worker.onerror = event => {
    state.workerFailed = true;
    for (const call of state.calls.values()) call.reject(new Error(`Worker error: ${event.message}`)); state.calls.clear();
  };
}
function rpc(type, data = {}) {
  if (!state.worker || state.workerFailed) return Promise.reject(new Error('Worker unavailable after error'));
  const id = ++state.sequence;
  return new Promise((resolve, reject) => { state.calls.set(id, { resolve, reject }); state.worker.postMessage({ id, type, ...data }); });
}
const resourceEntries = () => performance.getEntriesByType('resource').map(value => ({ name: value.name,
  transferSize: value.transferSize, encodedBodySize: value.encodedBodySize, decodedBodySize: value.decodedBodySize, durationMs: value.duration }));
const memorySnapshot = createMemorySampler();
const browserEnvironment = () => ({ userAgent: navigator.userAgent, language: navigator.language, hardwareConcurrency: navigator.hardwareConcurrency,
  deviceMemoryHintGiB: navigator.deviceMemory ?? null, deviceMemoryMeaning: 'Rounded browser hint, not verified physical RAM',
  webgpuApi: Boolean(navigator.gpu), secureContext: globalThis.isSecureContext, crossOriginIsolated: globalThis.crossOriginIsolated,
  viewport: { width: innerWidth, height: innerHeight }, platform: navigator.platform, actualStudentTablet: false });
async function awaitVisible() {
  if (!document.hidden) return;
  status('탭이 보일 때 다음 사진을 시작합니다.');
  await new Promise(resolve => {
    const changed = () => { if (!document.hidden || state.cancelled) { document.removeEventListener('visibilitychange', changed); resolve(); } };
    document.addEventListener('visibilitychange', changed);
    $('cancel').addEventListener('click', changed, { once: true });
  });
}
async function run() {
  if (state.running || document.hidden) return;
  const mode = 'classification', model = state.models.find(model => model.modelId === $('model').value);
  const selectedSplits = [...document.querySelectorAll('.split:checked')].map(input => input.value);
  const samples = state.dataset.samples.filter(sample => selectedSplits.includes(sample.split));
  const repeats = Number($('repeats').value), warmups = Number($('warmups').value), provider = $('provider').value;
  if (!samples.length || !Number.isInteger(repeats) || repeats < 1 || repeats > 10 || !Number.isInteger(warmups) || warmups < 0 || warmups > 10) {
    status('사진 선택과 반복·워밍업 수를 확인하세요.'); return;
  }
  state.running = true; state.cancelled = false; state.final = null; updateControls();
  $('json').disabled = $('csv').disabled = true;
  const runId = `${model.modelId}-${provider}-${Date.now()}-${crypto.randomUUID().slice(0, 8)}`;
  const batch = { schemaVersion: 1, experimentVersion: EXPERIMENT_VERSION, runId, startedAt: new Date().toISOString(), status: 'running', mode,
    phase: $('phase').value, batchLabel: $('batchLabel').value.trim() || null, sequenceIndex: Number($('sequenceIndex').value) || null,
    provider, modelId: model?.modelId ?? 'yolo26-det-pose-features', selectedSplits, repeats, warmups,
    environment: browserEnvironment(), dataset: state.dataset, modelManifest: state.modelManifest,
    runtimeManifest: state.runtime, records: [], memory: [], resourceEntries: [], source: null, visibilityEvents: [],
    measurementLimits: ['Desktop browser evidence only; student-tablet battery, thermal, OS process RAM and GPU VRAM unmeasured',
      'Memory sampled at lifecycle boundaries, not a peak-memory measurement',
      'Model file bytes, network transferSize, browser memory estimates and JS heap hints are different quantities',
      'Repeated rows within one Worker/session are one independent lifecycle batch', 'Inference elapsed time includes tensor creation/runtime waits',
      'Requested WebGPU does not prove per-operator GPU placement'],
  };
  const visibilityChanged = () => batch.visibilityEvents.push({ recordedAt: new Date().toISOString(), hidden: document.hidden });
  document.addEventListener('visibilitychange', visibilityChanged);
  performance.clearResourceTimings(); performance.setResourceTimingBufferSize(10000);
  try {
    batch.source = await getJson('/experiment-manifest.json');
    status('준비 전 메모리 지표를 측정합니다.'); batch.memory.push(await memorySnapshot('baseline'));
    createWorker();
    batch.preparation = await rpc('prepare', { mode, model, provider, warmups });
    status('모델 준비 후 메모리 지표를 측정합니다.'); batch.memory.push(await memorySnapshot('after_prepare'));
    const total = samples.length * repeats; let completed = 0;
    for (let repetition = 1; repetition <= repeats; repetition++) {
      for (const sample of samples) {
        await awaitVisible(); if (state.cancelled) break;
        const row = { runId, modelId: batch.modelId, provider, sampleId: sample.sampleId, split: sample.split,
          groupId: sample.groupId, labelSource: sample.labelSource, labels: sample.labels,
          evaluationRole: sample.evaluationRole ?? (batch.phase === 'evaluation' ? 'test' : 'diagnostic'),
          phase: sample.evaluationRole === 'diagnostic' ? 'diagnostic' : batch.phase,
          qualityExcluded: sample.evaluationRole === 'diagnostic' || batch.phase === 'diagnostic',
          repetition, sampleSha256: sample.sha256, modelSha256: model?.onnx.sha256 ?? null,
          startedAt: new Date().toISOString(), visibleAtStart: !document.hidden, visibilityEventsAtStart: batch.visibilityEvents.length, runStatus: 'running' };
        const started = performance.now();
        try {
          const response = await fetch(sample.imageUrl, { cache: 'no-store' }); if (!response.ok) throw new Error(`Image HTTP ${response.status}`);
          const imageBlob = await response.blob(), bytes = await imageBlob.arrayBuffer(), sampleSha256 = await sha256(bytes);
          if (bytes.byteLength !== sample.bytes || sampleSha256 !== sample.sha256) throw new Error(`Dataset bytes/SHA mismatch: ${sample.sampleId}`);
          const fetched = performance.now();
          Object.assign(row, await rpc('analyze', { imageBlob, sampleId: sample.sampleId }));
          row.timings.imageReadVerifyMs = fetched - started; row.timings.endToEndMs = performance.now() - started;
          row.verifiedInputBytes = bytes.byteLength;
        } catch (error) { row.runStatus = error.code ?? 'runtime_error'; row.error = { code: error.code ?? null, message: error.message, details: error.details ?? null };
          row.timings = { endToEndMs: performance.now() - started }; }
        row.completedAt = new Date().toISOString(); row.visibleAtEnd = !document.hidden;
        row.visibleThroughout = row.visibleAtStart && row.visibleAtEnd && row.visibilityEventsAtStart === batch.visibilityEvents.length;
        batch.records.push(row); completed++;
        // Small text update only; full results are serialized once after the batch.
        status(`${batch.modelId} / ${provider}: ${completed}/${total}`); $('progress').textContent = `${sample.sampleId} · ${sample.split} · 반복 ${repetition} · ${row.runStatus}`;
        await new Promise(resolve => setTimeout(resolve, 0));
      }
      if (state.cancelled) break;
    }
    status('실행 후 메모리 지표를 측정합니다.'); batch.memory.push(await memorySnapshot('after_runs'));
    batch.status = state.cancelled ? 'cancelled' : batch.records.every(row => row.runStatus === 'ok') ? 'completed' : 'completed_with_errors';
  } catch (error) { batch.status = 'failed'; batch.error = { code: error.code ?? null, message: error.message, details: error.details ?? null }; }
  finally {
    if (state.worker) {
      try { batch.disposal = await rpc('dispose'); } catch (error) { batch.disposal = { status: 'failed', error: error.message }; }
      state.worker.terminate(); state.worker = null;
    }
    status('Worker 해제 후 메모리 지표를 측정합니다.'); batch.memory.push(await memorySnapshot('after_release'));
    batch.resourceEntries = { main: resourceEntries(), worker: batch.disposal?.resourceEntries ?? batch.preparation?.resourceEntries ?? [] };
    batch.actualRuntimeFiles = (batch.runtimeManifest?.files ?? []).filter(file => [...batch.resourceEntries.main, ...batch.resourceEntries.worker]
      .some(resource => { try { return new URL(resource.name).pathname === file.url; } catch { return false; } }));
    batch.actualRuntimeFileBytes = batch.actualRuntimeFiles.reduce((sum, file) => sum + file.bytes, 0);
    batch.completedAt = new Date().toISOString();
    document.removeEventListener('visibilitychange', visibilityChanged);
    try {
      batch.sourceAtEnd = await getJson('/experiment-manifest.json');
      batch.sourceUnchanged = batch.source?.aggregateSha256 === batch.sourceAtEnd.aggregateSha256;
      if (batch.source && !batch.sourceUnchanged) batch.status = 'source_changed_during_run';
    } catch (error) { batch.sourceUnchanged = false; batch.sourceCheckError = error.message; }
    batch.summariesBySplit = Object.fromEntries(selectedSplits.map(split => [split, summarize(batch.records.filter(row => row.split === split))]));
    batch.diagnosticSummariesBySplit = Object.fromEntries(selectedSplits.map(split => [split, summarize(batch.records.filter(row => row.split === split), { phase: 'diagnostic' })]));
    state.final = batch;
    try {
      const response = await fetch('/results', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(batch) });
      const receipt = await response.json(); if (!response.ok) throw new Error(receipt.error ?? `Save HTTP ${response.status}`);
      $('receipt').textContent = `로컬 저장: .local/vision-classifiers-v6/web/${receipt.json.filename} / SHA ${receipt.json.sha256}`;
    } catch (error) { $('receipt').textContent = `자동 저장 실패: ${error.message}. JSON 다운로드로 보존하세요.`; }
    $('summary').textContent = JSON.stringify({ runId: batch.runId, status: batch.status, records: batch.records.length,
      uniquePhotos: new Set(batch.records.map(row => row.sampleId)).size, mode: batch.mode, phase: batch.phase,
      modelAssetBytes: batch.preparation?.assets.reduce((sum, asset) => sum + asset.bytes, 0) ?? null,
      actualRuntimeFileBytes: batch.actualRuntimeFileBytes, sourceUnchanged: batch.sourceUnchanged,
      summariesBySplit: batch.summariesBySplit, diagnosticSummariesBySplit: batch.diagnosticSummariesBySplit, memory: batch.memory }, null, 2);
    state.running = false; updateControls(); $('json').disabled = $('csv').disabled = false;
    status(`${batch.status}: ${batch.records.length}회 / 고유 사진 ${new Set(batch.records.map(row => row.sampleId)).size}장`);
    await refreshParity().catch(error => { $('paritySummary').textContent = error.message; });
  }
}
function download(kind) {
  if (!state.final) return;
  const text = kind === 'json' ? JSON.stringify(state.final, null, 2) + '\n' : recordsToCsv(state.final.records);
  const url = URL.createObjectURL(new Blob([text], { type: kind === 'json' ? 'application/json' : 'text/csv;charset=utf-8' }));
  const link = document.createElement('a'); link.href = url; link.download = `${state.final.runId}.${kind}`; link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
$('refresh').addEventListener('click', refresh);
$('phase').addEventListener('change', updateControls); $('model').addEventListener('change', updateControls);
$('run').addEventListener('click', run); $('cancel').addEventListener('click', () => { state.cancelled = true; status('현재 사진을 마친 뒤 중단합니다.'); });
$('json').addEventListener('click', () => download('json')); $('csv').addEventListener('click', () => download('csv'));
async function refreshParity() {
  const index = await getJson('/results/index.json'); state.savedResults = index.entries;
  for (const [id, provider] of [['parityCpu', 'wasm'], ['parityGpu', 'webgpu']]) {
    $(id).replaceChildren();
    for (const entry of state.savedResults.filter(entry => entry.provider === provider && entry.status === 'completed')) {
      const option = document.createElement('option'); option.value = entry.runId; option.textContent = entry.runId; $(id).append(option);
    }
  }
}
async function verifiedResult(runId) {
  const entry = state.savedResults.find(value => value.runId === runId);
  if (!entry) throw new Error('저장된 배치를 선택하세요.');
  const response = await fetch(entry.url, { cache: 'no-store' }); if (!response.ok) throw new Error(`Result HTTP ${response.status}`);
  const bytes = await response.arrayBuffer();
  if (bytes.byteLength !== entry.bytes || await sha256(bytes) !== entry.sha256) throw new Error('Saved result bytes/SHA mismatch');
  return { batch: JSON.parse(new TextDecoder().decode(bytes)), receipt: entry };
}
$('parityRefresh').addEventListener('click', () => refreshParity().catch(error => { $('paritySummary').textContent = error.message; }));
$('parityCompare').addEventListener('click', async () => {
  if (state.running) return;
  try {
    const source = await getJson('/experiment-manifest.json');
    const cpu = await verifiedResult($('parityCpu').value), webgpu = await verifiedResult($('parityGpu').value);
    const comparison = compareProviderBatches({ cpu: cpu.batch, webgpu: webgpu.batch });
    if (source.aggregateSha256 !== cpu.batch.source.aggregateSha256 || source.aggregateSha256 !== webgpu.batch.source.aggregateSha256) {
      comparison.status = 'incomparable'; (comparison.reasons ??= []).push('Current comparison helper source differs from inference batch source');
    }
    const sourceAtEnd = await getJson('/experiment-manifest.json');
    const value = { schemaVersion: 1, experimentVersion: EXPERIMENT_VERSION, type: 'provider-parity',
      runId: `parity-${Date.now()}-${crypto.randomUUID().slice(0, 8)}`, status: comparison.status, qualityExcluded: true, records: [],
      source, sourceAtEnd, sourceUnchanged: source.aggregateSha256 === sourceAtEnd.aggregateSha256,
      inputReceipts: { cpu: cpu.receipt, webgpu: webgpu.receipt }, comparison, completedAt: new Date().toISOString() };
    if (!value.sourceUnchanged) { value.status = 'source_changed_during_comparison'; comparison.status = 'incomparable'; }
    const response = await fetch('/results', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(value) });
    const receipt = await response.json(); if (!response.ok) throw new Error(receipt.error ?? 'Parity save failed');
    $('paritySummary').textContent = JSON.stringify({ ...comparison, rows: undefined, saved: receipt.json }, null, 2);
  } catch (error) { $('paritySummary').textContent = error.message; }
});
await refresh();
await refreshParity().catch(error => { $('paritySummary').textContent = error.message; });
