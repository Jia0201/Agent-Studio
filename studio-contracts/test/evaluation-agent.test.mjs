import test from 'node:test';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../'+path, import.meta.url)));
const schema = read('schemas/evaluation-agent.v1.schema.json');
const samples = read('fixtures/evaluation-agent.json');
const check = key => new Ajv2020({strict:false}).compile({...schema,$ref:'#/$defs/'+key});
test('offline requests reject unknown fields and malformed trial settings', () => {
  const valid = check('offline_experiment');
  for (const body of samples.offline_experiments) assert.ok(valid(body));
  for (const fields of samples.invalid_offline_fields) assert.ok(!valid({suite_id:'suite-1', ...fields}));
  for (const body of [{}, {suite_id:null}, {suite_version_id:' '}]) assert.ok(!valid(body));
});
test('only simulation and replay targets can be submitted without the Agent execution gateway', () => {
  const valid = check('offline_target');
  for (const target of samples.offline_targets) assert.ok(valid(target));
  for (const target of samples.rejected_targets) assert.ok(!valid(target));
  for (const field of ['api_key','system_prompt','temperature','judge_deployment_id']) {
    assert.ok(!valid({runner:'local_simulator',[field]:randomUUID()}), field);
  }
});
for (const [key, bad] of Object.entries(samples.invalid)) test(key+' rejects invalid evaluation data', () => {
  const valid = check(key);
  assert.ok(valid(samples[key]));
  assert.ok(!valid({...samples[key],...bad}));
});
test('generation can reuse an editor conversation but never accepts a runtime session or judge binding', () => {
  const valid = check('generation');
  const {conversation_id, ...legacy} = samples.generation;
  assert.ok(valid(legacy));
  assert.ok(valid({...legacy, conversation_id}));
  for (const value of [null, '', 'exec_untrusted', 123]) assert.ok(!valid({...legacy, conversation_id:value}));
  assert.ok(!valid({...legacy, session_id:conversation_id}));
  assert.ok(!check('job')({...samples.job, conversation_id}));
});
test('expansion requires reviewed seeds and service results require successful runs', () => {
  const expansion = {...samples.generation,stage:'expand',seeds:samples.generated.items};
  const valid = check('generation');
  assert.ok(!valid(expansion));
  assert.ok(valid({...expansion,confirmed_seeds:true}));
  const {confirmed_run_count,...job} = samples.job;
  const result = {...job, observations:[structuredClone(samples.observation)]};
  const accepted = check('judged');
  assert.ok(accepted(result));
  result.observations[0].transcript.status='failed';
  assert.ok(!accepted(result));
});
test('volume is independent of concurrency and context is supplied by the versioned case', () => {
  const job = {...samples.job, confirmed_run_count:10000, confirmed_turn_count:20000, context_mode:'continue'};
  assert.ok(check('job')(job));
  assert.ok(!check('job')({...job, session_id:'caller-supplied'}));
  assert.ok(check('contextQueries')(['订单是 001', '再查一次']));
  assert.ok(!check('contextQueries')([' ']));
});

test('knowledge suites require the base and a complete query and expectation pair', () => {
  const valid=check('knowledgeSuite');
  const body={base_id:randomUUID(),name:'售后知识',cases:[{input:'如何退货',expected_text:'退货指南'}]};
  assert.ok(valid(body));
  assert.ok(!valid({...body,workspace_id:randomUUID()}));
  assert.ok(!valid({...body,cases:[{input:'如何退货'}]}));
  assert.ok(!valid({...body,cases:[{...body.cases[0],passed:true}]}));
});

test('resource checks pin the version and explicit count without accepting execution overrides', () => {
  const valid=check('checkJob');
  const body={kind:'skill',suite_id:'s1',revision:1,confirmed_run_count:10000};
  assert.ok(valid(body));
  assert.ok(valid({...body,kind:'knowledge'}));
  for (const fields of [{revision:0},{kind:'agent'},{confirmed_run_count:0},{script:'custom'},{base_id:randomUUID()}]) {
    assert.ok(!valid({...body,...fields}));
  }
});

test('batch assembly accepts part references only', () => {
  const valid=check('assemble');
  const body={id:randomUUID(),parts:['batch_1','batch_2']};
  assert.ok(valid(body));
  assert.ok(!valid({...body,parts:[]}));
  assert.ok(!valid({...body,parts:[{id:'batch_1',passed:100}]}));
  assert.ok(!valid({...body,summary:{candidate_pass_rate:1}}));
});

test('Skill Agent jobs require explicit release pins and counts and reject client-supplied scores', () => {
  const valid=check('skillAgentJob');
  const job={kind:'skill_agent',suite_id:'sksuite-1',revision:3,application_id:randomUUID(),
    candidate_version_id:randomUUID(),trials:1,threshold:0.75,confirmed_run_count:10000};
  assert.ok(valid(job));
  assert.ok(valid({...job,baseline_version_id:randomUUID(),judge_deployment_id:randomUUID()}));
  for (const fields of [{revision:0},{threshold:1.1},{trials:0},{trials:6},{application_id:'other'},
          {candidate_version_id:'draft'},{confirmed_run_count:0},{skill_markdown:'fake'},{results:[]},{assembly:{}}])
    assert.ok(!valid({...job,...fields}));
});

test('Skill execution evidence cannot include tool arguments, mock flags or fabricated client verdicts', () => {
  const valid=check('skillEvidence');
  const row={run_id:'run-1',activation:'loaded',latency_ms:15,output:'已完成'};
  assert.ok(valid(row));
  assert.ok(valid({...row,tokens:17,activation:'unknown'}));
  for(const fields of [{mock:true},{passed:true},{activation:'predicted'},{tokens:-1},{arguments:{}},{judge:{score:1}}])
    assert.ok(!valid({...row,...fields}));
});
