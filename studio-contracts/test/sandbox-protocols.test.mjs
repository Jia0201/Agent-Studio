import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url), 'utf8'));
const ajv = new Ajv2020({strict: true});

function contract(name, fixture, field) {
  ajv.addSchema(read('schemas/' + name + '.v1.schema.json'), name);
  function check(value, valid = true, part = '') {
    const key = part ? name + '#/$defs/' + part : name;
    const validate = ajv.getSchema(key);
    assert.equal(validate(value), valid, key + ' ' + JSON.stringify(validate.errors ?? value));
  }
  const samples = read('fixtures/' + fixture + '.json');
  test(name + ' shared valid and invalid fixtures', () => {
    assert.ok(samples.some(s => s.valid) && samples.some(s => !s.valid));
    for (const sample of samples) check(sample[field], sample.valid);
  });
  return {samples, check};
}

const frames = contract('session-sandbox', 'session-sandbox', 'frame');
const gateway = contract('isolated-gateway', 'isolated-gateway-v1', 'owner');
const skills = contract('skill-sandbox-execute', 'skill-sandbox-execute-v1', 'request');
const [turn, model, answer, tool, result, done, failed] = frames.samples.map(s => s.frame);
const {created, accepted} = gateway.samples[0];
const {request, bindings, approved, succeeded, response} = skills.samples[0];

test('session frames are directional and cannot carry node options', () => {
  for (const frame of [turn, model, answer, tool, result, done, failed]) {
    const input = ['turn', 'result'].includes(frame.op);
    frames.check(frame, input, 'input');
    frames.check(frame, !input, 'output');
    frames.check({...frame, slot: 'a'.repeat(64)}, false);
    frames.check({...frame, id: 'F'.repeat(32)}, false);
  }
  frames.check({op: 'failed', id: turn.id, reason: 'private'}, false);
  frames.check({...done, output: {}}, false);
  frames.check({...turn, runtime: 'host'}, false);
  frames.check({...turn, text: ' \n '}, false);
  frames.check({...turn, init: null}, false);
  frames.check({...turn, endpoint: 'forbidden'}, false);
});

test('session initialization accepts all three runtimes and a bounded tool catalog', () => {
  const entry = {name: 'lookup', description: 'Read', parametersSchema: {type: 'object'}};
  for (const runtime of ['agentscope', 'pi', 'google-adk']) {
    frames.check({...turn, runtime, init: {...turn.init, tools: [entry]}});
    frames.check({op: 'turn', runtime, text: 'next', id: 'b'.repeat(32)});
  }
  for (const maxIters of [0, 1, 32, 33, '1']) {
    frames.check({...turn, init: {...turn.init, maxIters}}, [1, 32].includes(maxIters));
  }
  for (const tools of [[entry, entry], [{...entry, name: 'bad name'}],
    [{...entry, headers: {}}], [{...entry, parametersSchema: []}]]) {
    frames.check({...turn, init: {...turn.init, tools}}, false);
  }
});

test('model and tool RPCs reject ambiguous results and extra transport fields', () => {
  const call = {name: tool.name, id: 'call1', argumentsJson: '{"key":"value"}'};
  const assistant = {...model.messages[0], role: 'assistant', content: null, toolCalls: [call]};
  frames.check({...model, messages: [...model.messages, assistant]});
  for (const messages of [[], [{...assistant, role: 'other'}], [{...assistant, endpoint: 'forbidden'}]]) {
    frames.check({...model, messages}, false);
  }
  const completion = {...answer.value, text: '', toolCalls: [call], finishReason: 'tool_calls'};
  frames.check({...answer, value: completion});
  for (const value of [null, [], {...completion, reasoning: 'private'}, {...completion, headers: {}},
    {...completion, toolCalls: [{...call, argumentsJson: '[]'}]},
    {...completion, toolCalls: [{...call, endpoint: 'forbidden'}]},
    {...completion, toolCalls: Array.from({length: 33}, (_, i) => ({...call, id: String(i)}))}]) {
    frames.check({...answer, value}, false);
  }
  frames.check({...tool, arguments: 'text'}, false);
  frames.check({...tool, name: 'a'.repeat(65)}, false);
});

test('node slot, readiness and acknowledged cleanup are distinct from step frames', () => {
  frames.check('a'.repeat(64), true, 'slot');
  frames.check(accepted.sessionId, false, 'slot');
  for (const runtime of ['runsc', 'runc', 'native']) {
    frames.check({status: 'ready', runtime}, runtime !== 'native', 'ready');
  }
  for (const protocol of [frames, gateway]) {
    protocol.check({status: 'closed'}, true, 'closed');
    protocol.check({status: 'closing'}, false, 'closed');
    protocol.check({status: 'closed', extra: true}, false, 'closed');
  }
});

