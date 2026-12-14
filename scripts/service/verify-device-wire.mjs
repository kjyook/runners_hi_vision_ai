import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import { parseDeviceRegistrationView, parseDeviceConnectionView } from '../../packages/contracts/dist/index.js';

// Input is the public JSON captured by real Java HTTP integration tests.
assert.equal(process.argv.length, 3, 'Pass the actual public device response capture');
let rows;
try { rows = JSON.parse(readFileSync(process.argv[2], 'utf8')); }
catch { throw new Error('Invalid public device response capture'); }
assert.ok(Array.isArray(rows) && rows.length > 0 && rows.length <= 1000, 'Invalid response count');
const parsers = { registration: parseDeviceRegistrationView, connection: parseDeviceConnectionView };
const kinds = new Set();
for (const row of rows) {
  assert.ok(row && Object.hasOwn(parsers, row.kind), 'Unsupported device response kind');
  assert.ok(parsers[row.kind](row.data), `Java device response rejected: ${row.kind}`);
  kinds.add(row.kind);
}
assert.equal(kinds.size, 2, 'Registration and connection must both be captured');
console.log(`Java device HTTP wire verified: ${rows.length} responses, ${kinds.size} kinds`);
