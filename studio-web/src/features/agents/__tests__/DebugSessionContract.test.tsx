// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { afterEach, expect, it, vi } from 'vitest';
import { listDebugSessions } from '../lib/debugSessions';

const { valid, invalid } = JSON.parse(
  readFileSync('../studio-contracts/fixtures/agent-debug-sessions-v1.json', 'utf8'),
).session;

function list(item: unknown) {
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ items: [item], page: 1, pageSize: 12, total: 1 })));
  return listDebugSessions(undefined, 1, new AbortController().signal);
}

afterEach(() => { vi.unstubAllGlobals(); });

it('keeps a builder receipt read-only when replaying a Debug list', async () => {
  for (const item of valid) expect((await list(item)).items).toEqual([item]);
  expect((await list({ ...valid[0], deleteBlockedReason: undefined })).items[0].canDelete).toBe(false);
  for (const item of invalid) await expect(list(item)).rejects.toThrow('会话记录无效');
});
