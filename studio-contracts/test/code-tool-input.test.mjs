import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const validate = new Ajv2020().compile(read('schemas/code-tool-input.v1.schema.json'));
const fixture = read('fixtures/code-tool-input.json');

test('offline code tools carry only an object of arguments', () => {
  for (const row of fixture.valid) assert.equal(validate(row), true);
  for (const row of fixture.invalid) assert.equal(validate(row), false);
  assert.equal(validate({}), false);
});
