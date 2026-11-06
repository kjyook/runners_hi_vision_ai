/* global structuredClone */
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { createRequire } from 'node:module';
import { URL } from 'node:url';
import {
  createObservationInputFixtures, createIdentityFixture, createSessionFixture, createServerAccessContext,
  validateCaptureSubmission, validateStoredCapture, isModelProvenance, validateFocusObservation,
  validateObservationSubmission, validateObservationRevision, validateSessionEventSubmission,
  validateRecordedSessionEvent,
} from '../../packages/contracts/dist/index.js';
import { IntakeMemoryRepository } from '../../backend/test/support/intake-memory.mjs';

const require = createRequire(import.meta.url);
const { ObservationIntakeService, selectObservationRevision } = require('../../backend/dist/observations/intake.js');
const root = new URL('../../', import.meta.url);
const clone = value => structuredClone(value);
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const at = '2026-11-03T03:00:00.000Z';
const later = '2026-11-03T04:00:00.000Z';
const f = createObservationInputFixtures();
const scope = { facilityId: 'facility-a', studentId: 'student-a', deviceId: 'device-a' };
const otherScope = { facilityId: 'facility-a', studentId: 'student-b', deviceId: 'device-b' };
const capture = (extra = {}) => ({ ...clone(f.success.capture.submission), ...scope, captureId: 'capture-a',
  sessionId: 'study-a', captureStreamId: 'stream-a', clockSyncId: null, clockUncertaintyMs: null, imageRef: null, ...extra });
const observation = (extra = {}) => ({ ...clone(f.success.observation.submission), observationId: 'observation-a',
  captureId: 'capture-a', focus: null, ...extra });
const event = (extra = {}) => ({ schemaVersion: 1, eventId: 'event-a', sessionId: 'study-a', ...scope,
  sequence: 1, eventRevision: 1, kind: 'start', occurredAt: '2026-11-03T02:00:00.000Z',
  reason: { origin: 'manual', code: null }, clockSyncId: null, clockUncertaintyMs: null, ...extra });
const validators = {
  capture: validateCaptureSubmission, storedCapture: validateStoredCapture,
  model: value => isModelProvenance(value) ? { ok: true, value: clone(value) }
    : { ok: false, issues: [{ code: 'invalid_shape', path: 'model' }] },
  focus: validateFocusObservation, observation: validateObservationSubmission,
  revision: validateObservationRevision, eventSubmission: validateSessionEventSubmission, event: validateRecordedSessionEvent,
};
const bases = { capture: f.success.capture.submission, storedCapture: f.success.capture,
  model: f.success.observation.submission.model, focus: f.success.observation.submission.focus,
  observation: f.success.observation.submission, revision: f.success.observation,
  eventSubmission: event(), event: { ...event(), receivedAt: at, timeTrust: 'unverified' } };
const wireCases = [];
function wire(name, kind, value) {
  const rawJson = JSON.stringify(value);
  wireCases.push({ name, kind, rawJson, expected: validators[kind](JSON.parse(rawJson)) });
}
function changed(name, kind, update) { const value = clone(bases[kind]); update(value); wire(name, kind, value); }
function rawNumber(name, kind, field, token) {
  const value = { ...clone(bases[kind]), [field]: '__number__' };
  const rawJson = JSON.stringify(value).replace('"__number__"', token);
  wireCases.push({ name, kind, rawJson, expected: validators[kind](JSON.parse(rawJson)) });
}
for (const [kind, value] of Object.entries(bases)) {
  wire(`${kind}-valid`, kind, value);
  for (const primitive of [null, [], true, 'string', 1]) wire(`${kind}-root-${wireCases.length}`, kind, primitive);
  wire(`${kind}-extra-key`, kind, { ...value, extra: true });
  for (const key of Object.keys(value)) { const missing = clone(value); delete missing[key]; wire(`${kind}-missing-${key}`, kind, missing); }
}
for (const [name, fixture] of Object.entries(f)) {
  wire(`fixture-${name}-capture`, 'storedCapture', fixture.capture);
  wire(`fixture-${name}-revision`, 'revision', fixture.observation);
}
for (const value of ['x', 'x'.repeat(128), 'x'.repeat(129), '_leading', '-leading', 'bad:id', '한글', null, []])
  changed(`capture-id-${wireCases.length}`, 'capture', v => { v.captureId = value; });
