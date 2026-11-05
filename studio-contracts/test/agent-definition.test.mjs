import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
import {execFileSync} from 'node:child_process';

test('all adapter allowlists are generated from the same fixture', () => {
 execFileSync('python3', [new URL('../generate_model_parameter_keys.py', import.meta.url).pathname, '--check']);
});
test('a configuration can preserve an incomplete member without inventing a model', () => {
  const schema = JSON.parse(readFileSync(new URL('../schemas/agent-definition.v1.schema.json', import.meta.url)));
  const ajv = new Ajv2020({strict: true});
  ajv.addFormat('uuid', /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);
  const validate = ajv.compile(schema);
  assert.equal(validate({schemaVersion:'agent-definition/1',name:'售后助手',entryMemberKey:'main',members:[{key:'main',name:'客服',model:null,systemPrompt:'',parameters:{temperature:0},skills:[],mcpBindings:[],allowTargets:[]}],limits:{maxIterations:8,timeoutMs:30000}}),true);
});

test('frozen Agent parameter examples preserve values and reject untrusted fields', () => {
 const schema=JSON.parse(readFileSync(new URL('../schemas/agent-definition.v1.schema.json', import.meta.url)));
 const fixture=JSON.parse(readFileSync(new URL('../fixtures/agent-model-parameters.json', import.meta.url)));
 const ajv=new Ajv2020({strict:true});ajv.addFormat('uuid', /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);const validate=ajv.compile(schema);
 for(const example of fixture.cases){const value=structuredClone(fixture.base);value.members[0].parameters=example.parameters;assert.equal(validate(value),example.valid,example.name);}
});

test('adapter schemas reject invalid thinking and Responses effort at the resolved boundary', () => {
 const schema=JSON.parse(readFileSync(new URL('../schemas/agent-definition.v1.schema.json', import.meta.url)));
 const fixture=JSON.parse(readFileSync(new URL('../fixtures/agent-model-parameters.json', import.meta.url)));
 for(const example of fixture.adapterCases){
  const ajv=new Ajv2020({strict:true});ajv.addFormat('uuid', /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);
  const validate=ajv.compile({$defs:schema.$defs,$ref:`#/$defs/${example.adapter.replaceAll('-','')}Parameters`});
  assert.equal(validate(example.parameters),example.schemaValid??example.valid,example.name);
 }
});
