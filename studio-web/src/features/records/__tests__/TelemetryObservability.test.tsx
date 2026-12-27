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

async function clickRow(selector:string) {
  const target = host.querySelector<HTMLButtonElement>(selector);
  expect(target,selector).toBeTruthy();
  await flush(() => target!.click());
  await flush();
  await flush();
}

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
        if (url.includes('/v1/agents?')) return Response.json({total: 1, items: [
          {agent_id:'agent-1',agent_name:'SupportAgent',calls:1,errors:0,llm_calls:1,tool_calls:1,last_seen_ms:1000},
        ]});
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
        if (url.includes('has_anomalies=true')) {
          return new Response(JSON.stringify({ items: [], total: 0 }));
        }
        if (url.includes('/v1/calls?')) {
          return new Response(
            JSON.stringify({
              total: 1,
              items: [
                {
                  trace_id: traceId, agent_id:'agent-1', input_preview:'查询订单',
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
          createElement(TelemetryObservabilityPanel, { active: true })
        )
      )
    );
    await flush();
    await flush();

    expect(host.textContent).toContain('SupportAgent');
    const requests = () => vi.mocked(fetch).mock.calls.map(([url]) => String(url));
    expect(requests()).toEqual(['/api/observability/v1/agents?limit=12&offset=0']);
    expect(host.querySelector('.obs-metrics')).toBeNull();
    await clickRow('.ot-directory header button[aria-expanded]');
    const overview = host.querySelector('[aria-label="可观测遥测概览"]')!;
    expect(overview.querySelectorAll('.obs-metric')).toHaveLength(3);
    expect(overview.querySelector('a,button,[role="button"],[role="link"],[tabindex="0"]')).toBeNull();
    expect(host.textContent).not.toContain('在线评测');
    expect(host.querySelector('.obs-trace-row')).toBeNull();
    await clickRow('.ot-agents button');
    expect(host.querySelector('input[aria-label="搜索链路"]')).toBeTruthy();
    expect(host.textContent).toContain('查询订单');
    expect(requests()).toEqual([
      '/api/observability/v1/agents?limit=12&offset=0', '/api/observability/v1/metrics/overview',
      '/api/observability/v1/calls?agent_id=agent-1&limit=12&offset=0',
    ]);
    await clickRow('.obs-trace-row');
    expect(requests().slice(3)).toEqual(['/api/observability/v1/traces/' + traceId]);
    expect(host.textContent).toContain('execute_tool lookup_order');
    expect(host.textContent).toContain('挖掘为评测用例');
    expect(host.textContent).not.toContain('外部接入配置');
    expect(host.textContent).toContain('已采集的推理摘要');
    await clickRow('[title="execute_tool lookup_order"]');
    expect(host.querySelector('.obs-fact-strip')?.textContent).toContain('lookup_order');
    await clickRow('.ot-fold');
    expect(host.querySelectorAll('.obs-span-row')).toHaveLength(1);
    expect(host.textContent).toContain('已采集的推理摘要');
    await clickRow('.ot-fold');
    expect(host.querySelectorAll('.obs-span-row')).toHaveLength(2);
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
    expect(host.querySelector('code')?.textContent).toContain(traceId);
    await clickRow('.ot-back button');
    await flush(() => host.querySelector<HTMLButtonElement>('.obs-filter-chip')!.click());
    await flush();
    expect(host.textContent).toContain('没有符合条件的链路');
    expect(host.textContent).not.toContain('查询订单');
    expect(host.textContent).not.toContain('挖掘为评测用例');
    await flush(() => host.querySelector<HTMLButtonElement>('.obs-no-traces button')!.click());
    await flush();
    expect(host.textContent).toContain('SupportAgent');
  });

  it('requests only the selected page and agent, and keeps directory and call offsets on return', async () => {
    const paths: string[] = [];
    vi.stubGlobal('fetch', vi.fn(async (url: RequestInfo | URL) => {
      const path = String(url).split('/v1/')[1];
      paths.push(path);
      if (path.startsWith('agents?')) {
        const offset = Number(new URLSearchParams(path.split('?')[1]).get('offset'));
        return Response.json({total: 13, items: [{agent_id: 'a' + offset, agent_name: 'Agent ' + offset}]});
      }
      if (path.startsWith('calls?')) return Response.json({total: 14, items: [{trace_id: 'turn', input_preview: '提问', duration_ms: 1}]});
      return Response.json({trace: {trace_id: 'turn', total_tokens: 0, duration_ms: 1, cost_usd: 0}, spans: [], evaluations: [], anomalies: []});
    }));
    const client = new QueryClient({defaultOptions: {queries: {retry: false}}});
    await flush(() => root.render(<QueryClientProvider client={client}>
      <TelemetryObservabilityPanel active/>
    </QueryClientProvider>));
    await flush();
    await clickRow('[aria-label="智能体下一页"]');
    await clickRow('.ot-agents button');
    await clickRow('[aria-label="Trace下一页"]');
    expect(paths).toEqual(['agents?limit=12&offset=0', 'agents?limit=12&offset=12',
      'calls?agent_id=a12&limit=12&offset=0', 'calls?agent_id=a12&limit=12&offset=12']);
    await clickRow('.obs-trace-row');
    await clickRow('.ot-back button');
    await clickRow('.ot-directory header button');
    expect(paths.slice(4)).toEqual(['traces/turn', 'calls?agent_id=a12&limit=12&offset=12', 'agents?limit=12&offset=12']);
    expect(host.textContent).toContain('Agent 12');
  });

  it('searches across pages and re-enters through the directory without fetching the last agent again', async () => {
    const paths: string[] = [];
    vi.stubGlobal('fetch', vi.fn(async (url: RequestInfo | URL) => {
      const path = String(url).split('/v1/')[1];
      paths.push(path);
      if (!path.startsWith('agents?')) return Response.json({total: 0, items: []});
      const params = new URLSearchParams(path.split('?')[1]);
      const match = params.get('q') === 'B';
      return Response.json({total: match ? 1 : 13, items: [{agent_id: match ? 'b' : 'a', agent_name: match ? 'B' : 'A'}]});
    }));
    const client = new QueryClient();
    const display = (active: boolean) => root.render(<QueryClientProvider client={client}>
      <TelemetryObservabilityPanel active={active}/>
    </QueryClientProvider>);
    await flush(() => display(true));
    await flush();
    await clickRow('[aria-label="智能体下一页"]');
    const input = host.querySelector<HTMLInputElement>('[aria-label="搜索智能体"]')!;
    await flush(() => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, 'B');
      input.dispatchEvent(new Event('input', {bubbles:true}));
    });
    await flush(() => { input.dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', bubbles:true})); });
    await flush();
    expect(host.querySelector('.ot-agents strong')?.textContent).toBe('B');
    await clickRow('.ot-agents button');
    await flush(() => display(false));
    await flush(() => display(true));
    await flush();
    expect(paths).toEqual(['agents?limit=12&offset=0', 'agents?limit=12&offset=12',
      'agents?limit=12&offset=0&q=B', 'calls?agent_id=b&limit=12&offset=0', 'agents?limit=12&offset=0&q=B']);
  });

  it('loads just the selected detail for a direct Trace link', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => Response.json({
      trace: {trace_id: 'deep', total_tokens: 0, duration_ms: 2, cost_usd: 0}, spans: [], evaluations: [], anomalies: [],
    })));
    const client = new QueryClient();
    await flush(() => root.render(<QueryClientProvider client={client}>
      <TelemetryObservabilityPanel active initialTraceId="deep"/>
    </QueryClientProvider>));
    await flush();
    expect(vi.mocked(fetch).mock.calls.map(([url]) => url)).toEqual(['/api/observability/v1/traces/deep']);
  });

  it('cancels an abandoned detail and never preloads another record', async () => {
    let pending: AbortSignal | undefined;
    vi.stubGlobal('fetch', vi.fn(async (url: RequestInfo | URL, options?: RequestInit) => {
      if (String(url).includes('/agents?')) return Response.json({items: [], total: 0});
      if (String(url).includes('/calls?')) return Response.json({items: [{trace_id: 'one'}, {trace_id: 'two'}], total: 2});
      pending = options?.signal ?? undefined;
      return new Promise<Response>((_, reject) => pending?.addEventListener('abort', () => reject(new Error('cancelled'))));
    }));
    const client = new QueryClient();
    await flush(() => root.render(<QueryClientProvider client={client}>
      <TelemetryObservabilityPanel active/>
    </QueryClientProvider>));
    await flush();
    await clickRow('.ot-directory header button');
    expect(pending).toBeUndefined();
    await clickRow('[title="one"]');
    expect(pending?.aborted).toBe(false);
    await clickRow('.ot-back button');
    expect(pending?.aborted).toBe(true);
    expect(host.querySelectorAll('.obs-trace-row')).toHaveLength(2);
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).endsWith('/two'))).toBe(false);
  });

  it('uses only a paged application directory for an older proxy, never a batch of traces', async () => {
    vi.stubGlobal('fetch', vi.fn(async (url: RequestInfo | URL) => String(url).includes('/agent-applications?')
      ? Response.json({items: [{id: 'a', name: 'A'}], total: 1})
      : Response.json({code: 'OBSERVABILITY_ROUTE_NOT_FOUND'}, {status: 404})));
    const client = new QueryClient();
    await flush(() => root.render(<QueryClientProvider client={client}>
      <TelemetryObservabilityPanel active/>
    </QueryClientProvider>));
    await flush();
    expect(vi.mocked(fetch).mock.calls.map(([url]) => url)).toEqual([
      '/api/observability/v1/agents?limit=12&offset=0',
      '/api/agent-applications?page=1&pageSize=12&sort=updated&source=native',
    ]);
    expect(host.querySelector('.ot-agents strong')?.textContent).toBe('A');
    expect(host.querySelector('.ot-agents')?.textContent).not.toContain('—');
  });

  it('pages through all traces and resets the selection on page size and filter changes', async () => {
    const records = Array.from({ length: 76 }, (_, i) => ({
      trace_id: 'trace-' + (i + 1), root_span_name: 'Agent ' + (i + 1),
      status: 'ok', duration_ms: 10, total_tokens: 0, cost_usd: 0,
    }));
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const { pathname, searchParams } = new URL(String(input), 'https://workbench.invalid');
      if (pathname.endsWith('/agents')) return Response.json({items: [], total: 0});
      if (pathname.endsWith('/calls')) {
        const offset = Number(searchParams.get('offset')), limit = Number(searchParams.get('limit'));
        const matches = searchParams.has('has_anomalies') ? records.slice(-2) : records;
        return Response.json({ items: matches.slice(offset, offset + limit), total: matches.length });
      }
      const trace = records.find(item => pathname.endsWith('/' + item.trace_id));
      return Response.json({ trace, spans: [], evaluations: [], anomalies: [] });
    }));
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const click = async (selector: string) => {
      await flush(() => document.querySelector<HTMLButtonElement>(selector)!.click());
      await flush();
      await flush();
    };
    await flush(() => root.render(
      <QueryClientProvider client={client}>
        <TelemetryObservabilityPanel active />
      </QueryClientProvider>
    ));
    await flush();
    await click('.ot-directory header button');
    const rows = () => host.querySelectorAll('.obs-trace-row');
    expect(rows()).toHaveLength(12);
    expect(host.querySelector('[aria-label="Trace分页"]')?.textContent).toContain('1 / 7');
    await click('[title="trace-2"]');
    expect(host.querySelector('code')?.textContent).toBe('Trace ID trace-2');
    await click('.ot-back button');
    await click('[aria-label="Trace下一页"]');
    expect(rows()[0].getAttribute('title')).toBe('trace-13');
    await click('[title="trace-13"]');
    await click('.ot-back button');
    expect(rows()[0].getAttribute('title')).toBe('trace-13');
    await click('[aria-label="Trace每页数量"]');
    await click('[aria-label="Trace每页数量选项"] [role="option"]:last-child');
    expect(rows()).toHaveLength(48);
    expect(rows()[0].getAttribute('title')).toBe('trace-1');
    await click('[aria-label="Trace下一页"]');
    expect(rows()).toHaveLength(28);
    expect(rows()[27].getAttribute('title')).toBe('trace-76');
    expect(host.querySelector<HTMLButtonElement>('[aria-label="Trace下一页"]')?.disabled).toBe(true);
    await click('.obs-filter-chip');
    expect(rows()).toHaveLength(2);
    expect(rows()[0].getAttribute('title')).toBe('trace-75');
    expect(host.querySelector<HTMLButtonElement>('[aria-label="Trace上一页"]')?.disabled).toBe(true);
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
      if (String(url).includes('/agents?')) return Response.json({items: [], total: 0});
      const parsed = new URL(String(url), 'https://workbench.invalid');
      if (parsed.pathname.endsWith('/calls')) {
        if (parsed.searchParams.has('q')) lookups.push(parsed.searchParams.get('q')!);
        return Response.json({ items: [trace], total: 1 });
      }
      return Response.json({ trace, spans: [span], evaluations: [], anomalies: [] });
    }));
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    await flush(() => root.render(
      <QueryClientProvider client={client}>
        <TelemetryObservabilityPanel active />
      </QueryClientProvider>
    ));
    await flush();
    await flush();
    await clickRow('.ot-directory header button');
    expect(host.querySelector('.ot-calls strong')?.textContent).toBe(trace.input_preview);
    await clickRow('.obs-trace-row');
    expect(host.textContent).toContain('Session ID ' + trace.session_id);
    expect(host.textContent).toContain('本轮提问（已脱敏）');
    expect(host.textContent).toContain('最终回复（已脱敏）');
    expect(host.textContent).toContain(trace.output_preview);
    await clickRow('.ot-back button');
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
    await clickRow('.obs-trace-row');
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
        <TelemetryObservabilityPanel active />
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
      if (workspace === 'previous' && String(input).includes('/v1/agents?')) {
        await pending;
        return Response.json({ total: 1, items: [{ agent_id: 'old', agent_name: '旧空间记录'}] });
      }
      return Response.json({ items: [], total: 0 });
    }));
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const display = () => {
      client.setQueryData(['actor'], { workspaceId: workspace, userId: 'member' });
      root.render(
        <QueryClientProvider client={client}>
          <TelemetryObservabilityPanel active />
        </QueryClientProvider>
      );
    };
    await flush(display);
    expect(host.textContent).toContain('正在读取智能体');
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
