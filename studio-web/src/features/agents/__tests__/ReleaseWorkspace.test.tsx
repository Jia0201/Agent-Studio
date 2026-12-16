// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ReleaseWorkspace, type ReleaseTab } from '../components/ReleaseWorkspace';

const items = [3, 2, 1].map(version => ({
  id: 'release-' + version, version, createdAt: '2026-11-0' + version + 'T10:00:00Z',
}));
const releases = {
  items,
  deployment: {
    id: 'deployed', revision: 7, releaseId: 'release-2', previousReleaseId: 'release-3',
    configurationRevision: 4, publishedVersion: 2,
  },
  channels: { external: true, mobile: true, web: true },
  streamPath: '/agent/chat_stream/test/app',
};
const versions = { items: items.map(item => ({
  ...item, id: 'version-' + item.version, releaseId: item.id, definition: { prompt: 'content-' + item.version },
})) };

let host: HTMLDivElement;
let root: Root;
let client: QueryClient;
const request = vi.fn(async (url: string, init?: RequestInit) => {
  if (init?.method === 'POST') return Response.json({ release: { version: 4 } });
  if (url.endsWith('/releases')) return Response.json(releases);
  if (url.endsWith('/versions')) return Response.json(versions);
  throw new Error('Unexpected request: ' + url);
});
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', request);
  client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } });
  client.setQueryData(['agent-releases', 'app'], releases);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  request.mockClear();
  vi.unstubAllGlobals();
});

const render = (tab: ReleaseTab, dirty = false) => act(() => root.render(
  <QueryClientProvider client={client}>
    <ReleaseWorkspace tab={tab} applicationId="app" revision={6} dirty={dirty}
      applicationName="订单" savedDraft={null} onEdit={vi.fn()} />
  </QueryClientProvider>,
));
const button = (label: string) => Array.from(document.querySelectorAll('button'))
  .find(item => item.textContent?.trim() === label)!;

it('发布仅显示当前配置和线上版本，未保存禁止发布，发送当前修订和部署修订', async () => {
  await render('publish', true);
  expect(host.textContent).not.toMatch(/查看手机体验|正式版本记录|版本对比|chat_stream/);
  expect(host.textContent).toContain('v2');
  expect(button('发布智能体').disabled).toBe(true);
  expect(request).not.toHaveBeenCalled();
  await render('publish');
  await act(async () => button('发布智能体').click());
  const [url, init] = request.mock.calls[0];
  expect(url).toBe('/api/agent-applications/app/publish');
  expect(JSON.parse(String(init?.body))).toEqual({ expectedRevision: 6, expectedDeploymentRevision: 7 });
  expect(new Headers(init?.headers).get('Idempotency-Key')).toBeTruthy();
  expect(host.textContent).toContain('发布成功');
  expect(request.mock.calls.some(([path]) => path.endsWith('/versions'))).toBe(false);
});

it('发布后仅在开放接口页显示实际部署对应的流地址', async () => {
  await render('api');
  const url = window.location.origin + releases.streamPath;
  expect(host.querySelector<HTMLInputElement>('[aria-label="开放接口地址"]')?.value).toBe(url);
  expect(host.querySelector('pre')?.textContent).toContain(url);
  expect(host.querySelector('a')?.getAttribute('href')).toBe('/settings?tab=api-keys');
  await render('history');
  expect(host.querySelector('[aria-label="开放接口地址"]')).toBeNull();
  expect(request).not.toHaveBeenCalled();
});

it.each([
  [{ deployment: null }, '发布智能体后'],
  [{ channels: { external: false } }, '未启用'],
  [{ streamPath: 'https://invalid.example/agent/chat_stream/test/app' }, '有效的开放接口地址'],
  [{ streamPath: '//invalid host' }, '有效的开放接口地址'],
] as const)('无可用开放接口时不展示地址 %o', async (change, message) => {
  client.setQueryData(['agent-releases', 'app'], { ...releases, ...change });
  await render('api');
  expect(host.querySelector('[aria-label="开放接口地址"]')).toBeNull();
  expect(host.textContent).toContain(message);
});

it('历史页根据部署识别生效版本，先确认再按正式发布 ID 回退', async () => {
  await render('history');
  expect(host.querySelector('tr.is-current')?.textContent).toContain('v2');
  expect(button('当前生效').disabled).toBe(true);
  await act(async () => button('回退到 v1').click());
  expect(request).not.toHaveBeenCalled();
  await act(async () => button('确认回退').click());
  const [url, init] = request.mock.calls[0];
  expect(url).toBe('/api/agent-deployments/deployed/rollback');
  expect(JSON.parse(String(init?.body))).toEqual({ releaseId: 'release-1', expectedRevision: 7 });
  expect(host.textContent).toContain('已回退到 v1');
});

it('切到版本对比才读取完整快照，并排显示最新及前一版', async () => {
  await render('publish');
  expect(request).not.toHaveBeenCalled();
  await render('compare');
  await act(async () => {
    await vi.waitFor(() => expect(client.getQueryData(['agent-versions', 'app'])).toEqual(versions));
  });
  expect(request.mock.calls.map(([url]) => url)).toEqual(['/api/agent-applications/app/versions']);
  expect(host.textContent).toContain('content-2');
  expect(host.textContent).toContain('content-3');
  expect(host.textContent).not.toContain('回退上一版本');
});

it('单版本显示对比条件，不展示空的选择器', async () => {
  client.setQueryData(['agent-versions', 'app'], { items: versions.items.slice(0, 1) });
  await render('compare');
  expect(host.textContent).toContain('至少发布两个正式版本');
  expect(host.querySelector('[aria-label="版本差异基线"]')).toBeNull();
});
