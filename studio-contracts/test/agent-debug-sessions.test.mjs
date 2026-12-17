import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const schema = read('schemas/agent-debug-sessions.v1.schema.json');
const fixtures = read('fixtures/agent-debug-sessions-v1.json');
for (const [name, {valid, invalid}] of Object.entries(fixtures)) {
  test('debug session history / ' + name, () => {
    const ajv = new Ajv2020();
    const check = ajv.compile({$defs: schema.$defs, $ref: '#/$defs/' + name});
    assert.ok(valid.length && invalid.length);
    for (const example of valid) assert.equal(check(example), true, ajv.errorsText(check.errors));
    for (const example of invalid) assert.equal(check(example), false, JSON.stringify(example));
  });
}
