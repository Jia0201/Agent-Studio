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
  traceId: 'a123456789abcdef0123456789abcdef',
  hasActions: true,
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
  it('列表保留首页预览与状态，标题下不再重复展示两行绑定信息', async () => {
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
    expect(host.textContent).not.toContain('Gemini 风格');
    expect(host.querySelector('.mh-card-preview .mh-phone--gemini')).not.toBeNull();
    expect(host.textContent).toContain('已发布 v3');
    expect(host.textContent).not.toContain('售后服务助手');
    expect(cards[0].querySelector('.ex-card-content')?.textContent).not.toContain('售后对话首页');
    expect(cards[0].querySelector('.mh-phone-title')?.textContent).toBe('售后对话首页');
    expect(cards[0].querySelector('.mh-phone button, .mh-phone-input-preview')).toBeNull();

    const footer = cards[0].querySelector('footer.directory-card-footer')!;
    expect(footer.firstElementChild?.getAttribute('datetime')).toBe(summaryItems[0].updatedAt);
    expect(footer.querySelectorAll('button')).toHaveLength(1);
    const open = footer.querySelector<HTMLButtonElement>('.studio-card-open-btn')!;
    expect(open.textContent?.trim()).toBe('进入体验');
    await act(async () => open.click());
    expect(onOpen).toHaveBeenCalledWith(summaryItems[0].id);
  });

  it('工作台只保留一个新建入口，记录侧栏可分页折叠，执行过程只展示一次耗时和两个可复制标识', async () => {
    const onChange = vi.fn();
    const onNewSession = vi.fn();
    const onDebug = vi.fn();
    const onPage = vi.fn();
    const onHistoryOpen = vi.fn();
    const writeText = vi.fn();
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    const onHome = vi.fn();

    const render = (open: boolean) => act(async () => {
      root.render(
        <ExperienceWorkspace
          detail={detail}
          draft={detail.draft}
          homes={homes}
          agents={agents}
          dirty={false}
          saving={false}
          historyOpen={open}
          onHistoryOpen={onHistoryOpen}
          history={{
            items: [{ sessionId: sampleRun.sessionId, createdAt: '2026-12-14T12:00:00Z', experienceVersion: '0' }],
            page: 1, pageSize: 12, total: 13, loading: false,
            onPage, onPageSize: vi.fn(), retry: vi.fn(),
          }}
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

    await render(true);
    const sidebar = host.querySelector('.ex-history')!;
    expect(sidebar.querySelector('nav[aria-label="对话记录分页"]')).toBeTruthy();
    expect(sidebar.textContent).toContain('共 13 项');
    expect(sidebar.textContent).not.toContain('v0');
    expect(sidebar.querySelector('[aria-label="刷新对话记录"], [aria-label="新建预览对话"]')).toBeNull();
    expect(host.querySelector('.ex-toolbar [aria-label="折叠对话记录"]')).toBeNull();
    await act(async () => sidebar.querySelector<HTMLButtonElement>('[aria-label="对话记录下一页"]')!.click());
    expect(onPage).toHaveBeenCalledWith(2);
    const collapse = sidebar.querySelector<HTMLButtonElement>('[aria-label="折叠对话记录"]')!;
    const pager = sidebar.querySelector('nav');
    const phone = host.querySelector('[data-testid="phone-mock"]');
    expect(collapse.getAttribute('aria-controls')).toBe(sidebar.id);
    expect(collapse.getAttribute('aria-expanded')).toBe('true');
    expect(collapse.hasAttribute('data-state')).toBe(false);
    await act(async () => { collapse.focus(); collapse.click(); });
    expect(onHistoryOpen).toHaveBeenCalledWith(false);
    await render(false);
    const expand = host.querySelector<HTMLButtonElement>('[aria-label="展开对话记录"]')!;
    expect(sidebar.hasAttribute('hidden')).toBe(false);
    expect(sidebar.hasAttribute('inert')).toBe(true);
    expect(sidebar.getAttribute('aria-hidden')).toBe('true');
    expect(expand.getAttribute('aria-controls')).toBe(sidebar.id);
    expect(expand.getAttribute('aria-expanded')).toBe('false');
    expect(expand.hasAttribute('data-state')).toBe(false);
    expect(document.activeElement).toBe(expand);
    await act(async () => expand.click());
    expect(onHistoryOpen).toHaveBeenCalledWith(true);
    await render(true);
    expect(sidebar.hasAttribute('inert')).toBe(false);
    expect(document.activeElement).toBe(collapse);
    expect(host.querySelector('.ex-history nav')).toBe(pager);
    expect(host.querySelector('[data-testid="phone-mock"]')).toBe(phone);
    const newBtn = Array.from(host.querySelectorAll('button')).find((btn) =>
      btn.textContent?.includes('新建对话')
    );
    expect(newBtn).toBeDefined();
    expect(newBtn!.disabled).toBe(false);
    await act(async () => newBtn!.click());
    expect(onNewSession).toHaveBeenCalledTimes(1);

    expect(host.textContent).toContain('执行过程');
    expect(host.textContent).toContain('已完成');
    expect(host.textContent?.match(/2\.45 s/g)).toHaveLength(1);
    for (const text of ['当前对话耗时', '1.12 s', '840 ms', '当前配置版本', '未采集',
      '手机预览已连接', '各次请求', sampleRun.input]) {
      expect(host.textContent).not.toContain(text);
    }
    for (const [label, id] of [['Session ID', sampleRun.sessionId], ['Trace ID', sampleRun.traceId]]) {
      await act(async () => host.querySelector<HTMLButtonElement>(`[aria-label="复制 ${label}"]`)!.click());
      expect(writeText).toHaveBeenLastCalledWith(id);
    }
    const debugBtn = host.querySelector<HTMLButtonElement>('[aria-label="查看完整链路"]');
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
