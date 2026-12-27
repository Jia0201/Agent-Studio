import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL(path, import.meta.url), 'utf8'));
const validate = new Ajv2020().compile(read('../schemas/agent-api-key-create.v1.schema.json'));
const { valid, invalid } = read('../fixtures/agent-api-key-create.json');

test('agent key creation accepts per-key limits and older clients', () => {
  for (const input of valid) assert.ok(validate(input), JSON.stringify(validate.errors));
  for (const input of invalid) assert.equal(validate(input), false);
});

test('agent key grant edits keep secret fields immutable and allow explicit renewal', () => {
  const check = new Ajv2020().compile(read('../schemas/agent-api-key-update.v1.schema.json'));
  const examples = read('../fixtures/agent-api-key-update.json');
  for (const input of examples.valid) assert.ok(check(input), JSON.stringify(check.errors));
  for (const input of examples.invalid) assert.equal(check(input), false);
});

test('agent key limit edits require a positive limit and a revision', () => {
  const check = new Ajv2020().compile(read('../schemas/agent-api-key-limit.v1.schema.json'));
  const examples = read('../fixtures/agent-api-key-limit.json');
  for (const input of examples.valid) assert.ok(check(input), JSON.stringify(check.errors));
  for (const input of examples.invalid) assert.equal(check(input), false);
});

const {$defs} = read('../schemas/agent-api-key-directory.v1.schema.json');
const directory = read('../fixtures/agent-api-key-directory.json');
for (const [name, samples] of Object.entries(directory)) {
  test('agent key directory / ' + name, () => {
    const check = new Ajv2020().compile({$defs, $ref: '#/$defs/' + name});
    for (const input of samples.valid) assert.ok(check(input), JSON.stringify(check.errors));
    for (const input of samples.invalid) assert.equal(check(input), false);
    if (name === 'keyQuery' || name === 'optionQuery') {
      assert.ok(check({search: '字'.repeat(128)}));
      assert.equal(check({search: '字'.repeat(129)}), false);
    }
  });
}
test('agent key receipts never expose secrets', () => {
  const check = new Ajv2020().compile({$defs, $ref: '#/$defs/publicKey'});
  const item = directory.keyPage.valid[0].items[0];
  assert.ok(check(item));
  for (const field of ['secret', 'secretHash', 'ciphertext']) assert.equal(check({...item, [field]: ''}), false);
});
