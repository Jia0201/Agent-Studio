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
      models: [
        {
          id: 'deepseek-v4-pro',
          displayName: 'deepseek-v4-pro',
          recommended: true,
          routeIds: ['chat'],
        },
        {
          id: 'deepseek-v4-flash',
          displayName: 'deepseek-v4-flash',
          recommended: true,
          routeIds: ['chat'],
        },
      ],
    },
  ],
};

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

const toolbar = { sidebarOpen: true, openSidebar: () => {} };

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
  notices = [];

  vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
    const method = init?.method ?? 'GET';
    const body = init?.body ? JSON.parse(String(init.body)) : undefined;
    requests.push({ url, method, body });
    if (url === '/api/provider-catalog') return Response.json(catalog);
    if (url === '/api/model-default') {
      return Response.json({
        deploymentId: null,
        models: [
          {
            id: customDeployment.id,
            name: customDeployment.name,
            model: customDeployment.config.model,
          },
        ],
      });
    }
    if (url === '/api/provider-catalog/deepseek/import' && method === 'POST') {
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

it('统一模型管理页面不含厂商与凭据标签，支持快捷预设与自定义新增模型', async () => {
  const refresh = vi.fn(async () => {});
  await render(
    <Configuration
      actor={actor}
      topbar={toolbar}
      deployments={[customDeployment]}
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

  const presetToken = ['test', 'preset', 'token', '1'].join('-');
  await flush(() => findButton('DeepSeek').click());
  await flush(() => setInput('API Key', presetToken));
  await flush(() => findButton('添加 2 个模型').click());

  const importCall = requests.find(
    (item) => item.url === '/api/provider-catalog/deepseek/import'
  );
  expect(importCall?.method).toBe('POST');
  expect(importCall?.body).toMatchObject({
    profileId: 'default',
    apiKey: presetToken,
    modelIds: ['deepseek-v4-pro', 'deepseek-v4-flash'],
  });
  expect(refresh).toHaveBeenCalled();

  // Open "新增模型" -> switch to "自定义模型" and submit
  const customToken = ['test', 'custom', 'token', '2'].join('-');
  await flush(() => findButton('新增模型').click());
  await flush(() => findButton('自定义模型').click());
  await flush(() => {
    setInput('模型名称', '自定义中转模型');
    setInput('模型 ID', 'gpt-4.1');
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
    protocol: 'openai',
    baseUrl: 'https://relay.example.com/v1',
    apiKey: customToken,
  });
});

it('支持测试连通、编辑（留空保留原密钥）与确认删除模型', async () => {
  const refresh = vi.fn(async () => {});
  await render(
    <Configuration
      actor={actor}
      topbar={toolbar}
      deployments={[customDeployment]}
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
  await flush(() => findButton('保存修改').click());

  const editCall = requests.find(
    (item) =>
      item.url === `/api/deployments/${customDeployment.id}` &&
      item.method === 'PUT'
  );
  expect(editCall?.body).toMatchObject({ name: '主力模型 v2' });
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
