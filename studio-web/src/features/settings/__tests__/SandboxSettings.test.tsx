// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { StudioSettings } from '../StudioSettings';

const active = {
  configuredMode: 'execution', gatewayMode: 'execution', effectiveMode: 'execution',
  scriptsEnabled: true, gatewayScripts: true,
  policies: [{ name: '空间脚本策略', network: 'deny', timeoutSeconds: 15, maxOutputBytes: 32768 }],
};
const http = vi.fn<typeof fetch>();
let host: HTMLDivElement;
let root: Root;
let client: QueryClient;
const button = (label: string) => [...host.querySelectorAll('button')].find(b => b.textContent?.trim() === label);

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', http);
  history.replaceState(null, '', '/settings?tab=sandbox');
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  client.setQueryData(['actor'], { userId: 'admin', workspaceId: 'space-a', role: 'admin' });
  client.setQueryData(['me', 'admin', 'space-a'], { displayName: '测试账号', workspace: { name: '测试空间' } });
  client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: true, currentWorkspaceId: 'space-a' });
});
afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  history.replaceState(null, '', '/');
  http.mockReset();
  vi.unstubAllGlobals();
});

async function settle(action: () => void) {
  await act(async () => { action(); });
  await act(async () => { await new Promise(resolve => setTimeout(resolve, 10)); });
}
const mount = () => settle(() => root.render(<QueryClientProvider client={client}>
  <StudioSettings/>
</QueryClientProvider>));

it('非平台管理员访问深链不会读取或显示沙箱设置', async () => {
  client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: false, currentWorkspaceId: 'space-a' });
  await mount();
  expect(button('Sandbox 沙箱')).toBeUndefined();
  expect(http).not.toHaveBeenCalled();
});

it('管理员可以查看并刷新当前空间的限制，权限撤销后不显示缓存值', async () => {
  http.mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json({ error: 'PLATFORM_ADMIN_REQUIRED' }, { status: 403 }));
  await mount();
  expect(button('Hooks 钩子')?.nextElementSibling).toBe(button('Sandbox 沙箱'));
  expect(button('Sandbox 沙箱')?.getAttribute('aria-pressed')).toBe('true');
  const panel = host.querySelector('[aria-label="Sandbox 沙箱"]')!;
  expect(panel.querySelector('button')).toBeNull();
  expect(panel.querySelector('[role="switch"],input,select')).toBeNull();
  for (const text of ['仅脚本', '空间脚本策略', '禁止联网', '15 秒', '32 KiB']) {
    expect(panel.textContent).toContain(text);
  }
  expect(host.querySelector('[aria-label="刷新"]')).toBeNull();
  await settle(() => { void client.invalidateQueries({queryKey: ['settings', 'sandbox']}); });
  expect(http.mock.calls.map(([path, init]) => [path, init?.method ?? 'GET', init?.cache]))
    .toEqual(Array(2).fill(['/api/settings/sandbox', 'GET', 'no-store']));
  expect(panel.querySelector('[role="alert"]')?.textContent).toContain('权限');
  expect(panel.textContent).not.toContain('空间脚本策略');
});

it.each([[null, '未获取'], ['required', '模式不一致'], ['execution', '底座不可用']])(
  '网关返回 %s 但无法确认时应显示 %s', async (gatewayMode, message) => {
    http.mockResolvedValueOnce(Response.json({ ...active, gatewayMode, effectiveMode: null, gatewayScripts: null }));
    await mount();
    expect(host.querySelector('[aria-label="隔离模式"] h3')?.textContent).toBe(message);
    expect(host.textContent).toContain('平台配置仅脚本');
    if (gatewayMode === 'required') expect(host.textContent).toContain('网关模式整个会话');
  },
);

it('不把格式不完整或状态矛盾的响应显示为已生效', async () => {
  http.mockResolvedValueOnce(Response.json({ ...active, gatewayMode: 'required' }));
  await mount();
  expect(host.textContent).toContain('未能获取沙箱配置');
  expect(host.textContent).not.toContain('空间脚本策略');
});