for (const value of ['study_analysis', 'general', 'cctv', 'manual', ['manual'], 'unknown', null])
  changed(`capture-purpose-${wireCases.length}`, 'capture', v => { v.capturePurpose = value; });
for (const value of ['eligible', 'ineligible', 'unknown', ['eligible'], true])
  changed(`capture-eligibility-${wireCases.length}`, 'capture', v => { v.analysisEligibility = value; });
for (const value of ['assigned_study_place', 'unresolved', ['unresolved'], null])
  changed(`capture-target-${wireCases.length}`, 'capture', v => { v.targetScope = value; });
for (const value of ['0000-01-01T00:00:00.000Z', '9999-12-31T23:59:59.999Z', '2024-02-29T00:00:00.000Z',
  '2026-02-29T00:00:00.000Z', '2026-11-03T03:00:00Z', '2026-11-03T12:00:00.000+09:00', '2026-11-03T03:00:00.0001Z'])
  changed(`capture-time-${wireCases.length}`, 'capture', v => { v.capturedAt = value; });
for (const token of ['0', '-0', '0.0', '1e0', '0.125', '9007199254740991', '9007199254740991.0', '9007199254740992', '1e309', '"1"', 'true', 'null']) {
  rawNumber(`capture-sequence-${token}`, 'capture', 'captureSequence', token);
  rawNumber(`capture-clock-${token}`, 'capture', 'clockUncertaintyMs', token);
  const value = { ...bases.eventSubmission, clockSyncId: 'sync-a', clockUncertaintyMs: '__number__' };
  const rawJson = JSON.stringify(value).replace('"__number__"', token);
  wireCases.push({ name: `event-clock-${token}`, kind: 'eventSubmission', rawJson,
    expected: validateSessionEventSubmission(JSON.parse(rawJson)) });
}
for (const key of ['localPath', 'imageBytes', 'embedding']) changed(`capture-forbidden-${key}`, 'capture', v => { v[key] = 'not-a-supported-field'; });
changed('capture-no-clock', 'capture', v => { v.clockSyncId = null; v.clockUncertaintyMs = null; });
changed('capture-clock-reference-without-uncertainty', 'capture', v => { v.clockUncertaintyMs = null; });
changed('capture-slot-without-schedule', 'capture', v => { v.analysisScheduleVersion = null; });
changed('capture-null-image', 'capture', v => { v.imageRef = null; });
changed('capture-image-path', 'capture', v => { v.imageRef = { evidenceId: 'evidence-a', contentHash: 'c'.repeat(64), path: '/private/example' }; });
for (const [name, update] of Object.entries({
  unresolved: v => { v.associationStatus = 'unresolved'; v.assignmentRevision = null; },
  'bad-unresolved-assignment': v => { v.associationStatus = 'unresolved'; },
  outside: v => { v.associationStatus = 'outside_session'; v.submission.sessionId = null; },
  'bad-outside-session': v => { v.associationStatus = 'outside_session'; },
  'bad-matched-null-session': v => { v.submission.sessionId = null; },
  'bad-verified-clock': v => { v.submission.clockSyncId = null; v.submission.clockUncertaintyMs = null; },
  unverified: v => { v.timeTrust = 'unverified'; },
  quarantined: v => { v.timeTrust = 'quarantined'; },
})) changed(`stored-${name}`, 'storedCapture', update);
for (const value of ['a'.repeat(64), 'A'.repeat(64), 'a'.repeat(63), null, []]) changed(`model-hash-${wireCases.length}`, 'model', v => { v.modelArtifactSha256 = value; });
for (const value of ['v1', 'model:variant.v1', 'x'.repeat(128), 'x'.repeat(129), '/path', null, ['v1']]) changed(`model-version-${wireCases.length}`, 'model', v => { v.modelId = value; });
for (const value of [0, 1, 0.125, -0.1, 1.1, '0.5', null]) changed(`focus-probability-${wireCases.length}`, 'focus', v => { v.rawScore = value; });
for (const status of ['failed', 'not_run', 'incompatible']) {
  const unavailable = { ...clone(bases.focus), status, model: null, labelSchemaVersion: null, calibrationVersion: null,
    studyVisualSupport: null, rawScore: null, calibratedScore: null, knownProbability: null,
    headDirection: null, gazeDirection: null, visibility: null, reason: status === 'not_run' ? 'not_requested' : status === 'incompatible' ? 'incompatible_model' : 'model_error' };
  wire(`focus-${status}-valid`, 'focus', unavailable);
  wire(`focus-${status}-usable-score`, 'focus', { ...unavailable, rawScore: 0.5 });
}
changed('focus-calibration-missing', 'focus', v => { v.calibrationVersion = null; });
changed('focus-unknown-needs-reason', 'focus', v => { v.studyVisualSupport = 'unknown'; });
changed('focus-unknown-reason', 'focus', v => { v.studyVisualSupport = 'unknown'; v.reason = 'ambiguous_activity'; });
changed('focus-occluded-eye-known-gaze', 'focus', v => { v.gazeDirection = 'down'; });
changed('focus-visible-eye-known-gaze', 'focus', v => { v.visibility.eyes = 'visible'; v.gazeDirection = 'down'; });
changed('focus-occluded-face-known-head', 'focus', v => { v.visibility.face = 'occluded'; });
changed('focus-occluded-face-unknown-head', 'focus', v => { v.visibility.face = 'occluded'; v.headDirection = { horizontal: 'unknown', vertical: 'unknown' }; });
for (const key of ['studyVisualSupport', 'gazeDirection', 'status']) changed(`focus-array-${key}`, 'focus', v => { v[key] = [v[key]]; });
changed('observation-partial-factors', 'observation', v => { delete v.factors.desk_resting; });
changed('observation-array-factor', 'observation', v => { v.factors.person_visible = ['yes']; });
changed('observation-null-focus', 'observation', v => { v.focus = null; });
changed('observation-foreign-focus', 'observation', v => { v.focus.captureId = 'foreign-capture'; });
changed('observation-model-error-path', 'observation', v => { v.model.modelArtifactSha256 = 'bad'; });
for (const status of ['failed', 'skipped']) {
  changed(`observation-${status}-valid`, 'observation', v => { v.inferenceStatus = status; v.factors = null; v.failureReason = 'model_error'; });
  changed(`observation-${status}-bad-factors`, 'observation', v => { v.inferenceStatus = status; v.failureReason = 'model_error'; });
}
for (const token of ['0', '-0', '1.0', '1e0', '1.5', '9007199254740991', '9007199254740992']) {
  rawNumber(`analysis-revision-${token}`, 'observation', 'analysisRevision', token);
  rawNumber(`event-sequence-${token}`, 'eventSubmission', 'sequence', token);
}
for (const origin of ['manual', 'automatic', 'unknown', ['manual'], null]) changed(`event-origin-${wireCases.length}`, 'eventSubmission', v => { v.reason.origin = origin; });
changed('event-kind-array', 'eventSubmission', v => { v.kind = ['start']; });
changed('event-verified-without-clock', 'event', v => { v.timeTrust = 'verified'; });
changed('event-verified-clock', 'event', v => { v.clockSyncId = 'sync-a'; v.clockUncertaintyMs = 0; v.timeTrust = 'verified'; });
changed('event-future-unverified', 'event', v => { v.occurredAt = later; });
changed('event-future-verified', 'event', v => { v.occurredAt = later; v.clockSyncId = 'sync-a'; v.clockUncertaintyMs = 0; v.timeTrust = 'verified'; });

