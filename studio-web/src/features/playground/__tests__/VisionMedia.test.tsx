// @vitest-environment jsdom
import { act, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Operation, RunView, Submit } from '@agent-studio/contracts/legacy/index';
import type { Deployment } from '@/shared/api/client';
import { Workbench } from '@/features/playground/Workbench';

vi.mock('@/features/playground/DebugPanel', () => ({ DebugPanel: () => null }));

const sessionId = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const artifactId = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const runId = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';
const artifactPath = '/api/artifacts?sessionId=' + sessionId;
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
type View = 'chat' | 'text' | 'image' | 'video';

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
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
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
  it('视觉页默认选中多模态模型，并从列表中过滤纯文本模型', async () => {
    await mount('text', [plain, vision]);
    const picker = host.querySelector<HTMLButtonElement>('.model-picker-trigger')!;
    expect(picker.textContent).toContain(vision.name);
    await act(async () => picker.click());
    const list = document.querySelector('[role="listbox"]')!;
    expect(list.textContent).toContain(vision.name);
    expect(list.textContent).not.toContain(plain.name);
  });

  it.each(['text', 'video'] as const)('%s 先上传文件，再仅用同一会话的附件 ID 提交', async route => {
    const model = route === 'text' ? vision : wan('i2v');
    const fetch = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
      if (url === '/api/asset-sessions') return json({ id: sessionId });
      if (url === artifactPath) return json({
        id: artifactId, name: image.name, mime: image.type, size: image.size, status: 'ready',
      });
      if (url === '/api/runs') return json([run(JSON.parse(String(init?.body)), model, 'running')]);
      throw new Error('Unexpected request: ' + url);
    });
    vi.stubGlobal('fetch', fetch);
    await mount(route, [model]);
    const field = host.querySelector<HTMLInputElement>('input[aria-label="选择附件"]')!;
    expect(field.disabled).toBe(false);
    if (route === 'text') expect(button('添加附件').disabled).toBe(false);
    await act(async () => {
      Object.defineProperty(field, 'files', { value: [image] });
      field.dispatchEvent(new Event('change', { bubbles: true }));
    });
    expect(host.textContent).toContain(image.name);
    if (route === 'video') expect(host.querySelector('.media-upload')).toBeNull();
    await send();
    expect(fetch.mock.calls.map(([path, init]) => [path, init?.method])).toEqual([
      ['/api/asset-sessions', 'POST'], [artifactPath, 'POST'], ['/api/runs', 'POST'],
    ]);
    const upload = fetch.mock.calls[1][1]?.body as FormData;
    expect(upload.get('file')).toBe(image);
    const body = String(fetch.mock.calls[2][1]?.body);
    expect(JSON.parse(body)).toMatchObject({
      operation: route === 'text' ? 'chat' : 'video', assetSessionId: sessionId, attachments: [artifactId],
      variants: [{ deploymentId: model.id }],
    });
    expect(body).not.toMatch(/reference\.png|data:image|test-image-content/);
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
