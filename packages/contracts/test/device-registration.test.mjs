import test from 'node:test';
import assert from 'node:assert/strict';
import { parseDeviceOwnerScope, parseRegisterStudentDeviceRequest, parseDeviceRegistrationMutation, parseConnectStudentDeviceRequest, parseDeviceConnectionMutation, parseDeviceRegistrationView, parseDeviceConnectionView, parseDeviceRegistrationError, createDeviceRegistrationFixture, isDeviceRevision } from '../dist/index.js';
const owner={facilityId:'facility-a',studentId:'student-a'};
const register={...owner,requestId:'request-a'};
const mutation={...register,expectedRegistrationRevision:1};
const connection=()=>({schemaVersion:1,deviceId:'device-a',...owner,registrationRevision:1,connectionRevision:1,connectedAt:'2026-11-03T00:00:00.000Z',expiresAt:'2026-11-03T00:10:00.000Z',disconnectedAt:null,checkedAt:'2026-11-03T00:00:00.000Z',status:'connected'});

test('device enrollment has exact public owner/request fields, not credential claims',()=>{
 assert.deepEqual(parseDeviceOwnerScope(owner),owner);assert.deepEqual(parseRegisterStudentDeviceRequest(register),register);
 for(const key of ['accountId','role','secret','proof','enrollmentId','sessionId','status','deviceId'])assert.equal(parseRegisterStudentDeviceRequest({...register,[key]:'forged'}),null,key);
 for(const patch of [{facilityId:'../other'},{studentId:''},{requestId:'a'.repeat(129)},{requestId:1}])assert.equal(parseRegisterStudentDeviceRequest({...register,...patch}),null);
});
test('mutation/reconnect revisions are strict safe integers, never coerced',()=>{
 assert.deepEqual(parseDeviceRegistrationMutation(mutation),mutation);
 const input={...mutation,expectedConnectionRevision:2};assert.deepEqual(parseDeviceConnectionMutation(input),input);
 for(const value of [0,-1,1.5,'1',null,Infinity,Number.MAX_SAFE_INTEGER+1]){assert.equal(isDeviceRevision(value),false);assert.equal(parseDeviceRegistrationMutation({...mutation,expectedRegistrationRevision:value}),null);assert.equal(parseDeviceConnectionMutation({...input,expectedConnectionRevision:value}),null);}
 assert.equal(isDeviceRevision(Number.MAX_SAFE_INTEGER),true);
 assert.equal(parseDeviceRegistrationMutation({...mutation,expectedConnectionRevision:1}),null);
 assert.equal(parseDeviceConnectionMutation(mutation),null);
});
test('only connect accepts a strict optional prior revision for automatic renewal',()=>{
 const automatic={...mutation,renewalOfConnectionRevision:2};
 assert.deepEqual(parseConnectStudentDeviceRequest(mutation),mutation);
 assert.deepEqual(parseConnectStudentDeviceRequest(automatic),automatic);
 assert.equal(parseDeviceRegistrationMutation(automatic),null);
 for(const value of [undefined,null,'2',0,2.5,Number.MAX_SAFE_INTEGER+1]){
  assert.equal(parseConnectStudentDeviceRequest({...automatic,renewalOfConnectionRevision:value}),null);
 }
 assert.equal(parseConnectStudentDeviceRequest({...automatic,expectedConnectionRevision:2}),null);
});
test('registration fixture is detached and active validity is half open',()=>{
 const input=createDeviceRegistrationFixture();assert.deepEqual(parseDeviceRegistrationView(input),input);
 const parsed=parseDeviceRegistrationView(input);input.deviceId='changed';assert.equal(parsed.deviceId,'device-a');
 const atEnd={...createDeviceRegistrationFixture(),checkedAt:'2026-11-10T00:00:00.000Z',status:'expired'};assert.deepEqual(parseDeviceRegistrationView(atEnd),atEnd);
 assert.equal(parseDeviceRegistrationView({...atEnd,status:'active'}),null);
});
test('registration revocation and invalid chronological claims fail closed',()=>{
 const revoked={...createDeviceRegistrationFixture(),registrationRevision:2,revokedAt:'2026-11-03T01:00:00.000Z',checkedAt:'2026-11-03T01:00:00.000Z',status:'revoked'};assert.deepEqual(parseDeviceRegistrationView(revoked),revoked);
 for(const patch of [{status:'active'},{revokedAt:'2026-11-03T02:00:00.000Z'},{revokedAt:'2026-11-02T23:59:59.999Z'},{schemaVersion:2},{registeredAt:'2026-02-30T00:00:00.000Z'},{checkedAt:'2026-11-02T00:00:00.000Z'},{expiresAt:'2026-11-03T00:00:00.000Z'}])assert.equal(parseDeviceRegistrationView({...revoked,...patch}),null);
});
test('public registration cannot return proof, session, account or filesystem details',()=>{
 for(const key of ['secret','secretDigest','authSessionKey','accountId','localPath','enrollmentId','cookie'])assert.equal(parseDeviceRegistrationView({...createDeviceRegistrationFixture(),[key]:'private'}),null,key);
});
test('connection view validates active, expiry boundary and disconnect state',()=>{
 const v=connection();assert.deepEqual(parseDeviceConnectionView(v),v);
 const expired={...v,checkedAt:v.expiresAt,status:'expired'};assert.deepEqual(parseDeviceConnectionView(expired),expired);assert.equal(parseDeviceConnectionView({...expired,status:'connected'}),null);
 const closed={...v,connectionRevision:2,disconnectedAt:'2026-11-03T00:01:00.000Z',checkedAt:'2026-11-03T00:01:00.000Z',status:'disconnected'};assert.deepEqual(parseDeviceConnectionView(closed),closed);assert.equal(parseDeviceConnectionView({...closed,status:'connected'}),null);
});
test('connection rejects invalid chronology, unsafe IDs and hidden credential fields',()=>{
 for(const patch of [{connectedAt:'2026-11-03T00:11:00.000Z'},{checkedAt:'2026-11-02T00:00:00.000Z'},{disconnectedAt:'2026-11-03T00:01:00.000Z'},{expiresAt:'2026-11-03T00:10:00+00:00'},{deviceId:'../device'},{connectionRevision:0},{authSessionKey:'secret'},{grantId:'secret'},{status:'revoked'}])assert.equal(parseDeviceConnectionView({...connection(),...patch}),null);
});
test('read scope cannot carry a device proof or identity override',()=>{
 assert.equal(parseDeviceOwnerScope({...owner,proof:'credential'}),null);assert.equal(parseDeviceOwnerScope({...owner,accountId:'other'}),null);assert.equal(parseDeviceOwnerScope({...owner,studentId:null}),null);
});
test('device errors reject unknown failures and extra leaked information',()=>{
 for(const code of ['invalid_input','unauthenticated','device_denied','proof_required','version_conflict','request_conflict','not_connected','capacity_exceeded','temporarily_unavailable'])assert.deepEqual(parseDeviceRegistrationError({code}),{code});
 assert.equal(parseDeviceRegistrationError({code:'new_failure'}),null);assert.equal(parseDeviceRegistrationError({code:'device_denied',owner:'other-student'}),null);
});