const selectionCases = [];
function select(name, records, options) {
  selectionCases.push({ name, records: clone(records), options: clone(options), expected: selectObservationRevision(records, options) });
}
const scoped = (revision = {}, extra = {}) => ({ scope: clone(scope), revision: { submission: observation(), receivedAt: at, compatibility: 'compatible', ...revision }, captureLink: 'linked', captureReceivedAt: at, ...extra });
const policy = { captureId: 'capture-a', dataCutoff: later, compatibility: 'all' };
const pending = scoped({}, { captureLink: 'pending_capture', captureReceivedAt: null });
const linkedDelivery = scoped({ receivedAt: later }, { captureReceivedAt: '2026-11-03T03:30:00.000Z' });
const anotherDelivery = scoped({ receivedAt: '2026-11-03T05:00:00.000Z' }, { captureReceivedAt: linkedDelivery.captureReceivedAt });
const futureRevision = scoped({ receivedAt: '2026-11-03T05:00:00.000Z', submission: observation({ observationId: 'observation-future', analysisRevision: 2 }) });
function permutations(items) { return items.length ? items.flatMap((item, i) => permutations(items.filter((_x, j) => i !== j)).map(rest => [item, ...rest])) : [[]]; }
const cutoffs = ['2026-11-03T02:59:59.999Z', at, '2026-11-03T03:29:59.999Z', linkedDelivery.captureReceivedAt, later, '2026-11-03T05:00:00.000Z'];
for (const [p, records] of permutations([pending, linkedDelivery, anotherDelivery, futureRevision]).entries())
  for (const [c, cutoff] of cutoffs.entries()) for (const compatibility of ['all', 'compatible_only'])
    select(`permutation-${p}-cutoff-${c}-${compatibility}`, records, { ...policy, dataCutoff: cutoff, compatibility });
