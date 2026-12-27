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
  it('已发布首页显示编辑首页、体验和删除，预览和编辑进入同一编辑页', async () => {
    const onHref = vi.fn();
    await act(async () => {
      root.render(
        <QueryClientProvider client={client}>
          <MobileHomePage onNavigate={() => {}} onHref={onHref} />
        </QueryClientProvider>
      );
    });
    const card = host.querySelector('.mh-card')!;
    const footer = card.querySelector('footer.mh-card-actions')!;
    expect(footer.previousElementSibling?.textContent).toBe('我的售后首页');
    const actions = footer.querySelectorAll('button');
    expect(Array.from(actions, node => node.getAttribute('aria-label') || node.textContent?.trim())).toEqual([
      '编辑首页', '体验', '删除 我的售后首页',
    ]);
    expect(actions[2].classList.contains('mh-card-delete-btn')).toBe(true);
    expect(card.querySelector('.mh-card-preview .mh-phone-status svg')).not.toBeNull();
    await act(async () => actions[0].click());
    await act(async () => card.querySelector<HTMLButtonElement>('[aria-label="打开首页 我的售后首页"]')!.click());
    expect(onHref.mock.calls).toEqual([[ `/mobile-home?home=${customHome.id}` ], [ `/mobile-home?home=${customHome.id}` ]]);
    await act(async () => actions[1].click());
    expect(onHref).toHaveBeenLastCalledWith(`/experience?home=${customHome.id}`);
  });

  it('未发布的首页可以编辑和删除，不显示体验按钮', async () => {
    client.setQueryData(customHomeList(client).queryKey, {
      items: [{ ...customHome, publishedVersionId: null }], page: 1, pageSize: 12, total: 1, templateCount: 1,
    });
    await act(async () => {
      root.render(
        <QueryClientProvider client={client}>
          <MobileHomePage onNavigate={() => {}} onHref={vi.fn()} />
        </QueryClientProvider>
      );
    });
    expect(Array.from(host.querySelectorAll('.mh-card-actions button'),
      button => button.getAttribute('aria-label') || button.textContent?.trim()))
      .toEqual(['编辑首页', '删除 我的售后首页']);
  });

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

