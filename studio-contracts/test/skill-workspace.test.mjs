import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const load = path => JSON.parse(readFileSync(new URL(`../${path}`, import.meta.url), 'utf8'));
const document=load('fixtures/skill-workspace-document.json');
test('deletion confirms only a successful retirement', () => {
  const check = new Ajv2020().compile(load('schemas/skill-workspace-delete.schema.json'));
  const {valid, invalid} = load('fixtures/skill-workspace-delete.json');
  assert.equal(check(valid), true);
  for (const receipt of invalid) assert.equal(check(receipt), false);
});
const validate=new Ajv2020({strict:false}).compile(load('schemas/skill-workspace-document.schema.json'));
test('binary files and unfinished script drafts have no fake runtime requirement',()=>{assert.equal(validate(document),true);assert.equal(validate({...document,files:[]}),true);assert.equal(validate({...document,skillType:'script'}),false);});
test('revision strings and ownership cannot be forged in document',()=>{assert.equal(validate({...document,expectedRevision:'0'}),true);assert.equal(validate({...document,expectedRevision:1}),false);assert.equal(validate({...document,ownerId:'other'}),false);});
test('paths and binary encoding reject unsafe storage input',()=>{for(const path of ['../escape','/absolute','a/../b','a\\b','a//b','a/'])assert.equal(validate({...document,files:[{path,contentBase64:'AA=='}]}),false,path);assert.equal(validate({...document,files:[{path:'valid.bin',contentBase64:'not base64'}]}),false);});
test('diagnostics bind content and never claim runtime verified',()=>{const v=new Ajv2020({strict:false}).compile(load('schemas/skill-workspace-validation.schema.json')),fixture=load('fixtures/skill-workspace-validation.json');assert.equal(v(fixture),true);assert.equal(v({...fixture,runtimeVerified:true}),false);});