for (const status of ['success', 'failed', 'skipped']) for (const compatibility of ['compatible', 'incompatible', 'unverified']) {
  const submission = observation({ observationId: 'observation-new', analysisRevision: 2, inferenceStatus: status,
    factors: status === 'success' ? observation().factors : null, failureReason: status === 'success' ? null : 'model_error' });
  for (const mode of ['all', 'compatible_only']) select(`latest-${status}-${compatibility}-${mode}`, [scoped(), scoped({ submission, compatibility })], { ...policy, compatibility: mode });
}
const original = scoped({}, { captureReceivedAt: '2026-11-03T02:50:00.000Z' });
const laterCopy = { ...clone(original), revision: { ...clone(original.revision), receivedAt: later } };
const futureChanges = {
  payload: { ...clone(laterCopy), revision: { ...clone(laterCopy.revision), submission: observation({ factors: { ...observation().factors, phone_interaction: 'yes' } }) } },
  compatibility: { ...clone(laterCopy), revision: { ...clone(laterCopy.revision), compatibility: 'incompatible' } },
  quarantine: { ...clone(laterCopy), captureLink: 'scope_conflict', captureReceivedAt: null },
  'capture-receipt': { ...clone(laterCopy), captureReceivedAt: '2026-11-03T02:51:00.000Z' },
  owner: { ...clone(laterCopy), scope: clone(otherScope) },
};
for (const [name, change] of Object.entries(futureChanges)) for (const [order, records] of [[original, change], [change, original]].entries())
  for (const cutoff of [at, '2026-11-03T03:59:59.999Z', later, '2026-11-03T04:00:00.001Z'])
    select(`future-${name}-${order}-${cutoff}`, records, { ...policy, dataCutoff: cutoff });
select('conflicting-first-capture-receipts', [scoped(), scoped({}, { captureReceivedAt: later })], policy);
select('different-student', [scoped(), scoped({}, { scope: otherScope })], policy);
select('pending-only', [pending], policy);
select('no-data', [], policy);
for (const label of ['pending_capture', 'linked', 'scope_conflict']) select(`strict-array-link-${label}`, [scoped({}, { captureLink: [label], captureReceivedAt: null })], policy);
for (const options of [null, [], { ...policy, extra: true }, { ...policy, compatibility: ['all'] }, { ...policy, dataCutoff: 'bad' }]) select(`bad-policy-${selectionCases.length}`, [scoped()], options);
select('bad-record-list', {}, policy);
select('bad-revision', [scoped({ submission: observation({ analysisRevision: 0 }) })], policy);

const toJson = value => value instanceof Map ? [...value.entries()].map(([key, item]) => [key, toJson(item)])
  : Array.isArray(value) ? value.map(toJson)
    : value && typeof value === 'object' ? Object.fromEntries(Object.entries(value).map(([key, item]) => [key, toJson(item)])) : value;
