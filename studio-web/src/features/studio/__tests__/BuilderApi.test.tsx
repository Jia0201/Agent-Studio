// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { act } from 'react';
import { QueryClientProvider } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';
import { initialExecution } from '@/features/agents/creation/execution';
import { draftChanged, emptyDraft, type Session } from '../builder/session';
import { isAgentStep, readBuilderReply } from '../builder/replyStream';
import { BuiltinAgents } from '@/features/settings/BuiltinAgents';
import {
  id, assistant, target, mcp, path, models, draft, session, writes,
  reads, index, root, client, host, serve, flush, renderHome, reloadHome, mount,
  advance, deferredEdit, button, click, field, fill,
} from './builderHarness';

const stepCases = JSON.parse(readFileSync('../studio-contracts/fixtures/agent-builder-steps.json', 'utf8'));

describe('首页正式创建会话', () => {
  function draftResponse(record: unknown) {
    const frames: unknown[] = session.turns[0].records!.slice(0,2).map(record => ({type:'progress',record}));
    frames.push({type:'delta', text:'团队方案'}, {type:'progress',record}, {type:'done',session:{...session,lastRequestKey:'key'}});
    return new Response(frames.map(frame => 'data: ' + JSON.stringify(frame) + '\n\n').join(''));
  }

  it.each<unknown>(stepCases.draftProgress.valid)('接收契约中的草稿进度 %j', async record => {
    const progress = vi.fn();
    await readBuilderReply(draftResponse(record), 'key', vi.fn(), vi.fn(), progress);
    expect(progress).toHaveBeenCalledExactlyOnceWith(record);
  });

  it.each<unknown>(stepCases.draftProgress.invalid)('拒绝不符合契约的草稿进度 %j', async record => {
    const progress = vi.fn();
    await expect(readBuilderReply(draftResponse(record), 'key', vi.fn(), vi.fn(), progress)).rejects.toMatchObject({
      code:'BUILDER_DELIVERY_RESULT_UNKNOWN',
    });
    expect(progress).not.toHaveBeenCalled();
  });

  it.each([
    ['sandbox_closed','session_retained'], ['session_retained','sandbox_closed'],
  ])('拒绝实时会话处置 %s 与终态 %s 冲突的回执', async (live, confirmed) => {
    const turn = session.turns[0];
    const records = (step: string) => turn.records!.map(r => r.step === 'sandbox_closed' ? {...r,step} : r);
    const frames = [
      ...records(live).map(record => ({type:'progress', record})),
      {type:'done', session:{...session, lastRequestKey:'key', turns:[{...turn,records:records(confirmed)}]}},
    ];
    const response = new Response(frames.map(frame => 'data: ' + JSON.stringify(frame) + '\n\n').join(''));
    await expect(readBuilderReply(response, 'key', vi.fn(), vi.fn())).rejects.toMatchObject({
      code:'BUILDER_DELIVERY_RESULT_UNKNOWN',
    });
  });

  it.each(['conflict','missing','lateStep','lateText'])('拒绝与本轮执行记录不一致的流 %s', async reason => {
    const turn = session.turns[0];
    const step = stepCases.valid[0];
    const agentSteps = reason === 'missing' ? [] : [{...step, iteration:reason === 'conflict' ? 2 : 1}];
    const frames: unknown[] = turn.records!.map(record => ({ type:'progress', record }));
    const progress = { type:'progress', record:step };
    if (reason === 'lateText') frames.push({type:'delta', text:'迟到的内容'});
    else frames.splice(reason === 'lateStep' ? frames.length : 2, 0, progress);
    frames.push({ type:'done', session:{...session, lastRequestKey:'key', turns:[{...turn, agentSteps}]} });
    const response = new Response(frames.map(frame => 'data: ' + JSON.stringify(frame) + '\n\n').join(''));
    const onText = vi.fn();
    const onRecord = vi.fn();
    await expect(readBuilderReply(response, 'key', onText, onRecord)).rejects.toMatchObject({
      code:'BUILDER_DELIVERY_RESULT_UNKNOWN',
    });
    expect(onText).not.toHaveBeenCalled();
    if (reason === 'lateStep') expect(onRecord).not.toHaveBeenCalledWith(step);
  });

  it('模型连接缓存按用户和工作空间隔离', async () => {
    serve(() => { throw Error('不应提交'); });
    const slow = deferredEdit();
    const respond = fetch;
    let previous: AbortSignal | null | undefined;
    vi.stubGlobal('fetch', (input: string, init?: RequestInit) => {
      if (input !== '/api/deployments' || previous) return respond(input, init);
      previous = init?.signal;
      return slow.pending;
    });
    await mount(session);
    await reloadHome();
    expect(previous?.aborted).toBe(true);
    client.setQueryData(['actor'], {userId:'test-user', workspaceId:'other-workspace'});
    await renderHome(session);
    await flush(() => slow.resolve(Response.json([])));
    const queries = client.getQueriesData({queryKey:['deployments']});
    const current = queries.find(([key]) => key.includes('other-workspace'));
    expect(current?.[0]).toContain('test-user');
    expect(current?.[1]).toHaveLength(models.length);
  });

  it('执行步骤仅接受合同字段、授权工具和字符串序号', () => {
    for (const step of stepCases.valid) expect(isAgentStep(step)).toBe(true);
    for (const step of stepCases.invalid) expect(isAgentStep(step)).toBe(false);
  });
  it('默认模型后台刷新期间不插入提示行，也不允许误发', async () => {
    const pending = deferredEdit();
    client.setQueryData(['agent-builder','sessions','test-user','test-workspace',1,12], {...index, defaultDeploymentId: assistant});
    serve(() => { throw Error('模型未就绪时不应创建会话'); });
    const read = fetch;
    const delayed = vi.fn((input: RequestInfo | URL, init?: RequestInit) =>
      input === path + '?includeHistory=false' ? pending.pending : read(input, init));
    vi.stubGlobal('fetch', delayed);
    await renderHome();
    expect(delayed.mock.calls.some(([url]) => url === path + '?includeHistory=false')).toBe(true);
    expect(host.textContent).not.toContain('正在读取创建助手模型');
    expect(host.querySelector('.ab-initial .ab-mode')?.textContent).toBe('智能确认');
    expect(host.querySelector('.ab-hint')).toBeNull();
    await click('创建一个客服 Agent');
    expect(button('创建 Agent').disabled).toBe(true);
    expect(writes).toHaveLength(0);
    await flush(() => pending.resolve(Response.json({...index, defaultDeploymentId: assistant})));
    expect(button('创建一个客服 Agent').disabled).toBe(false);
    expect(field('描述 Agent 创建需求').value).toBe('创建一个客服 Agent');
    expect(writes).toHaveLength(0);
  });
  it('首页保留创建操作和管理入口，展示 Skills 与 MCP，附件仍可添加与移除', async () => {
    index.sandboxMode = 'required';
    serve(() => { throw Error('不应提交创建请求'); });
    await mount();
    await flush();
    expect(host.querySelector('[aria-label="创建会话"]')).toBeNull();
    expect(host.querySelector('[aria-label="本轮文件权限"]')).toBeNull();
    expect(host.textContent).not.toContain('创建助手和新 Agent 优先使用个人默认模型');
    expect(host.textContent).not.toContain('最近的执行记录');
    expect(host.textContent).toContain('运行观测');
    expect(host.textContent).not.toContain('精选模板');
    expect(host.textContent).toContain('从模板创建应用');
    expect(host.querySelector('section[aria-label="Skills"]')).not.toBeNull();
    expect(host.querySelector('section[aria-label="MCP"]')).not.toBeNull();
    expect(reads.some(url => url.includes('kind=application_template'))).toBe(false);
    expect(button('添加附件').disabled).toBe(false);
    const picker = field('选择本轮附件');
    const file = Object.assign(new File(['abc'], '需求.txt'), {arrayBuffer: async () => new Uint8Array([97,98,99]).buffer});
    await flush(() => {
      Object.defineProperty(picker, 'files', {value:[file]});
      picker.dispatchEvent(new Event('change', {bubbles:true}));
    });
    expect(host.textContent).not.toContain('仅本轮可读写文件');
    await click('生成营销内容工作流');
    expect(field('描述 Agent 创建需求').value).toBe('生成营销内容工作流');
    expect(document.activeElement).toBe(field('描述 Agent 创建需求'));
    expect(button('移除附件 需求.txt').disabled).toBe(false);
    await click('移除附件 需求.txt');
    expect(button('创建一个客服 Agent').disabled).toBe(false);
    expect(host.querySelector('[aria-label="本轮文件权限"]')).toBeNull();
    expect(writes).toHaveLength(0);
  });

  it.each(['start', 'message'])('%s 在终态前流式显示中文，不提前应用配置或重复追加', async action => {
    let output!: ReadableStreamDefaultController<Uint8Array>;
    const encoder = new TextEncoder();
    const push = (data:unknown) => output.enqueue(encoder.encode('data: '+JSON.stringify(data)+'\r\n\r\n'));
    serve(() => new Response(new ReadableStream<Uint8Array>({start(controller) {output=controller;}}),
      {headers:{'Content-Type':'text/event-stream; charset=utf-8'}}));
    const initial = action==='start';
    await mount(initial ? undefined : session);
    await fill(initial ? '描述 Agent 创建需求' : '补充 Agent 创建要求', '创建售后助手');
    await click(initial ? '创建 Agent' : '发送补充要求');
    expect(writes[0].accept).toBe('text/event-stream');
    expect(writes[0].prefer).toBe('draft-progress');
    const at = '2026-12-15T05:03:08Z';
    const records = [{step:'accepted',at}];
    await flush(() => push({type:'progress',record:{...records[0],internal:'PRIVATE'}}));
    expect(host.textContent).toContain('等待执行');
    expect(host.textContent).not.toContain('正在思考');
    expect(host.textContent).not.toContain('请先处理上方的变更');
    expect(field('补充 Agent 创建要求').disabled).toBe(false);
    expect(field('补充 Agent 创建要求').placeholder).toContain('排队');
    const current = '.ab-log > div:last-child .ab-records';
    expect(host.querySelector(current)).toBeNull();
    expect(host.textContent).not.toContain('记忆');
    expect(host.textContent).not.toContain('PRIVATE');
    expect(host.textContent).not.toContain('已调用模型');
    expect(host.textContent).not.toContain('未执行脚本');
    const runtime = {step:'runtime',at,environment:'execution',runner:'harness'};
    const submitted = {step:'submitted',at};
    await flush(() => push({type:'progress',record:runtime}));
    await flush(() => push({type:'progress',record:submitted}));
    await flush(() => push({type:'progress',record:{step:'model',at}}));
    expect(host.querySelector(current)).toBeNull();
    const agentSteps = [...stepCases.valid, ...stepCases.directory];
    const emit = (n:number) => flush(() => push({type:'progress',record:agentSteps[n]}));
    await emit(0);
    await emit(0);
    expect(host.textContent).toContain('正在思考');
    expect(host.querySelectorAll(current + ' li')).toHaveLength(1);
    await emit(1);
    await emit(2);
    expect(host.textContent).toContain('正在调用工具 · 读取文件');
    await emit(3);
    await emit(2);
    expect(host.querySelectorAll(current + ' li')).toHaveLength(3);
    expect(host.textContent).toContain('收到工具结果 · 读取文件');
    await emit(4);
    expect(host.textContent).toContain('第 2 轮循环 · 正在思考');
    await emit(5);
    await emit(6);
    expect(host.textContent).toContain('正在调用工具 · 查询 Skills');
    await emit(7);
    await emit(8);
    expect(host.textContent).toContain('正在调用工具 · 查询已发布卡片');
    await emit(9);
    expect(host.textContent).toContain('收到工具结果 · 查询已发布卡片');
    await emit(10);
    expect(host.textContent).toContain('正在调用工具 · 查询知识库');
    await emit(11);
    expect(host.textContent).toContain('收到工具结果 · 查询知识库');
    expect(host.textContent).toContain('收到工具结果 · 查询 Skills');
    expect(host.textContent).not.toContain('PRIVATE');
    const part = encoder.encode(': keep-alive\n\ndata: {"type":"delta","text":"售后"}\n\n');
    await flush(() => output.enqueue(part.slice(0,-6)));
    expect(host.querySelector('.ab-reply-stream')).toBeNull();
    await flush(() => output.enqueue(part.slice(-6)));
    expect(host.querySelector('.ab-reply-stream')?.textContent).toBe('售后');
    expect(host.textContent).toContain('正在接收回复');
    await flush(() => push({type:'delta',text:'专员'}));
    expect(host.querySelector('.ab-reply-stream')?.textContent).toBe('售后专员');
    expect(field('Agent 名称').value).toBe(initial ? '' : draft.name);
    const done = {...session,id:writes[0].url.split('/').pop(),revision:initial ? 1 : 2,lastRequestKey:writes[0].key,
      draft:{...draft,name:'新助手'},turns:[{input:'创建售后助手',reply:'售后专员处理咨询',state:'applied',summary:[],
        agentSteps,
        records:[...records,runtime,submitted,{step:'model',at},{step:'reply',at},{step:'session_retained',at},{step:'validated',at}],
        environment:'execution',runner:'harness',tools:[],scripts:[]}]};
    await flush(() => push({type:'done',session:done}));
    expect(field('Agent 名称').value).toBe('新助手');
    expect(host.querySelector(current)?.hasAttribute('open')).toBe(false);
    expect(host.textContent).toContain('执行步骤 · 11');
    expect(host.textContent).toContain('调用工具 · 查询 Skills');
    expect(host.textContent).toContain('收到工具结果 · 查询 Skills');
    expect(host.textContent).toContain('第 2 轮循环 · 模型思考');
    expect(host.textContent).toContain('收到回复');
    expect(host.querySelector('.ab-records footer')).toBeNull();
    expect(host.textContent).not.toContain('本轮未执行脚本');
    expect(host.textContent).not.toContain('本轮未调用业务工具');
    expect(host.textContent).not.toContain('AgentScope · 原生服务');
    expect(host.querySelector('.ab-log')?.textContent?.split('售后专员')).toHaveLength(2);
    expect(host.querySelector('.ab-reply-stream')).toBeNull();
    expect(writes).toHaveLength(1);
  });

  it.each(['required','execution'] as const)('校验 %s 回执，执行步骤不展示平台内部流程', async mode => {
    index.sandboxMode = mode;
    const environment = mode === 'execution' ? 'execution' : 'sandbox';
    const isolation = mode === 'execution' ? '仅执行时隔离' : '整会话隔离';
    const active = mode === 'execution' ? '网关会话' : '隔离会话';
    let output!: ReadableStreamDefaultController<Uint8Array>;
    const push = (data:unknown) => flush(() =>
      output.enqueue(new TextEncoder().encode('data: '+JSON.stringify(data)+'\n\n')));
    serve(() => new Response(new ReadableStream<Uint8Array>({start(controller) { output=controller; }}),
      {headers:{'Content-Type':'text/event-stream'}}));
    await mount(session);
    await flush();
    const picker = host.querySelector<HTMLInputElement>('[aria-label="选择本轮附件"]');
    expect(picker?.accept).toContain('.pdf');
    expect(picker?.accept).not.toContain('.xlsx');
    await fill('补充 Agent 创建要求', '继续');
    await click('发送补充要求');
    expect(writes[0].body).toMatchObject({fileAccess:true});
    const at = '2026-12-15T05:03:08Z';
    const records = [{step:'accepted',at},{step:'runtime',at,environment,runner:'harness'},
      {step:'submitted',at},{step:'reply',at},{step:'sandbox_closed',at},{step:'validated',at}];
    await push({type:'progress',record:records[0]});
    expect(host.textContent).not.toContain('已确认'+isolation);
    await push({type:'progress',record:{...records[1],internal:'PRIVATE'}});
    expect(host.textContent).not.toContain('已确认'+isolation);
    expect(host.textContent).not.toContain('已核对创建助手会话');
    expect(host.textContent).not.toContain('PRIVATE');
    for (const record of records.slice(2,4)) await push({type:'progress',record});
    expect(host.textContent).not.toContain('已提交运行请求');
    expect(host.textContent).not.toContain('正在确认'+active+'关闭');
    expect(host.textContent).not.toContain('已确认'+active+'关闭');
    for (const record of records.slice(4)) await push({type:'progress',record});
    const turn = {input:'继续',reply:'已处理',state:'answered',summary:[],records,
      environment,runner:'harness',tools:[],scripts:[]};
    await push({type:'done',session:{...session,revision:2,lastRequestKey:writes[0].key,turns:[...session.turns,turn]}});
    expect(host.querySelector('.ab-records footer')).toBeNull();
    expect(host.textContent).not.toContain('AgentScope Harness');
    expect(host.textContent).not.toContain('已确认'+active+'关闭');
    expect(host.querySelector('.ab-log > div:last-child .ab-records li')?.textContent).toContain('收到回复');
    if (mode === 'execution') expect(host.textContent).not.toContain('整会话隔离');
    expect(host.textContent).not.toContain('本轮未调用业务工具');
    expect(host.textContent).not.toContain('本轮未执行脚本');
    expect(host.textContent).not.toContain('核对结果');
    expect(writes).toHaveLength(1);
  });

  it.each(['runner','order','receipt','replay','native','missing'])('拒绝无效的隔离证明 %s，保留原草稿供核对', async reason => {
    const at = '2026-12-15T05:03:08Z';
    const runtime = {step:'runtime',at,environment:'sandbox',runner:'harness'};
    const records = reason === 'order' ? [runtime,{step:'sandbox_closed',at}] :
      [{...runtime,runner:reason === 'runner' ? 'PRIVATE' : 'harness'}];
    serve(({key}) => {
      const proof = reason === 'native' ? {environment:'agentscope',records:[{step:'runtime',at}]} :
        reason === 'missing' ? {} : {environment:'sandbox',runner:'harness',records};
      const done = {type:'done',session:{...session,revision:2,lastRequestKey:key,draft:{...draft,name:'修改后'},
        turns:[{input:'改名称',state:'applied',summary:[],...proof}]}};
      if (reason === 'replay' || reason === 'missing') return Response.json(done.session);
      if (reason === 'native') return new Response('data: '+JSON.stringify(done)+'\n\n',
        {headers:{'Content-Type':'text/event-stream'}});
      const events = [...records.map(record => ({type:'progress',record})),done];
      return new Response(events.map(data => 'data: '+JSON.stringify(data)+'\n\n').join(''),
        {headers:{'Content-Type':'text/event-stream'}});
    });
    await mount(session);
    await fill('补充 Agent 创建要求', '改名称');
    await click('发送补充要求');
    expect(button('核对结果')).toBeTruthy();
    expect(field('Agent 名称').value).toBe(draft.name);
    expect(host.textContent).not.toContain('PRIVATE');
    expect(writes).toHaveLength(1);
  });

  it.each(['disconnected','wrongKey','error','badRecord','badStep','obsoleteCatalog','sandbox','runtime','cleanup','failed'])('回复流异常 %s 保留原输入，不重放请求', async reason => {
    serve(() => {
      const frame = reason==='wrongKey' ? {type:'done',session:{...session,lastRequestKey:'another'}} :
        reason==='sandbox' ? {type:'error',status:503,error:'BUILDER_SESSION_SANDBOX_UNAVAILABLE'} :
        reason==='runtime' ? {type:'error',status:503,error:'BUILDER_RUNTIME_UNAVAILABLE'} :
        reason==='cleanup' ? {type:'error',status:502,error:'BUILDER_SANDBOX_CLEANUP_UNCONFIRMED'} :
        reason==='failed' ? {type:'error',status:502,error:'BUILDER_SANDBOX_EXECUTION_FAILED'} :
        reason==='badRecord' ? {type:'progress',record:{step:'PRIVATE',at:'2026-12-15T05:03:08Z'}} :
        reason==='badStep' ? {type:'progress',record:stepCases.invalid[3]} :
        reason==='obsoleteCatalog' ? {type:'progress',record:{step:'catalog',at:'2026-12-15T05:03:08Z',skills:1}} :
        reason==='error' ? {type:'error',status:502,error:'BUILDER_INVALID_PROPOSAL'} : {type:'delta',text:'片段'};
      return new Response('data: '+JSON.stringify(frame)+'\n\n',{headers:{'Content-Type':'text/event-stream'}});
    });
    await mount(session);
    await fill('补充 Agent 创建要求','添加物流专员');
    await click('发送补充要求');
    await advance(5000);
    expect(field('补充 Agent 创建要求').value).toBe('添加物流专员');
    if (reason === 'badStep') expect(host.textContent).not.toContain('private');
    if (reason==='error') expect(host.textContent).toContain('修改建议无法应用');
    else if (reason==='sandbox') {
      expect(host.textContent).toContain('无法建立隔离会话');
      expect(host.textContent).not.toContain('核对结果');
    }
    else if (reason==='runtime') {
      expect(host.textContent).toContain('运行服务暂不可用');
      expect(host.textContent).not.toContain('沙箱');
      expect(host.textContent).not.toContain('核对结果');
      expect(button('发送补充要求').disabled).toBe(false);
    }
    else if (reason==='cleanup') {
      expect(host.textContent).toContain('尚未确认隔离会话已关闭');
      expect(button('核对结果')).toBeTruthy();
      expect(button('发送补充要求').disabled).toBe(true);
    }
    else if (reason==='failed') {
      expect(host.textContent).toContain('在隔离会话中执行失败');
      expect(host.textContent).not.toContain('核对结果');
    }
    else expect(button('核对结果')).toBeTruthy();
    expect(writes).toHaveLength(1);
  });

  it('AI Teams 切换负责人后，各成员的挂载仍随成员展示，独立于主智能体', async () => {
    serve(() => { throw Error('预览不能写入'); });
    const current = {...draft, runtime:'agentscope' as const, skillVersionIds:['shipping-v2'],
      execution:{...initialExecution(),collaboration:'teams' as const,leader:'shipping',members:[
        {id:'shipping',name:'配送客服',role:'跟踪配送',deploymentId:'',mcpConnectionIds:[mcp]},
        {id:'order',name:'订单客服',role:'核对商品',deploymentId:assistant},
      ]}};
    await mount({...session,draft:current});
    await click('预览');
    const rows = [...document.querySelectorAll('.ab-roster li')].map(node => node.textContent);
    expect(rows[0]).toContain('配送客服团队负责人');
    expect(rows[0]).toContain('订单查询');
    expect(rows[0]).not.toContain('物流追踪');
    expect(rows[1]).toContain('物流追踪');
    expect(rows[1]).not.toContain('订单查询');
    expect(rows[2]).toContain('Skills未挂载MCP未挂载');
    expect(writes).toEqual([]);
  });

  it('已选底座与协作方式冲突时不静默降级，禁用保存并保留选择', async () => {
    serve(() => { throw Error('不能提交'); });
    const current = {...draft, runtime:'pi' as const, execution:{...initialExecution(),collaboration:'supervisor' as const}};
    await mount({...session,draft:current});
    expect(button('应用执行底座').textContent).toContain('Pi');
    expect(host.textContent).toContain('当前运行环境不支持多智能体协作');
    expect(button('保存 Agent').disabled).toBe(true);
    expect(draftChanged({...session,draft:{...draft,runtime:'pi'},saved:draft})).toBe(true);
    expect(writes).toEqual([]);
  });

  it('首页按底座回显原生压缩参数，非法值阻止后台同步，显式 0 可保存', async () => {
    index.sandboxMode = 'execution';
    serve(({body,key}) => {
      if (body.action !== 'save') throw Error('意外操作');
      return Response.json({...session, revision:2, lastRequestKey:key, draft:body.draft, saved:body.draft});
    });
    const current = {...draft,runtime:'pi' as const, execution:{
      ...initialExecution(), piCompaction:{reserveTokens:4000,keepRecentTokens:2000},
    }};
    await mount({...session,draft:current,saved:current});
    expect(field('预留 Token').value).toBe('4000');
    expect(field('保留最近消息 Token').value).toBe('2000');
    await fill('预留 Token','65535');
    await advance();
    expect(button('保存 Agent').disabled).toBe(true);
    expect(writes).toHaveLength(0);
    await fill('预留 Token','0');
    await click('保存 Agent');
    expect(writes).toHaveLength(1);
    expect(writes[0].body).toMatchObject({action:'save',draft:{runtime:'pi',execution:{
      piCompaction:{reserveTokens:0,keepRecentTokens:2000},
    }}});
  });

  it('知识库挂载只保存标识和修订号，预览展示真实名称', async () => {
    serve(({body, key}) => {
      if (body.action !== 'save') throw Error('意外操作');
      return Response.json({...session, revision:2, lastRequestKey:key, draft:body.draft, saved:body.draft});
    });
    await mount({...session, saved:draft});
    await click('知识库');
    await advance(30);
    await flush(() => field('挂载 售后政策').click());
    expect(host.querySelector('.binding-picker__count')?.textContent).toContain('已关联 1 项');
    await click('预览');
    await advance(30);
    expect(document.querySelector('.ab-preview-knowledge')?.textContent).toContain('售后政策');
    await click('继续编辑');
    await click('保存 Agent');
    expect(writes.map(w => w.body)).toEqual([{action:'save',revision:1,draft:{...draft,
      execution:initialExecution(), knowledgeBindings:[{id:'11111111-1111-4111-8111-111111111111',revision:'3'}]}}]);
  });

  it('预览最新主从草稿和实际挂载项，不额外提交修改', async () => {
    serve(() => { throw Error('不应写入'); });
    const current = {...draft, skillVersionIds:['shipping-v2'], memoryResourceIds:['preference'],
      mcpConnectionIds:[mcp, 'retired-mcp'], execution:{...initialExecution(),collaboration:'supervisor' as const,
        members:[{id:'shipping',name:'配送客服',role:'跟踪配送',deploymentId:''},{id:'order',name:'订单客服',role:'核对商品',deploymentId:assistant}]}};
    await mount({...session,draft:current});
    expect(host.querySelector('[aria-label="创建会话"]')).toBeNull();
    expect(host.querySelector('.ab-shortcuts')).toBeNull();
    expect(Array.from(host.querySelectorAll('.ab-tabs button'), button => button.textContent?.replace(/\d+$/, ''))).toEqual(['Agent 配置','Skills','MCP','知识库']);
    await fill('Agent 名称', '最新客服');
    await click('预览');
    const dialog = document.querySelector('[role="dialog"]')!;
    for (const text of ['共 3 个智能体','主从协作','最新客服','订单客服','配送客服','跟踪配送','物流追踪','订单查询','资源暂不可用','知识库','未挂载','A2UI 动态交互卡片','未开启'])
      expect(dialog.textContent).toContain(text);
    expect(dialog.textContent).not.toContain('客户偏好');
    expect(dialog.textContent).not.toContain('retired-mcp');
    expect([...dialog.querySelectorAll('.ab-roster small')].map(n=>n.textContent)).toEqual(['执行模型 · B','执行模型 · B','执行模型 · A']);
    await click('继续编辑');
    expect(field('Agent 名称').value).toBe('最新客服');
    expect(writes).toEqual([]);
  });

  it('首页支持开启 A2UI 动态交互卡片并挂载已发布卡片，在预览与保存中生效', async () => {
    vi.useFakeTimers();
    serve(({body, key}) => {
      if (body.action !== 'save') throw Error('意外操作');
      return Response.json({...session, revision:2, lastRequestKey:key, draft:body.draft, saved:body.draft});
    });
    await mount({...session, saved:draft});
    await flush(() => field('启用 A2UI 动态交互卡片').click());
    await advance(30);
    expect(host.textContent).toContain('挂载已发布卡片（可选，已选 0 / 12）');
    expect(host.textContent).toContain('账户总览');
    const cardCheckbox = host.querySelector('.as-builder-a2ui-guides input[type="checkbox"]') as HTMLInputElement;
    await flush(() => cardCheckbox.click());
    expect(host.textContent).toContain('挂载已发布卡片（可选，已选 1 / 12）');
    await click('预览');
    await advance(30);
    const dialog = document.querySelector('[role="dialog"]')!;
    expect(dialog.textContent).toContain('A2UI 动态交互卡片');
    expect(dialog.textContent).toContain('账户总览');
    await click('继续编辑');
    await click('保存 Agent');
    expect(writes.map(w => w.body)).toEqual([{action:'save',revision:1,draft:{...draft,
      execution:initialExecution(), a2uiEnabled:true, a2uiCardIds:['22222222-2222-4222-8222-222222222222']}}]);
  });

  it('发送消息或保存出错时就近展示在对应区域且不推挤整页，未传附件时不显示文件提示', async () => {
    index.sandboxMode = 'required';
    serve(({body}) => {
      if (body.action === 'message') {
        return Response.json({error: 'BUILDER_RUNTIME_UNAVAILABLE'}, {status: 503});
      }
      return Response.json({error: 'BUILDER_MODEL_UNAVAILABLE'}, {status: 409});
    });
    await mount({...session, saved:draft});
    expect(host.textContent).not.toContain('仅本轮可读写文件');
    await fill('补充 Agent 创建要求', '把账户总览的卡片绑定上');
    await click('发送补充要求');
    const chat = host.querySelector('.ab-chat')!;
    const editor = host.querySelector('.ab-editor')!;
    const chatNotice = chat.querySelector('.ab-notice-slot--chat');
    expect(chatNotice?.textContent).toContain('创建助手的运行服务暂不可用');
    expect(chatNotice?.nextElementSibling?.classList.contains('ab-composer')).toBe(true);
    expect(editor.querySelector('.ab-error')).toBeNull();
    expect(host.querySelector('.ab-workspace > .ab-notice-slot')).toBeNull();
    expect(field('补充 Agent 创建要求').value).toBe('把账户总览的卡片绑定上');
    await click('关闭错误提示');
    expect(chat.querySelector('.ab-error')).toBeNull();

    await fill('Agent 名称', '新名字');
    await click('保存 Agent');
    expect(editor.querySelector('.ab-notice-slot--editor .ab-error')?.textContent).toContain('所选对话模型不可用');
    expect(chat.querySelector('.ab-error')).toBeNull();
  });

  it.each([true, false])('重新打开已保存的主从草稿时按原授权提示，原授权为 %s', async granted => {
    serve(() => { throw Error('预览不应提交'); });
    const execution = {...initialExecution(), collaboration:'supervisor' as const,
      members:[{id:'shipping', name:'配送客服', role:'查询包裹', deploymentId:''}]};
    const saved = {...draft, execution};
    const application = {application:{id:'saved'},draft:{definition:{
      execution:{collaboration:'supervisor'},
      members:[{key:'main',allowTargets:granted ? ['member_shipping'] : []},{key:'member_shipping'}],
    }}} as Session['application'];
    await mount({...session, saved, draft:saved, application});
    await click('预览');
    const dialog = document.querySelector('[role="dialog"]')!;
    expect(dialog.textContent).toContain('配送客服');
    expect(dialog.textContent?.includes('委派授权')).toBe(!granted);
    expect(writes).toEqual([]);
  });

  it('助手提出主从协作时先显示职责，确认后才纳入预览', async () => {
    const execution = {...initialExecution(), collaboration:'supervisor' as const,
      members:[{id:'shipping', name:'配送客服', role:'查询包裹', deploymentId:''}]};
    const pending:Session = {...session, pending:{execution}, turns:[{input:'增加配送客服',reply:'',state:'pending',summary:['待确认 · 主从协作']}]};
    serve(({key}) => Response.json({...session, revision:2, draft:{...draft,execution}, lastRequestKey:key}));
    await mount(pending);
    expect(host.querySelector('.ab-summary')?.textContent).toContain('配送客服 · 查询包裹 · 沿用入口执行模型');
    await click('预览');
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('共 1 个智能体');
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('待确认的修改尚未应用');
    await click('关闭预览');
    await click('确认修改');
    await click('预览');
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('共 2 个智能体');
    expect(writes.map(w => w.body.action)).toEqual(['approve']);
  });

  it.each(['pi','google-adk','agentscope'] as const)('%s 由主智能体委派，保存和预览只包含成员执行模型', async runtime => {
    index.sandboxMode='execution';
    serve(({body,key}) => {
      if (body.action !== 'save') throw Error('意外提交');
      return Response.json({...session,revision:2,lastRequestKey:key,draft:body.draft,saved:body.draft});
    });
    await mount({...session,draft:{...draft,runtime,deploymentId:null}});
    expect(host.textContent).not.toMatch(/决策模型|编排模型/);
    expect(button('首页 Agent 模型连接').textContent).toBe('使用默认模型');
    expect(host.querySelector('[aria-label="使用 JEV 决策"]')).toBeNull();
    expect(host.textContent).not.toMatch(/\bJEV\b/i);
    await flush(() => field('主从协作').click());
    await click('添加子智能体');
    await fill('子智能体 1 名称','咨询');
    await click('子智能体 1 模型');
    await flush(() => [...document.querySelectorAll<HTMLButtonElement>('[role="option"]')].find(el=>el.textContent==='业务模型 · B')!.click());
    await click('添加子智能体');
    await fill('子智能体 2 名称','售后');
    await click('预览');
    expect(document.querySelector('[role=dialog]')?.textContent).not.toMatch(/决策模型|编排模型/);
    const rows=[...document.querySelectorAll('.ab-roster li')].map(el=>el.textContent);
    expect(rows).toHaveLength(3);
    expect(rows[1]).toContain('执行模型 · B');
    expect(rows[2]).toContain('执行模型 · 使用默认模型');
    await click('继续编辑');
    await click('保存 Agent');
    expect(writes).toHaveLength(1);
    expect(writes[0].body).not.toHaveProperty('draft.execution.modelRoles');
    expect(writes[0].body).toMatchObject({action:'save',draft:{runtime,deploymentId:null,execution:{
      collaboration:'supervisor',
      members:[{name:'咨询',deploymentId:target},{name:'售后',deploymentId:''}],
    }}});
  });

  it('旧版主从成员通过手动同步和保存一起提交，成员可沿用入口执行模型', async () => {
    let synced = {...session};
    serve(({key,body}) => {
      if (body.action !== 'edit' && body.action !== 'save') throw Error('意外请求');
      synced = {...synced, revision:body.revision+1, draft:body.draft ?? synced.draft, lastRequestKey:key};
      return Response.json(synced);
    });
    await mount(session);
    await flush(() => host.querySelector<HTMLInputElement>('[aria-label="主从协作"]')!.click());
    for (const [i, name] of ['客服一','客服二'].entries()) {
      await click('添加子智能体');
      await fill('子智能体 '+(i+1)+' 名称', name);
      await fill('子智能体 '+(i+1)+' 职责', '解答'+name+'负责的问题');
    }
    await advance(1000);
    await click('保存 Agent');
    expect(writes.map(w => w.body.action)).toEqual(['edit','save']);
    const expected = { collaboration:'supervisor',leader:'',members:[{name:'客服一',deploymentId:''},{name:'客服二',deploymentId:''}] };
    expect(writes[0].body).toMatchObject({draft:{execution:expected}});
    expect(writes[1].body).toEqual({action:'save',revision:2});
    expect(synced.draft.execution).toMatchObject(expected);
  });

  it('首页创建助手模型按部署 ID 选中默认项，同名连接能区分', async () => {
    index.models = [
      { id: assistant, name: 'gpt-6-astra', model: 'gpt-6-astra' },
      { id: target, name: 'gpt-6-astra', model: 'chat-b' },
    ];
    index.defaultDeploymentId = target;
    serve(({url, key}) => Response.json({...session, id: url.split('/').pop(), lastRequestKey: key, builderDeploymentId: target}));
    await mount();
    expect(button('创建助手模型').textContent).toBe('gpt-6-astra · chat-b');
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    expect(writes[0].body).toMatchObject({action: 'start', builderDeploymentId: target});
  });

  it('示例只预填，编辑后手动发送时自动使用唯一可用模型', async () => {
    index.models = [models[0]];
    index.defaultDeploymentId = null;
    serve(({url, key}) => Response.json({...session, id: url.split('/').pop(), lastRequestKey: key}));
    await mount();
    expect(host.querySelector('.ab-hint')).toBeNull();
    const shortcut = button('创建一个客服 Agent');
    await flush(() => { shortcut.click(); shortcut.click(); });
    expect(writes).toHaveLength(0);
    expect(field('描述 Agent 创建需求').value).toBe('创建一个客服 Agent');
    expect(document.activeElement).toBe(field('描述 Agent 创建需求'));
    await fill('描述 Agent 创建需求', '创建一个客服 Agent，支持查单');
    await click('创建 Agent');
    expect(writes).toHaveLength(1);
    expect(writes[0].body).toMatchObject({action: 'start', input:'创建一个客服 Agent，支持查单', builderDeploymentId: assistant});
  });

  it.each([
    { state: '没有连接', available: [] },
    { state: '有其他连接', available: models },
  ])('默认连接不可用且$state，提示去模型管理，不擅自切换模型', async ({available}) => {
    index.models = available;
    index.defaultDeploymentId = 'unavailable';
    serve(() => { throw Error('无可用默认模型时不应提交'); });
    await mount();
    await click('创建一个客服 Agent');
    expect(host.querySelector('.ab-hint')?.textContent).toContain('「模型管理」');
    expect(button('创建 Agent').disabled).toBe(true);
    await flush(() => field('描述 Agent 创建需求').dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', bubbles:true})));
    expect(writes).toHaveLength(0);
  });

  it.each([
    ['AGENT_MODEL_PROTOCOL_UNSUPPORTED', '接口协议'],
    ['AGENT_MODEL_ADAPTER_UNSUPPORTED', '协议适配器'],
    ['AGENT_FULL_URL_ENDPOINT_UNSUPPORTED', '地址模式'],
    ['AGENT_CHAT_MODEL_REQUIRED', '聊天模型'],
  ])('模型不兼容时提示检查对应配置，保留输入并允许重新选择 %s', async (code, setting) => {
    serve(() => Response.json({error: code}, {status: 422}));
    await mount();
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    const message = host.querySelector('.ab-error[role="alert"]')?.textContent;
    expect(message).toContain('「模型管理」');
    expect(message).toContain(setting);
    expect(message).not.toContain(code);
    if (code.startsWith('AGENT_MODEL_')) {
      expect(message).toContain('OpenAI Chat Completions');
      expect(message).toContain('OpenAI Responses');
    }
    expect(button('创建助手模型').disabled).toBe(false);
    expect(button('创建助手模型').textContent).toContain('创建模型');
    expect(field('描述 Agent 创建需求').value).toBe('创建客服');
    expect(button('创建 Agent').disabled).toBe(false);
    expect(writes).toHaveLength(1);
  });

  it('多个模型无默认时禁止发送，刷新读到默认后保留输入，首轮澄清不虚构草稿', async () => {
    index.defaultDeploymentId = null;
    serve(({url,key}) => Response.json({...session, id:url.split('/').pop(), lastRequestKey:key, mode:'step', draft:emptyDraft()}));
    await mount();
    await fill('描述 Agent 创建需求', '创建一个开票 Agent');
    expect(button('创建 Agent').disabled).toBe(true);
    expect(host.querySelector('.ab-hint')?.textContent).toContain('「模型管理」');
    expect(writes).toHaveLength(0);
    index.defaultDeploymentId = assistant;
    await click('刷新模型');
    await flush();
    expect(host.querySelector('.ab-hint')).toBeNull();
    await click('创建 Agent');
    expect(writes).toHaveLength(1);
    expect(writes[0].body).toEqual({action:'start', revision:0, input:'创建一个开票 Agent', mode:'step', builderDeploymentId:assistant});
    expect(writes[0].key).toMatch(/^[0-9a-f-]{36}$/);
    expect(writes[0].url).toBe(path + '/' + new URLSearchParams(location.search).get('builder'));
    expect(field('Agent 名称').value).toBe('');
    expect(host.textContent).toContain('请提供业务范围');
    expect(host.textContent).not.toContain('已更新草稿');
    expect(button('保存 Agent').disabled).toBe(true);
  });

  it('新会话使用最新默认模型，更新默认不改变已有会话或右侧 Agent 模型', async () => {
    index.defaultDeploymentId = target;
    serve(({url,key,body}) => Response.json({...session,id:url.split('/').pop(),lastRequestKey:key,
      builderDeploymentId:body.action==='start' ? body.builderDeploymentId : assistant}));
    await mount();
    const refresh = async (deployment:string) => {
      index.defaultDeploymentId = deployment;
      await act(async () => { await client.invalidateQueries({queryKey:['agent-builder']}); });
      await flush();
    };
    await refresh(assistant);
    await fill('描述 Agent 创建需求', '创建发票审核员');
    await click('创建 Agent');
    await flush();
    expect(writes[0].body).toMatchObject({action:'start',builderDeploymentId:assistant});
    expect(button('首页 Agent 模型连接').textContent).toContain('业务模型');
    await refresh(target);
    expect(host.querySelector('.ab-chat header')?.textContent).toContain('创建模型');
    expect(button('首页 Agent 模型连接').textContent).toContain('业务模型');
    expect(writes).toHaveLength(1);
    await click('新建会话');
    await flush();
    await click('创建一个客服 Agent');
    expect(writes).toHaveLength(1);
    await click('创建 Agent');
    expect(writes[1].body).toMatchObject({action:'start',input:'创建一个客服 Agent',builderDeploymentId:target});
    expect(field('补充 Agent 创建要求').value).toBe('');
  });

  it('读取内置智能体的实际配置，只在首页助手下展示可查看的操作记录', async () => {
    const home = {id:'agent-builder',name:'Agent 创建助手',engine:'AgentScope',version:'1.0',systemPrompt:'整理首页需求',tools:['提出草稿修改']};
    const skill = {id:'skill-builder',name:'Skill 创建助手',engine:'AgentScope',version:'1.1',systemPrompt:'编写 SKILL.md',tools:['整理物料']};
    const designer = {id:'a2ui-builder',name:'卡片设计助手',engine:'AgentScope',version:'1.0',systemPrompt:'设计 A2UI 卡片',tools:[]};
    const seed = {id:'evaluation-seed',name:'种子问题生成助手',engine:'AgentScope',version:'1.3',systemPrompt:'从文档中提取场景',tools:[]};
    const judge = {id:'evaluation',name:'评测助手',engine:'AgentScope',version:'1.2',systemPrompt:'按评测标准评分',tools:[]};
    vi.stubGlobal('fetch', async () => Response.json({...home, models, defaultDeploymentId:assistant,
      sandboxMode:'execution', agents:[judge, designer, skill, seed, home],
      activity:[{sessionId:'home-session',action:'save',status:'succeeded',createdAt:'2026-12-14T00:00:00Z'}],
    }));
    await flush(() => root.render(<QueryClientProvider client={client}><BuiltinAgents/></QueryClientProvider>));
    await flush();
    const cards = Array.from(host.querySelectorAll('article'));
    expect(cards).toHaveLength(5);
    expect(host.textContent).toContain('卡片配置');
    for (const agent of [home, skill, designer, seed, judge]) {
      const card = cards.find(el => el.querySelector('h3')?.textContent?.includes(agent.name));
      expect(card?.textContent).toContain(agent.systemPrompt);
      expect(card?.querySelector('header')?.textContent).not.toContain(agent.version);
      for (const toolName of agent.tools) expect(card?.textContent).toContain(toolName);
      if (agent.id === 'agent-builder') {
        expect(card?.textContent).toContain('会话 home-session');
        expect(card?.querySelector('button')?.textContent).toContain('查看详情');
      } else {
        expect(card?.textContent).not.toMatch(/home-session|智能确认|整理首页需求/);
      }
    }
    expect(host.textContent).toContain('评测中心');
    expect(host.textContent).not.toMatch(/会话权限|智能确认|默认模型|当前空间可用的模型|创建模型|沙箱范围/);
    expect(host.querySelector('input,textarea,select')).toBeNull();
    expect(host.querySelectorAll('button')).toHaveLength(1);
  });

  it.each(['required','execution','off',undefined])('旧平台返回 %s 时也不把会话策略和空间模型当成助手资源', async sandboxMode => {
    vi.stubGlobal('fetch', async () => Response.json({name:'创建助手',engine:'AgentScope',sandboxMode,
      models,version:'1.0',systemPrompt:'配置建议',tools:[],activity:[]}));
    await flush(() => root.render(<QueryClientProvider client={client}><BuiltinAgents/></QueryClientProvider>));
    await flush();
    expect(host.querySelectorAll('article')).toHaveLength(1);
    expect(host.textContent).not.toMatch(/评测助手|Skill 创建助手/);
    expect(host.textContent).toContain('配置建议');
    expect(host.textContent).not.toMatch(/创建助手隔离策略|仅执行时隔离|沙箱范围|当前空间可用的模型|默认模型|会话权限/);
    expect(host.querySelector('input,select,button')).toBeNull();
  });

  it('管理员只读页查询运行环境，拒绝访问时不展示模拟信息', async () => {
    const fetch = vi.fn(async () => Response.json({message:'访问被拒绝'}, {status:403}));
    vi.stubGlobal('fetch', fetch);
    await flush(() => root.render(<QueryClientProvider client={client}><BuiltinAgents/></QueryClientProvider>));
    await flush();
    expect(host.textContent).toContain('访问被拒绝');
    expect(host.textContent).not.toMatch(/系统提示词与资源|系统提示词与工具/);
    expect(fetch).toHaveBeenCalledWith('/api/agent-builder/builtin', expect.objectContaining({credentials:'same-origin'}));
    expect(fetch).toHaveBeenCalledTimes(1);
  });
});
