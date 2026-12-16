import type {AgentRunDetailResponse,AgentRunEventsResponse,AgentRunView} from '@agent-studio/contracts/legacy/agent/executions';
import type {AgentEvent} from '@agent-studio/contracts/legacy/agent';
import type {ExperiencePreviewSessionResponse} from '@agent-studio/contracts/experience-applications';
import {api as evidenceApi,type Evidence,type Event} from '@/entries/java/api';
import {runEvents} from '@/entries/java/evidence';
import {api,ApiError,errorText} from '@/shared/api/client';

export type DebugLocator={runId:string;attemptId:string;sessionId:string;experienceId?:string};
export type DebugData={run:AgentRunView;events:Event[];evidence:Evidence|null;issues:string[]};
const id=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export function debugLocatorPath(locator:DebugLocator,events=false){
 if(!locator.runId&&!locator.attemptId)throw new Error('请填写 Run ID 或 Attempt ID');
 for(const value of [locator.runId,locator.attemptId,locator.sessionId])if(value&&!id.test(value))throw new Error('运行、执行尝试与会话标识须为有效 UUID');
 const query=new URLSearchParams();if(locator.sessionId)query.set('sessionId',locator.sessionId);if(locator.runId&&locator.attemptId)query.set('attemptId',locator.attemptId);if(events)query.set('after','0');
 return (locator.runId?'/agent-runs/'+locator.runId:'/agent-attempts/'+locator.attemptId)+(events?'/events':'')+(query.size?'?'+query:'');
}
export function assertLocatedRun(run:AgentRunView,locator:DebugLocator){
 if(!run||!id.test(run.id)||!id.test(run.sessionId)||locator.runId&&run.id!==locator.runId||locator.sessionId&&run.sessionId!==locator.sessionId||locator.attemptId&&run.attemptId!==locator.attemptId)throw new Error('运行定位响应与请求不一致，未读取其他会话代替');
 return run;
}
export function debugError(cause:unknown){
 if(cause instanceof ApiError&&cause.code==='RUN_LOCATOR_NOT_CAPTURED')return '该运行尚未采集定位索引，请补充 Session ID 后查看。';
 if(cause instanceof ApiError&&cause.code==='RUN_LOCATOR_AMBIGUOUS')return '定位结果不唯一，请同时填写 Run ID、Attempt ID 或 Session ID 缩小范围。';
 return errorText(cause);
}
export function projectedDebugEvents(items:AgentEvent[],runId:string):Event[]{
 if(items.some(item=>item.runId!==runId))throw new Error('运行事件包含其他 Run，未展示越界记录');
 return items.map(item=>({...item,id:item.eventId,seq:item.eventSequence??item.sourceSeq,type:item.eventType,occurredAt:item.occurredAt,runId:item.runId,spanId:item.spanId,parentSpanId:item.parentSpanId,instanceId:item.instanceId,payload:item.payload}));
}
export async function readDebugData(locator:DebugLocator,signal?:AbortSignal):Promise<DebugData>{
 if(locator.experienceId){
  if(!id.test(locator.experienceId)||!locator.sessionId||!id.test(locator.sessionId))throw new Error('体验预览定位需要有效的体验标识和 Session ID');
  debugLocatorPath(locator);const path='/studio/experiences/'+encodeURIComponent(locator.experienceId)+'/preview/sessions/'+encodeURIComponent(locator.sessionId);
  const session=await api<ExperiencePreviewSessionResponse>(path,{signal});if(session.sessionId!==locator.sessionId)throw new Error('体验预览会话响应不一致');
  const matches=session.runs.filter(run=>(!locator.runId||run.id===locator.runId)&&(!locator.attemptId||run.attemptId===locator.attemptId));if(matches.length!==1)throw new Error(matches.length?'体验运行定位结果不唯一':'当前体验会话没有对应的运行或执行尝试');
  const run=assertLocatedRun(matches[0],locator),evidence=await api<Evidence>(path+'/evidence',{signal});if(evidence.session.id!==run.sessionId)throw new Error('体验证据与已定位运行不一致');
  return {run,evidence,events:runEvents(evidence.runtimeEvents,run.id),issues:[]};
 }
 const resolved=await api<AgentRunDetailResponse>(debugLocatorPath(locator),{signal});const run=assertLocatedRun(resolved.run,locator);
 const selected={...locator,runId:run.id,sessionId:run.sessionId};
 const [projection,evidence]=await Promise.allSettled([
  api<AgentRunEventsResponse>(debugLocatorPath(selected,true),{signal}).then(value=>{assertLocatedRun(value.run,selected);return projectedDebugEvents(value.items,run.id);}),
  evidenceApi<Evidence>('/sessions/'+encodeURIComponent(run.sessionId)+'/evidence','GET',undefined,undefined,signal).then(value=>{if(value.session.id!==run.sessionId)throw new Error('证据会话与已定位运行不一致');return value;}),
 ]);
 const issues:string[]=[];if(projection.status==='rejected')issues.push('事件读取失败：'+debugError(projection.reason));if(evidence.status==='rejected')issues.push('配置和原始证据读取失败：'+debugError(evidence.reason));
 return {run,events:projection.status==='fulfilled'?projection.value:evidence.status==='fulfilled'?runEvents(evidence.value.runtimeEvents,run.id):[],evidence:evidence.status==='fulfilled'?evidence.value:null,issues};
}
