import type { ScriptMode } from './useAgentPython';
import { useToolConfirmations } from './useToolConfirmations';
import { executionErrorText } from '@/features/agents/creation/executionErrors';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { agentEventSchema, type AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentCompileResult, AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import type { SessionFileInput } from '@agent-studio/contracts/legacy/agent/sandbox';
import { closeAgentSandboxSession, usesPlatformPollingEngine } from '@/shared/api/runtimeApi';
import { api, ApiError, errorText } from '@/shared/api/client';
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
  if(cause instanceof ApiError&&(cause.status===408||['DELIVERY_RESULT_UNKNOWN','SESSION_PROVISIONING_RESULT_UNKNOWN'].includes(cause.code??'')))return true;
  // These errors are raised before createRun/dispatch. A generic 5xx or lost
  // response can still follow a committed Run and must retain its idempotency key.
  return !(cause instanceof ApiError)||(cause.status>=500&&!['RUNTIME_LOAD_FAILED','CONFIGURATION_FILES_FAILED','AGENT_RUNTIME_UNAVAILABLE','RUNTIME_LOAD_MISMATCH'].includes(cause.code??''));
}
export function mergeAgentEvents(existing:AgentEvent[],incoming:AgentEvent[],runId:string):AgentEvent[] {
  const bySequence=new Map<string,AgentEvent>();
  for(const event of [...existing,...incoming])if(event.runId===runId&&event.eventSequence)bySequence.set(event.eventSequence,event);
  return [...bySequence.values()].sort((a,b)=>BigInt(a.eventSequence!)<BigInt(b.eventSequence!)?-1:1);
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

export function agentRunMessages(runs:(AgentRunView & Pick<AgentMessageView, 'citations'>)[],selectedRunId:string|undefined,events:AgentEvent[]):AgentMessageView[] {
  return [...runs].sort((a,b)=>a.createdAt.localeCompare(b.createdAt)).flatMap(run=>{
    const messages:AgentMessageView[]=[{id:`${run.id}:input`,sequence:'0',role:'user',content:run.input,runId:run.id,createdAt:run.createdAt,files:run.attachments}];
    const current=run.id===selectedRunId?mergeAgentEvents([],events,run.id):[];
    const text=run.result?.text;
    if(text!==undefined)messages.push({id:`${run.id}:output`,sequence:run.lastSequence,role:'assistant',content:text,citations:run.citations,memberLabel:run.presentation?.name,icon:run.presentation?.icon,runId:run.id,createdAt:run.createdAt});
    else {
      // 增量仅来自已持久化的真实流式事件，按成员分开；中断后仍展示已经生成的内容。
      const partials=new Map<string,{text:string;sequence:string;member:string}>();
      for(const event of current){
        const framework=event.payload.frameworkEvent as Record<string,unknown>|undefined;
        const delta=framework?.delta??event.payload.delta;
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

type InputReceipt={inputEventSeq:string;inputEventId?:string;sessionId:string;applicationVersionId:string};
type PendingSubmission={
  applicationId:string;key:string;url?:string;body:{applicationVersionId?:string;sessionId?:string;input:string;scriptMode?:ScriptMode};
  receipt?:InputReceipt;
};
type RunSubmission={
  run:AgentRunView|null;accepted?:boolean;sessionId?:string;applicationVersionId?:string;
  receipt?:{studio?:{requestKey?:string};inputEventSeq?:string;inputEventId?:string};
};

export function confirmedInput(request:PendingSubmission, response:RunSubmission):InputReceipt|undefined {
  const {sessionId,receipt}=response;
  const applicationVersionId=request.body.applicationVersionId ??
    (request.url?.startsWith('/agent-deployments/') && typeof response.applicationVersionId === 'string'
      ? response.applicationVersionId : undefined);
  if(response.accepted!==true || !applicationVersionId || typeof sessionId!=='string' || !sessionId.trim()
    || (request.body.sessionId && request.body.sessionId!==sessionId) || receipt?.studio?.requestKey!==request.key
    || typeof receipt.inputEventSeq!=='string' || !/^[1-9]\d{0,18}$/.test(receipt.inputEventSeq)
    || (receipt.inputEventId!==undefined && (typeof receipt.inputEventId!=='string' || !receipt.inputEventId.trim()))) return;
  return {sessionId,applicationVersionId,inputEventSeq:receipt.inputEventSeq,inputEventId:receipt.inputEventId};
}

// A session may be shared by clients submitting identical input. Only the persisted
// input event inside the submitted version can establish ownership.
export function matchInputRun(receipt:InputReceipt,runs:AgentRunView[]) {
  const matches=runs.filter(item=>item.sessionId===receipt.sessionId &&
    item.applicationVersionId===receipt.applicationVersionId && item.inputEventSeq===receipt.inputEventSeq);
  if(matches.length===1 && matches[0].id && matches[0].inputEventId===receipt.inputEventId) return matches[0];
}

async function lookupInputRun(request:PendingSubmission,signal?:AbortSignal) {
  if(!request.receipt)return;
  const {items}=await api<{items:AgentRunView[]}>(`/agent-applications/${request.applicationId}/runs?sessionId=${encodeURIComponent(request.receipt.sessionId)}`,{signal});
  return matchInputRun(request.receipt,items);
}
type LocalAgentSubmission=LocalSubmission&{applicationId:string;deploymentId?:string|null;displaySessionId?:string;createdAt:string;knownRunIds:string[]};
type Selection={deploymentId?:string|null;applicationId:string|null;sessionId:string|null|undefined;runId:string|null};
export const selectedAgentSession=(params:URLSearchParams)=>params.get('session')==='new'?null:params.get('session')??undefined;
const selectionFromUrl=(applicationId:string|null):Selection=>{const params=currentSearchParams();return {applicationId,deploymentId:params.get('deployment'),sessionId:selectedAgentSession(params),runId:params.get('run')};};

export function useAgentDebug(applicationId:string|null,revision:number,deploymentId?:string|null,options:{enabled?:boolean}={}) {
  const client=useQueryClient(),observed=options.enabled!==false;
  const currentApplication=useRef(applicationId);currentApplication.current=applicationId;
  const [selection,setSelection]=useState<Selection>(()=>selectionFromUrl(applicationId));
  const selected=selection.applicationId===applicationId&&(selection.deploymentId??null)===(deploymentId??null)?selection:{applicationId,deploymentId,sessionId:undefined,runId:null};
  const [submitting,setSubmitting]=useState(false),[cancelPending,setCancelPending]=useState(false),[closingSandbox,setClosingSandbox]=useState(false),[error,setError]=useState(''),[disconnectedRunId,setDisconnectedRunId]=useState<string|null>(null),[submissionUnknown,setSubmissionUnknown]=useState(false);
  const pending=useRef<PendingSubmission|null>(null),submittingRef=useRef(false),compiled=useRef(new Map<string,AgentCompileResult>());
  const [localSubmissions,setLocalSubmissions]=useState<LocalAgentSubmission[]>([]);
  const updateLocal=(id:string,patch:Partial<LocalAgentSubmission>)=>setLocalSubmissions(items=>items.map(item=>item.id===id?{...item,...patch}:item));
  const runsQuery=useQuery({queryKey:['agent-runs',applicationId],queryFn:async()=> (await api<{items:AgentRunView[]}>(`/agent-applications/${applicationId}/runs`)).items,enabled:observed&&!!applicationId,retry:false,refetchInterval:query=>query.state.data?.some(item=>!usesPlatformPollingEngine(item.engine)&&isAgentRunActive(item.status))?5000:false});
  const orderedRuns=useMemo(()=>[...(runsQuery.data??[])].sort((a,b)=>b.createdAt.localeCompare(a.createdAt)),[runsQuery.data]);
  const requestedRun=orderedRuns.find(item=>item.id===selected.runId && (selected.sessionId===undefined || item.sessionId===selected.sessionId));
  const sessionId=selected.sessionId===undefined?(requestedRun?.sessionId??(deploymentId?undefined:orderedRuns[0]?.sessionId)):null===selected.sessionId?undefined:selected.sessionId;
  // 先由应用列表确认归属；不能让任意 hash 中的 Run 绕过当前应用范围。
  const pendingForSession=[...localSubmissions].reverse().find(item=>item.applicationId===applicationId&&(item.deploymentId??null)===(deploymentId??null)&&item.displaySessionId===sessionId&&['preparing','sending','accepted','unknown'].includes(item.phase));
  // A later session Run can belong to another client, even if it is the only new record.
  const selectedRunId=selected.runId?requestedRun?.id:pendingForSession?undefined:orderedRuns.find(run=>run.sessionId===sessionId)?.id;
  const runQuery = useQuery({
    queryKey:['agent-run',selectedRunId], enabled:observed && !!selectedRunId, retry:false,
    queryFn:async ({signal}) => {
      const {run:detail} = await api<{run:AgentRunView}>(
        `/agent-runs/${selectedRunId}?sessionId=${encodeURIComponent(sessionId!)}`, {signal},
      );
      if (detail.id !== selectedRunId || detail.sessionId !== sessionId) throw new Error('运行与当前会话不匹配，请重新读取。');
      return latestRunView(client.getQueryData(['agent-run',selectedRunId]),detail);
    },
    refetchInterval:query=>query.state.data&&!usesPlatformPollingEngine(query.state.data.engine)&&isAgentRunActive(query.state.data.status)?5000:false,
  });
  const run=runQuery.data??orderedRuns.find(item=>item.id===selectedRunId);
  const active=Boolean(run&&isAgentRunActive(run.status));
  const scannedTerminal = useRef<string | undefined>(undefined);
  const checkedTerminal = useRef<string | undefined>(undefined);
  const eventsQuery = useQuery({
    queryKey:['agent-events',selectedRunId], enabled:observed && !!selectedRunId, retry:false,
    refetchInterval:active?5000:false,
    queryFn: async ({signal}) => {
      let cursor='0', snapshot:AgentRunView|undefined;
      let result:AgentEvent[]=[];
      const runId=selectedRunId!;
      const eventsKey=['agent-events',runId];
      for(let page=0;page<100;page++){
        const response=await api<{items:AgentEvent[];nextCursor:string|null;run?:AgentRunView}>(
          `/agent-runs/${runId}/events?after=${cursor}&sessionId=${encodeURIComponent(sessionId!)}`, {signal},
        );
        signal.throwIfAborted();
        if (response.run) {
          if (response.run.id !== runId || response.run.sessionId !== sessionId) throw new Error('事件与当前运行不匹配，请重新读取。');
          snapshot=latestRunView(snapshot,response.run);
        }
        result=mergeAgentEvents(result,response.items,runId);
        // The Java event cursor is the scanned sequence, including events hidden by projection.
        const next=response.nextCursor;
        if(next && next!==cursor && !sequenceReached(next,snapshot?.lastSequence) && response.items.length){
          cursor=next;
          continue;
        }
        const merged=mergeAgentEvents(client.getQueryData<AgentEvent[]>(eventsKey)??[],result,runId);
        if(snapshot){
          // Publish event evidence before exposing its Run status. Otherwise a newly terminal
          // Run can stop polling while the conversation is still displaying a previous plan.
          if(!isAgentRunActive(snapshot.status)) scannedTerminal.current=terminalKey(snapshot);
          client.setQueryData(eventsKey,merged);
          const view=snapshot;
          client.setQueryData<AgentRunView>(['agent-run',runId],current=>latestRunView(current,view));
          client.setQueryData<AgentRunView[]>(['agent-runs',applicationId],current=>current?.map(item=>
            item.id===runId && item.sessionId===sessionId ? latestRunView(item,view) : item));
        }
        return merged;
      }
      throw new Error('运行事件超过本次读取上限，请分段查看服务端运行记录。');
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
  useEffect(()=>{if(!observed||!selectedRunId||!active||typeof EventSource==='undefined'||usesPlatformPollingEngine(run?.engine))return;let closed=false;const known=client.getQueryData<AgentEvent[]>(['agent-events',selectedRunId])??[];const cursor=known.at(-1)?.eventSequence??'0';const source=new EventSource(`/api/agent-runs/${selectedRunId}/stream?after=${cursor}`);
    const eventHandler=(message:MessageEvent<string>)=>{if(closed)return;try{const parsed=agentEventSchema.safeParse(JSON.parse(message.data));if(!parsed.success||parsed.data.runId!==selectedRunId||!parsed.data.eventSequence)return;client.setQueryData<AgentEvent[]>(['agent-events',selectedRunId],current=>mergeAgentEvents(current??[],[parsed.data],selectedRunId));setDisconnectedRunId(null);if(parsed.data.eventType.startsWith('run.')){void client.invalidateQueries({queryKey:['agent-run',selectedRunId]});void client.invalidateQueries({queryKey:['agent-runs',applicationId]});}}catch{refresh();}};
    source.addEventListener('agent.event',eventHandler as EventListener);source.onopen=()=>{if(!closed){setDisconnectedRunId(null);refresh();}};source.onerror=()=>{if(!closed){setDisconnectedRunId(selectedRunId);refresh();}};
    return()=>{closed=true;source.close();}; // 关闭观察连接不等于取消模型运行。
  },[observed,selectedRunId,active,applicationId,client,refresh,run?.engine]);
  useEffect(()=>{const sync=()=>{if(readStudioLocation(currentPathname(),window.location.search).route!=='agent')return;const params=currentSearchParams();if(params.get('application')===applicationId)setSelection({applicationId,deploymentId:params.get('deployment'),sessionId:selectedAgentSession(params),runId:params.get('run')});};sync();return subscribeLocationChange(sync);},[applicationId]);
  const setRunSelection=(next:AgentRunView)=>{setSelection({applicationId,deploymentId,sessionId:next.sessionId,runId:next.id});const params=currentSearchParams();params.set('application',applicationId!);params.set('session',next.sessionId);params.set('run',next.id);const currentLoc=readStudioLocation(currentPathname(),window.location.search);commitStudioLocation(agentHref(currentLoc.agentView,params,currentLoc.navigationPage),true);};
  const acceptRun=(next:AgentRunView,request:PendingSubmission)=>{
    client.setQueryData(['agent-run',next.id],next);
    client.setQueryData<AgentRunView[]>(['agent-runs',request.applicationId],current=>[next,...(current??[]).filter(item=>item.id!==next.id)]);
    if(currentApplication.current===request.applicationId)setRunSelection(next);
    setLocalSubmissions(items=>items.filter(item=>item.id!==request.key));
    if(pending.current?.key===request.key){pending.current=null;setSubmissionUnknown(false);setError('');}
  };
  const polling=observed && !selected.runId && pendingForSession?.phase==='accepted' &&
    pending.current?.key===pendingForSession.id ? pending.current : null;
  useEffect(()=>{
    if(!polling)return;
    const controller=new AbortController();
    const signal=AbortSignal.any([controller.signal,AbortSignal.timeout(15000)]);
    const waits=[400,800,1600,2500,4000];
    let timer:ReturnType<typeof setTimeout>|undefined;
    const poll=async(attempt:number)=>{
      if(controller.signal.aborted || pending.current!==polling)return;
      const next=await lookupInputRun(polling,signal).catch(()=>undefined);
      if(controller.signal.aborted || pending.current!==polling)return;
      if(next){acceptRun(next,polling);return;}
      if(!signal.aborted && attempt<waits.length){
        timer=setTimeout(()=>void poll(attempt+1),waits[attempt]);
        return;
      }
      updateLocal(polling.key,{phase:'unknown',error:`请求编号 ${polling.key}`});
      setSubmissionUnknown(true);
      setError('请求已接收，暂未找到唯一匹配的运行。可稍后核对本次提交，不会重新派发。');
    };
    void poll(0);
    return()=>{controller.abort();clearTimeout(timer);};
  },[polling]);

  const postPending=async(request:PendingSubmission, files:SessionFileInput, bindFirstSession?:(id:string)=>void)=>{
    try{
      const response=await api<RunSubmission>(request.url??'/agent-runs',{method:'POST',headers:{'Idempotency-Key':request.key},body:JSON.stringify({...request.body,...files})});
      if(response.run&&!response.accepted&&!response.receipt&&!usesPlatformPollingEngine(response.run.engine))acceptRun(response.run,request);
      else if(response.accepted&&response.sessionId){
        request.receipt=confirmedInput(request,response);
        if(request.receipt && request.body.scriptMode && !request.body.sessionId)
          bindFirstSession?.(request.receipt.sessionId);
        const matched=request.receipt && response.run && matchInputRun(request.receipt,[response.run]);
        if(matched){acceptRun(matched,request);return true;}
        const displaySessionId=request.body.sessionId ?? response.sessionId;
        const verified=!!request.receipt;
        updateLocal(request.key,{phase:verified?'accepted':'unknown',displaySessionId,error:verified?undefined:`请求已接收，运行归属尚未确认。请求编号 ${request.key}`});
        if(currentApplication.current===request.applicationId){
          setSelection({applicationId:request.applicationId,deploymentId,sessionId:displaySessionId,runId:null});
          setSubmissionUnknown(!verified);
          if(!verified){setError('请求已接收，本次运行尚未确认。请保留请求编号并核对运行记录，不会重新派发。');refresh();}
        }
      }else throw new Error('执行服务未返回接收确认');
      return true;
    }catch(cause){
      const unknown=isAgentSubmissionUnknown(cause),message=executionErrorText(cause);
      updateLocal(request.key,{phase:unknown?'unknown':'failed',error:unknown?`请求编号 ${request.key}`:message});
      if(currentApplication.current===request.applicationId){setSubmissionUnknown(unknown);setError(`${message}${unknown?' 提交结果尚未确认，请核对本次提交。':''}`);}
      if(!unknown&&pending.current?.key===request.key)pending.current=null;
      return false;
    }
  };
  const send=async(input:string,files:SessionFileInput={},scriptMode?:ScriptMode,bindFirstSession?:(id:string)=>void)=>{
    if(!applicationId||submittingRef.current||sessionBusy||!input.trim())return false;
    if(pending.current){setError(`应用 ${pending.current.applicationId} 仍有未确认的提交，请先返回该应用核对。`);return false;}
    const key=clientUuid(),cacheKey=`${applicationId}:${revision}`;
    setSelection({applicationId,deploymentId,sessionId:sessionId??null,runId:selected.runId});
    submittingRef.current=true;setSubmitting(true);setError('');
    setLocalSubmissions(items=>[...items,{id:key,text:input,phase:deploymentId?'sending':'preparing',applicationId,deploymentId,displaySessionId:sessionId,createdAt:new Date().toISOString(),knownRunIds:orderedRuns.map(item=>item.id)}]);
    try{
      let version=deploymentId?undefined:compiled.current.get(cacheKey);
      if(!deploymentId&&!version){version=await api<AgentCompileResult>(`/agent-applications/${applicationId}/compile`,{method:'POST',body:JSON.stringify({expectedRevision:revision})});if(version.sourceDraftRevision!==revision)throw new Error('编译结果与当前已保存配置不一致，请重新读取配置');compiled.current.set(cacheKey,version);}
      const sameVersion = !version || run?.applicationVersionId === version.versionId;
      if (scriptMode === 'full' && sessionId && !continuation.newSession && !sameVersion)
        throw new Error('当前会话与编译版本不一致，请新建会话并重新选择脚本权限。');
      const request:PendingSubmission={applicationId,key,url:deploymentId?`/agent-deployments/${deploymentId}/runs`:'/agent-runs',body:{...(version?{applicationVersionId:version.versionId}:{}),...(!deploymentId&&scriptMode?{scriptMode}:{}),...(sessionId&&!continuation.newSession&&sameVersion?{sessionId}:{}),input}};
      pending.current=request;updateLocal(key,{phase:'sending'});return await postPending(request, files, bindFirstSession);
    }catch(cause){compiled.current.delete(cacheKey);updateLocal(key,{phase:'failed',error:executionErrorText(cause)});if(currentApplication.current===applicationId)setError(executionErrorText(cause));return false;}
    finally{submittingRef.current=false;setSubmitting(false);}
  };
  const reconcileSubmission=async()=>{
    const request=pending.current;if(!request||request.applicationId!==applicationId||submittingRef.current)return false;
    submittingRef.current=true;setSubmitting(true);setError('');
    try{
      if(request.receipt){
        const next=await lookupInputRun(request);
        if(pending.current!==request)return false;
        if(next){acceptRun(next,request);return true;}
      }else{
        // Without a persisted receipt history is only for inspection.
        const response=await api<{items:AgentRunView[]}>(`/agent-applications/${request.applicationId}/runs`);
        client.setQueryData(['agent-runs',request.applicationId],response.items);
      }
      setSubmissionUnknown(true);
      setError('尚无法确认原提交。已读取运行记录，不会重新派发；缺少原提交定位信息时请核对运行记录或新建会话。');return false;
    }catch(cause){setError(errorText(cause)+'；不会重新派发原请求');return false;}
    finally{submittingRef.current=false;setSubmitting(false);}
  };
  const cancel=async()=>{if(!run||cancelPending||!isAgentRunActive(run.status)||run.status==='cancel_requested')return;setCancelPending(true);setError('');try{await api(`/agent-runs/${run.id}/cancel?sessionId=${encodeURIComponent(run.sessionId)}`,{method:'POST',body:'{}'});refresh();}catch(cause){setError(`Run ${run.id}：${errorText(cause)}`);}finally{setCancelPending(false);}};
  const newSession=()=>{if(submittingRef.current)return;setLocalSubmissions(items=>items.filter(item=>item.applicationId!==applicationId));const abandoned=pending.current?.key;pending.current=null;setSubmissionUnknown(false);setSelection({applicationId,deploymentId,sessionId:null,runId:null});setError(abandoned?`原提交 ${abandoned} 的结果仍需在运行记录核对。新会话不会重新执行该请求。`:'');setDisconnectedRunId(null);const params=currentSearchParams();params.delete('run');params.set('session','new');const currentLoc=readStudioLocation(currentPathname(),window.location.search);commitStudioLocation(agentHref(currentLoc.agentView,params,currentLoc.navigationPage),true);};
  const sessionRuns=orderedRuns.filter(item=>item.sessionId===sessionId).map(item=>item.id===run?.id?run:item);if(run&&run.sessionId===sessionId&&!sessionRuns.some(item=>item.id===run.id))sessionRuns.push(run);
  const continuation=agentSessionContinuation(sessionRuns),sessionBusy=continuation.busy;
  const continuationNotice=continuation.newSession?'上一轮结果未知，本次发送将开启新会话，不会重试上一轮。涉及写入操作请先核对原操作。':undefined;
  const outsideApplication=selected.runId&&runsQuery.isSuccess&&!requestedRun?new Error('当前应用的最近运行中不存在此 Run，请重新选择运行记录。'):null;
  const messageRuns=pendingForSession&&(!selected.runId||pendingForSession.knownRunIds.includes(selected.runId))?sessionRuns.filter(item=>pendingForSession.knownRunIds.includes(item.id)):sessionRuns;
  const localMessages:AgentMessageView[]=localSubmissions.filter(item=>item.applicationId===applicationId&&(item.deploymentId??null)===(deploymentId??null)&&item.displaySessionId===sessionId).map(item=>({id:item.id,sequence:'0',role:'user',content:item.text,createdAt:item.createdAt,deliveryState:item.phase,deliveryMessage:item.error}));
  const closeSandboxSession=async()=>{if(!sessionId||closingSandbox||submittingRef.current||sessionBusy)return false;setClosingSandbox(true);setError('');try{await closeAgentSandboxSession(sessionId);newSession();return true;}catch(cause){setError(executionErrorText(cause));return false;}finally{setClosingSandbox(false);}};
  return {run,runs:orderedRuns,sessionId,events,toolReview,progress:run?.id===selectedRunId&&!pendingForSession?latestPlanProgress(run,sessionId,events):undefined,messages:[...agentRunMessages(messageRuns,run?.id,events),...localMessages],submitting:submitting||!!polling,cancelPending,closingSandbox,submissionUnknown:pending.current?.applicationId===applicationId&&(submissionUnknown||localSubmissions.some(item=>item.id===pending.current?.key&&(item.phase==='unknown'||(item.phase==='accepted'&&!polling)))),sessionBusy,continuationNotice,error,loadError:runsQuery.error||runQuery.error||outsideApplication,eventsError:eventsQuery.error,loading:runsQuery.isPending,eventsLoading:eventsQuery.isPending&&!!selectedRunId,reconnecting:active&&disconnectedRunId===selectedRunId,send,cancel,closeSandboxSession,refresh,newSession,selectRun:setRunSelection,reconcileSubmission};
}
