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
  vi.unstubAllGlobals();
});

describe('TelemetryObservabilityPanel (studio-observability integration)', () => {
  it('shows the trace waterfall with only payload and signal tabs and no external setup', async () => {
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
                  attributes: { provider: 'raw-provider-attribute' },
                  openinference_attributes: { kind: 'raw-kind-attribute' },
                  reasoning_preview: '已采集的推理摘要',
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
    expect(host.querySelector('input[aria-label="搜索链路"]')).toBeTruthy();
    expect(host.querySelector('aside[aria-label="Trace 列表"]')).toBeTruthy();
    expect(host.textContent).not.toContain('外部接入配置');
    expect(host.textContent).toContain('已采集的推理摘要');
    expect(host.textContent).not.toContain('raw-provider-attribute');
    expect(host.textContent).not.toContain('raw-kind-attribute');
    const tabs = [...host.querySelectorAll<HTMLButtonElement>('[aria-label="检查器视图"] [role="tab"]')];
    expect(tabs.map(tab => tab.textContent)).toEqual(['正文与推理', '评测与告警 (2)']);
    await flush(() => tabs[1].click());
    expect(host.textContent).toContain('tool_trajectory_avg_score');
    expect(host.textContent).toContain('检测到工具死循环风险');
    await flush(() => tabs[0].click());
    expect(host.textContent).toContain('已采集的推理摘要');
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('/v1/config/otlp-snippets'))).toBe(false);
    const overview = host.querySelector('[aria-label="可观测遥测概览"]')!;
    expect(overview.querySelectorAll('.obs-metric')).toHaveLength(4);
    expect(overview.querySelector('a,button,[role="button"],[role="link"],[tabindex="0"]')).toBeNull();
    expect(host.querySelector('code')?.textContent).toContain(traceId);
    await flush(() => host.querySelector<HTMLButtonElement>('.obs-trace-row')!.click());
    await flush(() => host.querySelector<HTMLButtonElement>('.obs-filter-chip')!.click());
    await flush();
    expect(host.textContent).toContain('没有符合条件的链路');
    expect(host.textContent).not.toContain('SupportAgent');
    expect(host.textContent).not.toContain('挖掘为评测用例');
    await flush(() => host.querySelector<HTMLButtonElement>('.obs-no-traces button')!.click());
    await flush();
    expect(host.textContent).toContain('SupportAgent');
  });

  it('shows the authorized turn with its session and drops previews when membership is lost', async () => {
    const trace = {
      trace_id: 'aa'.repeat(16), session_id: 'session-123', root_span_name: 'invoke_agent',
      service_name: 'studio-agent-java', status: 'ok', start_time_ms: 100, end_time_ms: 400,
      duration_ms: 300, input_tokens: 0, output_tokens: 0, total_tokens: 0, cost_usd: 0,
      input_preview: '请确认订单 [REDACTED] 的状态', output_preview: '订单已发货',
    };
    const span = { ...trace, span_id: 'agent-span', kind: 'agent', name: 'invoke_agent', attributes: {} };
    let member = true;
    const lookups: string[] = [];
    vi.stubGlobal('fetch', vi.fn(async (url: RequestInfo | URL) => {
      if (!member) return Response.json({ code: 'WORKSPACE_FORBIDDEN' }, { status: 403 });
      if (String(url).endsWith('/overview')) return Response.json({});
      const parsed = new URL(String(url), 'https://workbench.invalid');
      if (parsed.pathname.endsWith('/traces')) {
        if (parsed.searchParams.has('q')) lookups.push(parsed.searchParams.get('q')!);
        return Response.json({ items: [trace], total: 1 });
      }
      return Response.json({ trace, spans: [span], evaluations: [], anomalies: [] });
    }));
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    await flush(() => root.render(
      <QueryClientProvider client={client}>
        <TelemetryObservabilityPanel active refreshSignal={0} />
      </QueryClientProvider>
    ));
    await flush();
    await flush();
    expect(host.querySelector('.obs-trace-row__name')?.textContent).toBe(trace.input_preview);
    expect(host.textContent).toContain('Session ID ' + trace.session_id);
    expect(host.textContent).toContain('本轮提问（已脱敏）');
    expect(host.textContent).toContain('最终回复（已脱敏）');
    expect(host.textContent).toContain(trace.output_preview);
    const input = host.querySelector<HTMLInputElement>('input[type=search]')!;
    for (const value of ['订', trace.output_preview]) {
      await flush(() => {
        Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
        input.dispatchEvent(new Event('input', { bubbles: true }));
      });
    }
    await flush(() => { input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true })); });
    await flush();
    expect(lookups).toEqual([trace.output_preview]);
    member = false;
    await flush(() => { void client.invalidateQueries({ queryKey: ['otel-trace-detail'] }); });
    await flush();
    expect(host.textContent).not.toContain(trace.input_preview);
    expect(host.textContent).not.toContain(trace.output_preview);
    await flush(() => { void client.invalidateQueries({ queryKey: ['otel-traces'] }); });
    await flush();
    expect(host.textContent).not.toContain(trace.input_preview);
    expect(host.textContent).not.toContain(trace.output_preview);
  });

  it('distinguishes an unavailable service from a workspace with no traces', async () => {
    let offline = true;
    vi.stubGlobal('fetch', vi.fn(async () => offline
      ? Response.json({ code: 'OBSERVABILITY_UNAVAILABLE' }, { status: 503 })
      : Response.json({ items: [], total: 0 })));
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    await flush(() => root.render(
      <QueryClientProvider client={client}>
        <TelemetryObservabilityPanel active refreshSignal={0} />
      </QueryClientProvider>
    ));
    await flush();
    expect(host.querySelector('[role=alert]')).toBeTruthy();
    expect(host.textContent).not.toContain('暂无链路记录');
    expect(host.querySelector('.obs-metrics')).toBeNull();
    offline = false;
    await flush(() => host.querySelector<HTMLButtonElement>('.studio-query-actions button')!.click());
    await flush();
    expect(host.textContent).toContain('暂无链路记录');
    expect(host.querySelector('[role=alert]')).toBeNull();
  });

  it('keeps late responses from the previous workspace out of the current list', async () => {
    let finish!: () => void;
    const pending = new Promise<void>(resolve => { finish = resolve; });
    let workspace = 'previous';
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      if (workspace === 'previous' && String(input).endsWith('/traces')) {
        await pending;
        return Response.json({ items: [{ trace_id: 'old', agent_name: '旧空间记录', duration_ms: 1, total_tokens: 0 }], total: 1 });
      }
      return Response.json({ items: [], total: 0 });
    }));
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const display = () => {
      client.setQueryData(['actor'], { workspaceId: workspace, userId: 'member' });
      root.render(
        <QueryClientProvider client={client}>
          <TelemetryObservabilityPanel active refreshSignal={0} />
        </QueryClientProvider>
      );
    };
    await flush(display);
    expect(host.textContent).toContain('正在读取链路');
    workspace = 'current';
    await flush(display);
    await flush();
    await flush(finish);
    await flush();
    expect(host.textContent).toContain('暂无链路记录');
    expect(host.textContent).not.toContain('旧空间记录');
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).endsWith('/traces/old'))).toBe(false);
  });
});
