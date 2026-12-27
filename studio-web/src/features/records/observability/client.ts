import type { AgentApplicationPage } from '@agent-studio/contracts/legacy/agent/applications';
import { api, ApiError } from '@/shared/api/client';
import { obsFetch, serviceId } from '@/shared/api/workbenchServices';
import { mineEvalSuiteFromTraces } from '@/features/agents/eval/client';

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

export type ObservedAgent = {
  agent_id: string | null;
  agent_name: string | null;
  calls: number | null;
  errors: number | null;
  llm_calls: number | null;
  tool_calls: number | null;
  last_seen_ms: number | null;
};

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

type Page<T> = {items: T[]; total: number};
export type CallRow = Pick<OtelTraceSummary, 'trace_id' | 'session_id' | 'agent_id' | 'agent_name' |
  'input_preview' | 'root_span_name' | 'start_time_ms' | 'duration_ms' | 'span_count' | 'status' | 'anomaly_count'>;

export function fetchOtelOverview(signal?: AbortSignal) {
  return obsFetch<OtelOverviewMetrics>('/v1/metrics/overview', signal);
}

function missingRoute(error: unknown) {
  return error instanceof ApiError && error.status === 404 && error.code === 'OBSERVABILITY_ROUTE_NOT_FOUND';
}

export async function observationAgents(page: number, size: number, search: string, signal: AbortSignal) {
  const params = new URLSearchParams({limit: String(size), offset: String((page - 1) * size)});
  if (search) params.set('q', search);
  try {
    return await obsFetch<Page<ObservedAgent>>('/v1/agents?' + params, signal);
  } catch (error) {
    // During a rolling upgrade the old platform can still page its own directory.
    // Do not fetch traces or infer counts from a partial list.
    if (!missingRoute(error) || signal.aborted) throw error;
    const query = new URLSearchParams({page: String(page), pageSize: String(size), sort: 'updated', source: 'native'});
    if (search) query.set('search', search);
    const result = await api<AgentApplicationPage>('/agent-applications?' + query, {signal});
    return {total: result.total, items: result.items.map(({id, name}): ObservedAgent => ({
      agent_id: id, agent_name: name, calls: null, errors: null, llm_calls: null, tool_calls: null, last_seen_ms: null,
    }))};
  }
}

type TraceFilters = {
  q?: string;
  status?: string;
  hasAnomalies?: boolean;
  agentId?: string | null;
  limit?: number;
  offset?: number;
};

function filters(params: TraceFilters) {
  const query = new URLSearchParams();
  if (params.agentId === null) query.set('missing_agent', 'true');
  else if (params.agentId) query.set('agent_id', params.agentId);
  if (params.q) query.set('q', params.q);
  if (params.status && params.status !== 'all') query.set('status', params.status);
  if (params.hasAnomalies) query.set('has_anomalies', 'true');
  if (params.limit !== undefined) query.set('limit', String(params.limit));
  if (params.offset !== undefined) query.set('offset', String(params.offset));
  return query.size ? '?' + query : '';
}

export function fetchOtelTraces(params: TraceFilters, signal?: AbortSignal) {
  return obsFetch<Page<OtelTraceSummary>>('/v1/traces' + filters(params), signal);
}

export async function fetchObservationCalls(params: TraceFilters, signal: AbortSignal): Promise<Page<CallRow>> {
  try {
    return await obsFetch<Page<CallRow>>('/v1/calls' + filters(params), signal);
  } catch (error) {
    if (!missingRoute(error) || signal.aborted) throw error;
    return fetchOtelTraces(params, signal);
  }
}

export function fetchOtelTraceDetail(traceId: string, signal?: AbortSignal) {
  return obsFetch<OtelTraceDetail>(`/v1/traces/${serviceId(traceId)}`, signal);
}

export async function promoteTraceToEvalSuite(params: {
  traceId: string;
  applicationId: string;
  suiteName: string;
}) {
  return mineEvalSuiteFromTraces({
    application_id: params.applicationId,
    suite_name: params.suiteName,
    trace_ids: [params.traceId],
  });
}
