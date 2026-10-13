// A timed-out UA memory request cannot be cancelled. Do not start overlapping probes.
export function createMemorySampler({ performanceApi = globalThis.performance, timeoutMs = 15000,
  clock = () => performanceApi.now(), isolated = () => globalThis.crossOriginIsolated } = {}) {
  let pending = null;
  return async function sample(stage) {
    const started = clock(), snapshot = { stage, recordedAt: new Date().toISOString(), crossOriginIsolated: isolated(),
      jsHeapHint: performanceApi.memory ? { usedJSHeapSize: performanceApi.memory.usedJSHeapSize,
        totalJSHeapSize: performanceApi.memory.totalJSHeapSize, jsHeapSizeLimit: performanceApi.memory.jsHeapSizeLimit,
        meaning: 'Chrome JS heap hint; not model RAM, total process memory, WASM allocation, or GPU VRAM' } : null };
    const finish = () => { snapshot.finishedAt = new Date().toISOString(); snapshot.measurementElapsedMs = clock() - started; return snapshot; };
    if (typeof performanceApi.measureUserAgentSpecificMemory !== 'function') {
      snapshot.userAgentSpecificMemory = { status: 'unavailable', reason: 'API not supported', meaning: 'No total memory inferred from JS heap' };
      return finish();
    }
    if (pending) {
      snapshot.userAgentSpecificMemory = { status: 'skipped_prior_probe_unresolved', priorStage: pending.stage,
        reason: 'Prior timed-out request cannot be cancelled; no overlapping probe started' }; return finish();
    }
    let timer;
    try {
      const request = Promise.resolve(performanceApi.measureUserAgentSpecificMemory());
      const active = { stage, request }; pending = active;
      const clear = () => { if (pending === active) pending = null; };
      request.then(clear, clear);
      const result = await Promise.race([request, new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error(`Memory measurement exceeded ${timeoutMs} milliseconds; request cannot be cancelled`)), timeoutMs);
      })]);
      snapshot.userAgentSpecificMemory = { status: 'measured', ...result,
        meaning: 'Browser estimate for this page and associated workers; not OS process memory/GPU VRAM, not model-isolated or peak' };
    } catch (error) { snapshot.userAgentSpecificMemory = { status: 'failed_or_timed_out', error: error.message }; }
    finally { clearTimeout(timer); }
    return finish();
  };
}
