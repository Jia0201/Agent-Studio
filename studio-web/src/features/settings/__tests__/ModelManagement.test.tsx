// @vitest-environment jsdom
import { act, type ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { Actor, Deployment } from '@/shared/api/client';
import { Configuration } from '../Configuration';

const actor: Actor = {
  userId: 'user-a',
  workspaceId: 'workspace-a',
  workspaceName: '测试空间',
  role: 'member',
  environment: 'test',
  mockEnabled: false,
};

const catalog = {
  revision: '2026-09-27.1',
  providers: [
    {
      id: 'deepseek',
      name: 'DeepSeek',
      region: 'cn',
      connectionProfiles: [
        {
          id: 'default',
          name: '中国内地官方地址',
          requiredInputs: ['apiKey'],
          notes: '',
        },
      ],
      routes: [
        {
          id: 'chat',
          operations: ['chat'],
          runtimeStatus: 'implemented-unverified',
        },
      ],
    },
    {
      id: 'qwen',
      name: 'Qwen · 百炼',
      region: 'cn',
      connectionProfiles: [
        { id: 'public-cn', name: '公共地址', requiredInputs: ['apiKey'] },
        { id: 'business-cn', name: '专属地址', requiredInputs: ['apiKey', 'workspaceId'] },
      ],
      routes: [{ id: 'chat', operations: ['chat'], runtimeStatus: 'implemented-unverified' }],
    },
  ],
};

const token = ['test', 'vendor', 'only'].join('-');
const ready = { models: [{ id: 'vendor-next', operations: ['chat'] }, { id: 'not-supported', operations: [] }] };
let discover: (body: Record<string, string>, signal?: AbortSignal | null) => Response | Promise<Response>;

const customDeployment: Deployment = {
  id: '00000000-0000-4000-8000-000000000010',
  name: '我的主力模型',
  providerId: '00000000-0000-4000-8000-000000000011',
  credentialId: '00000000-0000-4000-8000-000000000012',
  version: 1,
  protocol: 'openai',
  baseUrl: 'https://api.openai.com/v1',
  sourceName: 'OpenAI 兼容',
  apiKeyConfigured: true,
  available: true,
  config: {
    name: '我的主力模型',
    model: 'gpt-4.1-mini',
    providerId: '00000000-0000-4000-8000-000000000011',
    credentialId: '00000000-0000-4000-8000-000000000012',
    capabilities: {
      operations: ['chat'],
      vision: false,
      cancel: false,
      parameters: [],
    },
    parameters: {},
    endpointConfig: {},
  },
};

let directoryItems: Deployment[];
let defaultDeploymentId: string | null;

let client: QueryClient;
let root: Root;
let host: HTMLDivElement;
let requests: Array<{ url: string; method: string; body?: unknown }>;
let notices: string[];

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal(
    'ResizeObserver',
    class {
      observe() {}
      unobserve() {}
      disconnect() {}
    }
  );
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  requests = [];
  directoryItems = [customDeployment];
  defaultDeploymentId = null;
  discover = () => Response.json(ready);
  notices = [];

  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET';
    const body = init?.body ? JSON.parse(String(init.body)) : undefined;
    requests.push({ url, method, body });
    if (url.startsWith('/api/deployments?')) {
      const params = new URL(url, 'https://studio.test').searchParams;
      const page = Number(params.get('page'));
      const pageSize = Number(params.get('pageSize'));
      const items = directoryItems.slice((page - 1) * pageSize, page * pageSize);
      return Response.json({ items, total: directoryItems.length, page, pageSize });
    }
    if (url === '/api/provider-catalog') return Response.json(catalog);
    if (url.endsWith('/models') && method === 'POST') return discover(body, init?.signal);
    if (url === '/api/model-default') {
      return Response.json({
        deploymentId: defaultDeploymentId,
        models: [
          {
            id: customDeployment.id,
            name: customDeployment.name,
            model: customDeployment.config.model,
          },
        ],
      });
    }
    if (url.endsWith('/import') && method === 'POST') {
      return Response.json({ deploymentIds: ['dep-1'] }, { status: 201 });
    }
    if (url === '/api/deployments' && method === 'POST') {
      return Response.json({ id: 'dep-new' }, { status: 201 });
    }
    if (
      url === `/api/deployments/${customDeployment.id}` &&
      method === 'PUT'
    ) {
      return Response.json({ ...customDeployment, name: body?.name });
    }
    if (
      url === `/api/deployments/${customDeployment.id}` &&
      method === 'DELETE'
    ) {
      return Response.json({ ok: true, id: customDeployment.id });
    }
    if (
      url === `/api/deployments/${customDeployment.id}/test` &&
      method === 'POST'
    ) {
      return Response.json({ ok: true, message: '模型接口连接成功' });
    }
    throw new Error(`Unexpected request: ${method} ${url}`);
  });
});

afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  vi.unstubAllGlobals();
});

async function flush(action?: () => void) {
  await act(async () => {
    action?.();
    await new Promise((resolve) => setTimeout(resolve, 15));
  });
}

async function render(node: ReactNode) {
  await flush(() =>
    root.render(
      <QueryClientProvider client={client}>{node}</QueryClientProvider>
    )
  );
  await flush();
}

function findButton(label: string) {
  const buttons = [...document.querySelectorAll('button')];
  const node =
    buttons.find(
      (el) =>
        el.getAttribute('aria-label') === label ||
        el.textContent?.trim() === label
    ) ?? buttons.find((el) => el.textContent?.includes(label));
  if (!node) throw new Error(`Button not found: ${label}`);
  return node;
}

function setInput(ariaLabel: string, value: string) {
  const input = document.querySelector<HTMLInputElement>(
    `input[aria-label="${ariaLabel}"]`
  );
  if (!input) throw new Error(`Input not found: ${ariaLabel}`);
  const setter = Object.getOwnPropertyDescriptor(
    window.HTMLInputElement.prototype,
    'value'
  )?.set;
  setter?.call(input, value);
  input.dispatchEvent(new Event('input', { bubbles: true }));
  input.dispatchEvent(new Event('change', { bubbles: true }));
}

function checkbox(id: string) {
  const input = document.querySelector<HTMLInputElement>(`input[type="checkbox"][aria-label="${id}"]`);
  if (!input) throw new Error('没有找到模型 ' + id);
  return input;
}

it('卡片按厂商、名称、模型 ID 选择本地图标，未知模型使用默认图标', async () => {
  directoryItems = [
    { ...customDeployment, id: 'import', catalogProviderId: 'qwen', name: 'Claude' },
    { ...customDeployment, id: 'by-name', name: 'DeepSeek 测试' },
    customDeployment,
    { ...customDeployment, id: 'unmatched', config: { ...customDeployment.config, model: 'private-model' } },
  ];
  await render(<Configuration actor={actor} refresh={async () => {}} notify={() => {}}/>);
  const icon = (id: string) => host.querySelector(`[data-model-id="${id}"] .model-card-icon`)!;
  expect(icon('import').getAttribute('data-brand')).toBe('qwen');
  expect(icon('by-name').getAttribute('data-brand')).toBe('deepseek');
  expect(icon(customDeployment.id).getAttribute('data-brand')).toBe('openai');
  expect(icon('unmatched').querySelector('svg')).toBeTruthy();
  expect(host.querySelectorAll('.model-card-icon img[alt=""]')).toHaveLength(3);
});

it('默认徽标在可用状态下方，名称与 ID 只有截断时才可聚焦查看全称', async () => {
  const observers = new Map<Element, () => void>();
  vi.stubGlobal('ResizeObserver', class {
    constructor(readonly measure: () => void) {}
    observe(node: Element) { observers.set(node, this.measure); }
    unobserve() {}
    disconnect() {}
  });
  defaultDeploymentId = customDeployment.id;
  await render(<Configuration actor={actor} refresh={async () => {}} notify={() => {}} />);
  expect(host.querySelector('.model-card-status .model-status-dot + .model-default-badge')?.textContent).toBe('我的默认');
  const lines = host.querySelectorAll<HTMLElement>('.model-card-name, .model-card-id');
  expect(lines).toHaveLength(2);
  for (const line of lines) {
    expect(line.tabIndex).toBe(-1);
    // Opening the tooltip adds a separate Floating UI observer to the trigger.
    const measureTitle = observers.get(line)!;
    Object.defineProperties(line, { scrollWidth: { value: 150 }, clientWidth: { value: 100, configurable: true } });
    await flush(measureTitle);
    expect(line.tabIndex).toBe(0);
    await flush(() => line.focus());
    expect(document.querySelector('[role="tooltip"]')?.textContent).toBe(line.textContent);
    Object.defineProperty(line, 'clientWidth', { value: 150 });
    await flush(measureTitle);
    expect(document.querySelector('[role="tooltip"]')).toBeNull();
    expect(line.tabIndex).toBe(-1);
  }
});