test('gateway owner has three independently bounded ASCII components', () => {
  const parts = ['A'.repeat(64), 'z'.repeat(64), '_'.repeat(64)];
  gateway.check(parts.join('/'));
  for (const i of [0, 1, 2]) {
    for (const part of ['', 'a'.repeat(65), 'a.b', 'a b', 'a%2Fb']) {
      gateway.check(parts.with(i, part).join('/'), false);
    }
  }
});

test('gateway chat creation identifies the isolated runner and uses one session ID', () => {
  const {chat} = created;
  gateway.check(created, true, 'created');
  assert.equal(chat.sessionId, chat.runtimeSessionId);
  for (const [runtime, engine] of [['pi', 'pi-agent-java-0.1.0'], ['google-adk', 'google-adk-java-1.16.0']]) {
    gateway.check({chat: {...chat, runtime, runner: runtime, engine}}, true, 'created');
  }
  for (const change of [{runner: 'agentscope'}, {runtime: 'pi'}, {isolation: 'process'},
    {runtimeSessionId: 'sbx_1'}, {sessionId: 'sbx_' + 'F'.repeat(32)}, {namespace: ''}]) {
    gateway.check({chat: {...chat, ...change}}, false, 'created');
  }
});

test('execution and session receipts cannot cross modes', () => {
  const samples = read('fixtures/execution-isolation-v1.json');
  for (const valid of [true, false]) {
    for (const {sessionIsolation, sessionId, isolation} of samples[valid ? 'valid' : 'invalid']) {
      const fields = {sessionId, runtimeSessionId: sessionId, isolation};
      const expected = sessionIsolation === 'execution' ? 'execution' : 'session';
      assert.equal(expected === isolation && /^(exec|sbx)_[0-9a-f]{32}$/.test(sessionId)
        && sessionId.startsWith(expected === 'session' ? 'sbx_' : 'exec_'), valid);
      if (!valid) fields.isolation = expected;
      gateway.check({chat: {...created.chat, ...fields}}, valid, 'created');
      gateway.check({...accepted, ...fields}, valid, 'accepted');
      if (valid) skills.check({...request, officialRuntimeSessionId: sessionId});
    }
  }
  gateway.check({...accepted, runtimeSessionId: samples.valid[0].sessionId}, false, 'accepted');
});

test('gateway turn and interrupt receipts identify the original run', () => {
  gateway.check(accepted, true, 'accepted');
  assert.equal(accepted.chatId, created.chat.id);
  assert.equal(accepted.sessionId, created.chat.sessionId);
  gateway.check({...accepted, accepted: false}, false, 'accepted');
  const {runtimeSessionId, ...missingRuntimeSession} = accepted;
  assert.equal(runtimeSessionId, created.chat.runtimeSessionId);
  gateway.check(missingRuntimeSession, false, 'accepted');
  gateway.check({...accepted, runId: 'run'}, false, 'accepted');
  const {runtime, engine, isolation, runId} = accepted;
  for (const active of [true, false]) {
    gateway.check({runtime, engine, isolation, runId, active, accepted: active}, true, 'interrupt');
    gateway.check({runtime, engine, isolation, runId, active, accepted: !active}, false, 'interrupt');
  }
});

test('gateway skill execution carries identity and input only', () => {
  for (const field of Object.keys(request)) {
    const partial = {...request};
    delete partial[field];
    skills.check(partial, false);
  }
  for (const change of [{officialRuntimeSessionId: 'sbx_1'}, {userId: 'u/other'}, {input: []},
    {memberKey: ' main'}, {runId: ' '}, {operationId: request.operationId.toUpperCase()},
    {resourceVersionId: 'x'.repeat(129)}, {files: []}, {network: {}}, {entrypoint: 'report.py'}]) {
    skills.check({...request, ...change}, false);
  }
  skills.check(approved, false);
  skills.check(request, false, 'approved');
  skills.check(response, true, 'response');
  skills.check({...response, stderr: 'private'}, false, 'response');
});

test('frozen script catalog contains metadata only and matches the approved package', () => {
  skills.check(bindings, true, 'bindings');
  for (const change of [{files: []}, {description: ' '}, {name: 'load_skill_through_path'},
    {name: 'a.b'}, {packageHash: 'invalid'}]) {
    skills.check([{...bindings[0], ...change}], false, 'bindings');
  }
  for (const key of ['memberKey', 'resourceVersionId', 'packageHash']) {
    assert.equal(bindings[0][key], approved[key]);
  }
  const digest = data => createHash('sha256').update(data).digest('hex');
  const inventory = approved.files.map(({path, contentBase64, sha256}) => {
    assert.equal(digest(Buffer.from(contentBase64, 'base64')), sha256);
    return {path, sha256};
  });
  assert.equal(digest(JSON.stringify(inventory)), approved.packageHash);
  assert.ok(inventory.some(file => file.path === approved.entrypoint));
});

