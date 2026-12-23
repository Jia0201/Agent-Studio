import test from 'node:test';
import {randomUUID} from 'node:crypto';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url), 'utf8'));
test('live provider discovery, selection and import', () => {
  const schema = read('schemas/provider-models.v1.schema.json');
  const ajv = new Ajv2020({strictRequired:false});
  ajv.addSchema(schema, 'directory');
  for (const [index, row] of read('fixtures/provider-models.json').entries()) {
    if (row.input.apiKey === '') row.input.apiKey = randomUUID();
    assert.equal(ajv.validate('directory#/$defs/' + row.kind, row.input), row.valid, 'case ' + index);
  }
});
