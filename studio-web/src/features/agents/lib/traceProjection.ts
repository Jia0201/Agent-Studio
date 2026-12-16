import type {AgentEvent} from '@agent-studio/contracts/legacy/agent';

export type TraceCall={id:string;sourceId?:string;parentId?:string;member:string;kind:'agent'|'model'|'tool'|'output';label:string;start?:number;end?:number;status:string;events:AgentEvent[];text:string;depth:number;causalLinks:string[]};
const obj=(value:unknown):Record<string,unknown>=>value&&typeof value==='object'&&!Array.isArray(value)?value as Record<string,unknown>:{};
const str=(value:unknown)=>typeof value==='string'?value:undefined;
const time=(value:string)=>{const n=Date.parse(value);return Number.isFinite(n)?n:undefined;};
const executionTime=(event:AgentEvent)=>['recorded_only','not_captured'].includes(String(obj(event.payload.capture).timing))?undefined:time(event.occurredAt);

/** Presentation only: does not invent parentage, durations or missing events. */
export function projectTrace(source:AgentEvent[]){
  const events=[...new Map(source.map(event=>[event.eventId,event])).values()].sort((a,b)=>{
    const x=BigInt(a.eventSequence??a.sourceSeq),y=BigInt(b.eventSequence??b.sourceSeq);return x<y?-1:x>y?1:0;
  });
  const calls=new Map<string,TraceCall>(),aliases=new Map<string,string|null>();
  for(const event of events){
    const f=obj(event.payload.frameworkEvent),member=str(event.payload.memberKey)??'未采集',type=event.eventType;
    let kind:TraceCall['kind']|undefined,id:string|undefined;
    if(type.startsWith('agent.instance.')){kind='agent';id=`agent:${event.instanceId??'missing'}:${str(f.reply_id)??event.eventId}`;}
    else if(type.startsWith('model.call.')){kind='model';id=event.spanId?`model:${event.spanId}`:`uncaptured:${event.eventId}`;}
    else if(type.startsWith('tool.operation.')){kind='tool';id=`tool:${event.spanId??`${event.instanceId??'missing'}:${str(f.tool_call_id)??event.eventId}`}`;}
    else if(type==='agent.output.delta'){
      kind='output';id=`output:${member}:${str(event.payload.outputGroup)??`${str(f.reply_id)??event.instanceId??event.eventId}:${event.spanId??'uncollected'}`}`;
    }
    if(!kind||!id)continue;
    let call=calls.get(id);
    if(!call){
      const parentId=kind==='output'?event.spanId:kind==='agent'?event.parentSpanId:event.parentSpanId??event.instanceId;
      call={id,sourceId:kind==='agent'?event.instanceId:event.spanId,parentId:parentId??undefined,member,kind,
        label:kind==='agent'?str(f.name)??member:kind==='model'?str(f.model_name)??'模型调用':kind==='tool'?str(f.tool_call_name)??str(f.name)??str(f.tool_name)??'工具调用':'回复输出',
        status:'未采集',events:[],text:'',depth:0,causalLinks:event.causalLinks??[]};calls.set(id,call);
      // Old records can reuse instance IDs. Never collapse distinct reply IDs.
      if(call.sourceId){if(!aliases.has(call.sourceId))aliases.set(call.sourceId,id);else if(aliases.get(call.sourceId)!==id)aliases.set(call.sourceId,null);}
    }
    call.events.push(event);
    if(type==='tool.operation.arguments_ready')call.status='参数就绪，执行未采集';
    if(type.endsWith('.started')){call.start=obj(event.payload.capture).executionStart==='not_captured'?undefined:executionTime(event);call.status='运行中';}
    if(/\.(completed|succeeded|failed|interrupted)$/.test(type)){call.end=executionTime(event);call.status=/failed|interrupted/.test(type)?'失败':'已完成';}
    if(kind==='output'){call.text+=str(f.delta)??'';call.start??=executionTime(event);call.end=executionTime(event);call.status='流式输出';}
  }
  for(const call of calls.values()){
    const parent=call.parentId?aliases.get(call.parentId):undefined;
    call.parentId=typeof parent==='string'&&parent!==call.id?parent:undefined;
    if(call.kind==='output'){
      const first=call.events[0],reply=str(obj(first.payload.frameworkEvent).reply_id);
      const terminal=events.find(event=>event.instanceId===first.instanceId&&reply&&str(obj(event.payload.frameworkEvent).reply_id)===reply&&/^agent.instance.(completed|failed|interrupted)$/.test(event.eventType));
      if(terminal)call.status=terminal.eventType.endsWith('.completed')?'已完成':'中断';
    }
    if(call.kind!=='output')call.events=events.filter(event=>call.events.includes(event)||(call.kind==='model'&&event.spanId===call.sourceId&&event.eventType==='context.snapshot.created'));
  }
  const ordered:TraceCall[]=[],seen=new Set<string>();
  const visit=(call:TraceCall,depth:number)=>{if(seen.has(call.id))return;seen.add(call.id);call.depth=depth;ordered.push(call);for(const child of calls.values())if(child.parentId===call.id)visit(child,depth+1);};
  for(const call of calls.values())if(!call.parentId)visit(call,0);
  for(const call of calls.values())visit(call,0);
  return {calls:ordered,events};
}
