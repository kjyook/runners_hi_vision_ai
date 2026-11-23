import assert from 'node:assert/strict';
import test from 'node:test';
import {
  assembleRosterPages, authorizeServiceAccess, createEmptyRosterFixture, createIdentityFixture,
  createInvalidIdentityFixtures, createRosterFixturePages, createServerAccessContext,
  createSessionFixture, createUnavailableRosterFixture, isEffectiveAt, isServiceInstant,
  resolveStudentAssociation, serviceFixtureNow, validateIdentityDirectory, validateRosterPage,
  validateServiceAccessRequest, validateServiceAuthSession,
} from '../dist/index.js';

const now = serviceFixtureNow;
const req = (action = 'student.read', studentId = 'student-a', facilityId = 'facility-a') => ({ action, studentId, facilityId });
function context(accountId = 'student-account-a', directory = createIdentityFixture(), session = createSessionFixture(accountId), at = now) {
  const result = createServerAccessContext({ directory, session }, at);
  assert.equal(result.ok, true, JSON.stringify(result));
  return result.value;
}
function decision(accountId, request, directory = createIdentityFixture(), session = createSessionFixture(accountId), at = now) {
  return authorizeServiceAccess(context(accountId, directory, session, at), request, at);
}

test('identity fixture validates and is detached from caller mutations', () => {
  const input = createIdentityFixture(); const result = validateIdentityDirectory(input);
  assert.equal(result.ok, true);
  input.memberships[0].studentId = 'student-b';
  assert.equal(result.value.memberships[0].studentId, 'student-a');
});
test('missing, duplicate, unsupported and forged identity fixtures fail', () => {
  for (const [name, value] of Object.entries(createInvalidIdentityFixtures()))
    assert.equal(validateIdentityDirectory(value).ok, false, name);
});
test('only canonical real UTC instants are accepted; periods are half-open', () => {
  for (const invalid of ['2026-02-30T00:00:00.000Z', '2026-11-03T12:00:00+09:00', 'yesterday', '2026-11-03T03:00:00Z'])
    assert.equal(isServiceInstant(invalid), false, invalid);
  assert.equal(isServiceInstant(now), true);
  const period = { validFrom: now, validUntil: '2026-11-03T04:00:00.000Z' };
  assert.equal(isEffectiveAt(period, now), true);
  assert.equal(isEffectiveAt(period, period.validUntil), false);
});
test('role, student binding, references and cross-facility membership are validated', () => {
  const mutations = [
    (d) => { d.memberships[0].role = 'superuser'; },
    (d) => { d.memberships[0].studentId = null; },
    (d) => { d.memberships[3].studentId = 'student-a'; },
    (d) => { d.memberships[0].accountId = 'missing'; },
    (d) => { d.memberships[0].studentId = 'student-c'; },
    (d) => { d.students[0].facilityId = 'missing'; },
    (d) => { d.teacherAssignments[0].studentId = 'student-c'; },
    (d) => { d.teacherAssignments[0].teacherAccountId = 'student-account-a'; },
  ];
  for (const mutate of mutations) { const d = createIdentityFixture(); mutate(d); assert.equal(validateIdentityDirectory(d).ok, false); }
});
test('overlapping bindings are rejected; adjacent historical bindings are allowed', () => {
  const d = createIdentityFixture();
  d.memberships.push({ ...d.memberships[0], membershipId: 'member-extra' });
  assert.equal(validateIdentityDirectory(d).ok, false);
  d.memberships[0].validUntil = now;
  d.memberships.at(-1).validFrom = now;
  assert.equal(validateIdentityDirectory(d).ok, true);
});
test('one student cannot be bound to two accounts at the same time', () => {
  const d = createIdentityFixture();
  d.memberships[1].studentId = 'student-a';
  assert.equal(validateIdentityDirectory(d).ok, false);
});
test('session validation rejects invalid lifetimes and extra role claims', () => {
  const s = createSessionFixture();
  assert.equal(validateServiceAuthSession(s).ok, true);
  for (const input of [{ ...s, expiresAt: s.issuedAt }, { ...s, revokedAt: '2026-01-01T00:00:00.000Z' }, { ...s, role: 'facility_admin' }])
    assert.equal(validateServiceAuthSession(input).ok, false);
});
test('JSON or forged principals cannot become trusted server context', () => {
  const handle = context();
  assert.equal(authorizeServiceAccess(JSON.parse(JSON.stringify(handle)), req(), now).reason, 'untrusted_context');
  assert.equal(authorizeServiceAccess({ role: 'facility_admin', accountId: 'admin-account-a' }, req(), now).reason, 'untrusted_context');
  assert.equal(authorizeServiceAccess(null, req(), now).reason, 'untrusted_context');
});
test('context input snapshot cannot be changed after validation', () => {
  const d = createIdentityFixture(); const s = createSessionFixture(); const handle = context(s.accountId, d, s);
  d.memberships[0].role = 'facility_admin'; s.accountId = 'admin-account-a';
  assert.equal(authorizeServiceAccess(handle, req('roster.manage', null), now).allowed, false);
});
test('fresh server snapshot is required for each supplied request time', () => {
  assert.equal(authorizeServiceAccess(context(), req(), '2026-11-03T03:00:01.000Z').reason, 'stale_context');
});
test('unauthenticated, expired, revoked, not-started and disabled states differ', () => {
  assert.equal(decision('student-account-a', req(), createIdentityFixture(), null).reason, 'unauthenticated');
  const s = createSessionFixture();
  assert.equal(decision(s.accountId, req(), createIdentityFixture(), { ...s, expiresAt: now }).reason, 'session_expired');
  assert.equal(decision(s.accountId, req(), createIdentityFixture(), { ...s, revokedAt: now }).reason, 'session_revoked');
  assert.equal(decision(s.accountId, req(), createIdentityFixture(), { ...s, issuedAt: '2026-11-03T04:00:00.000Z' }).reason, 'session_not_started');
  const d = createIdentityFixture(); d.accounts[0].status = 'disabled';
  assert.equal(decision(s.accountId, req(), d).reason, 'account_disabled');
});
test('student reads only self, submits only self, and cannot administer or read teacher reports', () => {
  for (const action of ['student.read', 'study.write', 'observation.write']) {
    assert.equal(decision('student-account-a', req(action)).allowed, true, action);
    assert.equal(decision('student-account-a', req(action, 'student-b')).allowed, false, action);
  }
  for (const action of ['roster.manage', 'report.read', 'evidence.read', 'review.write'])
    assert.equal(decision('student-account-a', req(action)).allowed, false, action);
  assert.deepEqual(decision('student-account-a', req('roster.read', null)).scope,
    { kind: 'students', facilityId: 'facility-a', studentIds: ['student-a'] });
});
test('teacher scope includes assigned students only, even for aggregate reports', () => {
  for (const action of ['student.read', 'report.read', 'evidence.read', 'review.write']) {
    assert.equal(decision('teacher-account-a', req(action)).allowed, true, action);
    assert.equal(decision('teacher-account-a', req(action, 'student-b')).allowed, false, action);
    assert.equal(decision('teacher-account-a', req(action, 'student-c', 'facility-b')).allowed, false, action);
  }
  assert.deepEqual(decision('teacher-account-a', req('report.read', null)).scope,
    { kind: 'students', facilityId: 'facility-a', studentIds: ['student-a'] });
  assert.equal(decision('teacher-account-a', req('observation.write')).allowed, false);
  assert.equal(decision('teacher-account-a', req('roster.manage', null)).allowed, false);
});
test('facility admin cannot cross facilities or impersonate student observations', () => {
  assert.equal(decision('admin-account-a', req('roster.manage', null)).allowed, true);
  assert.equal(decision('admin-account-a', req('report.read', 'student-b')).allowed, true);
  assert.equal(decision('admin-account-a', req('report.read', 'student-c', 'facility-b')).allowed, false);
  assert.equal(decision('admin-account-a', req('observation.write')).allowed, false);
});
test('membership end and assignment end immediately revoke current access', () => {
  const assignmentEnded = createIdentityFixture(); assignmentEnded.teacherAssignments[0].validUntil = now;
  assert.equal(decision('teacher-account-a', req('report.read'), assignmentEnded).allowed, false);
  assert.deepEqual(decision('teacher-account-a', req('roster.read', null), assignmentEnded).scope.studentIds, []);
  const membershipEnded = createIdentityFixture(); membershipEnded.memberships[3].validUntil = now;
  assert.equal(decision('teacher-account-a', req('report.read'), membershipEnded).allowed, false);
});
test('student deactivation blocks new student use while current teacher can read historical records', () => {
  const d = createIdentityFixture(); d.students[0].status = 'inactive';
  assert.equal(decision('student-account-a', req('study.write'), d).reason, 'student_inactive');
  assert.equal(decision('teacher-account-a', req('report.read'), d).allowed, true);
});
test('missing/disabled facilities and mismatched resource membership fail closed', () => {
  const d = createIdentityFixture(); d.facilities[0].status = 'disabled';
  assert.equal(decision('admin-account-a', req('roster.read', null), d).reason, 'facility_unavailable');
  assert.equal(decision('admin-account-a', req('report.read', 'student-c')).allowed, false);
});
test('request cannot inject role or omit student target for writes', () => {
  const invalid = [{ ...req(), role: 'facility_admin' }, req('study.write', null), req('unknown'), { action: 'roster.read', facilityId: 'facility-a' }];
  for (const request of invalid) {
    assert.equal(validateServiceAccessRequest(request).ok, false);
    assert.equal(decision('admin-account-a', request).reason, 'invalid_request');
  }
});
test('historical student attribution uses capture time, survives deactivation and preserves snapshot', () => {
  const d = createIdentityFixture(); d.memberships[0].validUntil = now;
  const capturedAt = '2026-11-02T03:00:00.000Z';
  const result = resolveStudentAssociation(d, { facilityId: 'facility-a', accountId: 'student-account-a', capturedAt });
  assert.equal(result.status, 'matched'); assert.equal(result.association.membershipId, 'member-student-a');
  d.students[0].status = 'inactive'; d.directoryVersion = 'directory-v2';
  assert.equal(result.association.directoryVersion, 'directory-v1');
  assert.equal(resolveStudentAssociation(d, { facilityId: 'facility-a', accountId: 'student-account-a', capturedAt }).status, 'matched');
  assert.deepEqual(resolveStudentAssociation(d, { facilityId: 'facility-a', accountId: 'student-account-a', capturedAt: now }), { status: 'unresolved', reason: 'no_binding' });
});
test('same account later rebound does not rewrite its earlier capture attribution', () => {
  const d = createIdentityFixture(); d.memberships[0].validUntil = now; d.memberships[1].validUntil = now;
  d.memberships.push({ ...d.memberships[0], membershipId: 'member-rebound', studentId: 'student-b', validFrom: now, validUntil: null });
  const old = resolveStudentAssociation(d, { facilityId: 'facility-a', accountId: 'student-account-a', capturedAt: '2026-11-02T03:00:00.000Z' });
  const current = resolveStudentAssociation(d, { facilityId: 'facility-a', accountId: 'student-account-a', capturedAt: now });
  assert.equal(old.association.studentId, 'student-a'); assert.equal(current.association.studentId, 'student-b');
});
test('complete roster pages assemble without altering inactive entries', () => {
  const pages = createRosterFixturePages(); pages[1].items[0].status = 'inactive';
  const result = assembleRosterPages(pages);
  assert.equal(result.status, 'ready'); assert.equal(result.totalCount, 2);
  assert.equal(result.students[1].status, 'inactive');
});
test('empty roster, unavailable and partial pages remain distinct', () => {
  assert.equal(assembleRosterPages([createEmptyRosterFixture()]).status, 'ready');
  assert.deepEqual(assembleRosterPages([createUnavailableRosterFixture()]), createUnavailableRosterFixture());
  assert.deepEqual(assembleRosterPages([]), { status: 'incomplete', nextOffset: 0, receivedCount: 0 });
  assert.deepEqual(assembleRosterPages([createRosterFixturePages()[0]]), { status: 'incomplete', nextOffset: 1, receivedCount: 1 });
});
test('roster pages reject mixed versions, scopes, snapshots and effective times', () => {
  for (const [key, value] of Object.entries({ rosterVersion: 'roster-v2', scopeKey: 'teacher-a-v1', snapshotId: 'snapshot-b', effectiveAt: '2026-11-02T00:00:00.000Z', generatedAt: '2026-11-03T04:00:00.000Z' })) {
    const pages = createRosterFixturePages(); pages[1][key] = value;
    assert.equal(assembleRosterPages(pages).status, 'invalid', key);
  }
});
test('roster pagination cannot skip, reorder or repeat pages/students', () => {
  const pages = createRosterFixturePages();
  for (const input of [[pages[1]], [...pages].reverse(), [pages[0], pages[0]], [...pages, pages[1]]])
    assert.equal(assembleRosterPages(input).status, 'invalid');
  const duplicate = createRosterFixturePages(); duplicate[1].items = duplicate[0].items;
  assert.equal(assembleRosterPages(duplicate).status, 'invalid');
});
test('page schema rejects inconsistent totals, wrong next cursor and foreign student rows', () => {
  const page = createRosterFixturePages()[0];
  for (const invalid of [{ ...page, nextOffset: null }, { ...page, items: [] }, { ...page, totalCount: NaN }, { ...page, limit: 0 },
    { ...page, items: [{ ...page.items[0], facilityId: 'facility-b' }] }, { ...page, role: 'facility_admin' }])
    assert.equal(validateRosterPage(invalid).ok, false);
});
test('unavailable response cannot masquerade as a ready empty page', () => {
  assert.equal(validateRosterPage({ ...createUnavailableRosterFixture(), items: [] }).ok, false);
  assert.equal(assembleRosterPages([createRosterFixturePages()[0], createUnavailableRosterFixture()]).status, 'invalid');
});

test('malformed and sparse arrays are rejected without crashing validation', () => {
  const page = createRosterFixturePages()[0];
  assert.equal(validateRosterPage({ ...page, items: Array(1) }).ok, false);
  assert.equal(validateRosterPage({ ...page, items: [{ ...page.items[0], teacherAccountIds: Array(1) }] }).ok, false);
  for (const invalid of [null, undefined, true, 1, 'ready', [], {}, { status: 'ready' }]) {
    assert.equal(validateRosterPage(invalid).ok, false);
    assert.equal(validateIdentityDirectory(invalid).ok, false);
    assert.equal(validateServiceAuthSession(invalid).ok, false);
  }
});
