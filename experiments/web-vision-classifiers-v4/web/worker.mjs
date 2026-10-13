import { createAdapter } from './adapter.mjs';
const adapter = createAdapter();
let inFlight = false;
const resources = () => performance.getEntriesByType('resource').map(value => ({
  name: value.name, transferSize: value.transferSize, encodedBodySize: value.encodedBodySize,
  decodedBodySize: value.decodedBodySize, durationMs: value.duration,
}));
self.onmessage = async ({ data }) => {
  const { id, type } = data;
  if (inFlight) { self.postMessage({ id, error: { code: 'lifecycle_error', message: 'Concurrent Worker message rejected' } }); return; }
  inFlight = true;
  try {
    let value;
    if (type === 'prepare') {
      performance.clearResourceTimings();
      value = await adapter.prepare({ ...data, onProgress: progress => self.postMessage({ type: 'progress', value: progress }) });
    } else if (type === 'analyze') value = await adapter.analyze(data);
    else if (type === 'dispose') value = await adapter.dispose();
    else throw new Error('Unsupported Worker operation');
    if (type !== 'analyze') value.resourceEntries = resources();
    self.postMessage({ id, value });
  } catch (error) {
    self.postMessage({ id, error: { code: error.code ?? 'runtime_error', message: error.message,
      details: error.details ?? null, cleanupError: error.cleanupError ?? null, stack: error.stack ?? null } });
  } finally { inFlight = false; }
};
