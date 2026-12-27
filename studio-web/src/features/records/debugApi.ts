import type {AgentRunDetailResponse,AgentRunEventsResponse,AgentRunView} from '@agent-studio/contracts/legacy/agent/executions';
import type {AgentEvent} from '@agent-studio/contracts/legacy/agent';
import {readDebugDetails} from '@agent-studio/contracts/legacy/agent/debug-execution';
import type {ExperiencePreviewSessionResponse} from '@agent-studio/contracts/experience-applications';
import {api as evidenceApi,type Evidence,type Event} from '@/entries/java/api';
import {runEvents} from '@/entries/java/evidence';
import {api,ApiError,errorText} from '@/shared/api/client';
import {serviceUnavailable} from '@/shared/api/errorMessage';

export type DebugLocator={traceId?:string;runId:string;attemptId:string;sessionId:string;experienceId?:string};
export type DebugData={run:AgentRunView;sessionRuns?:AgentRunView[];events:Event[];evidence:Evidence|null;issues:string[];pending?:'steps'|'evidence';builderChanges?:string[]};
const id=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const trace=/^[0-9a-f]{32}$/;
export function debugLocatorPath(locator:DebugLocator,events=false){
 if(!locator.traceId&&!locator.sessionId&&!locator.runId&&!locator.attemptId)throw new Error('请填写 Trace ID 或 Session ID');
 if(locator.traceId&&!trace.test(locator.traceId))throw new Error('Trace ID 须为 32 位十六进制');
 for(const value of [locator.runId,locator.attemptId,locator.sessionId])if(value&&!id.test(value))throw new Error('运行、执行尝试与会话标识须为有效 UUID');
 if(!events&&locator.traceId){const query=locator.sessionId?'?'+new URLSearchParams({sessionId:locator.sessionId}):'';return '/agent-traces/'+locator.traceId+query;}
 if(!locator.runId&&!locator.attemptId)return '/agent-sessions/'+locator.sessionId+'/runs';
 const query=new URLSearchParams();if(locator.sessionId)query.set('sessionId',locator.sessionId);if(locator.runId&&locator.attemptId)query.set('attemptId',locator.attemptId);if(events)query.set('after','0');
 return (locator.runId?'/agent-runs/'+locator.runId:'/agent-attempts/'+locator.attemptId)+(events?'/events':'')+(query.size?'?'+query:'');
}
export function assertLocatedRun(run:AgentRunView,locator:DebugLocator){
 if(!run||!id.test(run.id)||!id.test(run.sessionId)||locator.traceId&&run.traceId!==locator.traceId||locator.runId&&run.id!==locator.runId||locator.sessionId&&run.sessionId!==locator.sessionId||locator.attemptId&&run.attemptId!==locator.attemptId)throw new Error('运行定位响应与请求不一致');
 return run;
}
export function debugError(cause:unknown){
 if(cause instanceof ApiError&&cause.code==='RUN_LOCATOR_NOT_CAPTURED')return '该运行尚未采集定位索引，请补充 Session ID 后查看。';
 if(cause instanceof ApiError&&cause.code==='RUN_LOCATOR_AMBIGUOUS')return '定位结果不唯一，请同时填写 Trace ID 和 Session ID。';
 if(cause instanceof ApiError&&[502,503,504].includes(cause.status))return serviceUnavailable;
 if(cause instanceof Error&&cause.name==='TimeoutError')return '读取执行记录超时，请重试。';
 return errorText(cause);
}
export function projectedDebugEvents(items:AgentEvent[],runId:string):Event[]{
 if(items.some(item=>item.runId!==runId))throw new Error('运行事件包含其他 Run，未展示越界记录');
 return items.map(item => {
  let payload = item.payload;
  if (payload?.debugDetails !== undefined) {
   const {debugDetails, ...summary} = payload;
   const details = payload.run_id === runId && !['redacted','not_captured'].includes(item.completeness)
    ? readDebugDetails(item.eventType, debugDetails) : undefined;
   payload = details ? {...summary, debugDetails:details} : summary;
  }
  return {...item, id:item.eventId, seq:item.eventSequence ?? item.sourceSeq,
   type:item.eventType, occurredAt:item.occurredAt, payload};
 });
}
export async function readDebugSessionRuns(sessionId:string,signal?:AbortSignal){
 const locator={runId:'',attemptId:'',sessionId};
 const {items}=await api<{items:AgentRunView[]}>(debugLocatorPath(locator),{signal,cache:'no-store'});
 return items.map(item=>assertLocatedRun(item,locator));
}
export async function readDebugData(locator:DebugLocator,signal?:AbortSignal,onProgress?:(data:DebugData)=>void):Promise<DebugData>{
 if(locator.experienceId){
  if(!id.test(locator.experienceId)||!locator.sessionId||!id.test(locator.sessionId))throw new Error('体验预览定位需要有效的体验标识和 Session ID');
  debugLocatorPath(locator);const path='/studio/experiences/'+encodeURIComponent(locator.experienceId)+'/preview/sessions/'+encodeURIComponent(locator.sessionId);
  const session=await api<ExperiencePreviewSessionResponse>(path,{signal});if(session.sessionId!==locator.sessionId)throw new Error('体验预览会话响应不一致');
  const sessionRuns=session.runs.map(run=>assertLocatedRun(run,{runId:'',attemptId:'',sessionId:locator.sessionId}));
  const explicit=locator.traceId||locator.runId||locator.attemptId;
  const matches=explicit?sessionRuns.filter(run=>(!locator.traceId||run.traceId===locator.traceId)&&(!locator.runId||run.id===locator.runId)&&(!locator.attemptId||run.attemptId===locator.attemptId)):sessionRuns.slice(-1);
  if(matches.length!==1)throw new Error(matches.length?'体验运行定位结果不唯一':'当前体验会话没有匹配的执行记录');
  const run=matches[0];
  if(!signal?.aborted)onProgress?.({run,sessionRuns,events:[],evidence:null,issues:[],pending:'steps'});
  const evidence=await api<Evidence>(path+'/evidence',{signal});if(evidence.session.id!==run.sessionId)throw new Error('体验证据与已定位运行不一致');
  return {run,sessionRuns,evidence,events:runEvents(evidence.runtimeEvents,run.id),issues:[]};
 }
 const path=debugLocatorPath(locator);
 let sessionRuns:AgentRunView[]|undefined;
 let run:AgentRunView;
 if(!locator.traceId&&!locator.runId&&!locator.attemptId){
  sessionRuns=await readDebugSessionRuns(locator.sessionId,signal);
  if(!sessionRuns.length)throw new Error('这个会话还没有执行记录');
  run=sessionRuns[sessionRuns.length-1];
 }else{
  const resolved=await api<AgentRunDetailResponse>(path,{signal});run=assertLocatedRun(resolved.run,locator);
 }
 const selected={...locator,runId:run.id,sessionId:run.sessionId};
 const turn = {run,sessionRuns,evidence:null,issues:[]};
 if (!signal?.aborted) onProgress?.({...turn,events:[],pending:'steps'});
 const readEvents = async () => {
  const value = await api<AgentRunEventsResponse>(debugLocatorPath(selected,true)+'&debugDetails=1',{signal,cache:'no-store'});
  assertLocatedRun(value.run,selected);
  return projectedDebugEvents(value.items,run.id);
 };
 const readEvidence = async () => {
  const value = await evidenceApi<Evidence>('/sessions/'+encodeURIComponent(run.sessionId)+'/evidence','GET',undefined,undefined,signal);
  if (value.session.id !== run.sessionId) throw new Error('证据会话与已定位运行不一致');
  return value;
 };
 // Current turns already identify their agent. Legacy turns can still resolve it from the scoped session.
 const issues:string[] = [];
 let events:Event[] | undefined;
 try {
  events = await readEvents();
  if (run.agentId) return {...turn,events};
  if (!signal?.aborted) onProgress?.({...turn,events,pending:'evidence'});
 } catch (cause) {
  if (signal?.aborted || (cause instanceof ApiError && [401,403,404].includes(cause.status))) throw cause;
  issues.push('事件读取失败：'+debugError(cause));
 }
 try {
  const evidence = await readEvidence();
  return {run,sessionRuns,events:events ?? runEvents(evidence.runtimeEvents,run.id),evidence,issues};
 } catch (cause) {
  if (signal?.aborted) throw cause;
  issues.push('会话信息读取失败：'+debugError(cause));
  return {...turn,events:events ?? [],issues};
 }
}
