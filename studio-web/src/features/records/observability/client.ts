export type OtelSpanKind =
  | 'agent'
  | 'llm'
  | 'tool'
  | 'handoff'
  | 'guardrail'
  | 'retriever'
  | 'embedding'
  | 'evaluation'
  | 'chain'
  | 'unknown';

export interface OtelSpanRecord {
  span_id: string;
  trace_id: string;
  parent_span_id?: string | null;
  name: string;
  kind: OtelSpanKind;
  operation_name?: string | null;
  service_name: string;
  provider?: string | null;
  model?: string | null;
  agent_id?: string | null;
  agent_name?: string | null;
  session_id?: string | null;
  run_id?: string | null;
  tool_name?: string | null;
  status: 'ok' | 'error' | 'unset' | 'running';
  status_message?: string | null;
  start_time_ms: number;
  end_time_ms: number;
  duration_ms: number;
  input_tokens: number;
  output_tokens: number;
  cache_read_tokens: number;
  reasoning_tokens: number;
  total_tokens: number;
  cost_usd: number;
  input_preview?: string | null;
  output_preview?: string | null;
  reasoning_preview?: string | null;
  attributes: Record<string, unknown>;
  openinference_attributes: Record<string, unknown>;
  redacted_fields: number;
  source_standard: string;
}

export interface OtelEvaluationScore {
  id: string;
  trace_id: string;
  span_id?: string | null;
  name: string;
  score_value?: number | null;
  score_label?: string | null;
  passed?: boolean | null;
  explanation?: string | null;
  evaluator_type: string;
  experiment_id?: string | null;
  created_at_ms: number;
}

export interface OtelAnomaly {
  id: string;
  trace_id: string;
  span_id?: string | null;
  kind: string;
  severity: 'info' | 'warning' | 'critical';
  title: string;
  description: string;
  detected_at_ms: number;
}

export interface OtelTraceSummary {
  trace_id: string;
  root_span_name: string;
  service_name: string;
  agent_id?: string | null;
  agent_name?: string | null;
  session_id?: string | null;
  run_id?: string | null;
  primary_model?: string | null;
  primary_provider?: string | null;
  status: 'ok' | 'error' | 'unset' | 'running';
  start_time_ms: number;
  end_time_ms: number;
  duration_ms: number;
  span_count: number;
  llm_call_count: number;
  tool_call_count: number;
  handoff_count: number;
  error_count: number;
  input_tokens: number;
  output_tokens: number;
  cache_read_tokens: number;
  reasoning_tokens: number;
  total_tokens: number;
  cost_usd: number;
  input_preview?: string | null;
  output_preview?: string | null;
  tool_names: string[];
  anomaly_count: number;
  evaluation_count: number;
  avg_evaluation_score?: number | null;
}

export interface OtelTraceDetail {
  trace: OtelTraceSummary;
  spans: OtelSpanRecord[];
  evaluations: OtelEvaluationScore[];
  anomalies: OtelAnomaly[];
}

export interface OtelOverviewMetrics {
  generated_at_ms: number;
  total_traces: number;
  total_spans: number;
  total_llm_calls: number;
  total_tool_calls: number;
  error_traces: number;
  error_rate: number;
  latency_ms: { p50: number; p95: number; p99: number; avg: number };
  tokens: {
    input: number;
    output: number;
    cache_read: number;
    reasoning: number;
    total: number;
  };
  total_cost_usd: number;
  anomalies: { critical: number; warning: number; info: number; total: number };
  evaluations: { total: number; avg_score: number | null; pass_rate: number | null };
  models: Array<{
    model: string;
    provider: string;
    calls: number;
    total_tokens: number;
    cost_usd: number;
    avg_latency_ms: number;
  }>;
  tools: Array<{
    tool_name: string;
    calls: number;
    errors: number;
    error_rate: number;
    avg_latency_ms: number;
  }>;
}

export interface OtlpSnippets {
  otlp_http_endpoint: string;
  ingestion_mode?: string;
  java_otel_agent?: string;
  claude_code: string;
  google_adk: string;
  openai_agents_sdk: string;
  direct_structured_push?: string;
  studio_native_sync: string;
}

async function obsFetch<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`/obs-api${path}`, {
    ...init,
    headers: {
      'Content-Type': 'application/json',
      ...(init?.headers ?? {}),
    },
    credentials: 'same-origin',
  });
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}));
    throw new Error(
      typeof detail?.detail === 'string'
        ? detail.detail
        : `可观测服务响应异常 (${response.status})`
    );
  }
  return response.json() as Promise<T>;
}

export function fetchOtelOverview() {
  return obsFetch<OtelOverviewMetrics>('/v1/metrics/overview');
}

