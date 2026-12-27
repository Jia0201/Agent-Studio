import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const load = name => JSON.parse(readFileSync(new URL(name, import.meta.url)));
const check = new Ajv2020({strict:false}).compile(load('../schemas/builtin-activity.v1.schema.json'));
const sample = load('../fixtures/builtin-activity.json');

test('详情只展示本次操作的执行证据', () => {
  assert.ok(check(sample));
  const {result, ...action} = sample;
  assert.ok(check({...action, action:'save', steps:[]}));
  assert.ok(check({...action, status:'processing', finishedAt:null, steps:[]}));
  assert.ok(!check({...sample, status:'failed'}));
  assert.ok(!check({...sample, action:'edit'}));
  assert.ok(!check({...sample, input:'synthetic'}));
  assert.ok(!check({...sample, steps:[{...sample.steps[0], body:'synthetic'}]}));
  assert.ok(!check({...sample, steps:[{...sample.steps[0], step:'other'}]}));
});
