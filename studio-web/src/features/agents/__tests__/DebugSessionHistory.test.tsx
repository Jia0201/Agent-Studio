// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { DebugSessionHistory } from '../components/DebugSessionHistory';

const base = '/api/agent-applications/app/sessions';
const first = {
  sessionId: 'session-1', title: '核对销售数据', lastRunId: 'run-1',
  traceId: '784511a0feed42478d08636cedbade01', canDelete: true,
  createdAt: '2026-12-16T08:00:00Z', updatedAt: '2026-12-16T10:00:00Z',
};
const second = { ...first, sessionId: 'session-2', title: '汇总订单', lastRunId: 'run-2', traceId: null };
const pending = {
  ...first, title: '未命名会话', summaryPending: true, lastRunId: null, traceId: null,
  canDelete: false, deleteBlockedReason: 'SESSION_STATE_UNKNOWN',
};
const list = (items: unknown[], page = 1, total = items.length, pageSize = 12) =>
  Response.json({ items, page, pageSize, total });
const request = vi.fn<typeof fetch>();
const writeText = vi.fn(async (_value: string) => {});
const callbacks = { onSelect: vi.fn(), onDeleted: vi.fn(), onClose: vi.fn() };
let root: Root;
let container: HTMLDivElement;
let client: QueryClient;
function render(applicationId = 'app', disabled = false, deploymentId?: string) {
  return act(async () => root.render(<QueryClientProvider client={client}>
    <DebugSessionHistory applicationId={applicationId} deploymentId={deploymentId} sessionId="session-1" disabled={disabled} {...callbacks}/>
  </QueryClientProvider>));
}
const button = (name: string, parent: ParentNode = document) =>
  [...parent.querySelectorAll('button')].find(el => (el.ariaLabel || el.textContent) === name)!;
const click = (node: HTMLButtonElement) => act(async () => node.click());
const rows = () => container.querySelectorAll('li');
async function waitForText(value: string) {
  await act(async () => { await vi.waitFor(() => expect(document.body.textContent).toContain(value)); });
}
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.stubGlobal('fetch', request);
  vi.stubGlobal('navigator', { clipboard: { writeText } });
  container = document.createElement('div');
  document.body.append(container);
  root = createRoot(container);
  client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } });
  client.setQueryData(['actor'], { workspaceId: 'space', userId: 'user', role: 'member' });
});
afterEach(() => {
  act(() => root.unmount());
  container.remove();
  client.clear();
  vi.unstubAllGlobals();
  vi.resetAllMocks();
});

it('按页请求，选中指定会话的最后一轮，仅复制明确返回的 Trace ID', async () => {
  request.mockResolvedValueOnce(list([first], 1, 13)).mockResolvedValueOnce(list([second], 2, 13));
  await render();
  await waitForText(first.title);
  expect(request.mock.calls[0][0]).toBe(base + '?page=1&pageSize=12');
  expect(rows()[0].querySelector('[aria-current=true]')?.textContent).toContain(first.title);
  await click(button('复制 Trace ID'));
  expect(writeText).toHaveBeenCalledWith(first.traceId);
  expect(callbacks.onSelect).not.toHaveBeenCalled();
  await click(button('下一页'));
  await waitForText(second.title);
  expect(request.mock.calls[1][0]).toBe(base + '?page=2&pageSize=12');
  expect(button('下一页').disabled).toBe(true);
  expect(button('复制 Trace ID').disabled).toBe(true);
  await click(button('打开会话 ' + second.title));
  expect(callbacks.onSelect).toHaveBeenCalledWith(second.sessionId, second.lastRunId);
  expect(writeText).toHaveBeenCalledTimes(1);
  await click(button('收起历史会话'));
  expect(callbacks.onClose).toHaveBeenCalledOnce();
});

it('调整历史会话每页数量后保留部署范围，重新请求第一页并隔离分页缓存', async () => {
  request.mockResolvedValueOnce(list([first], 1, 13)).mockResolvedValueOnce(list([second], 2, 13))
    .mockResolvedValueOnce(list([first, second], 1, 13, 48));
  await render('app', false, 'deploy-1');
  await waitForText(first.title);
  await click(button('下一页'));
  await waitForText(second.title);
  await click(button('每页数量'));
  await click(button('每页 48 项', document.querySelector('[role="listbox"]')!));
  await waitForText('1 / 1');
  expect(rows()).toHaveLength(2);
  expect(request.mock.calls[2][0]).toBe(base + '?page=1&pageSize=48&deploymentId=deploy-1');
});

