// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { McpWorkspaceSummary } from '@agent-studio/contracts/mcp/workspace';
import { defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { McpPage } from '../McpPage';

const service: McpWorkspaceSummary = {
  id: 'orders', name: '订单查询', sourceType: 'remote_mcp', status: 'published',
  toolsEnabled: 0, publishedVersion: '3', updatedAt: '2026-12-22T08:00:00Z',
  connection: { status: 'failed', configurationDigest: 'a'.repeat(64), outdated: true },
};
const response = (items: McpWorkspaceSummary[], page = 1) => Response.json({
  items, page, pageSize: defaultPageSize, total: (page - 1) * defaultPageSize + items.length,
  capabilities: { create: false },
});
const request = vi.fn<typeof fetch>();
let host: HTMLDivElement;
let root: Root;
let client: QueryClient;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', request);
  client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  request.mockReset();
  vi.unstubAllGlobals();
  localStorage.removeItem('studio:mcp-view');
  history.replaceState(null, '', '/');
});

async function mount(url = '/mcp') {
  history.replaceState(null, '', url);
  await act(async () => root.render(<QueryClientProvider client={client}><McpPage /></QueryClientProvider>));
  await visible(service.name);
}

async function visible(text: string) {
  await vi.waitFor(async () => {
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 5)); });
    expect(host.textContent).toContain(text);
  });
}

function button(label: string, parent: Element = host) {
  const target = [...parent.querySelectorAll('button')].find(node =>
    node.getAttribute('aria-label') === label || node.textContent?.trim() === label);
  if (!target) throw new Error('找不到按钮 ' + label);
  return target;
}

it('切换 MCP 来源时保留搜索和状态、回到第一页，无匹配时可清除全部筛选', async () => {
  request.mockResolvedValueOnce(response([service], 2)).mockResolvedValueOnce(response([service]))
    .mockResolvedValueOnce(response([])).mockResolvedValueOnce(response([service]));
  await mount('/mcp?page=2&status=published&search=订单');
  const group = host.querySelector('[role="group"][aria-label="MCP 来源"]')!;
  const query = () => Object.fromEntries(new URL(String(request.mock.lastCall![0]), location.href).searchParams);
  expect(query()).toMatchObject({ page: '2', pageSize: String(defaultPageSize) });

  await act(async () => button('已有 MCP', group).click());
  await visible(service.name);
  expect(button('已有 MCP', group).getAttribute('aria-pressed')).toBe('true');
  expect(query()).toMatchObject({ sourceType: 'remote_mcp', status: 'published', search: '订单', page: '1' });
  await act(async () => button('HTTP API 封装', group).click());
  await visible('清除筛选');
  expect(query()).toMatchObject({ sourceType: 'http', status: 'published', search: '订单', page: '1' });
  expect(host.textContent).not.toContain(service.name);

  await act(async () => button('清除筛选').click());
  await visible(service.name);
  expect(button('全部', group).getAttribute('aria-pressed')).toBe('true');
  expect(query()).toMatchObject({ sourceType: '', status: '', search: '', page: '1' });
  expect(host.querySelector<HTMLInputElement>('[aria-label="搜索 MCP"]')?.value).toBe('');
});

it('卡片和列表分别展示发布与检测状态，切换视图保留零工具数和创建权限', async () => {
  request.mockResolvedValueOnce(response([service]));
  await mount();
  const checkStatus = (selector: string) => {
    const text = host.querySelector(selector)?.textContent;
    for (const value of [service.name, '已发布', '连接失败', '对应旧配置', 'v3']) expect(text).toContain(value);
    expect(button('新建 MCP').disabled).toBe(true);
  };
  checkStatus('article');
  await act(async () => button('MCP列表视图').click());
  checkStatus('tbody tr');
  expect([...host.querySelectorAll('tbody td')].some(cell => cell.textContent?.trim() === '0')).toBe(true);
  expect(button('MCP列表视图').getAttribute('aria-pressed')).toBe('true');
  expect(localStorage.getItem('studio:mcp-view')).toBe('list');
  expect(request).toHaveBeenCalledTimes(1);
});
