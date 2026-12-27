// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { BrowserRouter, useLocation, useNavigate } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { readStudioLocation } from '@/router/navigation';
import { ObservationWorkspace } from '../ObservationWorkspace';
import { afterEach, beforeEach, describe, it, expect, vi } from 'vitest';
import { OfficialDebug } from '@/features/records/OfficialDebug';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';

const runId='11111111-1111-4111-8111-111111111111', sessionId='22222222-2222-4222-8222-222222222222',
  attemptId='33333333-3333-4333-8333-333333333333', agentId='44444444-4444-4444-8444-444444444444',
  secondRun='55555555-5555-4555-8555-555555555555', traceId='1'.repeat(32), secondTrace='2'.repeat(32), otherTrace='5'.repeat(32);
const startedAt='2026-11-01T00:00:00Z';
const run:AgentRunView = {
  id:runId,sessionId,traceId,agentId,attemptId,applicationVersionId:agentId,status:'unknown',input:'old uncollected input',
  result:{text:'第一轮回复'},errorCode:null,safeMessage:null,lastSequence:'3',createdAt:startedAt,
  capture:{attempt:'captured',input:'not_captured',startedAt:'not_captured',endedAt:'not_captured'},
};
const second:AgentRunView = {
  ...run,id:secondRun,traceId:secondTrace,status:'succeeded',input:'第二轮提问',result:{text:'第二轮回复'},
  capture:{attempt:'captured',input:'captured',startedAt:'not_captured',endedAt:'not_captured'},
};
const payload={capture:{timing:'recorded_only'},frameworkEvent:{reply_id:'real-call',model_name:'fixture-model'}};
function events(id:string) {
  const partial = {schemaVersion:'agent-event/0.1.0',runId:id,sourceId:'runtime',occurredAt:startedAt,completeness:'partial'};
  return [
    {...partial,eventId:'1',eventType:'run.started',sourceEventId:'1',sourceSeq:'1',eventSequence:'1',payload:{run_id:id}},
    {...partial,eventId:'2',eventType:'model.call.started',sourceEventId:'2',sourceSeq:'2',eventSequence:'2',spanId:agentId,parentSpanId:id,payload},
    {...partial,eventId:'3',eventType:'model.call.completed',sourceEventId:'3',sourceSeq:'3',eventSequence:'3',spanId:agentId,parentSpanId:id,payload:{...payload,response:null}},
  ];
}

let root:Root,host:HTMLDivElement;
beforeEach(()=>{
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  history.replaceState(null,'','/observability/debug?attempt='+attemptId);
  host=document.createElement('div');document.body.append(host);root=createRoot(host);
});
afterEach(async()=>{await act(async()=>root.unmount());host.remove();vi.unstubAllGlobals();});
async function flush(action?:()=>void){await act(async()=>{action?.();await new Promise(resolve=>setTimeout(resolve,24));});}
const button=(label:string)=>[...host.querySelectorAll('button')].find(item=>item.textContent?.trim()===label)!;
async function fill(value:string){
  const input=host.querySelector('input[aria-label="搜索调试对话"]') as HTMLInputElement;
  await flush(()=>{
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(input,value);
    input.dispatchEvent(new Event('input',{bubbles:true}));
  });
}
function response(input:RequestInfo|URL){
  const path=String(input);
  if(path.includes(otherTrace))return Response.json({code:'RUN_LOCATOR_NOT_CAPTURED'},{status:404});
  if(path.includes('/agent-debug/sessions'))return Response.json({
    items:[{sessionId,agentId,title:'测试调试对话',createdAt:startedAt,updatedAt:startedAt,lastRunId:secondRun,traceId:secondTrace,canDelete:true}],
    page:1,pageSize:12,total:1,
  });
  if(path.includes('/agent-sessions/'))return Response.json({items:[run,second]});
  if(path.startsWith('/v2/'))return Response.json({
    session:{id:sessionId,agentId},configuration:{id:agentId,revision:'1',definition:{name:'fixed configuration'}},runtimeEvents:[],officialEvents:[],
  });
  const selected=path.includes(secondRun)||path.includes(secondTrace)?second:run;
  return Response.json(path.includes('/events')?{items:events(selected.id),nextCursor:'3',run:selected}:{run:selected});
}
function mount() {
  const navigate=(href:string)=>{history.replaceState(null,'',href);render();};
  const render=()=>root.render(createElement(OfficialDebug,{embedded:true,onHref:navigate,searchParams:new URLSearchParams(location.search)}));
  return flush(render);
}