it('模型目录使用默认 12 项，下一页和切换筛选分别请求新的页码', async () => {
  const initial = window.location.href;
  window.history.replaceState(null, '', '/models');
  try {
    directoryItems = Array.from({length: 13}, (_, i) => ({
      ...customDeployment, id: 'model-' + i, name: '模型 ' + i,
    }));
    await render(<Configuration actor={actor} refresh={async () => {}} notify={() => {}}/>);
    expect(host.querySelectorAll('.model-card-name')).toHaveLength(12);
    expect(host.querySelector('.models-scroll + .directory-pagination')).toBeTruthy();
    await flush(() => findButton('模型下一页').click());
    await flush();
    expect(host.querySelectorAll('.model-card-name')).toHaveLength(1);
    await flush(() => findButton('语言').click());
    await flush();
    expect(requests.map(r => r.url).filter(url => url.startsWith('/api/deployments?'))).toEqual([
      '/api/deployments?page=1&pageSize=12&search=&capability=',
      '/api/deployments?page=2&pageSize=12&search=&capability=',
      '/api/deployments?page=1&pageSize=12&search=&capability=chat',
    ]);
  } finally {
    window.history.replaceState(null, '', initial);
  }
});

it('统一模型管理页面不含厂商与凭据标签，支持快捷预设与自定义新增模型', async () => {
  const refresh = vi.fn(async () => {});
  await render(
    <Configuration
      actor={actor}
      refresh={refresh}
      notify={(msg) => notices.push(msg)}
    />
  );

  expect(host.textContent).not.toContain('添加自定义厂商');
  expect(host.textContent).not.toContain('公共模型厂商');
  expect(host.textContent).not.toContain('凭据');

  // Open unified "新增模型" dialog and add a preset model in one step
  await flush(() => findButton('新增模型').click());
  expect(document.body.textContent).toContain('自定义兼容模型');
  expect(document.body.textContent).toContain('DeepSeek');

  await flush(() => findButton('DeepSeek').click());
  expect(lookups()).toHaveLength(0);
  const search = document.querySelector<HTMLInputElement>('input[aria-label="搜索模型 ID"]');
  expect(search?.disabled).toBe(true);
  expect(document.body.textContent).not.toContain('填写后自动向厂商获取模型列表');
  expect(document.body.textContent).not.toContain('改为自定义添加');
  await fillKey();
  expect(search?.disabled).toBe(false);
  expect(lookups()).toHaveLength(1);
  expect(lookups()[0].url).toBe('/api/provider-catalog/deepseek/models');
  const lookup = lookups()[0].body as Record<string, string>;
  expect(Object.keys(lookup).sort()).toEqual(['apiKey', 'profileId']);
  expect(lookup.apiKey === token).toBe(true);
  expect(lookup.profileId).toBe('default');
  expect(findButton('添加 0 个模型').disabled).toBe(true);
  expect(search?.placeholder).toBe('搜索 2 个模型的 ID 或能力');
  expect(document.body.textContent).not.toContain('暂不支持');
  expect(document.body.textContent).toContain('not-supported');
  await flush(() => setInput('搜索模型 ID', 'not-supported'));
  expect(document.querySelectorAll('.preset-model-row')).toHaveLength(1);
  await flush(() => setInput('搜索模型 ID', 'absent'));
  expect(document.body.textContent).toContain('没有匹配的模型');
  expect(document.querySelector('.preset-model-row')).toBeNull();
  await flush(() => setInput('搜索模型 ID', 'NEXT'));
  expect(document.querySelector('.preset-model-list')?.textContent).not.toContain('not-supported');
  await flush(() => checkbox('vendor-next').click());
  expect(search?.dispatchEvent(new KeyboardEvent('keydown', {
    key: 'Enter', bubbles: true, cancelable: true,
  }))).toBe(false);
  expect(lookups()).toHaveLength(1);
  await flush(() => findButton('添加 1 个模型').click());

  const importCall = requests.find(
    (item) => item.url === '/api/provider-catalog/deepseek/import'
  );
  expect(importCall?.method).toBe('POST');
  const { apiKey, ...importOptions } = importCall?.body as Record<string, unknown>;
  expect(apiKey === token).toBe(true);
  expect(importOptions).toEqual({
    source: 'live',
    profileId: 'default',
    modelIds: ['vendor-next'],
    idempotencyKey: expect.any(String),
  });
  expect(refresh).toHaveBeenCalled();

  // Open "新增模型" -> switch to "自定义模型" and submit
  const customToken = ['test', 'custom', 'token', '2'].join('-');
  await flush(() => findButton('新增模型').click());
  await flush(() => findButton('自定义模型').click());
  await flush(() => {
    setInput('模型名称', '自定义中转模型');
    setInput('模型 ID', 'gpt-4.1');
    setInput('上下文窗口（Token）', '131072');
    setInput('接口地址', 'https://relay.example.com/v1');
    setInput('API Key', customToken);
  });
  await flush(() => findButton('保存模型').click());

  const createCall = requests.find(
    (item) => item.url === '/api/deployments' && item.method === 'POST'
  );
  expect(createCall?.body).toMatchObject({
    name: '自定义中转模型',
    model: 'gpt-4.1',
    contextWindow: 131072,
    protocol: 'openai',
    baseUrl: 'https://relay.example.com/v1',
    apiKey: customToken,
  });
});

