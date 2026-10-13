import fsp from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { PREPROCESS, preprocessRasterRgba } from './common.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const digest = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const fixturePath = process.argv[2] ? path.resolve(process.argv[2]) : path.join(root, '.local/vision-classifiers-v2/training/tests/preprocess-fixtures.json');
const fixtureBytes = await fsp.readFile(fixturePath), manifest = JSON.parse(fixtureBytes), results = [];
const profile = { ...PREPROCESS, views: [{ kind: 'full' }, { kind: 'crop', left: 0, top: .35, right: 1, bottom: 1, rounding: 'floor' }] };
for (const fixture of manifest.fixtures) {
  const rgba = await fsp.readFile(fixture.rgba.path);
  if (rgba.length !== fixture.rgba.bytes || digest(rgba) !== fixture.rgba.sha256) throw new Error('Fixture raster bytes/SHA mismatch');
  const result = preprocessRasterRgba(new Uint8Array(rgba), fixture.width, fixture.height, profile);
  const packed = Buffer.from(result.data.buffer, result.data.byteOffset, result.data.byteLength), bytesPerView = 3 * 224 * 224 * 4;
  const actual = { inputSha256: digest(packed), fullViewSha256: digest(packed.subarray(0, bytesPerView)),
    cropViewSha256: digest(packed.subarray(bytesPerView)), cropTop: result.geometry.views[1].crop.top };
  const original = preprocessRasterRgba(new Uint8Array(rgba), fixture.width, fixture.height, PREPROCESS);
  const oneSha = digest(Buffer.from(original.data.buffer, original.data.byteOffset, original.data.byteLength));
  const pass = Object.entries(actual).every(([key, value]) => fixture[key] === value)
    && oneSha === fixture.fullViewSha256 && JSON.stringify(fixture.inputShape) === JSON.stringify([2, 3, 224, 224]);
  results.push({ width: fixture.width, height: fixture.height, rgbaSha256: fixture.rgba.sha256, pass, actual, oneViewSha256: oneSha });
}
const codeSha = digest(await fsp.readFile(fileURLToPath(import.meta.url)));
const commonPath = path.join(root, 'experiments/web-vision-classifiers-v5/web/common.mjs'), commonBytes = await fsp.readFile(commonPath);
const commonSha = digest(commonBytes);
const value = { schemaVersion: 1, status: results.every(value => value.pass) ? 'exact-byte-pass' : 'failed', fixturePath,
  fixtureManifest: { bytes: fixtureBytes.length, sha256: digest(fixtureBytes) }, verifierSourceSha256: codeSha,
  preprocessModule: { path: path.relative(root, commonPath), bytes: commonBytes.length, sha256: commonSha },
  artificialDecodedRasterOnly: true, actualBrowserImageDecodeParity: 'pending', results };
const output = path.join(root, '.local/vision-classifiers-v5/web', `preparation-preprocess-parity-${codeSha.slice(0, 12)}-${commonSha.slice(0, 12)}-${value.fixtureManifest.sha256.slice(0, 12)}.json`);
await fsp.mkdir(path.dirname(output), { recursive: true });
const bytes = JSON.stringify(value, null, 2) + '\n';
try { await fsp.writeFile(output, bytes, { flag: 'wx' }); }
catch (error) { if (error.code !== 'EEXIST' || await fsp.readFile(output, 'utf8') !== bytes) throw error; }
console.log(JSON.stringify({ status: value.status, fixtures: results.length, output, sha256: digest(Buffer.from(bytes)) }));
if (value.status !== 'exact-byte-pass') process.exitCode = 1;
