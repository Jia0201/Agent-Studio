import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const load = name => JSON.parse(readFileSync(new URL(name, import.meta.url)));
const check = new Ajv2020({strict:false}).compile(load('../schemas/agent-builder.v1.schema.json'));
for (const sample of load('../fixtures/agent-builder.json').cases) {
  test('Agent Builder v1 ' + sample.name, () => assert.equal(check(sample.input), sample.valid));
}
for (const [name, examples] of Object.entries(load('../fixtures/agent-builder-queries.json'))) {
  test('Builder GET ' + name + ' validates decoded query names and values', () => {
    const { $defs } = load('../schemas/agent-builder.v1.schema.json');
    const validate = new Ajv2020({strict:false}).compile({ $defs, $ref:'#/$defs/' + name });
    for (const raw of examples.valid) assert.ok(validate(Object.fromEntries(new URLSearchParams(raw))));
    for (const [error, samples] of Object.entries(examples.invalid)) {
      for (const raw of samples) {
        const params = new URLSearchParams(raw);
        const values = Object.fromEntries(params);
        if (error === 'DUPLICATE_QUERY_PARAMETER') assert.ok(params.size > Object.keys(values).length);
        else assert.ok(!validate(values));
      }
    }
  });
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
test('queue commands share the server contract before a revision is assigned', () => {
  const { $defs } = load('../schemas/agent-builder.v1.schema.json');
  const validate = new Ajv2020({strict:false}).compile({ $defs, $ref:'#/$defs/queueCommand' });
  const cases = load('../fixtures/agent-builder-queue.json');
  for (const sample of cases.valid) assert.ok(validate(sample));
  for (const sample of cases.invalid) assert.ok(!validate(sample));
});
test('following an existing builder operation cannot submit, enqueue or modify a turn', () => {
  const { $defs } = load('../schemas/agent-builder.v1.schema.json');
  const follow = new Ajv2020({strict:false}).compile($defs.follow);
  const queue = new Ajv2020({strict:false}).compile({ $defs, $ref:'#/$defs/queueCommand' });
  const cases = load('../fixtures/agent-builder-queue.json').follow;
  for (const sample of cases.valid) {
    assert.ok(follow(sample));
    assert.ok(!check(sample) && !queue(sample));
  }
  for (const sample of cases.invalid) assert.ok(!follow(sample));
});
test('idle dispatch enqueues only a fresh, revision-appropriate message', () => {
  const cases = load('../fixtures/agent-builder-queue.json').immediate;
  for (const sample of cases.valid) assert.ok(check(sample));
  for (const sample of cases.invalid) assert.ok(!check(sample));
});
test('queue dispatch can supply a revision and draft but cannot replace the stored input', () => {
  const dispatch = {action:'dispatch', revision:2};
  assert.ok(check(dispatch));
  assert.ok(check({...dispatch,revision:0}));
  for (const injected of [{input:'override'}, {fileAccess:true}, {attachments:[]}, {mode:'auto'},
    {builderDeploymentId:'04b97be7-3e90-49d3-bbe5-32f8f4ce1f09'}])
    assert.ok(!check({...dispatch,...injected}));
});
test('agent progress separates root model and tool events from private runtime payloads', () => {
  const { $defs } = load('../schemas/agent-builder.v1.schema.json');
  const valid = new Ajv2020({strict:false}).compile($defs.agentStep);
  const cases = load('../fixtures/agent-builder-steps.json');
  for (const item of [...cases.valid, ...cases.directory]) assert.ok(valid(item));
  for (const item of cases.invalid) assert.ok(!valid(item));
  const start = cases.valid[0];
  const call = {...start,kind:'tool_start',tool:'studio_read_text'};
  for (const item of [start,call,{...start,kind:'model_end'},{...call,kind:'tool_end',failed:true}])
    assert.ok(valid(item));
  for (const item of [{...start,iteration:0},{...start,reasoning:'private'},{...start,failed:true},
    {...start,kind:'tool_start'},{...call,tool:'unknown'},{...call,arguments:{}},{...call,output:'private'}])
    assert.ok(!valid(item));
});
const deployment = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';
const skill = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const mcp = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const plan = new Ajv2020({strict:false}).compile(load('../schemas/agent-builder-plan.v1.schema.json'));
test('supervisor proposals carry scoped models and at most 15 children', () => {
  const propose = members => plan({reply:'调整分工',changes:{execution:{collaboration:'supervisor',leader:'',members}}});
  const child = {id:'orders',name:'订单专员',role:'核对订单',deploymentId:''};
  const team = Array.from({length:15},(_,i)=>({...child,id:'child_'+i,name:'专员'+i,deploymentId:deployment}));
  assert.ok(propose([]));
  assert.ok(propose(team));
  assert.equal(propose([...team,child]),false);
  assert.equal(propose([{...child,deploymentId:'external'}]),false);
  assert.equal(propose([{...child,allowTargets:['main']}]),false);
});
test('model proposes scoped references, never commands or permission changes', () => {
  const valid = {reply:'建议配置',changes:{name:'客服',deploymentId:deployment,skillVersionIds:[skill]}};
  assert.ok(plan(valid));
  assert.ok(plan({...valid,changes:{knowledgeBindings:[{id:deployment,revision:'3'}]}}));
  assert.ok(!plan({...valid,changes:{knowledgeBindings:[{id:deployment,revision:'0'}]}}));
  assert.ok(plan({reply:'你想服务哪些客户？',changes:{}}));
  for (const changes of [{mode:'auto'}, {action:'save'}, {deploymentId:'arbitrary'}, {deploymentId:'model1'}, {knowledgeBindings:['knowledge2']}, {memoryResourceIds:['memory1','memory1']}])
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
  assert.ok(propose({skillVersionIds:[skill],mcpConnectionIds:[mcp]}));
  assert.ok(propose({mcpConnectionIds:[]}));
  for (const invalid of [{skillVersionIds:['mcp1']},{mcpConnectionIds:['mcp1','mcp1']},
    {mcpConnectionIds:['skill1']},{skillVersionIds:[skill,skill]},{runtime:'pi'}]) assert.equal(propose(invalid),false);
  for (const runtime of ['agentscope','pi','google-adk'])
    assert.ok(plan({reply:'切换应用底座',changes:{runtime}}));
  for (const changes of [{runtime:'other'}, {runtime:null}, {execution:{runtime:'pi'}}, {builderRuntime:'pi'}])
    assert.equal(plan({reply:'切换底座',changes}),false);
});

test('draft progress carries only known fields and counts, separate from model steps', () => {
  const { $defs } = load('../schemas/agent-builder.v1.schema.json');
  const validate = new Ajv2020({strict:false}).compile({ $defs, $ref:'#/$defs/draftProgress' });
  const cases = load('../fixtures/agent-builder-steps.json').draftProgress;
  const changes = load('../schemas/agent-builder-plan.v1.schema.json').properties.changes;
  assert.deepEqual([...$defs.draftProgress.properties.field.enum].sort(), Object.keys(changes.properties).sort());
  for (const item of cases.valid) assert.ok(validate(item));
  for (const item of cases.invalid) assert.ok(!validate(item));
});