function intakeHarness() {
  const repository = new IntakeMemoryRepository();
  const state = { now: at, deviceStatus: 'verified', compatibility: 'compatible' };
  const ownScope = value => ({ facilityId: value.facilityId, studentId: value.studentId, deviceId: value.deviceId });
  const service = new ObservationIntakeService({ clock: { now: () => state.now }, repository,
    devices: { authorize: async binding => state.deviceStatus === 'verified' ? { status: 'verified', binding: clone(binding) } : { status: state.deviceStatus } },
    compatibility: { assess: async () => state.compatibility },
    attribution: {
      assessCapture: async value => ({ scope: ownScope(value), captureId: value.captureId, capturedAt: value.capturedAt,
        sessionId: value.sessionId, associationStatus: value.sessionId === null ? 'outside_session' : 'matched',
        assignmentRevision: value.sessionId === null ? null : 'assignment-fixture-v1', timeTrust: 'unverified' }),
      assessSessionEvent: async value => ({ scope: ownScope(value), eventId: value.eventId, sessionId: value.sessionId,
        occurredAt: value.occurredAt, timeTrust: 'unverified' }),
    } });
  return { state, repository, service };
}
const intakeCases = [];
async function trace(name, definitions) {
  const h = intakeHarness(); const steps = [];
  for (const definition of definitions) {
    const { kind, input, expectedStatus, ...setting } = definition;
    Object.assign(h.state, setting.fixtureState ?? {});
    h.state.now = setting.now ?? h.state.now;
    h.repository.failBeforeCommit = setting.failBeforeCommit ?? false;
    h.repository.failAfterWrites = setting.failAfterWrites ?? null;
    const accountId = setting.accountId ?? 'student-account-a';
    const context = createServerAccessContext({ directory: createIdentityFixture(), session: createSessionFixture(accountId) }, h.state.now);
    assert.equal(context.ok, true, `${name}: fictional context`);
    const expected = await h.service[{ capture: 'ingestCapture', observation: 'ingestObservation', event: 'ingestSessionEvent' }[kind]](clone(input), context.value);
    assert.equal(expected.status, expectedStatus, `${name} step ${steps.length}: sanity status`);
    steps.push({ kind, input: clone(input), now: h.state.now, accountId, fixtureState: clone(h.state),
      failBeforeCommit: h.repository.failBeforeCommit, failAfterWrites: h.repository.failAfterWrites,
      expected, expectedRepositorySnapshot: toJson(h.repository.snapshot()) });
  }
  intakeCases.push({ name, steps });
}
const obs = (extra = {}, owner = scope) => ({ scope: clone(owner), submission: observation(extra) });
await trace('capture-first-duplicate-alias-conflict', [
  { kind: 'capture', input: capture(), expectedStatus: 'accepted' },
  { kind: 'observation', input: obs(), expectedStatus: 'accepted' },
  { kind: 'capture', input: capture(), now: later, expectedStatus: 'duplicate' },
  { kind: 'observation', input: obs({ observationId: 'alias-a' }), now: later, expectedStatus: 'duplicate' },
  { kind: 'observation', input: obs({ observationId: 'alias-a', factors: { ...observation().factors, phone_interaction: 'yes' } }), expectedStatus: 'conflict' },
  { kind: 'capture', input: capture({ capturedAt: '2026-11-03T02:01:00.000Z' }), expectedStatus: 'conflict' },
]);
await trace('observation-first-later-link', [
  { kind: 'observation', input: obs(), expectedStatus: 'accepted' },
  { kind: 'capture', input: capture(), now: later, expectedStatus: 'accepted' },
  { kind: 'observation', input: obs(), now: '2026-11-03T05:00:00.000Z', expectedStatus: 'duplicate' },
]);
await trace('quarantine-conflict-commits-and-stays', [
  { kind: 'observation', input: obs(), expectedStatus: 'accepted' },
  { kind: 'capture', input: capture({ ...otherScope, sessionId: 'study-b' }), accountId: 'student-account-b', now: later, expectedStatus: 'conflict' },
  { kind: 'capture', input: capture(), now: '2026-11-03T05:00:00.000Z', expectedStatus: 'accepted' },
  { kind: 'observation', input: obs(), expectedStatus: 'duplicate' },
]);
const imageRef = { evidenceId: 'evidence-a', contentHash: 'c'.repeat(64) };
await trace('same-image-hash-distinct-captures', [
  { kind: 'capture', input: capture({ imageRef }), expectedStatus: 'accepted' },
  { kind: 'capture', input: capture({ captureId: 'capture-b', captureSequence: 2, imageRef: { ...imageRef, evidenceId: 'evidence-b' } }), expectedStatus: 'accepted' },
]);
await trace('session-revision-and-position-conflicts', [
  { kind: 'event', input: event(), expectedStatus: 'accepted' },
  { kind: 'event', input: event(), now: later, expectedStatus: 'duplicate' },
  { kind: 'event', input: event({ eventRevision: 2, occurredAt: '2026-11-03T02:01:00.000Z' }), now: later, expectedStatus: 'accepted' },
  { kind: 'event', input: event({ eventId: 'event-b' }), expectedStatus: 'conflict' },
  { kind: 'event', input: event({ eventRevision: 3, sequence: 2 }), expectedStatus: 'conflict' },
  { kind: 'event', input: event({ ...otherScope, eventRevision: 3 }), accountId: 'student-account-b', expectedStatus: 'conflict' },
]);
await trace('write-and-commit-failures-rollback-and-retry', [
  { kind: 'capture', input: capture(), failAfterWrites: 1, expectedStatus: 'retryable_error' },
  { kind: 'capture', input: capture(), failBeforeCommit: true, expectedStatus: 'retryable_error' },
  { kind: 'capture', input: capture(), expectedStatus: 'accepted' },
  { kind: 'observation', input: obs(), failAfterWrites: 1, expectedStatus: 'retryable_error' },
  { kind: 'observation', input: obs(), expectedStatus: 'accepted' },
  { kind: 'observation', input: obs({ observationId: 'alias-a' }), failBeforeCommit: true, expectedStatus: 'retryable_error' },
  { kind: 'observation', input: obs({ observationId: 'alias-a' }), expectedStatus: 'duplicate' },
]);
await trace('compatibility-first-receipt-and-failure-latest', [
  { kind: 'capture', input: capture(), expectedStatus: 'accepted' },
  { kind: 'observation', input: obs(), fixtureState: { compatibility: 'unverified' }, expectedStatus: 'accepted' },
  { kind: 'observation', input: obs({ observationId: 'alias-a' }), fixtureState: { compatibility: 'compatible' }, now: later, expectedStatus: 'duplicate' },
  { kind: 'observation', input: obs({ observationId: 'observation-2', analysisRevision: 2, inferenceStatus: 'failed', factors: null, failureReason: 'model_error' }), now: later, expectedStatus: 'accepted' },
]);
await trace('device-denied-and-invalid-payload-no-storage', [
  { kind: 'capture', input: capture(), fixtureState: { deviceStatus: 'denied' }, expectedStatus: 'rejected' },
  { kind: 'observation', input: obs(), fixtureState: { deviceStatus: 'unverified' }, expectedStatus: 'rejected' },
  { kind: 'capture', input: { ...capture(), imageBytes: 'unsupported' }, fixtureState: { deviceStatus: 'verified' }, expectedStatus: 'rejected' },
  { kind: 'capture', input: capture({ sessionId: null, capturePurpose: 'manual' }), expectedStatus: 'accepted' },
]);
const sourcePaths = ['packages/contracts/src/service/identity.ts', 'packages/contracts/src/service/observation.ts',
  'packages/contracts/src/service/study-session.ts', 'packages/contracts/src/service/study-fixtures.ts',
  'packages/contracts/src/service/access.ts', 'packages/contracts/src/service/fixtures.ts',
  'backend/src/observations/intake.ts', 'backend/test/support/intake-memory.mjs'];
