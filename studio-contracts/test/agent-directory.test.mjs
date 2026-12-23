import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const fixtures = read('fixtures/agent-directory-v1.json');
const ajv = new Ajv2020({ strict: true });

for (const name of ['applicationQuery', 'applicationPage', 'connectionQuery', 'connectionPage']) {
  test('agent directory / ' + name, () => {
    const schema = name.startsWith('application') ? 'agent-directory' : 'external-agent-connection';
    const { $defs } = read('schemas/' + schema + '.v1.schema.json');
    const check = ajv.compile({ $defs, $ref: '#/$defs/' + name });
    const { valid, invalid } = fixtures[name];
    assert.ok(valid.length && invalid.length);
    for (const sample of valid) assert.equal(check(sample), true, ajv.errorsText(check.errors));
    for (const sample of invalid) assert.equal(check(sample), false);
    if (name.endsWith('Query')) {
      assert.equal($defs.pageSize.default, 12);
      for (const pageSize of [12, 24, 48, 10, 20, 50, 100]) assert.equal(check({pageSize}), true);
      assert.equal(check({ page: 1, search: '%_'.repeat(60) }), true);
      assert.equal(check({ page: 1, search: '字'.repeat(121) }), false);
    } else {
      const sample = valid.find(page => page.items.length);
      assert.equal(check({ ...sample, items: Array(101).fill(sample.items[0]) }), false);
    }
  });
}
