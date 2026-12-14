/* global structuredClone */
import test from 'node:test';
import assert from 'node:assert/strict';
import {StudyWorkspaceController} from './controller.ts';
import {CookieJsonError} from '../shared/cookie-json.ts';

const at='2026-11-03T00:00:00.000Z';
const membership=(id='a')=>({membershipId:`membership-${id}`,facilityId:`facility-${id}`,facilityName:`학습관 ${id}`,role:'student',studentId:`student-${id}`});
const session=(extra={})=>({schemaVersion:1,accountId:'account-a',loginId:'student.a',authenticatedAt:at,expiresAt:'2026-11-03T10:00:00.000Z',memberships:[membership()],...extra});
class Auth{
 listeners=new Set();state={phase:'signed_in',session:session(),issue:null,retryAfterSeconds:null};
 getSnapshot=()=>this.state;subscribe=(listener)=>{this.listeners.add(listener);return()=>this.listeners.delete(listener);};
 publish(phase,value=null){this.state={phase,session:value,issue:null,retryAfterSeconds:null};for(const listener of this.listeners)listener();}
}
class Clock{
 value=0;sequence=0;timers=new Map();now=()=>this.value;
 set=(fn,ms)=>{const id=++this.sequence;this.timers.set(id,{fn,at:this.value+ms});return id;};clear=(id)=>this.timers.delete(id);
 advance(ms){this.value+=ms;for(const[id,item]of [...this.timers])if(item.at<=this.value){this.timers.delete(id);item.fn();}}
}
const deferred=()=>{let resolve;const promise=new Promise(r=>resolve=r);return{promise,resolve};};
const flush=async()=>{for(let i=0;i<30;i++)await Promise.resolve();};
function harness(t,opts={}){
 const auth=new Auth(),clock=new Clock();let sequence=0,connectionRevision=0;const calls={register:[],connect:[],commands:[]};const states=new Map();const receipts=new Map();
 const initial=q=>({schemaVersion:1,facilityId:q.facilityId,studentId:q.studentId,revision:0,session:null,observedAt:at});
 const device={
  async register(body,signal){calls.register.push({body:structuredClone(body),signal});if(opts.register)return opts.register(body,signal);return{schemaVersion:1,deviceId:`device-${body.studentId}`,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,registeredAt:at,expiresAt:'2026-11-10T00:00:00.000Z',revokedAt:null,checkedAt:at,status:'active'};},
  async connect(id,body,signal){calls.connect.push({id,body:structuredClone(body),signal});if(opts.connect)return opts.connect(id,body,signal,++connectionRevision);return{schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:++connectionRevision,connectedAt:at,expiresAt:'2026-11-03T00:10:00.000Z',disconnectedAt:null,checkedAt:at,status:'connected'};},
  async connection(){throw new Error('unused');},async disconnect(){throw new Error('unused');},
 };
 const study={
  async read(q){return opts.read?opts.read(q,states):{status:'ok',snapshot:structuredClone(states.get(q.studentId)??initial(q))};},
  async command(c,signal){calls.commands.push({body:structuredClone(c),signal});const prior=receipts.get(c.commandId);if(prior)return{...prior,status:'duplicate',snapshot:structuredClone(states.get(c.studentId))};
   const next={...initial(c),revision:1,session:{sessionId:'session-a',deviceId:c.deviceId,writerInstanceId:c.clientInstanceId,state:'active',lastSequence:1,startedAt:at,updatedAt:at,endedAt:null}};states.set(c.studentId,next);
   const value={status:'applied',commandId:c.commandId,appliedRevision:1,sessionId:'session-a',eventId:'event-a',snapshot:structuredClone(next)};receipts.set(c.commandId,value);return opts.command?opts.command(c,signal,value):value;
  },
 };
 if(opts.session)auth.state.session=opts.session;
 const host=new StudyWorkspaceController({auth,clock,studyTransport:study,deviceTransport:device,nextId:()=>`generated-${++sequence}`,available:true});t.after(()=>host.destroy());
 return{auth,clock,host,calls,states};
}

