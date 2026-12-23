import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const fixtures = read('fixtures/context-compaction-hook-v1.json');
const { $defs } = read('schemas/context-compaction-hook.v1.schema.json');
for (const name of ['update', 'result']) {
  test('context compaction hook / ' + name, () => {
    const validate = new Ajv2020({ strict: true }).compile({ $defs, $ref: '#/$defs/' + name });
    for (const sample of fixtures[name].valid) assert.ok(validate(sample), JSON.stringify(validate.errors));
    for (const sample of fixtures[name].invalid) assert.equal(validate(sample), false);
    if (name === 'result') {
      const result = fixtures.result.valid[1];
      assert.equal(validate({...result, records:Array(51).fill(result.records[0])}), false);
    }
  });
}
