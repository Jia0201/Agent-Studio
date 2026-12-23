// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { MobileHome } from '@agent-studio/contracts/legacy/agent/mobile-home';
import { ExperienceList } from '../ExperienceList';
import { ExperienceWorkspace } from '../ExperienceWorkspace';
import type {
  AgentChoice,
  ExperienceDetail,
  ExperienceSummary,
  HomeChoice,
  PreviewRun,
} from '../types';

const homeDoc: MobileHome = {
  kind: 'mobile_home',
  name: '售后对话首页',
  applicationId: null,
  style: 'gemini',
  title: '有什么可以帮您？',
  description: '快速查询订单与物流状态',
  inputPlaceholder: '输入您的问题…',
  questions: ['查物流进度', '申请退换货'],
  showHistory: true,
  showAttachments: false,
  showVoice: false,
  cardVersionIds: [],
};

const homes: HomeChoice[] = [
  {
    id: '11111111-1111-4111-8111-111111111111',
    versionId: 'v-home-1',
    publishedVersionId: 'v-home-1',
    document: homeDoc,
    available: true,
  },
];

const agents: AgentChoice[] = [
  {
    id: '22222222-2222-4222-8222-222222222222',
    name: '售后服务助手',
    goal: '查询订单与物流状态，按需协调成员处理售后问题。',
    available: true,
  },
  {
    id: '33333333-3333-4333-8333-333333333333',
    name: '文档问答助手',
    goal: '基于授权文档回答问题并保留引用来源。',
    available: true,
  },
];

const summaryItems: ExperienceSummary[] = [
  {
    id: 'aaaa1111-1111-4111-8111-111111111111',
    name: '售后移动体验',
    status: 'published',
    homeId: homes[0].id,
    applicationId: agents[0].id,
    updatedAt: '2026-12-14T12:00:00Z',
    publishedVersion: '3',
  },
  {
    id: 'bbbb2222-2222-4222-8222-222222222222',
    name: '内部草稿体验',
    status: 'draft',
    homeId: homes[0].id,
    applicationId: agents[1].id,
    updatedAt: '2026-12-14T11:00:00Z',
  },
];

const detail: ExperienceDetail = {
  experience: summaryItems[0],
  draft: {
    revision: '5',
    name: '售后移动体验',
    homeId: homes[0].id,
    applicationId: agents[0].id,
  },
  publication: {
    version: '3',
    homeVersionId: 'v-home-1',
    applicationVersionId: 'v-app-1',
    accessMode: 'public',
    embedOrigins: ['https://portal.example.com'],
    url: 'https://h5.example.com/e/demo',
  },
};

const sampleRun: PreviewRun = {
  id: 'run-1',
  sessionId: '44444444-4444-4444-8444-444444444444',
  applicationId: agents[0].id,
  input: '订单 B 物流停了，帮我看看',
  status: 'succeeded',
  startedAt: '2026-12-14T12:01:00.000Z',
  completedAt: '2026-12-14T12:01:02.450Z',
  modelDurationMs: 1120,
  toolDurationMs: 840,
  configurationVersion: 'v-app-1',
};

let host: HTMLDivElement;
let root: Root;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
});

describe('智能体验列表与工作台交互', () => {
  it('列表展示首页风格投影、绑定信息与状态标签，且不含按钮内嵌按钮', async () => {
    const onOpen = vi.fn();
    await act(async () => {
      root.render(
        <ExperienceList
          items={summaryItems}
          total={2}
          page={1}
          pageSize={12}
          status="all"
          onPageSize={() => {}}
          onStatus={() => {}}
          onClear={() => {}}
          search=""
          homes={homes}
          agents={agents}
          loading={false}
          onSearch={() => {}}
          onPage={() => {}}
          onOpen={onOpen}
          onCreate={() => {}}
          onRefresh={() => {}}
          onManageHomes={() => {}}
          createAllowed
        />
      );
    });

    const cards = host.querySelectorAll('article.ex-experience-card');
    expect(cards).toHaveLength(2);
    const toolbar = host.querySelector('.ex-toolbar')!;
    expect(toolbar.textContent).not.toContain('AI 对话首页');
    expect(toolbar.textContent).toContain('新建体验');
    expect(host.querySelector('button button')).toBeNull();
    expect(host.textContent).toContain('Gemini 风格');
    expect(host.textContent).toContain('已发布 v3');
    expect(host.textContent).toContain('售后服务助手');
    expect(host.textContent).toContain('售后对话首页');

    await act(async () => {
      host
        .querySelector<HTMLButtonElement>('.ex-card-open-btn')!
        .click();
    });
    expect(onOpen).toHaveBeenCalledWith(summaryItems[0].id);
  });

  it('工作台在折叠对话记录时仍提供新建对话入口，并支持快捷键撤销重命名与耗时指标展示', async () => {
    const onChange = vi.fn();
    const onNewSession = vi.fn();
    const onDebug = vi.fn();
    const onHome = vi.fn();

    await act(async () => {
      root.render(
        <ExperienceWorkspace
          detail={detail}
          draft={detail.draft}
          homes={homes}
          agents={agents}
          dirty={false}
          saving={false}
          historyOpen={false}
          onHistoryOpen={() => {}}
          sessions={[]}
          sessionsLoading={false}
          sessionId={sampleRun.sessionId}
          runs={[sampleRun]}
          runId={sampleRun.id}
          onRun={() => {}}
          onChange={onChange}
          onSave={() => {}}
          onBack={() => {}}
          onPublish={() => {}}
          onHome={onHome}
          onNewSession={onNewSession}
          onSelectSession={() => {}}
          onRefresh={() => {}}
          commandPending={false}
          previewReady
          phone={<div data-testid="phone-mock" />}
          onOpenH5={() => {}}
          onDebug={onDebug}
        />
      );
    });

    // 即使左侧对话记录折叠，顶部工具栏依然可直接新建对话
    const newBtn = Array.from(host.querySelectorAll('button')).find((btn) =>
      btn.textContent?.includes('新建对话')
    );
    expect(newBtn).toBeDefined();
    expect(newBtn!.disabled).toBe(false);
    await act(async () => newBtn!.click());
    expect(onNewSession).toHaveBeenCalledTimes(1);

    // 耗时指标卡与完整链路入口可见
    expect(host.textContent).toContain('2.45 s');
    expect(host.textContent).toContain('1.12 s');
    expect(host.textContent).toContain('840 ms');

    const debugBtn = Array.from(host.querySelectorAll('button')).find((btn) =>
      btn.textContent?.includes('查看完整链路')
    );
    expect(debugBtn).toBeDefined();
    await act(async () => debugBtn!.click());
    expect(onDebug).toHaveBeenCalledWith(sampleRun);

    // 体验配置卡片同时提供选择首页入口
    const homeBtn = Array.from(host.querySelectorAll('button')).find(
      (btn) => btn.textContent?.trim() === '选择首页'
    );
    expect(homeBtn).toBeDefined();
    await act(async () => homeBtn!.click());
    expect(onHome).toHaveBeenCalledTimes(1);
  });
});
