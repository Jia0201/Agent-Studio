// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { TelemetryObservabilityPanel } from '@/features/records/observability/TelemetryObservabilityPanel';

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

describe('TelemetryObservabilityPanel (studio-observability integration)', () => {
  it('renders OTel KPIs, waterfall spans, anomalies, and attached gen_ai.evaluation.result scores', async () => {
    const traceId = '11'.repeat(16);
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.endsWith('/v1/metrics/overview')) {
          return new Response(
            JSON.stringify({
              generated_at_ms: 1700000000000,
              total_traces: 1,
              total_spans: 3,
              total_llm_calls: 1,
              total_tool_calls: 1,
              error_traces: 0,
              error_rate: 0,
              latency_ms: { p50: 450, p95: 450, p99: 450, avg: 450 },
              tokens: { input: 500, output: 120, cache_read: 50, reasoning: 0, total: 620 },
              total_cost_usd: 0.0012,
              anomalies: { critical: 1, warning: 0, info: 0, total: 1 },
              evaluations: { total: 1, avg_score: 0.92, pass_rate: 1.0 },
              models: [],
              tools: [],
            })
          );
        }
        if (url.includes('/v1/traces?')) {
          return new Response(JSON.stringify({ items: [], total: 0 }));
        }
        if (url.endsWith('/v1/traces')) {
          return new Response(
            JSON.stringify({
              total: 1,
              items: [
                {
                  trace_id: traceId,
                  root_span_name: 'invoke_agent SupportAgent',
                  service_name: 'claude-code',
                  agent_name: 'SupportAgent',
                  primary_model: 'gemini-2.5-flash',
                  status: 'ok',
                  start_time_ms: 1000,
                  end_time_ms: 1450,
                  duration_ms: 450,
                  span_count: 3,
                  llm_call_count: 1,
                  tool_call_count: 1,
                  handoff_count: 0,
                  error_count: 0,
                  input_tokens: 500,
                  output_tokens: 120,
                  cache_read_tokens: 50,
                  reasoning_tokens: 0,
                  total_tokens: 620,
                  cost_usd: 0.0012,
                  tool_names: ['lookup_order'],
                  anomaly_count: 1,
                  evaluation_count: 1,
                  avg_evaluation_score: 0.92,
                },
              ],
            })
          );
        }
        if (url.endsWith(`/v1/traces/${traceId}`)) {
          return new Response(
            JSON.stringify({
              trace: {
                trace_id: traceId,
                root_span_name: 'invoke_agent SupportAgent',
                service_name: 'claude-code',
                agent_id: 'agent-1',
                agent_name: 'SupportAgent',
                status: 'ok',
                start_time_ms: 1000,
                end_time_ms: 1450,
                duration_ms: 450,
                span_count: 2,
                llm_call_count: 1,
                tool_call_count: 1,
                handoff_count: 0,
                error_count: 0,
                input_tokens: 500,
                output_tokens: 120,
                cache_read_tokens: 50,
                reasoning_tokens: 0,
                total_tokens: 620,
                cost_usd: 0.0012,
                tool_names: ['lookup_order'],
                anomaly_count: 1,
                evaluation_count: 1,
                avg_evaluation_score: 0.92,
              },
              spans: [
                {
                  span_id: 'sp-root',
                  trace_id: traceId,
                  name: 'invoke_agent SupportAgent',
                  kind: 'agent',
                  service_name: 'claude-code',
                  status: 'ok',
                  start_time_ms: 1000,
                  end_time_ms: 1450,
                  duration_ms: 450,
                  input_tokens: 0,
                  output_tokens: 0,
                  cache_read_tokens: 0,
                  reasoning_tokens: 0,
                  total_tokens: 0,
                  cost_usd: 0,
                  attributes: {},
                  openinference_attributes: {},
                  redacted_fields: 0,
                  source_standard: 'otel_genai',
                },
                {
                  span_id: 'sp-tool',
                  trace_id: traceId,
                  parent_span_id: 'sp-root',
                  name: 'execute_tool lookup_order',
                  kind: 'tool',
                  tool_name: 'lookup_order',
                  service_name: 'claude-code',
                  status: 'ok',
                  start_time_ms: 1100,
                  end_time_ms: 1300,
                  duration_ms: 200,
                  input_tokens: 0,
                  output_tokens: 0,
                  cache_read_tokens: 0,
                  reasoning_tokens: 0,
                  total_tokens: 0,
                  cost_usd: 0,
                  attributes: {},
                  openinference_attributes: {},
                  redacted_fields: 0,
                  source_standard: 'otel_genai',
                },
              ],
              evaluations: [
                {
                  id: 'ev-1',
                  trace_id: traceId,
                  name: 'tool_trajectory_avg_score',
                  score_value: 0.92,
                  score_label: 'pass',
                  passed: true,
                  explanation: 'Expected tool executed in order',
                  evaluator_type: 'code',
                  created_at_ms: 1500,
                },
              ],
              anomalies: [
                {
                  id: 'an-1',
                  trace_id: traceId,
                  kind: 'tool_loop',
                  severity: 'critical',
                  title: '检测到工具死循环风险',
                  description: 'lookup_order 连续调用过多',
                  detected_at_ms: 1500,
                },
              ],
            })
          );
        }
        return new Response('{}', { status: 404 });
      })
    );

    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    await flush(() =>
      root.render(
        createElement(
          QueryClientProvider,
          { client },
          createElement(TelemetryObservabilityPanel, { active: true, refreshSignal: 0 })
        )
      )
    );
    await flush();
    await flush();

    expect(host.textContent).toContain('SupportAgent');
    expect(host.textContent).toContain('execute_tool lookup_order');
    expect(host.textContent).toContain('挖掘为评测用例');
    expect(host.textContent).toContain('评测与告警 (2)');

    const signalsTab = [...host.querySelectorAll<HTMLButtonElement>('button[role="tab"]')].find((b) =>
      b.textContent?.includes('评测与告警')
    );
    expect(signalsTab).toBeTruthy();
    await flush(() => signalsTab!.click());
    expect(host.textContent).toContain('tool_trajectory_avg_score');
    expect(host.textContent).toContain('检测到工具死循环风险');
  });
});
