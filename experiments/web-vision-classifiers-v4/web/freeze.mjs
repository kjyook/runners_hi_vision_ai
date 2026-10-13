import fsp from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { collectSourceManifest } from './serve.mjs';

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const digest = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
export async function freezeSource(destination = path.join(repoRoot, '.local/vision-classifiers-v4/web/source-snapshots')) {
  const source = await collectSourceManifest(), root = path.join(destination, source.aggregateSha256);
  for (const entry of source.files) {
    const bytes = await fsp.readFile(path.join(repoRoot, entry.path));
    if (bytes.length !== entry.bytes || digest(bytes) !== entry.sha256) throw new Error('Source changed while freezing');
    const target = path.join(root, entry.path); await fsp.mkdir(path.dirname(target), { recursive: true });
    try { await fsp.writeFile(target, bytes, { flag: 'wx' }); }
    catch (error) { if (error.code !== 'EEXIST' || digest(await fsp.readFile(target)) !== entry.sha256) throw error; }
  }
  const manifest = path.join(root, 'original-source.json');
  try { await fsp.writeFile(manifest, JSON.stringify(source, null, 2) + '\n', { flag: 'wx' }); }
  catch (error) {
    if (error.code !== 'EEXIST' || JSON.parse(await fsp.readFile(manifest)).aggregateSha256 !== source.aggregateSha256) throw error;
  }
  const after = await collectSourceManifest();
  if (after.aggregateSha256 !== source.aggregateSha256) throw new Error('Source changed before freeze completed');
  return { sourceSha256: source.aggregateSha256, root, manifest, files: source.files.length };
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) console.log(JSON.stringify(await freezeSource()));
