// @vitest-environment jsdom
import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Operation, RunView, Submit } from '@agent-studio/contracts/legacy/index';
import type { Deployment } from '@/shared/api/client';
import { Workbench } from '@/features/playground/Workbench';
import { UserMessage } from '@/features/playground/components/UserMessage';

const sessionId = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const artifactId = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const runId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';
const artifactPath = '/api/artifacts?sessionId=' + sessionId;
const imagePath = '/api/artifacts/' + artifactId;
const imageResponse = () => new Response('test-image-content', { headers: { 'Content-Type': 'image/png' } });
const image = new File(['test-image-content'], 'reference.png', { type: 'image/png' });
const json = (body: unknown) => Response.json(body);

function deployment(name: string, operation: Operation, vision = false): Deployment {
  const common = { name, providerId: 'provider', credentialId: 'credential' };
  return {
    ...common, id: crypto.randomUUID(), version: 1, available: true,
    config: {
      ...common, model: name, parameters: {}, endpointConfig: {},
      capabilities: { operations: [operation], vision, parameters: [], cancel: true },
    },
  };
}

const plain = deployment('纯文本模型', 'chat');
const vision = deployment('视觉模型', 'chat', true);
function wan(mode: 'i2v' | 't2v') {
  const model = deployment('wan2.7-' + mode, 'video', mode === 'i2v');
  model.config.endpointConfig.video = {
    adapter: 'dashscope-video', addressMode: 'inherit', timeoutMs: 120000,
  };
  return model;
}
type View = 'chat' | 'text' | 'image' | 'video' | 'audio';

function run(input: Submit, model: Deployment, status: RunView['status']): RunView {
  const baseUrl = 'https://not-contacted.example.test';
  return {
    id: runId, side: 'A', status, conversationId: input.mode === 'conversation' ? sessionId : null,
    turnId: 'turn', branchId: null, attemptId: 'attempt', createdAt: '2026-01-01T00:00:00Z',
    text: status === 'succeeded' ? '受控回复' : '', result: null, error: null, usage: null,
    snapshot: {
      ...model.config, deploymentId: model.id, deploymentVersion: model.version,
      operation: input.operation, input: input.input, attachments: input.attachments,
      protocol: 'openai', baseUrl, messages: [],
      endpoint: {
        adapter: 'openai', addressMode: 'inherit', timeoutMs: 120000,
        requestUrl: baseUrl, cancelUrlTemplate: baseUrl + '/{taskId}',
      },
    },
  };
}

let host: HTMLDivElement, root: Root, client: QueryClient;
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => setTimeout(() => cb(0), 0));
  vi.stubGlobal('cancelAnimationFrame', clearTimeout);
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL = vi.fn(() => 'blob:' + crypto.randomUUID());
    static revokeObjectURL = vi.fn();
  });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
  // In the workbench App keeps the current actor query mounted throughout the session.
  client.setQueryDefaults(['actor'], { gcTime: Infinity });
  client.setQueryData(['actor'], { workspaceId: 'space-1', userId: 'user-1', role: 'member' });
});
afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.unstubAllGlobals();
});

async function mount(route: View, deployments: Deployment[]) {
  function Harness() {
    const [runs, setRuns] = useState<RunView[]>([]);
    return <Workbench route={route} visible isAdmin={false} sidebarOpen onOpenSidebar={vi.fn()}
      role="成员" environment="" mockEnabled={false} deployments={deployments} runs={runs}
      upsert={setRuns} reconnecting={[]} notify={vi.fn()} onConfigure={vi.fn()} />;
  }
  window.history.replaceState(null, '', '/playground/' + route);
  await act(async () => root.render(<QueryClientProvider client={client}><Harness /></QueryClientProvider>));
}

async function renderMessage(ids: string[]) {
  await act(async () => root.render(
    <QueryClientProvider client={client}>
      <UserMessage attachments={ids}>查看图片</UserMessage>
    </QueryClientProvider>
  ));
  await flushImages();
}

async function flushImages() {
  // React Query batches notifications until the next task.
  await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });
}

function button(label: string) {
  const match = [...host.querySelectorAll('button')].find(node =>
    node.getAttribute('aria-label') === label || node.textContent?.trim() === label);
  if (!match) throw new Error('Missing button: ' + label);
  return match;
}

async function send() {
  const field = host.querySelector<HTMLTextAreaElement>('textarea[aria-label="输入内容"]')!;
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(field, '测试画面');
    field.dispatchEvent(new Event('input', { bubbles: true }));
  });
  const submit = host.querySelector<HTMLButtonElement>('button[type="submit"]')!;
  expect(submit.disabled).toBe(false);
  await act(async () => submit.click());
}