test('current student is registered before session read/start and logout closes synchronously',async t=>{
 const h=harness(t);await flush();assert.equal(h.host.getSnapshot().phase,'connected');assert.equal(h.calls.register.length,1);assert.equal(h.calls.connect.length,1);
 assert.deepEqual(h.host.getSnapshot().study.allowedActions,['start']);await h.host.command('start');assert.equal(h.host.captureBinding().studentId,'student-a');
 h.auth.publish('signing_out');assert.equal(h.host.captureBinding(),null);assert.equal(h.host.getSnapshot().study.query,null);assert.equal(h.host.getSnapshot().study.pendingCommand,null);
});
test('same-session focus refresh preserves uncertain exact command and original writer',async t=>{
 const waiting=deferred();const h=harness(t,{command:()=>waiting.promise});await flush();const request=h.host.command('start');await flush();
 const original=h.calls.commands[0].body;h.auth.publish('checking');assert.equal(h.host.captureBinding(),null);assert.deepEqual(h.host.getSnapshot().study.pendingCommand,original);
 h.auth.publish('signed_in',session());await flush();assert.equal(h.host.getSnapshot().study.phase,'uncertain');assert.deepEqual(h.host.getSnapshot().study.pendingCommand,original);
 await h.host.retryPending();assert.deepEqual(h.calls.commands[1].body,original);assert.equal(h.host.captureBinding().clientInstanceId,original.clientInstanceId);
 waiting.resolve({status:'retryable_error',reason:'dependency_failure'});await request;assert.equal(h.host.getSnapshot().study.phase,'ready');
});
test('new authentication generation and student selection discard old pending ownership',async t=>{
 const waiting=deferred();const h=harness(t,{session:session({memberships:[membership(),membership('b')]}),command:()=>waiting.promise});await flush();const sent=h.host.command('start');await flush();
 h.host.selectMembership('membership-b');assert.equal(h.host.captureBinding(),null);await flush();assert.equal(h.host.getSnapshot().study.query.studentId,'student-b');assert.equal(h.host.getSnapshot().study.pendingCommand,null);
 waiting.resolve({status:'retryable_error',reason:'dependency_failure'});await sent;assert.equal(h.host.getSnapshot().study.query.studentId,'student-b');
 h.auth.publish('signed_in',session({authenticatedAt:'2026-11-03T00:01:00.000Z'}));await flush();assert.equal(h.host.getSnapshot().study.query.studentId,'student-a');assert.equal(h.host.getSnapshot().study.pendingCommand,null);
});
test('late registration cannot bind a different selected student',async t=>{
 const old=deferred();const h=harness(t,{session:session({memberships:[membership(),membership('b')]}),register:async body=>{
  if(body.studentId==='student-a')return old.promise;
  return{schemaVersion:1,deviceId:'device-b',facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,registeredAt:at,expiresAt:'2026-11-10T00:00:00.000Z',revokedAt:null,checkedAt:at,status:'active'};
 }});await flush();h.host.selectMembership('membership-b');await flush();
 old.resolve({schemaVersion:1,deviceId:'device-old',facilityId:'facility-a',studentId:'student-a',registrationRevision:1,registeredAt:at,expiresAt:'2026-11-10T00:00:00.000Z',revokedAt:null,checkedAt:at,status:'active'});await flush();
 assert.equal(h.host.getSnapshot().study.query.studentId,'student-b');assert.deepEqual(h.calls.connect.map(c=>c.id),['device-b']);
});
test('hidden/offline immediately closes capture and return requires fresh device/session read',async t=>{
 const h=harness(t);await flush();await h.host.command('start');const writer=h.host.captureBinding().clientInstanceId;h.host.setAvailable(false);assert.equal(h.host.captureBinding(),null);assert.equal(h.clock.timers.size,0);
 h.host.setAvailable(true);assert.equal(h.host.captureBinding(),null);await flush();assert.equal(h.calls.connect.length,2);assert.equal(h.host.captureBinding().clientInstanceId,writer);
});
test('lease renewal uses monotonic server interval and failure closes existing permission',async t=>{
 let fail=false;const h=harness(t,{connect:async(id,body,_signal,revision)=>{
  if(fail)throw new CookieJsonError('network_error');return{schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:revision,connectedAt:at,expiresAt:'2026-11-03T00:00:00.100Z',disconnectedAt:null,checkedAt:at,status:'connected'};
 }});await flush();await h.host.command('start');assert.ok(h.host.captureBinding());h.clock.advance(50);await flush();assert.equal(h.calls.connect.length,2);assert.ok(h.host.captureBinding());
 fail=true;h.clock.advance(50);await flush();assert.equal(h.host.getSnapshot().phase,'error');assert.equal(h.host.captureBinding(),null);assert.equal(h.clock.timers.size,1);
 fail=false;h.clock.advance(1000);await flush();
 assert.equal(h.calls.connect.length,4);
 assert.equal(h.calls.connect.at(-1).body.renewalOfConnectionRevision,undefined);
 assert.ok(h.host.captureBinding());
});
test('automatic renewal waits for the prior capture boundary and aborts it on disconnect', async t=>{
 const h=harness(t);await flush();await h.host.command('start');
 const closing=deferred();let renewalSignal;
 const unsubscribe=h.host.subscribeBeforeLeaseRenewal(signal=>{renewalSignal=signal;return closing.promise;});
 try{
  h.clock.advance(300000);await flush();
  assert.ok(renewalSignal);assert.equal(h.calls.connect.length,1);
  h.host.setAvailable(false);assert.equal(renewalSignal.aborted,true);
  closing.resolve();await flush();
  assert.equal(h.calls.connect.length,1);assert.equal(h.host.captureBinding(),null);
 }finally{closing.resolve();unsubscribe();}
});

