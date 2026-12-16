import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const schema = read('schemas/external-agent.v1.schema.json');
const examples = read('fixtures/external-agent-v1.json');
const ajv = new Ajv2020();

for (const [name, {valid, invalid}] of Object.entries(examples)) {
  test('external agent v1 / ' + name, () => {
    const validate = ajv.compile(name === 'request' ? schema
      : {$defs: schema.$defs, $ref: '#/$defs/' + name});
    assert.ok(valid.length && invalid.length);
    for (const value of valid) assert.equal(validate(value), true, ajv.errorsText(validate.errors));
    for (const value of invalid) assert.equal(validate(value), false, JSON.stringify(value));
  });
}

test('stream defaults to SSE and upload limits apply to the entire turn', () => {
  assert.equal(schema.$defs.request.properties.stream.default, true);
  const validate = ajv.compile(schema);
  assert.equal(validate({input:'a'.repeat(32769)}), false);
  const attachments = Array.from({length:9}, (_, i) => ({name:i + '.txt', contentBase64:''}));
  assert.equal(validate({input:'read', attachments}), false);
  assert.equal(validate({input:'read', attachments:attachments.slice(0, 8)}), true);
});

test('published orders.csv example matches the shared non-streaming fixture', () => {
  const request = examples.request.valid.find(x => x.attachments?.[0]?.name === 'orders.csv');
  assert.equal(request.stream, false);
  assert.equal(Buffer.from(request.attachments[0].contentBase64, 'base64').toString(),
    'orderId,amount\nA001,0\n');
  const instructions = readFileSync(new URL('../docs/external-agent-v1.md', import.meta.url), 'utf8');
  assert.ok(instructions.includes(JSON.stringify(request)));
});