test('only a frozen selectPath grant opts in to a relative path and nested input', () => {
  const {selectedInput} = skills.samples[0];
  skills.check([{...bindings[0], selectPath: true}], true, 'bindings');
  for (const selectPath of [false, 'true', 1, null]) {
    skills.check([{...bindings[0], selectPath}], false, 'bindings');
  }
  skills.check({...request, selectPath: true}, false);
  skills.check({...request, input: selectedInput});
  skills.check(selectedInput, true, 'selectedInput');
  for (const path of ['../a.py', '/a.py', 'a//b.py', 'x\\b.py', 'x/.hidden.py', ' x.py', 'a\tb.py', 'a'.repeat(241)]) {
    skills.check({...selectedInput, path}, false, 'selectedInput');
  }
  for (const args of [{path: selectedInput.path}, {input: {}}, {...selectedInput, input: []},
    {...selectedInput, selectPath: true}, {...selectedInput, resourceVersionId: 'other'}]) {
    skills.check(args, false, 'selectedInput');
  }
});

test('approved node payload requires frozen files, deny network and the correct image format', () => {
  skills.check(approved, true, 'approved');
  for (const key of ['operationId', 'runId', 'tenantId', 'workspaceId', 'memberKey', 'resourceVersionId', 'input']) {
    assert.deepEqual(approved[key], request[key]);
  }
  assert.equal(approved.ownerUserId, request.userId);
  const local = {...approved, image: approved.image.split('@')[1]};
  skills.check(local, true, 'approvedLocal');
  skills.check(approved, false, 'approvedLocal');
  skills.check(local, false, 'approved');
  for (const change of [{image: 'studio/fixture:latest'}, {timeoutSeconds: 301}, {maxOutputBytes: 1023},
    {network: {...approved.network, mode: 'approved_https'}},
    {network: {...approved.network, allowedHosts: ['example.com']}},
    {files: []}, {entrypoint: 'main.sh'}, {leaseEpoch: 0}, {command: 'forbidden'}]) {
    skills.check({...approved, ...change}, false, 'approved');
  }
  for (const path of ['../main.py', 'scripts/.hidden.py', '/main.py', 'a//b.py', 'a\\b.py']) {
    skills.check({...approved, files: [{...approved.files[0], path}]}, false, 'approved');
  }
});

test('a non-start receipt must name the execution and nothing else', () => {
  const receipt = {executionId: approved.executionId, error: 'SANDBOX_AT_CAPACITY'};
  skills.check(receipt, true, 'atCapacity');
  for (const change of [{executionId: null}, {error: 'UNKNOWN'}, {stdout: 'partial'}, {executionId: 'invalid'}]) {
    skills.check({...receipt, ...change}, false, 'atCapacity');
  }
});

test('only successful stdout crosses the script node boundary', () => {
  skills.check(succeeded, true, 'succeeded');
  assert.equal(succeeded.stdout, response.output);
  for (const change of [{exitCode: 1}, {status: 'failed'}, {stderr: 'private'}, {stdout: null}]) {
    skills.check({...succeeded, ...change}, false, 'succeeded');
  }
});

test('session files stay off the worker wire and the skill response carries metadata only', () => {
  const cases = read('fixtures/sandbox-file-parts.json');
  for (const {file, valid} of cases) skills.check(file, valid, 'artifact');
  const file = {...cases[0].file, id: approved.operationId};
  const {contentBase64, ...info} = file;
  gateway.check({runId:accepted.runId, attachments:[info]}, true, 'fileContext');
  gateway.check({runId:accepted.runId, attachments:[file]}, false, 'fileContext');
  gateway.check({runId:accepted.runId, attachments:[], workspaceId:'override'}, false, 'fileContext');
  skills.check({...request, fileAccess:true});
  skills.check({...request, fileAccess:false}, false);
  skills.check({...approved, attachments:[file], collectArtifacts:true}, true, 'approved');
  skills.check({...approved, attachments:[file]}, false, 'approved');
  skills.check({...approved, collectArtifacts:true}, false, 'approved');
  skills.check({...succeeded, artifacts:[cases[0].file]}, true, 'succeeded');
  skills.check({...response, artifacts:[info]}, true, 'response');
  skills.check({...response, artifacts:[file]}, false, 'response');
  gateway.check({...accepted, runtimeSessionId:accepted.sessionId, inputEventId:'evt_1', inputEventSeq:'1'}, true, 'accepted');
  frames.check({...turn, attachments:[file]}, false, 'input');
});
