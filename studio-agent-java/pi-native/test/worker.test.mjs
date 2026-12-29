import { strict as assert } from 'node:assert';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { copyFile, mkdir, mkdtemp, realpath, rm, symlink, unlink, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { test } from 'node:test';

const root = await realpath(join(import.meta.dirname, '..'));
const tool = { name: 'lookup', description: 'Controlled test', parametersSchema: {
  type: 'object', properties: { n: { type: 'integer' } }, required: ['n'], additionalProperties: false,
} };
function entries(checkpoint) {
  assert.equal(checkpoint.entries, undefined);
  const [header, ...rows] = checkpoint.jsonl.trimEnd().split('\n').map(line => JSON.parse(line));
  assert.equal(header.type, 'session');
  assert.equal(header.id, checkpoint.sessionId);
  assert.equal(header.cwd, '/studio');
  return rows;
}

const answer = text => ({ text, reasoning: '', finishReason: 'stop', toolCalls: [] });
const ask = name => ({ ...answer(''), finishReason: 'tool_calls',
  toolCalls: [{ id: 'tool-1', name, argumentsJson: '{"n":0}' }] });

test('deployment window scales small defaults and bounds explicit Pi compaction settings', async () => {
  const reply = () => answer('ok');
  await turn({ init: { contextWindow: 8192 }, text: 'small', reply });
  const piCompaction = { reserveTokens: 70000, keepRecentTokens: 10000 };
  await turn({ init: { contextWindow: 131072, piCompaction }, text: 'large', reply });
  for (const contextWindow of [80000, 0, 2147483648]) {
    const bad = await turn({ init: { contextWindow, piCompaction }, text: 'bad', denied: true });
    assert.deepEqual(bad.events, []);
  }
});

async function turn({ init, text, checkpoint, reply, denied = false, prewarm = false, sdk = root }) {
  const id = randomUUID().replaceAll('-', '');
  const tmp = join(root, '.build');
  await mkdir(tmp, { recursive: true });
  const cwd = await mkdtemp(join(tmp, 'turn-'));
  await writeFile(join(cwd, 'AGENTS.md'), 'not-to-be-loaded');
  const child = spawn(process.execPath, [
    '--permission', '--max-old-space-size=256', '--allow-fs-read=' + root,
    '--allow-fs-read=' + cwd, '--allow-fs-write=' + cwd, join(sdk, 'worker.mjs'),
    ...(prewarm ? ['--prewarm'] : []),
  ], { cwd, env: { HOME: cwd, TMPDIR: cwd }, timeout: 90000 });
  const closed = once(child, 'close');
  let stderr = '', result;
  child.stderr.on('data', chunk => { stderr += chunk; });
  const send = info => child.stdin.write(JSON.stringify({ ...info, id }) + '\n');
  const events = [];
  try {
    const request = { op: 'turn', runtime: 'pi', init: { systemPrompt: 'approved', maxIters: 4, tools: [], ...init }, text, checkpoint };
    let ready = false;
    if (!prewarm) send(request);
    for await (const line of createInterface({ input: child.stdout })) {
      assert(!line.includes('not-to-be-loaded') && !line.includes(cwd));
      const frame = JSON.parse(line);
      if (prewarm && !ready) {
        assert.deepEqual(frame, { op: 'ready' });
        ready = true;
        send(request);
        continue;
      }
      assert.equal(frame.id, id);
      assert(!result, 'no RPC after done');
      events.push(frame);
      if (frame.op === 'done') result = frame;
      else send({ op: 'result', value: reply(frame, events.length) });
    }
    const [code] = await closed;
    assert.equal(ready, prewarm);
    assert.equal(stderr, '');
    assert.equal(code, denied ? 1 : 0);
    assert.equal(Boolean(result), !denied);
    return { ...result, events };
  } finally {
    if (child.exitCode == null) child.kill();
    await closed;
    await rm(cwd, { recursive: true });
  }
}

test('an installation without the bundle uses the public SDK and shares checkpoints, a broken bundle fails closed', async () => {
  const tmp = join(root, '.build');
  await mkdir(tmp, { recursive: true });
  const sdk = await mkdtemp(join(tmp, 'public-sdk-'));
  try {
    for (const file of ['session.mjs', 'worker.mjs']) await copyFile(join(root, file), join(sdk, file));
    // The fixture exposes only each installed package's real public entry.
    for (const name of ['@earendil-works/pi-ai', '@earendil-works/pi-coding-agent']) {
      const pkg = join(sdk, 'node_modules', name);
      await mkdir(join(pkg, 'dist'), { recursive: true });
      await writeFile(join(pkg, 'package.json'), JSON.stringify({
        name, type: 'module', version: '1.12.0', exports: './dist/index.js',
      }));
      await writeFile(join(pkg, 'dist/index.js'), 'export * from ' + JSON.stringify(import.meta.resolve(name)) + ';');
    }
    const first = await turn({ sdk, prewarm: true, text: 'first', reply: () => answer('public SDK') });
    const next = await turn({ checkpoint: first.checkpoint, text: 'second', reply: () => answer('next') });
    assert.deepEqual(next.events[0].messages.map(m => m.content), ['approved', 'first', 'public SDK', 'second']);
    const bundle = join(sdk, 'node_modules/@earendil-works/pi-coding-agent/dist/bundle');
    await mkdir(bundle);
    await writeFile(join(bundle, 'index.js'), 'throw new Error("broken");');
    const denied = await turn({ sdk, text: 'none', denied: true });
    assert.deepEqual(denied.events, []);
    await unlink(join(bundle, 'index.js'));
    await symlink('../index.js', join(bundle, 'index.js'));
    const redirected = await turn({ sdk, text: 'none', denied: true });
    assert.deepEqual(redirected.events, []);
  } finally {
    await rm(sdk, { recursive: true });
  }
});

test('a preloaded SDK accepts one fresh turn only after readiness and exits with a restorable checkpoint', async () => {
  const reply = () => answer('first output');
  const first = await turn({ prewarm: true, text: 'first input', reply });
  assert.deepEqual(first.events.map(e => e.op), ['model', 'done']);
  const next = await turn({ prewarm: true, text: 'next input', checkpoint: first.checkpoint, reply });
  assert.deepEqual(next.events[0].messages.map(m => m.content), ['approved', 'first input', 'first output', 'next input']);
  assert.equal(next.checkpoint.sessionId, first.checkpoint.sessionId);
});

test('cross-engine transfer accepts only alternating texts and returns an ordinary Pi checkpoint', async () => {
  const checkpoint = { engine: 'pi-coding-agent-1.10.0', textTurns: ['request', 'answer'] };
  const resumed = await turn({ checkpoint, text: 'continue', reply: () => answer('done') });
  assert.deepEqual(resumed.events[0].messages.map(m => [m.role, m.content]), [
    ['system', 'approved'], ['user', 'request'], ['assistant', 'answer'], ['user', 'continue'],
  ]);
  assert(!resumed.checkpoint.textTurns && entries(resumed.checkpoint).length >= 4);
  for (const textTurns of [[], ['incomplete'], ['request', { role: 'toolResult' }]]) {
    const bad = await turn({ checkpoint: { ...checkpoint, textTurns }, text: 'deny', denied: true });
    assert.deepEqual(bad.events, []);
  }
});

test('native Pi runs the authorized tool, preserves exact text, then resumes the same branch', async () => {
  const init = { tools: [tool], piCompaction: { reserveTokens: 0, keepRecentTokens: 0 } };
  const first = await turn({ init, text: 'first', reply(frame, index) {
    if (index === 1) return ask('lookup');
    if (index === 2) {
      assert.deepEqual(frame.arguments, { n: 0 });
      return 'checked';
    }
    assert.equal(frame.messages.at(-1).toolCallId, 'tool-1');
    assert.equal(frame.messages.at(-1).content, 'checked');
    return answer('  answer\n');
  } });
  assert.equal(first.output, '  answer\n');
  assert.deepEqual(first.events.map(e => e.op), ['model', 'tool', 'model', 'done']);
  assert.equal(first.checkpoint.engine, 'pi-coding-agent-1.10.0');
  const next = await turn({ init, checkpoint: first.checkpoint, text: 'second', reply: () => answer('two') });
  assert.equal(next.checkpoint.sessionId, first.checkpoint.sessionId);
  assert.deepEqual(next.events[0].messages.map(m => m.content), ['approved', 'first', '', 'checked', '  answer\n', 'second']);
  const branch = await turn({ init, checkpoint: { ...next.checkpoint, leafId: first.checkpoint.leafId },
    text: 'fork', reply: () => answer('branch') });
  assert(!branch.events[0].messages.some(m => m.content === 'second'));
  assert(entries(branch.checkpoint).some(e => e.message?.content?.[0]?.text === 'second'));
  assert.equal(entries(branch.checkpoint).at(-2).parentId, first.checkpoint.leafId);
});

test('Pi chooses its own summary boundary and restores its compacted transcript after restart', async () => {
  const init = { piCompaction: { reserveTokens: 65000, keepRecentTokens: 80 } };
  const reply = frame => answer(frame.op === 'summarize' ? 'SDK-summary' : 'answer');
  const first = await turn({ init, text: 'abc'.repeat(400), reply });
  const second = await turn({ init, checkpoint: first.checkpoint, text: 'def'.repeat(520), reply });
  assert.deepEqual(second.events.map(e => e.op), ['model', 'summarize', 'done']);
  assert(second.events[1].messages.some(m => m.content.includes('abcabc')));
  const compact = entries(second.checkpoint).at(-1);
  assert.equal(compact.type, 'compaction');
  assert.equal(compact.summary, 'SDK-summary');
  assert.equal(compact.fromHook, false);
  assert(compact.tokensBefore > 536);
  const paused = await turn({init: {nativeCompaction: false}, checkpoint: second.checkpoint,
    text: 'def'.repeat(68000), reply });
  assert.deepEqual(paused.events.map(e => e.op), ['model', 'done']);
  assert(paused.events[0].messages.some(m => m.content.includes('SDK-summary')));
  assert.equal(entries(paused.checkpoint).filter(e => e.type === 'compaction').length, 1);
  const restored = await turn({ init, checkpoint: second.checkpoint, text: 'continue', reply });
  const messages = restored.events[0].messages;
  assert(messages.some(m => m.content.includes('SDK-summary')));
  assert(messages.some(m => m.content.includes('defdef')));
  assert(!messages.some(m => m.content.includes('abcabc')));
  assert(JSON.stringify(restored.checkpoint).includes('abcabc'));
});

test('unknown tools and dropped results cannot produce a replay or a checkpoint', async () => {
  const denied = await turn({ text: 'bad', denied: true, reply: () => ask('bash') });
  assert.deepEqual(denied.events.map(e => e.op), ['model']);
  const failed = await turn({ init: { tools: [tool] }, text: 'dropped', denied: true,
    reply: frame => frame.op === 'tool' ? null : ask('lookup') });
  assert.deepEqual(failed.events.map(e => e.op), ['model', 'tool']);
});

test('rejects host tool registration and path-based restores before model dispatch', async () => {
  for (const request of [
    { init: { tools: [{ ...tool, name: 'read' }] } },
    { checkpoint: { engine: 'pi-coding-agent-1.10.0', path: 'session.jsonl' } },
    { init: { piCompaction: { reserveTokens: 65000, keepRecentTokens: 1000 } } },
  ]) {
    const result = await turn({ ...request, text: 'invalid', denied: true });
    assert.deepEqual(result.events, []);
  }
});

test('legacy Pi entry trees upgrade to native files and damaged files cannot dispatch', async () => {
  const first = await turn({ text: 'first', reply: () => answer('first output') });
  const { jsonl, ...identity } = first.checkpoint;
  const upgraded = await turn({ text: 'next', checkpoint: { ...identity, entries: entries(first.checkpoint) },
    reply: () => answer('next output') });
  assert.equal(upgraded.checkpoint.sessionId, identity.sessionId);
  assert.equal(entries(upgraded.checkpoint).at(-1).id, upgraded.checkpoint.leafId);
  assert.deepEqual(upgraded.events[0].messages.map(m => m.content), ['approved', 'first', 'first output', 'next']);
  for (const broken of [jsonl + 'invalid\n', jsonl.replace('/studio', '/other')]) {
    const result = await turn({ text: 'deny', checkpoint: { ...identity, jsonl: broken }, denied: true });
    assert.deepEqual(result.events, []);
  }
});

test('the plan extension updates the selected Pi session branch and stays out of fresh sessions', async () => {
  const init = { nativeTools: [{ name: 'update_plan', description: 'Maintain tasks', parametersSchema: {
    type: 'object', properties: { todos: { type: 'array', items: { type: 'object' } } }, required: ['todos'],
  } }] };
  const update = status => ({ ...answer(''), finishReason: 'tool_calls', toolCalls: [{
    id: 'update-' + status, name: 'update_plan',
    argumentsJson: JSON.stringify({ todos: [{ content: 'verify order', status }] }),
  }] });
  const first = await turn({ init, text: 'begin', reply: (_, i) => i === 1 ? update('in_progress') : answer('begun') });
  const resumed = await turn({ init, text: 'finish', checkpoint: first.checkpoint,
    reply: (_, i) => i === 1 ? update('completed') : answer('finished') });
  const plans = entries(resumed.checkpoint).filter(e => e.message?.toolName === 'update_plan');
  assert.deepEqual(plans.map(e => e.message.details.studioPlan.revision), [1, 2]);
  assert.equal(plans.at(-1).message.details.studioPlan.todos[0].status, 'completed');
  const fresh = await turn({ init, text: 'another', reply: () => answer('new') });
  assert(!JSON.stringify(fresh.events).includes('verify order'));
});