test('only automatic renewal sends the original connection revision and its uncertain ID is not reused for manual reconnect',async t=>{
 const h=harness(t,{connect:async(id,body,_signal,revision)=>{
  if(revision===2)throw new CookieJsonError('timeout');
  return{schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:revision,connectedAt:at,expiresAt:'2026-11-03T00:10:00.000Z',disconnectedAt:null,checkedAt:at,status:'connected'};
 }});
 await flush();
 assert.equal(Object.hasOwn(h.calls.connect[0].body,'renewalOfConnectionRevision'),false);
 h.clock.advance(300000);await flush();
 const original=h.calls.connect[1].body;
 assert.equal(original.renewalOfConnectionRevision,1);
 assert.equal(h.host.getSnapshot().phase,'error');
 await h.host.connect();
 const manual=h.calls.connect[2].body;
 assert.equal(Object.hasOwn(manual,'renewalOfConnectionRevision'),false);
 assert.notEqual(manual.requestId,original.requestId);
 assert.equal(h.host.getSnapshot().phase,'connected');
});

test('unknown registration result retries identical request and definitive scope mismatch never authorizes',async t=>{
 let first=true;const h=harness(t,{register:async()=>{if(first){first=false;throw new CookieJsonError('timeout');}return{schemaVersion:1,deviceId:'device-foreign',facilityId:'facility-b',studentId:'student-b',registrationRevision:1,registeredAt:at,expiresAt:'2026-11-10T00:00:00.000Z',revokedAt:null,checkedAt:at,status:'active'};}});await flush();await h.host.connect();
 assert.deepEqual(h.calls.register[0].body,h.calls.register[1].body);assert.equal(h.calls.connect.length,0);assert.equal(h.host.captureBinding(),null);assert.equal(h.host.getSnapshot().issue,'invalid_response');
});
test('teacher/admin without student membership cannot initiate registration or commands',async t=>{
 const h=harness(t,{session:session({memberships:[{...membership(),role:'teacher',studentId:null}]})});await flush();assert.equal(h.host.getSnapshot().phase,'no_membership');assert.equal(h.calls.register.length,0);assert.equal(await h.host.command('start'),false);
});
test('exact lease deadline closes permission even when browser timers have not fired',async t=>{
 const h=harness(t);await flush();await h.host.command('start');assert.ok(h.host.captureBinding());h.clock.value=600000;
 assert.equal(h.host.captureBinding(),null);assert.equal(await h.host.command('pause'),false);assert.equal(h.calls.commands.length,1);
});
test('connect retry keeps the same ambiguous request and body without allocating another registration',async t=>{
 let first=true;const h=harness(t,{connect:async(id,body,_signal,revision)=>{
  if(first){first=false;throw new CookieJsonError('timeout');}
  return{schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:revision,connectedAt:at,expiresAt:'2026-11-03T00:10:00.000Z',disconnectedAt:null,checkedAt:at,status:'connected'};
 }});await flush();await h.host.connect();assert.equal(h.calls.register.length,1);assert.deepEqual(h.calls.connect[0].body,h.calls.connect[1].body);assert.equal(h.host.getSnapshot().phase,'connected');
});
test('expired-in-flight lease response cannot enable the study controller',async t=>{
 let clock;const h=harness(t,{connect:async(id,body,_signal,revision)=>{
  clock.value+=200;return{schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:revision,connectedAt:at,expiresAt:'2026-11-03T00:00:00.100Z',disconnectedAt:null,checkedAt:at,status:'connected'};
 }});clock=h.clock;await flush();assert.equal(h.host.getSnapshot().issue,'connection_expired');assert.equal(h.host.captureBinding(),null);assert.equal(h.host.getSnapshot().study.query,null);
});
test('server device denial closes authority and never renews the denied lease',async t=>{
 const h=harness(t,{read:async()=>({status:'rejected',reason:'device_denied'})});
 await flush();
 assert.equal(h.host.getSnapshot().phase,'error');
 assert.equal(h.host.getSnapshot().issue,'device_denied');
 assert.equal(h.host.captureBinding(),null);
 h.clock.advance(1000);await flush();
 assert.equal(h.host.captureBinding(),null);
 assert.equal(h.calls.connect[1].body.renewalOfConnectionRevision,undefined);
 assert.equal(h.calls.register.length,1);
});
test('device denial retries the same registration without silently replacing a revoked device',async t=>{
 let first=true;const h=harness(t,{connect:async(id,body,_signal,revision)=>{
  if(first){first=false;throw new CookieJsonError('device_denied',403);}
  return{schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:revision,connectedAt:at,expiresAt:'2026-11-03T00:10:00.000Z',disconnectedAt:null,checkedAt:at,status:'connected'};
 }});await flush();h.clock.advance(1000);await flush();assert.equal(h.calls.register.length,1);assert.equal(h.calls.connect[0].id,h.calls.connect[1].id);assert.equal(h.host.getSnapshot().phase,'connected');
});
test('connection revision rollback is rejected after suspension while same login stays bound',async t=>{
 const h=harness(t,{connect:async(id,body,_signal,revision)=>({schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:revision===1?2:1,connectedAt:at,expiresAt:'2026-11-03T00:10:00.000Z',disconnectedAt:null,checkedAt:at,status:'connected'})});await flush();h.host.setAvailable(false);h.host.setAvailable(true);await flush();assert.equal(h.host.getSnapshot().issue,'invalid_response');assert.equal(h.host.captureBinding(),null);
});
test('lost connect response can acknowledge an expired receipt before a fresh background connection',async t=>{
 let clock,revision=0;const receipts=new Map();let lost=true;
 const iso=elapsed=>new Date(Date.parse(at)+elapsed).toISOString();
 const h=harness(t,{connect:async(id,body)=>{
  if(!receipts.has(body.requestId))receipts.set(body.requestId,{revision:++revision,created:clock.value,expires:clock.value+100});
  const receipt=receipts.get(body.requestId);if(lost){lost=false;throw new CookieJsonError('timeout');}
  return{schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:receipt.revision,connectedAt:iso(receipt.created),expiresAt:iso(receipt.expires),disconnectedAt:null,checkedAt:iso(clock.value),status:clock.value>=receipt.expires?'expired':'connected'};
 }});clock=h.clock;await flush();clock.value=200;await h.host.connect();
 assert.deepEqual(h.calls.connect[0].body,h.calls.connect[1].body);assert.equal(h.host.getSnapshot().phase,'disconnected');assert.equal(h.host.getSnapshot().issue,'connection_expired');assert.equal(h.host.captureBinding(),null);assert.equal(h.clock.timers.size,1);assert.equal(h.calls.connect.length,2);
 h.clock.advance(2000);await flush();assert.notEqual(h.calls.connect[2].body.requestId,h.calls.connect[0].body.requestId);assert.equal(h.host.getSnapshot().phase,'connected');
});
test('confirmed disconnected view releases only connection request while keeping uncertain study command and writer',async t=>{
 let clock;const pending=deferred();let calls=0;
 const h=harness(t,{command:()=>pending.promise,connect:async(id,body)=>{
  calls++;const base={schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:calls,connectedAt:at,expiresAt:'2026-11-03T00:10:00.000Z',disconnectedAt:null,checkedAt:at,status:'connected'};
  if(calls===2)throw new CookieJsonError('timeout');
  if(calls===3)return{...base,disconnectedAt:at,status:'disconnected'};
  return base;
 }});clock=h.clock;await flush();const sent=h.host.command('start');await flush();const original=h.calls.commands[0].body;
 await h.host.connect();await h.host.connect();assert.equal(h.host.getSnapshot().issue,'connection_disconnected');assert.equal(h.host.captureBinding(),null);assert.deepEqual(h.host.getSnapshot().study.pendingCommand,original);assert.equal(clock.timers.size,1);
 assert.deepEqual(h.calls.connect[1].body,h.calls.connect[2].body);clock.advance(2000);await flush();assert.notEqual(h.calls.connect[3].body.requestId,h.calls.connect[2].body.requestId);
 assert.deepEqual(h.host.getSnapshot().study.pendingCommand,original);await h.host.retryPending();assert.deepEqual(h.calls.commands[1].body,original);assert.equal(h.host.captureBinding().clientInstanceId,original.clientInstanceId);
 pending.resolve({status:'retryable_error',reason:'dependency_failure'});await sent;
});
test('validated expired or revoked registration receipt is acknowledged without connecting until a new explicit request',async t=>{
 for(const status of ['expired','revoked']){
  let attempt=0;const h=harness(t,{register:async body=>{
   attempt++;if(attempt===1)throw new CookieJsonError('timeout');
   if(attempt===2)return{schemaVersion:1,deviceId:'device-old',facilityId:body.facilityId,studentId:body.studentId,registrationRevision:status==='revoked'?2:1,registeredAt:at,expiresAt:status==='expired'?'2026-11-03T00:00:00.100Z':'2026-11-10T00:00:00.000Z',revokedAt:status==='revoked'?'2026-11-03T00:00:00.100Z':null,checkedAt:'2026-11-03T00:00:00.200Z',status};
   return{schemaVersion:1,deviceId:'device-new',facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,registeredAt:at,expiresAt:'2026-11-10T00:00:00.000Z',revokedAt:null,checkedAt:at,status:'active'};
  }});await flush();await h.host.connect();assert.deepEqual(h.calls.register[0].body,h.calls.register[1].body);assert.equal(h.host.getSnapshot().issue,`registration_${status}`);assert.equal(h.host.getSnapshot().phase,'disconnected');assert.equal(h.calls.connect.length,0);assert.equal(h.clock.timers.size,0);
  await h.host.connect();assert.notEqual(h.calls.register[2].body.requestId,h.calls.register[1].body.requestId);assert.equal(h.host.getSnapshot().study.query.deviceId,'device-new');assert.equal(h.host.getSnapshot().phase,'connected');
 }
});
test('foreign or malformed closed views cannot acknowledge an ambiguous connect request',async t=>{
 for(const corrupt of [view=>({...view,studentId:'student-foreign'}),view=>({...view,deviceId:'device-foreign'}),view=>({...view,registrationRevision:2}),view=>({...view,checkedAt:at})]){
  let attempt=0;const h=harness(t,{connect:async(id,body)=>{
   if(++attempt===1)throw new CookieJsonError('timeout');
   return corrupt({schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:1,connectedAt:at,expiresAt:'2026-11-03T00:00:00.100Z',disconnectedAt:null,checkedAt:'2026-11-03T00:00:00.200Z',status:'expired'});
  }});await flush();await h.host.connect();await h.host.connect();assert.equal(h.host.getSnapshot().issue,'invalid_response');assert.equal(h.calls.connect[0].body.requestId,h.calls.connect[2].body.requestId);assert.equal(h.host.captureBinding(),null);
 }
});
test('a terminal view with regressed connection revision does not release the request identity',async t=>{
 let attempt=0;const h=harness(t,{connect:async(id,body)=>{
  const view={schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:2,connectedAt:at,expiresAt:'2026-11-03T00:00:00.100Z',disconnectedAt:null,checkedAt:at,status:'connected'};
  return ++attempt===1?view:{...view,connectionRevision:1,checkedAt:'2026-11-03T00:00:00.200Z',status:'expired'};
 }});await flush();await h.host.connect();await h.host.connect();assert.equal(h.host.getSnapshot().issue,'invalid_response');assert.equal(h.calls.connect[1].body.requestId,h.calls.connect[2].body.requestId);assert.equal(h.host.captureBinding(),null);
});
test('a denied connection keeps its registration and a fresh login fences its uncertain command',async t=>{
 const pending=deferred();let registrations=0,connections=0;
 const h=harness(t,{command:()=>pending.promise,register:async body=>({
  schemaVersion:1,deviceId:++registrations===1?'device-old':'device-new',facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,registeredAt:at,expiresAt:'2026-11-10T00:00:00.000Z',revokedAt:null,checkedAt:at,status:'active',
 }),connect:async(id,body)=>{
  if(++connections>1&&id==='device-old')throw new CookieJsonError('device_denied',403);
  return{schemaVersion:1,deviceId:id,facilityId:body.facilityId,studentId:body.studentId,registrationRevision:1,connectionRevision:connections,connectedAt:at,expiresAt:'2026-11-03T00:10:00.000Z',disconnectedAt:null,checkedAt:at,status:'connected'};
 }});await flush();const sent=h.host.command('start');await flush();const original=h.calls.commands[0].body;
 await h.host.connect();h.clock.advance(1000);await flush();
 assert.equal(h.host.getSnapshot().issue,'device_denied');
 assert.equal(registrations,1);
 assert.deepEqual(h.host.getSnapshot().study.pendingCommand,original);
 h.auth.publish('signed_in',session({authenticatedAt:'2026-11-03T00:01:00.000Z'}));
 await flush();
 assert.equal(h.host.getSnapshot().study.query.deviceId,'device-new');
 assert.notEqual(h.host.getSnapshot().study.query.clientInstanceId,original.clientInstanceId);
 assert.equal(h.host.getSnapshot().study.pendingCommand,null);
 assert.equal(h.host.getSnapshot().study.snapshot.session.deviceId,'device-old');
 assert.equal(h.host.captureBinding(),null);
 assert.equal(h.calls.commands.length,1);
 pending.resolve({status:'retryable_error',reason:'dependency_failure'});
 await sent;
 assert.equal(h.host.getSnapshot().study.query.deviceId,'device-new');
});

test("a lost command response is checked again automatically with the original command ID", async t => {
 const h=harness(t,{command:async()=>{throw new CookieJsonError("timeout");}});
 await flush();
 await h.host.command("start");
 assert.equal(h.host.getSnapshot().study.phase,"uncertain");
 h.clock.advance(1000);await flush();
 assert.deepEqual(h.calls.commands[1].body,h.calls.commands[0].body);
 assert.ok(h.host.captureBinding());
});
