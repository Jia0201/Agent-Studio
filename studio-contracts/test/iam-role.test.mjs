import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv from 'ajv/dist/2020.js';
const valid = new Ajv().compile(JSON.parse(readFileSync(new URL('../schemas/iam-role.v1.schema.json', import.meta.url))));
test('role grants are scoped, resource edits require an explicit list', () => {
  const role = {scope:'space',name:'文案审核',permissions:['menu.prompts','prompt.edit'],resourceIds:['prompt-a']};
  assert.ok(valid(role));
  for (const change of [{scope:'tenant'},{scope:'platform'},{resourceIds:[]},{tenantId:'other'},
    {permissions:['platform.tenants.read']},{resourceIds:['*']},{permissions:['menu.prompts']}]) {
    assert.equal(valid({...role,...change}), false);
  }
  assert.ok(valid({scope:'platform',name:'只读',permissions:['platform.tenants.read'],resourceIds:[]}));
});

const uuid = '10000000-0000-4000-9000-000000000001';
const validSummary = new Ajv().compile(JSON.parse(readFileSync(new URL('../schemas/iam-summary.v1.schema.json',import.meta.url))));
test('review authority belongs to the exact role scope', () => {
  for (const scope of ['platform', 'tenant', 'space']) {
    const role = {scope,name:'权限审阅',permissions:[scope+'.roles.review'],resourceIds:[]};
    assert.ok(valid(role));
    assert.equal(valid({...role,scope:scope==='space'?'tenant':'space'}),false);
  }
});
test('each summary endpoint is paired with scoped resource IDs, never an inferred product of grants', () => {
  for (const kind of ['agent','skill','mcp','experience']) {
    const role = {scope:'space',name:'发布审阅',permissions:['space.'+kind+'.summary.read'],resourceIds:[],resourceGrants:{[kind]:[uuid]}};
    assert.ok(valid(role));
    for (const change of [{scope:'tenant'},{permissions:['menu.skills']},{permissions:[kind+'.summary.read']},
      {resourceGrants:{}},{resourceGrants:{[kind]:[]}}, {resourceGrants:{[kind]:[uuid,uuid]}},
      {resourceGrants:{[kind]:['*']}},{resourceGrants:{...role.resourceGrants,credential:[uuid]}}]) {
      assert.equal(valid({...role,...change}),false);
    }
    const summary = {resourceId:uuid,kind,items:[{version:'2',publishedAt:null}],...(kind==='experience'?{enabled:false}:{})};
    assert.ok(validSummary(summary));
    assert.equal(validSummary({...summary,credentialId:uuid}),false);
    assert.equal(validSummary({...summary,items:[{...summary.items[0],definition:{}}]}),false);
  }
});

test('a role reviewer never receives assignments, target IDs or account IDs', () => {
  const review = new Ajv().compile(JSON.parse(readFileSync(new URL('../schemas/iam-review.v1.schema.json',import.meta.url))));
  const item = {name:'发布审阅',permissions:['space.agent.summary.read','agent.summary.read']};
  assert.ok(review({scope:'space',items:[item]}));
  for (const changed of [{userId:uuid},{assignments:[]},{resourceId:uuid}]) {
    assert.equal(review({scope:'space',items:[{...item,...changed}]}),false);
  }
});
