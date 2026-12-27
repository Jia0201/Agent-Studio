// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { StudioSettings } from '../StudioSettings';
import type { AgentGatewayPolicy } from '../agentGatewayPolicy';

const { valid, invalid } = JSON.parse(readFileSync('../studio-contracts/fixtures/agent-gateway-policy.json', 'utf8')) as {
  valid: AgentGatewayPolicy[];
  invalid: Record<string, unknown>[];
};
const [policy, native, isolated] = valid;
const request = vi.fn<typeof fetch>();
let client: QueryClient;
let host: HTMLDivElement;
let root: Root;
const button = (label: string) => [...host.querySelectorAll('button')].find(b => b.textContent?.trim() === label);

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', request);
  history.replaceState(null, '', '/settings?tab=agent-gateway');
  client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  client.setQueryData(['actor'], { userId: 'admin', workspaceId: 'space-a', role: 'admin' });
  client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: true, currentWorkspaceId: 'space-a' });
  client.setQueryData(['me', 'admin', 'space-a'], { displayName: '测试账号', workspace: { name: '测试空间' } });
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
  <StudioSettings/>
</QueryClientProvider>));

it('空间管理员没有平台权限时，深链不显示菜单，也不读取 Agent 网关', async () => {
  client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: false, currentWorkspaceId: 'space-a' });
  await mount();
  expect(button('Agent 网关')).toBeUndefined();
  expect(request).not.toHaveBeenCalled();
});

it('从设置打开 Agent 网关，服务不可用时不猜测策略，也不回显服务端消息', async () => {
  history.replaceState(null, '', '/settings');
  const marker = crypto.randomUUID();
  request.mockResolvedValueOnce(Response.json({ error: 'AGENT_GATEWAY_UNAVAILABLE', message: '错误 ' + marker }, { status: 503 }));
  await mount();
  expect(request).not.toHaveBeenCalled();
  expect(button('Agent 网关')).toBeDefined();
  await settle(() => button('Agent 网关')!.click());
  expect(host.textContent?.includes(marker)).toBe(false);
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('网关暂时不可用');
  expect(host.textContent).not.toContain('未启用');
  expect(button('重新加载')).toBeDefined();
  expect(request.mock.calls.map(([path, init]) => [path, init?.method ?? 'GET', init?.cache]))
    .toEqual([['/api/settings/agent-gateway', 'GET', 'no-store']]);
  request.mockResolvedValueOnce(Response.json(policy));
  await settle(() => button('重新加载')!.click());
  expect(host.textContent).toContain('访问策略');
});

it('平台管理员可只读查看访问、白名单和限流策略，刷新被拒绝时隐藏旧值', async () => {
  request.mockResolvedValueOnce(Response.json(policy))
    .mockResolvedValueOnce(Response.json({ error: 'PLATFORM_ADMIN_REQUIRED' }, { status: 403 }));
  await mount();
  expect(button('Agent 网关')?.getAttribute('aria-pressed')).toBe('true');
  const panel = host.querySelector('[aria-label="Agent 网关"]')!;
  expect(panel.querySelector('button')).toBeNull();
  expect(panel.querySelector('input,select,[role="switch"]')).toBeNull();
  expect(panel.querySelectorAll('a')).toHaveLength(1);
  expect(panel.querySelector('a')?.getAttribute('href')).toBe('/settings?tab=api-keys');
  const access = panel.querySelector('[aria-label="访问策略"]')?.textContent;
  for (const text of ['仅本机', '18108', '仅脚本', 'Bearer', '内部令牌和命名空间',
    'Origin', 'Sec-Fetch-Mode', 'AgentScope、Pi、Google ADK', ...policy.publicGetPaths]) {
    expect(access).toContain(text);
  }
  const list = panel.querySelector('[aria-label="白名单"]')?.textContent;
  for (const text of ['来源 IP 白名单未启用', '2 条', '完整地址精确匹配', '公网 HTTPS', ...policy.modelEndpointOrigins]) {
    expect(list).toContain(text);
  }
  const limits = panel.querySelector('[aria-label="限流策略"]')?.textContent;
  for (const text of ['外部接口按 API Key 限流，默认每秒 30 次', '并发线程上限64', '等待队列容量128', '8 MiB']) {
    expect(limits).toContain(text);
  }
  expect(host.querySelector('[aria-label="刷新"]')).toBeNull();
  await settle(() => { void client.invalidateQueries({queryKey: ['settings', 'agent-gateway']}); });
  expect(panel.querySelector('[role="alert"]')?.textContent).toContain('平台管理员');
  expect(panel.textContent).not.toContain(policy.modelEndpointOrigins[0]);
  expect(request.mock.calls.map(([path, init]) => [path, init?.method ?? 'GET', init?.cache]))
    .toEqual(Array(2).fill(['/api/settings/agent-gateway', 'GET', 'no-store']));
});

