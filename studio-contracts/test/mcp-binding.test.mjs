import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const schema = JSON.parse(readFileSync(new URL('../schemas/mcp-binding.v1.schema.json', import.meta.url)));
const fixtures = JSON.parse(readFileSync(new URL('../fixtures/mcp-binding.v1.json', import.meta.url)));
const validate = new Ajv2020({strict:true,allErrors:true}).compile(schema);
for (const sample of fixtures.cases) test(sample.name, () => {
  assert.equal(validate({...fixtures.base,...sample.patch}), sample.valid, JSON.stringify(validate.errors));
});
test('Unicode and zero model/tool parameters survive JSON serialization', () => {
  const copy=JSON.parse(JSON.stringify(fixtures.base));
  assert.equal(copy.catalog[0].inputSchema.properties.offset.default,0);
  assert.equal(copy.catalog[0].description,'只读订单查询／中文');
  assert.equal(copy.revision,'9007199254740993');
});
