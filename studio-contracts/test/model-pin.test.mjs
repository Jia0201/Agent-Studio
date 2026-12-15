import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv from 'ajv/dist/2020.js';
const load = name => JSON.parse(readFileSync(new URL('../' + name, import.meta.url)));
const validate = new Ajv({strictRequired: false}).compile(load('schemas/model-pin.v1.schema.json'));
for (const sample of load('fixtures/model-pin.json')) {
  test('model pin ' + sample.name, () => assert.equal(validate(sample.input), sample.valid));
}