it('运行中、结果未知和提交期间均不允许删除', async () => {
  request.mockResolvedValueOnce(list([
    { ...first, canDelete: false, deleteBlockedReason: 'SESSION_ACTIVE' },
    { ...second, canDelete: false, deleteBlockedReason: 'SESSION_STATE_UNKNOWN' },
    { ...first, sessionId: 'session-3', title: '可删除的对话' },
  ]));
  await render();
  await waitForText('可删除的对话');
  expect(button('删除会话', rows()[0]).disabled).toBe(true);
  expect(button('删除会话', rows()[1]).disabled).toBe(true);
  expect(button('删除会话', rows()[2]).disabled).toBe(false);
  await render('app', true);
  expect(button('删除会话', rows()[2]).disabled).toBe(true);
  expect(request).toHaveBeenCalledTimes(1);
});

it('旧记录有可区分的标题，打开直接选中，复制只核实选中项一次并复用摘要', async () => {
  let finish!: (value: Response) => void;
  request.mockResolvedValueOnce(list([pending, { ...pending, sessionId: second.sessionId }]))
    .mockReturnValueOnce(new Promise<Response>(resolve => { finish = resolve; }));
  await render();
  await waitForText('共 2 项');
  const titles = [...rows()].map(row => row.querySelector('button')!.title);
  expect(titles[0]).toMatch(/会话 \d+:\d+:\d+/);
  expect(titles[0]).not.toEqual(titles[1]);
  await click(button('打开会话 ' + titles[0]));
  expect(callbacks.onSelect).toHaveBeenCalledWith(first.sessionId, null);
  expect(request).toHaveBeenCalledOnce();
  const copy = button('复制 Trace ID', rows()[0]);
  await click(copy);
  await click(copy);
  expect(request).toHaveBeenCalledTimes(2);
  expect(request.mock.calls[1][0]).toBe(base + '/session-1');
  expect(writeText).not.toHaveBeenCalled();
  writeText.mockRejectedValueOnce(new Error('clipboard blocked'));
  await act(async () => finish(Response.json(first)));
  await waitForText('请手动复制 Trace ID');
  expect(rows()[0].querySelector('input')!.value).toBe(first.traceId);
  expect(rows()[0].textContent).toContain(first.title);
  expect(rows()[1].textContent).toContain(titles[1]);
  await click(copy);
  expect(writeText).toHaveBeenLastCalledWith(first.traceId);
  await click(button('删除会话', rows()[0]));
  await waitForText('确认删除');
  expect(request).toHaveBeenCalledTimes(2);
});

it('广场核实会话与确认删除都限定同一部署，确认前仅查询一次', async () => {
  request.mockResolvedValueOnce(list([{ ...pending, title: first.title, deleteBlockedReason: 'SESSION_ACTIVE' }]))
    .mockResolvedValueOnce(Response.json(first))
    .mockResolvedValueOnce(Response.json({ deleted: true, sessionId: first.sessionId }))
    .mockResolvedValueOnce(list([]));
  await render('app', false, 'deploy-1');
  await waitForText(first.title);
  await click(button('删除会话'));
  await waitForText('确认删除');
  expect(document.querySelector('[role=dialog]')!.textContent).toContain(first.title);
  expect(request.mock.calls.map(call => call[0])).toEqual([
    base + '?page=1&pageSize=12&deploymentId=deploy-1', base + '/session-1?deploymentId=deploy-1',
  ]);
  expect(request.mock.calls[1][1]?.method ?? 'GET').toBe('GET');
  await click(button('确认删除'));
  await waitForText('暂无历史会话');
  expect(request.mock.calls[2][0]).toBe(base + '/session-1?deploymentId=deploy-1');
  expect(request.mock.calls[2][1]?.method).toBe('DELETE');
  expect(callbacks.onDeleted).toHaveBeenCalledWith(first.sessionId);
});

it('仅复制本次核实的 Trace ID，旧摘要的值不能替代未采集的结果', async () => {
  request.mockResolvedValueOnce(list([{ ...pending, lastRunId: first.lastRunId, traceId: first.traceId }]))
    .mockResolvedValueOnce(Response.json({ ...first, traceId: null }));
  await render();
  await waitForText('共 1 项');
  await click(button('复制 Trace ID'));
  await waitForText('最近一轮尚未采集到 Trace ID');
  await waitForText(first.title);
  expect(button('复制 Trace ID').disabled).toBe(true);
  expect(writeText).not.toHaveBeenCalled();
  expect(request).toHaveBeenCalledTimes(2);
});

