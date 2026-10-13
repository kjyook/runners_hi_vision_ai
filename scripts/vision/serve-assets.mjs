import { createServer } from 'node:http';
import { createReadStream } from 'node:fs';
import { realpath, stat } from 'node:fs/promises';
import { resolve, extname, sep } from 'node:path';

const root = await realpath(resolve('.local/vision-assets'));
const port = 8765;
const mime = { '.json': 'application/json', '.js': 'text/javascript', '.mjs': 'text/javascript', '.wasm': 'application/wasm', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.png': 'image/png' };
createServer(async (request, response) => {
  if (!['GET', 'HEAD'].includes(request.method)) { response.writeHead(405).end(); return; }
  if (['http://127.0.0.1:3000', 'http://localhost:3000'].includes(request.headers.origin)) {
    response.setHeader('Access-Control-Allow-Origin', request.headers.origin);
    response.setHeader('Timing-Allow-Origin', request.headers.origin);
    response.setHeader('Access-Control-Expose-Headers', 'Content-Range, Content-Length, Accept-Ranges');
    response.setHeader('Vary', 'Origin');
  }
  response.setHeader('Cache-Control', 'no-store');
  try {
    const pathname = decodeURIComponent(new URL(request.url, 'http://127.0.0.1').pathname);
    const path = await realpath(resolve(root, `.${pathname}`));
    if (!path.startsWith(root + sep)) { response.writeHead(403).end(); return; }
    const file = await stat(path);
    if (!file.isFile()) { response.writeHead(404).end(); return; }
    response.setHeader('Accept-Ranges', 'bytes');
    let start = 0, end = file.size - 1, status = 200;
    if (request.headers.range) {
      const match = /^bytes=(\d+)-(\d*)$/.exec(request.headers.range);
      if (!match) { response.writeHead(416, { 'Content-Range': `bytes */${file.size}` }).end(); return; }
      start = Number(match[1]); end = match[2] ? Math.min(Number(match[2]), end) : end;
      if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || start > end || start >= file.size) { response.writeHead(416, { 'Content-Range': `bytes */${file.size}` }).end(); return; }
      status = 206; response.setHeader('Content-Range', `bytes ${start}-${end}/${file.size}`);
    }
    response.writeHead(status, { 'Content-Length': end - start + 1, 'Content-Type': mime[extname(path)] ?? 'application/octet-stream' });
    if (request.method === 'HEAD') response.end();
    else { const stream = createReadStream(path, { start, end }); response.on('close', () => stream.destroy()); stream.on('error', () => response.destroy()); stream.pipe(response); }
    console.log(`${request.method} ${pathname} ${status} body=${end - start + 1}`);
  } catch { response.writeHead(404).end(); }
}).listen(port, '127.0.0.1', () => console.log(`Read-only public experiment assets: http://127.0.0.1:${port}/`));
