import {readFileSync} from 'node:fs';
import test from 'node:test';
import assert from 'node:assert/strict';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url), 'utf8'));
const {generate, source, run, invalidGenerate, invalidRun} = read('fixtures/skill-builder.json');
const schema = name => new Ajv2020({strict: false}).compile(read('schemas/' + name + '.schema.json'));

test('Skill receipts share the public execution step shape but only support the mounted tools', () => {
  const validate = schema('skill-builder-evidence.v1');
  const skill = read('schemas/skill-builder-evidence.v1.schema.json').$defs.agentStep;
  const home = read('schemas/agent-builder.v1.schema.json').$defs.agentStep;
  assert.deepEqual(skill.properties.tool.enum, ['studio_read_text','studio_write_text','load_skill_through_path']);
  assert.ok(skill.properties.tool.enum.every(tool => home.properties.tool.enum.includes(tool)));
  assert.deepEqual(skill, {...home,properties:{...home.properties,tool:skill.properties.tool}});
  const {valid,invalid,directory} = read('fixtures/agent-builder-steps.json');
  const {stream} = read('fixtures/skill-builder.json');
  const records = stream.records.map(r => r.step === 'write_text' ? {...r,step:'read_text'} : r);
  assert.ok(validate({...stream,records,tools:['studio_read_text'],agentSteps:valid}));
  assert.equal(validate({...stream,agentSteps:valid}), false);
  assert.equal(validate({...stream,records:stream.records.map(r=>({...r,payload:{}}))}), false);
  for (const required of ['accepted','submitted','reply']) {
    assert.equal(validate({...stream,records:stream.records.filter(r=>r.step!==required)}), false);
  }
  for (const patch of [{environment:'agentscope'},{runner:'native'},{agentSteps:undefined},
    {records:stream.records.filter(r=>r.step!=='sandbox_closed')}])
    assert.equal(validate({...stream,...patch}), false);
  for (const step of [...invalid,...directory]) assert.equal(validate({...stream,agentSteps:[step]}), false);
});
test('Skill receipts have exactly one session outcome', () => {
  const validate = schema('skill-builder-evidence.v1');
  const {stream,retainedRecord} = read('fixtures/skill-builder.json');
  const records = stream.records.map(r=>r.step==='sandbox_closed' ? retainedRecord : r);
  assert.ok(validate({...stream,records}));
  assert.equal(validate({...stream,records:[...records,retainedRecord]}),false);
  assert.equal(validate({...stream,records:[...stream.records,retainedRecord]}),false);
});
test('Skill generation accepts scoped sources, bounded text and workspace documents', () => {
  const validate = schema('skill-builder.v1');
  const draft = read('fixtures/skill-workspace-document.json');
  assert.ok(schema('skill-workspace-document')(draft));
  assert.ok(validate(generate));
  assert.ok(validate(read('fixtures/skill-builder.json').continue));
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

test('Skill receipt evidence is scoped to actual skill and text calls', () => {
  const validate = schema('skill-builder-evidence.v1');
  const {skillRead, stream, invalidEvidence} = read('fixtures/skill-builder.json');
  assert.ok(validate(skillRead));
  assert.ok(validate(stream));
  for (const patch of invalidEvidence) assert.equal(validate({...skillRead,...patch}),false);
  assert.equal(validate({...stream,tools:skillRead.tools}),false);
  assert.equal(validate({tools:skillRead.tools}),false);
});

test('Skill modes and decisions never convey a replacement draft or publication permission', () => {
  const {modes,invalidModes,decisions,invalidDecisions} = read('fixtures/skill-builder.json');
  const validate = schema('skill-builder.v1');
  for (const mode of modes) assert.ok(validate({...generate,mode}));
  for (const mode of invalidModes) assert.equal(validate({...generate,mode}),false);
  const decide = schema('skill-builder-decision.v1');
  for (const input of decisions) assert.ok(decide(input));
  for (const input of invalidDecisions) assert.equal(decide(input),false);
});

test('pending and applied Skill documents follow the server review mode', () => {
  const validate = schema('skill-builder-evidence.v1');
  const {stream, reviewReceipts, invalidReviewReceipts} = read('fixtures/skill-builder.json');
  for (const entry of reviewReceipts) assert.ok(validate({...stream,...entry}));
  for (const entry of invalidReviewReceipts) assert.equal(validate({...stream,...entry}), false);
});
