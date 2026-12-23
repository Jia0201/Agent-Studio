// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { StudioSettings } from '../StudioSettings';

const policy = {
  listener: { bindScope: 'loopback', port: 18105, maxThreads: 16, maxConnections: 64, connectionTimeoutMs: 10000 },
  rateLimit: { enabled: false },
  limits: { timeoutMs: 5500, maxResponseBytes: 1048576, maxCatalogTools: 128 },
  access: {
    exactEndpointMatch: true, httpsOnlyWithLoopbackException: true, followRedirects: false,
    platformAuthentication: true, readOnlyApprovalRequired: true, scopedBindings: true,
  },
  endpoints: [
    { endpoint: 'https://orders.example.test/mcp/', tools: ['findOrder', 'get-id'] },
    { endpoint: 'http://127.0.0.1:8010/***', tools: ['listItems'] },
    { endpoint: 'http://127.0.0.1:8010/***', tools: [] },
  ],
  approvedHttpToolCount: 3,
};
const request = vi.fn<typeof fetch>();
const button = (text: string) => [...host.querySelectorAll('button')].find(node => node.textContent?.trim() === text);
let client: QueryClient;
let root: Root;
let host: HTMLDivElement;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', request);
  history.replaceState(null, '', '/settings?tab=mcp-gateway');
  client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  client.setQueryData(['actor'], { userId: 'admin', workspaceId: 'space', role: 'admin' });
  client.setQueryData(['studio-contexts'], { platformAdmin: true, currentWorkspaceId: 'space' });
  client.setQueryData(['me'], { displayName: '测试账号', workspace: { name: '测试空间' } });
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
  history.replaceState(null, '', '/');
});

async function settle(action: () => void) {
  await act(async () => { action(); });
  await act(async () => { await new Promise(resolve => setTimeout(resolve, 10)); });
}

const mount = () => settle(() => root.render(<QueryClientProvider client={client}>
  <StudioSettings preferences={{ density: 'comfortable', motion: true }} onPreferences={vi.fn()}/>
</QueryClientProvider>));

it('空间管理员无平台权限时隐藏入口，深链也不会触发规则查询', async () => {
  client.setQueryData(['studio-contexts'], { platformAdmin: false, currentWorkspaceId: 'space' });
  await mount();
  expect(button('MCP 网关')).toBeUndefined();
  expect(request).not.toHaveBeenCalled();
});

it('展示网关实际限制与端点映射，按工具或端点本地检索，不合并同名脱敏路径', async () => {
  request.mockResolvedValueOnce(Response.json(policy));
  await mount();
  expect(button('MCP 网关')?.getAttribute('aria-pressed')).toBe('true');
  expect(host.querySelectorAll('tbody tr')).toHaveLength(3);
  for (const text of ['仅本机 · 端口 18105', '16 个', '64 个', '10 秒', '未启用', '5500 毫秒', '1 MiB', '128 个', '禁止跟随重定向', '已批准 3 项', '暂无已批准的只读工具']) {
    expect(host.textContent).toContain(text);
  }
  const input = host.querySelector<HTMLInputElement>('input[type="search"]')!;
  const search = (value: string) => act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
  await search('LISTITEMS');
  expect(host.querySelectorAll('tbody tr')).toHaveLength(1);
  expect(host.textContent).toContain('127.0.0.1');
  expect(host.textContent).not.toContain('findOrder');
  await search('orders.example');
  expect(host.textContent).toContain('findOrder');
  expect(host.textContent).not.toContain('127.0.0.1');
  await search('absent');
  await settle(() => button('清除搜索')!.click());
  expect(host.querySelectorAll('tbody tr')).toHaveLength(3);
  expect(request).toHaveBeenCalledTimes(1);
  expect(request.mock.calls[0]).toEqual(['/api/studio/mcp-gateway/policy', expect.objectContaining({ cache: 'no-store' })]);
  expect(request.mock.calls[0][1]?.method ?? 'GET').toBe('GET');
});

it('刷新返回 403 时立即隐藏上次读取的白名单', async () => {
  request.mockResolvedValueOnce(Response.json(policy))
    .mockResolvedValueOnce(Response.json({ error: 'PLATFORM_ADMIN_REQUIRED' }, { status: 403 }));
  await mount();
  expect(host.textContent).toContain('findOrder');
  await settle(() => button('刷新')!.click());
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('平台管理员');
  expect(host.textContent).not.toContain('findOrder');
});

it('切换工作空间后忽略旧的延迟响应，权限撤销后移除入口与内容', async () => {
  let finish!: (response: Response) => void;
  request.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
    .mockResolvedValueOnce(Response.json({ ...policy, endpoints: [], approvedHttpToolCount: 0 }));
  await mount();
  expect(host.textContent).toContain('正在读取');
  await settle(() => client.setQueryData(['studio-contexts'], { platformAdmin: true, currentWorkspaceId: 'space-b' }));
  await settle(() => finish(Response.json(policy)));
  expect(host.textContent).toContain('白名单中暂无端点');
  expect(host.textContent).toContain('已批准 0 项');
  expect(host.textContent).not.toContain('findOrder');
  await settle(() => client.setQueryData(['studio-contexts'], { platformAdmin: false, currentWorkspaceId: 'space-b' }));
  expect(button('MCP 网关')).toBeUndefined();
  expect(host.textContent).not.toContain('白名单规则');
});

it.each([[404, '尚未提供'], [501, '尚未提供'], [503, '网关暂时不可用']] as const)('接口返回 %i 时显示独立错误并允许重新读取', async (status, text) => {
  request.mockResolvedValueOnce(Response.json({ error: status === 503 ? 'MCP_GATEWAY_UNAVAILABLE' : 'NOT_FOUND' }, { status }))
    .mockResolvedValueOnce(Response.json(policy));
  await mount();
  expect(host.querySelector('[role="alert"]')?.textContent).toContain(text);
  expect(host.textContent).not.toContain('未启用');
  await settle(() => button('重新加载')!.click());
  expect(host.textContent).toContain('findOrder');
});

it.each([
  { listener: { ...policy.listener, port: 65536 } },
  { listener: { ...policy.listener, bindScope: 'unknown' } },
  { rateLimit: { enabled: true } },
  { access: { ...policy.access, followRedirects: true } },
  { limits: { ...policy.limits, timeoutMs: -1 } },
  { endpoints: [{ endpoint: 'https://example.test/mcp?query=hidden', tools: [] }] },
  { endpoints: [{ ...policy.endpoints[0], tools: ['invalid/name'] }] },
  { endpoints: [{ ...policy.endpoints[0], credentialRef: 'hidden' }] },
])('拒绝不符合公开合同的策略 #%#', async invalid => {
  request.mockResolvedValueOnce(Response.json({ ...policy, ...invalid }));
  await mount();
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('未能确认');
  expect(host.textContent).not.toContain('hidden');
  expect(host.textContent).not.toContain('白名单规则');
});