function RoutedObservation() {
  const route = useLocation();
  const navigate = useNavigate();
  return <ObservationWorkspace active location={readStudioLocation(route.pathname, route.search)}
    onHref={href=>void navigate(href)} records={()=>null}/>;
}

async function openWorkbench() {
  history.replaceState(null,'','/observability/debug');
  const client = new QueryClient({defaultOptions:{queries:{retry:false}}});
  await flush(()=>root.render(<QueryClientProvider client={client}>
    <BrowserRouter><RoutedObservation/></BrowserRouter>
  </QueryClientProvider>));
  await flush();
}

describe('Debug conversations, graph and evidence',()=>{
  it('opens a builder receipt, changes rounds locally and returns to the original draft', async () => {
    const records = [{step:'accepted',at:startedAt},{step:'validated',at:'2026-11-01T00:00:04Z'}];
    const turns = [
      {runId,traceId,input:'请创建客服助手',reply:'需要接入哪些资源？',state:'answered',records,agentSteps:[]},
      {runId:secondRun,traceId:secondTrace,input:'先查一下可用技能',reply:'有三项可用技能',records,
        state:'rejected',summary:['待确认 · 技能 → 1 项'],
        agentSteps:[
          {step:'agent',kind:'model_start',seq:'15',iteration:1,at:startedAt},
          {step:'agent',kind:'model_end',seq:'16',at:'2026-11-01T00:00:01Z'},
          {step:'agent',kind:'tool_start',seq:'17',tool:'studio_list_skills',at:'2026-11-01T00:00:02Z'},
          {step:'agent',kind:'tool_end',seq:'18',tool:'studio_list_skills',at:'2026-11-01T00:00:03Z'},
        ]},
    ];
    const fetch=vi.fn(async (input:RequestInfo|URL)=>{
      if(String(input).includes('/agent-debug/sessions'))return Response.json({
        items:[{sessionId,agentId:'studio-internal-builder-v2',title:'客服助手',createdAt:startedAt,updatedAt:startedAt,
          lastRunId:secondRun,traceId:secondTrace,canDelete:false,deleteBlockedReason:'BUILDER_SESSION_READ_ONLY'}],page:1,pageSize:12,total:1,
      });
      if(String(input)==='/api/agent-builder/sessions/'+sessionId+'/debug')return Response.json({id:sessionId,turns});
      throw new Error('unexpected API');
    });
    vi.stubGlobal('fetch',fetch);
    history.replaceState(null,'','/observability/debug');
    await mount();
    await flush();
    await flush(()=>host.querySelector<HTMLButtonElement>('.od-conversation__open')!.click());
    await flush();
    expect(location.search).toContain('builder=1');
    expect(host.textContent).toContain('先查一下可用技能');
    expect(host.textContent).toContain('有三项可用技能');
    expect(host.textContent).toContain('studio_list_skills');
    expect(host.textContent).toContain('已拒绝 · 技能 → 1 项');
    await flush(()=>button('studio_list_skills').click());
    expect(host.querySelector('.od-call')?.textContent).toContain('已返回');
    await flush(()=>button('第 1 轮').click());
    expect(host.textContent).toContain('需要接入哪些资源？');
    expect(host.textContent).not.toContain('studio_list_skills');
    expect(host.textContent).not.toContain('草稿变更');
    expect(fetch).toHaveBeenCalledTimes(2);
    await flush(()=>button('原会话').click());
    expect(location.pathname + location.search).toBe('/home?builder=' + sessionId);
  });
  it('loads each committed browser route after a search edit and repeated round changes',async()=>{
    const fetch=vi.fn(async(input:RequestInfo|URL)=>response(input));
    vi.stubGlobal('fetch',fetch);
    await openWorkbench();
    await fill(sessionId);
    await flush(()=>button('定位').click());
    expect(location.search).toBe('?session='+sessionId);
    expect(fetch.mock.calls.map(([url])=>String(url))).toContain('/api/agent-sessions/'+sessionId+'/runs');
    expect(host.textContent).toContain('第二轮回复');
    for(const [round, trace, answer] of [[1,traceId,'第一轮回复'],[2,secondTrace,'第二轮回复'],[1,traceId,'第一轮回复']] as const) {
      await flush(()=>button('第 '+round+' 轮').click());
      expect(location.search).toContain('trace='+trace);
      expect(button('第 '+round+' 轮')?.getAttribute('aria-pressed')).toBe('true');
      expect(host.textContent).toContain(answer);
      expect(host.textContent).not.toContain('正在读取执行证据');
    }
  });
  it('switches rounds without fetching a second copy of the session or displaying configuration',async()=>{
    const fetch=vi.fn(async(input:RequestInfo|URL)=>response(input));
    vi.stubGlobal('fetch',fetch);
    await openWorkbench();
    await flush(()=>(host.querySelector('.od-conversation__open') as HTMLButtonElement).click());
    expect(host.textContent).toContain('第二轮回复');
    expect(host.querySelector('.od-call')).not.toBeNull();
    await flush(()=>button('第 1 轮').click());
    expect(host.textContent).toContain('第一轮回复');
    expect(host.textContent).not.toContain('第二轮回复');
    expect(host.textContent).not.toContain('fixed configuration');
    expect(fetch.mock.calls.some(([url])=>String(url).endsWith('/evidence'))).toBe(false);
  });
  it('can switch away from a pending round and ignores its late response',async()=>{
    let release!: ()=>void;
    const pending = new Promise<void>(resolve=>{release=resolve;});
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>{
      if(String(input).includes('/agent-traces/'+traceId))await pending;
      return response(input);
    }));
    await openWorkbench();
    await flush(()=>(host.querySelector('.od-conversation__open') as HTMLButtonElement).click());
    await flush(()=>button('第 1 轮').click());
    expect(host.textContent).toContain('正在读取执行证据');
    expect(host.textContent).not.toContain('第二轮回复');
    await flush(()=>button('第 2 轮').click());
    await flush(release);
    expect(host.textContent).toContain('第二轮回复');
    expect(host.textContent).not.toContain('第一轮回复');
    expect(button('第 2 轮').getAttribute('aria-pressed')).toBe('true');
  });
  it('retries a failed session without changing route or refreshing the page',async()=>{
    let failed=false;
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>{
      if(!failed && String(input).includes('/agent-sessions/')){
        failed=true;
        return Response.json({code:'OFFICIAL_RUNTIME_HTTP_502'},{status:502});
      }
      return response(input);
    }));
    await openWorkbench();
    await flush(()=>(host.querySelector('.od-conversation__open') as HTMLButtonElement).click());
    expect(host.querySelector('.od-placeholder .studio-query-error [role=alert]')?.textContent)
      .toBe('服务暂时不可用，请稍后再试～');
    await flush(()=>button('重试').click());
    expect(location.search).toBe('?session='+sessionId);
    expect(host.textContent).toContain('第二轮回复');
    expect(host.querySelector('[role=alert]')).toBeNull();
  });
  it('isolates turns and steps across repeated session changes with a slow event response',async()=>{
    const otherSession='66666666-6666-4666-8666-666666666666';
    const other={...second,id:'77777777-7777-4777-8777-777777777777',sessionId:otherSession,
      traceId:'3'.repeat(32),input:'独立会话提问',result:{text:'独立会话回复'}};
    let release!: ()=>void;
    const pending=new Promise<void>(resolve=>{release=resolve;});
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>{
      const path=String(input);
      if(path.includes('/agent-debug/sessions')) {
        const page=await response(input).json();
        const item={...page.items[0],sessionId:otherSession,title:'另一个对话',lastRunId:other.id,traceId:other.traceId};
        return Response.json({...page,items:[...page.items,item],total:2});
      }
      if(path.includes('/agent-sessions/'+otherSession))return Response.json({items:[other]});
      if(path.includes('/agent-runs/'+other.id+'/events')){
        await pending;
        return Response.json({items:events(other.id),run:other});
      }
      if(path.startsWith('/v2/')&&path.includes(otherSession)){
        const evidence=await response(input).json();
        return Response.json({...evidence,session:{id:otherSession,agentId}});
      }
      return response(input);
    }));
    await openWorkbench();
    const [firstChat,otherChat]=host.querySelectorAll<HTMLButtonElement>('.od-conversation__open');
    await flush(()=>firstChat.click());
    await flush(()=>button('第 1 轮').click());
    await flush(()=>otherChat.click());
    expect(host.textContent).toContain('独立会话回复');
    expect(host.textContent).toContain('正在读取处理步骤');
    expect(host.textContent).not.toContain('第一轮回复');
    expect(button('第 2 轮')).toBeUndefined();
    await flush(()=>firstChat.click());
    await flush(release);
    expect(host.textContent).toContain('第二轮回复');
    expect(host.textContent).not.toContain('独立会话回复');
    await flush(()=>otherChat.click());
    expect(host.textContent).toContain('独立会话回复');
    expect(host.textContent).not.toContain('正在读取处理步骤');
    expect(host.querySelector('.od-call')).not.toBeNull();
  });
  it('opens a conversation on its latest round and switches the whole graph to an older round',async()=>{
    history.replaceState(null,'','/observability/debug');
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>response(input)));
    const writeText=vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator,'clipboard',{configurable:true,value:{writeText}});
    await mount();
    await flush();
    expect(host.querySelectorAll('.od-graph-node')).toHaveLength(0);
    expect(vi.mocked(fetch).mock.calls.map(([url]) => String(url))).toEqual([expect.stringContaining('/agent-debug/sessions')]);
    await flush(()=>(host.querySelector('.od-conversation__open') as HTMLButtonElement).click());
    expect(host.querySelectorAll('.od-graph-node')).toHaveLength(2);
    expect(button('第 2 轮').getAttribute('aria-pressed')).toBe('true');
    expect(host.textContent).toContain('第二轮提问');
    expect(host.textContent).toContain('第二轮回复');
    expect(host.textContent).toContain(agentId);
    await flush(()=>button('第 1 轮').click());
    expect(button('第 1 轮').getAttribute('aria-pressed')).toBe('true');
    expect(host.textContent).toContain('第一轮回复');
    expect(host.textContent).not.toContain('第二轮回复');
    await flush(()=>(host.querySelector('.od-conversation .od-copy') as HTMLButtonElement).click());
    expect(writeText).toHaveBeenCalledWith(traceId);
    Reflect.deleteProperty(navigator,'clipboard');
  });
  it('opens a legacy Attempt-only link and preserves unknown timing and input capture',async()=>{
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>response(input)));
    await mount();
    expect(host.textContent).toContain(sessionId);
    expect(host.textContent).toContain(traceId);
    expect(host.textContent).toContain('结果未知');
    expect(host.querySelector('.od-run-summary')?.textContent).not.toContain('总耗时');
    expect(host.textContent).not.toContain('old uncollected input');
  });
  it('keeps the agent graph visible, opens calls only below it and retains a captured null result',async()=>{
    const fetch=vi.fn(async(input:RequestInfo|URL)=>response(input));
    vi.stubGlobal('fetch',fetch);
    await mount();
    const count=fetch.mock.calls.length;
    expect([...host.querySelectorAll('.od-graph-node strong')].map(el=>el.textContent)).toEqual(['主智能体','最终回复']);
    expect(host.querySelectorAll('.od-graph-scroll')).toHaveLength(1);
    expect(host.querySelector('.od-graph')?.closest('[hidden],details')).toBeNull();
    expect(host.querySelectorAll('.od-edge')).toHaveLength(1);
    await flush(()=>button('最终回复').click());
    expect(host.querySelector('.od-call')).toBeNull();
    await flush(()=>button('主智能体').click());
    expect(location.search).toContain('call=');
    expect(fetch).toHaveBeenCalledTimes(count);
    expect(host.textContent).toContain('fixture-model');
    expect(host.textContent).toContain('仅落库时间');
    expect(host.querySelectorAll('.od-snapshot')).toHaveLength(1);
    expect(host.querySelector('.od-snapshot pre')?.textContent).toBe('null');
    expect(host.querySelectorAll('.od-raw-toggle')).toHaveLength(1);
    await flush(()=>button('原始事件').click());
    expect(host.querySelector('.od-raw')?.textContent).toContain('model.call.completed');
    expect(host.querySelector('.od-raw')?.textContent).not.toContain('run.started');
    expect(host.textContent).not.toMatch(/执行技术标识|固定配置|未采集正文|详细调用图/);
  });
  it('keeps historical steps without rendering empty input and output cards',async()=>{
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>{
      if(!String(input).includes('/events'))return response(input);
      const items=events(run.id);
      Reflect.deleteProperty(items[2].payload,'response');
      return Response.json({items,nextCursor:'3',run});
    }));
    await mount();
    expect(host.querySelectorAll('.od-snapshot')).toHaveLength(0);
    expect(host.querySelector('.od-call')?.textContent).toContain('此步骤未记录正文');
    expect(host.querySelector('.od-output')?.textContent).toContain('第一轮回复');
  });
  it('keeps the full model and tool sequence below a single always visible agent graph',async()=>{
    const sequence = [
      ['model.call.started',{request_id:'m1'}],
      ['model.call.completed',{request_id:'m1',status:'succeeded'}],
      ['model.call.started',{request_id:'d1',model_role:'decision'}],
      ['model.call.completed',{request_id:'d1',model_role:'decision',selection:'call_1_lookup'}],
      ['tool.call',{toolCallId:'c1',toolName:'lookup'}],
      ['tool.result',{toolCallId:'c1',toolName:'lookup'}],
      ['model.call.started',{request_id:'m2'}],
      ['model.call.completed',{request_id:'m2',status:'succeeded',debugDetails:{request:'question',response:'answer'}}],
    ] as const;
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>{
      if(!String(input).includes('/events'))return response(input);
      const items=sequence.map(([eventType,fields],i)=>({
        eventType,eventId:String(i+1),runId,sourceSeq:String(i+1),occurredAt:startedAt,completeness:'partial',
        payload:{run_id:runId,...fields},
      }));
      return Response.json({items,nextCursor:'8',run});
    }));
    await mount();
    expect(host.querySelector('.od-graph')?.textContent).toBe('主智能体最终回复');
    expect([...host.querySelectorAll('.od-inspection .od-phases button')].map(b=>b.textContent))
      .toEqual(['模型调用 1','动作决策','lookup','模型调用 2']);
    await flush(()=>button('动作决策').click());
    expect(host.querySelector('.od-choice')?.textContent).toContain('lookup');
    await flush(()=>button('lookup').click());
    await flush(()=>button('原始事件').click());
    expect(host.querySelector('.od-raw')?.textContent).toContain('tool.result');
    await flush(()=>button('模型调用 2').click());
    expect(host.querySelector('.od-raw')?.textContent).toBe('');
    expect([...host.querySelectorAll('.od-snapshot pre')].map(pre=>pre.textContent)).toEqual(['question','answer']);
    expect(host.querySelectorAll('.od-graph-node')).toHaveLength(2);
  });
  it('removes the previous graph when a different Trace ID cannot be located',async()=>{
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>response(input)));
    await mount();
    expect(host.textContent).toContain('第一轮回复');
    await fill(otherTrace);
    await flush(()=>button('定位').click());
    expect(location.search).toBe('?trace='+otherTrace);
    expect(host.textContent).toContain('尚未采集定位索引');
    expect(host.textContent).not.toContain('第一轮回复');
    expect(host.querySelectorAll('.od-graph-node')).toHaveLength(0);
  });
  it('experience links without their own session never request the global index',async()=>{
    history.replaceState(null,'','/observability/debug?'+new URLSearchParams({experience:agentId,attempt:attemptId}));
    const fetch=vi.fn();vi.stubGlobal('fetch',fetch);
    await mount();
    expect(host.textContent).toContain('体验预览定位需要');
    expect(fetch).not.toHaveBeenCalled();
  });
});
