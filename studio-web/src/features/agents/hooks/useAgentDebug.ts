import { conversationStages, publicDelta, readPreview, type ReplyPreview } from '../lib/conversationStream';
import type { ScriptMode } from './useAgentPython';
import { useToolConfirmations } from './useToolConfirmations';
import { executionErrorText } from '@/features/agents/creation/executionErrors';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { agentEventSchema, type AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentCompileResult, AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import type { SessionFileInput } from '@agent-studio/contracts/legacy/agent/sandbox';
import { closeAgentSandboxSession, usesPlatformPollingEngine } from '@/shared/api/runtimeApi';
import { api, ApiError } from '@/shared/api/client';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { clientUuid } from '@/shared/lib/uuid';
import { agentHref, commitStudioLocation, currentPathname, currentSearchParams, readStudioLocation, subscribeLocationChange } from '@/router';
import type { AgentMessageView } from '@/features/agents/types';
import type {LocalSubmission} from '@/shared/ui/SubmissionFeedback';

export const isAgentRunActive=(status:AgentRunView['status'])=>!['succeeded','failed','cancelled','timed_out','unknown'].includes(status);
const sequenceReached=(cursor:string, target?:string)=>Boolean(target && /^\d+$/.test(cursor) &&
  /^\d+$/.test(target) && BigInt(cursor)>=BigInt(target));
const terminalKey=(run:AgentRunView)=>JSON.stringify([run.sessionId,run.id,run.lastSequence,run.status]);
export function latestRunView(current:AgentRunView | undefined,incoming:AgentRunView) {
  if (current && current.id===incoming.id && current.sessionId===incoming.sessionId &&
    ((!isAgentRunActive(current.status) && isAgentRunActive(incoming.status)) ||
      (current.lastSequence!==incoming.lastSequence && sequenceReached(current.lastSequence,incoming.lastSequence)))) return current;
  return incoming;
}
export function agentSessionContinuation(runs:AgentRunView[]) {
  return {busy:runs.some(run=>isAgentRunActive(run.status)),newSession:runs.some(run=>run.status==='unknown'||run.errorCode==='TOOL_RESULT_UNKNOWN')};
}
export function isAgentSubmissionUnknown(cause:unknown) {
  if(cause instanceof AdmissionRejected)return false;
  if(cause instanceof ApiError&&(cause.status===408||['DELIVERY_RESULT_UNKNOWN','SESSION_PROVISIONING_RESULT_UNKNOWN'].includes(cause.code??'')))return true;
  // These errors are raised before createRun/dispatch. A generic 5xx or lost
  // response can still follow a committed Run and must retain its idempotency key.
  return !(cause instanceof ApiError)||(cause.status>=500&&![
    'RUNTIME_LOAD_FAILED','CONFIGURATION_FILES_FAILED','AGENT_RUNTIME_UNAVAILABLE',
    'AGENTSCOPE_NATIVE_UNAVAILABLE','RUNTIME_LOAD_MISMATCH',
  ].includes(cause.code??''));
}
export function mergeAgentEvents(existing:AgentEvent[],incoming:AgentEvent[],runId:string):AgentEvent[] {
  const bySequence=new Map<string,AgentEvent>();
  for(const event of [...existing,...incoming])if(event.runId===runId&&event.eventSequence)bySequence.set(event.eventSequence,event);
  return [...bySequence.values()].sort((a,b)=>BigInt(a.eventSequence!)<BigInt(b.eventSequence!)?-1:1);
}
type LivePage = {after:string; snapshot:AgentRunView};
type EventPage = {
  items:AgentEvent[]; nextCursor:string|null; run?:AgentRunView; replyPreview?:unknown; replyAllowed?:boolean;
  unchanged?:boolean; deltaOnly?:boolean; sessionId?:string; runId?:string;
};
/** A history disclosure uses the same authorised, paginated read as the active conversation.
 * Only a verified live snapshot can opt into an unchanged first page. */
export async function readRunEvents(runId:string, sessionId:string, signal:AbortSignal, after='0', prior?:LivePage) {
  let cursor=after, snapshot:AgentRunView|undefined;
  let result:AgentEvent[]=[];
  for(let page=0;page<100;page++){
    const minimal=page===0 && /^[1-9]\d{0,17}$/.test(cursor) && prior?.after===cursor
      && prior.snapshot.id===runId && prior.snapshot.sessionId===sessionId && prior.snapshot.status==='running'
      && sequenceReached(cursor,prior.snapshot.lastSequence);
    const response=await api<EventPage>(
      `/agent-runs/${encodeURIComponent(runId)}/events?after=${cursor}&sessionId=${encodeURIComponent(sessionId)}`,
      minimal ? {signal,headers:{Prefer:'return=minimal','X-Studio-Delta-Page':'1'}} : {signal},
    );
    signal.throwIfAborted();
    const replyAllowed=response.replyAllowed!==false;
    if(response.deltaOnly===true){
      if(!minimal || !replyAllowed || response.unchanged || response.run!==undefined || response.replyPreview!==undefined
        || response.runId!==runId || response.sessionId!==sessionId || !Array.isArray(response.items) || !response.items.length)
        throw new Error('增量正文与当前会话不匹配，请重新读取。');
      let seq=BigInt(cursor);
      for(const item of response.items){
        if(item.runId!==runId || item.eventType!=='agent.output.delta' || item.eventSequence!==String(++seq)
          || typeof item.payload?.delta!=='string') throw new Error('增量正文不连续，请重新读取。');
      }
      const nextCursor=String(seq);
      if(response.nextCursor!==nextCursor || nextCursor.length>18) throw new Error('增量正文游标无效，请重新读取。');
      return {events:response.items,snapshot:{...prior.snapshot,lastSequence:nextCursor},nextCursor,
        replyAllowed,unchanged:false,replyPreview:undefined};
    }
    if(response.unchanged===true){
      if(!minimal || response.runId!==runId || response.sessionId!==sessionId || response.nextCursor!==cursor
        || response.run!==undefined || !Array.isArray(response.items) || response.items.length)
        throw new Error('增量事件与上次运行不匹配，请重新读取。');
      const replyPreview=replyAllowed ? readPreview(response.replyPreview,runId) : undefined;
      if(replyAllowed && response.replyPreview!==undefined && !replyPreview)
        throw new Error('增量回复与当前运行不匹配，请重新读取。');
      return {events:result, snapshot:prior.snapshot, nextCursor:cursor, replyPreview, replyAllowed, unchanged:true};
    }
    if (response.run) {
      if (response.run.id !== runId || response.run.sessionId !== sessionId) throw new Error('事件与当前运行不匹配，请重新读取。');
      snapshot=latestRunView(snapshot,response.run);
    }
    result=mergeAgentEvents(result,response.items,runId);
    // The Java event cursor is the scanned sequence, including events hidden by projection.
    const next=response.nextCursor;
    if(next && !/^\d{1,18}$/.test(next)) throw new Error('事件游标无效，请重新读取。');
    if(next && BigInt(next)>BigInt(cursor) && !sequenceReached(next,snapshot?.lastSequence) && response.items.length){
      cursor=next;
      continue;
    }
    const replyPreview = replyAllowed && response.run?.status==='running' ? readPreview(response.replyPreview,runId) : undefined;
    return {events:result, snapshot, nextCursor:next, replyPreview, replyAllowed, unchanged:false};
  }
  throw new Error('运行事件超过本次读取上限，请分段查看服务端运行记录。');
}

export type PlanProgress = {revision:number; completed:number; total:number};

export function latestPlanProgress(run: AgentRunView | undefined, sessionId: string | undefined, events: AgentEvent[]): PlanProgress | undefined {
  if (!run || !sessionId || run.sessionId !== sessionId) return;
  // Only backend-confirmed root tool results may expose progress. No inference from prompts or model text.
  const progress = mergeAgentEvents([], events, run.id).findLast(event =>
    event.eventType === 'tool.operation.succeeded' && event.payload.studioProgress !== undefined,
  )?.payload.studioProgress;
  if (!progress || typeof progress !== 'object') return;
  const {kind, visible, revision, completed, total} = progress as Record<string, unknown>;
  if (kind !== 'studio_plan' || visible !== true
    || typeof revision !== 'number' || !Number.isSafeInteger(revision) || revision < 1
    || typeof total !== 'number' || !Number.isInteger(total) || total < 1 || total > 100
    || typeof completed !== 'number' || !Number.isInteger(completed) || completed < 0 || completed > total) return;
  return {revision, completed, total};
}

export function agentRunMessages(runs:(AgentRunView & Pick<AgentMessageView, 'citations'>)[],selectedRunId:string|undefined,events:AgentEvent[], debug?:{preview?:ReplyPreview}):AgentMessageView[] {
  return [...runs].sort((a,b)=>a.createdAt.localeCompare(b.createdAt)).flatMap(run=>{
    const messages:AgentMessageView[]=[{id:`${run.id}:input`,sequence:'0',role:'user',content:run.input,runId:run.id,createdAt:run.createdAt,files:run.attachments}];
    const current=run.id===selectedRunId?mergeAgentEvents([],events,run.id):[];
    const text=run.result?.text;
    if(text!==undefined)messages.push({id:`${run.id}:output`,sequence:run.lastSequence,role:'assistant',content:text,citations:run.citations,memberLabel:run.presentation?.name,icon:run.presentation?.icon,runId:run.id,createdAt:run.createdAt});
    else {
      // 增量仅来自已持久化的真实流式事件，按成员分开；中断后仍展示已经生成的内容。
      const partials=new Map<string,{text:string;sequence:string;member:string}>();
      const consumed = debug ? conversationStages(current).consumed : undefined;
      for(const event of current){
        if(consumed?.has(event.eventSequence!))continue;
        const framework=event.payload.frameworkEvent as Record<string,unknown>|undefined;
        const delta=publicDelta(event);
        if(debug && (event.payload.memberInstanceId || framework?.member_instance_id || framework?.source || event.payload.source))continue;
        if(event.eventType==='agent.instance.completed'&&typeof event.payload.output==='string'){
          const member=typeof event.payload.memberKey==='string'?event.payload.memberKey:'agent';
          const key=`${event.instanceId??member}:${String(framework?.reply_id??'reply')}:${event.spanId??'uncollected'}`;
          partials.set(key,{text:event.payload.output,sequence:event.eventSequence??'0',member});continue;
        }
        if(event.eventType!=='agent.output.delta'||typeof delta!=='string')continue;
        const member=typeof event.payload.memberKey==='string'?event.payload.memberKey:'agent';
        const key=typeof event.payload.outputGroup==='string'?event.payload.outputGroup:`${event.instanceId??member}:${String(framework?.reply_id??'reply')}:${event.spanId??'uncollected'}`;
        const previous=partials.get(key);
        partials.set(key,{text:(previous?.text??'')+delta,sequence:event.eventSequence??'0',member});
      }
      const preview=debug?.preview;
      if(!partials.size && preview && run.status==='running' && preview.runId===run.id && run.id===selectedRunId) {
        messages.push({id:run.id+':preview:'+preview.eventId,sequence:run.lastSequence,role:'assistant',
          content:preview.text,memberLabel:run.presentation?.name,icon:run.presentation?.icon,runId:run.id,createdAt:run.createdAt});
      }
      for(const [key,partial]of partials){const member=run.members?.find(m=>m.key===partial.member);messages.push({id:`${run.id}:partial:${key}`,sequence:partial.sequence,role:'assistant',content:partial.text,memberLabel:member?.name??partial.member,icon:member?.icon,runId:run.id,createdAt:run.createdAt});}
    }
    if (run.generatedFiles?.length) {
      const last = messages.at(-1);
      if (last?.role === 'assistant') last.files = run.generatedFiles;
      else messages.push({id:run.id + ':files',sequence:run.lastSequence,role:'assistant',content:'',
        runId:run.id,createdAt:run.createdAt,files:run.generatedFiles});
    }
    return messages;
  });
}

type InputReceipt={runId?:string;inputEventSeq:string;inputEventId?:string;sessionId:string;applicationVersionId:string};
type PendingSubmission={
  applicationId:string;deploymentId?:string|null;key:string;url?:string;body:{applicationVersionId?:string;sessionId?:string;input:string;scriptMode?:ScriptMode};
  receipt?:InputReceipt;
  ticket?:RunSubmission;
  onConfirmed?:(id:string)=>void;
};
// The revision chooses this run's configuration. Only an unknown prior result forces a fresh conversation.
export function nextAgentSubmission({applicationId,key,input,sessionId,newSession,deploymentId,applicationVersionId,scriptMode}: {
  applicationId:string; key:string; input:string; sessionId?:string; newSession:boolean;
  deploymentId?:string|null; applicationVersionId?:string; scriptMode?:ScriptMode;
}): PendingSubmission {
  if (!deploymentId && !applicationVersionId) throw new Error('请先保存并编译当前配置。');
  return {
    applicationId,deploymentId,key,
    url:deploymentId ? `/agent-deployments/${deploymentId}/runs` : undefined,
    body:{
      ...(!deploymentId ? {applicationVersionId} : {}),
      ...(!deploymentId && scriptMode ? {scriptMode} : {}),
      ...(sessionId && !newSession ? {sessionId} : {}),
      input,
    },
  };
}
type RunSubmission={
  state?:'submitting'|'rejected'|'failed_before_start';requestKey?:string;code?:string;
  run:AgentRunView|null;accepted?:boolean;sessionId?:string;applicationVersionId?:string;
  receipt?:{runId?:string;studio?:{requestKey?:string};inputEventSeq?:string;inputEventId?:string};
};

// Only an explicit "rejected" status proves that a ticket was not dispatched.
// An HTTP error while looking up the run (including 422) is not a rejection.
class AdmissionRejected extends ApiError {}

function submissionPath(request:PendingSubmission,sessionId:string,checkStart=false) {
  const query=new URLSearchParams({requestKey:request.key});
  if(request.deploymentId)query.set('deploymentId',request.deploymentId);
  if(checkStart)query.set('checkStart','true');
  return '/agent-sessions/'+encodeURIComponent(sessionId)+'/submission?'+query;
}

// The short POST acknowledges only a durable claim. A status read never submits input.
export async function awaitAdmission(request:PendingSubmission, ticket:RunSubmission, signal:AbortSignal) {
  const {sessionId,applicationVersionId}=ticket;
  if(!sessionId || typeof applicationVersionId!=='string' || !applicationVersionId.trim() || ticket.requestKey!==request.key ||
    (request.body.sessionId && request.body.sessionId!==sessionId))
    throw new Error('提交信息与当前会话不符，请核对历史会话。');
  const path=submissionPath(request,sessionId);
  const result=await api<RunSubmission>(path,{signal}).catch(()=>{
    throw new Error('暂时无法核对提交结果。请稍后查看历史会话。');
  });
  if(result.requestKey===request.key && result.sessionId===sessionId) {
    if(result.state==='rejected') throw new AdmissionRejected('消息未发送，请检查智能体配置后重试。',422,result.code);
    if(result.accepted===true && (result.applicationVersionId===undefined || result.applicationVersionId===applicationVersionId))
      return {...result,applicationVersionId};
  }
  throw new Error('提交结果尚未确认。请稍后核对历史会话。');
}

export function confirmedInput(request:PendingSubmission, response:RunSubmission):InputReceipt|undefined {
  const {sessionId,receipt}=response;
  // A stale tab may have submitted an older revision. Bind the input event to the actual
  // version accepted by the server. Legacy debug responses omitted this field.
  if (!request.body.applicationVersionId && !request.url?.startsWith('/agent-deployments/')) return;
  const applicationVersionId=response.applicationVersionId ?? request.body.applicationVersionId;
  if(response.accepted!==true || typeof applicationVersionId!=='string' || !applicationVersionId.trim()
    || (request.ticket && request.ticket.applicationVersionId!==applicationVersionId)
    || (response.requestKey!==undefined && response.requestKey!==request.key)
    || typeof sessionId!=='string' || !sessionId.trim()
    || (request.body.sessionId && request.body.sessionId!==sessionId) || receipt?.studio?.requestKey!==request.key
    || typeof receipt.inputEventSeq!=='string' || !/^[1-9]\d{0,18}$/.test(receipt.inputEventSeq)
    || (receipt.inputEventId!==undefined && (typeof receipt.inputEventId!=='string' || !receipt.inputEventId.trim()))) return;
  return {sessionId,applicationVersionId,inputEventSeq:receipt.inputEventSeq,inputEventId:receipt.inputEventId,
    ...(receipt.runId ? {runId:receipt.runId} : {})};
}

// A session may be shared by clients submitting identical input. Only the persisted
// input event inside the accepted version can establish ownership.
export function matchInputRun(receipt:InputReceipt,runs:AgentRunView[]) {
  const matches=runs.filter(item=>item.sessionId===receipt.sessionId &&
    item.applicationVersionId===receipt.applicationVersionId && item.inputEventSeq===receipt.inputEventSeq);
  if(matches.length===1 && matches[0].id && (!receipt.runId || matches[0].id===receipt.runId) && matches[0].inputEventId===receipt.inputEventId) return matches[0];
}

function sessionRunsPath(applicationId:string, sessionId:string, deploymentId?:string|null) {
  const params = new URLSearchParams({sessionId});
  if (deploymentId) params.set('deploymentId',deploymentId);
  return '/agent-applications/'+encodeURIComponent(applicationId)+'/runs?'+params;
}
const sessionRunsKey = (applicationId:string|null, sessionId:string, deploymentId?:string|null, releaseId?:string|null) =>
  ['agent-runs',applicationId,sessionId,deploymentId??null,releaseId??null];

async function readSessionRuns(applicationId:string,sessionId:string,deploymentId?:string|null,signal?:AbortSignal) {
  const {items}=await api<{items:AgentRunView[]}>(sessionRunsPath(applicationId,sessionId,deploymentId),{signal});
  if(items.some(item=>item.sessionId!==sessionId)) throw new Error('会话与运行记录不匹配，请重新选择。');
  return items;
}

async function readDebugRunLink(applicationId:string,runId:string,signal:AbortSignal) {
  const mismatch=new Error('运行与当前应用的调试会话不匹配，请重新选择。');
  if(!/^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(runId)) throw mismatch;
  // The locator is only a session hint. The scoped endpoint verifies application and debug origin.
  const {run}=await api<{run:AgentRunView}>('/agent-runs/'+runId,{signal,cache:'no-store'});
  if(run.id!==runId || !run.sessionId || (run.agentId!=null && run.agentId!==applicationId)) throw mismatch;
  signal.throwIfAborted();
  const items=await readSessionRuns(applicationId,run.sessionId,null,signal);
  const matches=items.filter(item=>item.id===runId);
  if(items.some(item=>item.agentId!=null && item.agentId!==applicationId) ||
     matches.length!==1 || matches[0].applicationVersionId!==run.applicationVersionId) throw mismatch;
  return items;
}

async function lookupInputRun(request:PendingSubmission,signal:AbortSignal,checkStart:boolean) {
  const receipt=request.receipt;
  if(!receipt)return;
  const items=await readSessionRuns(request.applicationId,receipt.sessionId,request.deploymentId,signal);
  signal.throwIfAborted();
  const next=matchInputRun(receipt,items);
  if(next) return {next,items};
  // Only check a missing start. Conflicting run evidence remains unresolved.
  if(!checkStart || !receipt.inputEventId || items.some(item=>
    item.inputEventSeq===receipt.inputEventSeq || item.inputEventId===receipt.inputEventId))return;
  const result=await api<RunSubmission>(submissionPath(request,receipt.sessionId,true),{signal,cache:'no-store'});
  signal.throwIfAborted();
  if(result.state==='failed_before_start' && result.run===null && result.requestKey===request.key &&
    result.sessionId===receipt.sessionId && result.applicationVersionId===receipt.applicationVersionId &&
    result.accepted===true && result.receipt?.studio?.requestKey===request.key &&
    result.receipt.inputEventSeq===receipt.inputEventSeq && result.receipt.inputEventId===receipt.inputEventId)
    return {failedBeforeStart:receipt};
}
type LocalAgentSubmission=Omit<LocalSubmission,'phase'>&{phase:LocalSubmission['phase']|'failed_before_start';scope:string;displaySessionId?:string;createdAt:string;knownRunIds:string[]};
const acceptedWithoutRun = '请求已接收，暂未查到对应的运行记录。';
type Selection={deploymentId?:string|null;applicationId:string|null;sessionId:string|null|undefined;runId:string|null};
export const selectedAgentSession=(params:URLSearchParams)=>params.get('session')==='new'?null:params.get('session')??undefined;
const selectionFromUrl=(applicationId:string|null):Selection=>{const params=currentSearchParams();return {applicationId,deploymentId:params.get('deployment'),sessionId:selectedAgentSession(params),runId:params.get('run')};};

export function useAgentDebug(applicationId:string|null,revision:number,deploymentId?:string|null,options:{draftVersionId?:string;enabled?:boolean; scopedSessions?:boolean;releaseId?:string|null;inspectEvents?:boolean}={}) {
  const client=useQueryClient(),observed=options.enabled!==false;
  // A deployment can point at a different release after publication or rollback.
  const scope=JSON.stringify([applicationId,deploymentId,options.releaseId]);
  const currentScope=useRef(scope);currentScope.current=scope;
  const isCurrent=()=>currentScope.current===scope;
  const [selection,setSelection]=useState<Selection>(()=>selectionFromUrl(applicationId));
  const selected=selection.applicationId===applicationId&&(selection.deploymentId??null)===(deploymentId??null)?selection:{applicationId,deploymentId,sessionId:undefined,runId:null};
  const [submitting,setSubmitting]=useState(false),[cancelPending,setCancelPending]=useState(false),[closingSandbox,setClosingSandbox]=useState(false),[error,setError]=useState(''),[disconnectedRunId,setDisconnectedRunId]=useState<string|null>(null);
  const pendingByScope=useRef(new Map<string,PendingSubmission>());
  const reconciliation=useRef<AbortController|null>(null);
  useEffect(()=>()=>reconciliation.current?.abort(),[scope,observed,selected.sessionId,selected.runId]);
  const pending=pendingByScope.current.get(scope);
  const submittingRef=useRef(false),compiled=useRef(new Map<string,AgentCompileResult>());
  const [localSubmissions,setLocalSubmissions]=useState<LocalAgentSubmission[]>([]);
  useEffect(()=>{setError('');setDisconnectedRunId(null);},[scope]);
  const updateLocal=(id:string,patch:Partial<LocalAgentSubmission>)=>setLocalSubmissions(items=>items.map(item=>item.id===id?{...item,...patch}:item));
  // Unfiltered evidence now opens just the latest session. An explicit selection, including
  // a link to an older trace or context view, must always be read in the application scope.
  const explicitSession = (options.scopedSessions || options.inspectEvents) && selected.sessionId || undefined;
  const linkedRun = !deploymentId && selected.sessionId===undefined && selected.runId || undefined;
  // A verified receipt already drives an application- and session-scoped lookup. Let that
  // read resolve first. Other sessions and uncertain submissions keep their normal query.
  const polling = observed && !selected.runId && pending?.receipt &&
    pending.receipt.sessionId===selected.sessionId &&
    localSubmissions.some(item=>item.scope===scope && item.id===pending.key &&
      item.displaySessionId===selected.sessionId && item.phase==='accepted') ? pending : null;
  // A fresh chat doesn't depend on any older runtime session still being available.
  const emptySession = options.scopedSessions && !explicitSession && (!selected.runId || !!deploymentId || selected.sessionId===null);
  const runsKey = explicitSession ? sessionRunsKey(applicationId,explicitSession,deploymentId,options.releaseId)
    : linkedRun ? ['agent-runs',applicationId,'debug-link',linkedRun] : ['agent-runs',applicationId];
  const runsQuery=useQuery({
    queryKey:runsKey,
    gcTime:linkedRun ? 0 : undefined,
    queryFn:async({signal})=>{
      if(explicitSession) return readSessionRuns(applicationId!,explicitSession,deploymentId,signal);
      if(linkedRun) return readDebugRunLink(applicationId!,linkedRun,signal);
      const {items}=await api<{items:AgentRunView[]}>(`/agent-applications/${applicationId}/runs`,{signal});
      return items;
    },
    enabled:observed&&!!applicationId&&!emptySession&&!(explicitSession && pending?.receipt?.sessionId===explicitSession && !selected.runId), retry:false,
    staleTime:query=>query.state.data?.some(item=>isAgentRunActive(item.status)) ? Infinity : 0,
  });
  const hideRuns=emptySession || !!linkedRun && runsQuery.isError;
  const orderedRuns=useMemo(()=>hideRuns?[]:[...(runsQuery.data??[])].sort((a,b)=>b.createdAt.localeCompare(a.createdAt)),[hideRuns,runsQuery.data]);
  const requestedRun=orderedRuns.find(item=>item.id===selected.runId && (selected.sessionId===undefined || item.sessionId===selected.sessionId));
  const sessionId=selected.sessionId===undefined?(requestedRun?.sessionId??(deploymentId?undefined:orderedRuns[0]?.sessionId)):null===selected.sessionId?undefined:selected.sessionId;
  // 先由应用列表确认归属；不能让任意 hash 中的 Run 绕过当前应用范围。
  const pendingForSession=[...localSubmissions].reverse().find(item=>item.scope===scope&&item.displaySessionId===sessionId&&['preparing','sending','accepted','unknown'].includes(item.phase));
  // A later session Run can belong to another client, even if it is the only new record.
  const selectedRunId=selected.runId?requestedRun?.id:pendingForSession?undefined:orderedRuns.find(run=>run.sessionId===sessionId)?.id;
  const listed=orderedRuns.find(item=>item.id===selectedRunId);
  // A scoped event page carries its authoritative Run snapshot. Keep the separate
  // detail check for approval actions, where a cached/listed Run never grants authority.
  const combined=options.scopedSessions && listed && usesPlatformPollingEngine(listed.engine);
  const needDetail=!combined || listed?.status==='waiting_tool_confirmation' || listed?.status==='waiting_input';
  const runQuery = useQuery({
    queryKey:['agent-run',selectedRunId], enabled:observed && !!selectedRunId && needDetail, retry:false,
    queryFn:async ({signal}) => {
      const {run:detail} = await api<{run:AgentRunView}>(
        `/agent-runs/${selectedRunId}?sessionId=${encodeURIComponent(sessionId!)}`, {signal},
      );
      if (detail.id !== selectedRunId || detail.sessionId !== sessionId) throw new Error('运行与当前会话不匹配，请重新读取。');
      return latestRunView(client.getQueryData(['agent-run',selectedRunId]),detail);
    },

  });
  const run=listed ? latestRunView(runQuery.data,listed) : runQuery.data;
  const active=Boolean(run&&isAgentRunActive(run.status));
  const scannedTerminal = useRef<string | undefined>(undefined);
  const checkedTerminal = useRef<string | undefined>(undefined);
  const liveCursor = useRef<LivePage | undefined>(undefined);
  // Native previews have no event sequence. Replace the current snapshot, never append it
  // to the durable event cache or use it as a cursor for replay.
  const [preview,setPreview]=useState<{sessionId:string;value:ReplyPreview}>();
  const platformPolling = usesPlatformPollingEngine(run?.engine);
  const needEvents=options.inspectEvents || !(combined && listed?.status==='succeeded' && listed.hasActions===false);
  const liveInput=typeof EventSource!=='undefined' && options.scopedSessions && active && run?.status!=='waiting_tool_confirmation' &&
    run?.status!=='waiting_input' ? run?.inputEventSeq : undefined;
  const pushRunId=polling?.receipt?.runId ?? (liveInput ? selectedRunId : undefined);
  const pushInput=polling?.receipt?.inputEventSeq ?? liveInput;
  const eventsQuery = useQuery<AgentEvent[]>({
    queryKey:['agent-events',selectedRunId], enabled:observed && !!selectedRunId && needEvents &&
      !pushRunId && (!run || scannedTerminal.current!==terminalKey(run)), retry:false,
    queryFn: async ({signal}) => {
      const runId=selectedRunId!;
      const eventsKey=['agent-events',runId];
      // Resume only the last successfully scanned page of this exact live conversation.
      // Re-open, missing cache, failure and terminal catch-up all fall back to a full read.
      const previous = liveCursor.current;
      liveCursor.current = undefined;
      const after = platformPolling && active && previous?.snapshot.id===runId && previous.snapshot.sessionId===sessionId
        && client.getQueryData(eventsKey) ? previous.after : '0';
      const prior=options.scopedSessions && run?.id===runId && run.sessionId===sessionId && run.status==='running'
        && previous?.snapshot.lastSequence===run.lastSequence ? previous : undefined;
      const {events:result,snapshot,nextCursor,replyPreview,replyAllowed,unchanged}=await readRunEvents(runId,sessionId!,signal,after,prior);
      signal.throwIfAborted();
      const cached=client.getQueryData<AgentEvent[]>(eventsKey);
      if(after!=='0' && !cached) throw new Error('上次运行的事件已清除，请重新读取。');
      if(options.scopedSessions) setPreview(current=>{
        if(!replyAllowed) return undefined;
        if(replyPreview) return {sessionId:sessionId!,value:replyPreview};
        // A transient preview miss at the same cursor is not a new model call.
        // Drop the preview on a real event, terminal snapshot or session change.
        if(snapshot?.status==='running' && after!=='0' && nextCursor===after && result.length===0
          && current?.sessionId===sessionId && current?.value.runId===runId) return current;
        return undefined;
      });
      if(unchanged){
        // No durable changes. Do not overwrite newer run data or re-sort the entire event history.
        liveCursor.current=prior;
        return cached!;
      }
      const merged=mergeAgentEvents(cached??[],result,runId);
      if(snapshot){
        if(platformPolling && isAgentRunActive(snapshot.status) && nextCursor) {
          liveCursor.current = {snapshot, after:nextCursor};
        }
        // Publish event evidence before exposing its Run status. Otherwise a newly terminal
        // Run can stop polling while the conversation is still displaying a previous plan.
        if(!isAgentRunActive(snapshot.status)) scannedTerminal.current=terminalKey(snapshot);
        client.setQueryData(eventsKey,merged);
        const view=snapshot;
        client.setQueryData<AgentRunView>(['agent-run',runId],current=>latestRunView(current,view));
        client.setQueriesData<AgentRunView[]>({queryKey:['agent-runs',applicationId]},current=>current?.map(item=>
          item.id===runId && item.sessionId===sessionId ? latestRunView(item,view) : item));
      }
      return merged;
    },
  });
  const events=eventsQuery.data??[];
  // Detail can finish first while a read begun before the terminal event is still in flight.
  // Catch up once per terminal sequence, never using an unbounded terminal polling loop.
  const terminal=run && !active ? terminalKey(run) : undefined;
  useEffect(()=>{
    if(!observed || !terminal || !selectedRunId || !eventsQuery.isSuccess || eventsQuery.isFetching ||
       scannedTerminal.current===terminal || checkedTerminal.current===terminal) return;
    checkedTerminal.current=terminal;
    void client.invalidateQueries({queryKey:['agent-events',selectedRunId]});
  },[observed,terminal,selectedRunId,eventsQuery.isSuccess,eventsQuery.isFetching,client]);
  // Neither a cached list row nor an event inferred from model text grants permission to approve.
  const toolReview = useToolConfirmations(observed && !pendingForSession && runsQuery.isSuccess &&
    runQuery.isSuccess && runQuery.isFetchedAfterMount && !eventsQuery.isError &&
    runQuery.data.id===selectedRunId && runQuery.data.sessionId===sessionId ? runQuery.data : undefined);
  const refresh=useCallback(()=>{if(applicationId)void client.invalidateQueries({queryKey:['agent-runs',applicationId]});if(selectedRunId){void client.invalidateQueries({queryKey:['agent-run',selectedRunId]});void client.invalidateQueries({queryKey:['agent-events',selectedRunId]});}},[applicationId,selectedRunId,client]);
  useEffect(()=>{const sync=()=>{if(readStudioLocation(currentPathname(),window.location.search).route!=='agent')return;const params=currentSearchParams();if(params.get('application')===applicationId)setSelection({applicationId,deploymentId:params.get('deployment'),sessionId:selectedAgentSession(params),runId:params.get('run')});};sync();return subscribeLocationChange(sync);},[applicationId]);
  const selectSession=(id:string,runId:string|null)=>{
    setSelection({applicationId,deploymentId,sessionId:id,runId});
    setError('');
    const params=currentSearchParams();
    params.set('application',applicationId!);
    params.set('session',id);
    if(runId) params.set('run',runId); else params.delete('run');
    const currentLoc=readStudioLocation(currentPathname(),window.location.search);
    commitStudioLocation(agentHref(currentLoc.agentView,params,currentLoc.navigationPage),true);
  };
  const setRunSelection=(next:AgentRunView)=>selectSession(next.sessionId,next.id);
  const confirmSubmission=(request:PendingSubmission,id:string)=>{
    if(!isCurrent() || !request.onConfirmed) return;
    request.onConfirmed(id);
    request.onConfirmed=undefined;
  };
  const acceptRun=(next:AgentRunView,request:PendingSubmission,sessionHistory=orderedRuns)=>{
    confirmSubmission(request,next.sessionId);
    client.setQueryData(['agent-run',next.id],next);
    if(!request.deploymentId) client.setQueryData<AgentRunView[]>(['agent-runs',request.applicationId],current=>[next,...(current??[]).filter(item=>item.id!==next.id)]);
    if(options.scopedSessions) {
      const previous=sessionHistory.filter(item=>item.sessionId===next.sessionId && item.id!==next.id);
      client.setQueryData(sessionRunsKey(request.applicationId,next.sessionId,request.deploymentId,options.releaseId),[next,...previous]);
    }
    if(isCurrent())setRunSelection(next);
    setLocalSubmissions(items=>items.filter(item=>item.id!==request.key));
    if(pendingByScope.current.get(scope)===request){
      pendingByScope.current.delete(scope);
      if(isCurrent()) setError('');
    }
  };
  const resolveLookup=(request:PendingSubmission,match:NonNullable<Awaited<ReturnType<typeof lookupInputRun>>>)=>{
    if(match.next){acceptRun(match.next,request,match.items);return true;}
    // The user message was delivered. Keep it visible, with one standard service alert.
    const {sessionId}=match.failedBeforeStart;
    pendingByScope.current.delete(scope);
    confirmSubmission(request,sessionId);
    updateLocal(request.key,{phase:'failed_before_start',displaySessionId:sessionId,error:undefined});
    setSelection({applicationId:request.applicationId,deploymentId,sessionId,runId:null});
    setError(serviceUnavailable);
    return false;
  };
  useEffect(()=>{
    if (!observed || !sessionId || !applicationId) return;
    const candidate=pendingByScope.current.get(scope);
    const request=candidate?.receipt?.sessionId===sessionId ? candidate : undefined;
    if (!pushRunId || !pushInput || typeof EventSource==='undefined') {
      if (!polling || !request?.receipt || request.receipt.sessionId!==sessionId) return;
      const abort=new AbortController();
      void lookupInputRun(request,abort.signal,true).catch(()=>undefined).then(match=>{
        if (abort.signal.aborted || !isCurrent() || pendingByScope.current.get(scope)!==request) return;
        if (match) resolveLookup(request,match);
        else updateLocal(request.key,{phase:'unknown',error:acceptedWithoutRun});
      });
      return ()=>abort.abort();
    }
    const runId=pushRunId;
    const key=['agent-events',runId];
    const after=client.getQueryData<AgentEvent[]>(key)?.at(-1)?.eventSequence ?? '0';
    const params=new URLSearchParams({sessionId,inputEventSeq:pushInput,after});
    const source=new EventSource('/api/agent-runs/'+encodeURIComponent(runId)+'/stream?'+params);
    let closed=false, failures=0;
    const close=()=>{closed=true;source.close();};
    const fail=()=>{
      close();
      if(!isCurrent())return;
      setDisconnectedRunId(runId);
      if(request && pendingByScope.current.get(scope)===request)
        updateLocal(request.key,{phase:'unknown',error:acceptedWithoutRun});
      else setError('执行连接已断开，请重新打开历史会话查看结果。');
    };
    source.addEventListener('agent.turn',((message:MessageEvent<string>)=>{
      if(closed || !isCurrent())return;
      try{
        const packet=JSON.parse(message.data) as {item?:AgentEvent;run?:AgentRunView};
        const snapshot=packet.run;
        if(snapshot && (snapshot.id!==runId || snapshot.sessionId!==sessionId ||
            snapshot.inputEventSeq!==pushInput || snapshot.agentId && snapshot.agentId!==applicationId))return fail();
        if(request && pendingByScope.current.get(scope)===request){
          if(!request.receipt || !snapshot || !matchInputRun(request.receipt,[snapshot]))return fail();
          acceptRun(snapshot,request);
        }
        if(packet.item) {
          const parsed=agentEventSchema.safeParse(packet.item);
          if(!parsed.success || parsed.data.runId!==runId || !parsed.data.eventSequence)return fail();
          client.setQueryData<AgentEvent[]>(key,current=>mergeAgentEvents(current??[],[parsed.data],runId));
        }
        setDisconnectedRunId(null);
        if(!snapshot)return;
        if(!isAgentRunActive(snapshot.status)){
          scannedTerminal.current=terminalKey(snapshot);
          close();
        }else if(snapshot.status==='waiting_tool_confirmation'||snapshot.status==='waiting_input')close();
        client.setQueryData<AgentRunView>(['agent-run',runId],current=>latestRunView(current,snapshot));
        client.setQueriesData<AgentRunView[]>({queryKey:['agent-runs',applicationId]},current=>current?.map(item=>
          item.id===runId && item.sessionId===sessionId ? latestRunView(item,snapshot) : item));
      }catch{fail();}
    }) as EventListener);
    source.onerror=()=>{
      if(closed)return;
      if(source.readyState===EventSource.CLOSED || ++failures>2)fail();
      else setDisconnectedRunId(runId);
    };
    return close;
  },[observed,scope,sessionId,pushRunId,pushInput,applicationId,client]);

  const postPending=async(request:PendingSubmission, files:SessionFileInput)=>{
    try{
      const headers:Record<string,string>={'Idempotency-Key':request.key};
      if(options.scopedSessions) headers.Prefer='respond-async, wait=0';
      let response=await api<RunSubmission>(request.url??'/agent-runs',{method:'POST',headers,body:JSON.stringify({...request.body,...files})});
      if(response.state==='submitting'){
        request.ticket=response;
        response=await awaitAdmission(request,response,AbortSignal.timeout(35000));
      }
      if(response.run&&!response.accepted&&!response.receipt&&!usesPlatformPollingEngine(response.run.engine))acceptRun(response.run,request);
      else if(response.accepted&&response.sessionId){
        request.receipt=confirmedInput(request,response);
        if(request.receipt)confirmSubmission(request,request.receipt.sessionId);
        const matched=request.receipt && response.run && matchInputRun(request.receipt,[response.run]);
        if(matched){acceptRun(matched,request);return true;}
        const displaySessionId=request.body.sessionId ?? response.sessionId;
        const verified=!!request.receipt;
        updateLocal(request.key,{phase:verified?'accepted':'unknown',displaySessionId,error:verified?undefined:acceptedWithoutRun});
        if(isCurrent()){
          setSelection({applicationId:request.applicationId,deploymentId,sessionId:displaySessionId,runId:null});
          if(!verified)refresh();
        }
      }else throw new Error('执行服务未返回接收确认');
      return true;
    }catch(cause){
      const unknown=isAgentSubmissionUnknown(cause),message=executionErrorText(cause);
      updateLocal(request.key,{phase:unknown?'unknown':'failed',error:unknown?undefined:message});
      if(isCurrent()&&!unknown)setError(message);
      if(!unknown&&pendingByScope.current.get(scope)===request)pendingByScope.current.delete(scope);
      return unknown ? undefined : false;
    }
  };
  const send=async(input:string,files:SessionFileInput={},scriptMode?:ScriptMode,bindFirstSession?:(id:string)=>void,clearSubmittedFiles?:()=>void,forceNewSession=false)=>{
    if(!observed||!applicationId||submittingRef.current||sessionBusy||!input.trim())return false;
    if(pendingByScope.current.has(scope)){setError('仍有未确认的提交，请先核对本次提交。');return false;}
    const key=clientUuid(),cacheKey=`${applicationId}:${revision}`;
    setSelection({applicationId,deploymentId,sessionId:sessionId??null,runId:selected.runId});
    submittingRef.current=true;setSubmitting(true);setError('');
    // A rejected attempt belongs to the composer, not the persisted conversation.
    // Dismiss that feedback when sending again in the same session.
    setLocalSubmissions(items=>[...items.filter(item=>!((item.phase==='failed'||item.phase==='failed_before_start') && item.scope===scope && item.displaySessionId===sessionId)),
      {id:key,text:input,phase:deploymentId?'sending':'preparing',scope,displaySessionId:sessionId,createdAt:new Date().toISOString(),knownRunIds:orderedRuns.map(item=>item.id)}]);
    try{
      let versionId = deploymentId ? undefined : options.draftVersionId ?? compiled.current.get(cacheKey)?.versionId;
      if (!deploymentId && !versionId) {
        // Earlier draft responses have no version ID.
        const version = await api<AgentCompileResult>(`/agent-applications/${applicationId}/compile`, {
          method:'POST', body:JSON.stringify({expectedRevision:revision}),
        });
        if (version.sourceDraftRevision !== revision) throw new Error('编译结果与当前已保存配置不一致，请重新读取配置');
        compiled.current.set(cacheKey, version);
        versionId = version.versionId;
      }
      const request=nextAgentSubmission({
        applicationId,deploymentId,key,input,sessionId,scriptMode,
        applicationVersionId:versionId,newSession:forceNewSession||continuation.newSession,
      });
      request.onConfirmed=id=>{
        clearSubmittedFiles?.();
        if(request.body.scriptMode && !request.body.sessionId)bindFirstSession?.(id);
      };
      pendingByScope.current.set(scope,request);updateLocal(key,{phase:'sending'});return await postPending(request, files);
    }catch(cause){compiled.current.delete(cacheKey);updateLocal(key,{phase:'failed',error:executionErrorText(cause)});if(isCurrent())setError(executionErrorText(cause));return false;}
    finally{submittingRef.current=false;setSubmitting(false);}
  };
  const reconcileSubmission=async()=>{
    const request=pendingByScope.current.get(scope);if(!request||!observed||!isCurrent()||submittingRef.current||polling)return false;
    const controller=new AbortController();
    reconciliation.current=controller;
    const stale=()=>controller.signal.aborted||!isCurrent()||pendingByScope.current.get(scope)!==request;
    submittingRef.current=true;setSubmitting(true);setError('');
    try{
      if(request.ticket&&!request.receipt){
        const result=await awaitAdmission(request,request.ticket,AbortSignal.any([controller.signal,AbortSignal.timeout(8000)]));
        if(stale())return false;
        request.receipt=confirmedInput(request,result);
      }
      if(request.receipt){
        const match=await lookupInputRun(request,controller.signal,true);
        if(stale())return false;
        if(match)return resolveLookup(request,match);
      }else if(options.scopedSessions){
        await client.invalidateQueries({queryKey:['agent-debug-sessions',request.applicationId]});
        if(request.body.sessionId) await client.invalidateQueries({
          queryKey:sessionRunsKey(request.applicationId,request.body.sessionId,request.deploymentId,options.releaseId),
        });
      }else{
        // Without a persisted receipt history is only for inspection.
        const response=await api<{items:AgentRunView[]}>(`/agent-applications/${request.applicationId}/runs`,{signal:controller.signal});
        if(stale())return false;
        client.setQueryData(['agent-runs',request.applicationId],response.items);
      }
      if(stale())return false;
      updateLocal(request.key,{phase:'unknown',error:request.receipt ? acceptedWithoutRun : '尚无法确认原提交，请稍后再核对。'});
      return false;
    }catch(cause){
      if(stale())return false;
      if(cause instanceof AdmissionRejected){
        pendingByScope.current.delete(scope);
        const message=executionErrorText(cause);
        updateLocal(request.key,{phase:'failed',error:message});
        if(isCurrent())setError(message);
      }else updateLocal(request.key,{phase:'unknown',error:'暂时无法核对提交结果，请稍后再查。'});
      return false;
    }
    finally{reconciliation.current=null;submittingRef.current=false;setSubmitting(false);}
  };
  const cancel=async()=>{if(!run||cancelPending||!isAgentRunActive(run.status)||run.status==='cancel_requested')return;setCancelPending(true);setError('');try{await api(`/agent-runs/${run.id}/cancel?sessionId=${encodeURIComponent(run.sessionId)}`,{method:'POST',body:'{}'});refresh();}catch(cause){setError('取消结果尚未确认。请刷新执行详情，核对运行状态。');}finally{setCancelPending(false);}};
  const newSession=()=>{if(submittingRef.current)return;setLocalSubmissions(items=>items.filter(item=>item.scope!==scope));const abandoned=pendingByScope.current.get(scope)?.key;pendingByScope.current.delete(scope);setSelection({applicationId,deploymentId,sessionId:null,runId:null});setError(abandoned?'请在运行记录中核对上次提交。':'');setDisconnectedRunId(null);const params=currentSearchParams();params.delete('run');params.set('session','new');const currentLoc=readStudioLocation(currentPathname(),window.location.search);commitStudioLocation(agentHref(currentLoc.agentView,params,currentLoc.navigationPage),true);};
  const forgetSession=(id:string)=>{
    setLocalSubmissions(items=>items.filter(item=>item.displaySessionId!==id));
    const prefix=['agent-runs',applicationId];
    void client.cancelQueries({queryKey:prefix,exact:true});
    client.setQueryData<AgentRunView[]>(prefix,items=>items?.filter(item=>item.sessionId!==id));
    client.removeQueries({queryKey:[...prefix,id]});
    client.removeQueries({queryKey:['agent-conversation-records',id]});
    for(const item of orderedRuns) if(item.sessionId===id) {
      client.removeQueries({queryKey:['agent-run',item.id]});
      client.removeQueries({queryKey:['agent-events',item.id]});
    }
    if(id===sessionId)newSession();
  };
  const sessionRuns=orderedRuns.filter(item=>item.sessionId===sessionId).map(item=>item.id===run?.id?run:item);if(run&&run.sessionId===sessionId&&!sessionRuns.some(item=>item.id===run.id))sessionRuns.push(run);
  const continuation=agentSessionContinuation(sessionRuns),sessionBusy=continuation.busy;
  const continuationNotice=continuation.newSession?'上一轮结果未知，本次发送将开启新会话，不会重试上一轮。涉及写入操作请先核对原操作。':undefined;
  const outsideApplication=selected.runId&&runsQuery.isSuccess&&!requestedRun?new Error('当前应用的会话中不存在此 Run，请重新选择运行记录。'):null;
  const messageRuns=pendingForSession&&(!selected.runId||pendingForSession.knownRunIds.includes(selected.runId))?sessionRuns.filter(item=>pendingForSession.knownRunIds.includes(item.id)):sessionRuns;
  const localMessages:AgentMessageView[]=localSubmissions.filter(item=>item.scope===scope&&item.displaySessionId===sessionId).map(item=>({id:item.id,sequence:'0',role:'user',content:item.text,createdAt:item.createdAt,deliveryState:item.phase==='failed_before_start'?undefined:item.phase,deliveryMessage:item.error}));
  const closeSandboxSession=async()=>{if(!sessionId||closingSandbox||submittingRef.current||sessionBusy)return false;setClosingSandbox(true);setError('');try{await closeAgentSandboxSession(sessionId);newSession();return true;}catch(cause){setError(executionErrorText(cause));return false;}finally{setClosingSandbox(false);}};
  return {run,runs:orderedRuns,sessionId,events,toolReview,progress:run?.id===selectedRunId&&!pendingForSession?latestPlanProgress(run,sessionId,events):undefined,messages:[...agentRunMessages(messageRuns,run?.id,events,options.scopedSessions ? {preview:preview && preview.sessionId===sessionId ? preview.value : undefined} : undefined),...localMessages],submitting:submitting||!!polling,cancelPending,closingSandbox,submissionUnknown:!!pending&&localSubmissions.some(item=>item.id===pending.key&&(item.phase==='unknown'||(item.phase==='accepted'&&!polling))),sessionBusy,continuationNotice,error,loadError:emptySession?null:runsQuery.error||runQuery.error||outsideApplication,eventsError:eventsQuery.error,loading:!emptySession&&!polling&&runsQuery.isPending,eventsLoading:needEvents&&eventsQuery.isPending&&!!selectedRunId,reconnecting:active&&disconnectedRunId===selectedRunId,send,cancel,closeSandboxSession,refresh,newSession,selectSession,forgetSession,selectRun:setRunSelection,reconcileSubmission};
}
