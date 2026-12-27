// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { SkillWorkspaceSummary } from '@agent-studio/contracts/skill-workspace';
import { defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { SkillsPage } from '../SkillsPage';

const skill: SkillWorkspaceSummary = {
  id: '11111111-1111-4111-8111-111111111111', name: '订单归档', description: '按月归档',
  status: 'modified', scope: 'personal', canEdit: true, createdAt: '2026-12-22T08:00:00Z',
  draftRevision: '9007199254740997', publishedRevision: '3',
};
const response = (items: SkillWorkspaceSummary[], page = 1) => Response.json({
  items, page, pageSize: defaultPageSize, total: (page - 1) * defaultPageSize + items.length,
  limits: {maxFiles: 128, maxFileBytes: 1048576, maxTotalBytes: 2097152, maxImportBytes: 3200000},
});
const request = vi.fn<typeof fetch>();
let host: HTMLDivElement;
let root: Root;
let client: QueryClient;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', request);
  client = new QueryClient({defaultOptions: {queries: {retry: false, gcTime: 0}}});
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

async function waitForUpdate(check: () => void) {
  await vi.waitFor(async () => {
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });
    check();
  });
}

async function mount(path = '/skills') {
  history.replaceState(null, '', path);
  await act(async () => root.render(<QueryClientProvider client={client}><SkillsPage/></QueryClientProvider>));
  await waitForUpdate(() => expect(host.textContent).toContain(skill.name));
}

function button(label: string, parent: Element = host) {
  const target = [...parent.querySelectorAll('button')].find(node =>
    node.getAttribute('aria-label') === label || node.textContent?.trim() === label);
  if (!target) throw new Error('找不到按钮 ' + label);
  return target;
}

async function remove(action: '取消' | '确认删除') {
  await act(async () => button('删除 Skill · ' + skill.name).click());
  const dialog = document.querySelector('[role="dialog"]')!;
  expect(dialog.textContent).toContain(skill.name);
  expect(request).toHaveBeenCalledTimes(1);
  await act(async () => button(action, dialog).click());
}

it('用创建时间替代个人资源，仅可编辑的卡片在查看详情左侧提供删除入口', async () => {
  const readOnly = {...skill, id: '22222222-2222-4222-8222-222222222222', name: '订单整理', canEdit: false};
  request.mockResolvedValueOnce(response([skill, readOnly]));
  await mount();
  expect(host.textContent).not.toContain('个人资源');
  const [editable, shared] = host.querySelectorAll('article');
  const time = editable.querySelector('time[datetime]');
  expect(time?.getAttribute('datetime')).toBe(skill.createdAt);
  expect(time?.textContent).toMatch(/\d/);
  const footer = editable.querySelector('footer')!;
  expect(footer.firstElementChild).toBe(time);
  const actions = [...footer.querySelectorAll('button')];
  expect(actions).toEqual([button('删除 Skill · ' + skill.name, footer), button('查看详情', footer)]);
  expect(actions[0].nextElementSibling).toBe(actions[1]);
  expect(shared.querySelector('[aria-label^="删除 Skill"]')).toBeNull();
  expect(button('查看详情', shared).disabled).toBe(false);
});

it('取消删除只关闭弹窗，保留卡片、不打开详情或发起额外请求', async () => {
  request.mockResolvedValueOnce(response([skill]));
  await mount();
  await remove('取消');
  expect(document.querySelector('[role="dialog"]')).toBeNull();
  expect(host.textContent).toContain(skill.name);
  expect(location.search).toBe('');
  expect(request).toHaveBeenCalledTimes(1);
});

it('确认后按草稿和发布版本发起一次幂等删除，成功后刷新列表', async () => {
  request.mockResolvedValueOnce(response([skill])).mockResolvedValueOnce(Response.json({ok: true}))
    .mockResolvedValueOnce(response([]));
  await mount();
  await remove('确认删除');
  await waitForUpdate(() => expect(host.textContent).toContain('暂无 Skills'));
  expect(document.querySelector('[role="dialog"]')).toBeNull();
  expect(request).toHaveBeenCalledTimes(3);
  const [url, init] = request.mock.calls[1];
  expect(url).toBe('/api/skill-workspaces/' + skill.id);
  expect(init?.method).toBe('DELETE');
  const headers = new Headers(init?.headers);
  expect(headers.get('If-Match')).toBe('"9007199254740997:3"');
  expect(headers.get('Idempotency-Key')).toBeTruthy();
  expect(request.mock.calls[2][0]).toBe(request.mock.calls[0][0]);
});

