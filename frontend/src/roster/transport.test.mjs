/* global Response, AbortController, queueMicrotask */
import test from 'node:test';import assert from 'node:assert/strict';import {createRosterTransport,RosterError} from './transport.ts';import {parseDirectoryVersionResult} from '@runners-high/contracts';
const json=(v,status=200)=>new Response(JSON.stringify(v),{status,headers:{'Content-Type':'application/json'}});
const csrf=()=>json({headerName:'X-CSRF-TOKEN',token:'masked_token'});
const page=(patch={})=>({status:'ready',facilityId:'facility-a',snapshotId:'snapshot-a',rosterVersion:'directory-v1',scopeKey:'scope-a',effectiveAt:'2026-11-03T00:00:00.000Z',generatedAt:'2026-11-03T00:00:00.000Z',totalCount:0,offset:0,limit:100,nextOffset:null,items:[],...patch});
function sequence(responses){const calls=[];return{calls,t:createRosterTransport(async(path,init)=>{calls.push({path,init});const r=responses.shift();if(r instanceof Error)throw r;assert.ok(r);return r;})};}
const code=name=>e=>e instanceof RosterError&&e.code===name;
test('snapshot uses fresh csrf, same-origin cookies and empty is authoritative',async()=>{const h=sequence([csrf(),json(page())]);const value=await h.t.load('facility-a',false);assert.equal(value.roster.totalCount,0);assert.equal(h.calls[1].init.headers['X-CSRF-TOKEN'],'masked_token');assert.equal(h.calls[1].init.body,'{"limit":100}');for(const c of h.calls){assert.equal(c.init.credentials,'same-origin');assert.equal(c.init.redirect,'error');assert.equal(c.init.cache,'no-store');}});
test('scope or identity mismatches in later page fail rather than partial success',async()=>{const row={studentId:'student-a',facilityId:'facility-a',displayName:'A',status:'active',teacherAccountIds:[]};const h=sequence([csrf(),json(page({limit:1,totalCount:2,items:[row],nextOffset:1})),json(page({limit:1,totalCount:2,offset:1,items:[{...row,studentId:'student-b'}],snapshotId:'foreign-snapshot'}))]);await assert.rejects(h.t.load('facility-a',false),code('invalid_response'));});
test('roster unavailable and auth errors remain distinct',async()=>{for(const [status,reason,expected] of [[403,'permission_denied','forbidden'],[409,'snapshot_expired','snapshot_expired'],[503,'provider_error','temporarily_unavailable']]){const h=sequence([csrf(),json({status:'unavailable',facilityId:'facility-a',reason},status)]);await assert.rejects(h.t.load('facility-a',false),code(expected));}});
test('snapshot and managed-account versions must align',async()=>{const h=sequence([csrf(),json(page()),json({directoryVersion:'directory-v2',facilityId:'facility-a',effectiveAt:'2026-11-03T00:00:00.000Z',accounts:[]})]);await assert.rejects(h.t.load('facility-a',true),code('version_conflict'));});
test('mutations require exact success and schema; unknown status cannot confirm a save',async()=>{await assert.rejects(sequence([csrf(),json({directoryVersion:'directory-v2'},202)]).t.mutate('/api/test','PUT',{},parseDirectoryVersionResult),code('invalid_response'));await assert.rejects(sequence([csrf(),json({directoryVersion:'directory-v2',password:'secret'})]).t.mutate('/api/test','PUT',{},parseDirectoryVersionResult),code('invalid_response'));});
test('credential failure differs from revoked session',async()=>{await assert.rejects(sequence([csrf(),json({code:'invalid_credentials'},401)]).t.empty('/api/auth/change-password',{}),code('invalid_credentials'));await assert.rejects(sequence([csrf(),json({code:'unauthenticated'},401)]).t.empty('/api/auth/change-password',{}),code('unauthenticated'));});
test('204 is necessary for reset confirmation and tokens are fetched anew',async()=>{const h=sequence([csrf(),new Response(null,{status:204}),csrf(),new Response(null,{status:204})]);await h.t.empty('/api/test',{});await h.t.empty('/api/test',{});assert.equal(h.calls.filter(c=>c.path==='/api/auth/csrf').length,2);});
test('malformed csrf cannot submit credentials',async()=>{const h=sequence([json({headerName:'Authorization',token:'fake'})]);await assert.rejects(h.t.empty('/api/test',{newPassword:'private'}),code('invalid_response'));assert.equal(h.calls.length,1);});

