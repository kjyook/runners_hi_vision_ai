import { createHash } from 'node:crypto';
import { createReadStream, createWriteStream } from 'node:fs';
import { mkdir, stat, rename, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { Readable, Transform } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { MODEL_ASSETS } from './yolo.mjs';

async function existingIntegrity(filename) {
  try {
    const info = await stat(filename);
    const hash = createHash('sha256');
    for await (const chunk of createReadStream(filename)) hash.update(chunk);
    return { bytes: info.size, sha256: hash.digest('hex') };
  } catch (error) {
    if (error.code === 'ENOENT') return null;
    throw error;
  }
}

export async function downloadAssets({
  assetsDir = '.local/vision-candidates-v1/assets/models/yolo',
  receiptPath = '.local/vision-candidates-v1/yolo-implementation/download-receipt.json',
  fetchImpl = globalThis.fetch,
} = {}) {
  await mkdir(assetsDir, { recursive: true });
  await mkdir(path.dirname(receiptPath), { recursive: true });
  const receipt = { schemaVersion: 1, startedAt: new Date().toISOString(), source: 'ultralytics/assets v8.4.0',
    assetDirectory: path.resolve(assetsDir), downloads: [], status: 'running', training: false, conversion: false };
  try {
    for (const asset of MODEL_ASSETS) {
      const filename = path.join(assetsDir, asset.filename);
      const existing = await existingIntegrity(filename);
      if (existing) {
        if (existing.bytes !== asset.bytes || existing.sha256 !== asset.sha256) {
          throw new Error(`Existing ${asset.filename} has unexpected bytes/SHA; preserved without overwrite`);
        }
        receipt.downloads.push({ ...asset, localPath: path.resolve(filename), actualBytes: existing.bytes,
          actualSha256: existing.sha256, status: 'existing_verified', networkBytes: 0 });
        continue;
      }
      const partial = `${filename}.${Date.now()}.part`;
      const record = { ...asset, localPath: path.resolve(filename), partialPath: path.resolve(partial),
        startedAt: new Date().toISOString(), status: 'running' };
      receipt.downloads.push(record);
      console.log(`Downloading ${asset.filename} (${asset.bytes} bytes)`);
      const response = await fetchImpl(asset.url, { signal: AbortSignal.timeout(60000) });
      record.httpStatus = response.status;
      record.finalUrl = response.url;
      if (!response.ok || !response.body) throw new Error(`Model HTTP ${response.status}: ${asset.filename}`);
      const hash = createHash('sha256');
      let bytes = 0;
      const meter = new Transform({ transform(chunk, _encoding, callback) {
        bytes += chunk.length;
        record.receivedBytes = bytes;
        if (bytes > asset.bytes) return callback(new Error(`Oversize asset: ${asset.filename}`));
        hash.update(chunk);
        callback(null, chunk);
      } });
      await pipeline(Readable.fromWeb(response.body), meter, createWriteStream(partial, { flags: 'wx' }));
      const sha256 = hash.digest('hex');
      Object.assign(record, { actualBytes: bytes, actualSha256: sha256, completedAt: new Date().toISOString() });
      if (bytes !== asset.bytes || sha256 !== asset.sha256) {
        record.status = 'integrity_error';
        throw new Error(`Asset bytes/SHA mismatch: ${asset.filename}; partial retained`);
      }
      await rename(partial, filename);
      record.status = 'downloaded_verified';
      record.networkBytes = bytes;
      console.log(`Verified ${asset.filename}: ${sha256}`);
    }
    receipt.status = 'pass';
    receipt.totalVerifiedBytes = receipt.downloads.reduce((sum, entry) => sum + entry.actualBytes, 0);
    return receipt;
  } catch (error) {
    receipt.status = 'failed';
    receipt.error = { name: error.name, message: error.message, cause: error.cause?.message ?? null };
    const active = receipt.downloads.findLast(entry => entry.status === 'running');
    if (active) Object.assign(active, { status: 'download_error', completedAt: new Date().toISOString(), error: receipt.error });
    throw error;
  } finally {
    receipt.completedAt = new Date().toISOString();
    await writeFile(receiptPath, `${JSON.stringify(receipt, null, 2)}\n`);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const args = process.argv.slice(2);
  const allowed = new Set(['--assets-dir', '--receipt']);
  const options = {};
  for (let index = 0; index < args.length; index += 2) {
    const key = args[index];
    if (!allowed.has(key) || !args[index + 1]) throw new Error('Usage: yolo-fetch.mjs [--assets-dir DIR] [--receipt FILE]');
    options[key === '--assets-dir' ? 'assetsDir' : 'receiptPath'] = args[index + 1];
  }
  try {
    const result = await downloadAssets(options);
    console.log(JSON.stringify({ status: result.status, bytes: result.totalVerifiedBytes, files: result.downloads.length }));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
