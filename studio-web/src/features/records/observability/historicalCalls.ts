import type { AgentRunEventsResponse } from '@agent-studio/contracts/legacy/agent/executions';
import type { TraceNode } from '@/entries/java/evidence';
import { api } from '@/shared/api/client';
import { builderAgentId, builderRound, readBuilderDebug } from '../builderDebug';
import { assertLocatedRun, debugLocatorPath, projectedDebugEvents, type DebugData } from '../debugApi';
import { debugGraph, debugModel } from '../debugPresentation';
import { agentName, resultState, stagesFor } from '../debugStages';
import type { OtelSpanRecord, OtelTraceDetail } from './client';

// A personal execution record is not a persisted Span. Keep its fields separate
// and never send it to telemetry, evaluation or the workspace metrics cache.
type HistoryCall = Pick<OtelSpanRecord, 'span_id' | 'parent_span_id' | 'kind' | 'name' | 'status' |
  'start_time_ms' | 'end_time_ms' | 'duration_ms' | 'model' | 'tool_name'> & { origin: 'history' };
export type TimelineRow = HistoryCall | (OtelSpanRecord & { origin?: never });

export function historicalRoot(detail?: OtelTraceDetail) {
  if (!detail || detail.spans.length !== 1) return;
  const {trace, spans:[root]} = detail;
  if (trace.span_count !== 1 || root.parent_span_id || root.kind !== 'agent' || root.name !== 'invoke_agent'
    || root.service_name !== 'studio-agent-java' || root.service_name !== trace.service_name
    || root.trace_id !== trace.trace_id || !trace.session_id || !trace.run_id || !trace.agent_id
    || root.session_id !== trace.session_id || root.run_id !== trace.run_id || root.agent_id !== trace.agent_id) return;
  return root;
}

export function historyRows(root: OtelSpanRecord, data: Pick<DebugData, 'run' | 'events'>): HistoryCall[] {
  const graph = debugGraph(data.run, data.events);
  const rows: HistoryCall[] = [];
  const seen = new Set<TraceNode>();
  function add(node: TraceNode, title: string, parent: TimelineRow) {
    const {start, end} = node;
    if (seen.has(node) || rows.length >= 499 || start === undefined || end === undefined ||
        !Number.isFinite(end - start) || start < parent.start_time_ms || end > parent.end_time_ms ||
        end < start || node.events.length < 2 || !['agent','model','tool'].includes(node.kind)) return;
    seen.add(node);
    const state = resultState(node);
    const row: HistoryCall = {
      origin:'history', span_id:'history:' + node.id, parent_span_id:parent.span_id,
      kind:node.kind === 'model' ? 'llm' : node.kind === 'tool' ? 'tool' : 'agent',
      name:title, start_time_ms:start, end_time_ms:end, duration_ms:end-start,
      status:state === '失败' ? 'error' : state === '已返回' ? 'ok' : 'unset',
      model:node.kind === 'model' ? debugModel(node) : undefined,
      tool_name:node.kind === 'tool' ? node.label : undefined,
    };
    rows.push(row);
    if (node.kind === 'agent') walk(node, row);
  }
  function walk(owner: TraceNode, parent: TimelineRow) {
    for (const step of stagesFor(graph, owner)) {
      if (step.node !== step.child) add(step.node, step.title, parent);
      for (const part of step.parts) add(part, part.label, parent);
      if (step.child) add(step.child, agentName(step.child), parent);
    }
  }
  walk(graph.root, root);
  return rows;
}

export async function historicalCalls(root: OtelSpanRecord, signal: AbortSignal) {
  if (!root.run_id || !root.session_id) return [];
  const locator = {runId:root.run_id, sessionId:root.session_id, traceId:root.trace_id, attemptId:''};
  const path = debugLocatorPath(locator,true);
  if (root.agent_id === builderAgentId) {
    const data = builderRound(await readBuilderDebug(locator.sessionId,signal),locator);
    return historyRows(root, data);
  }
  // Same per-user authorization as Debug. No private request/response bodies requested.
  const response = await api<AgentRunEventsResponse>(path,{signal,cache:'no-store'});
  const run = assertLocatedRun(response.run, locator);
  if (run.agentId !== root.agent_id) return [];
  return historyRows(root, {run, events:projectedDebugEvents(response.items,run.id)});
}
