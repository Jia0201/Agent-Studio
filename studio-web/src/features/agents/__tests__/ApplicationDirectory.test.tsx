// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { AgentStudioRoute } from '../AgentStudioRoute';

const path = '/api/agent-applications';
const request = vi.fn<typeof fetch>();
let host: HTMLDivElement;
let root: Root;
let client: QueryClient;
const page = (number: number, total: number, name?: string, pageSize = 12) => Response.json({
  page: number, pageSize, total, nextCursor: null,
  items: name ? [{id:'one', name, goal:'测试', status:'draft', source:'native',
    memberCount:1, updatedAt:'2026-12-20T00:00:00Z'}] : [],
});
const click = (label: string) => act(async () => {
  const button = [...document.querySelectorAll('button')].find(
    el => el.getAttribute('aria-label') === label || el.textContent?.trim() === label);
  if (!button) throw new Error('找不到 ' + label);
  button.click();
});
const visible = async (text: string) => {
  await vi.waitFor(async () => {
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 5)); });
    expect(host.textContent).toContain(text);
  });
};
const render = async (workspaceId = 'first') => {
  client.setQueryData(['actor'], {userId:'user', workspaceId});
  await act(async () => root.render(<QueryClientProvider client={client}>
    <AgentStudioRoute key={workspaceId} sidebarOpen openSidebar={() => {}} />
  </QueryClientProvider>));
};

beforeEach(() => {
  window.history.replaceState(null, '', '/agents');
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.stubGlobal('fetch', request);
  client = new QueryClient({defaultOptions:{queries:{retry:false}}});
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  request.mockReset();
  vi.unstubAllGlobals();
  window.history.replaceState(null, '', '/');
});

it('仅请求当前页，删除末页最后一项后自动回到有效页', async () => {
  request.mockResolvedValueOnce(page(1, 13, '第一项')).mockResolvedValueOnce(page(2, 13, '末项'));
  await render();
  await visible('共 13 项');
  const toolbar = host.querySelector('.as-app-filters')!;
  expect([...toolbar.children].map(control => control.getAttribute('aria-label') ?? control.className))
    .toEqual(['as-search', '应用状态', '应用来源', 'as-app-actions']);
  expect(toolbar.querySelector('input[type="search"]')).not.toBeNull();
  expect(toolbar.querySelector('[aria-label*="刷新"]')).toBeNull();
  const footer = host.querySelector('.as-app-card .directory-card-footer')!;
  expect([...footer.querySelectorAll('.studio-card-quick-actions .studio-card-icon-btn')].map(btn =>
    btn.getAttribute('aria-label'))).toEqual(['复制 第一项 的智能体 ID', '修改 第一项', '删除 第一项']);
  expect(footer.querySelector('.studio-card-icon-btn--danger')?.getAttribute('aria-label')).toBe('删除 第一项');
  expect(footer.firstElementChild?.querySelector('time')?.dateTime).toBe('2026-12-20T00:00:00Z');
  expect(request.mock.calls.map(([url]) => url)).toEqual([path + '?page=1&pageSize=12&sort=updated']);
  await click('Agent 操场下一页');
  await visible('末项');
  expect(request.mock.calls[1][0]).toBe(path + '?page=2&pageSize=12&sort=updated');
  expect(host.textContent).not.toContain('第一项');
  expect(host.textContent).toContain('2 / 2');
  request.mockResolvedValueOnce(Response.json({deleted:true, id:"one"}))
    .mockResolvedValueOnce(page(2, 12)).mockResolvedValueOnce(page(1, 12, '第一项'));
  await click('删除 末项');
  await click('确认删除');
  await visible('1 / 1');
  expect(host.textContent).toContain('第一项');
  expect(request.mock.calls[2][1]?.method).toBe('DELETE');
  expect(request.mock.calls.slice(3).map(([url]) => url)).toEqual([
    path + '?page=2&pageSize=12&sort=updated', path + '?page=1&pageSize=12&sort=updated',
  ]);
});

it.each([10, 20, 50, 100])('旧分页参数 %i 回退至每页 12 项，修改每页数量会保留筛选并请求第一页', async size => {
  window.history.replaceState(null, '', `/agents?page=2&pageSize=${size}&status=published`);
  request.mockResolvedValueOnce(page(1, 21, '旧页')).mockResolvedValueOnce(page(1, 21, '新页', 48));
  await render();
  await visible('旧页');
  expect(request.mock.calls[0][0]).toBe(path + '?page=1&pageSize=12&sort=updated&status=published');
  await click('Agent 操场每页数量');
  await click('每页 48 项');
  await visible('新页');
  expect(request.mock.calls[1][0]).toBe(path + '?page=1&pageSize=48&sort=updated&status=published');
  expect(window.location.search).toContain('pageSize=48');
});

it('地址中的筛选发给服务端，搜索防抖并回到首页，切换来源不请求无效草稿', async () => {
  window.history.replaceState(null, '', '/agents?page=2&sort=name&status=published&source=platform');
  request.mockResolvedValueOnce(page(2, 30, '平台应用')).mockResolvedValueOnce(page(1, 0));
  await render();
  await visible('平台应用');
  expect(host.querySelector('[aria-label="应用排序"]')).toBeNull();
  const query = (index:number) => Object.fromEntries(new URL(String(request.mock.calls[index][0]), window.location.href).searchParams);
  expect(query(0)).toEqual({page:'2', pageSize:'12', sort:'name', source:'native', status:'published'});
  const input = host.querySelector('input')!;
  for (const value of ['订','订单']) {
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
      input.dispatchEvent(new Event('input', {bubbles:true}));
    });
  }
  await act(async () => { await new Promise(resolve => setTimeout(resolve, 330)); });
  await visible('没有匹配的应用');
  expect(query(1)).toEqual({...query(0), page:'1', search:'订单'});
  await click('外部接入');
  await visible('暂无匹配的外部接入');
  expect(request).toHaveBeenCalledTimes(2);
});

it('工作空间切换中止旧请求，不能泄露旧空间数据', async () => {
  let finish!: (value: Response) => void;
  request.mockReturnValueOnce(new Promise(resolve => {finish = resolve;}))
    .mockResolvedValueOnce(page(1, 1, '新空间'));
  await render();
  await render('second');
  await visible('新空间');
  expect(request.mock.calls[0][1]?.signal?.aborted).toBe(true);
  await act(async () => finish(page(1, 1, '旧空间')));
  expect(host.textContent).not.toContain('旧空间');
});

it('未授权时不重试、不显示旧卡片', async () => {
  request.mockResolvedValueOnce(Response.json({}, {status:403}));
  await render();
  await visible('无权查看');
  expect(host.textContent).not.toContain('请切换');
  expect(host.querySelector('.as-app-card')).toBeNull();
  expect(request).toHaveBeenCalledTimes(1);
});
