import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const data = file => JSON.parse(readFileSync(new URL(file, import.meta.url), 'utf8'));
const validate = new Ajv2020().compile(data('../schemas/session-probe.v1.schema.json'));
for (const sample of data('../fixtures/session-probe.json')) {
  test('offline session probe ' + sample.name, () => {
    assert.equal(validate(sample.input), sample.valid, JSON.stringify(validate.errors));
  });
}
