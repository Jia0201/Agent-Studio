import {sessionFiles} from '@agent-studio/contracts/legacy/agent/sandbox';
import {
  activeRun, authorizationLost, ChannelError, durable, failureLabels, type AgentRunView, type ChannelClient,
} from './channel';

export type Reply = {runId: string; text: string; replyId?: string};
export type Feed = {run: AgentRunView; cursor: string; reply: Reply};
// On submission this field is the position before the input. History snapshots can already be
// ahead of the displayed text and must instead replay from the beginning of the selected run.
export function startFeed(run: AgentRunView, receipt = false): Feed {
  const cursor = receipt && durable(run.lastSequence) ? run.lastSequence : '0';
  return {run, cursor, reply:{runId:run.id, text:run.result?.text ?? ''}};
}

const deltaFields = new Set(['schemaVersion', 'eventId', 'runId', 'eventType', 'eventSequence', 'occurredAt', 'payload']);
const runFields = new Set(['id', 'sessionId', 'status', 'result', 'createdAt', 'lastSequence',
  'attachments', 'generatedFiles', 'scriptApproval', 'failureReason']);
const statuses = new Set(['running', 'waiting_input', 'waiting_tool_confirmation', 'cancel_requested',
  'succeeded', 'failed', 'cancelled', 'timed_out', 'unknown']);
const maxFrame = 2 * 1024 * 1024;
function invalid(): never {
  throw new ChannelError(409, 'INVALID_EVENT_STREAM', '无法核对回复。');
}

function readState(data: unknown, previous: Feed): Feed {
  const frame = data as {sessionId?: string; runId?: string; nextCursor?: string; run?: AgentRunView};
  const current = previous.run;
  if (frame?.sessionId !== current.sessionId || frame.runId !== current.id ||
    !durable(frame.nextCursor) || Object.keys(frame).length !== 4) invalid();
  const state = frame.run;
  if (state?.id !== current.id || state.sessionId !== current.sessionId || !statuses.has(state.status)
    || !Object.keys(state).every(key => runFields.has(key))
    || (state.failureReason !== undefined && (state.status !== 'failed' || typeof state.failureReason !== 'string'
        || !Object.prototype.hasOwnProperty.call(failureLabels, state.failureReason)))
    || (state.lastSequence !== undefined && !durable(state.lastSequence) && state.lastSequence !== '0')
    || (state.createdAt !== undefined && typeof state.createdAt !== 'string')
    || (state.result != null && (typeof state.result.text !== 'string' || Object.keys(state.result).length !== 1))) invalid();
  for (const files of [state.attachments, state.generatedFiles]) {
    if (files !== undefined && (!Array.isArray(files) || sessionFiles(files).length !== files.length)) invalid();
  }
  const ticket = state.scriptApproval;
  if (ticket !== undefined && (!ticket || state.status !== 'waiting_tool_confirmation'
    || Object.keys(ticket).length !== 4 || typeof ticket.approvalId !== 'string' || typeof ticket.expiresAt !== 'string'
    || typeof ticket.language !== 'string' || typeof ticket.inputSha256 !== 'string')) invalid();
  if (BigInt(frame.nextCursor) <= BigInt(previous.cursor)) return previous;
  const run = {...current, scriptApproval:undefined, ...state};
  const reply = run.result ? {runId:run.id, text:run.result.text} : previous.reply;
  return {run, cursor:frame.nextCursor, reply};
}

