import { writeFileSync } from 'node:fs';
import { createIdentityFixture, createSessionFixture, createServerAccessContext, authorizeServiceAccess, serviceFixtureNow } from '../../packages/contracts/dist/index.js';
const actions = ['roster.read','roster.manage','student.read','study.write','observation.write','report.read','evidence.read','review.write'];
const cases = [];
function add(name, directory, accountId, action, facilityId, studentId, now = serviceFixtureNow) {
  const context = createServerAccessContext({ directory, session: createSessionFixture(accountId) }, now);
  if (!context.ok) throw new Error(`${name}: invalid original fixture ${JSON.stringify(context.issues)}`);
  const request = { action, facilityId, studentId };
  cases.push({ name, directory, accountId, request, now, expected: authorizeServiceAccess(context.value, request, now) });
}
for (const account of createIdentityFixture().accounts)
  for (const action of actions) for (const facilityId of ['facility-a','facility-b']) for (const studentId of [null,'student-a','student-b','student-c'])
    add(`matrix-${cases.length}`,createIdentityFixture(),account.accountId,action,facilityId,studentId);
const variants = {
  'account-disabled': d => { d.accounts[0].status='disabled'; },
  'facility-disabled': d => { d.facilities[0].status='disabled'; },
  'student-inactive': d => { d.students[0].status='inactive'; },
  'membership-ended': d => { d.memberships[3].validUntil=serviceFixtureNow; },
  'assignment-ended': d => { d.teacherAssignments[0].validUntil=serviceFixtureNow; },
  'teacher-empty': d => { d.teacherAssignments=[]; },
  'assignment-starts-now': d => { d.teacherAssignments[0].validFrom=serviceFixtureNow; },
  'assignment-starts-later': d => { d.teacherAssignments[0].validFrom='2026-11-03T04:00:00.000Z'; },
  'dual-role-no-action-leak': d => { d.memberships.push({membershipId:'member-a-teacher',accountId:'student-account-a',facilityId:'facility-a',role:'teacher',studentId:null,validFrom:'2026-11-01T00:00:00.000Z',validUntil:null});d.teacherAssignments.push({assignmentId:'assignment-dual',teacherAccountId:'student-account-a',facilityId:'facility-a',studentId:'student-b',validFrom:'2026-11-01T00:00:00.000Z',validUntil:null}); },
};
for (const [variant,mutate] of Object.entries(variants)) {
  const d=createIdentityFixture();mutate(d);
  for (const account of ['student-account-a','teacher-account-a','admin-account-a'])
    for (const action of ['roster.read','study.write','report.read','roster.manage'])
      for (const studentId of [null,'student-a','student-b']) add(`${variant}-${account}-${action}-${studentId}`,d,account,action,'facility-a',studentId);
}
writeFileSync(new URL('../../backend/src/test/resources/access-golden.json',import.meta.url),JSON.stringify(cases)+'\n');
console.log(`Generated ${cases.length} cases from the preserved TypeScript policy`);
