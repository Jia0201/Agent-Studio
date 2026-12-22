// @vitest-environment jsdom
import { QueryClient, QueryClientProvider, skipToken, useQuery } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { homeListKey } from '@/features/experience/api/mobileHomeQueries';
import { HomeOverview } from '../HomeOverview';
import type { StudioActivity } from '../contracts';

it('首页四个插画入口保留各自的统计和跳转目标', async () => {
  const client = new QueryClient();
  const onNavigate = vi.fn();
  const host = document.createElement('div');
  const root = createRoot(host);
  client.setQueryData(homeListKey(), { items: [{ publishedVersionId: 'v1' }, { publishedVersionId: null }] });
  client.setQueryData(['studio-overview', 'totals'], {
    cards: { total: 5, published: 4 },
    applications: { total: 8, published: 6, draft: 2 },
  });
  client.setQueryData(['studio-overview', 'activity'], { recentRuns: [{ status: 'failed' }] });
  function Dashboard() {
    const overview = useQuery<StudioActivity>({ queryKey: ['studio-overview', 'activity'], queryFn: skipToken });
    return <HomeOverview active={false} overview={overview} onNavigate={onNavigate} onHref={vi.fn()}/>;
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
  } finally {
    await act(async () => root.unmount());
    client.clear();
    vi.unstubAllGlobals();
  }
});
