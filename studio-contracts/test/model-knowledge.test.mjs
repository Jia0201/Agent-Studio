import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url), 'utf8'));
test('knowledge context is resolved by a scoped model and delivery only', () => {
  const schema = read('schemas/model-knowledge.v1.schema.json');
  const ajv = new Ajv2020({strict: true});
  const check = ajv.compile(schema);
  for (const row of read('fixtures/model-knowledge.json')) assert.equal(check(row.request), row.valid);
  const result = ajv.compile(schema.$defs.result);
  assert.ok(result({context:'test'}));
  assert.ok(result({context:'test',retrySuggested:true}));
  assert.ok(!result({context:'test',retrySuggested:'true'}));
  assert.ok(!result({context:'test',prompt:'unsafe'}));
});

test('knowledge pins require an owner or a scoped deployment and a valid digest', () => {
  const check = new Ajv2020({strictRequired:false}).compile(read('schemas/model-pin.v1.schema.json'));
  const pin = {baseUrl:'https://example.org/v1',modelName:'test',credentialRef:'MODEL_KEY',studioKnowledge:'a'.repeat(64)};
  assert.ok(!check(pin));
  pin.owner = {tenantId:'t',workspaceId:'w',userId:'u'};
  assert.ok(check(pin));
  assert.ok(!check({...pin,studioKnowledge:'forged'}));
});
