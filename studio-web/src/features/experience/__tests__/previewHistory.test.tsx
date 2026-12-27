// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { previewSession, previewSessions } from '../api/experienceApi';
import { usePreviewHistory, type PreviewHistory } from '../hooks/usePreviewHistory';

const { previewQuery, previewPage, previewRun } = JSON.parse(
  readFileSync('../studio-contracts/fixtures/experience-directory-v1.json', 'utf8')
);
const id = '11111111-1111-4111-8111-111111111111';
const first = previewQuery.valid[0];
let host: HTMLDivElement;
let root: Root;
let client: QueryClient;
let history: PreviewHistory;
const fetch = vi.fn<(path: string, init: RequestInit) => Promise<Response>>();

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', fetch.mockReset());
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
  host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
});
afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

it('共用预览契约，拒绝错页、缺少总数和错误会话标识', async () => {
  const signal = new AbortController().signal;
  const page = previewPage.valid[0];
  fetch.mockResolvedValueOnce(Response.json(page));
  expect(await previewSessions(id, page, signal)).toEqual(page);
  expect(fetch.mock.calls[0][0]).toBe('/api/studio/experiences/' + id + '/preview/sessions?page=2&pageSize=12');
  for (const invalid of [page, ...previewPage.invalid]) {
    fetch.mockResolvedValueOnce(Response.json(invalid));
    await expect(previewSessions(id, first, signal)).rejects.toThrow();
  }
});

it('只读取对应会话的有效执行记录，旧记录缺少 Trace ID 时保持为空', async () => {
  const signal = new AbortController().signal;
  const sessionId = previewRun.valid[0].sessionId;
  const request = (run: unknown) => {
    fetch.mockResolvedValueOnce(Response.json({sessionId, presentation: {document: {}}, runs: [run]}));
    return previewSession(id, sessionId, signal);
  };
  for (const run of previewRun.valid) expect((await request(run)).runs[0].traceId).toBe(run.traceId);
  for (const invalid of [...previewRun.invalid, { ...previewRun.valid[0], sessionId: id }]) {
    await expect(request(invalid)).rejects.toThrow();
  }
});

function TestPanel() {
  history = usePreviewHistory(id, true, false).history;
  return <div>{history.items.map(item => item.sessionId)}</div>;
}
async function update(action: () => void) {
  await act(async () => { action(); });
  await act(async () => { await vi.advanceTimersByTimeAsync(15); });
}
function mount(space: string) {
  client.setQueryData(['actor'], {userId: 'user', workspaceId: space});
  return update(() => root.render(<QueryClientProvider client={client}><TestPanel /></QueryClientProvider>));
}

it('变更页大小回首页，切换空间取消慢请求并丢弃迟到数据', async () => {
  fetch.mockResolvedValueOnce(Response.json({...first, total: 13, items: []}))
    .mockResolvedValueOnce(Response.json(previewPage.valid[0]));
  await mount('space-1');
  await update(() => history.onPage(2));
  expect(history.page).toBe(2);
  expect(host.textContent).toBe(previewPage.valid[0].items[0].sessionId);
  let resolve!: (value: Response) => void;
  fetch.mockReturnValueOnce(new Promise(done => { resolve = done; }));
  await update(() => history.onPageSize(24));
  const [path, init] = fetch.mock.calls.at(-1)!;
  expect(path).toMatch(/page=1&pageSize=24$/);
  expect(host.textContent).toBe('');
  fetch.mockResolvedValueOnce(Response.json({...first, total: 0, items: []}));
  await mount('space-2');
  expect(init.signal?.aborted).toBe(true);
  await update(() => resolve(Response.json({ ...previewPage.valid[0], page: 1, pageSize: 24 })));
  expect(host.textContent).toBe('');
  expect(history.total).toBe(0);
});

it('无权与异常响应分开处理，重试只读当前页', async () => {
  fetch.mockResolvedValueOnce(Response.json({}, {status: 403}))
    .mockResolvedValueOnce(Response.json({}, {status: 503}))
    .mockResolvedValueOnce(Response.json({...first, total: 0, items: []}));
  await mount('one');
  expect(history.denied).toBe(true);
  await mount('two');
  expect(history.denied).toBe(false);
  expect(history.error).toBeTruthy();
  await update(() => history.retry());
  expect(history.error).toBeUndefined();
  expect(history.items).toHaveLength(0);
});
