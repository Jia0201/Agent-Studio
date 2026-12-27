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
  const button = Array.from(host.querySelectorAll('button')).find(item =>
    (item.getAttribute('aria-label') || item.textContent?.trim()) === label);
  expect(button).toBeDefined();
  await act(async () => button!.click());
}

it('租户成员不重复显示标题，空间成员保留空间名和返回操作', async () => {
  client.setQueryData(['tenant-workspaces','tenant'], {items: [{id: 'space', name: '订单项目', tenantId: 'tenant'}]});
  for (const scope of [null, 'space']) client.setQueryData(['tenant-members','tenant',scope], {items: []});
  await mount(<TenantWorkspace/>);
  const filters = host.querySelectorAll('.studio-content-toolbar [aria-label]');
  expect([...filters].slice(0, 3).map(item => item.getAttribute('aria-label')))
    .toEqual(['搜索项目空间', '选择租户', '租户管理内容']);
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

it.each([
  {steps: ['开通租户'], title: '开通租户', fields: ['租户名称', '管理员账户 ID']},
  {steps: ['创建空间'], title: '创建项目空间', fields: ['空间名称']},
  {steps: ['修改空间名称：订单项目'], title: '修改空间名称', fields: ['空间名称']},
  {steps: ['租户成员', '添加成员'], title: '添加租户成员', fields: ['成员手机号', '成员角色']},
  {steps: ['租户成员', '编辑权限'], title: '成员与角色', fields: ['成员账号', '成员角色']},
  {steps: ['成员与角色', '编辑权限'], title: '成员与角色', fields: ['成员账号', '成员角色']},
  {steps: ['成员与角色', '邀请成员'], title: '邀请空间成员', fields: ['搜索可邀请成员', '选择空间成员', '成员角色']},
])('$steps 使用居中弹窗，表单正文独立滚动并保留底部操作', async ({steps, title, fields}) => {
  const http = vi.fn();
  vi.stubGlobal('fetch', http);
  client.setQueryData<Record<string, unknown>>(['studio-contexts'], data => ({...data, platformAdmin: true}));
  client.setQueryData(['tenant-workspaces', 'tenant'], {items: [{id: 'space', name: '订单项目', tenantId: 'tenant'}]});
  const member = {userId: 'member', phone: '13900000001', displayName: '测试成员', role: 'member', enabled: true};
  for (const scope of [null, 'space']) client.setQueryData(['tenant-members', 'tenant', scope], {items: [member]});
  client.setQueryData(['tenant-workspace-candidates', 'tenant', 'space'], {items: []});
  await mount(<TenantWorkspace/>);
  for (const step of steps) await click(step);

  const dialog = document.querySelector<HTMLElement>('[role="dialog"].tenant-editor-dialog')!;
  expect(dialog.dataset.presentation).toBe('dialog');
  expect(document.getElementById(dialog.getAttribute('aria-labelledby')!)?.textContent).toBe(title);
  const form = dialog.querySelector('form')!;
  const fieldset = form.querySelector('.tenant-editor-body fieldset')!;
  expect(fieldset).not.toBeNull();
  expect([...fieldset.querySelectorAll('[aria-label]')].map(field => field.getAttribute('aria-label'))).toEqual(fields);
  if (title === '修改空间名称') expect(fieldset.querySelector('input')?.value).toBe('订单项目');
  if (title === '成员与角色') {
    expect(fieldset.querySelector('input')?.value).toBe('测试成员 · 13900000001');
    expect(fieldset.querySelector<HTMLInputElement>('input[type="checkbox"]')?.checked).toBe(true);
  }
  const actions = form.querySelector('.dialog-actions')!;
  expect(actions.closest('.tenant-editor-body')).toBeNull();
  expect(actions.querySelector('[type="submit"]')?.textContent).toBe('保存');
  expect(actions.querySelector('[type="button"]')?.textContent).toBe('取消');
  await act(async () => dialog.querySelector<HTMLButtonElement>('[aria-label="关闭租户管理弹窗"]')!.click());
  expect(document.querySelector('[role="dialog"]')).toBeNull();
  expect(http).not.toHaveBeenCalled();
});

it('租户或空间读取失败不显示未归属、空空间和权限说明，重试成功才显示空态', async () => {
  const contexts = client.getQueryData(['studio-contexts']);
  client.clear();
  const http = vi.fn<typeof fetch>()
    .mockResolvedValueOnce(Response.json({}, {status: 503}))
    .mockResolvedValueOnce(Response.json(contexts))
    .mockResolvedValueOnce(Response.json({}, {status: 503}))
    .mockResolvedValueOnce(Response.json({items: []}));
  vi.stubGlobal('fetch', http);
  await mount(<TenantWorkspace/>);
  for (const count of [1, 3]) {
    await vi.waitFor(async () => {
      await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });
      expect(http).toHaveBeenCalledTimes(count);
      expect(host.querySelectorAll('.studio-directory-scroll > .studio-query-error')).toHaveLength(1);
    });
    expect(host.textContent).not.toMatch(/租户归属待配置|尚未完成租户归属|暂无项目空间|凭据和历史记录不会自动共享/);
    await click('重新加载');
  }
  await vi.waitFor(async () => {
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });
    expect(host.textContent).toContain('暂无项目空间');
  });
  expect(host.querySelector('.studio-query-error')).toBeNull();
  expect(http.mock.calls.map(([url]) => url)).toEqual(['/api/me/contexts', '/api/me/contexts',
    '/api/tenants/tenant/workspaces', '/api/tenants/tenant/workspaces']);
});

it.each(['appearance', 'local'])('已移除的 %s 入口返回基本设置', async tab => {
  client.setQueryData(['actor'], {userId: 'test', workspaceId: 'space'});
  client.setQueryData(['studio-contexts', 'test', 'space'], {currentWorkspaceId: 'space', platformAdmin: false});
  client.setQueryData(['me', 'test', 'space'], {displayName: '测试账号', workspace: {name: '测试空间'}});
  await mount(<StudioSettings selectedTab={tab}/>);
  expect(host.textContent).toContain('个人资料');
  expect(host.textContent).not.toMatch(/显示与动效|本地偏好|导出 JSON|列表密度|恢复界面默认值/);
  expect(host.querySelector('[aria-pressed="true"]')?.textContent).toBe('基本设置');
});

it('切换账号后不能沿用上个账号的权限和资料，身份缺失时不发起设置请求', async () => {
  const http = vi.fn<typeof fetch>().mockImplementation(() => new Promise(() => {}));
  vi.stubGlobal('fetch', http);
  client.setQueryData(['actor'], {userId: 'other', workspaceId: 'space'});
  client.setQueryData(['me'], {displayName: '上个账号', workspace: {name: '旧空间'}});
  client.setQueryData(['studio-contexts'], {platformAdmin: true, currentWorkspaceId: 'space'});
  await mount(<StudioSettings selectedTab="profile"/>);
  expect(host.textContent).not.toContain('上个账号');
  expect(host.textContent).not.toContain('内置智能体');
  await act(async () => {client.setQueryData(['actor'], null);});
  http.mockClear();
  await mount(<StudioSettings selectedTab="api-keys"/>);
  expect(http).not.toHaveBeenCalled();
  expect(host.textContent).not.toContain('创建 API Key');
});
