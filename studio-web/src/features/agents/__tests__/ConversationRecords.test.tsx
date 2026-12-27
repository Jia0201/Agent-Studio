// @vitest-environment jsdom
import { act, type ComponentProps } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { api } from '@/shared/api/client';
import { AgentConversationWorkspace } from '../components/ConversationWorkspace';
import { agentRunMessages, readRunEvents } from '../hooks/useAgentDebug';
import { conversationRecords, conversationRows } from '../lib/conversationRecords';
import { serviceUnavailable } from '@/shared/api/errorMessage';

vi.mock('@/shared/api/client', async importOriginal => ({
  ...await importOriginal<typeof import('@/shared/api/client')>(), api:vi.fn(),
}));

const run: AgentRunView = {
  id:'turn', sessionId:'session', applicationVersionId:'v1', input:'问题', status:'succeeded',
  result:{text:'最终答案'}, errorCode:null, safeMessage:null, lastSequence:'12', createdAt:'2026-12-16T10:00:00Z',
  members:[{key:'checker',name:'核对员'}],
};
const active: AgentRunView = {...run,status:'running',result:null};
const history = {...run,id:'older',createdAt:'2026-12-16T09:00:00Z',result:{text:'历史答案'}};
const event = (sequence:string, type:string, payload:AgentEvent['payload']={}, id=run.id):AgentEvent => ({
  schemaVersion:'agent-event/0.1.0',runId:id,eventId:id+sequence,eventType:type,sourceEventId:'source'+sequence,
  sourceId:'runtime',sourceSeq:sequence,eventSequence:sequence,occurredAt:run.createdAt,completeness:'partial',payload,
});

describe('对话执行步骤', () => {
  it('按明确调用标识合并委派和结果，不显示模型调用、生命周期或身份不明的信息', () => {
    const start = event('1','model.call.started',{frameworkEvent:{model_name:'gpt-6',request:'SECRET'}});
    const steps = conversationRecords(run,[
      event('11','agent.output.completed',{memberKey:'checker',output:'SECRET'}),
      event('10','tool.operation.succeeded',{callId:'t',result:'SECRET'}),
      event('9','tool.operation.arguments_ready',{frameworkEvent:{tool_call_name:'agent_spawn'},
        callId:'t',input:{agent_id:'checker',task:'SECRET'}}),
      event('6','agent.thinking',{text:'SECRET'}),event('5','agent.output.delta',{delta:'SECRET'}),
      event('4','model.call.completed',{response:'SECRET'}),start,start,
      event('3','tool.call',{toolName:'SECRET'},'other'),
    ]);
    expect(steps.map(r=>r.title)).toEqual(['已委派成员']);
    expect(steps[0].detail).toBe('核对员');
    expect(JSON.stringify(steps)).not.toContain('SECRET');
  });

  it('沙箱结果错误、工具未知和缺失时间不会变成成功记录或臆测时间', () => {
    const steps = conversationRecords(run,[
      event('1','tool.call',{toolName:'studio_python',toolCallId:'test'}),
      event('2','tool.result',{isError:true,toolCallId:'test',error:'SECRET',capture:{timing:'not_captured'}}),
      event('3','tool.operation.unknown',{toolName:'query'}),
      event('4','model.call.failed',{error:'SECRET'}),
    ]);
    expect(steps).toHaveLength(2);
    expect(steps[0]).toMatchObject({title:'执行命令失败',detail:'Python',tone:'error'});
    expect(steps[0].at).toBeUndefined();
    expect(steps[1].title).toBe('调用工具结果未知');
  });

  it('不同工具重复使用调用标识时，后来的结果不会更改之前的步骤',()=>{
    const steps = conversationRecords(run,[
      event('1','tool.call',{toolName:'lookup',callId:'t'}),
      event('2','tool.call',{toolName:'studio_python',callId:'t'}),
      event('3','tool.result',{callId:'t'}),
    ]);
    expect(steps.map(step=>[step.sequence,step.title,step.detail])).toEqual([
      ['1','调用工具','lookup'],['2','已执行命令','Python'],
    ]);
  });

  it('多个成员流式输出只绑定一次执行记录，不接受跨会话运行',()=>{
    const messages=agentRunMessages([active],run.id,[
      event('1','agent.output.delta',{memberKey:'a',delta:'甲'}),
      event('2','agent.output.delta',{memberKey:'b',delta:'乙'}),
    ]);
    expect(conversationRows(messages,[active],run.sessionId).filter(row=>row.execution)).toHaveLength(1);
    expect(conversationRows(messages,[active],'other').some(row=>row.execution)).toBe(false);
  });
});