describe('对话首页编辑器', () => {
  const button = (text: string) => Array.from(document.querySelectorAll('button'))
    .find(node => node.textContent?.trim() === text)!;
  const toggle = (name: string) => host.querySelector<HTMLInputElement>(`input[role="switch"][aria-label="${name}"]`)!;
  async function chooseIcon(file: File) {
    const input = host.querySelector<HTMLInputElement>('input[aria-label="上传首页图标"]')!;
    Object.defineProperty(input, 'files', {value: [file], configurable:true});
    await act(async () => { input.dispatchEvent(new Event('change', {bubbles:true})); });
  }
  async function openEditor(home = customHome) {
    history.replaceState(null, '', '/mobile-home?home=' + home.id);
    client.setQueryData(homeListKey(), {items:[home]});
    client.setQueryData(customHomeList(client).queryKey, {items:[home], total:1, templateCount:5, page:1, pageSize:12});
    await act(async () => root.render(
      <QueryClientProvider client={client}>
        <MobileHomePage onNavigate={() => {}} onHref={() => {}} />
      </QueryClientProvider>
    ));
  }

  it('直接编辑，只有一个风格入口，版本列表按需打开，保留历史版本发布', async () => {
    await openEditor();
    expect(host.querySelector('[role="tablist"]')).toBeNull();
    expect(host.querySelectorAll('[aria-label="首页风格"]')).toHaveLength(1);
    expect(host.querySelector('.mh-editor-actions .studio-status')?.textContent).toBe('已发布');
    expect(host.textContent).not.toMatch(/另存首页|体验已发布|已保存草稿|· d2/);
    expect(vi.mocked(api).mock.calls.some(([url]) => url.endsWith('/versions'))).toBe(false);
    vi.mocked(api).mockResolvedValueOnce({items:[{...customHome, versionId:'old', revision:1}]});
    await act(async () => button('版本记录').click());
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 10)); });
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('历史草稿');
    await act(async () => button('发布此版本').click());
    expect(document.querySelectorAll('[role="dialog"]')).toHaveLength(1);
    expect(button('确认发布')).toBeDefined();
  });

  it('平铺五种首页风格，直接切换预览，默认智能体可按名称搜索', async () => {
    vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
    vi.mocked(api).mockResolvedValueOnce({items:[
      {id:'11111111-1111-4111-8111-111111111111', name:'售后服务'},
      {id:'22222222-2222-4222-8222-222222222222', name:'业务分析'},
    ]});
    await openEditor();
    const styles = host.querySelectorAll<HTMLInputElement>('[aria-label="首页风格"] input[type="radio"]');
    expect(styles).toHaveLength(5);
    await act(async () => Array.from(styles).find(input => input.value === 'deepseek')!.click());
    expect(host.querySelector('.mh-phone--deepseek')).toBeTruthy();
    await act(async () => host.querySelector<HTMLButtonElement>('[aria-label="默认智能体"]')!.click());
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 10)); });
    const search = document.querySelector<HTMLInputElement>('input[aria-label="搜索智能体"]')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(search, '业务');
      search.dispatchEvent(new Event('input', {bubbles:true}));
    });
    expect(button('售后服务')).toBeUndefined();
    await act(async () => button('业务分析').click());
    expect(host.querySelector('[aria-label="默认智能体"]')?.textContent).toBe('业务分析');
  });

  it('手机记录可打开关闭，关闭记录开关同步收起抽屉，语音保持不可选', async () => {
    await openEditor();
    const historyButton = host.querySelector<HTMLButtonElement>('button[aria-label="会话记录"]')!;
    expect(historyButton.disabled).toBe(false);
    await act(async () => historyButton.click());
    expect(host.querySelector('[role="dialog"]')?.textContent).toContain('暂无会话记录');
    await act(async () => host.querySelector<HTMLButtonElement>('[aria-label="关闭会话记录"]')!.click());
    expect(host.querySelector('[role="dialog"]')).toBeNull();
    await act(async () => historyButton.click());
    await act(async () => toggle('会话记录').click());
    expect(host.querySelector('button[aria-label="会话记录"], [role="dialog"]')).toBeNull();
    expect(toggle('语音输入').disabled).toBe(true);
    expect(toggle('语音输入').checked).toBe(false);
    expect(host.querySelector('.mh-editor-actions .studio-status')?.textContent).toBe('草稿');
    expect(button('保存').disabled).toBe(false);
    expect(button('发布').disabled).toBe(true);
  });

  it('放大预览里按 Esc 只收起记录，焦点回到入口，悬停没有额外标签', async () => {
    await openEditor();
    await act(async () => host.querySelector<HTMLButtonElement>('[aria-label="放大手机预览"]')!.click());
    const preview = document.querySelector('.mh-full-preview')!;
    const trigger = preview.querySelector<HTMLButtonElement>('[aria-label="会话记录"]')!;
    expect(trigger.hasAttribute('title')).toBe(false);
    expect(trigger.hasAttribute('data-state')).toBe(false);
    await act(async () => trigger.click());
    const close = preview.querySelector<HTMLButtonElement>('[aria-label="关闭会话记录"]')!;
    expect(document.activeElement).toBe(close);
    await act(async () => { close.dispatchEvent(new KeyboardEvent('keydown', {key:'Escape', bubbles:true, cancelable:true})); });
    expect(trigger.isConnected).toBe(true);
    expect(document.activeElement).toBe(trigger);
    expect(trigger.getAttribute('aria-expanded')).toBe('false');
  });

  it('图标上传成功才替换，保存后重新打开可恢复默认，五种内置风格保持独立', async () => {
    const id = '12345678-0000-4000-8000-000000000001';
    const icon = () => host.querySelector<HTMLImageElement>('.mh-phone-welcome img');
    await openEditor();
    const file = new File(['test'], 'logo.png', {type:'image/png'});
    let done!: (value: unknown) => void;
    vi.mocked(api).mockImplementationOnce(() => new Promise(resolve => { done = resolve; }));
    await chooseIcon(file);
    expect(button('发布').disabled).toBe(true);
    expect(icon()).toBeNull();
    const upload = vi.mocked(api).mock.calls.find(([url]) => url === '/agent-icons')!;
    expect(upload[1]?.method).toBe('POST');
    expect((upload[1]?.body as FormData).get('file')).toBe(file);
    await act(async () => done({kind:'upload',assetId:id}));
    expect(icon()?.getAttribute('src')).toBe('/api/agent-icons/' + id);
    expect(host.querySelector('.mh-style-options img')).toBeNull();
    const updated = {...customHome, revision:3, versionId:'new', document:{...customHome.document, iconAssetId:id}};
    vi.mocked(api).mockResolvedValueOnce(updated);
    await act(async () => button('保存').click());
    const saved = () => vi.mocked(api).mock.calls.filter(([, options]) => options?.method === 'PATCH');
    expect(JSON.parse(String(saved()[0][1]?.body)).iconAssetId).toBe(id);
    await act(async () => root.render(null));
    await openEditor(updated);
    expect(icon()?.getAttribute('src')).toBe('/api/agent-icons/' + id);
    await act(async () => button('恢复默认').click());
    expect(icon()).toBeNull();
    expect(host.querySelector('.mh-phone-welcome .mh-style-badge--gemini')).toBeTruthy();
    vi.mocked(api).mockResolvedValueOnce(customHome);
    await act(async () => button('保存').click());
    expect(JSON.parse(String(saved()[1][1]?.body))).not.toHaveProperty('iconAssetId');
  });

  it('拒绝超限或非图片文件，上传失败也保留上一个首页图标', async () => {
    const iconAssetId = '12345678-0000-4000-8000-000000000002';
    await openEditor({...customHome, document:{...customHome.document, iconAssetId}});
    await chooseIcon(new File(['bad'], 'bad.svg', {type:'image/svg+xml'}));
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('PNG');
    await chooseIcon(new File([new Uint8Array(5 * 1024 * 1024 + 1)], 'big.jpg', {type:'image/jpeg'}));
    expect(vi.mocked(api).mock.calls.some(([url]) => url === '/agent-icons')).toBe(false);
    vi.mocked(api).mockRejectedValueOnce(new Error('图片上传失败'));
    await chooseIcon(new File(['test'], 'new.png', {type:'image/png'}));
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('上传失败');
    expect(host.querySelector('.mh-phone-welcome img')?.getAttribute('src')).toBe('/api/agent-icons/' + iconAssetId);
    expect(button('保存').disabled).toBe(true);
  });

  it('旧首页显示已开启附件，手动关闭后保存并重读，保持关闭', async () => {
    await openEditor();
    expect(toggle('会话附件').checked).toBe(true);
    expect(button('保存').disabled).toBe(true);
    expect(host.querySelector('[aria-label="添加附件"]')).not.toBeNull();
    await act(async () => toggle('会话附件').click());
    expect(host.querySelector('[aria-label="添加附件"]')).toBeNull();
    const updated = {...customHome, revision:3, versionId:'new',
      document:{...customHome.document, inputsVersion:1 as const, showAttachments:false}};
    vi.mocked(api).mockResolvedValueOnce(updated);
    await act(async () => button('保存').click());
    const patch = vi.mocked(api).mock.calls.find(([, options]) => options?.method === 'PATCH');
    expect(JSON.parse(String(patch?.[1]?.body))).toMatchObject({inputsVersion:1, showAttachments:false, showVoice:false});
    await act(async () => root.render(null));
    await openEditor(updated);
    expect(toggle('会话附件').checked).toBe(false);
    expect(button('保存').disabled).toBe(true);
    expect(host.querySelector('.mh-editor-actions .studio-status')?.textContent).toBe('草稿');
  });

  it.each([false,true])('新建首页及套用内置模板均默认启用附件，模板=%s', async fromTemplate => {
    if (fromTemplate) history.replaceState(null, '', '/mobile-home?tab=templates');
    await act(async () => root.render(
      <QueryClientProvider client={client}>
        <MobileHomePage onNavigate={() => {}} onHref={() => {}} />
      </QueryClientProvider>
    ));
    vi.mocked(api).mockResolvedValueOnce(customHome);
    await act(async () => button(fromTemplate ? '使用模板' : '自定义首页').click());
    const create = vi.mocked(api).mock.calls.find(([url]) => url === '/studio/design-documents');
    expect(JSON.parse(String(create?.[1]?.body))).toMatchObject({inputsVersion:1, showAttachments:true, showVoice:false});
  });
});
