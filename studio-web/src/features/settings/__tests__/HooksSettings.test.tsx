// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { StudioSettings } from '../StudioSettings';

const path = '/api/settings/hooks/context-compaction';
const initial = { enabled: false, revision: 0, records: [] };
const record = {
  id: 'entry-1', sessionId: 'session-1', runId: 'run-1', runtime: 'pi', status: 'running',
  triggeredAt: '2026-12-22T12:30:00Z', finishedAt: null,
};
const active = { enabled: true, revision: 1, records: [record] };
let root: Root;
let host: HTMLDivElement;
let client: QueryClient;
const http = vi.fn<(path: string, init?: RequestInit) => Promise<Response>>();
const toggle = () => host.querySelector<HTMLButtonElement>('[role="switch"][aria-label="对话压缩"]');
const button = (label: string) => [...host.querySelectorAll('button')].find(b => b.textContent?.trim() === label);

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', http);
  history.replaceState(null, '', '/settings?tab=hooks');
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

async function flush(action?: () => void) {
  await act(async () => {
    action?.();
    await new Promise(resolve => setTimeout(resolve, 10));
  });
}

async function mount() {
  await flush(() => root.render(<QueryClientProvider client={client}>
    <StudioSettings/>
  </QueryClientProvider>));
  await flush();
}

function pendingResponse() {
  let resolve!: (response: Response) => void;
  const result = new Promise<Response>(done => { resolve = done; });
  return { resolve, result };
}

it('工作空间管理员没有平台权限时看不到钩子，深链也不会读取配置', async () => {
  client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: false, currentWorkspaceId: 'space-a' });
  await mount();
  expect(button('Hooks 钩子')).toBeUndefined();
  expect(toggle()).toBeNull();
  expect(host.textContent).toContain('个人资料');
  expect(http).not.toHaveBeenCalled();
});

it('从执行底座旁打开钩子，先读取设置，等待服务器确认后再更新开关和记录', async () => {
  history.replaceState(null, '', '/settings');
  const saving = pendingResponse();
  http.mockResolvedValueOnce(Response.json(initial)).mockReturnValueOnce(saving.result)
    .mockResolvedValueOnce(Response.json({ ...initial, revision: 2 }));
  await mount();
  expect(button('执行底座')?.nextElementSibling).toBe(button('Hooks 钩子'));
  expect(http).not.toHaveBeenCalled();
  await flush(() => button('Hooks 钩子')!.click());
  await flush();
  expect(http.mock.calls[0][0]).toBe(path);
  expect(host.textContent).toContain('暂无触发记录');
  expect(host.querySelectorAll('[role="switch"]')).toHaveLength(1);
  await flush(() => toggle()!.click());
  expect(toggle()?.disabled).toBe(true);
  expect(toggle()?.getAttribute('aria-checked')).toBe('false');
  expect(button('刷新')).toBeUndefined();
  expect(http.mock.calls[1]).toEqual([path, expect.objectContaining({
    method: 'PUT', body: JSON.stringify({ enabled: true, revision: 0 }),
  })]);
  await flush(() => saving.resolve(Response.json(active)));
  expect(toggle()?.getAttribute('aria-checked')).toBe('true');
  expect(host.textContent).toContain('session-1');
  expect(host.textContent).toContain('进行中');
  await flush(() => toggle()!.click());
  expect(JSON.parse(http.mock.calls[2][1]!.body as string)).toEqual({ enabled: false, revision: 1 });
  expect(toggle()?.getAttribute('aria-checked')).toBe('false');
  expect(host.textContent).toContain('暂无触发记录');
});