describe('对话执行记录展开和回放',()=>{
  let root: Root, host: HTMLElement, client: QueryClient;
  beforeEach(()=>{
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
    host=document.createElement('div');
    root=createRoot(host);
    client=new QueryClient();
    vi.mocked(api).mockReset();
  });
  afterEach(()=>{
    act(()=>root.unmount());
    client.clear();
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });
  it.each([false,true])('点击开场白直接发送纯文本，保留草稿并防止误发附件（体验模式 %s）', async experienceMode=>{
    const sendText=vi.fn(), sendDraft=vi.fn(), changeDraft=vi.fn();
    const welcome=(patch: Partial<ComponentProps<typeof AgentConversationWorkspace>>={})=>
      act(async()=>root.render(<QueryClientProvider client={client}>
        <AgentConversationWorkspace mode="web" experienceMode={experienceMode} state="ready"
          messages={[]} sessionId="" draft="已编辑草稿" onDraftChange={changeDraft}
          onSend={sendDraft} onSendText={sendText} onModeChange={()=>{}} {...patch}/>
      </QueryClientProvider>));
    const starter=()=>host.querySelector<HTMLButtonElement>('.as-chat-starter-chip')!;
    await welcome();
    const prompt=starter().textContent;
    act(()=>starter().click());
    expect(sendText).toHaveBeenCalledWith(prompt);
    expect(host.querySelector('textarea')?.value).toBe('已编辑草稿');

    await welcome({submitting:true});
    expect(starter().disabled).toBe(true);
    await welcome({onReconcile:vi.fn()});
    expect(starter().disabled).toBe(true);
    await welcome({files:{enabled:true,scriptFiles:false,files:[new File(['草稿'],'draft.txt')],
      payload:{},clear:vi.fn(),clearSubmitted:vi.fn(),replace:vi.fn(),error:undefined,reading:false,managedDebug:false}});
    expect(starter().disabled).toBe(true);
    act(()=>starter().click());
    expect(sendText).toHaveBeenCalledTimes(1);
    expect(changeDraft).not.toHaveBeenCalled();
    expect(sendDraft).not.toHaveBeenCalled();
  });
  const show = (current:AgentRunView, events:AgentEvent[], historyRuns:AgentRunView[]=[], experienceMode=false) => {
    const runs=[...historyRuns,current];
    const noop=()=>{};
    return act(async()=>root.render(<QueryClientProvider client={client}>
      <AgentConversationWorkspace mode="web" experienceMode={experienceMode} state="ready"
        messages={agentRunMessages(runs,current.id,events,{})} run={current} sessionId={current.sessionId}
        draft="" onDraftChange={noop} onModeChange={noop} onSend={noop}
        execution={{runs,events,eventsLoading:false}}/>
    </QueryClientProvider>));
  };
  const disclosure=(id=run.id)=>host.querySelector<HTMLDetailsElement>('details[data-run-id="'+id+'"]')!;
  const toggle=async (node:HTMLDetailsElement)=>{
    await act(async()=>{
      node.querySelector('summary')!.click();
      await new Promise(resolve=>setTimeout(resolve,10));
    });
  };

  it('纯文本回复只展示思考占位和真实文字，不显示诊断与折叠栏',async()=>{
    const events=[event('1','model.call.started')];
    await show(active,events);
    expect(disclosure()).toBeNull();
    expect(host.textContent).toContain('正在思考');
    await show(active,[...events,event('2','agent.output.delta',{delta:'生成中'})]);
    expect(host.querySelectorAll('.as-conversation-records')).toHaveLength(0);
    expect(host.textContent).not.toContain('正在思考');
    expect(host.textContent).toContain('生成中');
    await show(run,[...events,event('3','model.call.completed'),event('4','agent.output.completed',{output:'最终答案'})]);
    expect(disclosure()).toBeNull();
    expect(host.textContent?.match(/最终答案/g)).toHaveLength(1);
    expect(host.textContent).not.toContain('生成中');
    expect(host.textContent).not.toContain('收到模型响应');
    expect(api).not.toHaveBeenCalled();
  });

  it('失败且没有回复时只显示一次统一提示，历史没有空头像，已记录的操作仍可展开',async()=>{
    const failed = {...run,status:'failed' as const,result:null,errorCode:'SANDBOX_EXECUTION_FAILED'};
    await show(failed,[event('1','model.call.started')],[{...failed,id:'older'}]);
    expect(host.querySelectorAll('.form-error--service[role="alert"]')).toHaveLength(1);
    expect(host.textContent).toContain(serviceUnavailable);
    expect(host.querySelector('.as-message-avatar')).toBeNull();
    expect(host.textContent).not.toMatch(/沙箱内执行失败|SANDBOX|JEV/i);
    await show(failed,[event('1','skill.loaded')]);
    expect(disclosure().textContent).toContain('已加载 Skill');
    expect(host.querySelector('.as-message-avatar')).toBeNull();
  });

  it('历史失败提示紧跟对应轮次，不附在后来成功的回复后',async()=>{
    await show({...history,status:'failed',result:null,errorCode:'SANDBOX_EXECUTION_FAILED'},[],[run]);
    const chat=host.querySelector('.as-messages')!.textContent!;
    expect(chat).toContain(serviceUnavailable);
    expect(chat.indexOf(serviceUnavailable)).toBeLessThan(chat.indexOf('最终答案'));
  });

  it('历史直接回答没有任何执行记录',async()=>{
    vi.stubGlobal('matchMedia',()=>({matches:false}));
    await show(run,[event('1','model.call.started'),event('2','model.call.completed')]);
    const answer = host.querySelector('.as-message__prose')!;
    expect(answer.textContent).toContain('最终答案');
    expect(disclosure()).toBeNull();
  });

  it('真实增量逐字展示，终稿接续已显示的前缀，历史正文不重播',async()=>{
    vi.stubGlobal('matchMedia',()=>({matches:false}));
    vi.useFakeTimers();
    const body=()=>host.querySelector('.as-message--assistant:last-child .as-message__prose')?.textContent;
    const first='👩‍💻本月销售额';
    const answer=first+'合计 120 元。';
    const events=[event('1','agent.output.delta',{delta:first})];
    await show(active,events,[history]);
    expect(host.textContent).toContain('历史答案');
    expect(body()).toBe('👩‍💻');
    await act(async()=>{await vi.advanceTimersByTimeAsync(60);});
    const prefix=body()!;
    expect(prefix).toBe('👩‍💻本月');
    await show({...run,result:{text:answer}},events,[history]);
    expect(body()?.startsWith(prefix)).toBe(true);
    expect(body()).not.toBe(answer);
    await act(async()=>{await vi.advanceTimersByTimeAsync(1000);});
    expect(body()).toBe(answer);
    expect(host.textContent?.match(/本月销售额/g)).toHaveLength(1);
    expect(disclosure()).toBeNull();
  });

  it('运行结束时才到达的整段回复也渐显，减少动态效果时直接显示完整文字',async()=>{
    vi.stubGlobal('matchMedia',()=>({matches:false}));
    vi.useFakeTimers();
    await show(active,[]);
    await show(run,[]);
    expect(host.querySelector('.as-message__prose')?.textContent).toBe('最');
    await act(async()=>{await vi.advanceTimersByTimeAsync(1000);});
    expect(host.textContent).toContain('最终答案');
    vi.stubGlobal('matchMedia',()=>({matches:true}));
    await show(active,[event('2','agent.output.delta',{delta:'完整的无动画回复'})]);
    expect(host.textContent).toContain('完整的无动画回复');
  });

  it('流式正文、工具和后续回复按原始事件交错，重放去重且不展示内部数据',async()=>{
    const events=[
      event('1','model.call.started'),
      event('2','agent.output.delta',{delta:'先查'}),
      event('3','agent.output.delta',{delta:'本月订单。'}),
      event('4','tool.call',{toolName:'orders',input:'SECRET'}),
      event('5','tool.result',{toolName:'orders',result:'SECRET'}),
      event('6','model.call.started'),
      event('7','agent.output.delta',{delta:'已查完。'}),
    ];
    await show(active,[...events.reverse(),events[4]]);
    expect(host.textContent).toMatch(/先查本月订单。.*调用工具.*已调用工具.*已查完。/s);
    expect(host.textContent?.match(/先查本月订单。/g)).toHaveLength(1);
    expect(host.textContent).not.toContain('SECRET');
    await show(run,events);
    expect(disclosure().open).toBe(false);
    await toggle(disclosure());
    expect(host.textContent).toMatch(/先查本月订单。.*调用工具.*已调用工具.*最终答案/s);
    expect(host.textContent).not.toContain('已查完。');
  });

  it('工具先于文字时不伪造开场白，原生公开文本按投影顺序展示',async()=>{
    await show(active,[
      event('1','tool.operation.started',{toolName:'search'}),
      event('2','tool.operation.succeeded',{toolName:'search'}),
      event('3','model.call.completed',{studioReply:'我再核对库存。',response:'SECRET'}),
      event('4','agent.output.delta',{delta:'SECRET',source:'child'}),
      event('5','tool.operation.started',{toolName:'stock'}),
      event('6','agent.thinking',{text:'SECRET'}),
    ]);
    expect(host.textContent).toMatch(/search.*我再核对库存。.*stock/s);
    expect(host.textContent).not.toContain('SECRET');
  });

  it('AgentScope 先持久化工具参数时，仅将同一次模型请求已确认的前置正文放在工具之前',async()=>{
    const events=[
      event('1','model.call.started',{reply_id:'first'}),
      event('2','tool.operation.arguments_ready',{toolName:'sales'}),
      event('3','model.call.completed',{reply_id:'first',studioReply:'先核对销售额。'}),
      event('4','tool.operation.succeeded',{toolName:'sales'}),
      event('5','model.call.started',{reply_id:'second'}),
      event('6','tool.operation.arguments_ready',{toolName:'stocks'}),
      event('7','model.call.completed',{reply_id:'third',studioReply:'继续核实库存。'}),
    ];
    await show(active,events);
    expect(host.textContent).toMatch(/先核对销售额。.*准备调用工具.*sales.*已调用工具.*stocks.*继续核实库存。/s);
  });

  it('原生预览快照不累加，不作为事件持久化，终态由正式答案接替',async()=>{
    const preview={runId:run.id,replyId:'reply',eventId:'evt',text:'正在核对'};
    const controller=new AbortController();
    vi.mocked(api).mockResolvedValueOnce({run:active,items:[],nextCursor:'1',replyPreview:preview});
    const page=await readRunEvents(run.id,run.sessionId,controller.signal);
    expect(page.events).toHaveLength(0);
    expect(agentRunMessages([active],run.id,[],{preview:page.replyPreview}).at(-1)?.content).toBe('正在核对');
    expect(agentRunMessages([run],run.id,[],{preview}).at(-1)?.content).toBe('最终答案');
    vi.mocked(api).mockResolvedValueOnce({run:active,items:[],replyPreview:{...preview,runId:'unrelated'}});
    expect((await readRunEvents(run.id,run.sessionId,controller.signal)).replyPreview).toBeUndefined();
  });

  it.each(['failed','cancelled','timed_out','unknown'] as const)('%s 后收起，用户重新展开后不会被刷新再次收起', async status => {
    const events=[event('1','session.requires_action')];
    await show({...active,status:'waiting_tool_confirmation'},events);
    expect(disclosure().open).toBe(true);
    const terminal={...active,status};
    await show(terminal,events);
    expect(disclosure().open).toBe(false);
    await toggle(disclosure());
    await show({...terminal},[...events,event('2','run.'+status)]);
    expect(disclosure().open).toBe(true);
  });

  it('重新打开会话时，旧的运行中缓存不能展开已结束的历史轮次',async()=>{
    client.setQueryData(['agent-conversation-records',history.sessionId,history.id], {
      snapshot:{...history,status:'running',lastSequence:'1'},events:[event('1','tool.call',{toolName:'lookup'},history.id)],
    });
    await show(run,[],[history]);
    expect(disclosure(history.id).open).toBe(false);
    expect(disclosure(history.id).textContent).toContain('lookup');
    expect(api).not.toHaveBeenCalled();
  });

  it('历史不复用其他会话的事件缓存',async()=>{
    client.setQueryData(['agent-run',history.id],{...history,sessionId:'other'});
    client.setQueryData(['agent-events',history.id],[event('1','tool.call',{toolName:'OTHER'},history.id)]);
    await show(run,[],[history]);
    expect(disclosure(history.id)).toBeNull();
    expect(host.textContent).not.toContain('OTHER');
    expect(api).not.toHaveBeenCalled();
  });

  it('回放按需拉取对应会话和运行，不把其他轮次事件插入当前回复',async()=>{
    await show(run,[event('1','run.started')],[{...history,hasActions:true}]);
    expect(disclosure(history.id).open).toBe(false);
    expect(api).not.toHaveBeenCalled();
    vi.mocked(api).mockResolvedValueOnce({
      items:[event('1','tool.call',{toolName:'lookup'},history.id),event('2','tool.call',{toolName:'OTHER'})],
      run:history,nextCursor:'12',
    });
    await toggle(disclosure(history.id));
    await act(async()=>{await new Promise(resolve=>setTimeout(resolve,15));});
    expect(api).toHaveBeenCalledWith('/agent-runs/older/events?after=0&sessionId=session',expect.anything());
    expect(disclosure(history.id).textContent).toContain('lookup');
    expect(disclosure()).toBeNull();
    expect(host.textContent).not.toContain('OTHER');
    expect(host.textContent).toContain('历史答案');
  });

  it('体验入口不加载或显示内部执行过程',async()=>{
    await show(run,[event('1','tool.call',{toolName:'hidden'})],[history],true);
    expect(disclosure()).toBeNull();
    expect(host.textContent).not.toContain('hidden');
    expect(api).not.toHaveBeenCalled();
  });

  it('分页时拒绝发生会话漂移的记录',async()=>{
    vi.mocked(api).mockResolvedValueOnce({items:[event('1','run.started')],nextCursor:'1',run})
      .mockResolvedValueOnce({items:[],nextCursor:'12',run:{...run,sessionId:'other'}});
    await expect(readRunEvents(run.id,run.sessionId,new AbortController().signal)).rejects.toThrow('不匹配');
  });

  it('可从持久游标继续读取，空增量也接收同一运行的审批快照',async()=>{
    const after = '9007199254740993';
    vi.mocked(api).mockResolvedValueOnce({items:[],nextCursor:after,
      run:{...active,status:'waiting_tool_confirmation',lastSequence:after}});
    const result=await readRunEvents(run.id,run.sessionId,new AbortController().signal,after);
    expect(api).toHaveBeenCalledWith('/agent-runs/turn/events?after='+after+'&sessionId=session',expect.anything());
    expect(result.events).toEqual([]);
    expect(result.snapshot?.status).toBe('waiting_tool_confirmation');
    expect(result.nextCursor).toBe(after);
  });

  const unchanged={unchanged:true,runId:active.id,sessionId:active.sessionId,nextCursor:'12',items:[]};
  const prior={after:'12',snapshot:active};
  const preview={runId:active.id,replyId:'reply',eventId:'snapshot',text:'新正文'};
  it('已有运行和游标时才请求增量短响应，回复沿用上轮运行但不写入事件',async()=>{
    vi.mocked(api).mockResolvedValueOnce({...unchanged,replyPreview:preview});
    const page=await readRunEvents(run.id,run.sessionId,new AbortController().signal,'12',prior);
    expect(api).toHaveBeenCalledWith('/agent-runs/turn/events?after=12&sessionId=session',
      expect.objectContaining({headers:{Prefer:'return=minimal','X-Studio-Delta-Page':'1'}}));
    expect(page.snapshot).toBe(active);
    expect(page.events).toEqual([]);
    expect(page.replyPreview).toEqual(preview);
  });
  const deltaOnly={deltaOnly:true,runId:active.id,sessionId:active.sessionId,nextCursor:'13',
    items:[event('13','agent.output.delta',{delta:'新正文'})]};
  it('只接收当前会话的连续正文增量，保留已验证运行信息并推进游标',async()=>{
    vi.mocked(api).mockResolvedValueOnce(deltaOnly);
    const page=await readRunEvents(run.id,run.sessionId,new AbortController().signal,'12',prior);
    expect(page.events).toEqual(deltaOnly.items);
    expect(page.snapshot).toEqual({...active,lastSequence:'13'});
    expect(page.nextCursor).toBe('13');
  });
  it.each([{sessionId:'other'},{runId:'other'},{items:[]},{items:[event('14','agent.output.delta',{delta:'错序'})]},
    {items:[event('13','run.succeeded')]},{nextCursor:'20'},{replyAllowed:false},{unchanged:true}])(
    '拒绝无效的正文短响应 %o',async patch=>{
      vi.mocked(api).mockResolvedValueOnce({...deltaOnly,...patch});
      await expect(readRunEvents(run.id,run.sessionId,new AbortController().signal,'12',prior)).rejects.toThrow('增量正文');
    });
  it('兼容未支持短响应的服务，旧服务返回的正式答案覆盖上一轮预览',async()=>{
    const completed={...run,lastSequence:'13'};
    vi.mocked(api).mockResolvedValueOnce({items:[event('13','run.succeeded')],nextCursor:'13',run:completed});
    const page=await readRunEvents(run.id,run.sessionId,new AbortController().signal,'12',prior);
    expect(page.snapshot).toBe(completed);
    expect(page.events).toHaveLength(1);
    expect(page.replyPreview).toBeUndefined();
  });
  it.each([
    ['首次读取','0',undefined],
    ['没有上轮快照','12',undefined],
    ['上轮游标不同','12',{...prior,after:'11'}],
    ['上轮已结束','12',{...prior,snapshot:run}],
    ['上轮属于其他运行','12',{...prior,snapshot:{...active,id:'other'}}],
    ['上轮属于其他会话','12',{...prior,snapshot:{...active,sessionId:'other'}}],
    ['上轮未读到末尾','12',{...prior,snapshot:{...active,lastSequence:'13'}}],
  ] as const)('%s时不请求也不接收短响应',async(_,after,previous)=>{
    vi.mocked(api).mockResolvedValueOnce({...unchanged,nextCursor:after});
    await expect(readRunEvents(run.id,run.sessionId,new AbortController().signal,after,previous)).rejects.toThrow('不匹配');
    expect(vi.mocked(api).mock.calls[0][1]?.headers).toBeUndefined();
  });
  it.each([
    {sessionId:'other'}, {runId:'other'}, {nextCursor:'13'}, {nextCursor:12},
    {items:[event('13','run.succeeded')]}, {items:null}, {run},
    {replyPreview:{...preview,runId:'other'}},
  ])('拒绝与本地运行不一致的短响应 %j',async patch=>{
    vi.mocked(api).mockResolvedValueOnce({...unchanged,...patch});
    await expect(readRunEvents(run.id,run.sessionId,new AbortController().signal,'12',prior)).rejects.toThrow('不匹配');
  });
});
