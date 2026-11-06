/* global structuredClone */
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { createRequire } from 'node:module';
import { fileURLToPath, URL } from 'node:url';
import {
  createIdentityFixture, createSessionFixture, createServerAccessContext,
  validateStudySessionQuery, validateStudySessionCommand, validateStudySessionState,
  validateStudySessionSnapshot, validateStudySessionCommandResult, validateRecordedSessionEvent,
} from '../../packages/contracts/dist/index.js';

// The preserved implementation is the oracle. No Java output is used to generate expectations.
const require = createRequire(import.meta.url);
const { StudySessionService } = require('../../backend/dist/study/service.js');
const root = new URL('../../', import.meta.url);
const hash = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const sourceFiles = [
  'backend/src/study/service.ts', 'backend/src/study/repository.ts',
  'packages/contracts/src/service/study-commands.ts', 'packages/contracts/src/service/study-session.ts',
  'packages/contracts/src/service/identity.ts', 'packages/contracts/src/service/access.ts',
  'packages/contracts/src/service/fixtures.ts',
];
const scope = { facilityId: 'facility-a', studentId: 'student-a' };
const query = { ...scope, deviceId: 'device-a', clientInstanceId: 'tab-a' };
const now = '2026-11-03T03:02:00.000Z';
const startedAt = '2026-11-03T03:00:00.000Z';
const initial = { schemaVersion: 1, ...scope, revision: 0, session: null };
const state = (status = 'active', revision = 1, sequence = revision) => ({
  schemaVersion: 1, ...scope, revision,
  session: { sessionId: 'existing-session', deviceId: query.deviceId, writerInstanceId: query.clientInstanceId,
    state: status, lastSequence: sequence, startedAt,
    updatedAt: sequence === 1 ? startedAt : '2026-11-03T03:01:00.000Z',
    endedAt: status === 'ended' ? '2026-11-03T03:01:00.000Z' : null },
});
const command = (overrides = {}) => ({ ...query, schemaVersion: 1, commandId: 'new-command',
  kind: 'start', expectedRevision: 0, sessionId: null, ...overrides });

// This is a detached in-memory transaction port, not a persistence/authority substitute.
function harness(initialState, prior = null) {
  let current = structuredClone(initialState);
  let commands = prior ? [structuredClone(prior)] : [];
  let events = [];
  let clock = now;
  const service = new StudySessionService({
    clock: { now: () => clock },
    access: { resolve: async (_credential, at) => {
      const context = createServerAccessContext({ directory: createIdentityFixture(), session: createSessionFixture() }, at);
      assert.equal(context.ok, true, 'Fictional authority fixture must be valid');
      return context.value;
    } },
    devices: { authorize: async binding => ({ status: 'verified', binding: { ...binding } }) },
    repository: { transaction: async operation => {
      const previous = structuredClone({ current, commands, events });
      try {
        return operation({
          getState: () => structuredClone(current),
          getCommand: id => structuredClone(commands.find(item => item.command.commandId === id) ?? null),
          putState: value => { current = structuredClone(value); },
          appendEvent: value => { events.push(structuredClone(value)); },
          putCommand: value => { commands.push(structuredClone(value)); },
          listEvents: id => structuredClone(events.filter(event => event.sessionId === id)),
        });
      } catch (error) {
        ({ current, commands, events } = previous);
        throw error;
      }
    } },
  });
  return { service, setNow: value => { clock = value; }, records: () => structuredClone({ current, commands, events }) };
}

const definitions = [];
function add(name, initialState, input, expectedStatus, expectedReason = null, at = now, prior = null) {
  definitions.push({ name, initialState, command: input, expectedStatus, expectedReason, now: at, prior });
}
add('first-start', initial, command(), 'applied');
add('long-identifiers', initial, command({ commandId: 'x'.repeat(128), clientInstanceId: 'y'.repeat(128) }), 'applied');
for (const status of ['active', 'paused', 'ended']) {
  const current = state(status, status === 'active' ? 1 : status === 'paused' ? 2 : 3);
  for (const kind of ['start', 'pause', 'resume', 'end']) {
    const valid = kind === 'start' ? status === 'ended'
      : status !== 'ended' && (kind === 'end' || kind === 'pause' && status === 'active' || kind === 'resume' && status === 'paused');
    add(`${status}-${kind}`, current, command({ kind, expectedRevision: current.revision,
      sessionId: kind === 'start' ? null : current.session.sessionId }), valid ? 'applied' : 'conflict', valid ? null : 'invalid_transition');
  }
}
for (const kind of ['pause', 'resume', 'end'])
  add(`no-session-${kind}`, initial, command({ kind, sessionId: 'missing-session' }), 'conflict', 'session_conflict');
