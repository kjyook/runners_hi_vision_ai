import { CANDIDATES } from './contract.mjs';

export function codedError(message, code) { const error = new Error(message); error.code = code; return error; }

// The only owner of a model Worker. Termination also rejects every in-flight request.
export class CandidateController {
  constructor(workerFactory, onProgress = () => {}) {
    this.workerFactory = workerFactory; this.onProgress = onProgress;
    this.worker = null; this.activeId = null; this.ready = false; this.pending = new Map(); this.sequence = 0;
  }
  request(type, data = {}, timeoutMs = 90000) {
    if (!this.worker) return Promise.reject(codedError('No active model Worker', 'not_ready'));
    const id = ++this.sequence;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => this.terminate('timeout'), timeoutMs);
      this.pending.set(id, { resolve, reject, timer });
      this.worker.postMessage({ id, type, ...data });
    });
  }
  async prepare(candidateId, assetRoot) {
    if (!CANDIDATES.includes(candidateId)) throw codedError('Unknown candidate', 'input_error');
    if (this.worker) throw codedError('Dispose the current candidate first', 'already_active');
    this.worker = this.workerFactory(); this.activeId = candidateId;
    this.worker.onmessage = ({ data }) => {
      if (data.type === 'progress') { this.onProgress(data.value); return; }
      const request = this.pending.get(data.id);
      if (!request) return;
      clearTimeout(request.timer); this.pending.delete(data.id);
      if (data.error) { const e = codedError(data.error.message, data.error.code ?? 'runtime_error'); e.detail = data.error; request.reject(e); }
      else request.resolve(data.value);
    };
    this.worker.onerror = event => this.terminate('runtime_error', event.message ?? 'Worker failure');
    try { const metadata = await this.request('prepare', { candidateId, assetRoot }, 180000); this.ready = true; return metadata; }
    catch (error) { this.terminate(error.code ?? 'runtime_error'); throw error; }
  }
  analyze(data) {
    if (!this.ready) return Promise.reject(codedError('Candidate is not prepared', 'not_ready'));
    if (this.pending.size) return Promise.reject(codedError('Concurrent inference is prohibited', 'busy'));
    return this.request('analyze', data);
  }
  async dispose() {
    if (!this.worker) return { alreadyDisposed: true };
    if (this.pending.size) { this.terminate('cancelled'); return { terminatedDuringWork: true }; }
    try { return await this.request('dispose', {}, 15000); }
    finally { this.terminate('disposed'); }
  }
  terminate(code = 'cancelled', message = code) {
    for (const item of this.pending.values()) { clearTimeout(item.timer); item.reject(codedError(message, code)); }
    this.pending.clear(); this.worker?.terminate(); this.worker = null; this.activeId = null; this.ready = false;
  }
}

export async function sha256(blobOrBuffer) {
  const bytes = blobOrBuffer instanceof Blob ? await blobOrBuffer.arrayBuffer() : blobOrBuffer;
  return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)), x => x.toString(16).padStart(2, '0')).join('');
}
