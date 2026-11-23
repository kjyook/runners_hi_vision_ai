import test from 'node:test';
import assert from 'node:assert/strict';
import { parseLoginCsrf, parseLoginSession } from '../dist/index.js';

const sample = () => ({ schemaVersion: 1, accountId: 'account-a', loginId: 'student.a',
  authenticatedAt: '2026-11-03T00:00:00.000Z', expiresAt: '2026-11-03T01:00:00.000Z',
  memberships: [{ membershipId: 'membership-a', facilityId: 'facility-a', facilityName: '학습관', role: 'student', studentId: 'student-a' }] });

test('public session accepts multiple roles and no memberships without exposing session credentials', () => {
  const value = sample();
  value.memberships.push({ membershipId: 'membership-b', facilityId: 'facility-b', facilityName: '다른 학습관', role: 'teacher', studentId: null });
  assert.deepEqual(parseLoginSession(value), value);
  assert.deepEqual(parseLoginSession({ ...value, memberships: [] }).memberships, []);
  for (const field of ['sessionId', 'password', 'passwordHash', 'token']) assert.equal(parseLoginSession({ ...value, [field]: 'private' }), null);
});
test('malformed versions, identity, dates and nonpositive lifetimes are rejected', () => {
  for (const patch of [{ schemaVersion: 2 }, { accountId: '../a' }, { loginId: 'Student.A' },
    { authenticatedAt: '2026-02-30T00:00:00.000Z' }, { expiresAt: '2026-11-03T01:00:00Z' },
    { expiresAt: '2026-11-03T00:00:00.000Z' }, { memberships: {} }]) assert.equal(parseLoginSession({ ...sample(), ...patch }), null);
});
test('duplicate membership, unknown roles, mismatched student binding and unsafe labels fail closed', () => {
  for (const patch of [{ role: 'root' }, { role: 'teacher' }, { studentId: null }, { facilityId: '' },
    { facilityName: '' }, { facilityName: 'bad\nname' }, { facilityName: 'a'.repeat(201) }, { permissions: ['all'] }]) {
    const value = sample(); Object.assign(value.memberships[0], patch); assert.equal(parseLoginSession(value), null);
  }
  const duplicate = sample(); duplicate.memberships.push({ ...duplicate.memberships[0] }); assert.equal(parseLoginSession(duplicate), null);
});
test('parsed memberships do not retain writable aliases from network data', () => {
  const value = sample(); const parsed = parseLoginSession(value);
  value.memberships[0].studentId = 'foreign-student'; value.memberships.length = 0;
  assert.equal(parsed.memberships[0].studentId, 'student-a');
});
test('CSRF endpoint cannot select privileged headers or include unexpected secrets', () => {
  const value = { headerName: 'X-CSRF-TOKEN', token: 'masked_abc-123=' };
  assert.deepEqual(parseLoginCsrf(value), value);
  for (const patch of [{ headerName: 'Authorization' }, { token: '' }, { token: 'a\r\nb' },
    { token: 'a'.repeat(4097) }, { sessionId: 'private' }]) assert.equal(parseLoginCsrf({ ...value, ...patch }), null);
});
