import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = name => JSON.parse(readFileSync(new URL('../schemas/' + name + '.v1.schema.json', import.meta.url)));
const uuid = 'acde834d-1430-4a3e-9809-4d73bf553215';
test('member pins are unique published tool revisions, separate from host tools', () => {
  const validate = new Ajv2020({strict:true}).compile(read('agent-definition'));
  const member = {key:'main',name:'客服',model:null,systemPrompt:'',parameters:{},skills:[],mcpBindings:[],allowTargets:[]};
  const valid = customToolBindings => validate({schemaVersion:'agent-definition/1',name:'助手',entryMemberKey:'main',
    members:[{...member,customToolBindings}],limits:{maxIterations:8,timeoutMs:30000}});
  const pin = {id:uuid,revision:'3'};
  assert.ok(valid([pin]));
  assert.ok(!valid([pin,pin]));
  assert.ok(!valid([{...pin,revision:'latest'}]));
  assert.ok(!valid([{...pin,source:'return 1'}]));
});

test('only the grant fields and business input may cross the execution bridge', () => {
  const valid = new Ajv2020({strict:true}).compile(read('agent-tool-execution'));
  const request = {tenantId:uuid,workspaceId:uuid,userId:uuid,officialRuntimeSessionId:'exec_'+'1'.repeat(32),
    memberKey:'worker',name:'lookup',resourceVersionId:uuid,runId:uuid,operationId:uuid,input:{id:'order'}};
  assert.ok(valid(request));
  for (const patch of [{resourceVersionId:undefined},{url:'https://example.invalid'},{code:'print(1)'},
        {operationId:'abc'},{officialRuntimeSessionId:uuid},{input:[]}])
    assert.ok(!valid({...request,...patch}));
});