function expectSingleStop() {
  expect(host.textContent).not.toContain('全部停止');
  expect(host.textContent).not.toContain('正在发送');
  const stop = [...host.querySelectorAll('button')].filter(node => node.textContent?.trim() === '停止');
  expect(stop).toHaveLength(1);
  expect(stop[0].disabled).toBe(false);
}

describe('模型广场视觉附件', () => {
  it.each([
    ['chat','chat'], ['text','chat'], ['image','image'], ['video','video'], ['audio','tts'],
  ] as const)('%s 调试仅占用工具栏下方工作区，窄屏切换抽屉不重建输入框', async (route, operation) => {
    let resize = () => {};
    vi.stubGlobal('ResizeObserver', class {
      constructor(private notify: () => void) {}
      observe(target: HTMLElement) { if (target.dataset.testid === 'workarea') resize = this.notify; }
      unobserve() {}
      disconnect() {}
    });
    const fetch = vi.fn(async () => json({definitions:[]}));
    vi.stubGlobal('fetch', fetch);
    await mount(route, [deployment('模型一', operation, true), deployment('模型二', operation, true)]);
    if (operation === 'chat') await act(async () => button('双模型').click());
    const area = host.querySelector<HTMLElement>('[data-testid="workarea"]')!;
    let width = 1200;
    Object.defineProperty(area, 'clientWidth', {get: () => width});
    const toolbar = host.querySelector('[data-testid="chat-topbar"]')!;
    const editor = host.querySelector<HTMLTextAreaElement>('[data-testid="chat-input"]')!;
    const trigger = button('调试');
    await act(async () => trigger.click());
    expect(toolbar.nextElementSibling).toBe(area);
    expect(area.querySelector('#debug-panel')?.getAttribute('aria-hidden')).toBe('false');
    expect(area.dataset.drawer).toBe('false');
    expect(!!editor.closest('[inert]')).toBe(false);
    if (operation === 'chat') expect(toolbar.querySelectorAll('.model-picker-trigger')).toHaveLength(2);
    width = 390;
    await act(async () => resize());
    expect(area.dataset.drawer).toBe('true');
    expect(editor.closest('[inert]')).not.toBeNull();
    expect(trigger.closest('[inert]')).toBeNull();
    await act(async () => { window.dispatchEvent(new KeyboardEvent('keydown', {key:'Escape'})); });
    expect(document.activeElement).toBe(trigger);
    expect(trigger.getAttribute('aria-expanded')).toBe('false');
    expect(editor.closest('[inert]')).toBeNull();
    expect(host.querySelector('[data-testid="chat-input"]')).toBe(editor);
    expect(fetch).toHaveBeenCalledTimes(1);
  });

  it.each([
    ['image','image','极简产品摄影','一款磨砂白智能音箱放在浅灰水泥台面上，清晨柔和侧光，极简工业设计，商业静物摄影，8K 高清细节'],
    ['video','video','航拍海边日落','无人机缓慢向前航拍，金色夕阳洒在平静海面上，海浪轻拍礁石，电影级暖色调，稳定流畅运镜'],
    ['audio','tts','温柔旁白','夜色渐浓，窗外细雨轻敲玻璃，泡一杯热茶，让思绪在安静的时光里慢慢沉淀。'],
  ] as const)('%s 灵感直接提交完整描述，等待期间不可重复提交', async (route, operation, label, input) => {
    const model = deployment('测试模型', operation);
    const requests: Submit[] = [];
    vi.stubGlobal('fetch', async (url: RequestInfo | URL, init?: RequestInit) => {
      if (url === '/api/asset-sessions') return json({id:sessionId});
      if (url !== '/api/runs') throw new Error('Unexpected request: ' + url);
      const body = JSON.parse(String(init?.body));
      requests.push(body);
      return json([run(body, model, 'running')]);
    });
    await mount(route, [model]);
    const shortcut = button(label);
    await act(async () => { shortcut.click(); shortcut.click(); });
    expect(requests).toHaveLength(1);
    expect(requests[0]).toMatchObject({operation, input, attachments:[], mode:'experiment'});
    expect(button(label).disabled).toBe(true);
  });

  it('视觉页默认选中多模态模型，并从列表中过滤纯文本模型', async () => {
    await mount('text', [plain, vision]);
    const picker = host.querySelector<HTMLButtonElement>('.model-picker-trigger')!;
    expect(picker.textContent).toContain(vision.name);
    await act(async () => picker.click());
    const list = document.querySelector('[role="listbox"]')!;
    expect(list.textContent).toContain(vision.name);
    expect(list.textContent).not.toContain(plain.name);
  });

  it.each(['chat', 'text', 'video'] as const)('%s 先上传文件，再仅用同一会话的附件 ID 提交', async route => {
    const model = route === 'video' ? wan('i2v') : vision;
    const fetch = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
      if (url === '/api/asset-sessions') return json({ id: sessionId });
      if (url === artifactPath) return json({
        id: artifactId, name: image.name, mime: image.type, size: image.size, status: 'ready',
      });
      if (url === imagePath) return imageResponse();
      if (url === '/api/runs') return json([run(JSON.parse(String(init?.body)), model, 'running')]);
      throw new Error('Unexpected request: ' + url);
    });
    vi.stubGlobal('fetch', fetch);
    await mount(route, [model]);
    const field = host.querySelector<HTMLInputElement>('input[aria-label="选择附件"]')!;
    expect(field.disabled).toBe(false);
    if (route !== 'video') expect(button('添加附件').disabled).toBe(false);
    await act(async () => {
      Object.defineProperty(field, 'files', { value: [image] });
      field.dispatchEvent(new Event('change', { bubbles: true }));
    });
    expect(host.textContent).toContain(image.name);
    if (route === 'chat') {
      const shortcut = button('帮我总结这份技术方案的核心要点');
      expect(shortcut.disabled).toBe(true);
      await act(async () => shortcut.click());
      expect(fetch.mock.calls.some(([url]) => url === '/api/runs')).toBe(false);
    }
    if (route === 'video') expect(host.querySelector('.media-upload')).toBeNull();
    await send();
    await flushImages();
    expect(fetch.mock.calls.filter(([, init]) => init?.method === 'POST').map(([path, init]) => [path, init?.method])).toEqual([
      ['/api/asset-sessions', 'POST'], [artifactPath, 'POST'], ['/api/runs', 'POST'],
    ]);
    const upload = fetch.mock.calls[1][1]?.body as FormData;
    expect(upload.get('file')).toBe(image);
    const body = String(fetch.mock.calls.find(([path]) => path === '/api/runs')![1]?.body);
    expect(JSON.parse(body)).toMatchObject({
      operation: route === 'video' ? 'video' : 'chat', assetSessionId: sessionId, attachments: [artifactId],
      variants: [{ deploymentId: model.id }],
    });
    expect(body).not.toMatch(/reference\.png|data:image|test-image-content/);
    if (route !== 'video') {
      const bubble = host.querySelector('.user-message')!;
      expect(bubble.textContent).toBe('测试画面');
      const thumbnail = bubble.previousElementSibling!.querySelector('img')!;
      expect(thumbnail.getAttribute('src')).toMatch(/^blob:/);
      expect(fetch).toHaveBeenCalledWith(imagePath, expect.objectContaining({
        credentials: 'same-origin', redirect: 'error', cache: 'no-store', signal: expect.anything(),
      }));
      await act(async () => button('预览图片 1').click());
      expect(document.querySelector('[role="dialog"] img')?.getAttribute('src')).toBe(thumbnail.getAttribute('src'));
      await act(async () => document.querySelector<HTMLButtonElement>('[aria-label="关闭预览"]')!.click());
      expect(document.querySelector('[role="dialog"]')).toBeNull();
    }
  });

  it('双模型发送期间和受理后均按原顺序显示两张图片，同一图片只读一次', async () => {
    const ids = [artifactId, crypto.randomUUID()];
    let uploaded = 0;
    let admit!: () => void;
    const fetch = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
      if (url === '/api/asset-sessions') return json({ id: sessionId });
      if (url === artifactPath) return json({ id: ids[uploaded++], name: image.name, mime: image.type, status: 'ready' });
      if (ids.some(id => url === '/api/artifacts/' + id)) return imageResponse();
      if (url === '/api/runs') {
        const input = JSON.parse(String(init?.body));
        const first = run(input, vision, 'running');
        return new Promise<Response>(resolve => {
          admit = () => resolve(json([first, { ...first, id: crypto.randomUUID(), side: 'B' }]));
        });
      }
      throw new Error('Unexpected request');
    });
    vi.stubGlobal('fetch', fetch);
    await mount('chat', [vision, deployment('视觉模型二', 'chat', true)]);
    await act(async () => button('双模型').click());
    const field = host.querySelector<HTMLInputElement>('input[aria-label="选择附件"]')!;
    await act(async () => {
      Object.defineProperty(field, 'files', { value: [image, image] });
      field.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await flushImages();
    await send();
    const checkBranches = () => {
      expect(host.querySelector('.attachments')).toBeNull();
      for (const side of ['A', 'B']) {
        const row = host.querySelector(`[data-testid="branch-scroll-${side}"] .user-line`)!;
        expect([...row.querySelectorAll('img')].map(img => img.alt)).toEqual(['图片 1', '图片 2']);
        expect(row.lastElementChild?.textContent).toBe('测试画面');
      }
    };
    await flushImages();
    checkBranches();
    await act(async () => admit());
    await flushImages();
    checkBranches();
    for (const id of ids) expect(fetch.mock.calls.filter(([url]) => url === '/api/artifacts/' + id)).toHaveLength(1);
    expect(fetch.mock.calls.filter(([url]) => url === '/api/runs')).toHaveLength(1);
  });

  it.each([[401, '登录已过期'], [403, '无权查看'], [404, '图片不可用']] as const)(
    '图片读取 %i 显示对应状态，不透传服务端内容或重试', async (status, label) => {
      const expired = vi.fn();
      window.addEventListener('studio:session-expired', expired);
      try {
        const fetch = vi.fn(async () => Response.json({ message: '服务端详情' }, { status }));
        vi.stubGlobal('fetch', fetch);
        await renderMessage([artifactId]);
        expect(host.textContent).toContain(label);
        expect(host.textContent).not.toContain('服务端详情');
        expect(host.querySelector('.message-images button')).toBeNull();
        expect(expired).toHaveBeenCalledTimes(status === 401 ? 1 : 0);
        expect(fetch).toHaveBeenCalledTimes(1);
      } finally {
        window.removeEventListener('studio:session-expired', expired);
      }
    },
  );

  it('读取失败只重试图片，不重发消息，退出后释放预览地址', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(new Response(null, { status: 503 })).mockResolvedValueOnce(imageResponse());
    vi.stubGlobal('fetch', fetch);
    await renderMessage([artifactId]);
    expect(host.textContent).toContain('加载失败');
    await act(async () => button('重试加载图片 1').click());
    await flushImages();
    const url = host.querySelector('img')?.getAttribute('src');
    expect(url).toMatch(/^blob:/);
    expect(fetch.mock.calls.map(([path]) => path)).toEqual([imagePath, imagePath]);
    await renderMessage([]);
    expect(URL.revokeObjectURL).toHaveBeenCalledWith(url);
  });

  it('切换空间取消未完成的图片读取，丢弃旧响应并拒绝非图片内容', async () => {
    let finish!: (response: Response) => void;
    const fetch = vi.fn().mockReturnValueOnce(new Promise<Response>(resolve => { finish = resolve; }))
      .mockResolvedValueOnce(new Response('invalid', { headers: { 'Content-Type': 'text/html' } }));
    vi.stubGlobal('fetch', fetch);
    await renderMessage([artifactId]);
    expect(host.querySelector('[aria-busy="true"]')).toBeTruthy();
    client.setQueryData(['actor'], { workspaceId: 'space-2', userId: 'user-1', role: 'member' });
    await renderMessage([artifactId]);
    expect(fetch.mock.calls[0][1].signal.aborted).toBe(true);
    await act(async () => finish(imageResponse()));
    await flushImages();
    expect(host.querySelector('img')).toBeNull();
    expect(URL.createObjectURL).not.toHaveBeenCalled();
    expect(host.textContent).toContain('图片不可用');
  });

  it('万相文生视频不显示上传入口，切换到图生视频后要求一张 PNG 或 JPEG 首帧', async () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const frameModel = wan('i2v');
    await mount('video', [wan('t2v'), frameModel]);
    expect(host.querySelector('.media-upload')).toBeNull();
    await act(async () => host.querySelector<HTMLButtonElement>('.model-picker-trigger')!.click());
    const frameOption = [...document.querySelectorAll<HTMLButtonElement>('[role="option"]')]
      .find(item => item.textContent?.includes(frameModel.name))!;
    await act(async () => frameOption.click());
    expect(host.querySelector('.media-upload')?.textContent).toContain('上传首帧');
    const field = host.querySelector<HTMLInputElement>('input[aria-label="选择附件"]')!;
    expect(field.multiple).toBe(false);
    expect(field.accept.split(',')).toEqual(['image/png', 'image/jpeg']);
    await act(async () => button('航拍海边日落').click());
    expect(host.textContent).toContain('请上传首帧图片');
    expect(fetch).not.toHaveBeenCalled();
    await send();
    expect(host.textContent).toContain('请上传首帧图片');
    await act(async () => {
      Object.defineProperty(field, 'files', { value: [image, image] });
      field.dispatchEvent(new Event('change', { bubbles: true }));
    });
    expect(host.textContent).toContain('最多上传 1 个附件');
    expect(fetch).not.toHaveBeenCalled();
  });

  it('上传未归档时保留重选入口，不引用未就绪的图片', async () => {
    const fetch = vi.fn(async (url: RequestInfo | URL) => {
      if (url === '/api/asset-sessions') return json({ id: sessionId });
      if (url === artifactPath) return json({ id: artifactId, status: 'upload_failed' });
      throw new Error('Unexpected request: ' + url);
    });
    vi.stubGlobal('fetch', fetch);
    await mount('text', [vision]);
    const field = host.querySelector<HTMLInputElement>('input[aria-label="选择附件"]')!;
    await act(async () => {
      Object.defineProperty(field, 'files', { value: [image] });
      field.dispatchEvent(new Event('change', { bubbles: true }));
    });
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('附件上传失败');
    expect(host.querySelector('.attachment-thumb')).toBeNull();
    expect(button('添加附件').disabled).toBe(false);
    expect(fetch).toHaveBeenCalledTimes(2);
  });
});

