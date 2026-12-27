import test from 'node:test';
import { debugDetailsSchema, readDebugDetails } from '../typescript/legacy/agent/debug-execution.ts';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = name => JSON.parse(readFileSync(new URL('../'+name,import.meta.url),'utf8'));
const validator = new Ajv2020({strict:true});
validator.addSchema(read('schemas/debug-execution-details.v1.schema.json'),'debug');
test('private debug event bodies and query options', () => {
  const check=validator.getSchema('debug');
  for (const sample of read('fixtures/debug-execution-details.json')) {
    assert.equal(check(sample.input),sample.valid,sample.name);
    assert.equal(debugDetailsSchema.safeParse(sample.input).success,sample.valid,sample.name);
  }
  assert.equal(readDebugDetails('tool.call',{output:'unexpected'}),undefined);
  assert.equal(readDebugDetails('agent.instance.completed',{request:'unexpected'}),undefined);
  assert.equal(readDebugDetails('model.call.started',{request:'unexpected'}),undefined);
  assert.equal(readDebugDetails('tool.result',{output:'ok'})?.output,'ok');
  assert.equal(readDebugDetails('model.call.completed',{request:'x'.repeat(16001)}),undefined);
  assert.equal(check({request:'x'.repeat(16001)}),false);
  for (const [name,ok,bad] of [['readOption','1','true'], ['captureOption',false,'false'],
    ['run','11111111-1111-4111-8111-111111111111','1-1-1-1-1']]) {
    const validate=validator.getSchema('debug#/$defs/'+name);
    assert.equal(validate(ok),true);
    assert.equal(validate(bad),false);
  }
});
