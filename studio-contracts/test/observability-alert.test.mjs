import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv from 'ajv/dist/2020.js';

const load = name => JSON.parse(readFileSync(new URL('../' + name, import.meta.url)));
const validate = new Ajv().compile(load('schemas/observability-alert.v1.schema.json'));
for (const sample of load('fixtures/observability-alert.json')) {
  test('observability alert ' + sample.name, () => assert.equal(validate(sample.input), sample.valid));
}
