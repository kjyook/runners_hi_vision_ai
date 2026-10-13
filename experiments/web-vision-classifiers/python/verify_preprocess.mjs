import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import assert from 'node:assert/strict';
import { bilinearLetterboxRgba, rgbaToNormalizedChw } from '../common.mjs';

const manifest = JSON.parse(await readFile('.local/vision-classifiers-v1/training/tests/preprocess-fixtures.json', 'utf8'));
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
for (const fixture of manifest.fixtures) {
  const input = await readFile(fixture.path);
  const output = bilinearLetterboxRgba(input, fixture.width, fixture.height);
  const values = rgbaToNormalizedChw(output.rgba);
  assert.equal(sha(output.rgba), fixture.rgbaOutputSha256, `RGB rounding parity ${fixture.name}`);
  assert.equal(sha(new Uint8Array(values.buffer)), fixture.normalizedChwSha256, `normalized tensor parity ${fixture.name}`);
  console.log(`PASS exact Python/JS preprocessing bytes ${fixture.name}`);
}
