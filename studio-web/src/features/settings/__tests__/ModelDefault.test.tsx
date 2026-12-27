// @vitest-environment jsdom
import { act, type ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { AgentStudioRoute } from '@/features/agents/AgentStudioRoute';
import { modelDefaultQuery, type ModelDefault } from '@/shared/api/modelDefault';
import type { Actor, Deployment } from '@/shared/api/client';
import { Configuration } from '../Configuration';

const actor: Actor = {
  userId: 'user-a', workspaceId: 'workspace-a', workspaceName: '我的空间',
  role: 'member', environment: 'test', mockEnabled: false,
};
const primary = '00000000-0000-4000-8000-000000000001';
const secondary = '00000000-0000-4000-8000-000000000002';
const models = [
  { id: primary, name: '客服', model: 'chat-a' },
  { id: secondary, name: '分析', model: 'chat-b' },
];
const deployments: Deployment[] = [...models, { id: 'disabled', name: '失效', model: 'removed' }]
  .map(({ id, name, model }) => ({
    id, name, version: 1, providerId: 'provider', credentialId: 'credential',
    publicModelVersionId: id === primary ? 'catalog-version' : null,
    protocol: 'openai' as const,
    baseUrl: 'https://api.example.test/v1',
    sourceName: id === primary ? 'Qwen · 百炼' : 'OpenAI 兼容',
    apiKeyConfigured: id !== 'disabled',
    available: id !== 'disabled',
    config: {
      name, model, providerId: 'provider', credentialId: 'credential',
      capabilities: { operations: ['chat'], cancel: false, vision: false, parameters: [] },
      parameters: {}, endpointConfig: {},
    },
  }));
const toolbar = { sidebarOpen: true, openSidebar: () => {} };
const key = modelDefaultQuery(actor).queryKey;
const builderKey = ['agent-builder', 'sessions', actor.userId, actor.workspaceId];
let client: QueryClient;
let root: Root;
let host: HTMLDivElement;
let current: ModelDefault;
let writes: unknown[];
let failWrite: number | undefined;
let get: () => Response | Promise<Response>;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  client.setQueryData(['actor'], actor);
  client.setQueryData(builderKey, { items: [] });
  writes = [];
  failWrite = undefined;
  current = { deploymentId: null, models };
  get = () => Response.json(current);
  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    if (url.startsWith('/api/deployments?')) return Response.json({ items: deployments, total: deployments.length, page: 1, pageSize: 12 });
    if (url === '/api/deployments') return Response.json(deployments);
    if (url === '/api/provider-catalog') return Response.json({ providers: [] });
    if (url !== '/api/model-default') throw new Error('Unexpected API ' + url);
    if (init?.method !== 'PUT') return get();
    expect(new Headers(init.headers).get('X-Studio-Request')).toBe('1');
    const request = JSON.parse(String(init.body));
    writes.push(request);
    if (failWrite) {
      if (failWrite === 400) current = { deploymentId: null, models: models.slice(1) };
      return Response.json({ error: failWrite === 400 ? 'MODEL_DEFAULT_UNAVAILABLE' : 'MODEL_DEFAULT_SCHEMA_REQUIRED' },
        { status: failWrite });
    }
    current = { ...current, deploymentId: request.deploymentId };
    return Response.json(current);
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
    await new Promise(resolve => setTimeout(resolve, 15));
  });
}

async function render(node: ReactNode) {
  await flush(() => root.render(<QueryClientProvider client={client}>{node}</QueryClientProvider>));
  await flush();
}

function manager() {
  return render(<Configuration actor={actor} refresh={async () => {}} notify={() => {}} />);
}

function button(name: string) {
  const node = [...document.querySelectorAll('button')].find(el =>
    el.getAttribute('aria-label') === name || el.textContent?.trim() === name);
  if (!node) throw new Error('没有找到按钮 ' + name);
  return node;
}

async function click(name: string) {
  await flush(() => button(name).click());
  await flush();
}

