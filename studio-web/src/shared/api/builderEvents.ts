import type {BuilderAgentStep as AgentStep} from '@agent-studio/contracts/skill-workspace';
import {ApiError} from './client';

const tools = ['studio_read_text', 'studio_write_text', 'load_skill_through_path',
  'studio_list_skills', 'studio_list_mcp', 'studio_list_prompts', 'studio_list_models',
  'studio_list_cards', 'studio_list_knowledge'] as const;
const kinds = ['model_start', 'model_end', 'tool_start', 'tool_end'] as const;
export function deliveryUnknown(): never {
  const code = 'BUILDER_DELIVERY_RESULT_UNKNOWN';
  throw new ApiError(code, 409, code);
}

const stepFields = new Set(['step', 'seq', 'kind', 'at', 'iteration', 'tool', 'failed']);

export function isBuilderTimestamp(value: unknown): value is string {
  return typeof value === 'string' && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d{1,9})?Z$/.test(value) &&
    Number.isFinite(Date.parse(value));
}

export function isAgentStep(record: AgentStep | {step: string; at: string}): record is AgentStep {
  if (record?.step !== 'agent' || !('kind' in record) || !kinds.includes(record.kind)) return false;
  const {kind, seq, at, iteration, failed, tool} = record;
  return Object.keys(record).every(field => stepFields.has(field)) &&
    typeof seq === 'string' && /^[1-9]\d{0,17}$/.test(seq) &&
    isBuilderTimestamp(at) &&
    (iteration === undefined || (Number.isInteger(iteration) && iteration > 0 && iteration <= 2147483647)) &&
    (failed === undefined || (kind.endsWith('_end') && typeof failed === 'boolean')) &&
    (kind.startsWith('tool_') ? tool !== undefined && tools.includes(tool) : tool === undefined);
}

export function readAgentStep(record: AgentStep, previous?: AgentStep) {
  if (!isAgentStep(record) || (previous && BigInt(record.seq) <= BigInt(previous.seq))) return deliveryUnknown();
  return record;
}

export function sameAgentStep(a: AgentStep, b: AgentStep) {
  return a.seq === b.seq && a.kind === b.kind && a.at === b.at && a.iteration === b.iteration &&
    a.tool === b.tool && a.failed === b.failed;
}

/** A reconnect may deliver an identical event twice. Conflicting replays are never progress. */
export function agentStepReader() {
  const seen = new Map<string, AgentStep>();
  let previous: AgentStep | undefined;
  return (step: AgentStep) => {
    if (!isAgentStep(step)) return deliveryUnknown();
    const earlier = seen.get(step.seq);
    if (earlier) {
      if (!sameAgentStep(earlier, step)) return deliveryUnknown();
      return undefined;
    }
    previous = readAgentStep(step, previous);
    seen.set(step.seq, step);
    return step;
  };
}

// Both builders share the same transport, but verify their own final receipt.
export async function* builderEvents(response: Response) {
  const reader = response.body?.getReader();
  if (!reader) return deliveryUnknown();
  const decode = new TextDecoder('utf-8', {fatal:true});
  let buffer = '';
  try {
    while (true) {
      const {value, done} = await reader.read();
      if (done) return deliveryUnknown();
      buffer += decode.decode(value, {stream:true});
      let next;
      while ((next = /\r?\n\r?\n/.exec(buffer))) {
        const frame = buffer.slice(0, next.index);
        buffer = buffer.slice(next.index + next[0].length);
        const data = frame.split(/\r?\n/).filter(line => line.startsWith('data:'))
          .map(line => line.slice(5).trimStart()).join('\n');
        if (!data) continue;
        const event = JSON.parse(data);
        if (event.type === 'error' && typeof event.error === 'string' && Number.isInteger(event.status)) {
          if (event.status === 401) window.dispatchEvent(new Event('studio:session-expired'));
          throw new ApiError(event.error, event.status, event.error);
        }
        yield event;
      }
      if (buffer.length > 8 * 1024 * 1024) return deliveryUnknown();
    }
  } catch (error) {
    if (error instanceof ApiError) throw error;
    return deliveryUnknown();
  } finally {
    void reader.cancel().catch(() => {});
  }
}
