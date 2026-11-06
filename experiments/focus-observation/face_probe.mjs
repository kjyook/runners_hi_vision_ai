// Isolated loopback Chrome test. Only this process's child/profile is closed.
import {createServer} from 'node:http';
import {spawn} from 'node:child_process';
import {createHash, randomUUID} from 'node:crypto';
import {readFileSync, readdirSync, realpathSync, mkdirSync, writeFileSync} from 'node:fs';
import {dirname, resolve} from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(HERE, '../..');
const hash = path => createHash('sha256').update(readFileSync(path)).digest('hex');

export function validateResult(data, manifest) {
  if (!data || typeof data !== 'object') throw new Error('Missing result');
  if (data.token !== manifest.token || JSON.stringify(data.source) !== JSON.stringify(manifest.source)) {
    throw new Error('Source identity mismatch');
  }
  if (!Array.isArray(data.rows) || data.rows.length !== manifest.samples.length) throw new Error('Row count mismatch');
  data.rows.forEach((row, index) => {
    const sample = manifest.samples[index];
    if (row.sampleId !== sample.sampleId || row.sha256 !== sample.sha256) throw new Error('Image identity mismatch');
    if (!['ok', 'failed'].includes(row.status) || !Array.isArray(row.faces) || row.faces.length > 4) throw new Error('Invalid result');
    if (!Number.isFinite(row.milliseconds) || row.milliseconds < 0) throw new Error('Invalid timing');
    if (row.status === 'failed' && row.faces.length) throw new Error('Failed inference has faces');
    if (row.status === 'ok' && (!Number.isInteger(row.width) || row.width <= 0 ||
        !Number.isInteger(row.height) || row.height <= 0)) throw new Error('Invalid dimensions');
    for (const face of row.faces) {
      if (!Array.isArray(face.landmarks) || face.landmarks.length !== 478 ||
          face.landmarks.some(p => !Array.isArray(p) || p.length !== 3 || !p.every(Number.isFinite))) throw new Error('Invalid landmarks');
      if (face.transform && (face.transform.rows !== 4 || face.transform.columns !== 4 ||
          !Array.isArray(face.transform.data) || face.transform.data.length !== 16 ||
          !face.transform.data.every(Number.isFinite))) throw new Error('Invalid transform');
    }
  });
}

