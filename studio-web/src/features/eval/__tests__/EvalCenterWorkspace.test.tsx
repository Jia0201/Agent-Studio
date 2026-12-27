// @vitest-environment jsdom
import {commitStudioLocation} from '@/router';
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { EvalCenterWorkspace } from '@/features/eval/EvalCenterWorkspace';
import { ObservationWorkspace } from '@/features/records/ObservationWorkspace';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

let host: HTMLDivElement;
let root: Root;
const member = { tenantId: 'tenant', workspaceId: 'space', userId: 'user', role: 'member', tenantRole: 'member' };

const flush = async (work?: () => void) => {
  await act(async () => {
    work?.();
    await Promise.resolve();
    await new Promise((r) => setTimeout(r, 0));
  });
};

beforeEach(() => {
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => {
    root.unmount();
  });
  host.remove();
  window.history.replaceState(null,'','/');
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('EvalCenterWorkspace (Agent Evals + Skills Evals + Templates)', () => {
  it('renders Agent Evals, switches to Skills Evals & Templates, and jumps to observability trace', async () => {
    const onHref = vi.fn();
    const traceId = 'ab'.repeat(16);

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.includes('/api/agent-applications')) {
          return new Response(JSON.stringify({ items: [{ id: 'app-1', name: '订单助手' }] }));
        }
        if (url.includes('/api/skill-workspaces')) {
          return new Response(JSON.stringify({ items: [], total: 0 }));
        }
        if (url.includes('/api/eval/v1/skills/suites')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  id: 'sk-suite-1',
                  revision: 1,
                  name: 'SQL 巡检 Skill 评测集',
                  description: '',
                  skill: {
                    name: 'sql-query-auditor',
                    description: 'Audit SQL queries',
                    skill_markdown: '---\nname: sql-query-auditor\n---',
                    files: [],
                  },
                  trigger_queries: [
                    { id: 'p1', query: '审计这条 SQL', should_trigger: true },
                  ],
                  benchmark_cases: [
                    {
                      id: 'b1',
                      name: '无 WHERE DELETE 检查',
                      prompt: 'DELETE FROM orders;',
                      expected_assertions: ['WHERE'],
                      forbidden_patterns: [],
                      expected_files: [],
                      rubrics: [],
                    },
                  ],
                  created_at: '2026-12-13T00:00:00Z',
                  updated_at: '2026-12-13T00:00:00Z',
                },
              ],
            })
          );
        }
        if (url.includes('/api/eval/v1/skills/runs')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  id: 'sk-run-1',
                  suite_id: 'sk-suite-1', suite_revision:1,
                  skill_name: 'sql-query-auditor',
                  created_at: '2026-12-13T00:00:00Z',
                  overall_score: 0.94,
                  release_gate: 'pass',
                  trace_id: traceId,
                  audit: {
                    skill_name: 'sql-query-auditor',
                    overall_score: 0.95,
                    grade: 'A',
                    passed: true,
                    frontmatter_detected: true,
                    line_count: 20,
                    estimated_tokens: 180,
                    checks: [
                      {
                        id: 'security_scan',
                        title: '密钥泄露与高危指令静态扫描',
                        status: 'pass',
                        score: 1.0,
                        detail: '未检出高危指令',
                      },
                    ],
                  },
                  triggers: {
                    eval_mode: 'semantic_offline',
                    total: 2,
                    tp: 1,
                    fp: 0,
                    fn: 0,
                    tn: 1,
                    precision: 1.0,
                    recall: 1.0,
                    f1: 1.0,
                    false_positive_rate: 0.0,
                    passed: true,
                    suggestions: ['触发准确率表现优秀'],
                    items: [
                      {
                        query_id: 'p1',
                        query: '审计这条 SQL',
                        should_trigger: true,
                        predicted_trigger: true,
                        confidence: 0.88,
                        outcome: 'TP',
                        matched_terms: ['sql'],
                        rationale: '命中触发词',
                      },
                    ],
                  },
                  benchmark: {
                    trials: 3,
                    with_skill_pass_rate: 1.0,
                    without_skill_pass_rate: 0.33,
                    pass_rate_delta: 0.67,
                    with_skill_avg_score: 1.0,
                    without_skill_avg_score: 0.5,
                    score_delta: 0.5,
                    avg_token_overhead: 140,
                    avg_latency_overhead_ms: 90,
                    verdict: 'significant_uplift',
                    cases: [
                      {
                        case_id: 'b1',
                        case_name: '无 WHERE DELETE 检查',
                        with_skill_pass_rate: 1.0,
                        without_skill_pass_rate: 0.33,
                        pass_rate_delta: 0.67,
                        with_skill_score: 1.0,
                        without_skill_score: 0.5,
                        score_delta: 0.5,
                        pass_at_k: { 'pass@3': 1.0 },
                        pass_power_k: { 'pass^3': 1.0 },
                        with_skill_tokens: 240,
                        without_skill_tokens: 100,
                        token_overhead: 140,
                        with_skill_latency_ms: 420,
                        without_skill_latency_ms: 330,
                        with_skill_output: '检测到缺少 WHERE 条件，风险 P0',
                        without_skill_output: '请小心执行删除语句',
                        assertion_details: [{ kind: 'assertion', target: 'WHERE', passed: true }],
                        verdict: 'improved',
                      },
                    ],
                  },
                },
              ],
            })
          );
        }
        if (url.includes('/api/eval/v1/templates')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  id: 'skill_trigger_and_uplift',
                  kind: 'skill',
                  name: 'Skills 触发准确率与增益对比模板',
                  source: 'Anthropic skill-creator',
                  description: 'Skills 评测模板说明',
                  tags: ['skill_trigger_f1'],
                },
              ],
            })
          );
        }
        if (url.includes('/api/eval/v1/graders')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  type: 'skill_trigger_f1',
                  tier: 'skill',
                  source: 'Anthropic skill-creator',
                  name: 'Skill 正负触发混淆矩阵',
                },
              ],
            })
          );
        }
        if (url.includes('/api/eval/v1/suites')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  id: 'suite-1',
                  version_id: 'sv-1',
                  revision: 1,
                  application_id: 'app-1',
                  name: '订单回归集',
                  description: '',
                  default_graders: [{ name: 'safety_guardrail', type: 'safety_guardrail', threshold: 1.0 }],
                  cases: [
                    {
                      id: 'c1',
                      name: '订单查询',
                      input: '查询订单 #88',
                      expected_text: '已签收',
                      must_call: ['lookup_order'],
                      must_not_call: [],
                      expected_trajectory: [{ name: 'lookup_order' }],
                      trajectory_match_mode: 'IN_ORDER',
                      expected_outcome: {},
                      rubrics: [],
                    },
                  ],
                  created_at: '2026-12-13T00:00:00Z',
                  updated_at: '2026-12-13T00:00:00Z',
                },
              ],
            })
          );
        }
        if (url.includes('/api/eval/v1/experiments')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  id: 'exp-1',
                  name: '订单回归集 · v1',
                  application_id: 'app-1',
                  suite_id: 'suite-1',
                  suite_version_id: 'sv-1',
                  suite_name: '订单回归集',
                  candidate_version_id: 'candidate-v2',
                  baseline_version_id: 'baseline-v1',
                  trials: 3,
                  status: 'completed',
                  created_at: '2026-12-13T00:00:00Z',
                  summary: {
                    total_cases: 1,
                    total_trials: 6,
                    candidate_passed_cases: 1,
                    candidate_flaky_cases: 0,
                    candidate_failed_cases: 0,
                    candidate_pass_rate: 1.0,
                    candidate_pass_at_k: 1.0,
                    candidate_pass_power_k: 1.0,
                    candidate_avg_score: 0.98,
                    total_cost_usd: 0.0003,
                    avg_latency_ms: 280,
                  },
                  case_stats: [
                    {
                      case_id: 'c1',
                      case_name: '订单查询',
                      application_version_id: 'candidate-v2',
                      version_label: 'candidate',
                      trials: 3,
                      passed_trials: 3,
                      pass_rate: 1.0,
                      pass_at_k: { 'pass@3': 1.0 },
                      pass_power_k: { 'pass^3': 1.0 },
                      avg_score: 0.98,
                      avg_latency_ms: 280,
                      avg_tokens: 150,
                      total_cost_usd: 0.0003,
                      status: 'passed',
                      failures: [],
                      latest_trace_id: traceId,
                    },
                  ],
                  trial_results: [
                    {
                      trial_index: 0,
                      version_label: 'candidate',
                      application_version_id: 'candidate-v2',
                      case_id: 'c1',
                      case_name: '订单查询',
                      passed: true,
                      overall_score: 0.98,
                      failures: [],
                      grader_results: [
                        {
                          grader_name: 'tool_trajectory_avg_score',
                          grader_type: 'tool_trajectory',
                          tier: 'code',
                          score: 1.0,
                          threshold: 1.0,
                          passed: true,
                          label: 'pass',
                          explanation: 'Matched',
                          judge_mode: 'deterministic',
                        },
                      ],
                      transcript: {
                        trace_id: traceId,
                        output_text: '订单 #88 已签收',
                        tool_calls: [{ name: 'lookup_order', arguments: {}, status: 'ok' }],
                        outcome: {},
                        latency_ms: 280,
                        total_tokens: 150,
                        cost_usd: 0.0001,
                        status: 'succeeded',
                      },
                    },
                  ],
                  comparison: {
                    candidate_avg_score: 0.98,
                    baseline_avg_score: 0.65,
                    score_delta: 0.33,
                    candidate_pass_rate: 1.0,
                    baseline_pass_rate: 0.5,
                    pass_rate_delta: 0.5,
                    improved: 1,
                    regressed: 0,
                    unchanged: 0,
                    release_gate: 'pass',
                  },
                },
              ],
            })
          );
        }
        return new Response(
          JSON.stringify({ items: [], calibration: { count: 0, exact_agreement: null, cohens_kappa: null } })
        );
      })
    );

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    client.setQueryData(['actor'], member);
    await flush(() =>
      root.render(
        createElement(
          QueryClientProvider,
          { client },
          createElement(EvalCenterWorkspace, { onHref })
        )
      )
    );
    await flush();

    const header = host.querySelector('section[aria-label="评测中心"] > header');
    expect(header?.querySelector('[aria-label="评测类型切换"]')).toBeTruthy();
    expect(header?.querySelector('[aria-label="刷新评测中心"]')).toBeNull();
    expect(header?.querySelector('h1, [aria-label="观测中心"]')).toBeNull();
    expect(host.textContent).toContain('订单回归集');
    expect(host.textContent).toContain('pass@3');
    expect(host.querySelector('a[download]')).toBeNull();
    expect(host.querySelector('[aria-label="智能体列表"]')?.textContent).toContain('订单助手');
    const traceBtn = [...host.querySelectorAll('button')].find((b) =>
      b.textContent?.includes('查看 Trace')
    );
    expect(traceBtn).toBeTruthy();
    await flush(() => traceBtn!.click());
    expect(onHref).toHaveBeenCalledWith(`/observability?trace=${traceId}`);

    // Switch to Skills Evaluation tab
    const skillsTab = [...host.querySelectorAll<HTMLButtonElement>('button[role="tab"]')].find((b) =>
      b.textContent?.includes('Skill 评测')
    );
    expect(skillsTab).toBeTruthy();
    await flush(() => skillsTab!.click());
    await flush();

    expect(host.textContent).toContain('SQL 巡检 Skill 评测集');
    expect(host.textContent).toContain('With-Skill vs Without-Skill 增益');
    expect(host.textContent).toContain('TP 正确触发: 1');

    await flush(()=>commitStudioLocation('/evaluations/templates'));
    await flush();
    expect(host.textContent).toContain('内置黄金评测模板库');
    expect(host.textContent).toContain('skill_trigger_f1');
  });

  it('does not present a slow or failed evaluation request as an empty workspace', async () => {
    let finish!: () => void;
    const pending = new Promise<void>((resolve) => { finish = resolve; });
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      if (!String(input).includes('/api/eval/')) return Response.json({ items: [] });
      await pending;
      return Response.json({ code: 'EVALUATION_UNAVAILABLE' }, { status: 503 });
    }));
    const client = new QueryClient();
    client.setQueryData(['actor'], member);
    await flush(() => root.render(
      <QueryClientProvider client={client}><EvalCenterWorkspace onHref={vi.fn()} /></QueryClientProvider>
    ));
    expect(host.textContent).toContain('正在读取目录');
    expect(host.textContent).not.toMatch(/暂无评测集|运行首次实验|评测集 \(0\)/);
    await flush(finish);
    await flush();
    expect(host.textContent).toContain('服务暂时不可用，请稍后再试～');
    expect(host.querySelectorAll('[role=alert]')).toHaveLength(1);
    expect(host.textContent).not.toMatch(/暂无评测集|运行首次实验|评测集 \(0\)|请先创建智能体/);
    expect(host.querySelectorAll('.evalc-stage > .studio-query-error')).toHaveLength(1);
    expect(host.textContent).not.toContain('目录读取失败');
    expect(host.textContent).not.toContain('尚未执行评测实验');
    vi.mocked(fetch).mockClear();
    await flush(() => host.querySelector<HTMLButtonElement>('.studio-query-error button')!.click());
    await flush();
    expect(vi.mocked(fetch).mock.calls).toHaveLength(2);
    expect(vi.mocked(fetch).mock.calls.every(([url]) => /\/api\/eval\/v1\/(suites|experiments)/.test(String(url)))).toBe(true);
  });

  it('实验目录读取失败时保留可用的评测集，重试只发起实验请求', async () => {
    commitStudioLocation('/evaluations/datasets?suite=suite');
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes('/api/eval/v1/experiments')) return Response.json({}, { status:503 });
      if (url.includes('/api/eval/v1/suites')) return Response.json({items:[{
        id:'suite', version_id:'version', application_id:'app', name:'回归测试', revision:1,
        cases:[{id:'a', name:'查询', input:'订单问题', rubrics:[]}],
      }]});
      return Response.json({items:[], models:[]});
    }));
    const client = new QueryClient({ defaultOptions:{ queries:{ retry:false } } });
    client.setQueryData(['actor'], member);
    await flush(() => root.render(
      <QueryClientProvider client={client}><EvalCenterWorkspace onHref={vi.fn()}/></QueryClientProvider>
    ));
    await flush();
    expect(host.querySelector('table')?.textContent).toContain('订单问题');
    expect(host.querySelectorAll('.studio-query-error')).toHaveLength(1);
    vi.mocked(fetch).mockClear();
    await flush(() => host.querySelector<HTMLButtonElement>('.studio-query-error button')!.click());
    expect(vi.mocked(fetch).mock.calls.map(([url]) => String(url))).toEqual(['/api/eval/v1/experiments']);
  });

  it('Skills 评测不可用时只在结果区显示一次重试', async () => {
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => String(input).includes('/api/eval/v1/skills/')
      ? Response.json({}, {status:503}) : Response.json({items:[], total:0})));
    const client = new QueryClient();
    client.setQueryData(['actor'], member);
    await flush(() => root.render(
      <QueryClientProvider client={client}><EvalCenterWorkspace onHref={vi.fn()}/></QueryClientProvider>
    ));
    await flush(() => [...host.querySelectorAll<HTMLButtonElement>('[role=tab]')]
      .find(button => button.textContent?.includes('Skill 评测'))!.click());
    await flush();
    expect(host.querySelectorAll('[role=alert]')).toHaveLength(1);
    expect(host.querySelector('.evalc-stage > .studio-query-error')).toBeTruthy();
    expect(host.textContent).not.toMatch(/目录读取失败|尚未运行 Skills 评测|暂无 Skills 评测集|开始 Skills 评测/);
  });

  it('lets a member read OTel data without granting direct write access', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ items: [], total: 0 }))));
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    client.setQueryData(['actor'], member);
    await flush(() =>
      root.render(
        createElement(
          QueryClientProvider,
          { client },
          createElement(ObservationWorkspace, {
            active: true,
            location: {
              route: 'studio',
              page: 'P20',
              navigationPage: 'P20',
              label: '观测中心',
              group: '观测与管理',
              href: '/observability',
              agentView: 'applications',
              observationTab: 'telemetry',
            },
            onHref: () => undefined,
            records: () => null,
          })
        )
      )
    );
    await flush();

    const toolbar = host.querySelector('.obs-topbar-strip');
    expect(toolbar?.textContent).not.toContain('评测中心');
    expect(toolbar?.querySelector('[aria-label="刷新观测中心"]')).toBeNull();
    expect(toolbar?.querySelector('[aria-label="搜索智能体"]')).toBeTruthy();
    expect(toolbar?.querySelector('[role="tab"]')).toBeNull();
    expect(host.textContent).not.toMatch(/外部接入配置|模型记录|模型统计|Agent 运行|观测数据读取失败/);
    expect(host.querySelector('[aria-label="智能体列表"]')).toBeTruthy();
    expect(vi.mocked(fetch).mock.calls.map(([url]) => url)).toEqual(['/api/observability/v1/agents?limit=12&offset=0']);
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method === 'GET')).toBe(true);
  });
});
