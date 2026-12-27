import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv from 'ajv/dist/2020.js';
const load = name => JSON.parse(readFileSync(new URL('../' + name, import.meta.url)));
const validate = new Ajv().compile(load('schemas/model-conversation-page.v1.schema.json'));
const page = load('fixtures/model-conversation-page.json');
test('model pagination is bounded and returns personal conversation summaries only', () => {
  assert.ok(validate(page));
  for (const invalid of [{page:0},{pageSize:101},{total:-1},{items:[{...page.items[0], userId:'private'}]}])
    assert.equal(validate({...page,...invalid}),false);
});
