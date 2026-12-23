import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const schema = read('schemas/deployment-directory.v1.schema.json');
const fixtures = read('fixtures/deployment-directory-v1.json');

for (const name of ['query', 'directory']) {
  test('deployment directory / ' + name, () => {
    const ajv = new Ajv2020();
    const check = ajv.compile({$defs: schema.$defs, $ref: '#/$defs/' + name});
    const {valid, invalid} = fixtures[name];
    assert.equal(schema.$defs.pageSize.default, 12);
    assert.ok(valid.length && invalid.length);
    for (const sample of valid) {
      assert.equal(check(sample), true, ajv.errorsText(check.errors));
      for (const item of sample.items ?? []) {
        assert.equal(check({...sample, items: [{...item, apiKey: randomUUID()}]}), false);
        for (const pageSize of [12, 24, 48, 10, 20, 50, 100]) {
          const page = {...sample, pageSize, total: pageSize, items: Array(pageSize).fill(item)};
          assert.equal(check(page), true, ajv.errorsText(check.errors));
          assert.equal(check({...page, items: [...page.items, item]}), false);
        }
      }
    }
    for (const sample of invalid) assert.equal(check(sample), false);
  });
}
