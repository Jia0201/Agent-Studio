// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { McpWorkspaceSummary } from '@agent-studio/contracts/mcp/workspace';
import * as apiClient from '@/shared/api/client';
import { defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { McpPage } from '../McpPage';
import { parseMcpTemplate } from '../lib/mcpTransfer';

const service: McpWorkspaceSummary = {
  id: 'orders', name: '订单查询', sourceType: 'remote_mcp', status: 'published',
  toolsEnabled: 0, publishedVersion: '3', createdAt: '2026-12-16T03:00:00Z', updatedAt: '2026-12-22T08:00:00Z',
  connection: { status: 'failed', configurationDigest: 'a'.repeat(64), outdated: true },
};
const response = (items: McpWorkspaceSummary[], page = 1, canManage = false) => Response.json({
  items, page, pageSize: defaultPageSize, total: (page - 1) * defaultPageSize + items.length,
  capabilities: { create: canManage, edit: canManage },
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
  vi.restoreAllMocks();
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
  expect(host.querySelector('.mcp-observation')?.textContent).toBe('连接失败 · 对应旧配置');
  const footer = host.querySelector('article footer')!;
  expect(footer.firstElementChild?.getAttribute('datetime')).toBe(service.createdAt);
  expect(footer.lastElementChild?.textContent).toBe('查看详情');
  await act(async () => button('MCP列表视图').click());
  checkStatus('tbody tr');
  expect([...host.querySelectorAll('tbody td')].some(cell => cell.textContent?.trim() === '0')).toBe(true);
  expect(button('MCP列表视图').getAttribute('aria-pressed')).toBe('true');
  expect(localStorage.getItem('studio:mcp-view')).toBe('list');
  expect(request).toHaveBeenCalledTimes(1);
  expect(host.querySelector('[aria-label^="删除 MCP"]')).toBeNull();
  expect(host.querySelector('[aria-label="批量导入 MCP"]')).toBeNull();
});

it.each(['cards', 'list'])('%s 删除先确认，按最新修订发送一次删除并刷新目录', async view => {
  localStorage.setItem('studio:mcp-view', view);
  request.mockResolvedValueOnce(response([service], 1, true))
    .mockResolvedValueOnce(Response.json({
      workspace: service, publication: { version: '3' }, draft: { revision: '9007199254740997' },
      capabilities: { edit: true },
    })).mockResolvedValueOnce(Response.json({ deleted: true })).mockResolvedValueOnce(response([], 1, true));
  await mount();
  const remove = button('删除 MCP · ' + service.name);
  expect(remove.nextElementSibling).toBe(button('查看详情'));
  await act(async () => remove.click());
  await vi.waitFor(async () => {
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 5)); });
    expect(button('确认删除', document.body).disabled).toBe(false);
  });
  expect(request).toHaveBeenCalledTimes(2);
  expect(location.search).toBe('');
  await act(async () => button('确认删除', document.body).click());
  await visible('暂无 MCP');
  const [url, init] = request.mock.calls[2];
  expect(String(url)).toMatch(/\/studio\/mcp-workspaces\/orders$/);
  expect(init?.method).toBe('DELETE');
  const headers = new Headers(init?.headers);
  expect(headers.get('If-Match')).toBe('9007199254740997');
  expect(headers.has('Idempotency-Key')).toBe(true);
});

const template = {
  formatVersion: 'mcp-workspace-template/1',
  requiredCredentialBindings: [{ path: '/authentication', type: 'bearer' }],
  mcpConfigurationTemplate: {
    name: '查询订单', sourceType: 'http',
    tools: [{ name: 'orders', enabled: true, request: { method: 'GET', url: 'https://example.test/orders/{id}' } }],
  },
};

it('只读列表也能导出，下载内容来自去除凭据的模板接口', async () => {
  const download = vi.spyOn(apiClient, 'downloadJson').mockImplementation(() => {});
  request.mockResolvedValueOnce(response([service])).mockResolvedValueOnce(Response.json(template));
  await mount();
  await act(async () => button('批量导出 MCP').click());
  const checkbox = document.querySelector<HTMLInputElement>('.batch-rows input[type="checkbox"]')!;
  await act(async () => checkbox.click());
  await act(async () => button('确认导出', document.body).click());
  expect(request).toHaveBeenCalledTimes(2);
  expect(String(request.mock.calls[1][0])).toMatch(/\/studio\/mcp-workspaces\/orders\/export$/);
  expect(download).toHaveBeenCalledWith('mcp-batch.json', {
    format: 'agent-studio-mcp-batch/1', items: [template],
  });
});

it('导入只读取无凭据的模板，拒绝带凭据、重复工具和不合法来源', () => {
  const config = template.mcpConfigurationTemplate;
  expect(parseMcpTemplate(template)).toEqual(config);
  expect(parseMcpTemplate({ ...template, mcpConfigurationTemplate: { name: '服务', sourceType: 'remote_mcp', tools: [] } }).tools).toEqual([]);
  const authentication = { type: 'bearer', credentialRef: { id: '4e95fa06-5bf0-4604-89e8-90507cf35572', revision: '1' } };
  for (const invalid of [
    { ...config, authentication },
    { ...config, tools: [{ ...config.tools[0], authentication }] },
    { ...config, tools: [...config.tools, ...config.tools] },
    { ...config, tools: [{ ...config.tools[0], request: { method: 'GET', url: 'https://user@example.test/orders' } }] },
    { ...config, id: service.id },
    { ...config, sourceType: 'unsupported' },
  ]) expect(() => parseMcpTemplate({ ...template, mcpConfigurationTemplate: invalid })).toThrow();
});

it('批量导入同名模板使用不同幂等键创建新草稿，不写入原配置、不自动发布', async () => {
  request.mockResolvedValueOnce(response([service], 1, true))
    .mockResolvedValueOnce(Response.json({})).mockResolvedValueOnce(Response.json({}))
    .mockResolvedValueOnce(response([service], 1, true));
  await mount();
  await act(async () => button('批量导入 MCP').click());
  const input = document.querySelector<HTMLInputElement>('[aria-label="选择 MCP 文件"]')!;
  const payload = JSON.stringify({ format: 'agent-studio-mcp-batch/1', items: [template, template] });
  Object.defineProperty(input, 'files', { value: [{ size: payload.length, text: async () => payload }] });
  await act(async () => { input.dispatchEvent(new Event('change', { bubbles: true })); });
  await act(async () => button('确认导入', document.body).click());
  const writes = request.mock.calls.filter(([, init]) => init?.method && init.method !== 'GET');
  expect(writes).toHaveLength(2);
  const keys = new Set<string | null>();
  for (const [url, init] of writes) {
    expect(String(url)).toMatch(/\/studio\/mcp-workspaces$/);
    expect(init?.method).toBe('POST');
    expect(JSON.parse(String(init?.body))).toEqual(template.mcpConfigurationTemplate);
    keys.add(new Headers(init?.headers).get('Idempotency-Key'));
  }
  expect(keys.size).toBe(2);
  expect(keys.has(null)).toBe(false);
});
