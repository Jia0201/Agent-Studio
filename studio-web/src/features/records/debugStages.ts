import { eventType, type TraceNode } from '@/entries/java/evidence';
import { attr, memberInstance, object as debugObject, string as debugText } from './debugTraceNodes';
import type { DebugGraph } from './debugPresentation';

export type Stage = { node: TraceNode; title: string; iteration?: number; parts: TraceNode[]; child?: TraceNode };
export type SelectStep = (node: string, stage?: string) => void;
export const requestId = (node: TraceNode) => attr(node.events[0], 'request_id', 'requestId');
export const purpose = (node: TraceNode) => attr(node.events[0], 'purpose');
export const role = (node: TraceNode) => attr(node.events[0], 'model_role');
export const last = (node: TraceNode) => node.events[node.events.length - 1];

export function preview(node: TraceNode, field: 'input' | 'output' | 'request' | 'response') {
  for (const event of node.events) {
    const details = debugObject(event.payload?.debugDetails);
    if (details[field] !== undefined || details[field + 'Truncated'] === true)
      return { value: details[field], truncated: details[field + 'Truncated'] === true };
  }
  for (const event of node.events) {
    const p = debugObject(event.payload), f = debugObject(p.frameworkEvent);
    const legacy = {
      request: [p.request,p.finalRequest,f.request], response: [p.response,f.response],
      input: [p.arguments,f.arguments,p.input,f.input,event.toolInput],
      output: [p.output,p.result,f.output,f.result,event.toolOutput,p.text,event.content],
    }[field].find(value => value !== undefined);
    if (legacy !== undefined) return { value: legacy, truncated: false };
  }
  return { value: undefined, truncated: false };
}

export function resultState(node: TraceNode) {
  const event = last(node), type = eventType(event);
  const p = debugObject(event.payload), f = debugObject(p.frameworkEvent);
  const status = attr(event,'status','state')?.toLowerCase();
  if (/\.(failed|interrupted)$/.test(type) || p.isError === true || f.isError === true ||
      p.error || status === 'failed' || status === 'error') return '失败';
  if (status === 'clarify') return '需要澄清';
  if (type.endsWith('.unknown') || status === 'unknown') return '结果未知';
  if (status === 'cancelled' || status === 'canceled' || status === 'interrupted') return '已中断';
  if (/\.(arguments_ready|tool_use)$/.test(type)) return '参数就绪';
  if (/\.(started|start|call)$|_start$/.test(type)) return '未收到结果';
  if (status && !['success','succeeded','completed','ok'].includes(status)) return '结果未知';
  return '已返回';
}

export function decision(node: TraceNode, names: Map<string,string>) {
  const selection = attr(last(node), 'selection');
  if (selection === 'RETHINK') return '重新决策，本次未执行工具';
  if (selection === ':clarify') return '向用户请求澄清';
  if (selection && purpose(node) === 'route') return '选择智能体 ' + (names.get(selection) ?? selection);
  if (selection) return '选择工具 ' + selection.replace(/^call_\d+_/, '');
  return debugText(last(node).payload?.studioReply);
}