const output = { schemaVersion: 1, provenance: {
  oracle: 'Current preserved TypeScript validators, selector and ObservationIntakeService; no Java-generated expectations',
  originalReference: '.local/observation-intake-java-2026-11-03/pre-java-intake-source-v3/',
  referenceFix: 'Parent strict captureLink string check fixes enum-array coercion; old/after reproductions retained separately',
  modelAdapter: 'isModelProvenance boolean wrapped as validation map; invalid_shape/model is an internal adapter convention',
  fixtureAuthorityLimits: 'Synthetic contract inputs and in-memory transaction/device/attribution/model ports. Not actual authentication, MySQL, clock attestation, model output, API or browser evidence.',
  sources: Object.fromEntries(sourcePaths.map(path => [path, sha(readFileSync(new URL(path, root)))])),
  generatorSha256: sha(readFileSync(new URL(import.meta.url))),
}, wireCases, selectionCases, intakeCases };
const target = new URL('../../backend/src/test/resources/observation-golden.json', import.meta.url);
mkdirSync(new URL('.', target), { recursive: true });
writeFileSync(target, `${JSON.stringify(output)}\n`);
console.log(JSON.stringify({ wireCases: wireCases.length, selectionCases: selectionCases.length,
  intakeTraces: intakeCases.length, intakeSteps: intakeCases.reduce((sum, value) => sum + value.steps.length, 0),
  bytes: readFileSync(target).byteLength, artifactSha256: sha(readFileSync(target)) }));