export async function run({input, out, chrome, timeoutMs = 90000}) {
  mkdirSync(out, {recursive: false});
  const runtime = realpathSync(resolve(ROOT, 'frontend/node_modules/@mediapipe/tasks-vision'));
  const model = resolve(ROOT, '.local/focus-observation-v1/face-geometry/assets/face_landmarker.task');
  const images = JSON.parse(readFileSync(input, 'utf8')).samples;
  const files = new Map([['/', resolve(HERE, 'face_probe.html')], ['/probe.mjs', resolve(HERE, 'face_probe_browser.mjs')],
    ['/runtime/vision_bundle.mjs', resolve(runtime, 'vision_bundle.mjs')], ['/model.task', model]]);
  for (const name of readdirSync(resolve(runtime, 'wasm'))) {
    if (/\.(wasm|js)$/.test(name)) files.set(`/runtime/wasm/${name}`, resolve(runtime, 'wasm', name));
  }
  const samples = images.map((row, index) => {
    if (hash(row.path) !== row.sha256) throw new Error(`Changed image: ${row.sampleId}`);
    const url = `/image/${index}.png`; files.set(url, row.path);
    return {sampleId: row.sampleId, sha256: row.sha256, url};
  });
  if (new Set(samples.map(s => s.sampleId)).size !== samples.length) throw new Error('Duplicate image ID');
  const source = Object.fromEntries([input, fileURLToPath(import.meta.url), resolve(runtime, 'package.json'), ...files.values()]
    .map(path => [path, hash(path)]));
  const manifest = {token: randomUUID(), source, samples};
  writeFileSync(resolve(out, 'before.json'), JSON.stringify({input, source, samples,
    runtimeVersion: JSON.parse(readFileSync(resolve(runtime, 'package.json'), 'utf8')).version,
    purpose: 'Face geometry only; landmarks are not gaze truth or visibility truth'}, null, 2), {flag: 'wx'});
  let fulfill, reject;
  const complete = new Promise((yes, no) => {fulfill = yes; reject = no;});
  // Install the handler before launching Chrome to avoid unhandled rejections.
  complete.catch(() => {});
  let origin;
  const server = createServer(async (req, res) => {
    const send = (code, body, type = 'application/json') => {
      res.writeHead(code, {'Content-Type': type, 'Cache-Control': 'no-store',
        'Content-Security-Policy': "connect-src 'self'; img-src 'self' blob:; script-src 'self' 'unsafe-eval' 'wasm-unsafe-eval'; worker-src 'self' blob:"});
      res.end(body);
    };
    try {
      if (req.method === 'GET') {
        if (req.url === '/manifest.json') return send(200, JSON.stringify(manifest));
        const path = files.get(req.url);
        if (!path) return send(404, 'not found', 'text/plain');
        const type = path.endsWith('.wasm') ? 'application/wasm' : /\.(mjs|js)$/.test(path) ? 'text/javascript' :
          req.url === '/' ? 'text/html; charset=utf-8' : req.url.startsWith('/image/') ? 'image/png' : 'application/octet-stream';
        return send(200, readFileSync(path), type);
      }
      if (req.method !== 'POST' || !['/result', '/failure'].includes(req.url) || req.headers.origin !== origin) return send(400, 'bad request');
      const chunks = []; let size = 0;
      for await (const chunk of req) {
        size += chunk.length;
        if (size > 100_000_000) throw new Error('Result too large');
        chunks.push(chunk);
      }
      const body = Buffer.concat(chunks).toString('utf8');
      if (req.url === '/failure') {reject(new Error(body)); return send(200, '{}');}
      const data = JSON.parse(body); validateResult(data, manifest);
      for (const [path, expected] of Object.entries(source)) if (hash(path) !== expected) throw new Error(`Source changed: ${path}`);
      delete data.token;
      writeFileSync(resolve(out, 'result.json'), JSON.stringify(data), {flag: 'wx'});
      send(200, '{}'); fulfill(data);
    } catch (error) {send(400, String(error), 'text/plain'); reject(error);}
  });
  await new Promise((yes, no) => {server.once('error', no); server.listen(0, '127.0.0.1', yes);});
  origin = `http://127.0.0.1:${server.address().port}`;
  const profile = resolve(out, 'chrome-profile');
  const browser = spawn(chrome, ['--headless=new', '--disable-background-networking', '--no-first-run',
    '--no-default-browser-check', '--renderer-process-limit=1', `--user-data-dir=${profile}`, origin], {stdio: ['ignore', 'ignore', 'pipe']});
  let stderr = '';
  const browserExit = new Promise(yes => {browser.once('exit', yes); browser.once('error', yes);});
  browser.stderr.on('data', chunk => {stderr = (stderr+chunk.toString()).slice(-20000);});
  browser.on('error', reject);
  browser.on('exit', (code, signal) => {reject(new Error(`Chrome exited before completion: ${code}/${signal}`));});
  const timer = setTimeout(() => reject(new Error('Chrome probe timeout')), timeoutMs);
  try {
    const result = await complete;
    console.log(JSON.stringify({out, images: result.rows.length, faces: result.rows.reduce((s, r) => s+r.faces.length, 0),
      failed: result.rows.filter(r => r.status === 'failed').length, totalMs: result.totalMs, userAgent: result.userAgent}));
  } finally {
    clearTimeout(timer);
    writeFileSync(resolve(out, 'chrome.log'), stderr, {flag: 'wx'});
    if (browser.exitCode === null && browser.signalCode === null) browser.kill('SIGTERM');
    let cleanupTimer;
    const exited = await Promise.race([browserExit.then(() => true),
      new Promise(yes => {cleanupTimer = setTimeout(() => yes(false), 5000);})]);
    clearTimeout(cleanupTimer);
    await new Promise(yes => server.close(yes));
    writeFileSync(resolve(out, 'cleanup.json'), JSON.stringify({ownBrowserPid: browser.pid,
      ownBrowserExited: exited, serverClosed: true, unrelatedProcessesTouched: false}), {flag: 'wx'});
    if (!exited) throw new Error(`Own Chrome child did not exit: ${browser.pid}`);
  }
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  const args = process.argv.slice(2);
  if (args.length !== 2) throw new Error('Usage: node face_probe.mjs <manifest> <new output directory>');
  await run({input: resolve(args[0]), out: resolve(args[1]), chrome: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'});
}
