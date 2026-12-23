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
  it('keeps rounds and the chosen answer available while optional evidence is delayed',async()=>{
    let release!: ()=>void;
    const pending = new Promise<void>(resolve=>{release=resolve;});
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>{
      if(String(input).startsWith('/v2/'))await pending;
      return response(input);
    }));
    await openWorkbench();
    await flush(()=>(host.querySelector('.od-conversation__open') as HTMLButtonElement).click());
    expect(host.textContent).toContain('第二轮回复');
    expect(host.querySelector('[data-kind="model"]')).not.toBeNull();
    await flush(()=>button('第 1 轮').click());
    expect(host.textContent).toContain('第一轮回复');
    await flush(release);
    expect(host.textContent).not.toContain('第二轮回复');
    expect(host.textContent).toContain('fixed configuration');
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
    expect(host.querySelector('[role=alert]')?.textContent).toContain('执行记录暂时无法读取');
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
    expect(host.querySelector('[data-kind="model"]')).not.toBeNull();
  });
  it('opens a conversation on its latest round and switches the whole graph to an older round',async()=>{
    history.replaceState(null,'','/observability/debug');
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>response(input)));
    const writeText=vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator,'clipboard',{configurable:true,value:{writeText}});
    await mount();
    await flush(()=>(host.querySelector('.od-conversation__open') as HTMLButtonElement).click());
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
    expect(host.textContent).toContain('耗时未采集');
    expect(host.textContent).not.toContain('old uncollected input');
  });
  it('selects a linked model without refetching the run and retains a captured null result',async()=>{
    const fetch=vi.fn(async(input:RequestInfo|URL)=>response(input));
    vi.stubGlobal('fetch',fetch);
    await mount();
    const count=fetch.mock.calls.length;
    expect(host.querySelectorAll('.od-edge')).toHaveLength(2);
    await flush(()=>(host.querySelector('[data-kind="model"]') as HTMLButtonElement).click());
    expect(location.search).toContain('call=');
    expect(fetch).toHaveBeenCalledTimes(count);
    expect(host.textContent).toContain('fixture-model');
    expect(host.textContent).toContain('仅落库时间');
    expect(host.textContent).toContain('实际模型响应');
    expect([...host.querySelectorAll('.od-step__content pre')].some(pre=>pre.textContent==='null')).toBe(true);
  });
  it('removes the previous graph when a different Trace ID cannot be located',async()=>{
    vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>response(input)));
    await mount();
    expect(host.textContent).toContain('fixed configuration');
    await fill(otherTrace);
    await flush(()=>button('定位').click());
    expect(location.search).toBe('?trace='+otherTrace);
    expect(host.textContent).toContain('尚未采集定位索引');
    expect(host.textContent).not.toContain('fixed configuration');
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
