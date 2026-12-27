import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL(path, import.meta.url), 'utf8'));
const validate = new Ajv2020().compile(read('../schemas/mcp-gateway-policy.v1.schema.json'));
const { valid, invalid } = read('../fixtures/mcp-gateway-policy.json');

test('MCP gateway policy accepts a redacted snapshot or an empty allowlist', () => {
  assert.ok(validate(valid));
  assert.ok(validate({ ...valid, endpoints: [] }));
});

for (const [path, value] of invalid) {
  test('MCP gateway policy rejects ' + path + ' = ' + JSON.stringify(value), () => {
    const input = structuredClone(valid);
    const fields = path.split('.');
    const field = fields.pop();
    fields.reduce((entry, key) => entry[key], input)[field] = value;
    assert.equal(validate(input), false);
  });
}

test('only the global MCP rate may be changed with an explicit revision', () => {
  const { updates, invalidUpdates } = read('../fixtures/mcp-gateway-policy.json');
  const { $defs } = read('../schemas/mcp-gateway-policy.v1.schema.json');
  const check = new Ajv2020().compile($defs.rateLimitUpdate);
  for (const update of updates) {
    assert.ok(check(update));
    const enabled = update.requestsPerSecond > 0;
    assert.ok(validate({ ...valid, rateLimit: { enabled, ...update } }));
    assert.ok(!validate({ ...valid, rateLimit: { enabled: !enabled, ...update } }));
  }
  for (const update of invalidUpdates) assert.ok(!check(update));
});
