import test from 'node:test';import assert from 'node:assert/strict';import {AXES,variants,readingPrediction} from './decisions.mjs';
const thresholds=()=>Object.fromEntries(AXES.map(a=>[a,.1]));
const config=()=>({reader:{low:0,high:1},behaviorAlpha:Object.fromEntries(AXES.filter(a=>a!=='reading_or_writing').map(a=>[a,0])),gateThresholds:thresholds(),v8GateThresholds:thresholds(),v9GateThresholds:thresholds()});
test('disabled confidence corrections preserve original decision',()=>{assert.equal(readingPrediction(-1,1000,0,1),false);assert.equal(readingPrediction(1,-1000,0,1),true);});
test('strong reading evidence can correct original while weak evidence keeps it',()=>{assert.equal(readingPrediction(-1,10,0,.99),true);assert.equal(readingPrediction(-1,1,0,.99),false);});
test('other axes come from protected full-frame mixture, not crop decisions',()=>{let p=Array(46).fill(-10);p.fill(10,30,35);assert.equal(variants(p,config())['v10-dual'].phone_interaction,'no');});
test('person visibility failure is independent and fully blocked still abstains',()=>{let p=Array(46).fill(10);p[41]=-100;let r=variants(p,config())['v10-dual-gate'];assert.equal(r.person_visible,'unknown');assert.equal(r.reading_or_writing,'yes');p.fill(-100,41);assert.deepEqual(new Set(Object.values(variants(p,config())['v10-dual-gate'])),new Set(['unknown']));});
test('invalid outputs fail instead of silently classifying',()=>{assert.throws(()=>variants(Array(46).fill(NaN),config()));assert.throws(()=>readingPrediction(1,0,1,0));});
