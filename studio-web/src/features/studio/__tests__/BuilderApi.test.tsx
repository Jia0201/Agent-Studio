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
type Write = {url: string; key: string; body: Command & {revision: number}};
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
      const request = { url: input, key: headers.get('Idempotency-Key')!, body: JSON.parse(String(init.body)) };
      writes.push(request);
      return post(request);
    }
    reads.push(input);
    if (input === path) return Response.json(index);
    if (input.startsWith(path + '/')) return read();
    if (input === '/api/agent-resources') return Response.json({items: [
      {id:'orders', versionId:mcp, type:'mcp', name:'订单查询', currentRevision:1},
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
async function mount(initialSession?: Session) {
  await flush(() => root.render(<QueryClientProvider client={client}>
    <StudioHome active onHref={onHref} onNavigate={() => {}} deployments={[]} initialSession={initialSession}/>
  </QueryClientProvider>));
  await flush();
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
  it('助手名称与模型 ID 相同时只显示一次，同名模型仍可按不同模型 ID 选择', async () => {
    index.models = [
      { id: assistant, name: 'gpt-6-astra', model: 'gpt-6-astra' },
      { id: target, name: 'gpt-6-astra', model: 'chat-b' },
    ];
    serve(({url, key}) => Response.json({...session, id: url.split('/').pop(), lastRequestKey: key, builderDeploymentId: target}));
    await mount();
    expect(button('创建助手模型').textContent).toBe('助手 · gpt-6-astra');
    await click('创建助手模型');
    await click('助手 · gpt-6-astra · chat-b');
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    expect(writes[0].body).toMatchObject({action: 'start', builderDeploymentId: target});
  });

  it.each([
    ['AGENT_MODEL_PROTOCOL_UNSUPPORTED', '接口协议'],
    ['AGENT_MODEL_ADAPTER_UNSUPPORTED', '协议适配器'],
    ['AGENT_FULL_URL_ENDPOINT_UNSUPPORTED', '地址模式'],
    ['AGENT_CHAT_MODEL_REQUIRED', '聊天模型'],
  ])('模型不兼容时提示检查对应配置，保留输入并允许改选模型 %s', async (code, setting) => {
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
    await click('创建助手模型');
    await click('助手 · 业务模型 · B');
    expect(field('描述 Agent 创建需求').value).toBe('创建客服');
    expect(button('创建 Agent').disabled).toBe(false);
    expect(writes).toHaveLength(1);
  });

  it('多个模型且没有默认值时必须选择助手模型，首轮澄清不虚构草稿', async () => {
    index.defaultDeploymentId = null;
    serve(({url,key}) => Response.json({...session, id:url.split('/').pop(), lastRequestKey:key, mode:'step', draft:emptyDraft()}));
    await mount();
    await fill('描述 Agent 创建需求', '创建一个开票 Agent');
    expect(button('创建 Agent').disabled).toBe(true);
    await click('创建助手模型');
    await click('助手 · 创建模型 · A');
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

  it('个人默认更新只影响未手选的新会话，助手模型和目标模型分别取值', async () => {
    serve(({url,key,body}) => Response.json({...session,id:url.split('/').pop(),lastRequestKey:key,
      builderDeploymentId:body.action==='start' ? body.builderDeploymentId : assistant}));
    await mount();
    const refresh = async (deployment:string) => {
      index.defaultDeploymentId = deployment;
      await act(async () => { await client.invalidateQueries({queryKey:['agent-builder']}); });
      await flush();
    };
    expect(button('创建助手模型').textContent).toContain('创建模型');
    await refresh(target);
    expect(button('创建助手模型').textContent).toContain('业务模型');
    await click('创建助手模型');
    await click('助手 · 创建模型 · A');
    await refresh(target);
    expect(button('创建助手模型').textContent).toContain('创建模型');
    await fill('描述 Agent 创建需求', '创建发票审核员');
    await click('创建 Agent');
    await flush();
    expect(writes[0].body).toMatchObject({action:'start',builderDeploymentId:assistant});
    expect(button('首页 Agent 模型连接').textContent).toContain('业务模型');
    await refresh(assistant);
    expect(host.querySelector('.ab-chat header')?.textContent).toContain('创建模型');
    expect(button('首页 Agent 模型连接').textContent).toContain('业务模型');
    expect(writes).toHaveLength(1);
    await refresh(target);
    await click('新建会话');
    expect(button('创建助手模型').textContent).toContain('业务模型');
  });

  it('连续手输仅更新一次会话，后续消息直接使用已同步版本', async () => {
    const manual = {...draft,name:'专属开票员',systemPrompt:'保留原始凭证'};
    serve(({body,key}) => Response.json({...session,draft:manual,revision:body.revision+1,lastRequestKey:key}));
    await mount(session);
    await fill('Agent 名称','专属');
    await advance(300);
    await fill('Agent 名称',manual.name);
    await fill('Agent 系统提示词',manual.systemPrompt);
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
    await click('创建会话');
    await flush(()=>[...document.querySelectorAll('button')].find(b=>b.textContent?.startsWith('新会话助手'))!.click());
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
    await fill('Agent 系统提示词','手工开票说明');
    await fill('补充 Agent 创建要求','添加工具');
    await click('发送补充要求');
    expect(writes[0].body).toEqual({action:'message',revision:1,input:'添加工具',draft:manual});
    expect(host.textContent).toContain('修改后的 MCP · 订单查询');
    expect(button('保存 Agent').disabled).toBe(true);
    expect(field('Agent 名称').disabled).toBe(true);
    await click('确认修改');
    expect(host.textContent).toContain('订单查询');
    await click('撤销本次修改');
    expect(writes.slice(1).map(w => w.body)).toEqual([{action:'approve',revision:2},{action:'undo',revision:3}]);
    expect(new Set(writes.map(w => w.key)).size).toBe(3);
    expect(host.textContent).toContain('已撤销本次修改');
    expect(field('Agent 系统提示词').value).toBe('手工开票说明');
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
    await click('创建会话');
    await flush(() => [...document.querySelectorAll('button')].find(b => b.textContent?.startsWith(draft.name))!.click());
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
    expect(field('Agent 系统提示词').value).toBe('来自另一个窗口');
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
      state:'pending', input:'改名并绑定工具', summary:['已更新 · 名称 → 订单专员','待确认 · MCP 工具 → 订单查询'],
    }]};
    serve(() => Response.json({...session, revision:2, turns:[{...mixed.turns[0],state:'rejected'}]}));
    await mount(mixed);
    expect(button('草稿修改方式，智能确认').disabled).toBe(true);
    await click('拒绝');
    expect(field('Agent 名称').value).toBe(draft.name);
    expect(host.textContent).toContain('已拒绝 · MCP 工具');
    expect(host.textContent).toContain('已更新 · 名称');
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
