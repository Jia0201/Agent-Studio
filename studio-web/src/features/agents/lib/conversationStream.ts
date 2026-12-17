import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentReplyPreview } from '@agent-studio/contracts/legacy/agent/executions';

export type ReplyPreview = AgentReplyPreview;

export function readPreview(value: unknown, runId: string): ReplyPreview | undefined {
  const p = value as Partial<ReplyPreview> | null;
  if (p?.runId === runId && typeof p.replyId === 'string' && p.replyId &&
    typeof p.eventId === 'string' && p.eventId && typeof p.text === 'string' && p.text)
    return {runId, replyId:p.replyId, eventId:p.eventId, text:p.text};
}

export function publicDelta(event: AgentEvent) {
  if (event.eventType !== 'agent.output.delta' || event.completeness === 'redacted' ||
    event.completeness === 'not_captured') return;
  const p = event.payload;
  const f = p.frameworkEvent as Record<string,unknown> | undefined;
  const original = p.officialEvent as Record<string,unknown> | undefined;
  if (p.source || f?.source || original?.source || f?.member_instance_id || p.memberInstanceId ||
    original?.type === 'agent.child_message') return;
  const text = f?.delta ?? p.delta;
  return typeof text === 'string' ? text : undefined;
}

export function isAction(type: string) {
  return type.startsWith('tool.') || type === 'skill.loaded' || type === 'user.tool_confirmation'
    || type === 'session.requires_action' || type === 'session.status_requires_action';
}

/** Only public text with a durable sequence goes into history. Current text stays in the
 * regular answer until an actual action follows it. No model reasoning or raw evidence. */
export function conversationStages(ordered: AgentEvent[]) {
  const replies = new Map<string,string>();
  const consumed = new Set<string>();
  const pending = new Map<string,{sequence:string;text:string}>();
  const sequences: string[]=[];
  const flush = () => {
    for (const sequence of sequences) consumed.add(sequence);
    sequences.length=0;
    for (const part of pending.values()) replies.set(part.sequence, part.text);
    pending.clear();
  };
  for (const event of ordered) {
    if (event.completeness === 'not_captured' || event.completeness === 'redacted') continue;
    const p = event.payload;
    const seq = event.eventSequence!;
    const text = publicDelta(event);
    if (text) {
      const f = p.frameworkEvent as Record<string,unknown> | undefined;
      const key = JSON.stringify([p.outputGroup,event.instanceId,p.memberKey,f?.reply_id,event.spanId]);
      const previous = pending.get(key);
      if (previous) previous.text += text;
      else pending.set(key,{sequence:seq,text});
      sequences.push(seq);
    }
    if (isAction(event.eventType)) flush();
    // This field is projected by the platform for a verified root response with tools.
    if (event.eventType === 'model.call.completed' && typeof p.studioReply === 'string' && p.studioReply) {
      if (!pending.size) replies.set(seq,p.studioReply);
      else flush();
    }
  }
  return {replies,consumed};
}
