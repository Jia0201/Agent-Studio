import type {Event} from './api';
export const eventType=(event:Event)=>event.type??event.eventType??'未采集';
export const eventText=(event:Event)=>event.content??String(event.payload?.text??event.payload?.output??'');
export const timestamp=(event?:Event)=>{const value=event?.createdAt??event?.occurredAt;if(value===undefined)return undefined;const time=typeof value==='number'?value:Date.parse(value);return Number.isFinite(time)?time:undefined;};
export function mergeEvents(previous:Event[],next:Event[]):Event[]{
 const map=new Map(previous.map(event=>[String(event.seq),event]));for(const event of next)map.set(String(event.seq),{...event,seq:String(event.seq)});
 return [...map.values()].sort((a,b)=>BigInt(a.seq)<BigInt(b.seq)?-1:BigInt(a.seq)>BigInt(b.seq)?1:0);
}
export function runEvents(events:Event[],runId:string){
 const start=events.findIndex(event=>eventType(event)==='session.run_started' && event.payload?.run_id===runId);
 if(start<0)return [];
 const next=events.findIndex((event,index)=>index>start&&eventType(event)==='session.run_started');
 return events.slice(start,next<0?undefined:next);
}
export type TraceNode={id:string;label:string;kind:string;start?:number;end?:number;events:Event[];parentId?:string;callId?:string};
const object=(value:unknown):Record<string,unknown>=>value!==null&&typeof value==='object'&&!Array.isArray(value)?value as Record<string,unknown>:{};
const text=(value:unknown)=>typeof value==='string'&&value?value:undefined;
/** createdAt is a persistence timestamp. Only captured occurrence timestamps drive execution timelines. */
export function executionTimestamp(event?:Event){
 const capture=object(event?.payload?.capture);if(capture.timing==='recorded_only'||capture.timing==='not_captured')return undefined;
 const value=event?.payload?.occurred_at??event?.occurred_at??event?.occurredAt;
 if(typeof value!=='string'&&typeof value!=='number')return undefined;
 const time=typeof value==='number'?value:Date.parse(value);return Number.isFinite(time)?time:undefined;
}
const modelRequestId = (event: Event) =>
 text(event.payload?.request_id) ?? text(object(event.payload?.frameworkEvent).request_id);
const modelEvents = new Set(['span.model_request_start','span.model_request_end','model.call.started','model.call.completed']);
function callIdentifier(event: Event) {
 const payload=event.payload??{},framework=object(payload.frameworkEvent),type=eventType(event);
 const explicit=text(event.spanId)??text(payload.callId);
 // A reply can contain multiple requests. A request ID pairs evidence only, never a parent span.
 if(explicit || (modelEvents.has(type) && modelRequestId(event))) return explicit;
 return text(framework.reply_id)??text(payload.reply_id)??(type==='agent.tool_use'||type==='agent.tool_result'||type.startsWith('tool.operation.')?text(payload.toolCallId)??text(payload.tool_use_id)??text(framework.tool_call_id)??text(payload.id):undefined);
}
function modelPairKey(event: Event, call?: string) {
 const id = call ?? modelRequestId(event);
 if (!id?.trim()) return undefined;
 return JSON.stringify([text(event.payload?.officialSessionId), event.runId ?? text(event.payload?.run_id),
  call ? 'call' : 'request', id]);
}
export function traceNodes(events:Event[]):TraceNode[]{
 const nodes:TraceNode[]=[],pending=new Map<string,TraceNode>();
 const pendingModels=new Map<string,TraceNode|null>();
 const add=(event:Event,kind:string,label:string,id:string,start=false)=>{
  const payload=event.payload??{},framework=object(payload.frameworkEvent);
  const parentId=event.parentSpanId??text(payload.parentCallId)??text(payload.parent_call_id)??text(framework.parent_span_id);
  const node:TraceNode={id,label,kind,events:[event],...(callIdentifier(event)?{callId:callIdentifier(event)}:{}),...(parentId?{parentId}:{}),...(start?{start:executionTimestamp(event)}:{})};nodes.push(node);return node;
 };
 for(const event of events){const type=eventType(event),payload=event.payload??{},framework=object(payload.frameworkEvent);
  const call=callIdentifier(event);
  if(type==='session.run_started'||type==='run.started'){const rootId=text(payload.run_id)??event.runId??String(event.id);add(event,'agent','运行入口',rootId,true);}
  else if(type==='agent.tool_use'||type==='tool.operation.arguments_ready'||type==='tool.operation.started'){
   const id=call??'tool:'+event.id;const node=add(event,'tool',text(payload.toolName)??text(payload.name)??text(framework.tool_call_name)??text(framework.name)??'工具记录',id,type==='tool.operation.started'&&object(payload.capture).executionStart!=='not_captured');if(call)pending.set('tool:'+call,node);
  }else if(type==='agent.tool_result'||/^tool\.operation\.(succeeded|failed|completed)$/.test(type)){
   const node=call?pending.get('tool:'+call):undefined;if(node){node.end=executionTimestamp(event);node.events.push(event);pending.delete('tool:'+call);}else add(event,'tool','工具结果（缺少开始记录）','tool-result:'+event.id);
  }else if(type==='span.model_request_start'||type==='model.call.started'){
   const node=add(event,'model','模型调用',call??'model:'+event.id,true);
   const key=modelPairKey(event,call);
   if(key) pendingModels.set(key,pendingModels.has(key)?null:node);
  }else if(type==='span.model_request_end'||type==='model.call.completed'){
   const key=modelPairKey(event,call);
   const node=key?pendingModels.get(key):undefined;
   if(key && node){
    node.end=executionTimestamp(event);
    node.events.push(event);
    pendingModels.delete(key);
   }else add(event,'model','模型响应（缺少请求记录）','model-response:'+event.id);
  }else if(type==='span.agent.start'||type==='agent.instance.started'){
   const id=call??event.instanceId??'agent:'+event.id;const node=add(event,'agent',text(framework.name)??text(payload.memberKey)??'Agent 记录',id,true);if(call)pending.set('agent:'+call,node);
  }else if(type==='span.agent.end'||type==='agent.instance.completed'){
   const node=call?pending.get('agent:'+call):undefined;if(node){node.end=executionTimestamp(event);node.events.push(event);pending.delete('agent:'+call);}else add(event,'agent','Agent 输出（缺少开始记录）','agent-result:'+event.id);
  }else if(type==='agent.message'||type==='agent.child_message'||type==='agent.output.completed')add(event,'output','回复输出','output:'+event.id);
  else if(['session.status_idle','session.error','session.interrupted','run.succeeded','run.failed','run.cancelled','run.timed_out'].includes(type)){
   if(type==='session.interrupted'&&payload.status!=='interrupted')continue;if(text(payload.source)||text(payload.member_instance_id)||text(payload.memberInstanceId)||text(framework.source)||text(framework.member_instance_id))continue;const root=nodes.find(node=>node.kind==='agent'&&(!event.runId||node.id===event.runId));if(root){root.end=executionTimestamp(event);root.events.push(event);}
  }
 }
 return nodes;
}