it.each([
  ['openai-responses', 'chat', '文本／视觉', 'OpenAI Responses'],
  ['native', 'video', '视频', '厂商原生协议'],
  ['future-protocol', 'image', '文生图', 'future-protocol'],
] as const)('编辑 %s 模型显示实际能力，改名保留原有连接', async (protocol, operation, label, protocolLabel) => {
  const deployment: Deployment = {
    ...customDeployment,
    protocol,
    config: {
      ...customDeployment.config,
      capabilities: { ...customDeployment.config.capabilities, operations: [operation] },
    },
  };
  directoryItems = [deployment];
  await render(
    <Configuration actor={actor}
      refresh={vi.fn(async () => {})} notify={vi.fn()} />
  );
  await flush(() => findButton('编辑').click());
  expect(findButton('接口协议').textContent).toContain(protocolLabel);
  const capabilities = document.querySelectorAll('#edit-model-form button[aria-pressed="true"]');
  expect([...capabilities].map((button) => button.textContent?.trim())).toEqual([label]);
  await flush(() => setInput('模型名称', '改名'));
  await flush(() => findButton('保存修改').click());
  const body = requests.find((item) => item.method === 'PUT')?.body;
  expect(body).toMatchObject({ name: '改名', capabilities: { operations: [operation] } });
  for (const field of ['protocol', 'baseUrl', 'endpointConfig', 'apiKey']) {
    expect(body).not.toHaveProperty(field);
  }
});

it('支持测试连通、编辑（留空保留原密钥）与确认删除模型', async () => {
  const refresh = vi.fn(async () => {});
  await render(
    <Configuration
      actor={actor}
      refresh={refresh}
      notify={(msg) => notices.push(msg)}
    />
  );

  // Test connectivity
  await flush(() => findButton('测试').click());
  expect(
    requests.some(
      (item) =>
        item.url === `/api/deployments/${customDeployment.id}/test` &&
        item.method === 'POST'
    )
  ).toBe(true);
  expect(notices).toContain('模型接口连接成功');

  // Edit model without re-entering API key
  await flush(() => findButton('编辑').click());
  await flush(() => setInput('模型名称', '主力模型 v2'));
  await flush(() => setInput('上下文窗口（Token）', '8192'));
  await flush(() => findButton('保存修改').click());

  const editCall = requests.find(
    (item) =>
      item.url === `/api/deployments/${customDeployment.id}` &&
      item.method === 'PUT'
  );
  expect(editCall?.body).toMatchObject({ name: '主力模型 v2', contextWindow: 8192 });
  expect((editCall?.body as Record<string, unknown>).apiKey).toBeUndefined();

  // Delete model with confirmation
  await flush(() => findButton('删除').click());
  await flush(() => findButton('确认删除').click());
  expect(
    requests.some(
      (item) =>
        item.url === `/api/deployments/${customDeployment.id}` &&
        item.method === 'DELETE'
    )
  ).toBe(true);
  expect(notices.some((msg) => msg.includes('已删除'))).toBe(true);
});

async function openVendor(name = 'DeepSeek') {
  await render(<Configuration actor={actor}
    refresh={async () => {}} notify={() => {}} />);
  await flush(() => findButton('新增模型').click());
  await flush(() => findButton(name).click());
}

async function choose(label: string, value: string) {
  await flush(() => findButton(label).click());
  await flush(() => findButton(value).click());
}

