import test from 'node:test';
import assert from 'node:assert/strict';
import fsp from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { freezeSource } from './freeze.mjs';
test('source freeze preserves exact included bytes, reuses identical snapshots, and refuses a tampered prior snapshot', async () => {
  const parent = path.resolve('.local/vision-classifiers-v3/web/preparation-fixtures'); await fsp.mkdir(parent, { recursive: true });
  const destination = await fsp.mkdtemp(path.join(parent, 'freeze-'));
  const receipt = await freezeSource(destination), second = await freezeSource(destination);
  assert.equal(receipt.sourceSha256, second.sourceSha256);
  const manifest = JSON.parse(await fsp.readFile(receipt.manifest));
  for (const entry of manifest.files) {
    const bytes = await fsp.readFile(path.join(receipt.root, entry.path));
    assert.equal(bytes.length, entry.bytes); assert.equal(crypto.createHash('sha256').update(bytes).digest('hex'), entry.sha256);
  }
  const target = path.join(receipt.root, manifest.files[0].path); await fsp.writeFile(target, 'tampered-fixture');
  await assert.rejects(freezeSource(destination));
  assert.equal(await fsp.readFile(target, 'utf8'), 'tampered-fixture');
});
