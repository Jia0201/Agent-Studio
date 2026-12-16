import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv from 'ajv/dist/2020.js';
const read = p => JSON.parse(readFileSync(new URL('../'+p, import.meta.url), 'utf8'));
const ajv = new Ajv({strict: true});
ajv.addSchema(read('schemas/knowledge.v1.schema.json'), 'knowledge');
test('knowledge operations, pins and references', () => {
  for (const {part, value, valid} of read('fixtures/knowledge-v1.json')) {
    assert.equal(ajv.getSchema('knowledge#/$defs/'+part)(value), valid, part);
  }
});
