import { ApiError } from '@/shared/api/client';
import type { Session } from './session';

const recordSteps = ['accepted','catalog','runtime','submitted','model','reply','sandbox_closed','validated'] as const;
export type BuilderRecord = {
  step: typeof recordSteps[number]; at: string;
  environment?: 'sandbox' | 'execution'; runner?: 'harness';
  models?: number; skills?: number; mcp?: number; memory?: number;
};

function unknown(): never {
  throw new ApiError('BUILDER_DELIVERY_RESULT_UNKNOWN', 409);
}

function readRecord(record: BuilderRecord, previous: BuilderRecord[]): BuilderRecord {
  const step = recordSteps.indexOf(record?.step);
  const last = previous.at(-1)?.step;
  if (step < 0 || (last && step <= recordSteps.indexOf(last)) ||
      typeof record.at !== 'string' || !Number.isFinite(Date.parse(record.at))) return unknown();
  const next: BuilderRecord = {step:record.step, at:record.at};
  if (record.environment !== undefined || record.runner !== undefined) {
    if (record.step !== 'runtime' || (record.environment !== 'sandbox' && record.environment !== 'execution') || record.runner !== 'harness')
      return unknown();
    next.environment = record.environment;
    next.runner = 'harness';
  }
  if (record.step === 'sandbox_closed' && (last !== 'reply' || !previous.some(r => r.runner === 'harness')))
    return unknown();
  if (record.step === 'validated' && previous.some(r => r.runner === 'harness') && last !== 'sandbox_closed')
    return unknown();
  if (record.step === 'catalog') {
    for (const field of ['models','skills','mcp','memory'] as const) {
      const count = record[field];
      if (count === undefined) continue;
      if (!Number.isSafeInteger(count) || count < 0) return unknown();
      next[field] = count;
    }
  }
  return next;
}

// Replayed requests can return just the terminal frame. Only this turn's receipt can prove
// isolation and cleanup, independent of the workspace policy or any earlier turn.
export function checkedReceipt(session: Session, progress: BuilderRecord[] = []) {
  if (!session?.draft || !Array.isArray(session.turns)) return unknown();
  const turn = session.turns.at(-1);
  const records: BuilderRecord[] = [];
  if (turn?.records !== undefined) {
    if (!Array.isArray(turn.records)) return unknown();
    for (const record of turn.records) records.push(readRecord(record, records));
    turn.records = records;
  }
  const evidence = records.find(r => r.step === 'runtime')?.environment;
  const reported = progress.find(r => r.step === 'runtime')?.environment;
  if (turn?.runner !== undefined || turn?.environment === 'execution' || turn?.environment === 'sandbox' || reported || evidence) {
    if (!evidence || turn?.environment !== evidence || (reported && evidence !== reported) || turn.runner !== 'harness' ||
        records.at(-2)?.step !== 'sandbox_closed' || records.at(-1)?.step !== 'validated') return unknown();
  }
  return session;
}

// Read only complete SSE events. An interrupted response never authorizes a second POST.
export async function readBuilderReply(response: Response, key: string, onText: (text: string) => void,
  onRecord: (record: BuilderRecord) => void): Promise<Session> {
  let reply = '';
  const progress: BuilderRecord[] = [];
  for await (const event of builderEvents(response)) {
    if (event.type === 'done' && event.session?.lastRequestKey === key)
      return checkedReceipt(event.session, progress);
    if (event.type === 'progress') {
      const nextRecord = readRecord(event.record, progress);
      progress.push(nextRecord);
      onRecord(nextRecord);
      continue;
    }
    if (event.type !== 'delta' || typeof event.text !== 'string') return unknown();
    reply += event.text;
    if (reply.length > 4000) return unknown();
    onText(reply);
  }
  return unknown();
}

// Both builders share the same transport, but verify their own final receipt.
export async function* builderEvents(response: Response) {
  const reader = response.body?.getReader();
  if (!reader) return unknown();
  const decode = new TextDecoder('utf-8', {fatal:true});
  let buffer = '';
  try {
    while (true) {
      const {value, done} = await reader.read();
      if (done) return unknown();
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
      if (buffer.length > 8 * 1024 * 1024) return unknown();
    }
  } catch (error) {
    if (error instanceof ApiError) throw error;
    return unknown();
  } finally {
    void reader.cancel().catch(() => {});
  }
}
