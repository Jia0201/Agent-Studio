import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import type { AgentMessageView } from '../types';
import { mergeAgentEvents } from '../hooks/useAgentDebug';

type MessageRow = { message: AgentMessageView; execution?: AgentRunView };

/** Keep a stable assistant slot from the first event to the final reply. */
export function conversationRows(
  messages: AgentMessageView[], runs: AgentRunView[], sessionId: string, current?: AgentRunView | null,
): MessageRow[] {
  const pending = new Map(runs.filter(run => run.sessionId === sessionId).map(run => [run.id, run]));
  if (current?.sessionId === sessionId) pending.set(current.id, current);
  const replies = new Set(messages.filter(m => m.role === 'assistant').map(m => m.runId));
  const rows: MessageRow[] = [];
  for (const message of messages) {
    const execution = message.runId ? pending.get(message.runId) : undefined;
    if (execution && message.role === 'assistant') {
      rows.push({ message, execution });
      pending.delete(execution.id);
    } else {
      rows.push({ message });
      if (execution && message.role === 'user' && !replies.has(execution.id)) {
        // A display slot only. Never inject a message into the conversation or model context.
        rows.push({ execution, message: {
          id: execution.id + ':activity', role: 'assistant', content: '', runId: execution.id,
          memberLabel: execution.presentation?.name, icon: execution.presentation?.icon,
          sequence: execution.lastSequence, createdAt: execution.createdAt,
        } });
        pending.delete(execution.id);
      }
    }
  }
  return rows;
}

const object = (value: unknown): Record<string, unknown> =>
  value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
const label = (value: unknown) => typeof value === 'string'
  && /^[\p{L}\p{N} ._:/()-]{1,80}$/u.test(value) && !/^(?:sk-|bearer |https?:)/i.test(value)
  ? value.trim() : '';
type RecordRow = {
  sequence: string;
  title: string;
  detail?: string;
  at?: string;
  recorded?: boolean;
  tone: 'done' | 'error' | 'notice' | 'pending';
};

/** Allow-listed event metadata only. No requests, tool payloads, generated text or reasoning. */
export function conversationRecords(run: AgentRunView, source: AgentEvent[]): RecordRow[] {
  const records: RecordRow[] = [];
  const members = new Map(run.members?.map(member => [member.key, member.name]));
  const tools = new Map<string, {name:string; target?:string; row:RecordRow}>();
  for (const event of mergeAgentEvents([], source, run.id)) {
    if (event.completeness === 'not_captured' || event.completeness === 'redacted') continue;
    const p = event.payload;
    const f = object(p.frameworkEvent);
    const capture = object(p.capture);
    const memberKey = label(p.memberKey ?? f.member_key);
    const member = members.get(memberKey) || memberKey;
    const record = (title: string, detail?: string, tone: RecordRow['tone'] = 'done') => {
      const timed = capture.timing !== 'not_captured' && Number.isFinite(Date.parse(event.occurredAt));
      records.push({ sequence: event.eventSequence!, title, detail, tone,
        at: timed ? event.occurredAt : undefined, recorded: capture.timing === 'recorded_only' });
    };
    const failed = p.isError === true || f.isError === true || p.state === 'ERROR' || f.state === 'ERROR' || !!p.error;
    switch (event.eventType) {
      case 'session.requires_action':
      case 'session.status_requires_action': record('请求用户确认', member, 'notice'); break;
      case 'user.tool_confirmation': record('已收到确认决定'); break;
      case 'tool.call':
      case 'tool.result':
      case 'tool.operation.arguments_ready':
      case 'tool.operation.started':
      case 'tool.operation.completed':
      case 'tool.operation.succeeded':
      case 'tool.operation.failed':
      case 'tool.operation.unknown': {
        const id = p.callId ?? f.tool_call_id ?? p.toolCallId ?? p.tool_call_id;
        const key = typeof id === 'string' && id ? JSON.stringify([event.instanceId ?? p.memberInstanceId, id]) : '';
        const known = tools.get(key);
        const name = label(f.tool_call_name ?? p.toolName ?? p.tool_name ?? f.name);
        const prior = name && known?.name && name !== known.name ? undefined : known;
        const tool = name || prior?.name || '';
        const target = object(f.input ?? p.input).agent_id;
        // Only resolve an explicitly selected member from the frozen deployment, never print arguments.
        const targetName = typeof target === 'string' ? members.get(target) : prior?.target;
        const delegation = tool === 'agent_spawn';
        const command = ['studio_python','studio_node','studio_java','studio_shell','execute_command','run_command','shell'].includes(tool);
        const detail = [member, delegation ? targetName : ({studio_python:'Python',studio_java:'Java',studio_node:'JavaScript',studio_shell:'Shell'} as Record<string,string>)[tool] ?? tool]
          .filter(Boolean).join(delegation ? ' → ' : ' · ');
        const action = delegation ? '委派成员' : command ? '执行命令' : '调用工具';
        const ready = event.eventType === 'tool.operation.arguments_ready';
        const started = event.eventType === 'tool.call' || event.eventType === 'tool.operation.started';
        const uncertain = event.eventType === 'tool.operation.unknown' || p.state === 'UNKNOWN';
        const error = failed || event.eventType === 'tool.operation.failed';
        if (ready || started) record(ready ? '准备' + action : action, detail, 'pending');
        else if (uncertain) record(action + '结果未知', detail, 'notice');
        else if (error) record(action + '失败', detail, 'error');
        else record('已' + action, detail);
        // Only an explicit call identifier can collapse start/result into a single row.
        const next = records.at(-1)!;
        if (prior) {
          Object.assign(prior.row, next, {sequence:prior.row.sequence, detail:detail || prior.row.detail});
          records.pop();
        }
        if (key && (ready || started)) tools.set(key,{name:tool, target:targetName, row:prior?.row ?? next});
        else tools.delete(key);
        break;
      }
      case 'skill.loaded': record('已加载 Skill', member); break;
    }
  }
  return records;
}
