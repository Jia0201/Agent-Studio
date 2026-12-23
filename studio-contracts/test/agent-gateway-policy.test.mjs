import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL(path, import.meta.url), 'utf8'));
const validate = new Ajv2020().compile(read('../schemas/agent-gateway-policy.v1.schema.json'));
const { valid, invalid } = read('../fixtures/agent-gateway-policy.json');

test('gateway policies cover all isolation modes', () => {
  for (const policy of valid) assert.ok(validate(policy), JSON.stringify(validate.errors));
});

test('gateway rejects inconsistent limits, malformed origins and extra fields', () => {
  for (const policy of invalid) assert.equal(validate(policy), false);
});
