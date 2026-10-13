import assert from 'node:assert/strict';
import test from 'node:test';
import { observeLightweight } from './adapters/lightweight-rules.ts';

const person = { name: 'person', score: .9, box: { x: 0, y: 0, width: 100, height: 100 } };
test('absence of detection never proves an empty seat; reading is unsupported', () => {
  const r = observeLightweight([], [], 100, 100);
  assert.deepEqual(Object.values(r.observations), ['unknown','unknown','unknown','unknown']);
  assert.equal(r.reasonCodes.reading_or_writing, 'unsupported_observation');
});
test('phone object alone is insufficient evidence of interaction', () => {
  const r = observeLightweight([person, {name:'cell phone',score:.9,box:{x:40,y:40,width:10,height:10}}], [],100,100);
  assert.equal(r.observations.person_visible,'yes');
  assert.equal(r.observations.phone_interaction,'unknown');
});
test('visible hand proximity is required; multiple people keep assignment unknown', () => {
  const points = Array.from({length:33},()=>({x:.2,y:.2,visibility:0})); points[15]={x:.45,y:.45,visibility:.9};
  const phone={name:'cell phone',score:.9,box:{x:40,y:40,width:10,height:10}};
  assert.equal(observeLightweight([person,phone],points,100,100).observations.phone_interaction,'yes');
  assert.equal(observeLightweight([person,person,phone],points,100,100).observations.phone_interaction,'unknown');
});
