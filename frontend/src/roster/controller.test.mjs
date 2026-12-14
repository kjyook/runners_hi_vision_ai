/* global Response */
import test from 'node:test';import assert from 'node:assert/strict';
import {RosterController} from './controller.ts';import {RosterError} from './transport.ts';
const data=(name='A')=>({roster:{status:'ready',facilityId:'facility-a',snapshotId:'snapshot-a',rosterVersion:'directory-v1',scopeKey:'scope-a',effectiveAt:'2026-11-03T00:00:00.000Z',generatedAt:'2026-11-03T00:00:00.000Z',totalCount:1,students:[{studentId:'student-a',facilityId:'facility-a',displayName:name,status:'active',teacherAccountIds:[]}]},managed:null});
const deferred=()=>{let resolve;const promise=new Promise(r=>resolve=r);return{promise,resolve};};
test('incomplete or failed refresh never exposes previous successful list',async()=>{let failed=false;const c=new RosterController({load:async()=>{if(failed)throw new RosterError('forbidden');return data();}},'facility-a',false);await c.refresh();failed=true;await c.refresh();assert.equal(c.getSnapshot().data,null);assert.equal(c.getSnapshot().issue,'forbidden');});
test('late previous refresh cannot replace newer response',async()=>{const gate=deferred();let calls=0;const c=new RosterController({load:async()=>++calls===1?gate.promise:data('B')},'facility-a',false);const old=c.refresh();await c.refresh();gate.resolve(data('A'));await old;assert.equal(c.getSnapshot().data.roster.students[0].displayName,'B');});
test('destroyed facility ignores a pending response and listeners',async()=>{const gate=deferred();const c=new RosterController({load:async()=>gate.promise},'facility-a',false);let count=0;c.subscribe(()=>count++);const pending=c.refresh();c.destroy();const before=count;gate.resolve(data());await pending;assert.equal(count,before);assert.equal(c.getSnapshot().data,null);});
test('writes are single-flight; success shown only after reload',async()=>{const gate=deferred();const c=new RosterController({load:async()=>data()},'facility-a',true);await c.refresh();let sent=0;const p=c.mutate(async()=>{sent++;await gate.promise;});assert.equal(await c.mutate(async()=>{sent++;}),false);assert.equal(c.getSnapshot().notice,null);gate.resolve();assert.equal(await p,true);assert.equal(sent,1);assert.equal(c.getSnapshot().notice,'저장했습니다.');});
test('conflict reloads latest list and preserves error without resubmitting draft',async()=>{let sent=0;const c=new RosterController({load:async()=>data()},'facility-a',true);await c.refresh();assert.equal(await c.mutate(async()=>{sent++;throw new RosterError('version_conflict');}),false);assert.equal(sent,1);assert.equal(c.getSnapshot().issue,'version_conflict');assert.equal(c.getSnapshot().notice,null);});
test('write success plus failed reload does not report current list as ready',async()=>{let calls=0;const c=new RosterController({load:async()=>{if(++calls>1)throw new RosterError('temporarily_unavailable');return data();}},'facility-a',true);await c.refresh();assert.equal(await c.mutate(async()=>{}),false);assert.equal(c.getSnapshot().data,null);assert.equal(c.getSnapshot().phase,'error');});
test('destroy during pending write never restores personal data or triggers old reload',async()=>{let calls=0;const gate=deferred();const c=new RosterController({load:async()=>{calls++;return data();}},'facility-a',true);await c.refresh();const p=c.mutate(()=>gate.promise);c.destroy();gate.resolve();assert.equal(await p,false);assert.equal(calls,1);});

test('facility/account disposal during CSRF prevents a deferred roster write from ever being dispatched',async()=>{
 const {createRosterTransport}=await import('./transport.ts');const gate=deferred();const paths=[];let observedSignal;
 const transport=createRosterTransport(async(path)=>{paths.push(path);if(path==='/api/auth/csrf'){await gate.promise;return new Response(JSON.stringify({headerName:'X-CSRF-TOKEN',token:'other_account_token'}),{headers:{'Content-Type':'application/json'}});}return new Response(null,{status:204});});
 const c=new RosterController({...transport,load:async()=>data()},'facility-a',true);await c.refresh();
 const pending=c.mutate(signal=>{observedSignal=signal;return transport.empty('/api/facilities/facility-a/managed-accounts/student-a/password-reset',{expectedDirectoryVersion:'directory-v1',newPassword:'different-new-password'},signal);});
 c.destroy();assert.equal(observedSignal.aborted,true);gate.resolve();assert.equal(await pending,false);assert.deepEqual(paths,['/api/auth/csrf']);
});

test('controller disposal also cancels transport requests owned by legacy callbacks without an explicit signal',async()=>{
 const {createRosterTransport}=await import('./transport.ts');const gate=deferred();const paths=[];
 const transport=createRosterTransport(async(path)=>{paths.push(path);await gate.promise;return new Response(JSON.stringify({headerName:'X-CSRF-TOKEN',token:'later_identity_token'}),{headers:{'Content-Type':'application/json'}});});
 const c=new RosterController({...transport,load:async()=>data()},'facility-a',true);await c.refresh();
 const pending=c.mutate(()=>transport.empty('/api/old-write',{}));c.destroy();gate.resolve();assert.equal(await pending,false);assert.deepEqual(paths,['/api/auth/csrf']);
});