function applyFrame(raw: string, previous: Feed, allowDelta: boolean): Feed {
  if (raw.length > maxFrame) invalid();
  const lines = raw.split(/\r?\n/);
  const data = lines.filter(line => line.startsWith('data:')).map(line => line.slice(5)).join('\n');
  if (!data && lines.every(line => !line || line.startsWith(':'))) return previous;
  const types = lines.filter(line => line.startsWith('event:'));
  if (types.length !== 1) invalid();
  const type = types[0].slice(6).trim();
  let value: unknown;
  try { value = JSON.parse(data); } catch { invalid(); }
  if (type === 'state') return readState(value, previous);
  if (!allowDelta || type !== 'delta') invalid();
  const event = value as {
    runId:string; schemaVersion:string; eventId:string; eventType:string; eventSequence:string;
    occurredAt:string; payload:{reply_id:string; delta:string};
  };
  if (event?.runId !== previous.run.id || event.eventType !== 'agent.output.delta'
    || event.schemaVersion !== 'agent-event/0.1.0' || !durable(event.eventSequence)
    || !Object.keys(event).every(key => deltaFields.has(key))
    || typeof event.eventId !== 'string' || !event.eventId || event.eventId.length > 128
    || typeof event.occurredAt !== 'string' || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?Z$/.test(event.occurredAt)
    || typeof event.payload?.reply_id !== 'string' || !event.payload.reply_id.trim() || event.payload.reply_id.length > 128
    || typeof event.payload.delta !== 'string' || !event.payload.delta || event.payload.delta.length > 65536
    || Object.keys(event.payload).length !== 2) invalid();
  if (BigInt(event.eventSequence) <= BigInt(previous.cursor)) return previous;
  const {reply_id:replyId, delta} = event.payload;
  const text = previous.reply.replyId === replyId ? previous.reply.text + delta : delta;
  if (text.length > maxFrame) invalid();
  return {run:previous.run, cursor:event.eventSequence, reply:{runId:event.runId, replyId, text}};
}

async function* frames(body: ReadableStream<Uint8Array>, signal: AbortSignal) {
  const reader = body.getReader();
  const decoder = new TextDecoder('utf-8', {fatal:true});
  const stop = () => { void reader.cancel().catch(() => {}); };
  signal.addEventListener('abort', stop, {once:true});
  let buffer = '';
  try {
    while (true) {
      signal.throwIfAborted();
      const idle = setTimeout(stop, 90_000);
      const chunk = await reader.read().finally(() => clearTimeout(idle));
      if (chunk.done) return;
      buffer += decoder.decode(chunk.value, {stream:true});
      let separator;
      while ((separator = /\r?\n\r?\n/.exec(buffer))) {
        yield buffer.slice(0, separator.index);
        buffer = buffer.slice(separator.index + separator[0].length);
      }
      if (buffer.length > maxFrame) invalid();
    }
  } finally {
    signal.removeEventListener('abort', stop);
    stop();
    reader.releaseLock();
  }
}

function backoff(ms: number, signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    const cancel = () => { clearTimeout(timer); reject(signal.reason); };
    const timer = setTimeout(() => { signal.removeEventListener('abort', cancel); resolve(); }, ms);
    signal.addEventListener('abort', cancel, {once:true});
  });
}

// Recovery is another authenticated subscription only. Never re-post a turn or query a JSON event page.
export async function subscribeTurn(client: ChannelClient, initial: Feed, signal: AbortSignal,
    publish: (value: Feed) => void) {
  let current = initial;
  const delays = [500, 1500, 4000];
  for (let attempt = 0; ; attempt++) {
    signal.throwIfAborted();
    try {
      const body = await client.subscribe(initial.run.sessionId, initial.run.id, current.cursor, signal);
      for await (const raw of frames(body, signal)) {
        signal.throwIfAborted();
        const next = applyFrame(raw, current, client.streamsReplies);
        if (next === current) continue;
        current = next;
        publish(current);
        if (!activeRun(current.run)) return;
      }
      throw new Error('Incomplete stream');
    } catch (cause) {
      signal.throwIfAborted();
      if (attempt >= delays.length || (cause instanceof ChannelError &&
        (authorizationLost(cause.status, cause.code) || cause.status < 500 && ![408, 429].includes(cause.status)))) throw cause;
      await backoff(delays[attempt], signal);
    }
  }
}
