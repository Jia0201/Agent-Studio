// @vitest-environment jsdom
// Exercise the real composer, editor and API client against controlled HTTP responses.
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { StudioHome } from '../StudioHome';
import {initialExecution} from '@/features/agents/creation/execution';
import {draftChanged, emptyDraft, type Command, type Session, type SessionIndex } from '../builder/session';
import { BuiltinAgents } from '@/features/settings/BuiltinAgents';

const id = '00000000-0000-4000-8000-000000000001';
const assistant = '00000000-0000-4000-8000-000000000002';
const target = '00000000-0000-4000-8000-000000000003';
const mcp = '00000000-0000-4000-8000-000000000004';
const path = '/api/agent-builder/sessions';
const models = [{id: assistant, name: '创建模型', model: 'A'}, {id: target, name: '业务模型', model: 'B'}];
const draft = {...emptyDraft(), name: '订单专员', deploymentId: target, systemPrompt: '保留发票原文'};
const session: Session = {
  id, revision: 1, mode: 'smart', builderDeploymentId: assistant, draft,
  turns: [{input:'需求', reply:'请提供业务范围', state:'answered', summary:[]}],
};
type Write = {url: string; key: string; accept: string | null; body: Command & {revision: number}};
let writes: Write[];
let reads: string[];
let index: SessionIndex;
let root: Root;
let client: QueryClient;
let host: HTMLDivElement;
const onHref = vi.fn();
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  window.history.replaceState(null, '', '/home');
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: {queries: {retry: false, gcTime: 0}} });
  client.setQueryData(['actor'], { userId: 'test-user', workspaceId: 'test-workspace' });
  index = { preference: 'step', models, defaultDeploymentId: assistant, items: [
    {id, mode: 'smart', name: draft.name, updatedAt: '2026-12-01T12:30:00Z', revision: 1},
  ]};
  onHref.mockReset();
  reads = [];
  writes = [];
});
afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});
function serve(post: (request: Write) => Response|Promise<Response>, read = () => Response.json(session)) {
  vi.stubGlobal('fetch', async (input: string, init?: RequestInit) => {
    if (init?.method === 'POST') {
      const headers = new Headers(init.headers);
      const request = { url: input, accept:headers.get('Accept'), key: headers.get('Idempotency-Key')!, body: JSON.parse(String(init.body)) };
      writes.push(request);
      return post(request);
    }
    reads.push(input);
    if (input === path) return Response.json(index);
    if (input === '/api/agent-session-files') return Response.json({enabled:true,scriptFiles:true});
    if (input.startsWith(path + '/')) return read();
    if (input === '/api/knowledge-bases') return Response.json({
      items:[{id:'11111111-1111-4111-8111-111111111111',revision:'3',name:'售后政策',documentCount:2,canManage:false}],
      scripts:[],sandboxEnabled:false,
    });
    if (input === '/api/agent-resources') return Response.json({items: [
      {id:'orders', versionId:mcp, type:'mcp', name:'订单查询', currentRevision:1},
      {id:'shipping', versionId:'shipping-v2', type:'skill', name:'物流追踪', currentRevision:2},
      {id:'preference', versionId:'pref-v1', type:'memory', name:'客户偏好', currentRevision:1},
    ]});
    if (input === '/api/deployments') return Response.json(models.map(m => ({
      ...m, config: {model: m.model, capabilities: { operations: ['chat'] }},
    })));
    if (input.endsWith('section=totals')) return Response.json({cards:{total:0,published:0}, applications:{total:0,published:0,draft:0}});
    if (input.endsWith('section=activity')) return Response.json({recentRuns:[]});
    return Response.json({items:[]});
  });
}
async function flush(action?: () => void) {
  await act(async () => {
    action?.();
    if (vi.isFakeTimers()) await vi.advanceTimersByTimeAsync(15);
    else await new Promise(resolve => setTimeout(resolve, 15));
  });
}
async function renderHome(initialSession?: Session) {
  await flush(() => root.render(<QueryClientProvider client={client}>
    <StudioHome active onHref={onHref} onNavigate={() => {}} deployments={[]} initialSession={initialSession}/>
  </QueryClientProvider>));
  await flush();
}
async function openSessionLink(sessionId: string) {
  window.history.replaceState(null, '', '/home?builder=' + sessionId);
  await renderHome();
}
async function mount(initialSession?: Session) {
  await renderHome(initialSession);
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']});
}
function advance(ms=1000) {
  return act(async () => {await vi.advanceTimersByTimeAsync(ms);});
}
function deferredEdit() {
  let resolve!: (r:Response) => void;
  const pending = new Promise<Response>(done => {resolve = done;});
  return {pending, resolve};
}
function button(name: string) {
  const node = [...document.querySelectorAll('button')].find(el =>
    el.getAttribute('aria-label') === name || el.textContent?.trim() === name);
  if (!node) throw Error('找不到按钮 ' + name + '，页面内容 ' + host.textContent);
  return node;
}
const click = (name: string) => flush(() => button(name).click());
function field(name: string) {
  const input = host.querySelector<HTMLInputElement | HTMLTextAreaElement>('[aria-label="' + name + '"]');
  if (!input) throw Error('找不到输入框 ' + name);
  return input;
}
function fill(name: string, value: string) {
  return flush(() => {
    const input = field(name);
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(input), 'value')!.set!.call(input, value);
    input.dispatchEvent(new Event('input', {bubbles:true}));
  });
}

