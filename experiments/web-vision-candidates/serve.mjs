import http from 'node:http';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
const sourceRoot = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(sourceRoot, '../..');
const localRoot = path.join(repoRoot, '.local/vision-candidates-v1');
const roots = { '/assets/': path.join(localRoot, 'assets'), '/runtime/': path.join(localRoot, 'runtime') };
const mime = { '.html': 'text/html; charset=utf-8', '.mjs': 'text/javascript; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.json': 'application/json', '.wasm': 'application/wasm', '.jpg': 'image/jpeg', '.png': 'image/png' };
await fsp.mkdir(localRoot, { recursive: true });
const journal = path.join(localRoot, 'http-requests.ndjson');
const sha = bytes => crypto.createHash('sha256').update(bytes).digest('hex');

export function resolveRequest(pathname) {
  let decoded; try { decoded = decodeURIComponent(pathname); } catch { return null; }
  const prefix = Object.keys(roots).find(p => decoded.startsWith(p));
  const root = prefix ? roots[prefix] : sourceRoot;
  const relative = prefix ? decoded.slice(prefix.length) : decoded === '/' ? 'index.html' : decoded.slice(1);
  const target = path.resolve(root, relative);
  if (!target.startsWith(root + path.sep)) return null;
  if (!prefix && !/^[a-z0-9-]+\.(mjs|html)$/.test(relative)) return null;
  return target;
}
async function experimentManifest() {
  const names = (await fsp.readdir(sourceRoot)).filter(x => /\.(mjs|html)$/.test(x)).sort();
  const files = await Promise.all(names.map(async name => { const b = await fsp.readFile(path.join(sourceRoot, name)); return { path: `experiments/web-vision-candidates/${name}`, bytes: b.length, sha256: sha(b) }; }));
  return { schema: 'experiment-source-v1', files, aggregate: sha(Buffer.from(JSON.stringify(files))) };
}
const server = http.createServer(async (req, res) => {
  const startedAt = new Date().toISOString(); const url = new URL(req.url, 'http://127.0.0.1:3002');
  let bytesSent = 0;
  res.on('finish', () => fs.appendFile(journal, JSON.stringify({ startedAt, method: req.method, pathname: url.pathname, status: res.statusCode, bytesSent, range: req.headers.range ?? null }) + '\n', () => {}));
  if (req.method !== 'GET' && req.method !== 'HEAD') { res.writeHead(405); res.end(); return; }
  if (url.pathname === '/experiment-manifest.json') {
    const body = Buffer.from(JSON.stringify(await experimentManifest())); bytesSent = body.length;
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); res.end(req.method === 'HEAD' ? undefined : body); return;
  }
  const file = resolveRequest(url.pathname);
  if (!file) { res.writeHead(403); res.end('Forbidden'); return; }
  try {
    const real = await fsp.realpath(file);
    if (![sourceRoot, ...Object.values(roots)].some(root => real.startsWith(root + path.sep))) throw new Error('Outside root');
    const stat = await fsp.stat(real); if (!stat.isFile()) throw new Error('Not a file');
    const headers = { 'Content-Type': mime[path.extname(file)] ?? 'application/octet-stream', 'Content-Length': stat.size, 'Accept-Ranges': 'bytes', 'Cache-Control': url.pathname.startsWith('/assets/models/') || url.pathname.startsWith('/runtime/') ? 'public, max-age=3600' : 'no-store', 'X-Content-Type-Options': 'nosniff' };
    let start = 0, end = stat.size - 1, status = 200;
    if (req.headers.range) {
      const match = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range);
      if (!match) { res.writeHead(416); res.end(); return; }
      start = Number(match[1]); end = match[2] ? Number(match[2]) : end;
      if (start > end || end >= stat.size) { res.writeHead(416); res.end(); return; }
      status = 206; headers['Content-Range'] = `bytes ${start}-${end}/${stat.size}`; headers['Content-Length'] = end - start + 1;
    }
    res.writeHead(status, headers);
    if (req.method === 'HEAD') { res.end(); return; }
    const stream = fs.createReadStream(real, { start, end }); stream.on('data', chunk => { bytesSent += chunk.length; }); stream.on('error', () => res.destroy()); stream.pipe(res);
  } catch { res.writeHead(404, { 'Content-Type': 'text/plain' }); res.end('Not found'); }
});
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const port = Number(process.env.VISION_CANDIDATE_PORT ?? 3002);
  server.listen(port, '127.0.0.1', () => console.log(`Vision candidate experiment: http://127.0.0.1:${port}`));
}
