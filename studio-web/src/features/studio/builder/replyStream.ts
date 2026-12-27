import type { Session } from './session';
import type { BuilderAgentStep as AgentStep } from '@agent-studio/contracts/skill-workspace';
import {
  agentStepReader, builderEvents, deliveryUnknown, isBuilderTimestamp, readAgentStep, sameAgentStep,
} from '@/shared/api/builderEvents';

export type { AgentStep };
export { deliveryUnknown, isAgentStep } from '@/shared/api/builderEvents';

const recordSteps = ['accepted','runtime','submitted','model','reply','sandbox_closed','session_retained','validated'] as const;
export type ControlRecord = {
  step: typeof recordSteps[number]; at: string;
  environment?: 'sandbox' | 'execution'; runner?: 'harness';
};
export type BuilderRecord = ControlRecord | AgentStep;

const draftFields = ['name','systemPrompt','execution','runtime','deploymentId','a2uiEnabled',
  'a2uiCardIds','skillVersionIds','mcpConnectionIds','knowledgeBindings'] as const;
export type DraftProgress = {
  step: 'draft'; at: string; field: typeof draftFields[number]; members?: number;
};

function readDraftProgress(record: DraftProgress, seen: Set<string>, last?: DraftProgress) {
  const {at, field, members} = record;
  // Date.parse rolls impossible days and 24:00 into the next day. Compare through seconds, preserving nanos.
  if (!isBuilderTimestamp(at) || new Date(at).toISOString().slice(0,19) !== at.slice(0,19) ||
      !draftFields.includes(field) ||
      Object.keys(record).some(k => !['step','at','field','members'].includes(k))) return deliveryUnknown();
  if (members !== undefined) {
    if (field !== 'execution' || (seen.has(field) && last?.field !== field) ||
        members !== (last?.members ?? 0) + 1 || members > 15) return deliveryUnknown();
  } else if (seen.has(field)) return deliveryUnknown();
  seen.add(field);
  return record;
}

function executing(records: ControlRecord[]) {
  const last = records.at(-1)?.step;
  return last === 'submitted' || last === 'model';
}

function readRecord(record: ControlRecord, previous: ControlRecord[]): ControlRecord {
  const step = recordSteps.indexOf(record?.step);
  const last = previous.at(-1)?.step;
  if (step < 0 || (last && step <= recordSteps.indexOf(last)) || !isBuilderTimestamp(record.at))
    return deliveryUnknown();
  const next: ControlRecord = {step:record.step, at:record.at};
  if (record.step === 'runtime' || record.environment !== undefined || record.runner !== undefined) {
    if (record.step !== 'runtime' || (record.environment !== 'sandbox' && record.environment !== 'execution') || record.runner !== 'harness')
      return deliveryUnknown();
    next.environment = record.environment;
    next.runner = 'harness';
  }
  if (record.step === 'submitted' && last !== 'runtime') return deliveryUnknown();
  if ((record.step === 'model' || record.step === 'reply') && !executing(previous)) return deliveryUnknown();
  if ((record.step === 'sandbox_closed' || record.step === 'session_retained') && last !== 'reply') return deliveryUnknown();
  if (record.step === 'validated' && last !== 'sandbox_closed' && last !== 'session_retained') return deliveryUnknown();
  return next;
}

// Replayed requests can return just the terminal frame. Only this turn's receipt can prove
// isolation and session disposition, independent of the workspace policy or any earlier turn.
export function checkedReceipt(session: Session, progress: ControlRecord[] = [], observed: AgentStep[] = []) {
  if (!session?.draft || !Array.isArray(session.turns)) return deliveryUnknown();
  const turn = session.turns.at(-1);
  const records: ControlRecord[] = [];
  if (turn?.agentSteps !== undefined) {
    if (!Array.isArray(turn.agentSteps)) return deliveryUnknown();
    turn.agentSteps.forEach((step, i, all) => readAgentStep(step, all[i - 1]));
  }
  // A terminal-only replay is valid. A live stream cannot retract or rewrite an observed step.
  const confirmed = turn?.agentSteps ?? [];
  if (observed.length > confirmed.length || observed.some((step, i) => !sameAgentStep(step, confirmed[i])))
    return deliveryUnknown();
  if (!Array.isArray(turn?.records)) return deliveryUnknown();
  for (const record of turn.records) records.push(readRecord(record, records));
  const evidence = records.find(r => r.step === 'runtime')?.environment;
  const reported = progress.find(r => r.step === 'runtime')?.environment;
  const disposition = progress.find(r => r.step === 'sandbox_closed' || r.step === 'session_retained');
  if (disposition && disposition.step !== records.at(-2)?.step) return deliveryUnknown();
  if (!evidence || turn.environment !== evidence || (reported && evidence !== reported) || turn.runner !== 'harness' ||
      !records.some(r => r.step === 'submitted') || records.at(-1)?.step !== 'validated') return deliveryUnknown();
  turn.records = records;
  return session;
}

// Read only complete SSE events. An interrupted response never authorizes a second POST.
export async function readBuilderReply(response: Response, key: string, onText: (text: string) => void,
  onRecord: (record: BuilderRecord) => void, onDraft?: (progress: DraftProgress) => void): Promise<Session> {
  const fields = new Set<string>();
  let draft: DraftProgress | undefined;
  let reply = '';
  const progress: ControlRecord[] = [];
  const observed: AgentStep[] = [];
  const nextStep = agentStepReader();
  for await (const event of builderEvents(response)) {
    if (event.type === 'done' && event.session?.lastRequestKey === key)
      return checkedReceipt(event.session, progress, observed);
    if (event.type === 'progress') {
      if (event.record?.step === 'draft') {
        if (!executing(progress) || !reply.trim()) return deliveryUnknown();
        draft = readDraftProgress(event.record, fields, draft);
        onDraft?.(draft);
        continue;
      }
      if (event.record?.step === 'agent') {
        if (!executing(progress)) return deliveryUnknown();
        const step = nextStep(event.record);
        if (step) {
          observed.push(step);
          onRecord(step);
        }
        continue;
      }
      const nextRecord = readRecord(event.record, progress);
      progress.push(nextRecord);
      onRecord(nextRecord);
      continue;
    }
    if (draft || event.type !== 'delta' || typeof event.text !== 'string' || !executing(progress))
      return deliveryUnknown();
    reply += event.text;
    if (reply.length > 4000) return deliveryUnknown();
    onText(reply);
  }
  return deliveryUnknown();
}
