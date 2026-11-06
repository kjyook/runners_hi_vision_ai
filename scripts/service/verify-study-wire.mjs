import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  hasServiceKeys, isServiceRecord, validateStudySessionReadResult,
  validateStudySessionCommandResult, validateRecordedSessionEvent, replayStudySession,
} from '../../packages/contracts/dist/index.js';

// Capture only public JSON and event records. Cookies and HTTP headers are not input to this tool.
const file = process.argv[2];
if (!file) throw new Error('Usage: node scripts/service/verify-study-wire.mjs <public-capture.json>');
const capture = JSON.parse(readFileSync(file, 'utf8'));
assert.ok(isServiceRecord(capture) && Array.isArray(capture.responses) && Array.isArray(capture.events));
const kinds = new Set();
const successfulKinds = new Set();
const securityStatuses = { unauthenticated: 401, forbidden: 403, csrf_rejected: 403, temporarily_unavailable: 503 };
for (const row of capture.responses) {
  assert.ok(isServiceRecord(row) && ['read', 'command'].includes(row.kind) && Number.isSafeInteger(row.httpStatus));
  kinds.add(row.kind);
  const body = row.value;
  if (isServiceRecord(body) && hasServiceKeys(body, ['code'])) {
    assert.ok(typeof body.code === 'string' && Object.hasOwn(securityStatuses, body.code));
    assert.equal(row.httpStatus, securityStatuses[body.code]);
    continue;
  }
  const checked = row.kind === 'read' ? validateStudySessionReadResult(body) : validateStudySessionCommandResult(body);
  assert.equal(checked.ok, true, `${row.kind}: shared validator rejected public response`);
  const value = checked.value;
  const statuses = value.status === 'conflict' ? [409]
    : value.status === 'retryable_error' ? [503]
      : value.status === 'rejected' ? value.reason === 'invalid_payload' ? [400, 413, 415]
        : value.reason === 'unauthorized' ? [401, 403] : [403]
        : [200];
  assert.ok(statuses.includes(row.httpStatus), `${row.kind}: HTTP status and domain result disagree`);
  if (row.httpStatus === 200) successfulKinds.add(row.kind);
}
assert.equal(kinds.size, 2, 'Capture must exercise read and command');
assert.equal(successfulKinds.size, 2, 'Capture must include confirmed read and command success');
assert.ok(capture.events.length > 0, 'Capture must include server-emitted session events');
const sessions = new Map();
for (const raw of capture.events) {
  const checked = validateRecordedSessionEvent(raw);
  assert.equal(checked.ok, true, 'Shared validator rejected server-emitted event');
  const event = checked.value;
  const list = sessions.get(event.sessionId) ?? [];
  list.push(event);
  sessions.set(event.sessionId, list);
}
for (const [sessionId, events] of sessions) {
  const dataCutoff = events.map(event => event.receivedAt).sort().at(-1);
  assert.equal(replayStudySession(events, { sessionId, dataCutoff }).status, 'resolved',
    'Public capture must contain a complete, replayable event sequence for each session');
}
console.log(JSON.stringify({ publicResponses: capture.responses.length, emittedEvents: capture.events.length,
  replayedSessions: sessions.size, sharedValidation: 'pass' }));
