// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { MobileHome } from '@agent-studio/contracts/legacy/agent/mobile-home';
import { MobileHomePage, type MobileHomeRecord } from '../MobileHomePage';
import { customHomeList, homeListKey } from '../api/mobileHomeQueries';
import { api } from '@/shared/api/client';

vi.mock('@/shared/api/client', async () => {
  const actual = await vi.importActual<typeof import('@/shared/api/client')>(
    '@/shared/api/client'
  );
  return {
    ...actual,
    api: vi.fn(),
  };
});

const makeDoc = (name: string, style: MobileHome['style']): MobileHome => ({
  kind: 'mobile_home',
  name,
  applicationId: null,
  style,
  title: '有什么可以帮您？',
  description: '',
  inputPlaceholder: '输入消息',
  questions: [],
  showHistory: true,
  showAttachments: false,
  showVoice: false,
  cardVersionIds: [],
});

const builtinHome: MobileHomeRecord = {
  id: '11111111-1111-4111-8111-111111111111',
  revision: 1,
  versionId: 'v-builtin',
  publishedVersionId: 'v-builtin',
  builtinTemplateKey: 'chatgpt',
  document: makeDoc('ChatGPT 风格首页', 'chatgpt'),
  createdAt: '2026-12-15T10:00:00Z',
};

const customHome: MobileHomeRecord = {
  id: '22222222-2222-4222-8222-222222222222',
  revision: 2,
  versionId: 'v-custom',
  publishedVersionId: 'v-custom',
  builtinTemplateKey: null,
  document: makeDoc('我的售后首页', 'gemini'),
  createdAt: '2026-12-15T11:00:00Z',
};

let host: HTMLDivElement;
let root: Root;
let client: QueryClient;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  history.replaceState(null, '', '/mobile-home');
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({
    defaultOptions: { queries: { retry: false, staleTime: Infinity } },
  });
  client.setQueryData(homeListKey(), { items: [builtinHome, customHome] });
  const counts = { page: 1, pageSize: 12, templateCount: 1 };
  client.setQueryData(customHomeList(client).queryKey, { ...counts, items: [customHome], total: 1 });
  vi.mocked(api).mockReset().mockResolvedValue({ ...counts, items: [], total: 0 });
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.unstubAllGlobals();
});

describe('AI 对话首页自定义列表、模板独立页与删除交互', () => {
  it('主列表仅展示自定义首页，点击首页模板跳转独立模板页，且支持二次确认删除', async () => {
    const onHref = vi.fn();
    await act(async () => {
      root.render(
        <QueryClientProvider client={client}>
          <MobileHomePage onNavigate={() => {}} onHref={onHref} />
        </QueryClientProvider>
      );
    });

    // 主列表只显示用户自定义首页，不混入内置模板
    expect(host.textContent).toContain('我的售后首页');
    expect(host.textContent).not.toContain('ChatGPT 风格首页');

    // 点击顶部「首页模板」按钮打开独立模板页
    const templateBtn = Array.from(host.querySelectorAll('button')).find((b) =>
      b.textContent?.includes('首页模板')
    );
    expect(templateBtn).toBeDefined();
    await act(async () => templateBtn!.click());
    expect(onHref).toHaveBeenCalledWith('/mobile-home?tab=templates');

    // 点击删除按钮弹出二次确认并调用 DELETE 接口
    const deleteBtn = host.querySelector<HTMLButtonElement>(
      'button[aria-label="删除 我的售后首页"]'
    );
    expect(deleteBtn).not.toBeNull();
    await act(async () => deleteBtn!.click());

    const confirmBtn = Array.from(document.querySelectorAll('button')).find(
      (b) => b.textContent?.includes('确认删除')
    );
    expect(confirmBtn).toBeDefined();
    vi.mocked(api).mockResolvedValueOnce({ ok: true, id: customHome.id });
    await act(async () => confirmBtn!.click());

    expect(api).toHaveBeenCalledWith(
      `/studio/design-documents/${customHome.id}`,
      expect.objectContaining({ method: 'DELETE' })
    );
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });
    expect(host.textContent).not.toContain('我的售后首页');
  });

  it('模板独立页展示全部固定内置模板且不显示删除按钮', async () => {
    history.replaceState(null, '', '/mobile-home?tab=templates');
    await act(async () => {
      root.render(
        <QueryClientProvider client={client}>
          <MobileHomePage onNavigate={() => {}} onHref={() => {}} />
        </QueryClientProvider>
      );
    });

    expect(host.textContent).toContain('ChatGPT 风格首页');
    expect(host.textContent).toContain('使用模板');
    expect(host.querySelector('.mh-card-badges')?.textContent).not.toContain('内置模板');
    expect(host.textContent).not.toContain('我的售后首页');
    expect(
      host.querySelector('button[aria-label^="删除 "]')
    ).toBeNull();
  });
});
