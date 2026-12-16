import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const load = (path) => JSON.parse(readFileSync(new URL(path, import.meta.url), 'utf8'));
const { $defs } = load('../schemas/external-agent-connection.v1.schema.json');
const { cases } = load('../fixtures/external-agent-connections.json');
const ajv = new Ajv2020({ strict: true });
const validators = new Map();
assert.ok(cases.length);
for (const { name, value, definition, valid } of cases) {
  test('private external connection / ' + name, () => {
    if (!validators.has(definition)) {
      validators.set(definition, ajv.compile({ $defs, $ref: '#/$defs/' + definition }));
    }
    assert.equal(validators.get(definition)(value), valid);
  });
}
