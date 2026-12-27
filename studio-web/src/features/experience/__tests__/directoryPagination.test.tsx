// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { commitStudioLocation } from '@/router';
import { ExperiencePage } from '../ExperiencePage';
import { HomePicker } from '../HomePicker';
import type { HomeChoice } from '../types';
import { MobileHomePage } from '../MobileHomePage';

const home = {
  id: '11111111-1111-4111-8111-111111111111',
  document: { kind: 'mobile_home', name: '订单首页', style: 'qwen', title: '您好', questions: [] },
  revision: 1, publishedVersionId: null,
};
const experience = {
  id: '22222222-2222-4222-8222-222222222222', name: '订单体验', status: 'offline',
  homeId: home.id, applicationId: 'agent', updatedAt: '2026-12-22T08:00:00Z',
};

let host: HTMLDivElement;
let root: Root;
let client: QueryClient;
let requests: URLSearchParams[];
let total: number;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
  host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  requests = [];
  total = 25;
  vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
    const { pathname, searchParams } = new URL(input, location.origin);
    if (init.method === 'DELETE') {
      total--;
      return Response.json({ ok: true, id: home.id });
    }
    if (pathname === '/api/studio/gallery') return Response.json({ items: [] });
    const isHome = pathname === '/api/studio/design-documents';
    if (isHome && !searchParams.has('scope')) return Response.json({ items: [home] });
    if (!isHome && pathname !== '/api/studio/experiences') throw Error(pathname);
    requests.push(searchParams);
    const page = Number(searchParams.get('page'));
    const pageSize = Number(searchParams.get('pageSize'));
    return Response.json({
      page, pageSize, total, templateCount: 5, capabilities: { create: true },
      items: (page - 1) * pageSize < total ? [isHome ? home : experience] : [],
    });
  });
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

async function interact(action: () => void, wait = 10) {
  await act(async () => { action(); });
  await act(async () => { await vi.advanceTimersByTimeAsync(wait); });
  await act(async () => { await vi.advanceTimersByTimeAsync(10); });
}
function mount(path: string) {
  history.replaceState(null, '', path);
  return interact(() => root.render(
    <QueryClientProvider client={client}>
      {path.startsWith('/mobile-home')
        ? <MobileHomePage onHref={commitStudioLocation} onNavigate={() => {}} />
        : <ExperiencePage />}
    </QueryClientProvider>
  ));
}
function button(label: string) {
  const match = Array.from(document.querySelectorAll('button')).find(node =>
    node.getAttribute('aria-label') === label || node.textContent?.trim() === label);
  if (!match) throw Error('缺少按钮 ' + label);
  return match;
}
const click = (label: string) => interact(() => button(label).click());
const lastQuery = () => Object.fromEntries(requests.at(-1) ?? []);

it('我的首页按服务端总数分页，删除末页最后一项时回到上一页且保留筛选', async () => {
  await mount('/mobile-home?page=3&status=draft&search=订单');
  expect(lastQuery()).toEqual({ kind: 'mobile_home', scope: 'custom', page: '3',
    pageSize: '12', status: 'draft', search: '订单' });
  expect(host.textContent).toContain('3 / 3');
  expect(button('首页下一页').disabled).toBe(true);
  expect(host.querySelector('.mh-card-badges .studio-status')?.textContent).toBe('草稿');
  expect(host.querySelector('.mh-card-badges .mh-style-pill, .mh-card-body .mh-card-desc')).toBeNull();
  await click('删除 订单首页');
  await click('确认删除');
  await interact(() => {});
  expect(lastQuery()).toMatchObject({ page: '2', status: 'draft', search: '订单' });
  expect(host.textContent).toContain('共 24 项');
  expect(host.textContent).toContain('2 / 2');
});

it('列表只加载首页缩略图，进入详情后才加载智能体，详情就绪前不挂载 H5', async () => {
  const route = globalThis.fetch;
  let galleryRequests = 0;
  let releaseHome!: () => void;
  let releaseDetail!: () => void;
  const waitingHome = new Promise<void>(resolve => { releaseHome = resolve; });
  const waitingDetail = new Promise<void>(resolve => { releaseDetail = resolve; });
  vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
    const { pathname } = new URL(input, location.origin);
    if (pathname === '/api/studio/gallery') galleryRequests++;
    if (pathname === '/api/studio/design-documents') await waitingHome;
    if (pathname === '/api/studio/experiences/' + experience.id) {
      await waitingDetail;
      return Response.json({ experience, draft: { ...experience, revision: '1' } });
    }
    return route(input, init);
  });
  await mount('/experience');
  expect(host.querySelector('.ex-loading-thumbnail')).not.toBeNull();
  expect(button('打开体验 订单体验').disabled).toBe(false);
  await interact(releaseHome);
  expect(host.textContent).toContain('订单首页');
  expect(galleryRequests).toBe(0);
  await click('打开体验 订单体验');
  expect(galleryRequests).toBe(1);
  expect(host.textContent).toContain('正在读取体验配置');
  expect(host.querySelector('iframe')).toBeNull();
  await interact(releaseDetail);
  expect(host.textContent).not.toContain('正在读取体验配置');
  expect(host.querySelector('[aria-label="智能体验工作台"]')).not.toBeNull();
});

