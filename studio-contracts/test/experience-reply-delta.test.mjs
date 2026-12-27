import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const schema = read('schemas/experience-reply-delta.v1.schema.json');
const check = new Ajv2020().compile(schema);
const {valid, invalid, validStates, invalidStates} = read('fixtures/experience-reply-delta-v1.json');

test('preview and public experience expose only persisted reply text deltas', () => {
  assert.ok(valid.length && invalid.length);
  for (const event of valid) assert.equal(check(event), true);
  for (const event of invalid) assert.equal(check(event), false);
  assert.equal(check({...valid[0], source: 'child'}), false);
  assert.equal(check({...valid[0], eventSequence: '-1'}), false);
});

test('experience stream state is scoped and excludes internal fields', () => {
  const state = new Ajv2020().compile({...schema, $ref:'#/$defs/state'});
  for (const event of validStates) assert.equal(state(event), true);
  for (const event of invalidStates) assert.equal(state(event), false);
});
