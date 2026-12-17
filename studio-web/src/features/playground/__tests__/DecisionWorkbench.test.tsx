// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Workbench } from '@/features/playground/Workbench';
import type { Credential, Deployment, Provider } from '@/shared/api/client';

vi.mock('@/features/playground/DebugPanel', () => ({ DebugPanel: () => null }));

const chatDeployment = {
  id: '11111111-1111-4111-8111-111111111111',
  name: '语言模型',
  providerId: 'p-openai',
  credentialId: 'c-openai',
  protocol: 'openai',
  available: true,
  version: 1,
  config: {
    name: '语言模型',
    providerId: 'p-openai',
    credentialId: 'c-openai',
    endpointConfig: {},
    model: 'gpt-controlled',
    capabilities: {
      operations: ['chat', 'image', 'audio', 'video'],
      parameters: ['size', 'duration'],
      vision: false,
      cancel: true,
    },
    parameters: {},
  },
} as Deployment;

const jevDeployment = {
  id: '22222222-2222-4222-8222-222222222222',
  name: 'JEV 决策模型',
  providerId: 'p-jev',
  credentialId: 'c-jev',
  protocol: 'jev',
  available: true,
  version: 1,
  config: {
    name: 'JEV 决策模型',
    providerId: 'p-jev',
    credentialId: 'c-jev',
    endpointConfig: {},
    model: 'jev-latest',
    capabilities: {
      operations: ['decision'],
      parameters: [],
      vision: false,
      cancel: false,
    },
    parameters: {},
  },
} as Deployment;

const providers: Provider[] = [
  {
    id: 'p-openai',
    name: 'OpenAI',
    protocol: 'openai',
    baseUrl: 'https://not-contacted.example.test/v1',
  },
  {
    id: 'p-jev',
    name: 'TypeSafe AI Jev',
    protocol: 'jev',
    baseUrl: 'https://api.typesafe.ai/v1',
  },
];

const credentials: Credential[] = [
  {
    id: 'c-openai',
    providerId: 'p-openai',
    alias: 'c1',
    mask: 'configured',
    enabled: true,
    revoked: false,
  },
  {
    id: 'c-jev',
    providerId: 'p-jev',
    alias: 'c2',
    mask: 'configured',
    enabled: true,
    revoked: false,
  },
];

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });

let root: Root;
let host: HTMLDivElement;
let client: QueryClient;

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
  client = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: 0 } },
  });
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.unstubAllGlobals();
});

async function flush(action?: () => void) {
  await act(async () => {
    action?.();
    await new Promise((resolve) => setTimeout(resolve, 15));
  });
}

function renderWorkbench(route: 'chat' | 'image' | 'audio' | 'video' | 'decision') {
  return flush(() =>
    root.render(
      createElement(
        QueryClientProvider,
        { client },
        createElement(Workbench, {
          route,
          visible: true,
          isAdmin: false,
          sidebarOpen: true,
          onOpenSidebar: () => {},
          environment: '',
          role: '成员',
          mockEnabled: false,
          deployments: [chatDeployment, jevDeployment],
          providers,
          credentials,
          runs: [],
          upsert: () => {},
          reconnecting: [],
          notify: () => {},
          onConfigure: () => {},
        })
      )
    )
  );
}

describe('Session Assets removal, Media Studio UI, and JEV Decision Testbench', () => {
  it('removes Session Assets UI from chat and media workbenches', async () => {
    for (const route of ['chat', 'image', 'audio', 'video'] as const) {
      await renderWorkbench(route);
      expect(host.textContent).not.toContain('会话资产');
      expect(host.textContent).not.toContain('本会话资产');
    }
  });

  it('renders redesigned split media studio controls for image and video', async () => {
    await renderWorkbench('image');
    expect(host.querySelector('.media-section-card')).not.toBeNull();
    expect(host.querySelector('.media-ratio-grid')).not.toBeNull();
    expect(host.querySelectorAll('.media-prompt-chip').length).toBeGreaterThan(0);

    await renderWorkbench('video');
    expect(host.querySelector('.media-section-card')).not.toBeNull();
    expect(host.querySelector('.media-ratio-grid')).not.toBeNull();
    expect(host.querySelector('.topbar-mode-label')).toBeNull();
  });

  it('submits JEV decision request without temperature and renders calibrated answers faithfully', async () => {
    let sentBody: Record<string, unknown> = {};
    const fetchMock = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
      if (String(url) === '/api/decision/run') {
        sentBody = JSON.parse(String(init?.body ?? '{}'));
        return json({
          deploymentId: jevDeployment.id,
          requestedModel: 'jev-latest',
          model: 'jev-2026-04-01',
          answers: {
            route: {
              type: 'choice',
              choice: 'order',
              confidence: 0.92,
              probabilities: { order: 0.92, knowledge: 0.05, clarify: 0.03 },
            },
            urgency: {
              type: 'score',
              score: 1.85,
              confidence: 0.81,
              legend: { '0': '低优先级', '1': '中优先级', '2': '高优先级' },
              probabilities: { '0': 0.04, '1': 0.12, '2': 0.84 },
            },
            mentions_refund: {
              type: 'noul',
              noul: 0.94,
            },
          },
          usage: null,
          latencyMs: 142,
          endpointUrl: 'https://api.typesafe.ai/v1/systemone',
          requestPayload: sentBody,
          rawResponse: {},
        });
      }
      throw new Error('Unexpected fetch ' + String(url));
    });
    vi.stubGlobal('fetch', fetchMock);

    await renderWorkbench('decision');
    expect(host.textContent).toContain('JEV 模型连接');
    expect(host.querySelector('.topbar-mode-label')).toBeNull();
    expect(host.textContent).not.toContain('会话资产');

    const runButton = [...host.querySelectorAll('button')].find((b) =>
      b.textContent?.includes('运行决策测试')
    );
    expect(runButton).toBeDefined();
    await flush(() => runButton!.click());
    await flush();

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(sentBody.deploymentId).toBe(jevDeployment.id);
    expect(sentBody).not.toHaveProperty('temperature');
    expect(sentBody.questions).toHaveProperty('route');
    expect(sentBody.questions).toHaveProperty('urgency');
    expect(sentBody.questions).toHaveProperty('mentions_refund');

    expect(host.textContent).toContain('jev-2026-04-01');
    expect(host.textContent).toContain('142 ms');
    expect(host.textContent).toContain('未知');
    expect(host.textContent).toContain('92.0%');
    expect(host.textContent).toContain('1.85');
    expect(host.textContent).toContain('94.0%');
    expect(host.textContent).toContain('为真概率（无独立 confidence 字段）');

    const noulCard = [...host.querySelectorAll('.decision-answer-card')].find((card) =>
      card.textContent?.includes('mentions_refund')
    );
    expect(noulCard?.querySelector('.decision-confidence')).toBeNull();
  });
});
