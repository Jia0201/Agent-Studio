import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import assert from 'node:assert/strict';
import Ajv2020 from 'ajv/dist/2020.js';
import {createHash} from 'node:crypto';

const read = path => JSON.parse(readFileSync(new URL('../'+path, import.meta.url)));
const validate = new Ajv2020().compile(read('schemas/agent-python-execution.v1.schema.json'));
const fixture = read('fixtures/agent-python-execution.json');
test('approval preview has a closed shape and exact source digest', () => {
  const {$defs} = read('schemas/agent-python-execution.v1.schema.json');
  const valid = new Ajv2020().compile({$defs, $ref:'#/$defs/preview'});
  assert.equal(valid(fixture.preview), true);
  assert.equal(createHash('sha256').update(fixture.preview.code).digest('hex'), fixture.preview.inputSha256);
  for (const delta of fixture.invalidPreviews) assert.equal(valid({...fixture.preview,...delta}), false);
});
test('agent Python accepts a scoped script request in both modes', () => {
  assert.equal(validate(fixture.valid), true);
  assert.ok(validate({...fixture.valid,...fixture.nextStep}));
  assert.ok(validate({...fixture.valid,...fixture.nextStep,step:6}));
  const sessions = read('fixtures/execution-isolation-v1.json');
  for (const {sessionId} of sessions.valid)
    assert.equal(validate({...fixture.valid, officialRuntimeSessionId:sessionId}), true);
  assert.equal(validate({...fixture.valid, officialRuntimeSessionId:'exec_123'}), false);
});
test('agent Python rejects caller authority, invalid text and unsafe references', () => {
  for (const override of fixture.invalidOverrides)
    assert.equal(validate({...fixture.valid, ...override}), false);
  for (const field of Object.keys(fixture.valid)) {
    const request = {...fixture.valid};
    delete request[field];
    assert.equal(validate(request), false);
  }
});

test('only approved language names, no caller-selected workspace or command', () => {
  for (const language of ['python','node','java','shell'])
    assert.ok(validate({...fixture.valid,language}));
  for (const override of [{language:'bash'}, {workspaceKey:'a'.repeat(64)}, {command:'python'}])
    assert.equal(validate({...fixture.valid,...override}),false);
});
