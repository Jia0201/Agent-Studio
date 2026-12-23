import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const load = file => JSON.parse(readFileSync(new URL('../' + file, import.meta.url)));
const {base, cases} = load('fixtures/agent-strategy.json');
const schema = load('schemas/agent-definition.v1.schema.json');
const validate = new Ajv2020({strict:true}).compile({$defs:schema.$defs,$ref:'#/$defs/execution'});
for (const sample of cases)
  test('agent strategy ' + sample.name, () => {
    assert.equal(validate({...base, ...sample.patch}), sample.valid, JSON.stringify(validate.errors));
  });
test('the builder model proposes only scoped references and no commands', () => {
  const propose = new Ajv2020({strict:false}).compile(load('schemas/agent-builder-plan.v1.schema.json'));
  const member = {name:'审核',role:'复核证据',id:'reviewer',deploymentId:'model2'};
  const valid = execution => propose({reply:'调整',changes:{execution}});
  assert.ok(valid({mode:'plan',members:[member]}));
  assert.equal(valid({members:[{...member,deploymentId:'external'}]}),false);
  assert.equal(valid({resources:{skill:[]}}),false);
  assert.equal(valid({autoApprove:true}),false);
  assert.ok(valid({modelRoles:{decisionType:'llm',decisionDeploymentId:'model2',orchestrationDeploymentId:'model1'}}));
  assert.equal(valid({modelRoles:{decisionType:'jev',decisionDeploymentId:'model3'}}),false);
  assert.equal(valid({modelRoles:{decisionType:'llm',decisionDeploymentId:'decision1'}}),false);
  assert.equal(valid({modelRoles:{decisionType:'jev'}}),false);
  const draft = load('schemas/agent-builder.v1.schema.json').$defs.execution;
  for (const [key, definition] of Object.entries(schema.$defs.execution.properties)) {
    if (key === 'modelRoles') {
      const {decisionPin,orchestrationPin,...editable} = definition.properties;
      assert.deepEqual(decisionPin,{$ref:'#/$defs/modelPin'});
      assert.deepEqual(orchestrationPin,decisionPin);
      assert.deepEqual(draft.properties[key], {...definition,properties:editable});
      continue;
    }
    assert.deepEqual(draft.properties[key], definition);
    if (['harnessCompaction','adkCompaction','piCompaction'].includes(key)) {
      // Only explicit user input can change the selected engine's settings.
      assert.equal(valid({[key]:{}}), false);
      continue;
    }
    assert.deepEqual(load('schemas/agent-builder-plan.v1.schema.json').$defs.execution.properties[key], definition);
  }
});
test('TypeScript input validator agrees with Java and canonical wire cases', async () => {
  const {execFileSync} = await import('node:child_process');
  const {fileURLToPath} = await import('node:url');
  const helper = fileURLToPath(new URL('./helpers/agent-strategy-zod.mjs', import.meta.url));
  const result = execFileSync(process.execPath,['--experimental-strip-types', helper],{encoding:'utf8',timeout:30000});
  assert.deepEqual(JSON.parse(result),cases.map(item => item.valid));
});
test('the execution pin carries the same policy and only the frozen root targets', () => {
  const pin = load('schemas/model-pin.v1.schema.json').properties.studioExecution;
  const {entryMemberKey, allowTargets, ...policy} = pin.properties;
  // The managed Service pin must never carry settings meant for a different runner.
  const {harnessCompaction, adkCompaction, piCompaction, modelRoles, ...managed} = schema.$defs.execution.properties;
  assert.deepEqual(policy, managed);
  assert.deepEqual(pin.required,[...schema.$defs.execution.required,'entryMemberKey','allowTargets']);
  assert.equal(allowTargets.uniqueItems, true);
  assert.deepEqual(entryMemberKey,schema.$defs.key);
});
