import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import type { AgentMessageView } from '../types';
import { mergeAgentEvents } from '../hooks/useAgentDebug';

type MessageRow = { message: AgentMessageView; execution?: AgentRunView };

/** One disclosure per persisted turn, even while its first answer is still pending. */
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
  tone: 'done' | 'error' | 'notice';
};

/** Allow-listed event metadata only. No requests, tool payloads, generated text or reasoning. */
export function conversationRecords(run: AgentRunView, source: AgentEvent[]): RecordRow[] {
  const records: RecordRow[] = [];
  const members = new Map(run.members?.map(member => [member.key, member.name]));
  const tools = new Map<string, string>();
  for (const event of mergeAgentEvents([], source, run.id)) {
    if (event.completeness === 'not_captured') continue;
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
    const model = [member, label(f.model_name ?? p.modelName ?? p.model_name)].filter(Boolean).join(' · ');
    const failed = p.isError === true || f.isError === true || p.state === 'ERROR' || !!p.error;
    switch (event.eventType) {
      case 'run.started': record('开始执行'); break;
      case 'agent.instance.started': record('成员开始执行', member || label(f.name)); break;
      case 'agent.instance.completed': record(failed ? '成员执行失败' : '成员结束执行', member, failed ? 'error' : 'done'); break;
      case 'agent.instance.failed': record('成员执行失败', member, 'error'); break;
      case 'model.call.started': record('发起模型请求', model); break;
      case 'model.call.completed': record(failed ? '模型调用失败' : '收到模型响应', model, failed ? 'error' : 'done'); break;
      case 'model.call.failed': record('模型调用失败', model, 'error'); break;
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
        const id = p.callId ?? f.tool_call_id ?? p.toolCallId ?? event.spanId;
        const key = typeof id === 'string' && id ? JSON.stringify([event.instanceId ?? p.memberInstanceId, id]) : '';
        const name = label(f.tool_call_name ?? p.toolName ?? p.tool_name ?? f.name);
        const target = object(f.input ?? p.input).agent_id;
        // Only resolve an explicitly selected member from the frozen deployment, never print arguments.
        const targetName = typeof target === 'string' ? members.get(target) : undefined;
        if (key && name) tools.set(key, name);
        const tool = name || tools.get(key);
        const delegation = tool === 'agent_spawn';
        const detail = [member, delegation ? targetName : tool].filter(Boolean).join(delegation ? ' → ' : ' · ');
        if (event.eventType === 'tool.operation.arguments_ready')
          record(delegation ? '已准备成员委派' : '工具参数已就绪', detail);
        else if (event.eventType === 'tool.call' || event.eventType === 'tool.operation.started')
          record(delegation ? '发起成员委派' : '发起工具调用', detail);
        else if (event.eventType === 'tool.operation.unknown' || p.state === 'UNKNOWN')
          record(delegation ? '委派结果未知' : '工具结果未知', detail, 'notice');
        else if (failed || event.eventType === 'tool.operation.failed')
          record(delegation ? '成员委派失败' : '工具调用失败', detail, 'error');
        else record(delegation ? '收到成员委派结果' : '收到工具结果', detail);
        break;
      }
      case 'skill.loaded': record('已加载 Skill', member); break;
      case 'agent.output.completed': record(member ? '收到成员回复' : '收到完整回复', member); break;
      case 'run.failed': record('运行失败', undefined, 'error'); break;
      case 'run.cancelled': record('运行已取消', undefined, 'notice'); break;
      case 'run.timed_out': record('运行超时', undefined, 'error'); break;
      case 'run.unknown': record('结果未知', undefined, 'notice'); break;
      case 'run.succeeded': record('执行完成'); break;
    }
  }
  return records;
}
