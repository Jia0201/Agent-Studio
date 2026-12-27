// @vitest-environment jsdom
import { describe, expect, it, vi } from 'vitest';
import {
  id, target, path, draft, session, writes, reads, index, host,
  serve, flush, openSessionLink, reloadHome, mount, advance, deferredEdit, button, click,
  field, fill,
} from './builderHarness';

describe('创建会话排队与同步', () => {
  it('点示例不会入队，手动发送后沿用持久队列和手选模型', async () => {
    index.persistentQueue = true;
    serve(({ url, key }) => Response.json({
      ...session, id:url.split('/').pop(), builderDeploymentId:target, lastRequestKey:key, queue:{items:[]},
    }));
    await mount();
    await click('创建助手模型');
    await click('业务模型 · B');
    const shortcut = button('分析我的业务数据');
    await flush(() => { shortcut.click(); shortcut.click(); });
    expect(field('描述 Agent 创建需求').value).toBe('分析我的业务数据');
    expect(writes).toHaveLength(0);
    await click('创建 Agent');
    await advance();
    expect(writes).toHaveLength(1);
    expect(writes[0].body).toMatchObject({
      action:'dispatch', enqueue:{action:'start', builderDeploymentId:target, input:'分析我的业务数据'},
    });
    expect(field('补充 Agent 创建要求').value).toBe('');
  });

  it('派发和核对都拒绝与手选模型不一致的回执，不重复发送', async () => {
    index.persistentQueue = true;
    let snapshot = session;
    serve(({ url, key }) => {
      if (url.endsWith('/queue')) return Response.json({ id:key });
      snapshot = {...session, id:url.split('/').pop()!, lastRequestKey:key, queue:{items:[]}};
      return Response.json(snapshot);
    }, () => Response.json(snapshot));
    await mount();
    await click('创建助手模型');
    await click('业务模型 · B');
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    await advance();
    await advance();
    expect(host.querySelector('.ab-chat header')?.textContent).toContain('业务模型');
    expect(host.textContent).not.toContain('请提供业务范围');
    snapshot = {...snapshot, builderDeploymentId:target, turns:[{...session.turns[0], records:[]}]};
    await click('重新读取');
    await advance();
    expect(host.textContent).not.toContain('请提供业务范围');
    snapshot = {...snapshot, turns:session.turns};
    await click('重新读取');
    await advance();
    expect(host.textContent).toContain('请提供业务范围');
    expect(writes).toHaveLength(1);
  });

  it('手选创建助手模型只写入本次首轮，返回首页恢复个人默认模型', async () => {
    index.persistentQueue = true;
    serve(({ url, key }) => url.endsWith('/queue') ? Response.json({ id: key }) :
      Response.json({ ...session, id: url.split('/').pop(), builderDeploymentId: target, lastRequestKey: key }));
    await mount();
    expect(button('创建助手模型').textContent).toBe('创建模型 · A');
    await click('创建助手模型');
    await click('业务模型 · B');
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    await advance();
    expect(writes[0].body).toMatchObject({ action: 'dispatch', revision: 0,
      enqueue: {action: 'start', builderDeploymentId: target, input:'创建客服'} });
    expect(writes[0].key).toMatch(/^qb-/);
    expect(host.querySelector('.ab-chat header')?.textContent).toContain('业务模型');
    expect(host.querySelector('[aria-label="创建助手模型"]')).toBeNull();
    await click('新建会话');
    await advance();
    expect(button('创建助手模型').textContent).toBe('创建模型 · A');
    expect(writes).toHaveLength(1);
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

  it('首轮回复时多次发送，按回执版本顺序出队，支持移除且不清空新输入', async () => {
    const first = deferredEdit(), second = deferredEdit();
    serve(({url,key,body}) => writes.length === 1 ? first.pending : writes.length === 2 ? second.pending :
      Response.json({...session,id:url.split('/').pop(),revision:body.revision+1,lastRequestKey:key}));
    await mount();
    await fill('描述 Agent 创建需求','创建客服');
    await click('创建 Agent');
    const sessionId = writes[0].url.split('/').pop();
    for (const value of ['换成 Pi','暂时不用','增加物流专员']) {
      await fill('补充 Agent 创建要求',value);
      await click('发送补充要求');
      expect(field('补充 Agent 创建要求').value).toBe('');
    }
    await click('移除排队消息 2');
    await fill('补充 Agent 创建要求','还在输入');
    expect(writes).toHaveLength(1);
    await flush(()=>first.resolve(Response.json({...session,id:sessionId,lastRequestKey:writes[0].key})));
    expect(writes).toHaveLength(2);
    expect(writes[1].body).toMatchObject({action:'message',revision:1,input:'换成 Pi'});
    await flush(()=>second.resolve(Response.json({...session,id:sessionId,revision:2,lastRequestKey:writes[1].key})));
    expect(writes[2].body).toEqual({action:'message',revision:2,input:'增加物流专员'});
    expect(new Set(writes.map(w=>w.url)).size).toBe(1);
    expect(new Set(writes.map(w=>w.key)).size).toBe(3);
    expect(field('补充 Agent 创建要求').value).toBe('还在输入');
    expect(host.querySelector('.ab-outbox')).toBeNull();
  });

  it('每条消息只携带发送当时的附件，队列处理不清除正在选的新文件', async()=>{
    index.sandboxMode = 'execution';
    const first = deferredEdit();
    serve(({body,key})=>writes.length === 1 ? first.pending :
      Response.json({...session,revision:body.revision+1,lastRequestKey:key}));
    await mount(session);
    await flush();
    async function attach(name:string) {
      const picker=host.querySelector<HTMLInputElement>('[aria-label="选择本轮附件"]')!;
      const file=Object.assign(new File(['abc'],name),{arrayBuffer:async()=>new Uint8Array([97,98,99]).buffer});
      await flush(()=>{
        Object.defineProperty(picker,'files',{configurable:true,value:[file]});
        picker.dispatchEvent(new Event('change',{bubbles:true}));
      });
    }
    for (const name of ['规则.txt','职责.txt']) {
      await attach(name);
      await fill('补充 Agent 创建要求',name);
      await click('发送补充要求');
    }
    await attach('下一轮.txt');
    expect(writes).toHaveLength(1);
    await flush(()=>first.resolve(Response.json({...session,revision:2,lastRequestKey:writes[0].key})));
    expect(writes.map(w=>w.body.action==='message' && w.body.attachments?.map(a=>a.name))).toEqual([['规则.txt'],['职责.txt']]);
    expect(button('移除附件 下一轮.txt')).toBeTruthy();
  });

  it('结果不明时只核对原请求，回执匹配后仅发送下一条', async()=>{
    const first=deferredEdit();
    serve(({body,key})=>writes.length===1 ? first.pending :
      Response.json({...session,revision:body.revision+1,lastRequestKey:key}),
      ()=>Response.json({...session,revision:2,lastRequestKey:writes[0].key}));
    await mount(session);
    for (const value of ['换成 Pi','继续']) {
      await fill('补充 Agent 创建要求',value);
      await click('发送补充要求');
    }
    await flush(()=>first.resolve(Response.json({message:'处理中'},{status:504})));
    await advance(5000);
    expect(writes).toHaveLength(1);
    await click('核对结果');
    expect(writes.map(w=>w.body)).toEqual([{action:'message',revision:1,input:'换成 Pi'},{action:'message',revision:2,input:'继续'}]);
  });

  it('原服务切到另一个会话时，旧消息和迟到的回执不会进入新会话',async()=>{
    const first=deferredEdit();
    const other={...session,id:'other',draft:{...draft,name:'新会话'}};
    serve(({key})=>writes.length===1 ? first.pending : Response.json({...other,revision:2,lastRequestKey:key}),
      ()=>Response.json(other));
    await mount(session);
    for(const value of ['第一条','只属于原会话']) {
      await fill('补充 Agent 创建要求',value);
      await click('发送补充要求');
    }
    await openSessionLink('other');
    await flush(()=>first.resolve(Response.json({...session,revision:2,lastRequestKey:writes[0].key})));
    expect(field('Agent 名称').value).toBe('新会话');
    expect(host.querySelector('.ab-outbox')).toBeNull();
    await fill('补充 Agent 创建要求','本会话的要求');
    await click('发送补充要求');
    expect(writes).toHaveLength(2);
    expect(writes[1].url).toBe(path+'/other');
    expect(writes[1].body).toEqual({action:'message',revision:1,input:'本会话的要求'});
  });

  it('手选模型后切换会话并刷新，保留原模型且只派发一次排队消息', async () => {
    index.persistentQueue=true;
    const accepted = new ReadableStream({start(controller) {
      const record = {step:'accepted', at:'2026-12-26T07:00:00Z'};
      controller.enqueue(new TextEncoder().encode('data: '+JSON.stringify({type:'progress', record})+'\n\n'));
    }});
    const saved = {...session,queue:{items:[] as object[],runningKey:''}};
    serve(({url,key,body})=>{
      if(url.endsWith('/queue')) {
        saved.id=url.split('/').at(-2)!;
        saved.queue.items.push({id:key,action:body.action,input:'input' in body ? body.input : '',
          attachmentNames:[],state:body.action==='start'?'running':'queued'});
        return Response.json({id:key});
      }
      if(body.enqueue?.action === 'start') {
        const first = body.enqueue;
        saved.id=url.split('/').at(-1)!;
        saved.builderDeploymentId=first.builderDeploymentId;
        saved.queue.items.push({id:key.slice(3), action:'start', input:first.input, attachmentNames:[], state:'running'});
        saved.queue.runningKey=key;
        return new Response(accepted,{headers:{'Content-Type':'text/event-stream'}});
      }
      return Response.json({...saved,revision:body.revision+1,lastRequestKey:key,queue:{items:[]}});
    },()=>Response.json(location.search.includes('other') ? {...session,id:'other',queue:{items:[]}} : saved));
    const subscriptions: {signal?:AbortSignal | null; result:ReturnType<typeof deferredEdit>; body:unknown}[] = [];
    const respond = fetch;
    vi.stubGlobal('fetch', (url:string, init?:RequestInit) => {
      const body = typeof init?.body === 'string' ? JSON.parse(init.body) : undefined;
      if (body?.action !== 'follow') return respond(url, init);
      const result = deferredEdit();
      subscriptions.push({signal:init?.signal, result, body});
      return result.pending;
    });
    await mount();
    await click('创建助手模型');
    await click('业务模型 · B');
    await fill('描述 Agent 创建需求','创建客服');
    const readsBeforeSend = reads.length;
    await click('创建 Agent');
    expect(location.search).toBe('?builder='+saved.id);
    expect(reads.slice(readsBeforeSend)).toEqual([]);
    expect(writes[0].body).toMatchObject({action:'dispatch',revision:0,enqueue:{action:'start',builderDeploymentId:target}});
    expect(writes[0].key).toMatch(/^qb-/);
    await fill('补充 Agent 创建要求','切成 Pi');
    await click('发送补充要求');
    expect(writes[1].body).toEqual({action:'message',input:'切成 Pi'});
    await openSessionLink('other');
    expect(host.textContent).not.toContain('切成 Pi');
    const assistantLabel = () => host.querySelector('.ab-chat header small')?.textContent;
    expect(assistantLabel()).toBe('创建助手 · 创建模型');
    await openSessionLink(saved.id);
    expect(assistantLabel()).toBe('创建助手 · 业务模型');
    expect(host.querySelector('.ab-outbox')?.textContent).toContain('切成 Pi');
    expect(subscriptions).toHaveLength(1);
    await reloadHome();
    expect(subscriptions[0].signal?.aborted).toBe(true);
    await openSessionLink(saved.id);
    const readCount = () => reads.filter(url => url === path + '/' + saved.id).length;
    const initialReads = readCount();
    await advance(15000);
    expect(readCount()).toBe(initialReads);
    expect(subscriptions).toHaveLength(2);
    expect(subscriptions[1].body).toEqual({action:'follow', runningKey:writes[0].key, waitMs:100000});
    expect(assistantLabel()).toBe('创建助手 · 业务模型');
    expect(writes).toHaveLength(2);
    saved.queue.items.shift();
    saved.queue.runningKey='';
    const done = {type:'done',session:{...saved, lastRequestKey:writes[0].key}};
    await flush(() => subscriptions[1].result.resolve(new Response('data: '+JSON.stringify(done)+'\n\n',
      {headers:{'Content-Type':'text/event-stream'}})));
    await advance(1800);
    expect(writes[2].key).toBe('qb-'+writes[1].key);
    expect(writes[2].body).toEqual({action:'dispatch',revision:1});
    await advance(2000);
    expect(writes).toHaveLength(3);
    expect(assistantLabel()).toBe('创建助手 · 业务模型');
    expect(host.querySelector('.ab-outbox')).toBeNull();
  });

  it('运行中订阅断开只允许核对结果，禁止定时读取或重发消息', async () => {
    index.persistentQueue = true;
    const operation = 'qb-' + target;
    const snapshot = {...session, queue:{runningKey:operation, items:[
      {id:target, action:'message', input:'等待完成', state:'running', attachmentNames:[]},
    ]}};
    serve(() => new Response('data: ', {headers:{'Content-Type':'text/event-stream'}}),
      () => Response.json(snapshot));
    await mount();
    await openSessionLink(id);
    await advance(30000);
    expect(writes.map(w => w.body.action)).toEqual(['follow']);
    expect(reads.filter(url => url === path + '/' + id)).toHaveLength(1);
    expect(button('重新读取')).toBeTruthy();
    expect(host.textContent).toContain('等待完成');
  });

  it('恢复后未确认的变更阻塞发件，移除仅更新该会话的服务器队列',async()=>{
    index.persistentQueue=true;
    const entry={id:target,action:'message',state:'queued',input:'下一步',attachmentNames:['附件.txt']};
    serve(({key})=>Response.json({id:key}),()=>Response.json({...session,pending:{name:'待审批'},queue:{items:[entry]}}));
    await openSessionLink(id);
    expect(host.querySelector('.ab-outbox')?.textContent).toContain('1 个附件');
    expect(writes).toHaveLength(0);
    await click('移除排队消息 1');
    expect(writes).toHaveLength(1);
    expect(writes[0]).toMatchObject({key:target,url:path+'/'+id+'/queue',body:{action:'remove'}});
    expect(host.querySelector('.ab-outbox')).toBeNull();
  });

  it('空闲时单次提交，派发断流后只查询已完成的结果',async()=>{
    index.persistentQueue=true;
    serve(()=>new Response('data: ',{headers:{'Content-Type':'text/event-stream'}}),
      ()=>Response.json({...session,revision:2,lastRequestKey:writes[0].key,queue:{items:[]}}));
    await mount(session);
    await fill('补充 Agent 创建要求','只发送一次');
    await click('发送补充要求');
    expect(writes).toHaveLength(1);
    await advance(2500);
    expect(writes).toHaveLength(1);
    expect(writes[0].body).toEqual({action:'dispatch',revision:1,enqueue:{action:'message',input:'只发送一次'}});
    expect(reads).toContain(path+'/'+id);
    expect(host.querySelector('.ab-outbox')).toBeNull();
    expect(button('发送补充要求').disabled).toBe(true);
    expect(field('补充 Agent 创建要求').disabled).toBe(false);
  });

  it('恢复失败的队首不会自动重试，明确重试后使用新的键',async()=>{
    index.persistentQueue=true;
    const entry={id:target,action:'message',state:'failed',input:'失败消息',attachmentNames:[],error:'BUILDER_MODEL_FAILED'};
    serve(({url,key})=>url.endsWith('/queue') ? Response.json({id:key}) :
      Response.json({...session,revision:2,lastRequestKey:key}),()=>Response.json({...session,queue:{items:[entry]}}));
    await openSessionLink(id);
    expect(host.textContent).toContain('已暂停');
    expect(writes).toHaveLength(0);
    await click('重试发送');
    expect(writes[0].body).toEqual({action:'retry',previous:target});
    expect(writes[1].key).toBe('qb-'+writes[0].key);
    expect(writes[1].key).not.toBe('qb-'+target);
    expect(host.querySelector('.ab-outbox')).toBeNull();
  });

  it.each(['approve','reject'])('切换底座待确认期间等待 %s，之后用最新版本继续',async action=>{
    const first = deferredEdit();
    const state = {...session,draft:{...draft,runtime:action==='approve'?'google-adk':'agentscope'}};
    serve(({body,key})=>writes.length===1 ? first.pending : Response.json({...state,revision:body.revision+1,lastRequestKey:key}));
    await mount(session);
    for (const value of ['切换到 Google ADK','再修改名称']) {
      await fill('补充 Agent 创建要求',value);
      await click('发送补充要求');
    }
    await flush(()=>first.resolve(Response.json({...session,revision:2,lastRequestKey:writes[0].key,
      pending:{runtime:'google-adk'},turns:[{...session.turns[0],input:'切换到 Google ADK',reply:'建议切换',summary:[],state:'pending'}]})));
    expect(writes).toHaveLength(1);
    expect(host.querySelector('.ab-summary')?.textContent).toContain('Google ADK');
    await click(action==='approve'?'确认修改':'拒绝');
    expect(writes.slice(1).map(w=>w.body)).toEqual([{action,revision:2},{action:'message',input:'再修改名称',revision:3}]);
    expect(button('应用执行底座').textContent).toContain(action==='approve'?'Google ADK':'AgentScope');
  });

  it('排队消息报错时暂停，不自动重发，移除失败项后可以继续',async()=>{
    const first = deferredEdit();
    serve(({body,key})=>writes.length===1 ? first.pending : Response.json({...session,revision:body.revision+1,lastRequestKey:key}));
    await mount(session);
    for (const value of ['修改名称','换成 Pi']) {
      await fill('补充 Agent 创建要求',value);
      await click('发送补充要求');
    }
    await flush(()=>first.resolve(Response.json({error:'BUILDER_INVALID_PROPOSAL'},{status:422})));
    await advance(5000);
    expect(writes).toHaveLength(1);
    await click('移除排队消息 1');
    await click('继续发送');
    expect(writes[1].body).toEqual({action:'message',revision:1,input:'换成 Pi'});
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


  it('丢失的入队回执能在快照核对时直接采用，不重复写入或派发', async () => {
    index.persistentQueue = true;
    serve(() => { throw new TypeError('response lost'); }, () => Response.json({
      ...session, revision: 2, lastRequestKey: 'qb-' + writes[0].key, queue: { items: [] },
    }));
    await mount({...session, pending:{name:'待确认'}});
    await fill('补充 Agent 创建要求', '仅执行一次');
    await click('发送补充要求');
    expect(field('补充 Agent 创建要求').value).toBe('仅执行一次');
    await click('重试保存队列');
    await advance();
    expect(reads).toContain(path + '/' + id);
    expect(writes).toHaveLength(1);
    expect(host.querySelector('.ab-outbox')).toBeNull();
    expect(field('补充 Agent 创建要求').value).toBe('');
  });

  it('首页即使有多页排队会话也只显示一行示例，保留历史入口', async () => {
    index.persistentQueue = true;
    index.queueHasNext = true;
    index.queuedSessions = [{ id, name: '', count: 1 }, { id: target, name: '售后', count: 2 }];
    serve(() => { throw Error('展示首页不应提交'); });
    await mount();
    expect(host.textContent).not.toContain('继续「');
    expect(host.querySelector('.ab-queued-sessions, .ab-outbox, [aria-label="排队会话"]')).toBeNull();
    expect(host.querySelectorAll('.studio-home-suggestions')).toHaveLength(1);
    expect(button('创建会话历史').disabled).toBe(false);
    expect(reads.some(url => url.includes('queuePage'))).toBe(false);
    expect(writes).toHaveLength(0);
  });
});
