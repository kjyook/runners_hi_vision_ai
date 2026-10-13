import test from 'node:test';
import assert from 'node:assert/strict';
import { AXES, planRows, validateAnalysis, qualitySummary, toCsv } from './contract.mjs';
import { CandidateController } from './common.mjs';
import { resolveRequest } from './serve.mjs';
const truth = Object.fromEntries(AXES.map(a => [a, 'yes']));
const caps = Object.fromEntries(AXES.map(a => [a, true]));
test('unsupported axes cannot make assertions and failed results cannot fake observations', () => {
  assert.throws(() => validateAnalysis({ observations: truth, capabilities: { ...caps, head_down: false } }), /Unsupported/);
  assert.throws(() => validateAnalysis({ runStatus: 'parse_error', observations: truth, capabilities: caps }), /Failed/);
  assert.equal(validateAnalysis({ runStatus: 'parse_error', observations: null, capabilities: caps }).runStatus, 'parse_error');
});
test('quality uses the first unique-photo round and separates unknown reference, failures and unstarted inputs', () => {
  const samples = ['a','b','c','d','e'].map(sampleId => ({ sampleId, reference: truth, referenceAvailability: caps }));
  samples[4].reference = { ...truth, person_visible: 'unknown' };
  const rows = [{ sampleId:'a', status:'ok', observations:truth, capabilities:caps },{sampleId:'b',status:'ok',observations:{...truth,person_visible:'unknown'},capabilities:caps},{sampleId:'c',status:'parse_error'}].map(r => ({...r,candidateId:'qwen',phase:'human',repetition:1}));
  rows.push({ ...rows[0], sampleId:'d', repetition:2 });
  const s = qualitySummary(rows,samples,'qwen','human').person_visible;
  assert.deepEqual(s, {uniquePhotos:5,referenceKnown:4,referenceUnknown:1,correct:1,incorrect:0,abstained:1,failed:1,notStarted:1,unsupported:0,knownPredictions:1});
});
test('repeat plan and CSV preserve raw quotes, line breaks and nullable failed observations', () => {
  assert.equal(planRows([{sampleId:'a'},{sampleId:'b'}],3).length,6);
  assert.throws(() => planRows([],0));
  const csv=toCsv({rows:[{candidateId:'qwen',status:'parse_error',localRawText:'line1\n"line2"'}]});
  assert.ok(csv.includes('"line1\n""line2"""'));
});
test('single worker ownership and cancellation preserve pending rejection', async () => {
  const workers=[]; const factory=()=>{const w={postMessage(data){this.last=data;},terminate(){this.terminated=true;}};workers.push(w);return w;};
  const c=new CandidateController(factory); const preparation=c.prepare('qwen','/assets/');
  await assert.rejects(c.prepare('yolo','/assets/'), e=>e.code==='already_active');
  c.terminate('cancelled'); await assert.rejects(preparation,e=>e.code==='cancelled');
  assert.equal(c.activeId,null); assert.equal(workers[0].terminated,true);
  const next=c.prepare('yolo','/assets/'); workers[1].onmessage({data:{id:workers[1].last.id,value:{}}}); await next;
  assert.equal(c.activeId,'yolo'); c.terminate();
});
test('static serving refuses traversal, arbitrary repository files and malformed escaping', () => {
  assert.equal(resolveRequest('/assets/../../AGENTS.md'),null);
  assert.equal(resolveRequest('/package.json'),null);
  assert.equal(resolveRequest('/%ZZ'),null);
  assert.ok(resolveRequest('/assets/models/yolo/yolo26n.onnx').endsWith('/assets/models/yolo/yolo26n.onnx'));
});
