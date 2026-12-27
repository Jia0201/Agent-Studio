import type { Event } from '@/entries/java/api';
import { eventType, executionTimestamp, traceNodes, type TraceNode } from '@/entries/java/evidence';

export const object = (v: unknown): Record<string, unknown> =>
  v !== null && typeof v === 'object' && !Array.isArray(v) ? v as Record<string, unknown> : {};
export const string = (...values: unknown[]) => values.find((v): v is string => typeof v === 'string' && !!v.trim());

export function attr(event: Event, ...keys: string[]) {
  const p = object(event.payload), f = object(p.frameworkEvent);
  return string(...keys.flatMap(k => [p[k], f[k]]));
}

export function memberInstance(event: Event) {
  return event.instanceId ?? attr(event, 'memberInstanceId', 'member_instance_id');
}

const phases = new Map([
  ['agent.tool_use','ready'], ['tool.operation.arguments_ready','ready'],
  ['tool.call','start'], ['tool.operation.started','start'], ['span.tool_execution_start','start'],
  ...['agent.tool_result','tool.result','span.tool_execution_end','tool.operation.completed',
    'tool.operation.failed','tool.operation.succeeded','tool.operation.unknown','tool.operation.interrupted']
    .map(name => [name,'end'] as const),
]);

// Model calls use the shared request pairing rules. Tools need their own identity:
// a single reply can launch several tools, even several calls to the same tool.
export function debugTraceNodes(events: Event[]): TraceNode[] {
  const tools: TraceNode[] = [], others: Event[] = [];
  const agents = new Map<string, Event[]>();
  const pending = new Map<string, TraceNode | null>();
  const order = new Map<Event, number>();
  const originals = new Map<Event, Event>();
  for (const [position, event] of events.entries()) {
    if (['redacted','not_captured'].includes(String((event as Event & {completeness?: string}).completeness))) continue;
    order.set(event, position);
    const type = eventType(event), phase = phases.get(type);
    const parentId = event.parentSpanId ?? attr(event, 'parent_span_id','parentCallId','parent_call_id');
    const span = event.spanId ?? attr(event,'span_id','spanId')
      ?? (/^(span\.agent\.|agent\.instance\.)/.test(type) ? memberInstance(event) : undefined);
    if (!phase) {
      const mapped = /^model\.call\.(failed|interrupted)$/.test(type) ? 'model.call.completed'
        : /^agent\.instance\.(failed|interrupted)$/.test(type) ? 'agent.instance.completed' : type;
      const item = { ...event, type: mapped, spanId: span, parentSpanId: parentId, instanceId: memberInstance(event) };
      originals.set(item, event);
      if (mapped === 'agent.instance.started' || mapped === 'agent.instance.completed'
          || mapped === 'span.agent.start' || mapped === 'span.agent.end') {
        // A reply shared by the whole team is not a member invocation ID.
        const id = span ?? attr(event,'callId','call_id');
        const key = id ? JSON.stringify([attr(event,'officialSessionId'),event.runId ?? attr(event,'run_id'),id]) : 'event:' + event.id;
        const group = agents.get(key) ?? [];
        group.push(item);
        agents.set(key,group);
      } else others.push(item);
      continue;
    }
    const callId = attr(event, 'toolCallId','tool_call_id','tool_use_id','callId','call_id') ?? span
      ?? (type.startsWith('agent.tool_') ? attr(event, 'id') : undefined);
    const label = event.toolName ?? attr(event, 'toolName','tool_call_name','tool_name','name');
    const key = callId && JSON.stringify([attr(event,'officialSessionId'),event.runId ?? attr(event,'run_id'),
      memberInstance(event) ?? attr(event,'memberKey','member_key'),attr(event,'execution_request_id'),callId]);
    const prior = key ? pending.get(key) : undefined;
    const matching = prior && (!label || prior.label === label || prior.label === '工具调用');
    const merge = matching && (phase === 'end' || (phase === 'start' &&
      prior.events.every(e => phases.get(eventType(e)) === 'ready')));
    const node: TraceNode = merge ? prior : {
      id: 'tool:' + event.id, kind: 'tool', label: label ?? '工具调用', callId, parentId, events: [],
    };
    if (!merge) tools.push(node);
    if (label) node.label = label;
    node.events.push(event);
    if (phase === 'start' && object(event.payload?.capture).executionStart !== 'not_captured')
      node.start = executionTimestamp(event);
    if (phase === 'end') {
      node.end = executionTimestamp(event);
      if (key && merge) pending.delete(key);
    } else if (key) pending.set(key, prior === undefined || merge ? node : null);
  }
  const trace: TraceNode[] = [];
  const append = (node: TraceNode) => {
    node.events = node.events.map(e => originals.get(e) ?? e);
    trace.push(node);
  };
  function sameMember(items: Event[]) {
    const instances = new Set(items.map(memberInstance).filter(Boolean));
    const members = new Set(items.map(e => attr(e,'member_key','memberKey')).filter(Boolean));
    return instances.size <= 1 && members.size <= 1;
  }
  for (const group of agents.values()) {
    // Keep ambiguous starts and completions independently inspectable.
    if (group.length === 2 && sameMember(group)) traceNodes(group).forEach(append);
    else for (const event of group) traceNodes([event]).forEach(append);
  }
  for (const node of traceNodes(others)) {
    if (node.kind === 'model' && !sameMember(node.events)) {
      for (const event of node.events) traceNodes([event]).forEach(append);
    } else append(node);
  }
  return trace.concat(tools).sort((a,b) => order.get(a.events[0])! - order.get(b.events[0])!);
}