export function indexStages(root: TraceNode, final: TraceNode | undefined, nodes: TraceNode[]) {
  const scopes = new Map<string, TraceNode | null>();
  const groups = new Map<string, TraceNode[]>();
  const unassigned: TraceNode[] = [];
  const position = new Map(nodes.map((node, i) => [node, i]));
  const members = nodes.filter(n => n.kind === 'agent' && n !== root);
  const memberKey = (node: TraceNode) => attr(node.events[0],'member_key','memberKey');
  for (const agent of members) {
    for (const alias of new Set([agent.callId,memberInstance(agent.events[0])])) {
      if (alias) scopes.set(alias, scopes.has(alias) ? null : agent);
    }
  }
  for (const node of nodes) {
    if (node === root || node === final) continue;
    const agent = node.kind === 'agent';
    const instance = node.events.map(memberInstance).find(Boolean);
    const parent = node.parentId ? scopes.get(node.parentId) : undefined;
    const owner = !agent && instance ? scopes.get(instance) : parent;
    const key = memberKey(node);
    const ambiguous = agent && (scopes.get(instance ?? node.callId ?? '') === null
      || !['span.agent.start','agent.instance.started'].includes(eventType(node.events[0])));
    const missingOwner = !agent && (instance || key) && !owner;
    const wrongMember = !agent && owner && key && memberKey(owner) && key !== memberKey(owner);
    if (ambiguous || missingOwner || wrongMember || parent === null || owner === node || (parent && parent !== owner)) {
      unassigned.push(node);
      continue;
    }
    const id = owner?.id ?? root.id;
    const group = groups.get(id) ?? [];
    group.push(node);
    groups.set(id,group);
  }
  const stages = new Map<string,Stage[]>();
  for (const [id, group] of groups) stages.set(id, groupStages(group));
  const returns = new Map<string,Stage>();
  const parents = new Map<string, TraceNode>();
  for (const owner of [root,...members]) {
    const steps = stages.get(owner.id) ?? [];
    for (const [i,stage] of steps.entries()) {
      const child = stage.child, next = steps[i + 1];
      if (child) parents.set(child.id,owner);
      if (!child || !next || resultState(child) !== '已返回') continue;
      const end = last(child), start = next.node.events[0];
      if (!/^(agent[.]instance[.]completed|span[.]agent[.]end)$/.test(eventType(end))) continue;
      if (position.get(next.node)! <= position.get(child)!) continue;
      if (/^[0-9]+$/.test(end.seq) && /^[0-9]+$/.test(start.seq) && BigInt(start.seq) <= BigInt(end.seq)) continue;
      returns.set(child.id,next);
    }
  }
  return { stages, returns, parents, unassigned };
}

export function stagesFor(graph: DebugGraph, owner: TraceNode): Stage[] {
  return graph.stages.get(owner.id) ?? [];
}

function groupStages(nodes: TraceNode[]): Stage[] {
  const stages: Stage[] = [];
  const requests = new Map<string, Stage | null>();
  const register = (node: TraceNode, title: string, iteration?: number) => {
    const stage: Stage = { node, title, iteration, parts: [] };
    stages.push(stage);
    const key = node.kind === 'model' && requestId(node);
    if (key) requests.set(key, requests.has(key) ? null : stage);
    return stage;
  };
  let iterations = 0;
  for (const node of nodes) {
    const event = node.events[0];
    if (node.kind === 'agent') {
      const route = requests.get(attr(event,'route_request_id') ?? '');
      if (route && purpose(route.node) === 'route' && !route.child) route.child = node;
      else register(node,'委派任务').child = node;
      continue;
    }
    const ref = attr(event,'execution_request_id');
    const execution = ref && requests.get(ref);
    if (execution && execution.iteration && (node.kind === 'tool' || purpose(node) === 'action')) {
      execution.parts.push(node);
      continue;
    }
    if (node.kind === 'model') {
      const job = purpose(node);
      if (job === 'plan') register(node,'制定计划');
      else if (job === 'aggregate') register(node,'汇总回复');
      else if (job === 'route') register(node,'选择智能体');
      else if (job === 'context_compaction') register(node,'压缩上下文');
      else if (job === 'action' || role(node) === 'decision') register(node,'动作决策');
      else if (node.events.some(e => ['model.call.started','span.model_request_start'].includes(eventType(e)))) {
        const recorded = event.payload?.iteration;
        const index = typeof recorded === 'number' && Number.isSafeInteger(recorded) && recorded > 0 ? recorded : undefined;
        const label = index ? 'ReAct ' + index : '模型调用 ' + (iterations + 1);
        register(node,label,index ?? iterations + 1);
        iterations++;
      } else register(node,'模型响应');
    } else if (node.kind === 'tool') register(node,node.label);
    else register(node,'回复输出');
  }
  return stages;
}

export function cycleCount(stages: Stage[]) {
  const calls = stages.filter(s => s.iteration);
  if (!calls.length) return undefined;
  const recorded = calls.every(s => s.node.events[0].payload?.iteration === s.iteration);
  return calls.length + (recorded ? ' 次 ReAct' : ' 次执行模型调用');
}

export function agentName(node: TraceNode) {
  return node.label === 'Agent 记录' ? '成员智能体' : node.label;
}

export function stageAfter(graph: DebugGraph, child: TraceNode) {
  return graph.returns.get(child.id)?.node.id;
}
