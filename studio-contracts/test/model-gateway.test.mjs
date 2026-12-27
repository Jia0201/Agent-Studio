import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv from 'ajv/dist/2020.js';
const read = name => JSON.parse(readFileSync(new URL('../' + name, import.meta.url)));
const schema = read('schemas/model-gateway.v1.schema.json');
const {valid, invalid} = read('fixtures/model-gateway.json');
const validate = new Ajv().compile(schema);
test('internal model gateway settings and aggregate metrics', () => {
  assert.ok(validate(valid));
  assert.ok(validate({...valid, policy:{...valid.policy, concurrency:100}}));
  for (const key of ['rps', 'rpm', 'concurrency', 'timeoutSeconds'])
    assert.equal(valid.policy[key], schema.$defs.policy.properties[key].default);
  assert.ok(validate({...valid, policy:{...valid.policy, rps:50, rpm:300}}));
  for (const [key, value] of invalid)
    assert.equal(validate({...valid, policy:{...valid.policy,[key]:value}}), false);
  assert.equal(validate({...valid, metrics:{...valid.metrics,headers:{}}}), false);
});

test('legacy writes may omit the per-second limit, current snapshots always return it', () => {
  const {rps, ...legacy} = valid.policy;
  const policy = new Ajv().compile({$defs:schema.$defs, $ref:'#/$defs/policy'});
  assert.ok(policy(legacy));
  assert.equal(validate({...valid, policy:legacy}), false);
});