it('从限流策略跳转到 API Key 管理', async () => {
  request.mockResolvedValueOnce(Response.json(policy));
  await mount();
  await settle(() => host.querySelector<HTMLAnchorElement>('[aria-label="限流策略"] a')!.click());
  expect(location.search).toBe('?tab=api-keys');
});

it('切换工作空间忽略迟到的响应，原生模式不显示隔离路径和请求体上限', async () => {
  let complete!: (response: Response) => void;
  request.mockReturnValueOnce(new Promise(resolve => { complete = resolve; })).mockResolvedValueOnce(Response.json(native));
  await mount();
  expect(host.textContent).toContain('正在读取 Agent 网关');
  await settle(() => client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: true, currentWorkspaceId: 'space-b' }));
  await settle(() => complete(Response.json(policy)));
  expect(host.textContent).toContain('沙箱范围未启用');
  expect(host.textContent).toContain('模型端点豁免0 条');
  expect(host.textContent).toContain('不适用');
  expect(host.textContent).not.toContain('8 MiB');
  expect(host.textContent).not.toContain('/internal/isolated');
  expect(host.textContent).not.toContain(policy.modelEndpointOrigins[0]);
  await settle(() => client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: false, currentWorkspaceId: 'space-b' }));
  expect(button('Agent 网关')).toBeUndefined();
  expect(host.textContent).not.toContain('访问策略');
});

it('按响应显示启用的底座和豁免配置总数，保留显式端口与 IPv6 源站', async () => {
  request.mockResolvedValueOnce(Response.json({
    ...isolated, modelEndpointAllowlistCount: 5, modelEndpointOrigins: ['http://[::1]:80', 'https://models.example.test:443'],
  }));
  await mount();
  expect(host.textContent).toContain('整个会话');
  expect(host.textContent).toContain('已启用底座Pi');
  expect(host.textContent).not.toContain('Google ADK');
  expect(host.textContent).toContain('模型端点豁免5 条');
  expect(host.textContent).toContain('http://[::1]:80');
  expect(host.textContent).toContain('https://models.example.test:443');
});

it('其他 403 不误报平台管理员限制', async () => {
  request.mockResolvedValueOnce(Response.json({ code: 'WORKSPACE_FORBIDDEN' }, { status: 403 }));
  await mount();
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('当前请求未获授权');
  expect(host.textContent).not.toContain('只有平台管理员');
  expect(host.querySelector('code')).toBeNull();
});

it.each([
  ...invalid,
  { ...policy, modelEndpointAllowlistCount: 1 },
  { ...policy, modelEndpointOrigins: ['https://model.example.test/private'] },
  { ...policy, modelEndpointOrigins: ['https://model.example.test:65536'] },
  { ...policy, ipAllowlist: true },
  { ...policy, requestRateLimit: true },
])('拒绝不符合公开合同的策略 #%#', async value => {
  request.mockResolvedValueOnce(Response.json(value));
  await mount();
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('未能确认');
  expect(host.textContent).not.toContain('访问策略');
  expect(host.querySelector('code')).toBeNull();
});
