// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { modelHref } from '@/router';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { StudioLayout } from '../StudioLayout';

vi.mock('@/features/playground/useRuns', () => ({
  useRuns: () => ({ runs: [], upsert: vi.fn(), reconnecting: [] }),
}));

const actor = { userId: 'alice', workspaceId: 'personal', workspaceName: '测试空间',
  role: 'admin' as const, environment: 'test', mockEnabled: false };
const models = vi.fn<() => Promise<Response>>();
const gallery = vi.fn<() => Promise<Response>>();
const unavailable = () => Response.json({ code: 'SERVICE_DOWN' }, { status: 503 });
let client: QueryClient;
let root: Root;
let host: HTMLDivElement;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener() {}, removeEventListener() {} }));
  vi.stubGlobal('fetch', (url: string) => {
    if (url === '/api/deployments') return models();
    if (url === '/api/studio/gallery') return gallery();
    return Promise.resolve(Response.json({}));
  });
  client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: Infinity } } });
  host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  localStorage.clear();
  vi.unstubAllGlobals();
  models.mockReset();
  gallery.mockReset();
});

async function openModels() {
  await act(async () => root.render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[modelHref('chat')]}>
        <StudioLayout actor={actor} logout={vi.fn()} />
      </MemoryRouter>
    </QueryClientProvider>
  ));
}

async function waitForText(text: string) {
  await vi.waitFor(async () => {
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 5)); });
    expect(host.textContent).toContain(text);
  }, { timeout: 5000 });
}

it('模型读取期间和失败时均不展示空配置，重试成功后才允许配置模型', async () => {
  let respond!: (response: Response) => void;
  const pending = new Promise<Response>(resolve => { respond = resolve; });
  models.mockReturnValueOnce(pending).mockResolvedValueOnce(Response.json([]));
  await openModels();
  expect(host.querySelector('.studio-page-loading')).toBeTruthy();
  expect(host.textContent).not.toContain('暂无可用模型');
  respond(unavailable());
  await waitForText(serviceUnavailable);
  expect(host.querySelectorAll('.studio-query-error')).toHaveLength(1);
  expect(host.textContent).not.toMatch(/暂无可用模型|配置模型|SERVICE_DOWN|503/);
  const retry = host.querySelector<HTMLButtonElement>('.studio-page-viewport > .studio-query-error button')!;
  await act(async () => {
    retry.click();
    await import('@/features/playground/Workbench');
  });
  await waitForText('暂无可用模型');
  expect(host.textContent).toContain('配置模型');
  expect(host.textContent).not.toContain(serviceUnavailable);
  expect(models).toHaveBeenCalledTimes(2);
});

it('模型错误不跟随路由，Agent 广场只显示并重试自己的请求', async () => {
  models.mockResolvedValueOnce(unavailable());
  gallery.mockResolvedValueOnce(unavailable()).mockResolvedValueOnce(Response.json({ items: [] }));
  await openModels();
  await waitForText('重新加载配置');
  await act(async () => host.querySelector<HTMLAnchorElement>('nav a[aria-label="Agent 广场"]')!.click());
  await waitForText(serviceUnavailable);
  expect(host.textContent).not.toMatch(/重新加载配置|暂无已发布应用/);
  expect(host.querySelectorAll('.studio-query-error')).toHaveLength(1);
  const retry = host.querySelector<HTMLButtonElement>('.studio-agent-gallery .studio-query-error button')!;
  await act(async () => retry.click());
  await waitForText('暂无已发布应用');
  expect(host.textContent).not.toContain(serviceUnavailable);
  expect(models).toHaveBeenCalledTimes(1);
  expect(gallery).toHaveBeenCalledTimes(2);
});

it('离开模型页后，迟到的配置异常不会遮盖已加载的应用或挤压分页', async () => {
  let respond!: (response: Response) => void;
  models.mockReturnValueOnce(new Promise(resolve => { respond = resolve; }));
  gallery.mockResolvedValueOnce(Response.json({ items: [
    { id: 'app', name: '业务数据分析助手', memberCount: 2 },
  ] }));
  await openModels();
  await act(async () => host.querySelector<HTMLAnchorElement>('nav a[aria-label="Agent 广场"]')!.click());
  await waitForText('业务数据分析助手');
  await act(async () => {
    respond(unavailable());
    await vi.waitFor(() => expect(client.getQueryState(['deployments'])?.status).toBe('error'));
  });
  expect(host.textContent).toContain('业务数据分析助手');
  expect(host.querySelector('.directory-pagination')).toBeTruthy();
  expect(host.querySelector('.studio-query-error')).toBeNull();
});
