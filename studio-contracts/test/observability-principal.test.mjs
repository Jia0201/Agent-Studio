import test from 'node:test';
import assert from 'node:assert/strict';
import {createHmac} from 'node:crypto';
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
