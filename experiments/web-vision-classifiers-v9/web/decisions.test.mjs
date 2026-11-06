import test from 'node:test';
import assert from 'node:assert/strict';
import {AXES,predict,variants} from './decisions.mjs';
const thresholds=Object.fromEntries(AXES.map(a=>[a,.5]));
test('person uncertainty does not erase other observable axes',()=>{
 const out=predict([1,1,1,1,1],[-10,10,10,10,10],thresholds);
 assert.equal(out.person_visible,'unknown');assert.equal(out.reading_or_writing,'yes');
});
test('all blocked axes still abstain',()=>{
 assert.deepEqual(Object.values(predict([1,1,1,1,1],[-10,-10,-10,-10,-10],thresholds)),Array(5).fill('unknown'));
});
test('v9 decisions use full frame, never crop result',()=>{
 const full=Array(25).fill(10),roi=Array(25).fill(-10);
 const out=variants(full,roi,thresholds,thresholds);
 assert.equal(out['v9-full-gate'].phone_interaction,'yes');
 assert.deepEqual(Object.values(out['v8-roi-gate']),Array(5).fill('unknown'));
});
test('invalid outputs are rejected',()=>assert.throws(()=>predict([NaN,0,0,0,0])));