for (const [name, overrides, reason] of [
  ['revision-precedes-session', { kind: 'pause', expectedRevision: 0, sessionId: 'foreign-session' }, 'revision_conflict'],
  ['session-precedes-writer', { kind: 'pause', expectedRevision: 1, sessionId: 'foreign-session', deviceId: 'device-b' }, 'session_conflict'],
  ['foreign-writer-pause', { kind: 'pause', expectedRevision: 1, sessionId: 'existing-session', clientInstanceId: 'tab-b' }, 'writer_conflict'],
  ['foreign-device-pause', { kind: 'pause', expectedRevision: 1, sessionId: 'existing-session', deviceId: 'device-b' }, 'writer_conflict'],
]) add(name, state(), command(overrides), 'conflict', reason);
add('foreign-device-end-keeps-original-owner', state(), command({ kind: 'end', expectedRevision: 1,
  sessionId: 'existing-session', deviceId: 'device-b', clientInstanceId: 'tab-b' }), 'applied');
add('foreign-writer-resume', state('paused', 2), command({ kind: 'resume', expectedRevision: 2,
  sessionId: 'existing-session', clientInstanceId: 'tab-b' }), 'conflict', 'writer_conflict');
add('invalid-transition-precedes-writer', state('paused', 2), command({ kind: 'pause', expectedRevision: 2,
  sessionId: 'existing-session', clientInstanceId: 'tab-b' }), 'conflict', 'invalid_transition');
add('same-millisecond-pause', state(), command({ kind: 'pause', expectedRevision: 1,
  sessionId: 'existing-session' }), 'applied', null, startedAt);
add('clock-before-persisted-state', state('paused', 2), command({ kind: 'resume', expectedRevision: 2,
  sessionId: 'existing-session' }), 'retryable_error', 'dependency_failure', startedAt);
add('student-revision-overflow', state('ended', Number.MAX_SAFE_INTEGER, 3), command({ expectedRevision: Number.MAX_SAFE_INTEGER }),
  'retryable_error', 'dependency_failure');
add('sequence-overflow', state('active', Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER), command({ kind: 'end',
  expectedRevision: Number.MAX_SAFE_INTEGER, sessionId: 'existing-session' }), 'retryable_error', 'dependency_failure');
add('new-session-resets-sequence-only', state('ended', 20, 3), command({ expectedRevision: 20 }), 'applied');
const original = command({ commandId: 'original-start' });
const originalReceipt = { commandId: original.commandId, appliedRevision: 1, sessionId: 'existing-session', eventId: 'original-event' };
const prior = { accountId: 'student-account-a', command: original, receipt: originalReceipt };
add('duplicate-returns-current-ended-snapshot', state('ended', 2, 2), original, 'duplicate', null, now, prior);
add('duplicate-before-revision-check', state(), original, 'duplicate', null, now, prior);
add('same-id-different-body', state(), { ...original, clientInstanceId: 'tab-b' }, 'conflict', 'idempotency_conflict', now, prior);
add('global-id-foreign-account', initial, original, 'conflict', 'idempotency_conflict', now,
  { ...prior, accountId: 'student-account-b' });
add('global-id-foreign-student', initial, original, 'conflict', 'idempotency_conflict', now,
  { ...prior, command: { ...original, studentId: 'student-b' } });

