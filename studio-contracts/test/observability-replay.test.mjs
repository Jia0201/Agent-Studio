import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv from 'ajv/dist/2020.js';

const load = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const validate = new Ajv().compile(load('schemas/observability-replay.v1.schema.json'));
const { example, invalidLookups, officialEvidence, gatewayEvidence, invalidSourceEnginePairs, invalidEvidenceOverrides } =
  load('fixtures/observability-replay.json');

test('official root evidence is optional, closed and does not assert zero usage', () => {
  assert.ok(validate({ ...example, evidence: officialEvidence }));
  const { attempt_id, ...withoutAttempt } = officialEvidence;
  assert.ok(validate({ ...example, evidence: withoutAttempt }));
  for (const override of [...invalidEvidenceOverrides, { unexpected: 'invalid' }]) {
    assert.equal(validate({ ...example, evidence: { ...officialEvidence, ...override } }), false);
  }
  const { usage_captured, ...incomplete } = officialEvidence;
  assert.equal(validate({ ...example, evidence: incomplete }), false);
});

test('gateway and official evidence must use the exact source and engine pair', () => {
  for (const engine of ['agentscope-service-java-2.0.5', 'pi-agent-java-0.1.0',
    'pi-coding-agent-1.10.0', 'google-adk-java-1.16.0']) {
    assert.ok(validate({ ...example, evidence: { ...gatewayEvidence, engine } }));
  }
  assert.ok(!validate({ ...example, evidence: { ...officialEvidence, engine: 'agentscope-service-java-2.0.4' } }));
  for (const override of [...invalidSourceEnginePairs, ...invalidEvidenceOverrides]) {
    assert.equal(validate({ ...example, evidence: { ...gatewayEvidence, ...override } }), false);
  }
});

test('evaluation can replay by exactly one run or trace identifier', () => {
  assert.ok(validate(example), JSON.stringify(validate.errors));
  assert.ok(validate({ ...example, lookup: { trace_id: 'trace-a' } }));
  for (const lookup of invalidLookups) assert.equal(validate({ ...example, lookup }), false);
});

test('replay output omits raw payloads, credentials and unexpected fields', () => {
  assert.equal(validate({ ...example, token: 'invalid' }), false);
  assert.equal(validate({ ...example, spans: [] }), false);
  assert.equal(validate({ ...example, trace: { ...example.trace, output_preview: 'example' } }), false);
  assert.equal(validate({ ...example, spans: [{ ...example.spans[0], attributes: {} }] }), false);
  assert.equal(validate({ ...example, workspace_id: '' }), false);
});