it('只允许选择接口列出的模型，更新个人默认并刷新模型列表和创建助手缓存，并支持明确清除', {timeout: 30000}, async () => {
  const other = modelDefaultQuery({ ...actor, workspaceId: 'workspace-b' }).queryKey;
  client.setQueryData(other, { models, deploymentId: secondary });
  client.setQueryData(['deployments'], deployments);
  await manager();
  expect(host.querySelector('.model-default')).toBeNull();
  expect(host.textContent).not.toContain('添加自定义厂商');
  expect(host.textContent).not.toContain('凭据');
  const actions = host.querySelector(`[data-model-id="${primary}"] footer.model-card-footer`)!;
  expect(actions.querySelector('.model-card-footer-left button')?.textContent?.trim()).toBe('默认');
  expect([...actions.querySelectorAll('.model-card-footer-right button')].map(button => button.textContent?.trim()))
    .toEqual(['编辑', '删除']);
  expect(host.querySelector('[data-model-id="disabled"]')?.textContent).not.toContain('默认');
  await click('设为我的默认模型');
  expect(client.getQueryData(key)).toEqual({ models, deploymentId: primary });
  expect(client.getQueryState(builderKey)?.isInvalidated).toBe(true);
  expect(client.getQueryState(['deployments'])?.isInvalidated).toBe(true);
  expect(host.querySelector(`[data-model-id="${primary}"]`)?.textContent).toContain('我的默认');
  expect(host.querySelector(`[data-model-id="${primary}"] .model-btn-default-active`)?.textContent?.trim()).toBe('取消默认');
  const secondBtn = host.querySelector<HTMLButtonElement>(`[data-model-id="${secondary}"] button[aria-label="设为我的默认模型"]`)!;
  await flush(() => secondBtn.click());
  await flush();
  await click('取消默认');
  expect(writes).toEqual([{ deploymentId: primary }, { deploymentId: secondary }, { deploymentId: null }]);
  expect(host.textContent).not.toContain('我的默认');
  expect(client.getQueryData(other)).toEqual({ models, deploymentId: secondary });
});

it('默认模型接口返回聊天协议错误时显示可操作提示', async () => {
  get = () => Response.json({code: 'AGENT_MODEL_PROTOCOL_UNSUPPORTED'}, {status: 422});
  await manager();
  const message = host.querySelector('[role="alert"]')?.textContent;
  expect(message).toContain('「模型管理」');
  expect(message).toContain('OpenAI Responses');
  expect(message).not.toContain('AGENT_MODEL_PROTOCOL_UNSUPPORTED');
  expect(writes).toEqual([]);
});

it('选择已经失效时重新读取可用部署，不重发或保留旧默认', async () => {
  failWrite = 400;
  await manager();
  await click('设为我的默认模型');
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('已不可用');
  expect(host.querySelector(`[data-model-id="${primary}"]`)?.textContent).not.toContain('默认');
  expect(writes).toHaveLength(1);
});

it('旧库无法写入时保留原有选择，并提供升级引导', async () => {
  failWrite = 503;
  current.deploymentId = primary;
  await manager();
  await click('取消默认');
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('数据库升级');
  expect(host.querySelector(`[data-model-id="${primary}"]`)?.textContent).toContain('我的默认');
  expect(writes).toHaveLength(1);
});

it('没有可用模型时不显示旧选择，不提交自动清除', async () => {
  current = { deploymentId: null, models: [] };
  await manager();
  expect(host.textContent).not.toContain('取消默认');
  expect(writes).toEqual([]);
});

it('空白新建 Agent 预填可用的默认模型，直接离开不触发未保存提示', async () => {
  current.deploymentId = primary;
  await render(<AgentStudioRoute {...toolbar} view="create" />);
  expect(button('Agent 模型').textContent).toContain('客服');
  expect(window.dispatchEvent(new Event('beforeunload', { cancelable: true }))).toBe(true);
  expect(writes).toEqual([]);
});

it('迟到的个人默认和后续刷新都不能覆盖用户手选或主动清空', {timeout: 30000}, async () => {
  let release!: (result: Response) => void;
  const deferred = new Promise<Response>(resolve => { release = resolve; });
  get = () => deferred;
  await render(<AgentStudioRoute {...toolbar} view="create" />);
  await click('Agent 模型');
  await click('分析 · chat-b');
  await flush(() => release(Response.json({ deploymentId: primary, models })));
  expect(button('Agent 模型').textContent).toContain('分析');
  await click('Agent 模型');
  await click('选择模型（可稍后配置）');
  await flush(() => client.setQueryData(key, { deploymentId: secondary, models }));
  expect(button('Agent 模型').textContent).toContain('选择模型');
  expect(writes).toEqual([]);
});
