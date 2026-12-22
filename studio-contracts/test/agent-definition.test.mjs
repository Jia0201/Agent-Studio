import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
test('a configuration can preserve an incomplete member without inventing a model', () => {
  const schema = JSON.parse(readFileSync(new URL('../schemas/agent-definition.v1.schema.json', import.meta.url)));
  const ajv = new Ajv2020({strict: true});
  ajv.addFormat('uuid', /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);
  const validate = ajv.compile(schema);
  assert.equal(validate({schemaVersion:'agent-definition/1',name:'售后助手',entryMemberKey:'main',members:[{key:'main',name:'客服',model:null,systemPrompt:'',parameters:{temperature:0},skills:[],mcpBindings:[],allowTargets:[]}],limits:{maxIterations:8,timeoutMs:30000}}),true);
});

test('application and member icons share the same builtins in saved definitions and templates', () => {
  const read = file => JSON.parse(readFileSync(new URL('../schemas/' + file, import.meta.url)));
  const icon = read('agent-definition.v1.schema.json').$defs.icon;
  const template = read('legacy-application-template.schema.json').properties.definition.properties;
  const names = icon.oneOf[0].properties.name.enum;
  assert.equal(new Set(names).size, 32);
  const ajv = new Ajv2020({strict: true});
  ajv.addFormat('uuid', /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);
  for (const shape of [icon, template.icon, template.members.items.properties.icon]) {
    assert.deepEqual(shape.oneOf[0].properties.name.enum, names);
    const validate = ajv.compile(shape);
    for (const name of names) assert.ok(validate({kind: 'builtin', name}), name);
    assert.ok(!validate({kind: 'builtin', name: 'unknown'}));
    assert.ok(!validate({kind: 'builtin', name: 'chart', assetId: 'mixed'}));
    assert.ok(validate({kind: 'upload', assetId: '90b20db3-35d3-4083-8bb2-8a22091b3676'}));
  }
});
