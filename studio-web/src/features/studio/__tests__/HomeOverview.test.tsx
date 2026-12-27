// @vitest-environment jsdom
import { QueryClient, QueryClientProvider, skipToken, useQuery } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { homeListKey } from '@/features/experience/api/mobileHomeQueries';
import { mcpKey, skillsKey } from '@/features/resources/api/directoryQueries';
import { HomeOverview } from '../HomeOverview';
import { workbenchScope } from '@/shared/api/workbenchServices';
import type { StudioActivity } from '../contracts';
import * as home from './builderHarness';

it('首页请求全部失败只显示一个错误，每个数据源只重试一次且不提交会话', async () => {
  home.serve(() => { throw new Error('重试不得发起写入'); });
  const respond = fetch;
  let offline = true;
  const requests = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => offline
    ? Response.json({}, {status:503}) : respond(input, init));
  vi.stubGlobal('fetch', requests);
  await home.renderHome();
  expect(home.host.querySelectorAll('[role=alert]')).toHaveLength(1);
  expect(home.host.querySelector('.studio-home-dashboard > .studio-query-error [role=alert]')?.textContent)
    .toBe('服务暂时不可用，请稍后再试～');
  expect(home.host.querySelector('.studio-home-links, .studio-home-directories')).toBeNull();
  expect(home.host.querySelector<HTMLElement>('.studio-home-hero')?.hidden).toBe(true);
  requests.mockClear();
  offline = false;
  const retry = home.button('重新加载');
  await home.flush(() => { retry.click(); retry.click(); });
  await home.flush();
  const urls = requests.mock.calls.map(([url]) => String(url));
  expect(urls).toHaveLength(6);
  expect(new Set(urls).size).toBe(6);
  expect(home.host.querySelector('.studio-query-error')).toBeNull();
  expect(home.host.querySelector('.studio-home-links')).not.toBeNull();
  expect(home.host.querySelector<HTMLElement>('.studio-home-hero')?.hidden).toBe(false);
  expect(home.writes).toHaveLength(0);
});

it('单个目录出错可继续使用创建助手，后续全部请求失败仍保留草稿和附件', async () => {
  home.index.sandboxMode = 'required';
  home.serve(() => { throw new Error('不应自动发送'); });
  const respond = fetch;
  let offline = false;
  vi.stubGlobal('fetch', (url: string, init?: RequestInit) => offline || url.includes('/mcp-workspaces')
    ? Response.json({}, {status:503}) : respond(url, init));
  await home.renderHome();
  expect(home.host.querySelector('[aria-label="MCP"] .studio-query-error')).not.toBeNull();
  expect(home.button('创建一个客服 Agent').disabled).toBe(false);
  await home.fill('描述 Agent 创建需求', '未发送的草稿');
  const input = home.field('描述 Agent 创建需求');
  const picker = home.field('选择本轮附件');
  const file = Object.assign(new File(['abc'], '需求.txt'), {arrayBuffer:async () => new Uint8Array([97,98,99]).buffer});
  await home.flush(() => {
    Object.defineProperty(picker, 'files', {value:[file]});
    picker.dispatchEvent(new Event('change', {bubbles:true}));
  });
  offline = true;
  await home.flush(() => { void home.client.refetchQueries({type:'active'}); });
  await home.flush();
  expect(home.host.querySelectorAll('[role=alert]')).toHaveLength(1);
  expect(home.host.querySelector<HTMLElement>('.studio-home-hero')?.hidden).toBe(false);
  expect(home.field('描述 Agent 创建需求')).toBe(input);
  expect(input.value).toBe('未发送的草稿');
  expect(home.button('移除附件 需求.txt').disabled).toBe(false);
  expect(home.writes).toHaveLength(0);
});

it('保留四个统计入口，Skills 和 MCP 各自展示前三条目录记录并跳转到正确的资源', async () => {
  const client = new QueryClient();
  const onNavigate = vi.fn();
  const onHref = vi.fn();
  const host = document.createElement('div');
  const root = createRoot(host);
  client.setQueryData(homeListKey(), { items: [{ publishedVersionId: 'v1' }, { publishedVersionId: null }] });
  client.setQueryData(['studio-overview', 'totals', ...workbenchScope(client)], {
    cards: { total: 5, published: 4 },
    applications: { total: 8, published: 6, draft: 2 },
  });
  const activityKey = ['studio-overview', 'activity', ...workbenchScope(client)];
  client.setQueryData(activityKey, { recentRuns: [{ status: 'failed' }] });
  client.setQueryData(skillsKey(), {items: [1,2,3,4].map(n => ({
    id: 'skill '+n, name: '知识检索'+n, status: 'published', publishedRevision: '2',
  }))});
  client.setQueryData(mcpKey(), {items: [
    {id: 'mcp&1', name: '物流查询', sourceType: 'http', toolsEnabled: 0, status: 'draft'},
  ]});
  function Dashboard() {
    const overview = useQuery<StudioActivity>({ queryKey: activityKey, queryFn: skipToken });
    return <HomeOverview active={false} overview={overview} onNavigate={onNavigate} onHref={onHref}/>;
  }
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
  }
});
