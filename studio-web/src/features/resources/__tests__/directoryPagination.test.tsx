// @vitest-environment jsdom
import { QueryClient } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, expect, it, vi } from 'vitest';
import { mcpKey, mcpQuery, skillsKey, skillsQuery } from '../api/directoryQueries';
import { restoreWorkbench, warmAfterLogin } from '../lib/resourceEntry';
import { useResourceLocation } from '../lib/useResourceLocation';

afterEach(() => vi.unstubAllGlobals());

it('恢复登录时跳过缺创建时间的旧 Skills 快照，不影响其他目录', async () => {
  const client = new QueryClient();
  const mcp = { items: [], total: 0, page: 1, pageSize: 12 };
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({
    actor: { userId: 'actor', workspaceId: 'space' }, mcp,
    skills: { ...mcp, items: [{ id: 'legacy', updatedAt: '2026-12-01T01:30:00Z' }], total: 1 },
  })));
  try {
    const actor = await restoreWorkbench(client, new AbortController().signal);
    expect(client.getQueryData(skillsKey(actor))).toBeUndefined();
    expect(client.getQueryData(mcpKey(actor))).toEqual(mcp);
  } finally {
    client.clear();
  }
});

it('没有创建时间的旧 MCP 快照不写入首屏缓存', async () => {
  const client = new QueryClient();
  const skills = { items: [], total: 0, page: 1, pageSize: 12 };
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({
    actor: { userId: 'actor', workspaceId: 'space' }, skills,
    mcp: { ...skills, items: [{ id: 'old', updatedAt: '2026-12-01T01:30:00Z' }], total: 1 },
  })));
  try {
    const actor = await restoreWorkbench(client, new AbortController().signal);
    expect(client.getQueryData(mcpKey(actor))).toBeUndefined();
    expect(client.getQueryData(skillsKey(actor))).toEqual(skills);
  } finally {
    client.clear();
  }
});

it.each([10, 12, 24, 48])('首屏缓存只复用边界一致的目录快照，收到每页 %i 条', async pageSize => {
  const client = new QueryClient();
  const snapshot = { items: [], total: 0, page: 1, pageSize };
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({
    actor: { userId: 'actor', workspaceId: 'space' }, skills: snapshot, mcp: snapshot,
  })));
  try {
    const actor = await restoreWorkbench(client, new AbortController().signal);
    client.setQueryData(['actor'], actor);
    expect(skillsQuery(client).queryKey).toEqual(skillsKey(actor, '', 1, 12));
    expect(mcpQuery(client).queryKey).toEqual(mcpKey(actor, '', 'all', 'all', 1, 12));
    for (const key of [skillsKey(actor), mcpKey(actor)]) {
      expect(client.getQueryData(key)).toEqual(pageSize === 12 ? snapshot : undefined);
    }
  } finally {
    client.clear();
  }
});

it('登录预取遇到旧的十项快照时，按十二项重新读取 Skills 和 MCP', async () => {
  const client = new QueryClient();
  const actor = {
    userId: 'actor', workspaceId: 'space', workspaceName: '测试空间',
    role: 'member', environment: 'test', mockEnabled: false,
  } as const;
  client.setQueryData(['actor'], actor);
  const snapshot = { items: [], total: 0, page: 1, pageSize: 10 };
  const requests: URL[] = [];
  vi.stubGlobal('fetch', async (input: string) => {
    const url = new URL(input, location.href);
    if (url.pathname === '/api/studio/resource-entry') {
      return Response.json({ actor, skills: snapshot, mcp: snapshot, homes: { items: [] } });
    }
    requests.push(url);
    return Response.json({ ...snapshot, pageSize: Number(url.searchParams.get('pageSize')) });
  });
  try {
    warmAfterLogin(client, actor);
    await vi.waitFor(() => {
      for (const key of [skillsKey(actor), mcpKey(actor)]) {
        expect(client.getQueryData(key)).toMatchObject({ page: 1, pageSize: 12 });
      }
    });
    expect(requests.map(url => url.pathname).sort()).toEqual(['/api/skill-workspaces', '/api/studio/mcp-workspaces']);
    for (const url of requests) expect(url.searchParams.get('page')).toBe('1');
  } finally {
    client.clear();
  }
});

it.each([12, 24, 48, 10, 20, 50, 100])('兼容带筛选条件的目录链接，pageSize=%i', async size => {
  const initial = window.location.href;
  const host = document.createElement('div');
  const root = createRoot(host);
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  window.history.replaceState(null, '', '/skills?search=sample&resource=demo&page=3&pageSize=' + size);
  function Directory() {
    const route = useResourceLocation();
    return <button onClick={() => route.change({page: '2'})}>
      {route.page}/{route.pageSize}/{route.search}
    </button>;
  }
  try {
    await act(async () => root.render(<Directory/>));
    const legacy = [10, 20, 50, 100].includes(size);
    expect(host.textContent).toBe(legacy ? '1/12/sample' : `3/${size}/sample`);
    await act(async () => host.querySelector('button')!.click());
    expect(host.textContent).toBe(legacy ? '2/12/sample' : `2/${size}/sample`);
    const query = new URLSearchParams(location.search);
    expect(query.get('resource')).toBe('demo');
    expect(query.get('pageSize')).toBe(legacy ? null : String(size));
  } finally {
    await act(async () => root.unmount());
    window.history.replaceState(null, '', initial);
  }
});