const lookups = () => requests.filter((item) => item.url.endsWith('/models'));

async function waitForLookup() {
  await act(async () => { await new Promise((resolve) => setTimeout(resolve, 550)); });
}

async function fillKey() {
  await flush(() => setInput('API Key', token));
  await waitForLookup();
}

it('每次进入都需重新填写密钥，返回和关闭时取消请求并忽略迟到的结果', { timeout: 20000 }, async () => {
  let complete!: (result: Response) => void;
  let pending: AbortSignal | null | undefined;
  discover = (_, signal) => {
    pending = signal;
    return new Promise((resolve) => { complete = resolve; });
  };
  await openVendor();
  await fillKey();
  expect(document.body.textContent).toContain('正在获取');
  await flush(() => findButton('返回选择').click());
  expect(pending?.aborted).toBe(true);
  const previous = complete;
  const block = discover;
  discover = () => Response.json(ready);
  await flush(() => findButton('DeepSeek').click());
  expect(document.querySelector<HTMLInputElement>('input[aria-label="API Key"]')?.value === '').toBe(true);
  expect(lookups()).toHaveLength(1);
  await fillKey();
  await flush(() => previous(Response.json({ models: [] })));
  expect(lookups()).toHaveLength(2);
  await flush(() => checkbox('vendor-next').click());
  discover = block;
  await flush(() => findButton('刷新模型').click());
  expect(document.body.textContent).not.toContain('vendor-next');
  expect(findButton('添加 0 个模型').disabled).toBe(true);
  expect(lookups()).toHaveLength(3);
  await flush(() => findButton('关闭新增模型').click());
  expect(pending?.aborted).toBe(true);
  await flush(() => complete(Response.json(ready)));
});

it('仅在密钥有效且输入停止后拉取，失败时允许重试，修改密钥立即清除选择', { timeout: 20000 }, async () => {
  const echo = ['discard', 'upstream', 'message'].join('-');
  discover = () => Response.json({ code: 'MODEL_DIRECTORY_AUTH_FAILED', message: echo }, { status: 422 });
  await openVendor();
  await flush(() => setInput('API Key', 'x'));
  await waitForLookup();
  expect(lookups()).toHaveLength(0);
  await flush(() => setInput('API Key', token.slice(0, -1)));
  await fillKey();
  expect(lookups()).toHaveLength(1);
  expect(document.body.textContent?.includes(echo)).toBe(false);
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('API Key');
  discover = () => Response.json(ready);
  await flush(() => findButton('重试').click());
  expect(lookups()).toHaveLength(2);
  await flush(() => checkbox('vendor-next').click());
  await flush(() => setInput('API Key', ''));
  expect(document.body.textContent).not.toContain('vendor-next');
  expect(findButton('添加 0 个模型').disabled).toBe(true);
  expect(document.querySelector<HTMLInputElement>('input[aria-label="搜索模型 ID"]')?.disabled).toBe(true);
  await flush(() => findButton('返回选择').click());
  await flush(() => findButton('自定义模型').click());
  expect(document.querySelector('input[aria-label="模型 ID"]')).not.toBeNull();
});

it('按百炼线路获取模型，修改业务空间或线路后清空选择并重新获取', { timeout: 20000 }, async () => {
  await openVendor('Qwen');
  await choose('接入线路', '专属地址');
  await flush(() => setInput('API Key', token));
  expect(lookups()).toHaveLength(0);
  await flush(() => setInput('业务空间 ID', 'invalid space'));
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('业务空间 ID');
  expect(lookups()).toHaveLength(0);
  await flush(() => setInput('业务空间 ID', 'space-id'));
  await waitForLookup();
  const first = lookups()[0].body as Record<string, string>;
  expect(first.apiKey === token).toBe(true);
  expect(first.workspaceId).toBe('space-id');
  expect(first.profileId).toBe('business-cn');
  await flush(() => checkbox('vendor-next').click());
  await flush(() => setInput('业务空间 ID', ''));
  expect(findButton('添加 0 个模型').disabled).toBe(true);
  await choose('接入线路', '公共地址');
  await waitForLookup();
  const second = lookups()[1].body as Record<string, string>;
  expect(second.profileId).toBe('public-cn');
  expect(second.workspaceId).toBeUndefined();
  expect(second.credentialId).toBeUndefined();
  await flush(() => checkbox('vendor-next').click());
  await flush(() => findButton('添加 1 个模型').click());
  const imported = requests.find((item) => item.url === '/api/provider-catalog/qwen/import')?.body as Record<string, unknown>;
  expect(imported.source).toBe('live');
  expect(imported.modelIds).toEqual(['vendor-next']);
  expect(imported.profileId).toBe('public-cn');
  expect(imported.apiKey === token).toBe(true);
  expect(imported.workspaceId).toBeUndefined();
  expect(imported.credentialId).toBeUndefined();
});