it('刷新显示服务器返回的底座、会话、运行和结束状态，平台权限被撤销后隐藏旧数据', async () => {
  const finishedAt = '2026-12-22T12:31:00.123Z';
  http.mockResolvedValueOnce(Response.json(initial)).mockResolvedValueOnce(Response.json({ ...active, records: [
    { ...record, runtime: 'google-adk', status: 'succeeded', finishedAt },
    { ...record, id: 'entry-2', runtime: 'agentscope', status: 'failed', finishedAt },
    { ...record, id: 'entry-3', status: 'cancelled', finishedAt },
  ] }));
  await mount();
  expect(host.querySelector('[aria-label="刷新"]')).toBeNull();
  await flush(() => { void client.invalidateQueries({queryKey: ['settings', 'context-compaction']}); });
  const rows = host.querySelectorAll('tbody tr');
  expect(rows).toHaveLength(3);
  expect(rows[0].querySelector('time')?.dateTime).toBe(record.triggeredAt);
  expect(rows[0].textContent).toContain('Google ADKsession-1run-1成功');
  expect(rows[1].textContent).toContain('AgentScope');
  expect(rows[1].textContent).toContain('失败');
  expect(rows[2].textContent).toContain('已取消');
  await flush(() => client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: false, currentWorkspaceId: 'space-a' }));
  expect(button('Hooks 钩子')).toBeUndefined();
  expect(toggle()).toBeNull();
  expect(host.textContent).not.toContain('session-1');
});

it.each(['读取', '修改'])('%s返回 403 时不再展示旧开关或旧记录', async action => {
  http.mockResolvedValueOnce(Response.json(active))
    .mockResolvedValueOnce(Response.json({ error: 'PLATFORM_ADMIN_REQUIRED' }, { status: 403 }));
  await mount();
  await flush(() => {
    if (action === '读取') void client.invalidateQueries({queryKey: ['settings', 'context-compaction']});
    else toggle()!.click();
  });
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('平台管理员');
  expect(toggle()).toBeNull();
  expect(host.textContent).not.toContain('session-1');
  expect(http).toHaveBeenCalledTimes(2);
});

it.each([
  [409, 'HOOK_REVISION_CONFLICT', '其他管理员'],
  [400, 'HOOK_CONFIG_INVALID', '配置无效'],
  [503, 'HOOK_STORAGE_UNAVAILABLE', '钩子配置'],
  [503, 'HOOK_RUNTIME_UNAVAILABLE', '运行服务'],
])('写入遇到 %i %s 时只允许重新读取状态，不重放修改', async (status, code, message) => {
  http.mockResolvedValueOnce(Response.json(initial))
    .mockResolvedValueOnce(Response.json({ error: code }, { status }))
    .mockResolvedValueOnce(Response.json(active));
  await mount();
  await flush(() => toggle()!.click());
  expect(host.querySelector('[role="alert"]')?.textContent).toContain(message);
  expect(http).toHaveBeenCalledTimes(2);
  await flush(() => button('重新加载')!.click());
  await flush();
  expect(http.mock.calls.map(([, init]) => init?.method ?? 'GET')).toEqual(['GET', 'PUT', 'GET']);
  expect(toggle()?.getAttribute('aria-checked')).toBe('true');
});

it('无效记录不展示，未递增版本的修改回执不能当作成功', async () => {
  http.mockResolvedValueOnce(Response.json({ ...active, records: [{ ...record, status: 'succeeded' }] }))
    .mockResolvedValueOnce(Response.json(initial)).mockResolvedValueOnce(Response.json({ ...active, revision: 0 }));
  await mount();
  expect(toggle()).toBeNull();
  expect(host.textContent).not.toContain('session-1');
  await flush(() => button('重新加载')!.click());
  await flush();
  await flush(() => toggle()!.click());
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('尚未确认');
  expect(toggle()).toBeNull();
});

it('切换工作空间时，前一空间迟到的写入回执不会覆盖新设置', async () => {
  const saving = pendingResponse();
  http.mockResolvedValueOnce(Response.json(initial)).mockReturnValueOnce(saving.result)
    .mockResolvedValueOnce(Response.json({ ...initial, revision: 8 }));
  await mount();
  await flush(() => toggle()!.click());
  await flush(() => client.setQueryData(['studio-contexts', 'admin', 'space-a'], { platformAdmin: true, currentWorkspaceId: 'space-b' }));
  await flush();
  await flush(() => saving.resolve(Response.json(active)));
  expect(toggle()?.getAttribute('aria-checked')).toBe('false');
  expect(host.textContent).not.toContain('session-1');
  expect(http).toHaveBeenCalledTimes(3);
});
