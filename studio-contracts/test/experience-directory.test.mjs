import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const schema = read('schemas/experience-directory.v1.schema.json');
const fixtures = read('fixtures/experience-directory-v1.json');
const ajv = new Ajv2020();
ajv.addFormat('uuid', new RegExp(schema.$defs.id.pattern, 'i'));
const document = ajv.compile(read('schemas/legacy-mobile-home.schema.json'));

for (const name of ['homeQuery', 'experienceQuery', 'homePage', 'previewQuery', 'previewPage', 'previewRun']) {
  test('experience directory / ' + name, () => {
    const check = ajv.compile({$defs: schema.$defs, $ref: '#/$defs/' + name});
    const {valid, invalid} = fixtures[name];
    assert.ok(valid.length && invalid.length);
    if (name.endsWith('Query')) {
      assert.equal(schema.$defs.pageSize.default, 12);
      for (const pageSize of [12, 24, 48, 10, 20, 50, 100]) assert.equal(check({...valid[0], pageSize}), true);
    }
    for (const sample of valid) {
      assert.equal(check(sample), true, ajv.errorsText(check.errors));
      if (name !== 'homePage') continue;
      for (const item of sample.items) {
        assert.equal(document(item.document), true, ajv.errorsText(document.errors));
        assert.equal(check({...sample, items: [{...item, builtinTemplateKey: 'doubao'}]}), false);
      }
    }
    for (const sample of invalid) assert.equal(check(sample), false);
  });
}
