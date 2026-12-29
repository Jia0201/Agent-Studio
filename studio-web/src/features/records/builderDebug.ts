import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import type { BuilderAgentStep } from '@agent-studio/contracts/skill-workspace';
import type { Event } from '@/entries/java/api';
import { api } from '@/shared/api/client';
import { isBuilderTimestamp, readAgentStep } from '@/shared/api/builderEvents';
import { assertLocatedRun, debugLocatorPath, type DebugData, type DebugLocator } from './debugApi';
import { builderAgentId } from '@/features/agents/lib/debugSessions';

export { builderAgentId };

type Receipt = {
  runId: string; traceId?: string; input: string; reply: string;
  summary?: string[]; state?: string;
  records?: {step: string; at: string}[];
  agentSteps?: BuilderAgentStep[];
};
type Details = {events: Event[]; builderChanges: string[]};
export type BuilderDebug = {runs: AgentRunView[]; details: Map<string, Details>};

const phases = {
  model_start: 'span.model_request_start', model_end: 'span.model_request_end',
  tool_start: 'tool.call', tool_end: 'tool.result',
};

/** Only public, ordered root steps enter the graph. Never copy a model payload or infer a tool from a draft. */
function projectSteps(turn: Pick<Receipt, 'runId' | 'agentSteps'>) {
  const steps = turn.agentSteps ?? [];
  if (!Array.isArray(steps)) throw new Error('创建会话步骤无效');
  const pending = new Map<string, Event | null>();
  return steps.map((step, index) => {
    readAgentStep(step, steps[index - 1]);
    const event: Event = {
      id: step.seq, seq: step.seq, type: phases[step.kind], runId: turn.runId, occurredAt: step.at,
      toolName: step.tool,
      payload: {run_id: turn.runId, iteration: step.iteration, toolName: step.tool, isError: step.failed},
    };
    // A receipt carries sequence numbers, not span IDs. Group only an unambiguous pair
    // for rendering. Overlapping calls sharing a name must remain independently inspectable.
    const key = step.tool ?? 'model';
    if (step.kind.endsWith('_start')) {
      pending.set(key, pending.has(key) ? null : event);
    } else {
      const start = pending.get(key);
      const iteration = start?.payload?.iteration;
      if (start && (iteration === undefined || step.iteration === undefined || step.iteration === iteration)) {
        start.spanId = event.spanId = 'step-' + start.seq;
      }
      pending.delete(key);
    }
    return event;
  });
}

/** The historical timeline needs one run's public step metadata, never the conversation. */
export async function readBuilderSteps(locator: DebugLocator, signal: AbortSignal) {
  debugLocatorPath(locator);
  if (!locator.sessionId || !locator.runId || !locator.traceId) throw new Error('创建会话定位信息不完整');
  const query = new URLSearchParams({runId:locator.runId});
  const receipt = await api<{id:string; runId:string; traceId:string; agentSteps:BuilderAgentStep[]}>(
    '/agent-builder/sessions/' + locator.sessionId + '/debug/steps?' + query, {signal, cache:'no-store'});
  if (!Array.isArray(receipt?.agentSteps)) throw new Error('创建会话步骤无效');
  const run = assertLocatedRun({
    sessionId:receipt.id, agentId:builderAgentId, id:receipt.runId, traceId:receipt.traceId,
    input:'', result:null, status:'succeeded', errorCode:null, safeMessage:null,
    createdAt:'', lastSequence:'', applicationVersionId:'',
    capture:{input:'not_captured', attempt:'not_captured', startedAt:'not_captured', endedAt:'not_captured'},
  }, locator);
  return {run, events:projectSteps(receipt)};
}

export async function readBuilderDebug(sessionId: string, signal: AbortSignal): Promise<BuilderDebug> {
  const locator = {sessionId, runId:'', attemptId:''};
  debugLocatorPath(locator);
  const session = await api<{id: string; turns: Receipt[]}>(
    '/agent-builder/sessions/' + sessionId + '/debug', {signal, cache:'no-store'});
  if (session?.id !== sessionId || !Array.isArray(session.turns)) throw new Error('创建会话与请求不一致');
  const details = new Map<string, Details>();
  const runs = session.turns.map(turn => {
    if (!turn || typeof turn.input !== 'string' || typeof turn.reply !== 'string' ||
        typeof turn.runId !== 'string' || details.has(turn.runId) ||
        (turn.traceId != null && (typeof turn.traceId !== 'string' || !/^[a-f0-9]{32}$/.test(turn.traceId))) ||
        (turn.summary != null && (!Array.isArray(turn.summary) || turn.summary.some(line => typeof line !== 'string'))) ||
        (turn.records != null && !Array.isArray(turn.records))) throw new Error('创建会话记录无效');
    const steps = projectSteps(turn);
    const builderChanges = (turn.summary ?? []).map(line => {
      if (turn.state === 'undone') return line.replace(/^(已更新|待确认)/,'已撤销');
      if (turn.state === 'rejected') return line.replace(/^待确认/,'已拒绝');
      return line;
    });
    details.set(turn.runId, {events:steps, builderChanges});
    const start = turn.records?.find(record => record?.step === 'accepted')?.at;
    const end = turn.records?.find(record => record?.step === 'validated')?.at;
    const startedAt = isBuilderTimestamp(start) ? start : undefined;
    const endedAt = isBuilderTimestamp(end) ? end : undefined;
    return assertLocatedRun({
      sessionId, agentId: builderAgentId, id:turn.runId, traceId:turn.traceId ?? undefined,
      input:turn.input, result:{text:turn.reply}, status:'succeeded', errorCode:null, safeMessage:null,
      startedAt, endedAt, createdAt:startedAt ?? '', lastSequence:steps.at(-1)?.seq ?? '', applicationVersionId:'',
      capture:{input:'captured', attempt:'not_captured', startedAt:startedAt ? 'captured' : 'not_captured',
        endedAt:endedAt ? 'captured' : 'not_captured'},
    }, locator);
  });
  return {runs, details};
}

export function builderRound(session: BuilderDebug, locator: DebugLocator): DebugData {
  const matches = locator.traceId || locator.runId || locator.attemptId
    ? session.runs.filter(run => (!locator.traceId || run.traceId === locator.traceId) &&
        (!locator.runId || run.id === locator.runId) && !locator.attemptId)
    : session.runs.slice(-1);
  if (matches.length !== 1) throw new Error('无法定位创建会话中的对应轮次');
  const run = assertLocatedRun(matches[0], locator);
  return {run, sessionRuns:session.runs, ...session.details.get(run.id)!, evidence:null, issues:[]};
}
