import type {AgentRunView} from '@agent-studio/contracts/legacy/agent/executions';
import { eventType, traceNodes, type TraceNode } from '@/entries/java/evidence';
import type { Event } from '@/entries/java/api';
export function runTiming(run:AgentRunView){
 const startedAt=run.capture?.startedAt==='not_captured'?undefined:run.startedAt,endedAt=run.capture?.endedAt==='not_captured'?undefined:run.endedAt;
 const start=startedAt?Date.parse(startedAt):NaN,end=endedAt?Date.parse(endedAt):NaN;
 const elapsed=Number.isFinite(start)&&Number.isFinite(end)&&end>=start?end-start:undefined;
 const captured=run.capture?.startedAt!=='not_captured'&&run.capture?.endedAt!=='not_captured'&&run.durationMs!=null&&Number.isFinite(run.durationMs)&&run.durationMs>=0?run.durationMs:undefined;
 return {startedAt,endedAt,durationMs:captured??elapsed};
}

export const debugObject = (value: unknown): Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
export const debugText = (...values: unknown[]) =>
  values.find((value): value is string => typeof value === 'string' && Boolean(value.trim()));

export function debugDuration({start, end}: Pick<TraceNode, 'start' | 'end'>) {
  if (start === undefined || end === undefined || !Number.isFinite(end - start) || end < start) return undefined;
  const ms = end - start;
  return ms < 1000 ? `${Math.round(ms)} ms` : `${(ms / 1000).toFixed(2)} s`;
}

export function debugModel(node: TraceNode) {
  for (const event of node.events) {
    const payload = debugObject(event.payload);
    const frame = debugObject(payload.frameworkEvent);
    const model = debugText(payload.model, payload.modelName, frame.model, frame.model_name,
      debugObject(payload.request ?? frame.request).model, debugObject(payload.response ?? frame.response).model);
    if (model) return model;
  }
}

export type DebugGraph = ReturnType<typeof debugGraph>;

export function debugGraph(run: AgentRunView, events: Event[]) {
  const trace = traceNodes(events);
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
  const aliases = new Map<string, string | null>();
  const agentReplies = new Map<string, string | null>();
  function addAlias(alias: string | undefined, id: string) {
    if (!alias) return;
    if (!aliases.has(alias)) aliases.set(alias, id);
    else if (aliases.get(alias) !== id) aliases.set(alias, null);
  }
  addAlias(run.id, root.id);
  for (let index = 1; index < nodes.length; index++) {
    const node = nodes[index];
    addAlias(node.callId, node.id);
    addAlias(calls[index - 1]?.id, node.id);
    for (const event of node.events) addAlias(String(event.id), node.id);
    if (node.kind === 'agent') {
      for (const event of node.events) {
        addAlias(event.instanceId, node.id);
        const payload = debugObject(event.payload);
        const reply = debugText(payload.reply_id, debugObject(payload.frameworkEvent).reply_id);
        if (reply && !agentReplies.has(reply)) agentReplies.set(reply, node.id);
        else if (reply && agentReplies.get(reply) !== node.id) agentReplies.set(reply, null);
      }
    }
  }

  const edges: {from: string; to: string}[] = [];
  const children = new Map<string, string[]>();
  const incoming = new Map<string, number>();
  for (const node of nodes) {
    if (node === root) continue;
    const related = new Set<string>();
    for (const event of node.events) {
      const causal = (event as Event & {causalLinks?: string[]}).causalLinks;
      for (const source of causal ?? []) {
        const resolved = aliases.get(source);
        if (resolved) related.add(resolved);
      }
      if (node.kind === 'output' && node !== final) {
        const payload = debugObject(event.payload);
        const reply = debugText(payload.reply_id, debugObject(payload.frameworkEvent).reply_id);
        const agent = reply ? agentReplies.get(reply) : undefined;
        if (agent) related.add(agent);
      }
    }
    const parent = node.parentId ? aliases.get(node.parentId) : undefined;
    if (parent) related.add(parent);
    if (!related.size && node === final) related.add(root.id);
    if (!parent && (node.kind === 'model' || node.kind === 'tool')) {
      const instance = node.events[0]?.instanceId;
      const owner = instance ? aliases.get(instance) : undefined;
      if (owner) related.add(owner);
    }
    related.delete(node.id);
    for (const from of related) {
      edges.push({from, to:node.id});
      const targets = children.get(from) ?? [];
      targets.push(node.id);
      children.set(from, targets);
      incoming.set(node.id, (incoming.get(node.id) ?? 0) + 1);
    }
  }

  const levels = new Map(nodes.map(node => [node.id, node === root ? 0 : 1]));
  const available = nodes.filter(node => !incoming.has(node.id)).map(node => node.id);
  for (let index = 0; index < available.length; index++) {
    const id = available[index];
    for (const target of children.get(id) ?? []) {
      levels.set(target, Math.max(levels.get(target)!, levels.get(id)! + 1));
      const left = incoming.get(target)! - 1;
      incoming.set(target, left);
      if (left === 0) available.push(target);
    }
  }
  const columns: TraceNode[][] = [];
  for (const node of nodes) (columns[levels.get(node.id)!] ??= []).push(node);
  return { root, final, nodes, columns: columns.filter(Boolean), edges, children };
}
