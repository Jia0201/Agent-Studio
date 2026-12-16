import type {SkillBuilderEvent, SkillBuilderRecord, SkillBuilderReply, SkillDocument, SkillPreviewPatch} from '@agent-studio/contracts/skill-workspace';
import {sessionFiles} from '@agent-studio/contracts/legacy/agent/sandbox';
import {ApiError} from '@/shared/api/client';
import {builderEvents} from '@/features/studio/builder/replyStream';

import {validFilePath} from '../lib/skillFiles';

export type LivePreview = Partial<Pick<SkillDocument,'name'|'description'|'skillType'|'entrypoint'>> & {
  files: {path:string; content:string; complete:boolean}[];
};
export type LiveUpdate = {reply: string; records: SkillBuilderRecord[]; preview?: LivePreview};
const order = {accepted:0, context:1, runtime:2, submitted:3, model:4, read_text:4, write_text:4,
  reply:5, sandbox_closed:6, exported:7, validated:8} as const;
function unknown(): never {
  throw new ApiError('BUILDER_DELIVERY_RESULT_UNKNOWN', 409);
}

function append(records: SkillBuilderRecord[], record: SkillBuilderRecord) {
  if (!record || typeof record.step !== 'string' || !Object.hasOwn(order, record.step) || typeof record.at !== 'string' ||
      !Number.isFinite(Date.parse(record.at))) return unknown();
  const {step, at, environment, runner} = record;
  const previous = records.at(-1);
  const scoped = records.some(r => r.runner === 'harness');
  const canValidate = scoped ? previous?.step === 'sandbox_closed' || previous?.step === 'exported'
    : previous?.step === 'reply';
  const rank = order[step];
  if (records.some(r => r.step === step) || (previous && order[previous.step] > rank) ||
      (!previous && step !== 'accepted') ||
      (step === 'context' && previous?.step !== 'accepted') ||
      (step === 'runtime' && previous?.step !== 'accepted' && previous?.step !== 'context') ||
      (step === 'submitted' && previous?.step !== 'runtime') ||
      (rank > order.submitted && !records.some(r => r.step === 'submitted')) ||
      ((step === 'read_text' || step === 'write_text') && !scoped) ||
      (step === 'sandbox_closed' && (!scoped || previous?.step !== 'reply')) ||
      (step === 'exported' && (previous?.step !== 'sandbox_closed' ||
        records.some(r => r.step === 'read_text' || r.step === 'write_text'))) ||
      (step === 'validated' && !canValidate)) return unknown();
  if (environment !== undefined || runner !== undefined) {
    if (step !== 'runtime' || !['sandbox','execution'].includes(environment ?? '') || runner !== 'harness') return unknown();
    return [...records, {step, at, environment, runner}];
  }
  if (step === 'context') {
    const {materials, files} = record;
    if (!Number.isSafeInteger(materials) || materials! < 0 || materials! > 6 ||
        !Number.isSafeInteger(files) || files! < 0 || files! > 128) return unknown();
    return [...records, {step, at, materials, files}];
  }
  return [...records, {step, at}];
}

export function verifiedReply(reply: SkillBuilderReply, key: string, live: SkillBuilderRecord[] = []) {
  if (reply?.requestKey !== key || typeof reply.reply !== 'string' || !reply.reply.trim() ||
      Array.from(reply.reply).length > 4000) return unknown();
  // Old JSON receipts do not carry a trace. Never infer successful tool use from assistant prose.
  if (reply.records === undefined && !live.length && !reply.environment && !reply.runner && !reply.generatedFiles) return reply;
  if (!Array.isArray(reply.records)) return unknown();
  const records = reply.records.reduce<SkillBuilderRecord[]>(append, []);
  const runtime = records.find(r => r.step === 'runtime');
  if (records.at(-1)?.step !== 'validated' || reply.environment !== (runtime?.environment ?? 'agentscope') ||
      reply.runner !== runtime?.runner || (live.length && JSON.stringify(records) !== JSON.stringify(live)) ||
      (records.some(r=>r.step==='exported') && !sessionFiles(reply.generatedFiles).length) ||
      (reply.generatedFiles && (!reply.runId || !runtime?.runner))) return unknown();
  return {...reply, records};
}

function applyPatch(current: LivePreview = {files:[]}, patch: SkillPreviewPatch): LivePreview {
  if (!patch || typeof patch !== 'object') return unknown();
  if ('field' in patch) {
    const {field,value} = patch;
    if (typeof value !== 'string' || !value.trim() || value.length > 500 || typeof field !== 'string' ||
        (field === 'name' && Array.from(value).length > 120) ||
        !['name','description','skillType','entrypoint'].includes(field) || Object.hasOwn(current,field) ||
        (field === 'skillType' && !['instruction','script'].includes(value))) return unknown();
    return {...current,[field]:value};
  }
  const {path,text,complete} = patch;
  if (typeof path !== 'string' || !validFilePath(path) || typeof text !== 'string' || typeof complete !== 'boolean')
    return unknown();
  const files = current.files.slice();
  const last = files.at(-1);
  if (last?.path === path) {
    if (last.complete || last.content.length + text.length > 50000) return unknown();
    files[files.length - 1] = {path,content:last.content+text,complete};
  } else {
    if ((last && !last.complete) || files.some(f=>f.path===path) || files.length >= 128 || text.length > 50000)
      return unknown();
    files.push({path,content:text,complete});
  }
  return {...current,files};
}

export async function skillReplyStream(response: Response, key: string, update: (value: LiveUpdate) => void) {
  let reply = '';
  let preview: LivePreview | undefined;
  let size = 0;
  let records: SkillBuilderRecord[] = [];
  for await (const event of builderEvents(response) as AsyncIterable<SkillBuilderEvent>) {
    if (event.type === 'done') return verifiedReply(event.result, key, records);
    if (event.type === 'progress') records = append(records, event.record);
    else if (event.type === 'preview') {
      if (!records.some(r=>r.step==='submitted') || records.some(r=>r.step==='reply')) return unknown();
      preview = applyPatch(preview,event.patch);
      size += 'field' in event.patch ? event.patch.value.length : event.patch.text.length;
      if (size > 65536) return unknown();
    }
    else if (event.type === 'delta' && typeof event.text === 'string' &&
        records.some(r => r.step === 'submitted') && !records.some(r => r.step === 'reply')) {
      reply += event.text;
      if (reply.length > 8000) return unknown();
    } else return unknown();
    update({reply, records, preview});
  }
  return unknown();
}
