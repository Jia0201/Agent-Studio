// @vitest-environment jsdom
import { QueryClient, QueryClientProvider, skipToken, useQuery } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { homeListKey } from '@/features/experience/api/mobileHomeQueries';
import { mcpKey, skillsKey } from '@/features/resources/api/directoryQueries';
import { HomeOverview } from '../HomeOverview';
import type { StudioActivity } from '../contracts';

it('保留四个统计入口，Skills 和 MCP 各自展示前三条目录记录并跳转到正确的资源', async () => {
  const client = new QueryClient();
  const onNavigate = vi.fn();
  const onHref = vi.fn();
  const host = document.createElement('div');
  const root = createRoot(host);
  client.setQueryData(homeListKey(), { items: [{ publishedVersionId: 'v1' }, { publishedVersionId: null }] });
  client.setQueryData(['studio-overview', 'totals'], {
    cards: { total: 5, published: 4 },
    applications: { total: 8, published: 6, draft: 2 },
  });
  client.setQueryData(['studio-overview', 'activity'], { recentRuns: [{ status: 'failed' }] });
  client.setQueryData(skillsKey(), {items: [1,2,3,4].map(n => ({
    id: 'skill '+n, name: '知识检索'+n, status: 'published', publishedRevision: '2',
  }))});
  client.setQueryData(mcpKey(), {items: [
    {id: 'mcp&1', name: '物流查询', sourceType: 'http', toolsEnabled: 0, status: 'draft'},
  ]});
  function Dashboard() {
    const overview = useQuery<StudioActivity>({ queryKey: ['studio-overview', 'activity'], queryFn: skipToken });
    return <HomeOverview active={false} overview={overview} onNavigate={onNavigate} onHref={onHref}/>;
  }
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  try {
    await act(async () => root.render(<QueryClientProvider client={client}><Dashboard/></QueryClientProvider>));
    const entries = Array.from(host.querySelectorAll('[aria-label="管理入口"] article'));
    expect(entries.map(entry => entry.querySelector('strong')?.textContent))
      .toEqual(['AI 对话首页', '卡片配置', 'Agent 操场', '运行观测']);
    expect(entries.map(entry => entry.querySelector('b')?.textContent)).toEqual(['2', '5', '8', '1']);
    for (const entry of entries) entry.querySelector('button')!.click();
    expect(onNavigate.mock.calls).toEqual([['P18'], ['P25'], ['P04'], ['P20']]);
    const rows = host.querySelectorAll<HTMLButtonElement>('.studio-resource-row');
    expect(Array.from(rows, row => row.querySelector('strong')?.textContent))
      .toEqual(['知识检索1','知识检索2','知识检索3','物流查询']);
    expect(rows[3].textContent).toContain('已启用 0 个工具');
    rows[0].click();
    rows[3].click();
    expect(onHref.mock.calls).toEqual([['/skills?resource=skill+1'], ['/mcp?resource=mcp%261']]);
    host.querySelectorAll<HTMLButtonElement>('.studio-home-directories header button').forEach(button => button.click());
    expect(onNavigate.mock.calls.slice(4)).toEqual([['P13'],['P15']]);
  } finally {
    await act(async () => root.unmount());
    client.clear();
    vi.unstubAllGlobals();
  }
});
