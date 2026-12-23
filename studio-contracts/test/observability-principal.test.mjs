import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash, createHmac} from 'node:crypto';
import {readFileSync} from 'node:fs';
import Ajv from 'ajv/dist/2020.js';

const load = name => JSON.parse(readFileSync(new URL('../' + name, import.meta.url)));
const validate = new Ajv().compile(load('schemas/observability-principal.v1.schema.json'));
for (const sample of load('fixtures/observability-principal.json')) {
  test('observability principal ' + sample.name, () => assert.equal(validate(sample.input), sample.valid));
}

test('observability proxy signs the raw path and query', () => {
  const {key,path,query,tenantId,workspaceId,subjectId,timestamp,nonce,signature} =
    load('fixtures/observability-proxy.json');
  const message = ['studio-obs-v1','GET',path,query,tenantId,workspaceId,subjectId,timestamp,nonce].join('\n');
  assert.equal(createHmac('sha256',key).update(message).digest('hex'),signature);
  assert.notEqual(createHmac('sha256',key).update(decodeURIComponent(message)).digest('hex'),signature);
});

// Same synthetic wire vectors as TurnAccessTest and TurnSignatureTest. These
// exercise the signature input, independently of the required span fields.
const turnMac = fields => createHmac('sha256', 'not-a-credential-workbench-turn-vector')
  .update(['studio-obs-turn-v1', ...fields].join('\n')).digest('hex');

test('workspace turn ingest binds the scope and the original UTF-8 bytes', () => {
  const body = '{"spans":[{"turn_preview":{"query":"示例提问"}}]}';
  const sign = (workspace, data) => turnMac(['POST', '/v1/spans', 'local', workspace,
    createHash('sha256').update(data).digest('hex')]);
  const expected = '06b7acee6deb3e35966cfbbf3d1b5175aac5adf1ca527235669b046761d09b40';
  assert.equal(sign('local', body), expected);
  assert.notEqual(sign('other', body), expected);
  assert.notEqual(sign('local', body + '\n'), expected);
});

test('workspace turn read binds the original search encoding and membership', () => {
  const query = 'q=%E6%99%BA%E8%83%BD%20Agent%2B&offset=0&limit=10';
  const sign = (raw, user) => turnMac(['GET', '/v1/traces', raw, 'tenant-01', 'space-02', user,
    '1798800000', '338f4ac4-2065-4554-81d0-777c794f0de1']);
  const expected = '4b5d02435517daf919f2f587ae9dd7f621cd455e0d7e175709ccce1da937ffc6';
  assert.equal(sign(query, 'user-03'), expected);
  assert.notEqual(sign(query, 'user-04'), expected);
  assert.notEqual(sign(decodeURIComponent(query), 'user-03'), expected);
});

const validatePage = new Ajv().compile(load('schemas/observability-signals.v1.schema.json'));
for (const {name, valid, input} of load('fixtures/observability-signals.json')) {
  test('observability signals ' + name, () => {
    const acceptable = validatePage(input)
      && (input.items.at(-1)?.id ?? null) === input.next_after
      && input.items.every(({id}, i, rows) => BigInt(id) <= 9223372036854775807n
        && (!i || BigInt(rows[i - 1].id) < BigInt(id)));
    assert.equal(acceptable, valid);
  });
}