// Deterministic test IDs are injected only into the oracle process, not production code.
const originalUuid = crypto.randomUUID;
let id = 0;
crypto.randomUUID = () => `00000000-0000-4000-8000-${(++id).toString(16).padStart(12, '0')}`;
const cases = [];
const serviceCases = [];
try {
  for (const definition of definitions) {
    const h = harness(definition.initialState, definition.prior);
    h.setNow(definition.now);
    const expected = await h.service.command(definition.command, 'fixture-student');
    assert.equal(validateStudySessionCommandResult(expected).ok, true, definition.name);
    assert.equal(expected.status, definition.expectedStatus, definition.name);
    if (definition.expectedReason) assert.equal(expected.reason, definition.expectedReason, definition.name);
    const records = h.records();
    const value = { name: definition.name, initialState: definition.initialState, command: definition.command,
      now: definition.now, sessionId: expected.sessionId ?? definition.initialState.session?.sessionId ?? null,
      eventId: expected.eventId ?? null, expected, expectedState: records.current, expectedEvents: records.events };
    if (definition.prior) serviceCases.push({ ...value, prior: definition.prior });
    else cases.push(value);
  }
} finally { crypto.randomUUID = originalUuid; }

const validators = { query: validateStudySessionQuery, command: validateStudySessionCommand,
  state: validateStudySessionState, snapshot: validateStudySessionSnapshot, event: validateRecordedSessionEvent };
const wireCases = [];
const wire = (name, kind, value) => wireCases.push({ name, kind, rawJson: JSON.stringify(value), expectedOk: validators[kind](value).ok });
const baselineValues = { query, command: command(), state: state(), snapshot: { ...state(), observedAt: now }, event: cases[0].expectedEvents[0] };
for (const [kind, value] of Object.entries(baselineValues)) {
  wire(`${kind}-valid`, kind, value);
  wire(`${kind}-extra`, kind, { ...value, extra: true });
  wire(`${kind}-array`, kind, []);
  wire(`${kind}-null`, kind, null);
  for (const key of Object.keys(value)) {
    const missing = { ...value }; delete missing[key]; wire(`${kind}-missing-${key}`, kind, missing);
  }
}
for (const value of ['x', 'x'.repeat(128), 'x'.repeat(129), '_lead', '-lead', 'bad:colon', '한글', null, []])
  wire(`query-id-${wireCases.length}`, 'query', { ...query, deviceId: value });
for (const value of ['0000-01-01T00:00:00.000Z', '9999-12-31T23:59:59.999Z', '2024-02-29T00:00:00.000Z',
  '2026-02-29T00:00:00.000Z', '2026-11-03T03:00:00Z', '2026-11-03T12:00:00.000+09:00', '2026-11-03T03:00:00.0001Z'])
  wire(`snapshot-time-${wireCases.length}`, 'snapshot', { ...initial, observedAt: value });
for (const value of [[], ['start'], {}, true, null, 'START', 'unknown']) wire(`command-kind-${wireCases.length}`, 'command', command({ kind: value }));
for (const raw of ['0', '-0', '0.0', '1e0', '1.5', '9007199254740991', '9007199254740991.0', '9007199254740992', '1e309', '"1"', 'true', 'null']) {
  const rawJson = JSON.stringify(command()).replace('"expectedRevision":0', `"expectedRevision":${raw}`);
  wireCases.push({ name: `command-number-${raw}`, kind: 'command', rawJson,
    expectedOk: validateStudySessionCommand(JSON.parse(rawJson)).ok });
}
const output = {
  schemaVersion: 1,
  provenance: { oracle: 'preserved TypeScript StudySessionService and shared validators',
    authority: 'fictional access/device ports; not actual MySQL, cookie, or registered-device validation',
    identifiers: 'process-local deterministic crypto.randomUUID replacement; production sources unchanged',
    sources: Object.fromEntries(sourceFiles.map(path => [path, hash(readFileSync(new URL(path, root)))])),
    generatorSha256: hash(readFileSync(fileURLToPath(import.meta.url))) },
  cases, serviceCases, wireCases,
};
const target = new URL('../../backend/src/test/resources/study-golden.json', import.meta.url);
mkdirSync(new URL('.', target), { recursive: true });
writeFileSync(target, `${JSON.stringify(output, null, 2)}\n`);
console.log(JSON.stringify({ transitionCases: cases.length, serviceCases: serviceCases.length, wireCases: wireCases.length,
  artifactSha256: hash(readFileSync(target)) }));
