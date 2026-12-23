import {readFileSync} from 'node:fs';
import test from 'node:test';
import assert from 'node:assert/strict';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url), 'utf8'));
const {generate, source, run, invalidGenerate, invalidRun} = read('fixtures/skill-builder.json');
const schema = name => new Ajv2020({strict: false}).compile(read('schemas/' + name + '.schema.json'));
test('Skill generation accepts scoped sources, bounded text and workspace documents', () => {
  const validate = schema('skill-builder.v1');
  const draft = read('fixtures/skill-workspace-document.json');
  assert.ok(schema('skill-workspace-document')(draft));
  assert.ok(validate(generate));
  assert.ok(validate({...generate, source, draft}));
  assert.equal(validate({...generate, draft:{...draft,skillType:'script'}}), false);
  for (const invalid of [...invalidGenerate, {materials:Array(7).fill(generate.materials[0])},
    {history:Array(7).fill(generate.history[0])}, {draft:{...draft, expectedRevision:'2'}}]) {
    assert.equal(validate({...generate, ...invalid}), false);
  }
});
test('sandbox run only accepts saved revision, digest and object input', () => {
  const validate = schema('skill-sandbox-run.v1');
  assert.ok(validate(run));
  for (const invalid of invalidRun) assert.equal(validate({...run, ...invalid}), false);
});
test('a scratch run requires a script, explicit policy and no workspace writes', () => {
  const validate = schema('skill-sandbox-preview.v1');
  const document = {...read('fixtures/skill-workspace-document.json'),
    entrypoint:'scripts/main.py', pythonTarget:'py312', policyVersionId:source.id};
  delete document.expectedRevision;
  delete document.basePublishedRevision;
  assert.ok(validate({document,input:{}}));
  for (const extra of [{skillType:'script'},{skillType:'instruction'},{expectedRevision:'1'},{entrypoint:'a.txt'},{policyVersionId:''}])
    assert.equal(validate({document:{...document,...extra},input:{}}),false);
  for (const extra of [{approved:true},{input:[]},{skillId:source.id}])
    assert.equal(validate({document,input:{},...extra}),false);
});
