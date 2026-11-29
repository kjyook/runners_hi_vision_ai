/* global Response, AbortController */
import test from 'node:test';
import assert from 'node:assert/strict';
import {createStudyCookieTransport} from './transport.ts';
import {createStudentDeviceTransport} from './device-transport.ts';
import {createDeviceRegistrationFixture} from '@runners-high/contracts';
const json=(body,status=200)=>new Response(JSON.stringify(body),{status,headers:{'Content-Type':'application/json'}});
const csrf=()=>json({headerName:'X-CSRF-TOKEN',token:'fixture-token'});
const query={facilityId:'facility-a',studentId:'student-a',deviceId:'device-a',clientInstanceId:'tab-a'};
const command={...query,schemaVersion:1,commandId:'command-a',kind:'start',expectedRevision:0,sessionId:null};
const snapshot={schemaVersion:1,facilityId:'facility-a',studentId:'student-a',revision:0,session:null,observedAt:'2026-11-03T00:00:00.000Z'};
const options=(body,status)=>({fetch:async path=>path.endsWith('/csrf')?csrf():json(body,status)});

test('study cookie client sends original wire to new routes and accepts 200 read',async()=>{
 const calls=[];const transport=createStudyCookieTransport({fetch:async(path,init)=>{calls.push([path,init]);return path.endsWith('/csrf')?csrf():json({status:'ok',snapshot});}});
 assert.equal((await transport.read(query,new AbortController().signal)).status,'ok');assert.equal(calls[1][0],'/api/study/session/read');assert.deepEqual(JSON.parse(calls[1][1].body),query);assert.equal(calls[1][1].headers.Authorization,undefined);
});
test('security codes use exact matching status and never turn CSRF rejection into command rejection',async()=>{
 const mappings=[[401,'unauthenticated','unauthorized'],[403,'forbidden','unauthorized'],[403,'device_denied','device_denied'],[403,'proof_required','device_denied'],[503,'temporarily_unavailable','dependency_failure']];
 for(const[status,code,reason]of mappings){const value=await createStudyCookieTransport(options({code},status)).command(command,new AbortController().signal);assert.equal(value.reason,reason);}
 await assert.rejects(createStudyCookieTransport(options({code:'csrf_rejected'},403)).command(command,new AbortController().signal),{code:'csrf_rejected'});
 for(const body of [{code:['device_denied']},{code:'device_denied',secret:'extra'},{code:'unauthenticated'}])await assert.rejects(createStudyCookieTransport(options(body,403)).command(command,new AbortController().signal),{code:'invalid_response'});
});
test('domain payload failures accept only 400/413/415 and success cannot hide behind non200',async()=>{
 for(const status of [400,413,415])assert.deepEqual(await createStudyCookieTransport(options({status:'rejected',reason:'invalid_payload'},status)).command(command,new AbortController().signal),{status:'rejected',reason:'invalid_payload'});
 for(const status of [400,401,403,409,413,415,503])await assert.rejects(createStudyCookieTransport(options({status:'ok',snapshot},status)).read(query,new AbortController().signal),{code:'invalid_response'});
 await assert.rejects(createStudyCookieTransport(options({status:'rejected',reason:'unauthorized'},413)).command(command,new AbortController().signal),{code:'invalid_response'});
});
test('malformed query is not sent and CSRF acquisition auth failure maps safely',async()=>{
 let calls=0;const transport=createStudyCookieTransport({fetch:async()=>{calls++;return json({code:'unauthenticated'},401);}});
 assert.equal((await transport.read({...query,role:'student'},new AbortController().signal)).reason,'invalid_payload');assert.equal(calls,0);
 assert.equal((await transport.command(command,new AbortController().signal)).reason,'unauthorized');assert.equal(calls,1);
});
test('device registration accepts only shared views and exact error/status combinations',async()=>{
 const fixture=createDeviceRegistrationFixture();
 for(const status of [200,201])assert.deepEqual(await createStudentDeviceTransport(options(fixture,status)).register({facilityId:'facility-a',studentId:'student-a',requestId:'register-a'},new AbortController().signal),fixture);
 await assert.rejects(createStudentDeviceTransport(options({...fixture,secret:'hidden'},201)).register({facilityId:'facility-a',studentId:'student-a',requestId:'register-a'},new AbortController().signal),{code:'invalid_response'});
 await assert.rejects(createStudentDeviceTransport(options({code:'proof_required'},403)).connect('device-a',{facilityId:'facility-a',studentId:'student-a',requestId:'connect-a',expectedRegistrationRevision:1},new AbortController().signal),{code:'proof_required',status:403});
 await assert.rejects(createStudentDeviceTransport(options({code:'proof_required'},503)).connect('device-a',{facilityId:'facility-a',studentId:'student-a',requestId:'connect-a',expectedRegistrationRevision:1},new AbortController().signal),{code:'invalid_response'});
});

test("END reuses its request and accepts an idempotent acknowledgement after a transient 503", async () => {
 const end = {...command, kind:"end", expectedRevision:1, sessionId:"session-a"};
 const at = snapshot.observedAt;
 const done = {status:"duplicate", commandId:end.commandId, sessionId:end.sessionId, eventId:"event-end", appliedRevision:2,
   snapshot:{...snapshot, revision:2, session:{sessionId:end.sessionId, deviceId:query.deviceId, writerInstanceId:query.clientInstanceId,
     state:"ended", lastSequence:2, startedAt:at, updatedAt:at, endedAt:at}}};
 const submissions = [];
 const transport = createStudyCookieTransport({fetch:async (path, init) => {
  if (path.endsWith("/csrf")) return csrf();
  submissions.push(init.body);
  return submissions.length === 1 ? json({code:"temporarily_unavailable"},503) : json(done);
 }});
 assert.deepEqual(await transport.command(end, new AbortController().signal), done);
 assert.equal(submissions.length, 2);
 assert.equal(submissions[0], submissions[1]);
 assert.deepEqual(JSON.parse(submissions[1]), end);
});

test("END stops the retry wait when the learner's request is cancelled", async () => {
 const end = {...command, kind:"end", expectedRevision:1, sessionId:"session-a"};
 const request = new AbortController();
 let submissions = 0;
 const transport = createStudyCookieTransport({fetch:async path => {
  if (path.endsWith("/csrf")) return csrf();
  submissions++;
  globalThis.setTimeout(() => request.abort(), 15);
  return json({status:"retryable_error", reason:"dependency_failure"},503);
 }});
 await assert.rejects(transport.command(end, request.signal), {code:"aborted"});
 assert.equal(submissions, 1);
});
