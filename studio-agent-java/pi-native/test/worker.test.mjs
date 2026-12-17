import { strict as assert } from 'node:assert';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { mkdir, mkdtemp, realpath, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { test } from 'node:test';

const root = await realpath(join(import.meta.dirname, '..'));
const tool = { name: 'lookup', description: 'Controlled test', parametersSchema: {
  type: 'object', properties: { n: { type: 'integer' } }, required: ['n'], additionalProperties: false,
} };
const answer = text => ({ text, reasoning: '', finishReason: 'stop', toolCalls: [] });
const ask = name => ({ ...answer(''), finishReason: 'tool_calls',
  toolCalls: [{ id: 'tool-1', name, argumentsJson: '{"n":0}' }] });

async function turn({ init, text, checkpoint, reply, denied = false }) {
  const id = randomUUID().replaceAll('-', '');
  const tmp = join(root, '.build');
  await mkdir(tmp, { recursive: true });
  const cwd = await mkdtemp(join(tmp, 'turn-'));
  await writeFile(join(cwd, 'AGENTS.md'), 'not-to-be-loaded');
  const child = spawn(process.execPath, [
    '--permission', '--max-old-space-size=256', '--allow-fs-read=' + root,
    '--allow-fs-read=' + cwd, '--allow-fs-write=' + cwd, join(root, 'worker.mjs'),
  ], { cwd, env: { HOME: cwd, TMPDIR: cwd }, timeout: 90000 });
  const closed = once(child, 'close');
  let stderr = '', result;
  child.stderr.on('data', chunk => { stderr += chunk; });
  const send = info => child.stdin.write(JSON.stringify({ ...info, id }) + '\n');
  const events = [];
  try {
    send({ op: 'turn', runtime: 'pi', init: { systemPrompt: 'approved', maxIters: 4, tools: [], ...init }, text, checkpoint });
    for await (const line of createInterface({ input: child.stdout })) {
      assert(!line.includes('not-to-be-loaded') && !line.includes(cwd));
      const frame = JSON.parse(line);
      assert.equal(frame.id, id);
      assert(!result, 'no RPC after done');
      events.push(frame);
      if (frame.op === 'done') result = frame;
      else send({ op: 'result', value: reply(frame, events.length) });
    }
    const [code] = await closed;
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
  assert(branch.checkpoint.entries.some(e => e.message?.content?.[0]?.text === 'second'));
  assert.equal(branch.checkpoint.entries.at(-2).parentId, first.checkpoint.leafId);
});

test('Pi chooses its own summary boundary and restores its compacted transcript after restart', async () => {
  const init = { piCompaction: { reserveTokens: 65000, keepRecentTokens: 80 } };
  const reply = frame => answer(frame.op === 'summarize' ? 'SDK-summary' : 'answer');
  const first = await turn({ init, text: 'abc'.repeat(400), reply });
  const second = await turn({ init, checkpoint: first.checkpoint, text: 'def'.repeat(520), reply });
  assert.deepEqual(second.events.map(e => e.op), ['model', 'summarize', 'done']);
  assert(second.events[1].messages.some(m => m.content.includes('abcabc')));
  const compact = second.checkpoint.entries.at(-1);
  assert.equal(compact.type, 'compaction');
  assert.equal(compact.summary, 'SDK-summary');
  assert.equal(compact.fromHook, false);
  assert(compact.tokensBefore > 536);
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
