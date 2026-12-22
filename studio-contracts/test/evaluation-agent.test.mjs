import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../'+path, import.meta.url)));
const schema = read('schemas/evaluation-agent.v1.schema.json');
const samples = read('fixtures/evaluation-agent.json');
const check = key => new Ajv2020({strict:false}).compile({...schema,$ref:'#/$defs/'+key});
for (const [key, bad] of Object.entries(samples.invalid)) test(key+' rejects invalid evaluation data', () => {
  const valid = check(key);
  assert.ok(valid(samples[key]));
  assert.ok(!valid({...samples[key],...bad}));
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
