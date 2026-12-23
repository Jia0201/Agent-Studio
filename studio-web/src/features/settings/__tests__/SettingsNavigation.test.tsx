// @vitest-environment jsdom
import { act, type ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { StudioSettings } from '../StudioSettings';
import { TenantWorkspace } from '../TenantWorkspace';

let host: HTMLDivElement;
let root: Root;
let client: QueryClient;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({defaultOptions: {queries: {staleTime: Infinity, retry: false}}});
  client.setQueryData(['studio-contexts'], {
    currentWorkspaceId: 'space',
    items: [{tenantId: 'tenant', tenantName: '测试租户', tenantRole: 'admin', workspaceId: 'space'}],
  });
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.unstubAllGlobals();
});

async function mount(content: ReactNode) {
  await act(async () => root.render(<QueryClientProvider client={client}>{content}</QueryClientProvider>));
}

async function click(label: string) {
  const button = Array.from(host.querySelectorAll('button')).find(item => item.textContent?.trim() === label);
  expect(button).toBeDefined();
  await act(async () => button!.click());
}

it('租户成员不重复显示标题，空间成员保留空间名和返回操作', async () => {
  client.setQueryData(['tenant-workspaces','tenant'], {items: [{id: 'space', name: '订单项目', tenantId: 'tenant'}]});
  for (const scope of [null, 'space']) client.setQueryData(['tenant-members','tenant',scope], {items: []});
  await mount(<TenantWorkspace/>);
  expect(host.textContent).toContain('凭据和历史记录不会自动共享');
  await click('租户成员');
  expect(host.textContent?.match(/租户成员/g)).toHaveLength(1);
  expect(host.textContent).toContain('添加成员');
  await click('项目空间');
  await click('成员与角色');
  expect(host.textContent).toContain('订单项目 · 空间成员');
  await click('返回空间列表');
  expect(host.textContent).toContain('成员与角色');
});

it('显示与动效直接呈现可用设置，保留系统动效优先说明', async () => {
  client.setQueryData(['me'], {displayName: '测试账号', workspace: {name: '订单项目'}});
  await mount(<StudioSettings preferences={{density:'comfortable',motion:true}} onPreferences={vi.fn()}/>);
  await click('显示与动效');
  expect(host.textContent?.match(/显示与动效/g)).toHaveLength(1);
  expect(host.textContent).not.toContain('沿用当前设计系统');
  expect(host.textContent).toContain('列表密度');
  expect(host.textContent).toContain('系统减少动态效果设置始终优先');
});
