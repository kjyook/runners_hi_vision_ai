import test from 'node:test';
import assert from 'node:assert/strict';
import {AXES,predict,cropRgba} from './decisions.mjs';
test('missing target evidence suppresses every behavior',()=>{
 assert.deepEqual(predict([10,10,10,10,10],[-10,10,10,10,10],Object.fromEntries(AXES.map(a=>[a,.5]))),Object.fromEntries(AXES.map(a=>[a,'unknown'])));
});
test('one hidden working area does not erase unrelated visible head output',()=>{
 const p=predict([1,1,1,1,1],[10,10,-10,10,10],Object.fromEntries(AXES.map(a=>[a,.5])));
 assert.equal(p.phone_interaction,'unknown');assert.equal(p.head_down,'yes');
});
test('fixed crop retains correct columns and rows without interpolation',()=>{
 const rgba=Uint8ClampedArray.from({length:11*2*4},(_,i)=>i);
 const out=cropRgba(rgba,11,2);assert.equal(out.width,8);assert.equal(out.height,2);
 assert.deepEqual([...out.rgba],[...rgba.slice(4,36),...rgba.slice(48,80)]);
});
test('nonfinite outputs fail instead of becoming a behavior label',()=>{
 assert.throws(()=>predict([NaN,1,1,1,1]));
});
