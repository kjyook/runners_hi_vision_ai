import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import {
  parseCreatedStudentResult, parseCreatedTeacherResult, parseUpdatedStudentResult,
  parseStudentTeachersResult, parseManagedAccountsResult, parseDirectoryVersionResult,
  validateRosterPage,
} from '../../packages/contracts/dist/index.js';

// Consume bodies captured by actual Java HTTP tests, not hand-reconstructed JavaScript fixtures.
const parsers = {
  createdStudent: parseCreatedStudentResult, createdTeacher: parseCreatedTeacherResult,
  updatedStudent: parseUpdatedStudentResult, studentTeachers: parseStudentTeachersResult,
  managedAccounts: parseManagedAccountsResult, directoryVersion: parseDirectoryVersionResult,
  rosterPage: (body) => { const result = validateRosterPage(body); return result.ok && result.value.status === 'ready'; },
};
assert.equal(process.argv.length, 3, 'Pass the actual HTTP capture file');
let captures;
try { captures = JSON.parse(readFileSync(process.argv[2], 'utf8')); }
catch { throw new Error('Unable to read a valid HTTP capture'); }
assert.ok(Array.isArray(captures) && captures.length > 0 && captures.length <= 1000, 'Invalid capture list');
const kinds = new Set();
for (const capture of captures) {
  assert.ok(capture && Object.hasOwn(parsers, capture.kind), 'Unsupported response kind');
  assert.ok(parsers[capture.kind](capture.data), `Java response rejected by shared parser: ${capture.kind}`);
  kinds.add(capture.kind);
}
for (const kind of Object.keys(parsers)) assert.ok(kinds.has(kind), `Missing actual response kind: ${kind}`);
console.log(`Java HTTP wire verified: ${captures.length} responses, ${kinds.size} kinds`);
