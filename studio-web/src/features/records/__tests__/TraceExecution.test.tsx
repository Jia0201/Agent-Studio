import { afterEach, expect, it, vi } from 'vitest';
import { handoffFixture } from './debugHandoffFixture';
import type { OtelSpanRecord, OtelTraceDetail } from '../observability/client';
import { historicalCalls, historicalRoot, historyRows } from '../observability/historicalCalls';
import { orderedTree } from '../observability/TraceTree';
import { builderAgentId } from '../builderDebug';

const {run,events} = handoffFixture();
const root: OtelSpanRecord = {
  trace_id:run.traceId!, run_id:run.id, session_id:run.sessionId, agent_id:'agent', span_id:'entry',
  name:'invoke_agent', kind:'agent', status:'ok', service_name:'studio-agent-java', source_standard:'otel_genai',
  start_time_ms:Date.parse(run.startedAt!), end_time_ms:Date.parse(run.endedAt!), duration_ms:5000,
  input_tokens:0,output_tokens:0,total_tokens:0,cache_read_tokens:0,reasoning_tokens:0,cost_usd:0,redacted_fields:0,
};

afterEach(() => vi.unstubAllGlobals());

it('projects only time-bounded metadata without changing the legacy span or its statistics', () => {
  const rows = historyRows(root,{run,events});
  const tool = rows.find(row=>row.kind === 'tool')!;
  const orders = rows.find(row=>row.name === '订单助手')!;
  expect(tool.parent_span_id).toBe(orders.span_id);
  expect(orders.parent_span_id).toBe(root.span_id);
  expect(rows.filter(row=>row.kind === 'agent')).toHaveLength(2);
  expect(JSON.stringify(rows)).not.toMatch(/daysSinceDelivery|A-1024|request|input_preview|total_tokens/);
  expect(historyRows({...root,end_time_ms:root.start_time_ms},{run,events})).toEqual([]);
  const shuffled = [...rows.reverse(), root];
  expect(orderedTree(shuffled,new Set()).find(r=>r.span===tool)?.depth).toBe(2);
  expect(orderedTree(shuffled,new Set([orders.span_id])).some(r=>r.span===tool)).toBe(false);
  expect(orderedTree(shuffled,new Set([root.span_id]))).toHaveLength(1);
});

it('never overlays mismatched or multi-span traces and rejects a different Debug round', async () => {
  const detail = {spans:[root],trace:{...root,span_count:1}} as unknown as OtelTraceDetail;
  expect(historicalRoot(detail)).toBe(root);
  expect(historicalRoot({...detail,spans:[root,root]})).toBeUndefined();
  expect(historicalRoot({...detail,spans:[{...root,session_id:'another'}]})).toBeUndefined();
  const fetch = vi.fn(async () => Response.json({run:{...run,traceId:'c'.repeat(32)},items:[]}));
  vi.stubGlobal('fetch',fetch);
  await expect(historicalCalls(root,new AbortController().signal)).rejects.toThrow();
  expect(JSON.stringify(fetch.mock.calls)).not.toContain('debugDetails');
});

it('retains orphans and visits cycles at most once', () => {
  const spans = ['a','b','c'].map((span_id,i)=>({...root,span_id,parent_span_id:['b','a','unknown'][i]}));
  expect(orderedTree(spans,new Set()).map(row=>row.span.span_id)).toEqual(['c','a','b']);
});

it('requests only the selected builder run steps and rejects unrelated receipts without reading the session', async () => {
  const builderRoot = {...root, agent_id: builderAgentId};
  const receipt = {
    id:run.sessionId, runId:run.id, traceId:run.traceId,
    agentSteps:[
      {step:'agent', seq:'1', kind:'model_start', at:run.startedAt},
      {step:'agent', seq:'2', kind:'model_end', at:run.endedAt},
    ],
  };
  const fetch = vi.fn(async () => Response.json(receipt));
  vi.stubGlobal('fetch', fetch);
  const signal = new AbortController().signal;
  const rows = await historicalCalls(builderRoot, signal);
  expect(rows).toMatchObject([{origin:'history', kind:'llm', parent_span_id:root.span_id}]);
  for (const wrong of [{traceId:'c'.repeat(32)}, {runId:run.sessionId}, {id:run.id}]) {
    fetch.mockResolvedValueOnce(Response.json({...receipt,...wrong}));
    await expect(historicalCalls(builderRoot, signal)).rejects.toThrow();
  }
  fetch.mockResolvedValueOnce(Response.json({}, {status:404}));
  await expect(historicalCalls(builderRoot, signal)).rejects.toThrow();
  expect(fetch).toHaveBeenCalledTimes(5);
  for (const args of fetch.mock.calls) {
    expect(args).toMatchObject([
      '/api/agent-builder/sessions/' + run.sessionId + '/debug/steps?runId=' + run.id,
      {cache:'no-store'},
    ]);
  }
});