it('百炼按型号、分隔符和能力联想，保留跨搜索的选择', { timeout: 20000 }, async () => {
  discover = () => Response.json({ models: [
    { id: 'qwen-max', operations: ['chat'] },
    { id: 'text-embedding-v4', operations: ['embedding'] },
    { id: 'gte-rerank-v2', operations: ['rerank'] },
    { id: 'vendor-special', operations: [] },
  ] });
  await openVendor('Qwen');
  await fillKey();
  const ids = () => [...document.querySelectorAll('.preset-model-row strong')].map(row => row.textContent);
  await flush(() => setInput('搜索模型 ID', 'E'));
  expect(ids()[0]).toBe('text-embedding-v4');
  await flush(() => setInput('搜索模型 ID', 'Text'));
  expect(ids()[0]).toBe('text-embedding-v4');
  await flush(() => setInput('搜索模型 ID', '向量'));
  expect(ids()).toEqual(['text-embedding-v4']);
  await flush(() => checkbox('text-embedding-v4').click());
  await flush(() => setInput('搜索模型 ID', 'Re Rank'));
  expect(ids()).toEqual(['gte-rerank-v2']);
  await flush(() => findButton('全选搜索结果').click());
  await flush(() => setInput('搜索模型 ID', ''));
  expect(ids()[0]).toBe('qwen-max');
  expect(lookups()).toHaveLength(1);
  await flush(() => findButton('添加 2 个模型').click());
  expect(requests.find(r => r.url.endsWith('/qwen/import'))?.body).toMatchObject({
    modelIds: ['text-embedding-v4', 'gte-rerank-v2'],
  });
});

it('未识别型号可以选择厂商接入能力，不能静默按聊天导入', { timeout: 20000 }, async () => {
  discover = () => Response.json({ models: [{ id: 'future', operations: [] }] });
  await openVendor();
  await fillKey();
  await flush(() => checkbox('future').click());
  expect(findButton('请选择接入能力').disabled).toBe(true);
  await choose('future 接入能力', '文本／视觉');
  await flush(() => findButton('添加 1 个模型').click());
  expect(requests.find(r => r.url.endsWith('/deepseek/import'))?.body).toMatchObject({
    modelIds: ['future'], routeChoices: { future: 'chat' },
  });
});

it('厂商返回空列表时禁用搜索并允许刷新', { timeout: 20000 }, async () => {
  discover = () => Response.json({ models: [] });
  await openVendor();
  await fillKey();
  expect(document.body.textContent).toContain('厂商未返回可用模型');
  expect(document.querySelector('.preset-model-row')).toBeNull();
  expect(document.querySelector<HTMLInputElement>('input[aria-label="搜索模型 ID"]')?.disabled).toBe(true);
  expect(findButton('添加 0 个模型').disabled).toBe(true);
  discover = () => Response.json(ready);
  await flush(() => findButton('刷新模型').click());
  expect(checkbox('vendor-next').checked).toBe(false);
});

it('单次最多添加 100 个模型，批量选择遵循搜索范围并排除未适配模型', { timeout: 20000 }, async () => {
  const items = Array.from({ length: 100 }, (_, index) => ({ id: `batch-${index}`, operations: ['chat'] }));
  discover = () => Response.json({
    ...ready,
    models: [...items, { id: 'batch-other', operations: [] }, { id: 'extra', operations: ['chat'] }],
  });
  await openVendor();
  await fillKey();
  await flush(() => setInput('搜索模型 ID', 'batch'));
  await flush(() => findButton('全选搜索结果').click());
  expect(findButton('添加 100 个模型').disabled).toBe(false);
  expect(document.querySelectorAll('.preset-model-row')).toHaveLength(101);
  expect(document.body.textContent).toContain('batch-other');
  await flush(() => setInput('搜索模型 ID', ''));
  expect(checkbox('extra').disabled).toBe(true);
  await flush(() => checkbox('batch-0').click());
  expect(checkbox('extra').disabled).toBe(false);
});