test('cancelling between CSRF and send blocks both JSON mutations and empty credential writes',async()=>{
 for(const empty of [true,false]){
  let release;const gate=new Promise(resolve=>release=resolve);const paths=[];const abort=new AbortController();
  const t=createRosterTransport(async(path)=>{paths.push(path);if(path==='/api/auth/csrf'){await gate;return csrf();}return empty?new Response(null,{status:204}):json({directoryVersion:'directory-v2'});});
  const pending=empty?t.empty('/api/test',{},abort.signal):t.mutate('/api/test','PUT',{},parseDirectoryVersionResult,200,abort.signal);
  abort.abort();release();await assert.rejects(pending,code('aborted'));assert.deepEqual(paths,['/api/auth/csrf']);
 }
});
test('already-sent mutation cancellation remains unconfirmed and never resubmits',async()=>{
 let release;const gate=new Promise(resolve=>release=resolve);const paths=[];const abort=new AbortController();let sent;
 const posted=new Promise(resolve=>sent=resolve);const t=createRosterTransport(async(path)=>{paths.push(path);if(path==='/api/auth/csrf')return csrf();sent();await gate;return new Response(null,{status:204});});
 const pending=t.empty('/api/test',{},abort.signal);await posted;abort.abort();release();await assert.rejects(pending,code('aborted'));assert.deepEqual(paths,['/api/auth/csrf','/api/test']);
});

test('transport pending cancellation does not poison a later freshly mounted identity',async()=>{
 let release;const gate=new Promise(resolve=>release=resolve);let tokens=0;const paths=[];
 const t=createRosterTransport(async(path)=>{paths.push(path);if(path==='/api/auth/csrf'){if(++tokens===1)await gate;return csrf();}return new Response(null,{status:204});});
 const old=t.empty('/api/old-write',{});t.cancelPending();release();await assert.rejects(old,code('aborted'));
 await t.empty('/api/new-write',{});assert.deepEqual(paths,['/api/auth/csrf','/api/auth/csrf','/api/new-write']);
});


test('disposal at every CSRF completion microtask boundary prevents an unsent legacy mutation',async()=>{
 const {RosterController}=await import('./controller.ts');
 for(let ticks=0;ticks<32;ticks++){
  let disposed=false;let latePosts=0;let posted=0;
  const transport=createRosterTransport(async(path)=>{
   if(path==='/api/auth/csrf')return csrf();
   posted++;if(disposed)latePosts++;
   return json({directoryVersion:'directory-v2'});
  });
  const controller=new RosterController({...transport,load:async()=>({roster:{status:'ready',students:[]},managed:null})},'facility-a',true);
  await controller.refresh();
  const pending=controller.mutate(()=>transport.mutate('/api/old-write','PUT',{},parseDirectoryVersionResult));
  let finish;const disposedDone=new Promise(resolve=>finish=resolve);
  const step=n=>queueMicrotask(()=>{if(n===0){disposed=true;controller.destroy();finish();}else step(n-1);});
  step(ticks);await Promise.all([pending,disposedDone]);
  assert.equal(latePosts,0,`late write at microtask ${ticks}`);assert.ok(posted<=1);
  // A fresh generation must remain usable after cancellation of the old context.
  disposed=false;await transport.mutate('/api/new-write','PUT',{},parseDirectoryVersionResult);
 }
});
