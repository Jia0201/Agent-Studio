// One process per turn. The gateway owns the deadline, tenant checks and sealed state.
import { Socket } from 'node:net';
import { once } from 'node:events';
import { strict as assert } from 'node:assert';

const MiB = 1 << 20;
const input = process.stdin[Symbol.asyncIterator]();
let tail = Buffer.alloc(0);

async function read(limit) {
  const parts = [];
  let length = 0;
  for (;;) {
    if (!tail.length) {
      const chunk = await input.next();
      assert(!chunk.done);
      tail = chunk.value;
    }
    const eol = tail.indexOf(10);
    const part = eol < 0 ? tail : tail.subarray(0, eol);
    length += part.length;
    assert(length <= limit);
    parts.push(part);
    tail = eol < 0 ? Buffer.alloc(0) : tail.subarray(eol + 1);
    if (eol >= 0) return JSON.parse(new TextDecoder('utf8', { fatal: true }).decode(Buffer.concat(parts)));
  }
}

async function send(value, limit) {
  const json = JSON.stringify(value);
  assert(Buffer.byteLength(json) <= limit);
  if (!process.stdout.write(json + '\n')) await once(process.stdout, 'drain');
}

try {
  // Match package.json even when the SDK was installed without checking npm engines.
  const [major, minor] = process.versions.node.split('.').map(Number);
  assert(major === 24 && minor >= 18 && !process.versions.node.includes('-'));
  // Require a private empty home from PiNativeWorker. No SDK discovery, credentials or network.
  assert(process.permission && !['fs.read', 'fs.write', 'child', 'worker', 'addons']
    .some(scope => process.permission.has(scope)));
  assert(process.cwd() === process.env.HOME);
  for (const key of Object.keys(process.env)) {
    if (!['HOME', 'TMPDIR'].includes(key)) delete process.env[key];
  }
  process.env.PI_OFFLINE = '1';
  Socket.prototype.connect = () => { throw new Error('OFFLINE'); };
  globalThis.fetch = async () => { throw new Error('OFFLINE'); };

  // A standby process imports the SDK behind the same restrictions as a cold turn.
  // It has no session, model or tool configuration until its one and only request.
  const { run } = await import('./session.mjs');
  if (process.argv[2] === '--prewarm') await send({ op: 'ready' }, 64);
  const request = await read(6 * MiB);
  const result = await run(request, async frame => {
    await send({ ...frame, id: request.id }, MiB);
    const reply = await read(MiB);
    assert(reply?.op === 'result' && reply.id === request.id && Object.keys(reply).length === 3);
    return reply.value;
  });
  await send({ op: 'done', id: request.id, ...result }, 6 * MiB);
} catch {
  // No error text or partial state may expose transcripts to the process log.
  process.exitCode = 1;
} finally {
  process.stdin.destroy();
}
