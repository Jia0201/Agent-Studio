// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Workbench } from '@/features/playground/Workbench';
import { instantiateScenario, SCENARIOS, validateQuestions } from '../decisionDraft';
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

function renderWorkbench(route: 'chat' | 'image' | 'audio' | 'video' | 'decision',
  deployments: Deployment[] = [chatDeployment, jevDeployment]) {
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
          deployments,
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

async function selectDecisionModel(model = jevDeployment.config.model) {
  await flush(() => host.querySelector<HTMLButtonElement>('.decision-fields .model-picker-trigger')!.click());
  const option = [...document.querySelectorAll<HTMLButtonElement>('[role="option"]')]
    .find(item => item.textContent?.includes(model));
  expect(option).toBeDefined();
  await flush(() => option!.click());
}

describe('Session Assets removal, Media Studio UI, and JEV Decision Testbench', () => {
  it('keeps the JEV picker above Query and never runs an unselected or removed version', async () => {
    const next = { ...jevDeployment, id: '33333333-3333-4333-8333-333333333333',
      config: { ...jevDeployment.config, model: 'jev-next' } };
    const request = vi.fn(async () => json({deploymentId: next.id, answers: {decision: {choice: 'option_1'}}}));
    vi.stubGlobal('fetch', request);
    const run = () => host.querySelector<HTMLButtonElement>('.decision-run-btn')!;
    const picker = () => host.querySelector<HTMLButtonElement>('.decision-fields .model-picker-trigger')!;
    await renderWorkbench('decision', [
      chatDeployment,
      { ...jevDeployment, available: false },
      { ...jevDeployment, id: 'no-key', apiKeyConfigured: false },
      { ...jevDeployment, id: 'mock', protocol: 'mock' },
    ]);
    expect(host.textContent).not.toContain('配置 JEV 模型');
    expect(picker().disabled).toBe(true);
    expect(picker().textContent).toBe('');
    expect(run().disabled).toBe(true);
    await renderWorkbench('decision', [chatDeployment, jevDeployment, next]);
    expect(host.textContent).not.toContain('配置模型');
    expect(picker().textContent).toBe('');
    expect(picker().disabled).toBe(false);
    expect(picker().compareDocumentPosition(host.querySelector('[aria-label="用户 Query"]')!)
      & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    await flush(() => [...host.querySelectorAll('button')].find(b => b.textContent === '填入示例')!.click());
    expect(run().disabled).toBe(true);
    await flush(() => run().click());
    expect(request).not.toHaveBeenCalled();
    await selectDecisionModel(next.config.model);
    expect(picker().textContent).toContain('jev-next');
    await flush(() => run().click());
    expect(request).toHaveBeenCalledTimes(1);
    expect(request).toHaveBeenCalledWith('/api/decision/run', expect.objectContaining({
      body: expect.stringContaining(next.id),
    }));
    await renderWorkbench('decision', [jevDeployment]);
    expect(run().disabled).toBe(true);
    expect(picker().textContent).toBe('');
    expect(host.querySelector('.decision-winner')).toBeNull();
    await renderWorkbench('decision', [jevDeployment, next]);
    expect(picker().textContent).toBe('');
    expect(run().disabled).toBe(true);
    await flush(() => run().click());
    expect(request).toHaveBeenCalledTimes(1);
  });

  it('rejects incomplete and overlapping advanced rules before object keys can overwrite each other', () => {
    const {questions} = instantiateScenario(SCENARIOS[0]);
    const [route, score] = questions;
    expect(validateQuestions(questions)).toBe('');
    expect(validateQuestions([route, {...score, id:' route '}])).toContain('重复');
    expect(validateQuestions([{...route, id:'__proto__'}])).toContain('保留名称');
    expect(validateQuestions([{...route, options:[route.options[0], route.options[0]]}])).toContain('重名');
    expect(validateQuestions([{...score, levels:['低', ' ']}])).toContain('第 2 个评分等级');
    expect(validateQuestions([{...score, levels:Array(11).fill('高')}])).toContain('2 至 10');
  });

  it('retains the input when a vendor returns an unrecognized choice', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => json({
      deploymentId:jevDeployment.id, answers:{decision:{choice:'missing'}},
    })));
    await renderWorkbench('decision');
    await selectDecisionModel();
    await flush(() => [...host.querySelectorAll('button')].find(b => b.textContent === '填入示例')!.click());
    await flush(() => host.querySelector<HTMLButtonElement>('.decision-run-btn')!.click());
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('没有返回有效的候选项');
    expect(host.querySelector('.decision-winner')).toBeNull();
    expect(host.querySelectorAll('.decision-option')).toHaveLength(3);
  });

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

  it('opens a blank choice form, keeps it when switching modes, and submits the selected text', async () => {
    const request = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
      expect(String(url)).toBe('/api/decision/run');
      const body = JSON.parse(String(init?.body));
      expect(body).toEqual({
        deploymentId: jevDeployment.id,
        state: host.querySelector('textarea')!.value,
        questions: {decision: {type: 'choice', instructions:host.querySelectorAll('textarea')[1].value,
          criteria: {option_1:'售前咨询', option_2:'物流查询', option_3:'退换货服务'}}},
      });
      return json({deploymentId:jevDeployment.id, model:'jev', usage:{input_tokens:0},
        latencyMs:10, answers:{decision:{choice:'option_2', probabilities:{option_2:1,option_3:0}}}});
    });
    vi.stubGlobal('fetch', request);
    await renderWorkbench('decision');
    const click = (text: string) => flush(() =>
      [...host.querySelectorAll('button')].find(button => button.textContent?.trim() === text)!.click());
    expect(host.querySelectorAll('.decision-option')).toHaveLength(2);
    expect(host.querySelector('[aria-label="问题标识"]')).toBeNull();
    await selectDecisionModel();
    await click('运行决策');
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('用户 Query');
    expect(request).not.toHaveBeenCalled();
    await click('填入示例');
    await click('高级模式');
    await click('单选决策');
    expect(host.querySelectorAll('.decision-option')).toHaveLength(3);
    await click('运行决策');
    expect(request).toHaveBeenCalledTimes(1);
    expect(host.querySelector('.decision-winner')?.textContent).toBe('物流查询');
    expect(host.querySelector('.decision-bars')?.textContent).toContain('0.0%');
    await click('清空输入');
    expect(host.querySelector('.decision-winner')).toBeNull();
    expect(host.querySelector('textarea')?.value).toBe('');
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
    expect(host.querySelector<HTMLButtonElement>('.decision-run-btn')!.disabled).toBe(true);
    await flush(() => [...host.querySelectorAll('button')].find(b => b.textContent === '高级模式')!.click());
    await selectDecisionModel();
    expect(host.querySelector('.topbar-mode-label')).toBeNull();
    expect(host.textContent).not.toContain('会话资产');

    const runButton = [...host.querySelectorAll('button')].find((b) =>
      b.textContent?.includes('运行决策')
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
    expect(host.textContent).toContain('为真概率');

    const noulCard = [...host.querySelectorAll('.decision-answer-card')].find((card) =>
      card.textContent?.includes('mentions_refund')
    );
    expect(noulCard?.querySelector('.decision-confidence')).toBeNull();
  });
});
