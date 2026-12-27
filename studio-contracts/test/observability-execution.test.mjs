import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv from 'ajv/dist/2020.js';
const load = name => JSON.parse(readFileSync(new URL('../' + name, import.meta.url)));
const validate = new Ajv().compile(load('schemas/observability-execution.v1.schema.json'));
const { agent, child, call } = load('fixtures/observability-execution.json');
test('agent totals never carry turn text', () => {
  assert.ok(validate(agent));
  assert.ok(validate({...agent, agent_id:null, agent_name:null}));
  assert.equal(validate({...agent, calls:-1}), false);
  assert.equal(validate({...agent, input_preview:'text'}), false);
});
test('execution children require parent linkage and cannot contain debug data', () => {
  assert.ok(validate(child));
  for (const extra of [{parent_span_id:null},{turn_preview:{}},{debugDetails:{}},{output:'private'},{kind:'unknown'}])
    assert.equal(validate({...child,...extra}),false);
});

test('directory and call pages are disjoint, bounded, and exclude trace details', () => {
  const page = {items: [call], total: 3, limit: 12, offset: 0};
  for (const items of [[], [agent], [call], [{...call, input_preview: null}]])
    assert.ok(validate({...page, items}));
  for (const extra of [{limit:201}, {offset:-1}, {items:[child]}, {items:[agent,call]}, {spans:[]}])
    assert.equal(validate({...page, ...extra}), false);
  for (const extra of [{output_preview:'text'}, {input_preview:'a'.repeat(513)}, {spans:[child]},
    {run_id:'private'}, {anomalies:[]}, {evaluations:[]}, {tool_names:[]}])
    assert.equal(validate({...page, items:[{...call, ...extra}]}), false);
});
