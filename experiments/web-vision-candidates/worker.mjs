import { CANDIDATES, validateAnalysis } from './contract.mjs';
let candidate = null;
const resources = () => performance.getEntriesByType('resource').map(r => ({ name: r.name, transferSize: r.transferSize, encodedBodySize: r.encodedBodySize, decodedBodySize: r.decodedBodySize, durationMs: r.duration }));
self.onmessage = async ({ data }) => {
  const { id, type } = data;
  try {
    let value;
    if (type === 'prepare') {
      if (candidate || !CANDIDATES.includes(data.candidateId)) throw new Error('Invalid candidate lifecycle');
      performance.clearResourceTimings();
      candidate = await import(`./${data.candidateId}.mjs`);
      const start = performance.now();
      const metadata = await candidate.prepare({ assetRoot: data.assetRoot, onProgress: value => self.postMessage({ type: 'progress', value }) });
      value = { ...metadata, profile: candidate.PROFILE, prepareMs: performance.now() - start, resourceEntries: resources() };
    } else if (type === 'analyze') {
      if (!candidate) throw new Error('Candidate not prepared');
      value = validateAnalysis(await candidate.analyze({ imageBlob: data.imageBlob, sampleId: data.sampleId, profile: data.profile }));
    } else if (type === 'dispose') {
      const result = await candidate?.dispose(); candidate = null;
      value = { moduleDisposed: true, result: result ?? null, resourceEntries: resources() };
    } else throw new Error('Unsupported Worker message');
    self.postMessage({ id, value });
  } catch (error) {
    self.postMessage({ id, error: { message: error?.message ?? String(error), name: error?.name, code: error?.code ?? error?.runStatus ?? 'runtime_error', reasonCode: error?.reasonCode ?? null, detail: error?.detail ?? null, stack: error?.stack, localRawText: error?.localRawText ?? null } });
  }
};
