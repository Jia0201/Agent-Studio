import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL(path, import.meta.url), 'utf8'));
const schema = read('../schemas/gateway-turn.v1.schema.json');
const cases = read('../fixtures/gateway-turn-v1.json');
test('builder context uses the builder field allowlist without memory grants', () => {
  const draft = read('../schemas/agent-builder.v1.schema.json').$defs.draft;
  const boundary = schema.$defs.builderContext.properties.draft;
  assert.deepEqual(boundary.required, draft.required);
  assert.deepEqual(Object.keys(boundary.properties).sort(),
    Object.keys(draft.properties).filter(key => key !== 'memoryResourceIds').sort());
});
test('gateway command and confirmed rejection use disjoint wire types', () => {
  const ajv = new Ajv2020();
  for (const [check, samples] of [
    [ajv.compile(schema), cases], [ajv.compile(schema.$defs.rejected), cases.rejected],
  ]) {
    for (const value of samples.valid) assert.ok(check(value), JSON.stringify(check.errors));
    for (const value of samples.invalid) assert.equal(check(value), false);
  }
});
