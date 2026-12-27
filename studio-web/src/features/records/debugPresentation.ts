import type {AgentRunView} from '@agent-studio/contracts/legacy/agent/executions';
import { attr, debugTraceNodes, object as debugObject, string as debugText } from './debugTraceNodes';
import { indexStages } from './debugStages';
import { eventType, type TraceNode } from '@/entries/java/evidence';
import type { Event } from '@/entries/java/api';
export function runTiming(run:AgentRunView){
 const startedAt=run.capture?.startedAt==='not_captured'?undefined:run.startedAt,endedAt=run.capture?.endedAt==='not_captured'?undefined:run.endedAt;
 const start=startedAt?Date.parse(startedAt):NaN,end=endedAt?Date.parse(endedAt):NaN;
 const elapsed=Number.isFinite(start)&&Number.isFinite(end)&&end>=start?end-start:undefined;
 const captured=run.capture?.startedAt!=='not_captured'&&run.capture?.endedAt!=='not_captured'&&run.durationMs!=null&&Number.isFinite(run.durationMs)&&run.durationMs>=0?run.durationMs:undefined;
 return {startedAt,endedAt,durationMs:captured??elapsed};
}

export { debugObject, debugText };

export function debugDuration({start, end}: Pick<TraceNode, 'start' | 'end'>) {
  if (start === undefined || end === undefined || !Number.isFinite(end - start) || end < start) return undefined;
  const ms = end - start;
  return ms < 1000 ? `${Math.round(ms)} ms` : `${(ms / 1000).toFixed(2)} s`;
}

export function debugModel(node: TraceNode) {
  for (const event of node.events) {
    const payload = debugObject(event.payload);
    const frame = debugObject(payload.frameworkEvent);
    const model = debugText(debugObject(payload.debugDetails).model, payload.model, payload.modelName, frame.model, frame.model_name,
      debugObject(payload.request ?? frame.request).model, debugObject(payload.response ?? frame.response).model);
    if (model) return model;
  }
}

export type DebugGraph = ReturnType<typeof debugGraph>;

export function debugGraph(run: AgentRunView, events: Event[]) {
  const trace = debugTraceNodes(events);
  const names = new Map(run.members?.map(m => [m.key, m.name]));
  for (const item of trace) {
    if (item.kind !== 'agent') continue;
    const key = attr(item.events[0], 'memberKey','member_key');
    if (key) item.label = names.get(key) ?? key;
  }
  const entry = trace.find(node => node.events.some(event => ['run.started', 'session.run_started'].includes(eventType(event))));
  const timing = runTiming(run);
  const root: TraceNode = {
    ...entry, id: run.id, kind: 'agent', label: '主智能体', events: entry?.events ?? [],
  };
  if (root.start === undefined && timing.startedAt) root.start = Date.parse(timing.startedAt);
  if (root.start !== undefined && root.end === undefined && timing.durationMs !== undefined)
    root.end = root.start + timing.durationMs;

  const calls = trace.filter(node => node !== entry);
  const nodes = [root, ...calls.map(node => ({
    ...node, id: node.id === root.id ? 'call:' + node.events[0].id : node.id + ':' + node.events[0].id,
  }))];
  let final: TraceNode | undefined;
  if (run.result !== null) {
    const answer = run.result.text;
    const matching = nodes.filter(node => node.kind === 'output' && node.events.some(event => {
      const payload = debugObject(event.payload);
      const original = debugObject(payload.officialEvent);
      const sourceType = original.type ?? original.eventType ?? eventType(event);
      const child = sourceType === 'agent.child_message' || debugText(original.source, payload.source,
        payload.memberInstanceId, payload.member_instance_id);
      return !child && (payload.text ?? payload.output) === answer;
    }));
    if (matching.length === 1) final = matching[0];
    else {
      final = { id: run.id + ':reply', label: '最终回复', kind: 'output', events: [] };
      nodes.push(final);
    }
    final.label = '最终回复';
  }
  return {root, final, nodes, ...indexStages(root, final, nodes)};
}
