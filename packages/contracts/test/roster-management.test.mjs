import test from 'node:test';
import assert from 'node:assert/strict';
import * as c from '../dist/index.js';
const request = () => ({ expectedDirectoryVersion: 'directory-v1', loginId: 'student.a', initialPassword: 'initial-password', displayName: '학생 이름' });
test('issued account request accepts Korean name and exact password without normalization', () => { assert.deepEqual(c.parseCreateStudentRequest(request()), request()); });
test('mutation rejects injected identity claims, omitted fields and malformed version', () => {
 for (const patch of [{role:'facility_admin'}, {actorId:'admin'}, {accountId:'other'}, {studentId:'foreign'}, {expectedDirectoryVersion:'directory-v0'}, {expectedDirectoryVersion:'directory-v9223372036854775808'}, {loginId:'Student.A'}, {displayName:'bad\nname'}]) assert.equal(c.parseCreateStudentRequest({...request(),...patch}),null);
 const {initialPassword:_,...missing}=request(); void _; assert.equal(c.parseCreateStudentRequest(missing),null);
});
test('UTF8 password boundaries agree with BCrypt72 bytes, with no silent truncation', () => {
 for (const valid of ['a'.repeat(12),'a'.repeat(72),'한'.repeat(24),'😀'.repeat(18)]) assert.equal(c.isIssuedPassword(valid),true);
 for (const bad of ['a'.repeat(11),'a'.repeat(73),'한'.repeat(25),'😀'.repeat(19),'x'.repeat(12)+'\ud800']) assert.equal(c.isIssuedPassword(bad),false);
});
test('teacher list rejects duplicate, sparse or over-limit IDs and returns detached copy', () => {
 for (const value of [['teacher','teacher'],new Array(1),Array.from({length:101},(_,i)=>`teacher-${i}`),['../foreign']]) assert.equal(c.parseSetStudentTeachersRequest({expectedDirectoryVersion:'directory-v1',teacherAccountIds:value}),null);
 const input={expectedDirectoryVersion:'directory-v1',teacherAccountIds:['teacher-a']}; const parsed=c.parseSetStudentTeachersRequest(input); input.teacherAccountIds[0]='other'; assert.equal(parsed.teacherAccountIds[0],'teacher-a');
 assert.deepEqual(c.parseSetStudentTeachersRequest({expectedDirectoryVersion:'directory-v1',teacherAccountIds:[]}).teacherAccountIds,[]);
});
test('snapshot request and offset parsing are bounded and canonical', () => {
 assert.deepEqual(c.parseCreateRosterSnapshotRequest({limit:100}),{limit:100});
 for(const limit of [0,101,1.5,'1',null]) assert.equal(c.parseCreateRosterSnapshotRequest({limit}),null);
 for(const value of ['-1','01','1.5','1001',1,'1e2','']) assert.equal(c.parseRosterOffset(value),null);
 assert.equal(c.parseRosterOffset('1000'),1000);
});
test('managed account response rejects secrets, unknown roles, invalid bindings and duplicate membership', () => {
 const value=c.createRosterManagementFixture(); assert.deepEqual(c.parseManagedAccountsResult(value),value);
 for(const patch of [{passwordHash:'secret'},{role:'facility_admin'},{studentId:'student-a'},{passwordResetAllowed:'true'}]) {const v=c.createRosterManagementFixture(); Object.assign(v.accounts[0],patch); assert.equal(c.parseManagedAccountsResult(v),null);}
 value.accounts.push({...value.accounts[0]});assert.equal(c.parseManagedAccountsResult(value),null);
});
test('managed account response validates real UTC instants and preserves verified empty state', () => {
 const value=c.createRosterManagementFixture();value.accounts=[];assert.deepEqual(c.parseManagedAccountsResult(value).accounts,[]);
 assert.equal(c.parseManagedAccountsResult({...value,effectiveAt:'2026-02-30T00:00:00.000Z'}),null);
 assert.equal(c.parseManagedAccountsResult({...value,effectiveAt:'2026-11-03T00:00:00+09:00'}),null);
});
test('created student result never includes plaintext credentials and validates profile', () => {
 const value={directoryVersion:'directory-v2',accountId:'account-a',loginId:'student.a',membershipId:'membership-a',student:{studentId:'student-a',facilityId:'facility-a',displayName:'학생',status:'active'}};
 assert.deepEqual(c.parseCreatedStudentResult(value),value); assert.equal(c.parseCreatedStudentResult({...value,initialPassword:'secret'}),null);
 assert.equal(c.parseCreatedStudentResult({...value,student:{...value.student,status:'deleted'}}),null);
});
test('own change and managed reset are distinct strict request contracts', () => {
 assert.ok(c.parseChangeOwnPasswordRequest({currentPassword:'old',newPassword:'new-password-12'}));
 assert.equal(c.parseChangeOwnPasswordRequest({currentPassword:'',newPassword:'new-password-12'}),null);
 assert.equal(c.parseResetManagedPasswordRequest({expectedDirectoryVersion:'directory-v1',newPassword:'new-password-12',role:'admin'}),null);
});
test('error response distinguishes conflicts, permission and unavailable without accepting details', () => {
 assert.equal(c.rosterManagementErrorStatuses.snapshot_expired,409);assert.equal(c.rosterManagementErrorStatuses.temporarily_unavailable,503);
 assert.deepEqual(c.parseRosterManagementError({code:'forbidden'}),{code:'forbidden'});
 assert.equal(c.parseRosterManagementError({code:'forbidden',accountName:'foreign'}),null);
 assert.equal(c.parseRosterManagementError({code:'success'}),null);
});
