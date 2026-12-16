import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const load = name => JSON.parse(readFileSync(new URL(name, import.meta.url)));
const validate = new Ajv2020().compile(load('../schemas/tool-decision.v1.schema.json'));
for (const sample of load('../fixtures/tool-decision.json').cases) {
  test('tool decision ' + sample.name, () => assert.equal(validate(sample.input), sample.valid));
}
