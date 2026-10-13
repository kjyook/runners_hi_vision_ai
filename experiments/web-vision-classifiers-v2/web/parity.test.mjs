import test from 'node:test';
import assert from 'node:assert/strict';
import { compareProviderBatches } from './parity.mjs';
const digest = 'a'.repeat(64);
function batch(provider, delta = 0) {
  return { experimentVersion: 'vision-classifiers-v2', runId: provider, provider, phase: 'evaluation', modelId: 'fixture',
    status: 'completed', sourceUnchanged: true, source: { aggregateSha256: digest }, sourceAtEnd: { aggregateSha256: digest },
    dataset: { originalManifest: { sha256: digest } }, modelManifest: { originalManifest: { sha256: digest } },
    preparation: { model: { onnx: { sha256: digest }, preprocess: {} }, runtime: { version: 'fixture', executionProviders: [provider], wasmThreads: 1 } },
    records: [1, 2].map(repetition => ({ sampleId: 'one', repetition, runStatus: 'ok', provider, phase: 'evaluation',
      sampleSha256: digest, modelSha256: digest, inputSha256: digest,
      logits: [1 + delta, -2, 0, 3], observations: { person_visible: 'yes', head_down: 'no', phone_interaction: 'no', reading_or_writing: 'yes' } })) };
}
const criteria = { frozenBeforeEvaluation: true, atol: .001, rtol: .001, requireIdenticalDecisions: true, protocolSha256: digest };
test('provider comparison uses identical immutable input/model/source and predetermined numerical/decision tolerance', () => {
  const result = compareProviderBatches({ cpu: batch('wasm'), webgpu: batch('webgpu', .0015), criteria });
  assert.equal(result.status, 'pass'); assert.equal(result.pairedRuns, 2); assert.equal(result.uniquePhotos, 1);
  assert.equal(result.rows[0].axes[0].tolerance, .002);
  assert.equal(compareProviderBatches({ cpu: batch('wasm'), webgpu: batch('webgpu', .003), criteria }).status, 'mismatch');
});
test('nonconstant requirement needs different actual inputs and detects constant output while preserving diagnostic phase', () => {
  const protocol = { ...criteria, requireNonconstantAcrossDifferentImages: true };
  assert.equal(compareProviderBatches({ cpu: batch('wasm'), webgpu: batch('webgpu'), criteria: protocol }).status, 'incomparable');
  const cpu = batch('wasm'), gpu = batch('webgpu');
  for (const value of [cpu, gpu]) {
    value.records[1].sampleId = 'two'; value.records[1].sampleSha256 = 'b'.repeat(64);
    value.records[1].inputSha256 = 'b'.repeat(64); value.records[1].phase = 'diagnostic';
  }
  assert.equal(compareProviderBatches({ cpu, webgpu: gpu, criteria: protocol }).status, 'mismatch');
  cpu.records[1].logits[0] = 2; gpu.records[1].logits[0] = 2;
  const result = compareProviderBatches({ cpu, webgpu: gpu, criteria: protocol });
  assert.equal(result.status, 'pass'); assert.equal(result.rows[1].phase, 'diagnostic');
  assert.equal(result.nonconstant.cpu.uniqueInputs, 2);
});
test('missing criteria reports differences without inventing parity PASS, and input/source/coverage changes are incomparable', () => {
  assert.equal(compareProviderBatches({ cpu: batch('wasm'), webgpu: batch('webgpu') }).status, 'criteria_missing');
  for (const mutate of [
    gpu => { gpu.source.aggregateSha256 = 'b'.repeat(64); },
    gpu => { gpu.records[0].inputSha256 = 'b'.repeat(64); },
    gpu => { gpu.records.pop(); },
    gpu => { gpu.records.push(gpu.records[0]); },
    gpu => { gpu.preparation.model.onnx.sha256 = 'b'.repeat(64); },
    gpu => { gpu.preparation.model.thresholds = { phone_interaction: .9 }; },
    gpu => { gpu.sourceAtEnd.aggregateSha256 = 'b'.repeat(64); },
    gpu => { gpu.modelManifest.originalManifest.sha256 = 'b'.repeat(64); },
  ]) {
    const gpu = batch('webgpu'); mutate(gpu);
    assert.equal(compareProviderBatches({ cpu: batch('wasm'), webgpu: gpu, criteria }).status, 'incomparable');
  }
  assert.throws(() => compareProviderBatches({ cpu: batch('wasm'), webgpu: batch('webgpu'), criteria: { ...criteria, frozenBeforeEvaluation: false } }), /Frozen parity/);
});
