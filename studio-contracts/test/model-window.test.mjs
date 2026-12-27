import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const schema = name => JSON.parse(readFileSync(new URL('../schemas/' + name + '.schema.json', import.meta.url)));

test('builder and definition allow explicit Pi budgets larger than the legacy fallback', () => {
  const budgets = name => schema(name).$defs.execution.properties.piCompaction;
  const definition = budgets('agent-definition.v1');
  assert.deepEqual(budgets('agent-builder.v1'), definition);
  const validate = new Ajv2020().compile(definition);
  assert.ok(validate({ reserveTokens: 70000, keepRecentTokens: 20000 }));
  assert.ok(!validate({ reserveTokens: 2147483647, keepRecentTokens: 0 }));
});

test('deployment and immutable model pin agree on optional context capacity', () => {
  const deployment = schema('legacy-deployment');
  const pin = schema('model-pin.v1');
  const directory = schema('deployment-directory.v1').$defs.deployment.properties.config;
  assert.deepEqual(pin.properties.contextWindow, deployment.properties.contextWindow);
  assert.deepEqual(pin.properties.contextWindow, directory.properties.contextWindow);
  const validate = new Ajv2020({strict:false}).compile(pin);
  const base = {baseUrl:'https://example.test/v1',modelName:'test-model',credentialRef:'FIXTURE'};
  assert.ok(validate(base));
  for (const contextWindow of [8192, 256000, 1048576]) assert.ok(validate({...base,contextWindow}));
  for (const contextWindow of [-1, 0, 1.5, '128k', null, 2147483648]) assert.ok(!validate({...base,contextWindow}));
});
