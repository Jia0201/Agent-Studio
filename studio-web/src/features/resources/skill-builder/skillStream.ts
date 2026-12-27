import type {BuilderAgentStep, SkillBuilderEvent, SkillBuilderRecord, SkillBuilderReply, SkillDocument, SkillPreviewPatch} from '@agent-studio/contracts/skill-workspace';
import {sessionFiles} from '@agent-studio/contracts/legacy/agent/sandbox';
import {agentStepReader, builderEvents, deliveryUnknown, isBuilderTimestamp, readAgentStep, sameAgentStep} from '@/shared/api/builderEvents';

import {validFilePath} from '../lib/skillFiles';

export type LivePreview = Partial<Pick<SkillDocument,'name'|'description'>> & {
  files: {path:string; content:string; complete:boolean}[];
};
export type LiveUpdate = {reply: string; records: SkillBuilderRecord[]; agentSteps?: BuilderAgentStep[]; preview?: LivePreview};
const order = {accepted:0, context:1, runtime:2, submitted:3, model:4, load_skill:4, read_text:4, write_text:4,
  reply:5, sandbox_closed:6, session_retained:6, exported:7, validated:8} as const;

function append(records: SkillBuilderRecord[], record: SkillBuilderRecord) {
  if (!record || typeof record.step !== 'string' || !Object.hasOwn(order, record.step) ||
      !isBuilderTimestamp(record.at)) return deliveryUnknown();
  const {step, at, environment, runner} = record;
  // Only the runtime and context summaries may carry fields beyond the step and timestamp.
  const fields = step === 'runtime' ? ['environment','runner'] : step === 'context' ? ['materials','files'] : [];
  if (Object.keys(record).some(field => field !== 'step' && field !== 'at' && !fields.includes(field))) return deliveryUnknown();
  const previous = records.at(-1);
  const scoped = records.some(r => r.runner === 'harness');
  const sessionSettled = previous?.step === 'sandbox_closed' || previous?.step === 'session_retained';
  const rank = order[step];
  if (records.some(r => r.step === step) || (previous && order[previous.step] > rank) ||
      (!previous && step !== 'accepted') ||
      (step === 'context' && previous?.step !== 'accepted') ||
      (step === 'runtime' && previous?.step !== 'accepted' && previous?.step !== 'context') ||
      (step === 'submitted' && previous?.step !== 'runtime') ||
      (rank > order.submitted && !records.some(r => r.step === 'submitted')) ||
      ((step === 'read_text' || step === 'write_text') && !scoped) ||
      ((step === 'sandbox_closed' || step === 'session_retained') && (!scoped || previous?.step !== 'reply')) ||
      (step === 'exported' && (!sessionSettled ||
        records.some(r => r.step === 'read_text' || r.step === 'write_text'))) ||
      (step === 'validated' && !sessionSettled && previous?.step !== 'exported')) return deliveryUnknown();
  if (step === 'runtime' || environment !== undefined || runner !== undefined) {
    if (step !== 'runtime' || !['sandbox','execution'].includes(environment ?? '') || runner !== 'harness') return deliveryUnknown();
    return [...records, {step, at, environment, runner}];
  }
  if (step === 'context') {
    const {materials, files} = record;
    if (!Number.isSafeInteger(materials) || materials! < 0 || materials! > 6 ||
        !Number.isSafeInteger(files) || files! < 0 || files! > 128) return deliveryUnknown();
    return [...records, {step, at, materials, files}];
  }
  return [...records, {step, at}];
}

const toolSteps = new Map<string, SkillBuilderRecord['step']>([
  ['load_skill_through_path', 'load_skill'], ['studio_read_text', 'read_text'], ['studio_write_text', 'write_text'],
]);

function verifyEvidence({tools, scripts}: SkillBuilderReply, records: SkillBuilderRecord[]) {
  // A script run has its own sandbox receipt. The creation turn can only read Skills or access text.
  if (!Array.isArray(scripts) || scripts.length) return deliveryUnknown();
  const observed = new Set(records.map(record => record.step));
  if (!Array.isArray(tools) || tools.length > toolSteps.size || new Set(tools).size !== tools.length ||
      tools.some(name => !toolSteps.has(name))) return deliveryUnknown();
  for (const [name, step] of toolSteps) {
    if (observed.has(step) !== tools.includes(name)) return deliveryUnknown();
  }
}

function validReview({mode, state, document, pendingDocument}: SkillBuilderReply) {
  // Legacy receipts carry no review data. New requests separately require their exact mode.
  if (mode === undefined) return state === undefined && pendingDocument === undefined;
  if (mode !== 'auto' && mode !== 'smart' && mode !== 'step') return false;
  if (state === 'pending') return mode !== 'auto' && !!pendingDocument && (mode !== 'step' || !document);
  if (pendingDocument) return false;
  switch (state) {
    case 'answered': return !document;
    case 'applied': return mode !== 'step' && !!document;
    case 'approved': return mode !== 'auto' && !!document;
    case 'rejected': return mode !== 'auto' && (mode !== 'step' || !document);
    default: return false;
  }
}