describe('模型广场单模型运行操作', () => {
  it.each(['image', 'video'] as const)('%s 提交时不重复显示正在发送，运行中仅保留结果处的停止', async route => {
    const model = deployment('测试模型', route);
    let admit!: () => void;
    vi.stubGlobal('fetch', async (url: RequestInfo | URL, init?: RequestInit) => {
      if (url === '/api/asset-sessions') return json({ id: sessionId });
      if (url !== '/api/runs') throw new Error('Unexpected request: ' + url);
      const input: Submit = JSON.parse(String(init?.body));
      return new Promise<Response>(resolve => {
        admit = () => resolve(json([run(input, model, 'running')]));
      });
    });
    await mount(route, [model]);
    await send();
    expect(button('运行').disabled).toBe(true);
    expect(host.textContent).not.toContain('正在发送');
    await act(async () => admit());
    expectSingleStop();
    expect(host.querySelectorAll('.media-progress')).toHaveLength(1);
    expect(host.querySelector('.media-progress')?.textContent).toBe(route === 'image' ? '正在生成图像…' : '正在生成视频…');
    expect(host.querySelector('.run-metrics')).toBeNull();
  });

  it('提交结果未知时只保留一处核对提示，锁住重复提交', async () => {
    vi.stubGlobal('fetch', async (url: RequestInfo | URL) => {
      if (url === '/api/asset-sessions') return json({ id: sessionId });
      return Response.json({ message: '服务暂时不可用' }, { status: 503 });
    });
    await mount('image', [deployment('文生图', 'image')]);
    await send();
    expect(host.querySelectorAll('[data-state="unknown"]')).toHaveLength(1);
    expect(host.textContent).toContain('请求编号');
    expect(host.textContent).not.toContain('服务暂时不可用');
    expect(button('运行').disabled).toBe(true);
  });

  it('图像编辑复用上传入口并按适配器限制文件类型', async () => {
    const model = deployment('图像编辑模型', 'image-edit');
    model.config.endpointConfig['image-edit'] = {
      adapter: 'dashscope-image', addressMode: 'inherit', timeoutMs: 120000,
    };
    await mount('image', [model]);
    await act(async () => button('图像编辑').click());
    const field = host.querySelector<HTMLInputElement>('input[aria-label="选择附件"]')!;
    expect(field.accept).toBe('image/png,image/jpeg');
    expect(field.multiple).toBe(true);
    expect(host.querySelector('.media-upload')?.textContent).toContain('添加参考图');
    await send();
    expect(host.textContent).toContain('请上传参考图');
  });

  it('语言模型重试原运行时仅显示单个停止操作', async () => {
    let input: Submit;
    const retryPath = '/api/runs/' + runId + '/retry';
    const fetch = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
      if (url === '/api/asset-sessions') return json({ id: sessionId });
      if (url === '/api/runs') {
        input = JSON.parse(String(init?.body));
        return json([run(input, plain, 'succeeded')]);
      }
      if (url === retryPath) return json(run(input, plain, 'running'));
      throw new Error('Unexpected request: ' + url);
    });
    vi.stubGlobal('fetch', fetch);
    await mount('chat', [plain]);
    await send();
    await act(async () => button('重试原运行').click());
    expect(fetch).toHaveBeenLastCalledWith(retryPath, expect.objectContaining({ method: 'POST' }));
    expectSingleStop();
  });
});