describe('首页正式创建会话', () => {
  it('默认模型后台刷新期间不插入提示行，也不允许误发', async () => {
    const pending = deferredEdit();
    client.setQueryData(['agent-builder','sessions','test-user','test-workspace'], {...index, defaultDeploymentId: assistant});
    serve(() => { throw Error('模型未就绪时不应创建会话'); });
    const read = fetch;
    const delayed = vi.fn((input: RequestInfo | URL, init?: RequestInit) =>
      input === path ? pending.pending : read(input, init));
    vi.stubGlobal('fetch', delayed);
    await renderHome();
    expect(delayed.mock.calls.some(([url]) => url === path)).toBe(true);
    expect(host.textContent).not.toContain('正在读取创建助手模型');
    expect(host.querySelector('.ab-hint')).toBeNull();
    await click('创建一个客服 Agent');
    expect(button('创建 Agent').disabled).toBe(true);
    await flush(() => pending.resolve(Response.json({...index, defaultDeploymentId: assistant})));
    expect(button('创建 Agent').disabled).toBe(false);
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
    await click('移除附件 需求.txt');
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
    const at = '2026-12-15T05:03:08Z';
    const records = [{step:'accepted',at},{step:'catalog',at,models:2,skills:1,mcp:1,memory:0}];
    await flush(() => push({type:'progress',record:records[0]}));
    expect(host.textContent).toContain('收到，我会先核对当前配置和可用资源。');
    expect(host.textContent).not.toContain('请先处理上方的变更');
    expect(field('补充 Agent 创建要求').placeholder).toBe('创建助手回复中…');
    await flush(() => push({type:'progress',record:{...records[1],internal:'PRIVATE'}}));
    expect(host.textContent).toContain('模型 2 · Skills 1 · MCP 1 · 记忆 0');
    expect(host.textContent).not.toContain('PRIVATE');
    expect(host.textContent).not.toContain('已调用模型');
    expect(host.textContent).not.toContain('未执行脚本');
    const part = encoder.encode(': keep-alive\n\ndata: {"type":"delta","text":"售后"}\n\n');
    await flush(() => output.enqueue(part.slice(0,-6)));
    expect(host.querySelector('.ab-reply-stream')).toBeNull();
    await flush(() => output.enqueue(part.slice(-6)));
    expect(host.querySelector('.ab-reply-stream')?.textContent).toBe('售后');
    await flush(() => push({type:'delta',text:'专员'}));
    expect(host.querySelector('.ab-reply-stream')?.textContent).toBe('售后专员');
    expect(field('Agent 名称').value).toBe(initial ? '' : draft.name);
    const done = {...session,id:writes[0].url.split('/').pop(),revision:initial ? 1 : 2,lastRequestKey:writes[0].key,
      draft:{...draft,name:'新助手'},turns:[{input:'创建售后助手',reply:'售后专员处理咨询',state:'applied',summary:[],
        records:[...records,{step:'reply',at},{step:'validated',at}],environment:'agentscope',tools:[],scripts:[]}]};
    await flush(() => push({type:'done',session:done}));
    expect(field('Agent 名称').value).toBe('新助手');
    expect(host.querySelector('details.ab-records')?.hasAttribute('open')).toBe(false);
    expect(host.textContent).toContain('执行记录 · 4');
    expect(host.textContent).toContain('本轮未执行脚本');
    expect(host.querySelector('.ab-log')?.textContent?.split('售后专员')).toHaveLength(2);
    expect(host.querySelector('.ab-reply-stream')).toBeNull();
    expect(writes).toHaveLength(1);
  });

  it.each(['required','execution'] as const)('只有本轮核验后的进度才显示 %s，收到关闭回执再回看 Harness 执行记录', async mode => {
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
    expect(host.textContent).toContain('已确认'+isolation);
    expect(host.textContent).not.toContain('PRIVATE');
    for (const record of records.slice(2,4)) await push({type:'progress',record});
    expect(host.textContent).toContain('正在确认'+active+'关闭');
    expect(host.textContent).not.toContain('已确认'+active+'关闭');
    for (const record of records.slice(4)) await push({type:'progress',record});
    const turn = {input:'继续',reply:'已处理',state:'answered',summary:[],records,
      environment,runner:'harness',tools:[],scripts:[]};
    await push({type:'done',session:{...session,revision:2,lastRequestKey:writes[0].key,turns:[...session.turns,turn]}});
    expect(host.querySelector('.ab-records footer')?.textContent).toContain('AgentScope Harness · '+isolation);
    expect(host.textContent).toContain('已确认'+active+'关闭');
    if (mode === 'execution') expect(host.textContent).not.toContain('整会话隔离');
    expect(host.textContent).toContain('本轮未执行脚本');
    expect(host.textContent).not.toContain('核对结果');
    expect(writes).toHaveLength(1);
  });

  it.each(['runner','order','receipt','replay'])('拒绝无效的隔离证明 %s，保留原草稿供核对', async reason => {
    const at = '2026-12-15T05:03:08Z';
    const runtime = {step:'runtime',at,environment:'sandbox',runner:'harness'};
    const records = reason === 'order' ? [runtime,{step:'sandbox_closed',at}] :
      [{...runtime,runner:reason === 'runner' ? 'PRIVATE' : 'harness'}];
    serve(({key}) => {
      const done = {type:'done',session:{...session,revision:2,lastRequestKey:key,draft:{...draft,name:'修改后'},
        turns:[{...session.turns[0],environment:'sandbox',runner:'harness',records}]}};
      if (reason === 'replay') return Response.json(done.session);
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

  it.each(['disconnected','wrongKey','error','badRecord','invalidCount','sandbox','runtime','cleanup','failed'])('回复流异常 %s 保留原输入，不重放请求', async reason => {
    serve(() => {
      const frame = reason==='wrongKey' ? {type:'done',session:{...session,lastRequestKey:'another'}} :
        reason==='sandbox' ? {type:'error',status:503,error:'BUILDER_SESSION_SANDBOX_UNAVAILABLE'} :
        reason==='runtime' ? {type:'error',status:503,error:'BUILDER_RUNTIME_UNAVAILABLE'} :
        reason==='cleanup' ? {type:'error',status:502,error:'BUILDER_SANDBOX_CLEANUP_UNCONFIRMED'} :
        reason==='failed' ? {type:'error',status:502,error:'BUILDER_SANDBOX_EXECUTION_FAILED'} :
        reason==='badRecord' ? {type:'progress',record:{step:'PRIVATE',at:'2026-12-15T05:03:08Z'}} :
        reason==='invalidCount' ? {type:'progress',record:{step:'catalog',at:'2026-12-15T05:03:08Z',skills:-1}} :
        reason==='error' ? {type:'error',status:502,error:'BUILDER_INVALID_PROPOSAL'} : {type:'delta',text:'片段'};
      return new Response('data: '+JSON.stringify(frame)+'\n\n',{headers:{'Content-Type':'text/event-stream'}});
    });
    await mount(session);
    await fill('补充 Agent 创建要求','添加物流专员');
    await click('发送补充要求');
    await advance(5000);
    expect(field('补充 Agent 创建要求').value).toBe('添加物流专员');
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
    for (const text of ['共 3 个智能体','主从协作','最新客服','订单客服','配送客服','跟踪配送','物流追踪','订单查询','客户偏好','资源暂不可用','知识库','未挂载'])
      expect(dialog.textContent).toContain(text);
    expect(dialog.textContent).not.toContain('retired-mcp');
    expect([...dialog.querySelectorAll('.ab-roster small')].map(n=>n.textContent)).toEqual(['执行模型 · B','执行模型 · B','执行模型 · A']);
    await click('继续编辑');
    expect(field('Agent 名称').value).toBe('最新客服');
    expect(writes).toEqual([]);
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

  it.each(['pi','google-adk','agentscope'] as const)('%s 在执行时隔离下支持独立决策、编排和多个执行模型', async runtime => {
    index.sandboxMode='execution';
    serve(({body,key}) => {
      if (body.action !== 'save') throw Error('意外提交');
      return Response.json({...session,revision:2,lastRequestKey:key,draft:body.draft,saved:body.draft});
    });
    await mount({...session,draft:{...draft,runtime,deploymentId:null}});
    expect(button('决策模型').textContent).toBe('使用默认模型');
    expect(button('编排模型').textContent).toBe('使用默认模型');
    expect(button('首页 Agent 模型连接').textContent).toBe('使用默认模型');
    expect(host.querySelector('[aria-label="使用 JEV 决策"]')).toBeNull();
    expect(host.textContent).not.toMatch(/\bJEV\b/i);
    await click('决策模型');
    await click('创建模型 · A');
    await click('编排模型');
    await click('业务模型 · B');
    await flush(() => field('主从协作').click());
    await click('添加子智能体');
    await fill('子智能体 1 名称','咨询');
    await click('子智能体 1 模型');
    await flush(() => [...document.querySelectorAll<HTMLButtonElement>('[role="option"]')].find(el=>el.textContent==='业务模型 · B')!.click());
    await click('添加子智能体');
    await fill('子智能体 2 名称','售后');
    await click('预览');
    expect(document.querySelector('.ab-role-summary')?.textContent).toContain('决策模型创建模型 · A编排模型业务模型 · B');
    const rows=[...document.querySelectorAll('.ab-roster li')].map(el=>el.textContent);
    expect(rows).toHaveLength(3);
    expect(rows[1]).toContain('执行模型 · B');
    expect(rows[2]).toContain('执行模型 · 使用默认模型');
    await click('继续编辑');
    await click('保存 Agent');
    expect(writes).toHaveLength(1);
    expect(writes[0].body).toMatchObject({action:'save',draft:{runtime,deploymentId:null,execution:{
      collaboration:'supervisor',modelRoles:{decisionType:'llm',decisionDeploymentId:assistant,orchestrationDeploymentId:target},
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

  it('首页不提供创建助手模型选项，同名连接按默认部署 ID 发送', async () => {
    index.models = [
      { id: assistant, name: 'gpt-6-astra', model: 'gpt-6-astra' },
      { id: target, name: 'gpt-6-astra', model: 'chat-b' },
    ];
    index.defaultDeploymentId = target;
    serve(({url, key}) => Response.json({...session, id: url.split('/').pop(), lastRequestKey: key, builderDeploymentId: target}));
    await mount();
    expect(host.querySelector('[aria-label="创建助手模型"]')).toBeNull();
    expect(host.querySelector('.ab-initial')?.textContent).not.toContain('gpt-6-astra');
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    expect(writes[0].body).toMatchObject({action: 'start', builderDeploymentId: target});
  });

  it('未指定默认且只有一个可用模型时自动使用该模型', async () => {
    index.models = [models[0]];
    index.defaultDeploymentId = null;
    serve(({url, key}) => Response.json({...session, id: url.split('/').pop(), lastRequestKey: key}));
    await mount();
    expect(host.querySelector('.ab-hint')).toBeNull();
    await click('创建一个客服 Agent');
    await click('创建 Agent');
    expect(writes[0].body).toMatchObject({action: 'start', builderDeploymentId: assistant});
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
  ])('模型不兼容时提示检查对应配置，保留输入且不出现临时选项 %s', async (code, setting) => {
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
    expect(host.querySelector('[aria-label="创建助手模型"]')).toBeNull();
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
    await click('创建一个客服 Agent');
    await click('创建 Agent');
    expect(writes[1].body).toMatchObject({action:'start',builderDeploymentId:target});
  });

  it('连续手输仅更新一次会话，后续消息直接使用已同步版本', async () => {
    const manual = {...draft,name:'专属开票员',systemPrompt:'保留原始凭证'};
    serve(({body,key}) => Response.json({...session,draft:manual,revision:body.revision+1,lastRequestKey:key}));
    await mount(session);
    await fill('Agent 名称','专属');
    await advance(300);
    await fill('Agent 名称',manual.name);
    expect(host.querySelector('label[for="builder-prompt"]')?.textContent).toBe('主智能体描述');
    expect(host.querySelector('.ab-prompt-label [aria-label="选择提示词"]')).toBeNull();
    expect(button('复制主智能体描述').disabled).toBe(false);
    await fill('主智能体描述',manual.systemPrompt);
    await advance(500);
    expect(writes).toHaveLength(0);
    await advance();
    expect(writes.map(w=>w.body)).toEqual([{action:'edit',revision:1,draft:manual}]);
    expect(host.textContent).toContain('会话已同步');
    await fill('补充 Agent 创建要求','按当前配置梳理');
    await click('发送补充要求');
    expect(writes[1].body).toEqual({action:'message',revision:2,input:'按当前配置梳理'});
    await advance();
    expect(writes).toHaveLength(2);
  });

  it('同步途中仍可输入，点击发送等待原回执并携带较晚修改，不会重复提交', async () => {
    const first = deferredEdit();
    const newest = {...draft,name:'最新名称'};
    serve(({body,key}) => body.action === 'edit' ? first.pending :
      Response.json({...session,draft:newest,revision:3,lastRequestKey:key}));
    await mount(session);
    await fill('Agent 名称','较早名称');
    await advance();
    expect(field('Agent 名称').disabled).toBe(false);
    await fill('Agent 名称',newest.name);
    await advance(3000);
    expect(writes).toHaveLength(1);
    await fill('补充 Agent 创建要求','补充说明');
    await click('发送补充要求');
    expect(writes).toHaveLength(1);
    await flush(()=>first.resolve(Response.json({...session,revision:2,draft:{...draft,name:'较早名称'},lastRequestKey:writes[0].key})));
    expect(writes[1].body).toEqual({action:'message',input:'补充说明',draft:newest,revision:2});
    expect(field('Agent 名称').value).toBe(newest.name);
    await advance();
    expect(writes).toHaveLength(2);
  });

  it('较早响应不会覆盖用户改回的值，保存使用最新内容和已同步的版本号', async () => {
    const first = deferredEdit();
    serve(({body,key})=>body.action==='edit' ? first.pending :
      Response.json({...session,revision:3,lastRequestKey:key,saved:draft,application:{application:{id:'saved'}}}));
    await mount(session);
    await fill('Agent 名称','临时名称');
    await advance();
    await fill('Agent 名称',draft.name);
    await click('保存 Agent');
    expect(writes).toHaveLength(1);
    await flush(()=>first.resolve(Response.json({...session,revision:2,draft:{...draft,name:'临时名称'},lastRequestKey:writes[0].key})));
    expect(field('Agent 名称').value).toBe(draft.name);
    expect(writes[1].body).toMatchObject({action:'save',revision:2,draft});
    expect(writes).toHaveLength(2);
  });

  it('返回首页前串行同步最后输入，打开其他会话不会串写旧草稿',async()=>{
    const first=deferredEdit();
    const nextId='00000000-0000-4000-8000-000000000005';
    index.items=[{...index.items[0],id:nextId,name:'新会话助手'}];
    serve(({body,key})=>writes.length===1 ? first.pending :
      Response.json({...session,revision:body.revision+1,lastRequestKey:key,draft:{...draft,name:'最后输入'}}),
      ()=>Response.json({...session,id:nextId,draft:{...draft,name:'新会话助手'}}));
    await mount(session);
    await fill('Agent 名称','早期输入');
    await advance();
    await fill('Agent 名称','最后输入');
    await click('返回首页');
    await flush(()=>first.resolve(Response.json({...session,revision:2,draft:{...draft,name:'早期输入'},lastRequestKey:writes[0].key})));
    expect(writes[1].body).toEqual({action:'edit',revision:2,draft:{...draft,name:'最后输入'}});
    expect(writes.every(w=>w.url===path+'/'+id)).toBe(true);
    await openSessionLink(nextId);
    await advance(3000);
    expect(field('Agent 名称').value).toBe('新会话助手');
    expect(writes).toHaveLength(2);
  });

  it('明确失败保留手改并暂停自动同步，允许手动重试',async()=>{
    const change={...draft,name:'失败后保留'};
    serve(({key})=>writes.length===1 ? Response.json({message:'拒绝编辑'},{status:422}) :
      Response.json({...session,draft:change,revision:2,lastRequestKey:key}));
    await mount(session);
    await fill('Agent 名称',change.name);
    await advance();
    await advance(5000);
    expect(field('Agent 名称').value).toBe(change.name);
    expect(writes).toHaveLength(1);
    await click('重新同步');
    expect(writes).toHaveLength(2);
    expect(writes[1].key).not.toEqual(writes[0].key);
    expect(writes[1].body).toEqual(writes[0].body);
    expect(host.textContent).toContain('会话已同步');
  });

  it('自动同步结果未知时不派发排队消息，原请求核对后继续同步较晚的输入',async()=>{
    const first=deferredEdit();
    const older={...draft,name:'已落库'};
    const newer={...draft,name:'更新的草稿'};
    serve(({key})=>writes.length===1 ? first.pending :
      Response.json({...session,revision:3,draft:newer,lastRequestKey:key}),
      ()=>Response.json({...session,revision:2,draft:older,lastRequestKey:writes[0].key}));
    await mount(session);
    await fill('Agent 名称',older.name);
    await advance();
    await fill('Agent 名称',newer.name);
    await fill('补充 Agent 创建要求','暂不派发');
    await click('发送补充要求');
    await flush(()=>first.resolve(Response.json({message:'处理中'},{status:504})));
    await advance(5000);
    expect(writes).toHaveLength(1);
    expect(field('补充 Agent 创建要求').value).toBe('暂不派发');
    await click('核对结果');
    expect(field('Agent 名称').value).toBe(newer.name);
    await advance();
    expect(writes.map(w=>w.body)).toEqual([{action:'edit',revision:1,draft:older},{action:'edit',revision:2,draft:newer}]);
  });

  it('刷新恢复旧会话和独立权限，手动字段随消息发出，资源待确认时不可保存，批准后可撤销', async () => {
    window.history.replaceState(null, '', '/home?builder=' + id);
    const manual = {...draft, systemPrompt:'手工开票说明'};
    const next = {...manual, mcpConnectionIds:[mcp]};
    const turn = {input:'添加工具', reply:'可以查询订单', summary:['关联工具']};
    serve(({body,key}) => {
      const updated = {...session, revision:body.revision+1, lastRequestKey:key, draft:manual};
      if (body.action === 'message') return Response.json({...updated, pending:{mcpConnectionIds:[mcp]}, turns:[{...turn,state:'pending'}]});
      if (body.action === 'approve') return Response.json({...updated, draft:next, undo:manual, turns:[{...turn,state:'applied'}]});
      return Response.json({...updated, turns:[{...turn,state:'undone'}]});
    });
    await mount();
    expect(reads).toContain(path + '/' + id);
    expect(button('草稿修改方式，智能确认')).toBeTruthy();
    await fill('主智能体描述','手工开票说明');
    await fill('补充 Agent 创建要求','添加工具');
    await click('发送补充要求');
    expect(writes[0].body).toEqual({action:'message',revision:1,input:'添加工具',draft:manual});
    expect(host.textContent).toContain('修改后的 MCP · 订单查询');
    expect(button('保存 Agent').disabled).toBe(true);
    expect(field('Agent 名称').disabled).toBe(true);
    await click('确认修改');
    await click('预览');
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('订单查询');
    await click('继续编辑');
    await click('撤销本次修改');
    expect(writes.slice(1).map(w => w.body)).toEqual([{action:'approve',revision:2},{action:'undo',revision:3}]);
    expect(new Set(writes.map(w => w.key)).size).toBe(3);
    expect(host.textContent).toContain('已撤销本次修改');
    expect(field('主智能体描述').value).toBe('手工开票说明');
  });

  it('拒绝不影响既有内容，手动保存只提交创建会话，由服务端返回的应用 ID 打开操场', async () => {
    const pending: Session = {...session, pending:{name:'提议'}, turns:[{state:'pending', input:'修改',summary:['改名']}]};
    serve(({body}) => {
      if (body.action === 'reject') return Response.json({...session, revision:2, turns:[{...pending.turns[0],state:'rejected'}]});
      if (body.action === 'save') return Response.json({
        ...session, revision:3, saved:body.draft, draft:body.draft, application:{application:{id:'real-id'}},
      });
      throw Error('unexpected');
    });
    await mount(pending);
    await click('拒绝');
    expect(field('Agent 名称').value).toBe(draft.name);
    await fill('Agent 名称', '新名字');
    await click('保存 Agent');
    expect(writes.map(w => w.body)).toEqual([{action:'reject',revision:1},{action:'save',revision:2,draft:{...draft,name:'新名字',execution:initialExecution()}}]);
    expect(writes.every(w => w.url === path + '/' + id)).toBe(true);
    expect(button('保存 Agent').disabled).toBe(true);
    await click('打开操场');
    expect(onHref).toHaveBeenCalledWith('/agents/members?application=real-id');
  });

  it('切换计划和团队后写入真实会话接口，服务端重排字段不应判定为未保存', async () => {
    serve(({body, key}) => {
      if(body.action !== 'save' || !body.draft?.execution) throw Error('保存缺少策略');
      const saved = { ...body.draft, execution:Object.fromEntries(Object.entries(body.draft.execution).reverse()) };
      return Response.json({...session, revision:2, lastRequestKey:key, draft:body.draft, saved, application:{application:{id:'saved-team'}}});
    });
    await mount({...session, saved:draft});
    expect(button('保存 Agent').disabled).toBe(true);
    await flush(() => field('计划执行').click());
    await flush(() => field('AI Teams').click());
    expect(button('保存 Agent').disabled).toBe(true);
    await click('添加成员');
    await fill('成员 1 名称', '交叉审核员');
    await fill('成员 1 职责', '核对收据');
    await flush(() => field('共享任务进度').click());
    await click('保存 Agent');
    expect(writes).toHaveLength(1);
    expect(writes[0].url).toBe(path + '/' + id);
    expect(writes[0].body).toMatchObject({action:'save', draft:{...draft, execution:{
      mode:'plan', collaboration:'teams', shareProgress:false, members:[{name:'交叉审核员',role:'核对收据'}],
    }}});
    expect(button('保存 Agent').disabled).toBe(true);
    await click('打开操场');
    expect(onHref).toHaveBeenCalledWith('/agents/members?application=saved-team');
    const saved = {...draft, execution:initialExecution()};
    expect(draftChanged({...session, saved, draft:{...saved,execution:{...saved.execution,maxTokens:0}}})).toBe(true);
  });

  it('模式更新和切换会话保留手动字段与未发送输入，不把输入保存到服务器', async () => {
    const edited = {...draft, name:'人工修改'};
    const saved = {...session, mode:'auto', revision:3, draft:edited};
    serve(({body}) => body.action === 'mode' ? Response.json({...session,revision:2,mode:'auto'}) : Response.json(saved), () => Response.json(saved));
    await mount(session);
    await fill('Agent 名称', '人工修改');
    await fill('补充 Agent 创建要求', '稍后发送');
    await click('草稿修改方式，智能确认');
    await flush(() => [...document.querySelectorAll('button')].find(b => b.textContent?.startsWith('自动修改'))!.click());
    expect(field('Agent 名称').value).toBe('人工修改');
    await click('新建会话');
    expect(button('草稿修改方式，自动修改')).toBeTruthy();
    expect(writes.map(w => w.body)).toEqual([{action:'mode',revision:1,mode:'auto'},{action:'edit',revision:2,draft:edited}]);
    await openSessionLink(id);
    expect(field('Agent 名称').value).toBe('人工修改');
    expect(field('补充 Agent 创建要求').value).toBe('稍后发送');
  });

  it('保存超时后禁止重复提交，只按原会话查询并以匹配的请求编号核对结果', async () => {
    serve(() => {throw new TypeError('network failed');}, () => Response.json({
      ...session, revision:2, lastRequestKey:writes[0].key, application:{application:{id:'existing'}}, saved:draft,
    }));
    await mount(session);
    await click('保存 Agent');
    expect(button('保存 Agent').disabled).toBe(true);
    await click('核对结果');
    expect(writes).toHaveLength(1);
    expect(reads).toContain(path + '/' + id);
    expect(button('打开操场').disabled).toBe(false);
  });

  it('409 冲突不自动覆盖，用户选择后保留本地修改字段并读取远端其余内容', async () => {
    serve(() => Response.json({message:'版本冲突'}, {status:409}), () => Response.json({
      ...session, revision:3, lastRequestKey:'another', draft:{...draft,systemPrompt:'来自另一个窗口'},
    }));
    await mount(session);
    await fill('Agent 名称', '手动修改');
    await advance();
    await click('核对结果');
    expect(field('Agent 名称').value).toBe('手动修改');
    await click('保留手动修改');
    expect(field('主智能体描述').value).toBe('来自另一个窗口');
    expect(field('Agent 名称').value).toBe('手动修改');
    await advance(3000);
    expect(button('重新同步').disabled).toBe(false);
    expect(writes).toHaveLength(1);
  });

  it('模型错误保留原始输入，不生成本地模板或自动重试', async () => {
    serve(() => Response.json({message:'模型不可用'}, {status:422}));
    await mount();
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    expect(host.textContent).toContain('模型不可用');
    expect(field('描述 Agent 创建需求').value).toBe('创建客服');
    expect(host.textContent).not.toContain('客户服务助手');
    expect(writes).toHaveLength(1);
  });

  it('待确认面板使用服务端可读摘要，不重复名称、模型或展示编号', async () => {
    const pending: Session = {...session, draft:emptyDraft(), pending:{name:draft.name,deploymentId:target,mcpConnectionIds:[mcp]},
      turns:[{state:'pending',input:'新建',summary:['待确认 · 名称 → 订单专员','待确认 · 模型 → 业务模型 (B)','待确认 · MCP 工具 → 订单查询']}]};
    serve(() => {throw new Error('unexpected');});
    await mount(pending);
    const summary=host.querySelector('.ab-summary')!.textContent!;
    for (const name of ['订单专员','业务模型','订单查询']) expect(summary.split(name)).toHaveLength(2);
    expect(summary).not.toContain(target);
    expect(summary).not.toContain(mcp);
  });

  it('智能确认的混合操作拒绝后保留已生效的普通修改', async () => {
    const mixed: Session = {...session, pending:{mcpConnectionIds:[mcp]}, turns:[{
      state:'pending', input:'改名并绑定工具', summary:['已更新 · 名称 → 订单专员','已更新 · 更新系统提示词','待确认 · MCP 工具 → 订单查询'],
    }]};
    serve(() => Response.json({...session, revision:2, turns:[{...mixed.turns[0],state:'rejected'}]}));
    await mount(mixed);
    expect(button('草稿修改方式，智能确认').disabled).toBe(true);
    await click('拒绝');
    expect(field('Agent 名称').value).toBe(draft.name);
    expect(host.textContent).toContain('已拒绝 · MCP 工具');
    expect(host.textContent).toContain('已更新 · 名称');
    expect(host.textContent).toContain('已更新 · 主智能体描述');
  });

  it('目标模型缺失时不能保存或触发创建请求', async () => {
    serve(() => {throw new Error('unexpected');});
    await mount({...session,draft:{...draft,deploymentId:null}});
    expect(host.textContent).toContain('保存前请在 Agent 配置中选择目标模型');
    expect(button('保存 Agent').disabled).toBe(true);
    expect(writes).toHaveLength(0);
  });

  it('首轮提交结果未知且暂查不到会话时允许再次查询，不重放创建', async () => {
    let checked = false;
    serve(() => Response.json({code:'BUILDER_DELIVERY_RESULT_UNKNOWN'}, {status:409}), () => {
      if (checked) return Response.json({...session, id:writes[0].url.split('/').pop(), lastRequestKey:writes[0].key});
      checked = true;
      return Response.json({code:'BUILDER_SESSION_NOT_FOUND'}, {status:404});
    });
    await mount();
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    expect(host.textContent).toContain('尚未收到创建助手的处理结果');
    await click('核对结果');
    expect(button('创建 Agent').disabled).toBe(true);
    expect(field('描述 Agent 创建需求').value).toBe('创建客服');
    await click('核对结果');
    expect(field('Agent 名称').value).toBe(draft.name);
    expect(writes).toHaveLength(1);
    expect(reads.filter(url => url === writes[0].url)).toHaveLength(2);
  });

  it('读取内置智能体的实际配置，只在首页助手下展示会话权限和操作记录', async () => {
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
      expect(card?.textContent).toContain(agent.version);
      for (const toolName of agent.tools) expect(card?.textContent).toContain(toolName);
      if (agent.id === 'agent-builder') {
        expect(card?.textContent).toContain('会话 home-session');
        expect(card?.textContent).toContain('智能确认');
      } else {
        expect(card?.textContent).not.toMatch(/home-session|智能确认|整理首页需求/);
      }
    }
    expect(host.textContent).toContain('评测中心');
    expect(host.textContent).toContain('创建模型');
    expect(host.querySelector('input,textarea,select,button')).toBeNull();
  });

  it.each(['required','execution','off',undefined])('内置助手只读页只展示隔离策略 %s，不推断当前可用性', async sandboxMode => {
    vi.stubGlobal('fetch', async () => Response.json({name:'创建助手',engine:'AgentScope',sandboxMode,
      models,version:'1.0',systemPrompt:'配置建议',tools:[],activity:[]}));
    await flush(() => root.render(<QueryClientProvider client={client}><BuiltinAgents/></QueryClientProvider>));
    await flush();
    expect(host.querySelectorAll('article')).toHaveLength(1);
    expect(host.textContent).not.toMatch(/评测助手|Skill 创建助手/);
    expect(host.textContent).toContain('创建助手隔离策略');
    expect(host.textContent).toContain(sandboxMode === 'required' ? '平台统一强制隔离'
      : sandboxMode === 'execution' ? '仅执行时隔离' : sandboxMode === 'off' ? '未启用' : '策略未确认');
    expect(host.textContent).not.toContain('已确认整会话隔离');
    expect(host.querySelector('input,select,button')).toBeNull();
  });

  it('管理员只读页查询运行环境，拒绝访问时不展示模拟信息', async () => {
    const fetch = vi.fn(async () => Response.json({message:'访问被拒绝'}, {status:403}));
    vi.stubGlobal('fetch', fetch);
    await flush(() => root.render(<QueryClientProvider client={client}><BuiltinAgents/></QueryClientProvider>));
    await flush();
    expect(host.textContent).toContain('访问被拒绝');
    expect(host.textContent).not.toContain('系统提示词与资源');
    expect(fetch).toHaveBeenCalledWith('/api/agent-builder/builtin', expect.objectContaining({credentials:'same-origin'}));
    expect(fetch).toHaveBeenCalledTimes(1);
  });
});
