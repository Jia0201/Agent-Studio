// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { TestWorkspace } from '@/features/agents/components/TestWorkspace';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

let host: HTMLDivElement;
let root: Root;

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
  vi.restoreAllMocks();
});

describe('TestWorkspace (studio-eval-java integration)', () => {
  it('renders versioned suites, pass@k/pass^k experiment KPIs, grader chips, and release gate', async () => {
    const appId = '11111111-1111-4111-8111-111111111111';
    const onRun = vi.fn();

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.includes('/eval-api/v1/suites')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  id: 'suite-1',
                  version_id: 'sv-1',
                  revision: 2,
                  application_id: appId,
                  name: '客服轨迹回归集',
                  description: '',
                  default_graders: [{ name: 'safety_guardrail', type: 'safety_guardrail', threshold: 1.0 }],
                  cases: [
                    {
                      id: 'c1',
                      name: '订单查询',
                      input: '查询 #42',
                      expected_text: '已发货',
                      must_call: ['lookup_order'],
                      must_not_call: [],
                      expected_trajectory: [{ name: 'lookup_order' }],
                      trajectory_match_mode: 'IN_ORDER',
                      expected_outcome: {},
                      rubrics: [],
                    },
                  ],
                  created_at: '2026-12-12T00:00:00Z',
                  updated_at: '2026-12-12T00:00:00Z',
                },
              ],
            })
          );
        }
        if (url.includes('/eval-api/v1/experiments')) {
          return new Response(
            JSON.stringify({
              items: [
                {
                  id: 'exp-1',
                  name: '客服轨迹回归集 · v2',
                  application_id: appId,
                  suite_id: 'suite-1',
                  suite_version_id: 'sv-1',
                  suite_name: '客服轨迹回归集',
                  candidate_version_id: 'v2',
                  baseline_version_id: 'v1',
                  trials: 3,
                  status: 'completed',
                  created_at: '2026-12-12T00:00:00Z',
                  summary: {
                    total_cases: 1,
                    total_trials: 6,
                    candidate_passed_cases: 1,
                    candidate_flaky_cases: 0,
                    candidate_failed_cases: 0,
                    candidate_pass_rate: 1.0,
                    candidate_pass_at_k: 1.0,
                    candidate_pass_power_k: 1.0,
                    candidate_avg_score: 0.96,
                    total_cost_usd: 0.0004,
                    avg_latency_ms: 310,
                  },
                  case_stats: [
                    {
                      case_id: 'c1',
                      case_name: '订单查询',
                      application_version_id: 'v2',
                      version_label: 'candidate',
                      trials: 3,
                      passed_trials: 3,
                      pass_rate: 1.0,
                      pass_at_k: { 'pass@3': 1.0 },
                      pass_power_k: { 'pass^3': 1.0 },
                      avg_score: 0.96,
                      avg_latency_ms: 310,
                      avg_tokens: 180,
                      total_cost_usd: 0.0004,
                      status: 'passed',
                      failures: [],
                      latest_run_id: 'run-42',
                      latest_session_id: 'sess-42',
                    },
                  ],
                  trial_results: [
                    {
                      trial_index: 0,
                      version_label: 'candidate',
                      application_version_id: 'v2',
                      case_id: 'c1',
                      case_name: '订单查询',
                      passed: true,
                      overall_score: 0.96,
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
                          explanation: 'IN_ORDER matched',
                          judge_mode: 'deterministic',
                        },
                      ],
                      transcript: {
                        run_id: 'run-42',
                        session_id: 'sess-42',
                        output_text: '订单 #42 已发货',
                        tool_calls: [{ name: 'lookup_order', arguments: {}, status: 'ok' }],
                        outcome: {},
                        latency_ms: 310,
                        total_tokens: 180,
                        cost_usd: 0.0002,
                        status: 'succeeded',
                      },
                    },
                  ],
                  comparison: {
                    candidate_avg_score: 0.96,
                    baseline_avg_score: 0.62,
                    score_delta: 0.34,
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
        if (url.includes('/eval-api/v1/reviews')) {
          return new Response(
            JSON.stringify({
              items: [],
              calibration: { count: 0, exact_agreement: null, cohens_kappa: null },
            })
          );
        }
        return new Response(JSON.stringify({ items: [{ id: 'v2', version: 2 }, { id: 'v1', version: 1 }] }));
      })
    );

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    await flush(() =>
      root.render(
        createElement(
          QueryClientProvider,
          { client },
          createElement(TestWorkspace, { applicationId: appId, onRun })
        )
      )
    );
    await flush();

    expect(host.textContent).toContain('客服轨迹回归集');
    expect(host.textContent).toContain('pass@3');
    expect(host.textContent).toContain('pass^3');
    expect(host.textContent).toContain('tool_trajectory_avg_score');
    expect(host.textContent).toContain('lookup_order');

    const jumpBtn = [...host.querySelectorAll('button')].find((b) => b.textContent === '查看运行链路');
    expect(jumpBtn).toBeTruthy();
    await flush(() => jumpBtn!.click());
    expect(onRun).toHaveBeenCalledWith('run-42', 'sess-42');
  });
});
