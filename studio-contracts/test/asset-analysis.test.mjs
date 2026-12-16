import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const load = name => JSON.parse(readFileSync(new URL('../' + name, import.meta.url), 'utf8'));
const schema = load('schemas/asset-analysis.v1.schema.json');
const {valid, invalid} = load('fixtures/asset-analysis-v1.json');
const check = new Ajv2020({strict: false}).compile(schema);
const options = new Ajv2020({strict: false}).compile({$defs: schema.$defs, $ref: '#/$defs/options'});

test('asset analysis requires a fixed pin and an explicit mode', () => {
  for (const value of valid) {
    assert.ok(check(value));
    const {pin, ...request} = value;
    assert.ok(options(request));
    assert.equal(options(value), false);
    assert.equal(check(request), false);
  }
  for (const value of invalid) assert.equal(check(value), false);
});
test('untrusted locations and actor overrides cannot be analysis options', () => {
  const {pin, ...input} = valid[2];
  for (const key of ['path','url','bucket','objectKey','sessionId','userId','tenantId','runId'])
    assert.equal(options({...input, [key]: 'foreign'}), false);
});