it('Skill 仍被引用时提示原因，隐藏错误码并保留原卡片', async () => {
  request.mockResolvedValueOnce(response([skill]))
    .mockResolvedValueOnce(Response.json({code: 'SKILL_IN_USE'}, {status: 409}));
  await mount();
  await remove('确认删除');
  await waitForUpdate(() => expect(document.querySelector('[role="alert"]')?.textContent).toContain('引用'));
  expect(document.body.textContent).not.toContain('SKILL_IN_USE');
  expect(button('确认删除', document.body).disabled).toBe(true);
  expect(host.querySelector('article')?.textContent).toContain(skill.name);
  expect(request).toHaveBeenCalledTimes(2);
});

it('版本冲突后禁止用过期版本再次删除，关闭弹窗时刷新列表', async () => {
  const latest = {...skill, name: '最新订单归档', draftRevision: '9007199254740998'};
  request.mockResolvedValueOnce(response([skill]))
    .mockResolvedValueOnce(Response.json({code: 'RESOURCE_VERSION_CONFLICT'}, {status: 409}))
    .mockResolvedValueOnce(response([latest]));
  await mount();
  await remove('确认删除');
  await waitForUpdate(() => expect(document.querySelector('[role="alert"]')?.textContent).toContain('重新核对'));
  expect(button('确认删除', document.body).disabled).toBe(true);
  expect(request).toHaveBeenCalledTimes(2);
  await act(async () => button('取消', document.body).click());
  await waitForUpdate(() => expect(host.textContent).toContain(latest.name));
  expect(request.mock.calls[2][0]).toBe(request.mock.calls[0][0]);
});

it('缺少成功回执时保留卡片且不自动重发，手动重试沿用原幂等键', async () => {
  request.mockResolvedValueOnce(response([skill])).mockResolvedValueOnce(Response.json({}))
    .mockResolvedValueOnce(Response.json({ok: true})).mockResolvedValueOnce(response([]));
  await mount();
  await remove('确认删除');
  await waitForUpdate(() => expect(document.querySelector('[role="alert"]')?.textContent).toContain('未确认'));
  expect(host.querySelector('article')?.textContent).toContain(skill.name);
  expect(request).toHaveBeenCalledTimes(2);
  await act(async () => button('确认删除', document.body).click());
  await waitForUpdate(() => expect(host.textContent).toContain('暂无 Skills'));
  const keys = request.mock.calls.filter(([, init]) => init?.method === 'DELETE')
    .map(([, init]) => new Headers(init?.headers).get('Idempotency-Key'));
  expect(keys[0]).toBeTruthy();
  expect(keys).toEqual([keys[0], keys[0]]);
});

it('删除末页唯一一项后回到上一页，保留搜索条件', async () => {
  const previous = {...skill, id: '33333333-3333-4333-8333-333333333333', name: '订单查询'};
  request.mockResolvedValueOnce(response([skill], 2)).mockResolvedValueOnce(Response.json({ok: true}))
    .mockResolvedValueOnce(response([previous]));
  await mount('/skills?page=2&search=订单');
  await remove('确认删除');
  await waitForUpdate(() => expect(host.textContent).toContain(previous.name));
  const query = new URLSearchParams(location.search);
  expect(query.get('page') ?? '1').toBe('1');
  expect(query.get('search')).toBe('订单');
  expect(request).toHaveBeenCalledTimes(3);
  const params = new URL(String(request.mock.calls[2][0]), location.href).searchParams;
  expect(Object.fromEntries(params)).toMatchObject({page: '1', search: '订单'});
  expect(host.textContent).not.toContain(skill.name);
});
