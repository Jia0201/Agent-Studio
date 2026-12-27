import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL(path, import.meta.url)));
const validate = new Ajv2020({strict:false}).compile(read('../schemas/builtin-agent.v1.schema.json'));
const cases = read('../fixtures/builtin-agent.json');

test('内置助手只展示完整的技能配置，故障时拒绝部分配置', () => {
  for (const input of cases.valid) assert.ok(validate(input));
  for (const input of cases.invalid) assert.ok(!validate(input));
  const [card] = cases.valid;
  for (const change of [{files:['LICENSE.txt']}, {revision:'latest'}, {sourceUrl:'invalid'}, {script:'invalid'}]) {
    assert.ok(!validate({...card, skills:[{...card.skills[0], ...change}]}));
  }
});