function verifySteps(steps: BuilderAgentStep[] | undefined, records: SkillBuilderRecord[], live?: BuilderAgentStep[]) {
  if (!Array.isArray(steps) || (live && steps.length !== live.length)) return deliveryUnknown();
  const observed = new Set(records.map(record => record.step));
  steps.forEach((step, i) => {
    readAgentStep(step, steps[i - 1]);
    const summary = step.tool ? toolSteps.get(step.tool) : 'model';
    if (!summary || !observed.has(summary) || (live && !sameAgentStep(step, live[i]))) return deliveryUnknown();
  });
}

export function verifiedReply(reply: SkillBuilderReply, key: string, live: SkillBuilderRecord[] = [], liveSteps?: BuilderAgentStep[]) {
  if (reply?.requestKey !== key || typeof reply.reply !== 'string' || !reply.reply.trim() ||
      Array.from(reply.reply).length > 4000 || !validReview(reply)) return deliveryUnknown();
  if (!Array.isArray(reply.records)) return deliveryUnknown();
  const records = reply.records.reduce<SkillBuilderRecord[]>(append, []);
  verifySteps(reply.agentSteps, records, liveSteps);
  verifyEvidence(reply, records);
  const runtime = records.find(r => r.step === 'runtime');
  if (records.at(-1)?.step !== 'validated' || !runtime || reply.environment !== runtime.environment ||
      reply.runner !== runtime?.runner || (live.length && JSON.stringify(records) !== JSON.stringify(live)) ||
      (records.some(r=>r.step==='exported') && !sessionFiles(reply.generatedFiles).length) ||
      (reply.generatedFiles && (!reply.runId || !runtime?.runner))) return deliveryUnknown();
  return {...reply, records};
}

function applyPatch(current: LivePreview = {files:[]}, patch: SkillPreviewPatch): LivePreview {
  if (!patch || typeof patch !== 'object') return deliveryUnknown();
  if ('field' in patch) {
    const {field,value} = patch;
    if (typeof value !== 'string' || !value.trim() || value.length > 500 || typeof field !== 'string' ||
        (field === 'name' && Array.from(value).length > 120) ||
        !['name','description'].includes(field) || Object.hasOwn(current,field)) return deliveryUnknown();
    return {...current,[field]:value};
  }
  const {path,text,complete} = patch;
  if (typeof path !== 'string' || !validFilePath(path) || typeof text !== 'string' || typeof complete !== 'boolean')
    return deliveryUnknown();
  const files = current.files.slice();
  const last = files.at(-1);
  if (last?.path === path) {
    if (last.complete || last.content.length + text.length > 50000) return deliveryUnknown();
    files[files.length - 1] = {path,content:last.content+text,complete};
  } else {
    if ((last && !last.complete) || files.some(f=>f.path===path) || files.length >= 128 || text.length > 50000)
      return deliveryUnknown();
    files.push({path,content:text,complete});
  }
  return {...current,files};
}

export async function skillReplyStream(response: Response, key: string, update: (value: LiveUpdate) => void) {
  let reply = '';
  let preview: LivePreview | undefined;
  let size = 0;
  let records: SkillBuilderRecord[] = [];
  let agentSteps: BuilderAgentStep[] = [];
  const nextStep = agentStepReader();
  for await (const event of builderEvents(response) as AsyncIterable<SkillBuilderEvent>) {
    if (event.type === 'done') return verifiedReply(event.result, key, records, records.length ? agentSteps : undefined);
    if (event.type === 'progress') {
      if (event.record?.step === 'agent') {
        if (!records.some(r => r.step === 'submitted') || records.some(r => r.step === 'reply')) return deliveryUnknown();
        const step = nextStep(event.record);
        if (!step) continue;
        // Shared event syntax covers other assistants too. Apply this builder's
        // narrower tool set before the first live frame reaches the conversation.
        if (step.tool && !toolSteps.has(step.tool)) return deliveryUnknown();
        agentSteps = [...agentSteps, step];
      } else records = append(records, event.record);
    }
    else if (event.type === 'preview') {
      if (!records.some(r=>r.step==='submitted') || records.some(r=>r.step==='reply')) return deliveryUnknown();
      preview = applyPatch(preview,event.patch);
      size += 'field' in event.patch ? event.patch.value.length : event.patch.text.length;
      if (size > 65536) return deliveryUnknown();
    }
    else if (event.type === 'delta' && typeof event.text === 'string' &&
        records.some(r => r.step === 'submitted') && !records.some(r => r.step === 'reply')) {
      reply += event.text;
      if (reply.length > 8000) return deliveryUnknown();
    } else return deliveryUnknown();
    update({reply, records, agentSteps, preview});
  }
  return deliveryUnknown();
}
