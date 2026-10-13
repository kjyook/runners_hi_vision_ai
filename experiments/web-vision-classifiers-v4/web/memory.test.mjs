import test from 'node:test';
import assert from 'node:assert/strict';
import { createMemorySampler } from './memory.mjs';
test('unsupported memory API stays unavailable rather than treating JS heap as total RAM', async () => {
  const sample = createMemorySampler({ performanceApi: { now: () => 0, memory: { usedJSHeapSize: 50 } }, isolated: () => true });
  const value = await sample('baseline'); assert.equal(value.userAgentSpecificMemory.status, 'unavailable');
  assert.equal(value.userAgentSpecificMemory.bytes, undefined); assert.equal(value.jsHeapHint.usedJSHeapSize, 50);
});
test('a timed-out uncancellable memory probe suppresses overlaps and late completion does not rewrite prior evidence', async () => {
  let complete, calls = 0;
  const api = { now: () => 0, measureUserAgentSpecificMemory() { calls++; return calls === 1 ? new Promise(resolve => { complete = resolve; }) : Promise.resolve({ bytes: 80, breakdown: [] }); } };
  const sample = createMemorySampler({ performanceApi: api, timeoutMs: 1, isolated: () => true });
  const original = await sample('baseline'); assert.equal(original.userAgentSpecificMemory.status, 'failed_or_timed_out');
  const skipped = await sample('after_prepare'); assert.equal(skipped.userAgentSpecificMemory.status, 'skipped_prior_probe_unresolved'); assert.equal(calls, 1);
  complete({ bytes: 60 }); await Promise.resolve();
  const fresh = await sample('after_runs'); assert.equal(fresh.userAgentSpecificMemory.status, 'measured'); assert.equal(calls, 2);
  assert.equal(original.userAgentSpecificMemory.status, 'failed_or_timed_out'); assert.equal(original.userAgentSpecificMemory.bytes, undefined);
});
