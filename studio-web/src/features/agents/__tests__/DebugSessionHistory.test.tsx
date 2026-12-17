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
const list = (items: unknown[], page = 1, total = items.length) => Response.json({ items, page, pageSize: 10, total });
const request = vi.fn<typeof fetch>();
const writeText = vi.fn(async (_value: string) => {});
const callbacks = { onSelect: vi.fn(), onDeleted: vi.fn(), onClose: vi.fn() };
let root: Root;
let container: HTMLDivElement;
let client: QueryClient;
function render(applicationId = 'app', disabled = false) {
  return act(async () => root.render(<QueryClientProvider client={client}>
    <DebugSessionHistory applicationId={applicationId} sessionId="session-1" disabled={disabled} {...callbacks}/>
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
  request.mockResolvedValueOnce(list([first], 1, 11)).mockResolvedValueOnce(list([second], 2, 11));
  await render();
  await waitForText(first.title);
  expect(request.mock.calls[0][0]).toBe(base + '?page=1&pageSize=10');
  expect(rows()[0].querySelector('[aria-current=true]')?.textContent).toContain(first.title);
  await click(button('复制 Trace ID'));
  expect(writeText).toHaveBeenCalledWith(first.traceId);
  expect(callbacks.onSelect).not.toHaveBeenCalled();
  await click(button('下一页'));
  await waitForText(second.title);
  expect(request.mock.calls[1][0]).toBe(base + '?page=2&pageSize=10');
  expect(button('下一页').disabled).toBe(true);
  expect(button('复制 Trace ID').disabled).toBe(true);
  await click(button('打开会话 ' + second.title));
  expect(callbacks.onSelect).toHaveBeenCalledWith(second.sessionId, second.lastRunId);
  expect(writeText).toHaveBeenCalledTimes(1);
  await click(button('收起历史会话'));
  expect(callbacks.onClose).toHaveBeenCalledOnce();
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

it('删除必须确认，成功后更新分页并回退已清空的末页', async () => {
  request.mockResolvedValueOnce(list([first], 1, 11))
    .mockResolvedValueOnce(list([second], 2, 11))
    .mockResolvedValueOnce(Response.json({ deleted: true, sessionId: second.sessionId }))
    .mockResolvedValueOnce(list([first], 1, 10));
  await render();
  await waitForText(first.title);
  await click(button('下一页'));
  await waitForText(second.title);
  await click(button('删除会话'));
  await click(button('取消'));
  expect(request).toHaveBeenCalledTimes(2);
  await click(button('删除会话'));
  await click(button('确认删除'));
  await waitForText(first.title);
  expect(request.mock.calls[2][0]).toBe(base + '/session-2');
  expect(request.mock.calls[2][1]?.method).toBe('DELETE');
  expect(request.mock.calls[3][0]).toBe(base + '?page=1&pageSize=10');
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