export function fetchOtelTraces(params: {
  q?: string;
  status?: string;
  hasAnomalies?: boolean;
}) {
  const query = new URLSearchParams();
  if (params.q) query.set('q', params.q);
  if (params.status && params.status !== 'all') query.set('status', params.status);
  if (params.hasAnomalies) query.set('has_anomalies', 'true');
  const qs = query.toString();
  return obsFetch<{ items: OtelTraceSummary[]; total: number }>(
    `/v1/traces${qs ? `?${qs}` : ''}`
  );
}

export function fetchOtelTraceDetail(traceId: string) {
  return obsFetch<OtelTraceDetail>(`/v1/traces/${encodeURIComponent(traceId)}`);
}

export function fetchOtlpSnippets() {
  return obsFetch<OtlpSnippets>('/v1/config/otlp-snippets');
}

export async function promoteTraceToEvalSuite(params: {
  traceId: string;
  applicationId: string;
  suiteName: string;
}) {
  const response = await fetch('/eval-api/v1/datasets/from-traces', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    credentials: 'same-origin',
    body: JSON.stringify({
      application_id: params.applicationId,
      suite_name: params.suiteName,
      trace_ids: [params.traceId],
      include_trajectory: true,
      include_safety_grader: true,
    }),
  });
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}));
    throw new Error(
      typeof detail?.detail === 'string'
        ? detail.detail
        : `评测服务暂不可用 (${response.status})`
    );
  }
  return response.json() as Promise<{ id: string; name: string }>;
}

export function sendDemoOtlpTrace() {
  const nowNs = BigInt(Date.now()) * 1_000_000n;
  const randHex = (len: number) =>
    Array.from({ length: len }, () => Math.floor(Math.random() * 16).toString(16)).join('');
  const traceId = randHex(32);
  const rootId = randHex(16);
  const llmId = randHex(16);
  const toolId = randHex(16);

  return obsFetch<{ ingested: { spans: number } }>('/v1/traces', {
    method: 'POST',
    body: JSON.stringify({
      resourceSpans: [
        {
          resource: {
            attributes: [{ key: 'service.name', value: { stringValue: 'agent-studio-demo' } }],
          },
          scopeSpans: [
            {
              scope: { name: 'studio-web-telemetry' },
              spans: [
                {
                  traceId,
                  spanId: rootId,
                  name: 'invoke_agent SupportAgent',
                  startTimeUnixNano: String(nowNs - 1_100_000_000n),
                  endTimeUnixNano: String(nowNs),
                  attributes: [
                    { key: 'gen_ai.operation.name', value: { stringValue: 'invoke_agent' } },
                    { key: 'gen_ai.agent.name', value: { stringValue: 'SupportAgent' } },
                    { key: 'gen_ai.conversation.id', value: { stringValue: `sess-${traceId.slice(0, 8)}` } },
                    { key: 'gen_ai.input.messages', value: { stringValue: '请查询订单 #42 的物流状态' } },
                    { key: 'gen_ai.output.messages', value: { stringValue: '订单 #42 已发货，预计明日送达。' } },
                  ],
                  status: { code: 1 },
                },
                {
                  traceId,
                  spanId: llmId,
                  parentSpanId: rootId,
                  name: 'chat gemini-2.5-flash',
                  startTimeUnixNano: String(nowNs - 1_000_000_000n),
                  endTimeUnixNano: String(nowNs - 450_000_000n),
                  attributes: [
                    { key: 'gen_ai.operation.name', value: { stringValue: 'chat' } },
                    { key: 'gen_ai.provider.name', value: { stringValue: 'google' } },
                    { key: 'gen_ai.request.model', value: { stringValue: 'gemini-2.5-flash' } },
                    { key: 'gen_ai.usage.input_tokens', value: { intValue: '640' } },
                    { key: 'gen_ai.usage.output_tokens', value: { intValue: '180' } },
                    { key: 'gen_ai.usage.cache_read.input_tokens', value: { intValue: '120' } },
                  ],
                  status: { code: 1 },
                },
                {
                  traceId,
                  spanId: toolId,
                  parentSpanId: rootId,
                  name: 'execute_tool lookup_order',
                  startTimeUnixNano: String(nowNs - 420_000_000n),
                  endTimeUnixNano: String(nowNs - 180_000_000n),
                  attributes: [
                    { key: 'gen_ai.operation.name', value: { stringValue: 'execute_tool' } },
                    { key: 'gen_ai.tool.name', value: { stringValue: 'lookup_order' } },
                    { key: 'gen_ai.tool.call.arguments', value: { stringValue: '{"order_id":"42"}' } },
                    { key: 'gen_ai.tool.call.result', value: { stringValue: '{"status":"shipped"}' } },
                  ],
                  status: { code: 1 },
                },
              ],
            },
          ],
        },
      ],
    }),
  });
}