it.each([401, 403, 404])('单条会话读取被拒绝 %i 时终止当前操作，不自动重试', async status => {
  request.mockResolvedValueOnce(list([pending])).mockResolvedValueOnce(Response.json({ code: 'DENIED' }, { status }));
  await render();
  await waitForText('共 1 项');
  await click(button('复制 Trace ID'));
  await waitForText(status === 401 ? '登录已过期' : '会话已不存在或你无权访问');
  expect(button('删除会话').disabled).toBe(true);
  expect(button('复制 Trace ID').disabled).toBe(true);
  expect(writeText).not.toHaveBeenCalled();
  expect(request).toHaveBeenCalledTimes(2);
});

it.each([
  [pending, '尚未取得完整记录'],
  [{ ...first, canDelete: false, deleteBlockedReason: 'SESSION_ACTIVE' }, '会话运行中'],
  [second, '未能读取会话信息'],
  [{ ...first, agentId: 'other' }, '未能读取会话信息'],
] as const)('不可确认删除资格时不显示确认弹窗，情况 %#', async (summary, message) => {
  request.mockResolvedValueOnce(list([pending])).mockResolvedValueOnce(Response.json(summary));
  await render();
  await waitForText('共 1 项');
  await click(button('删除会话'));
  await waitForText(message);
  expect(document.querySelector('[role=dialog]')).toBeNull();
  expect(request).toHaveBeenCalledTimes(2);
});

it('换空间后忽略旧会话迟到的摘要，禁止复制', async () => {
  let finish!: (value: Response) => void;
  request.mockResolvedValueOnce(list([pending]))
    .mockReturnValueOnce(new Promise<Response>(resolve => { finish = resolve; }))
    .mockResolvedValueOnce(list([]));
  await render();
  await waitForText('共 1 项');
  await click(button('复制 Trace ID'));
  client.setQueryData(['actor'], { workspaceId: 'other', userId: 'user', role: 'member' });
  await render();
  await waitForText('暂无历史会话');
  await act(async () => finish(Response.json(first)));
  expect(request.mock.calls[1][1]?.signal?.aborted).toBe(true);
  expect(writeText).not.toHaveBeenCalled();
  expect(document.body.textContent).not.toContain(first.title);
});

it('删除必须确认，成功后更新分页并回退已清空的末页', async () => {
  request.mockResolvedValueOnce(list([first], 1, 13))
    .mockResolvedValueOnce(list([second], 2, 13))
    .mockResolvedValueOnce(Response.json({ deleted: true, sessionId: second.sessionId }))
    .mockResolvedValueOnce(list([first], 1, 12));
  await render();
  await waitForText(first.title);
  await click(button('下一页'));
  await waitForText(second.title);
  await click(button('删除会话'));
  await click(button('取消'));
  expect(request).toHaveBeenCalledTimes(2);
  await click(button('删除会话'));
  await click(button('确认删除'));
  // The cached first page has the same title but the old total while it refetches.
  await waitForText('共 12 项');
  await waitForText(first.title);
  expect(request.mock.calls[2][0]).toBe(base + '/session-2');
  expect(request.mock.calls[2][1]?.method).toBe('DELETE');
  expect(request.mock.calls[3][0]).toBe(base + '?page=1&pageSize=12');
  expect(callbacks.onDeleted).toHaveBeenCalledWith(second.sessionId);
  expect(button('上一页').disabled).toBe(true);
  expect(button('下一页').disabled).toBe(true);
});

it('删除请求断线不重放，手动刷新后核实历史会话', async () => {
  request.mockResolvedValueOnce(list([first])).mockRejectedValueOnce(new TypeError('network failure'))
    .mockResolvedValueOnce(list([]));
  await render();
  await waitForText(first.title);
  await click(button('删除会话'));
  await click(button('确认删除'));
  await waitForText('删除结果未确认');
  expect(callbacks.onDeleted).not.toHaveBeenCalled();
  await click(button('重新读取'));
  await waitForText('暂无历史会话');
  expect(request.mock.calls.filter(([, init]) => init?.method === 'DELETE')).toHaveLength(1);
});

it('读取失败可重新加载，改变空间后旧会话与待确认操作不可见', async () => {
  request.mockResolvedValueOnce(Response.json({ message: 'INTERNAL_ERROR' }, { status: 503 }))
    .mockResolvedValueOnce(list([first])).mockResolvedValueOnce(list([]));
  await render();
  await waitForText('读取历史会话失败');
  expect(container.textContent).not.toContain('INTERNAL_ERROR');
  await click(button('重新读取'));
  await waitForText(first.title);
  await click(button('删除会话'));
  client.setQueryData(['actor'], { workspaceId: 'other', userId: 'user', role: 'member' });
  await render();
  await waitForText('暂无历史会话');
  expect(document.body.textContent).not.toContain(first.title);
  expect(document.querySelector('[role=dialog]')).toBeNull();
  expect(request).toHaveBeenCalledTimes(3);
});