it('新建时才读取智能体，读取失败可在弹窗内重试', async () => {
  const route = globalThis.fetch;
  let galleryRequests = 0;
  vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
    if (new URL(input, location.origin).pathname === '/api/studio/gallery' && ++galleryRequests === 1) {
      return Response.json({ code: 'UNAVAILABLE' }, { status: 503 });
    }
    return route(input, init);
  });
  await mount('/experience');
  expect(galleryRequests).toBe(0);
  await click('新建体验');
  expect(galleryRequests).toBe(1);
  expect(button('体验智能体').disabled).toBe(true);
  await click('重新读取智能体');
  expect(galleryRequests).toBe(2);
  expect(button('体验智能体').disabled).toBe(false);
});

it('体验列表的下线筛选和每页数量传到服务端，搜索合并输入并回到第一页', async () => {
  await mount('/experience?page=2&pageSize=24&status=offline');
  expect(lastQuery()).toMatchObject({ page: '2', pageSize: '24', status: 'offline' });
  expect(host.textContent).toContain('2 / 2');
  const field = host.querySelector<HTMLInputElement>('[aria-label="搜索体验"]')!;
  await interact(() => {
    for (const value of ['订', '订单 & 售后']) {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, value);
      field.dispatchEvent(new Event('input', { bubbles: true }));
    }
  }, 320);
  expect(requests).toHaveLength(2);
  expect(lastQuery()).toMatchObject({ page: '1', pageSize: '24', status: 'offline', search: '订单 & 售后' });
  expect(button('体验上一页').disabled).toBe(true);
  await click('体验下一页');
  await click('体验发布状态');
  await click('全部状态');
  expect(lastQuery()).toMatchObject({ page: '1', pageSize: '24', status: 'all' });
  await click('体验下一页');
  await click('体验每页数量');
  await click('每页 48 项');
  expect(lastQuery()).toMatchObject({ page: '1', pageSize: '48', status: 'all', search: '订单 & 售后' });
  expect(button('体验下一页').disabled).toBe(true);
});

it('选择首页弹窗按完整列表分页，修改每页数量回到第一页并保留所选项', async () => {
  const homes = Array.from({ length: 25 }, (_, index): HomeChoice => ({
    id: String(index), available: true, publishedVersionId: 'version-' + index,
    document: {
      ...home.document, kind: 'mobile_home', style: 'qwen', name: '首页 ' + index,
      applicationId: null, description: '', inputPlaceholder: '', showHistory: true,
      showAttachments: false, showVoice: false, cardVersionIds: [],
    },
  }));
  const select = vi.fn();
  await interact(() => root.render(<HomePicker open selectedId="0" loading={false} homes={homes}
    onClose={() => {}} onRetry={() => {}} onSelect={select} onManage={() => {}} />));
  expect(document.querySelectorAll('.ex-home-choice')).toHaveLength(12);
  await click('首页下一页');
  await click('首页 12');
  await click('首页每页数量');
  await click('每页 24 项');
  expect(button('首页上一页').disabled).toBe(true);
  expect(document.querySelectorAll('.ex-home-choice')).toHaveLength(24);
  expect(button('首页 12').getAttribute('aria-pressed')).toBe('true');
  await click('使用所选首页');
  expect(select).toHaveBeenCalledWith('12');
});

it('切换空间时取消旧请求，迟到的自定义首页不能覆盖新空间', async () => {
  let resolveFirst!: (response: Response) => void;
  const first = new Promise<Response>(resolve => { resolveFirst = resolve; });
  let oldSignal: AbortSignal | undefined;
  const next = vi.fn(async (_input: string, init: RequestInit) => {
    if (!oldSignal) {
      oldSignal = init.signal!;
      return first;
    }
    return Response.json({ page: 1, pageSize: 12, total: 0, templateCount: 5, items: [] });
  });
  vi.stubGlobal('fetch', next);
  client.setQueryData(['actor'], { userId: 'user', workspaceId: 'first' });
  await mount('/mobile-home');
  client.setQueryData(['actor'], { userId: 'user', workspaceId: 'second' });
  await mount('/mobile-home');
  expect(oldSignal?.aborted).toBe(true);
  await interact(() => resolveFirst(Response.json({
    page: 1, pageSize: 12, total: 1, templateCount: 5, items: [home],
  })));
  expect(next).toHaveBeenCalledTimes(2);
  expect(host.textContent).toContain('还没有创建自定义 AI 对话首页');
  expect(host.textContent).not.toContain(home.document.name);
});

it('首次初始化模板后重读当前分页，筛选结果为空也不重复初始化', async () => {
  let initialized = false;
  const fetch = vi.fn(async (input: string) => {
    if (input === '/api/studio/mobile-homes/initialize') {
      initialized = true;
      return Response.json({ initialized });
    }
    return Response.json({ page: 1, pageSize: 12, total: 0, templateCount: initialized ? 5 : 0, items: [] });
  });
  vi.stubGlobal('fetch', fetch);
  await mount('/mobile-home?search=无匹配');
  await interact(() => {});
  expect(fetch.mock.calls.map(([url]) => url.split('?')[0])).toEqual([
    '/api/studio/design-documents', '/api/studio/mobile-homes/initialize', '/api/studio/design-documents',
  ]);
  expect(host.textContent).toContain('没有符合条件的自定义首页');
  expect(host.querySelector('.mh-count-badge')?.textContent).toBe('5');
  expect(host.querySelector('[aria-label="首页分页"]')).toBeNull();
});
