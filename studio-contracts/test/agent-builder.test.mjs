import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const load = name => JSON.parse(readFileSync(new URL(name, import.meta.url)));
const check = new Ajv2020({strict:false}).compile(load('../schemas/agent-builder.v1.schema.json'));
for (const sample of load('../fixtures/agent-builder.json').cases) {
  test('Agent Builder v1 ' + sample.name, () => assert.equal(check(sample.input), sample.valid));
}
test('Builder limits file access to new messages and never accepts file origins', () => {
  const command = {action:'message',revision:1,input:'read',fileAccess:true};
  assert.ok(check(command));
  const file = {name:'input.txt', contentBase64:'YWJj'};
  assert.ok(check({...command, attachments:[file]}));
  assert.ok(!check({...command, attachments:[{...file, path:'/tmp/file'}]}));
  assert.ok(!check({...command, attachments:Array(9).fill(file)}));
  assert.ok(!check({action:'approve', revision:1, fileAccess:true}));
});
const plan = new Ajv2020({strict:false}).compile(load('../schemas/agent-builder-plan.v1.schema.json'));
test('supervisor proposals carry scoped models and at most 15 children', () => {
  const propose = members => plan({reply:'调整分工',changes:{execution:{collaboration:'supervisor',leader:'',members}}});
  const child = {id:'orders',name:'订单专员',role:'核对订单',deploymentId:''};
  const team = Array.from({length:15},(_,i)=>({...child,id:'child_'+i,name:'专员'+i,deploymentId:'model1'}));
  assert.ok(propose([]));
  assert.ok(propose(team));
  assert.equal(propose([...team,child]),false);
  assert.equal(propose([{...child,deploymentId:'external'}]),false);
  assert.equal(propose([{...child,allowTargets:['main']}]),false);
});
test('model proposes scoped references, never commands or permission changes', () => {
  const valid = {reply:'建议配置',changes:{name:'客服',deploymentId:'model1',skillVersionIds:['skill1']}};
  assert.ok(plan(valid));
  assert.ok(plan({reply:'你想服务哪些客户？',changes:{}}));
  for (const changes of [{mode:'auto'}, {action:'save'}, {deploymentId:'arbitrary'}, {memoryResourceIds:['memory1','memory1']}])
    assert.equal(plan({...valid,changes}),false);
});
const preference = new Ajv2020({strict:false}).compile(load('../schemas/model-default.v1.schema.json'));
for (const sample of load('../fixtures/model-default.json').cases) {
  test('Personal model default v1 ' + sample.name, () => assert.equal(preference(sample.input), sample.valid));
}

test('an application pins one runtime, its members bind separate skill and MCP versions', () => {
  const edit = load('../fixtures/agent-builder.json').cases.find(c=>c.name==='supervisor with two children').input;
  const child = edit.draft.execution.members[0];
  child.skillVersionIds = ['aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'];
  child.mcpConnectionIds = ['bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'];
  for (const runtime of ['agentscope','pi','google-adk']) {
    edit.draft.runtime = runtime;
    assert.ok(check(edit));
  }
  child.runtime = 'pi';
  assert.equal(check(edit),false);
  delete child.runtime;
  edit.draft.runtime = 'other';
  assert.equal(check(edit),false);
  delete edit.draft.runtime;
  child.mcpConnectionIds = ['mcp1'];
  assert.equal(check(edit),false);
  const propose = child => plan({reply:'修改订单专员',changes:{execution:{members:[
    {id:'orders',name:'订单专员',role:'核对订单',deploymentId:'',...child}]}}});
  assert.ok(propose({skillVersionIds:['skill1'],mcpConnectionIds:['mcp2']}));
  assert.ok(propose({mcpConnectionIds:[]}));
  for (const invalid of [{skillVersionIds:['mcp1']},{mcpConnectionIds:['mcp1','mcp1']},
    {mcpConnectionIds:['skill1']},{skillVersionIds:child.skillVersionIds},{runtime:'pi'}]) assert.equal(propose(invalid),false);
  assert.equal(plan({reply:'自动切换',changes:{runtime:'pi'}}),false);
});
