import http from 'node:http';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { AXES, SPLITS, recordsToCsv, validateModel } from './common.mjs';

const sourceRoot = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(sourceRoot, '../../..');
const localRoot = path.join(repoRoot, '.local/vision-classifiers-v3');
const legacyRoot = path.join(repoRoot, '.local/vision-candidates-v1');
export const EXPERIMENT_VERSION = 'vision-classifiers-v3';
export const PARENT_SOURCE_SHA256 = '7667fca80921a346ff78bab7f53030c5aa6144f40b52adf1585ef8821099b92f';
const sha = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const baseHeaders = { 'Cross-Origin-Opener-Policy': 'same-origin', 'Cross-Origin-Embedder-Policy': 'require-corp',
  'Cross-Origin-Resource-Policy': 'same-origin', 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-store' };
const mime = { '.html': 'text/html; charset=utf-8', '.mjs': 'text/javascript; charset=utf-8', '.json': 'application/json',
  '.wasm': 'application/wasm', '.onnx': 'application/octet-stream', '.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.webp': 'image/webp' };
export async function fileIntegrity(filename) {
  const stat = await fsp.stat(filename);
  if (!stat.isFile()) throw new Error('Not a regular file');
  const hash = crypto.createHash('sha256');
  for await (const chunk of fs.createReadStream(filename)) hash.update(chunk);
  return { bytes: stat.size, sha256: hash.digest('hex') };
}
export async function collectSourceManifest() {
  const entries = [];
  for (const name of (await fsp.readdir(sourceRoot)).filter(name => /\.(mjs|html|md)$/.test(name)).sort()) {
    const filename = path.join(sourceRoot, name), bytes = await fsp.readFile(filename);
    entries.push({ path: path.relative(repoRoot, filename), bytes: bytes.length, sha256: sha(bytes) });
  }
  return { schemaVersion: 1, experimentVersion: EXPERIMENT_VERSION, parentAggregateSha256: PARENT_SOURCE_SHA256,
    files: entries, aggregateSha256: sha(Buffer.from(JSON.stringify(entries))), recordedAt: new Date().toISOString() };
}
const safeId = value => typeof value === 'string' && /^[A-Za-z0-9_-]+$/.test(value);
const hiddenPaths = value => {
  if (Array.isArray(value)) return value.map(hiddenPaths);
  if (value && typeof value === 'object') return Object.fromEntries(Object.entries(value)
    .filter(([key]) => !/(^path$|path$|paths$)/i.test(key)).map(([key, child]) => [key, hiddenPaths(child)]));
  return value;
};
const fileRooted = (root, relative) => {
  const target = path.resolve(root, relative);
  return target.startsWith(path.resolve(root) + path.sep) ? target : null;
};
async function insideRealRoot(filename, root) {
  const real = await fsp.realpath(filename), rootReal = await fsp.realpath(root);
  if (!real.startsWith(rootReal + path.sep)) throw new Error('Symlink outside permitted root');
  return real;
}
export function createExperimentServer({
  datasetManifestPath = path.join(localRoot, 'integration/evaluation-and-diagnostics.json'),
  modelManifestPath = path.join(localRoot, 'integration/model-manifest.json'),
  resultsRoot = path.join(localRoot, 'web'),
  runtimeRoot = path.join(legacyRoot, 'runtime/ort'),
} = {}) {
  const journal = path.join(resultsRoot, 'http-requests.ndjson');
  const runtimeIntegrity = new Map();
  async function dataset() {
    const bytes = await fsp.readFile(datasetManifestPath), manifest = JSON.parse(bytes);
    if (!Array.isArray(manifest.samples) || !manifest.datasetId) throw new Error('Invalid dataset manifest');
    const ids = new Set(), samples = [];
    for (const sample of manifest.samples) {
      if (!safeId(sample.sampleId) || ids.has(sample.sampleId) || !SPLITS.includes(sample.split)
        || !AXES.every(axis => ['yes', 'no', 'unknown'].includes(sample.labels?.[axis]))) throw new Error('Invalid dataset sample contract');
      ids.add(sample.sampleId);
      const absolute = path.isAbsolute(sample.path) ? sample.path : path.resolve(repoRoot, sample.path);
      const integrity = await fileIntegrity(absolute);
      if (sample.sha256 && sample.sha256 !== integrity.sha256) throw new Error(`Dataset SHA mismatch: ${sample.sampleId}`);
      samples.push({ ...hiddenPaths(sample), imageUrl: `/dataset/${sample.sampleId}`, bytes: integrity.bytes, sha256: integrity.sha256 });
    }
    return { public: { ...hiddenPaths(manifest), samples, originalManifest: { bytes: bytes.length, sha256: sha(bytes) },
      imageSetSha256: sha(Buffer.from(JSON.stringify(samples.map(sample => ({ sampleId: sample.sampleId, bytes: sample.bytes, sha256: sample.sha256 }))))),
      sourceKind: 'local_manifest_mapped_images' }, raw: manifest };
  }
  async function models() {
    const bytes = await fsp.readFile(modelManifestPath), manifest = JSON.parse(bytes);
    if (!Array.isArray(manifest.models)) throw new Error('Invalid model manifest');
    const entries = [], ids = new Set();
    for (const model of manifest.models) {
      if (!safeId(model.modelId) || ids.has(model.modelId) || !model.onnx?.path) throw new Error('Invalid or duplicate model entry');
      ids.add(model.modelId);
      const absolute = path.isAbsolute(model.onnx.path) ? model.onnx.path : path.resolve(repoRoot, model.onnx.path);
      const real = await insideRealRoot(absolute, path.dirname(modelManifestPath));
      const integrity = await fileIntegrity(real);
      if (model.onnx.bytes !== integrity.bytes || model.onnx.sha256 !== integrity.sha256) throw new Error(`Model integrity mismatch: ${model.modelId}`);
      const entry = { ...hiddenPaths(model), onnx: { ...hiddenPaths(model.onnx), ...integrity, url: `/models/${model.modelId}.onnx` } };
      validateModel(entry); entries.push(entry);
    }
    return { public: { ...hiddenPaths(manifest), models: entries, originalManifest: { bytes: bytes.length, sha256: sha(bytes) } }, raw: manifest };
  }
  async function runtimeManifest() {
    const files = [];
    for (const name of (await fsp.readdir(runtimeRoot)).filter(name => /^ort[\w.-]+\.(mjs|wasm)$/.test(name)).sort()) {
      const filename = await insideRealRoot(path.join(runtimeRoot, name), runtimeRoot);
      const stat = await fsp.stat(filename), key = `${stat.size}:${stat.mtimeMs}`;
      let cache = runtimeIntegrity.get(name);
      if (!cache || cache.key !== key) { cache = { key, ...await fileIntegrity(filename) }; runtimeIntegrity.set(name, cache); }
      files.push({ url: `/runtime/ort/${name}`, bytes: cache.bytes, sha256: cache.sha256 });
    }
    return { schemaVersion: 1, files, meaning: 'Available pinned runtime files; sum only actual-request URLs, not every available variant',
      aggregateSha256: sha(Buffer.from(JSON.stringify(files))) };
  }
  const server = http.createServer(async (req, res) => {
    const startedAt = new Date().toISOString(), url = new URL(req.url, 'http://127.0.0.1:3005');
    let bytesSent = 0;
    res.on('finish', () => fsp.mkdir(resultsRoot, { recursive: true }).then(() => fsp.appendFile(journal,
      JSON.stringify({ startedAt, method: req.method, pathname: url.pathname, status: res.statusCode, bytesSent }) + '\n')).catch(() => {}));
    const sendJson = (status, value) => {
      const body = Buffer.from(JSON.stringify(value)); bytesSent = body.length;
      res.writeHead(status, { ...baseHeaders, 'Content-Type': 'application/json', 'Content-Length': body.length });
      res.end(req.method === 'HEAD' ? undefined : body);
    };
    try {
      if (req.method === 'POST' && url.pathname === '/results') {
        let size = 0; const chunks = [];
        for await (const chunk of req) { size += chunk.length; if (size > 32 * 1024 * 1024) { sendJson(413, { error: 'Result exceeds 32MiB' }); return; } chunks.push(chunk); }
        const value = JSON.parse(Buffer.concat(chunks));
        if (!safeId(value.runId) || value.schemaVersion !== 1 || value.experimentVersion !== EXPERIMENT_VERSION
          || !Array.isArray(value.records)) { sendJson(400, { error: 'Invalid v3 run result' }); return; }
        await fsp.mkdir(resultsRoot, { recursive: true });
        const json = Buffer.from(JSON.stringify(value, null, 2) + '\n'), csv = Buffer.from(recordsToCsv(value.records));
        await fsp.writeFile(path.join(resultsRoot, `${value.runId}.json`), json, { flag: 'wx' });
        await fsp.writeFile(path.join(resultsRoot, `${value.runId}.csv`), csv, { flag: 'wx' });
        sendJson(201, { runId: value.runId, json: { filename: `${value.runId}.json`, bytes: json.length, sha256: sha(json) },
          csv: { filename: `${value.runId}.csv`, bytes: csv.length, sha256: sha(csv) } }); return;
      }
      if (!['GET', 'HEAD'].includes(req.method)) { sendJson(405, { error: 'Method not allowed' }); return; }
      if (url.pathname === '/dataset/manifest.json') { sendJson(200, (await dataset()).public); return; }
      if (url.pathname === '/models/manifest.json') { sendJson(200, (await models()).public); return; }
      if (url.pathname === '/runtime-manifest.json') { sendJson(200, await runtimeManifest()); return; }
      if (url.pathname === '/experiment-manifest.json') { sendJson(200, await collectSourceManifest()); return; }
      if (url.pathname === '/results/index.json') {
        const entries = [];
        for (const filename of (await fsp.readdir(resultsRoot).catch(error => error.code === 'ENOENT' ? [] : Promise.reject(error)))
          .filter(name => /^[A-Za-z0-9_-]+\.json$/.test(name)).sort()) {
          const bytes = await fsp.readFile(await insideRealRoot(path.join(resultsRoot, filename), resultsRoot));
          let value; try { value = JSON.parse(bytes); } catch { continue; }
          if (value.experimentVersion === EXPERIMENT_VERSION && safeId(value.runId) && Array.isArray(value.records)) {
            entries.push({ runId: value.runId, modelId: value.modelId ?? null, provider: value.provider ?? null,
              status: value.status, phase: value.phase, completedAt: value.completedAt,
              type: value.type ?? 'inference-batch', url: `/results/${value.runId}.json`, bytes: bytes.length, sha256: sha(bytes) });
          }
        }
        sendJson(200, { schemaVersion: 1, experimentVersion: EXPERIMENT_VERSION, entries }); return;
      }
      let filename = null, permittedRoot = null;
      const decoded = decodeURIComponent(url.pathname);
      if (decoded === '/' || /^\/[a-z][a-z0-9-]*\.(mjs|html)$/.test(decoded)) {
        filename = fileRooted(sourceRoot, decoded === '/' ? 'index.html' : decoded.slice(1)); permittedRoot = sourceRoot;
      } else if (/^\/dataset\/[A-Za-z0-9_-]+$/.test(decoded)) {
        const id = decoded.slice('/dataset/'.length), manifest = JSON.parse(await fsp.readFile(datasetManifestPath));
        const sample = manifest.samples.find(sample => sample.sampleId === id);
        if (sample) filename = path.isAbsolute(sample.path) ? sample.path : path.resolve(repoRoot, sample.path);
      } else if (/^\/models\/[A-Za-z0-9_-]+\.onnx$/.test(decoded)) {
        const id = decoded.slice('/models/'.length, -'.onnx'.length), manifest = JSON.parse(await fsp.readFile(modelManifestPath));
        const model = manifest.models.find(model => model.modelId === id);
        if (model) { filename = path.isAbsolute(model.onnx.path) ? model.onnx.path : path.resolve(repoRoot, model.onnx.path); permittedRoot = path.dirname(modelManifestPath); }
      } else if (/^\/runtime\/ort\/ort[\w.-]+\.(mjs|wasm)$/.test(decoded)) {
        filename = fileRooted(runtimeRoot, decoded.slice('/runtime/ort/'.length)); permittedRoot = runtimeRoot;
      } else if (/^\/results\/[A-Za-z0-9_-]+\.json$/.test(decoded)) {
        permittedRoot = resultsRoot; filename = fileRooted(resultsRoot, path.basename(decoded));
      }
      if (!filename) { sendJson(404, { error: 'Unknown route' }); return; }
      const real = permittedRoot ? await insideRealRoot(filename, permittedRoot) : await fsp.realpath(filename);
      const stat = await fsp.stat(real); if (!stat.isFile()) throw new Error('Not a file');
      const headers = { ...baseHeaders, 'Content-Type': mime[path.extname(filename).toLowerCase()] ?? 'application/octet-stream',
        'Content-Length': stat.size, 'Accept-Ranges': 'bytes' };
      let start = 0, end = stat.size - 1, status = 200;
      if (req.headers.range) {
        const match = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range);
        if (!match) { sendJson(416, { error: 'Invalid range' }); return; }
        start = Number(match[1]); end = match[2] ? Number(match[2]) : end;
        if (start > end || end >= stat.size) { sendJson(416, { error: 'Range outside file' }); return; }
        status = 206; headers['Content-Range'] = `bytes ${start}-${end}/${stat.size}`; headers['Content-Length'] = end - start + 1;
      }
      res.writeHead(status, headers);
      if (req.method === 'HEAD') { res.end(); return; }
      const stream = fs.createReadStream(real, { start, end });
      stream.on('data', chunk => { bytesSent += chunk.length; }); stream.on('error', () => res.destroy()); stream.pipe(res);
    } catch (error) { if (!res.headersSent) sendJson(error.code === 'ENOENT' ? 404 : error.code === 'EEXIST' ? 409 : 400, { error: error.message }); else res.destroy(); }
  });
  return server;
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const server = createExperimentServer({
    datasetManifestPath: process.env.VISION_CLASSIFIER_V3_DATASET_MANIFEST ?? path.join(localRoot, 'integration/evaluation-and-diagnostics.json'),
    modelManifestPath: process.env.VISION_CLASSIFIER_V3_MODEL_MANIFEST ?? path.join(localRoot, 'integration/model-manifest.json'),
    runtimeRoot: process.env.VISION_CLASSIFIER_V3_RUNTIME_ROOT ?? path.join(legacyRoot, 'runtime/ort'),
  });
  const port = Number(process.env.VISION_CLASSIFIER_V3_PORT ?? 3005);
  server.listen(port, '127.0.0.1', () => console.log(`Classifier v3 experiment: http://127.0.0.1:${port}`));
}
