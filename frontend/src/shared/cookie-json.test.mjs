/* global Response, AbortController, ReadableStream */
import test from 'node:test';
import assert from 'node:assert/strict';
import { createCookieJsonClient } from './cookie-json.ts';

const json=(body,status=200)=>new Response(JSON.stringify(body),{status,headers:{'Content-Type':'application/json'}});
const csrf=()=>json({headerName:'X-CSRF-TOKEN',token:'fixture-token'});
const deferred=()=>{let resolve;const promise=new Promise(r=>resolve=r);return{promise,resolve};};

test('cookie client pins same-origin policy and captures immutable mutation before CSRF',async()=>{
 const waiting=deferred(), calls=[];const client=createCookieJsonClient({fetch:async(path,init)=>{calls.push({path,init});return path.endsWith('/csrf')?waiting.promise:json({ok:true});}});
 const body={value:'original'};const request=client.post('/api/example',body);body.value='changed';waiting.resolve(csrf());await request;
 assert.equal(calls.length,2);assert.equal(calls[1].init.body,'{"value":"original"}');
 for(const {init}of calls){assert.equal(init.credentials,'same-origin');assert.equal(init.mode,'same-origin');assert.equal(init.cache,'no-store');assert.equal(init.redirect,'error');}
 assert.equal(calls[1].init.headers['X-CSRF-TOKEN'],'fixture-token');
});
test('cancel during ignored CSRF abort cannot start a later mutation',async()=>{
 for(const cancelKind of ['signal','all']){
  const waiting=deferred();let mutations=0;const client=createCookieJsonClient({fetch:async(path)=>{if(path.endsWith('/csrf'))return waiting.promise;mutations++;return json({});}});
  const controller=new AbortController();const pending=client.post('/api/example',{},controller.signal);const rejected=assert.rejects(pending,{code:'aborted'});
  if(cancelKind==='signal')controller.abort();else client.cancelPending();await rejected;waiting.resolve(csrf());await Promise.resolve();await Promise.resolve();assert.equal(mutations,0);
 }
});
test('deadline bounds a fetch implementation that ignores cancellation',async()=>{
 const client=createCookieJsonClient({fetch:()=>new Promise(()=>{}),timeoutMs:10});
 await assert.rejects(client.get('/api/example'),{code:'timeout'});
});
test('deadline cancels a response stream that never completes',async()=>{
 let cancelled=false;const client=createCookieJsonClient({fetch:async()=>new Response(new ReadableStream({cancel(){cancelled=true;}}),{headers:{'Content-Type':'application/json'}}),timeoutMs:10});
 await assert.rejects(client.get('/api/example'),{code:'timeout'});assert.equal(cancelled,true);
});
test('bounded JSON requires UTF8, media type, complete body and local API path',async()=>{
 const values=[new Response('not json',{headers:{'Content-Type':'application/json'}}),new Response('{}',{headers:{'Content-Type':'text/html'}}),new Response(new Uint8Array([0xff]),{headers:{'Content-Type':'application/json'}}),json({message:'too long'})];
 for(const response of values){const client=createCookieJsonClient({fetch:async()=>response,maxResponseBytes:8});await assert.rejects(client.get('/api/example'),{code:'invalid_response'});}
 let called=false;const client=createCookieJsonClient({fetch:async()=>{called=true;return json({});}});await assert.rejects(client.get('https://foreign.example/api/example'),{code:'invalid_input'});assert.equal(called,false);
});
