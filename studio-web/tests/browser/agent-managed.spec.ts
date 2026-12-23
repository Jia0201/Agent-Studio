import { expect, test, type Page } from '@playwright/test';
import { appId, modelId, sessionId, runId, uiFixture } from './ui-fixtures';

const path = '/agents/debug?application=' + appId;
const versionId = 'ffffffff-ffff-4fff-8fff-ffffffffffff';
const text = '介绍一下你的核心能力与适用场景';

async function setup(page: Page, mode: 'execution' | 'required', team: boolean) {
  await uiFixture(page);
  await page.route('**/agent-runtime/**', route => route.fulfill({
    json: {activeRuntime:'agentscope',startupDefaultRuntime:'agentscope',sessionIsolation:mode,
      enabledRuntimes:['agentscope'],bindings:{},runtimes:[{
        id:'agentscope',displayName:'AgentScope Java',version:'2.0.5',enabled:true,available:true,
      }]},
  }));
  if (!team) {
    await page.route('**/api/agent-applications/'+appId, route => route.fulfill({json:{
      application:{id:appId,name:'业务数据分析助手',kind:'multi',memberCount:1,currentDraftRevision:1},
      draft:{revision:1,versionId,definition:{kind:'multi',templateKey:'supervisor',members:[{
        key:'main',name:'分析助手',role:'main',systemPrompt:'分析数据',deploymentId:modelId,
        skillVersionIds:[],mcpConnectionIds:[],executionPolicy:{maxTurns:8,timeoutSeconds:120},
      }]}},
    }}));
  }
  await page.route('**/api/agent-applications/'+appId+'/compile', route =>
    route.fulfill({json:{versionId,sourceDraftRevision:1}}));
  await page.route('**/api/agent-session-files', route => route.fulfill({json:{enabled:true,scriptFiles:true}}));
  await page.route('**/api/agent-python?*', route => route.fulfill({json:{enabled:true}}));
}

test('固定团队首发使用网关附件，明确拒绝只显示一次并保留重试输入', async ({page}) => {
  await setup(page,'execution',true);
  await page.route('**/api/agent-python?*', route=>route.fulfill({json:{enabled:false}}));
  await page.route('**/api/agent-runs', route => route.fulfill({
    status:503,json:{code:'AGENTSCOPE_NATIVE_UNAVAILABLE'},
  }));
  await page.goto(path);
  await expect(page.getByLabel('添加附件')).toBeVisible();
  await expect(page.getByText(/仅本轮可读写文件/)).toHaveCount(0);
  await expect(page.getByLabel('权限策略')).toHaveCount(0);
  const input = page.getByLabel('给 Agent 发送消息');
  await input.fill(text);
  const sent = page.waitForRequest('**/api/agent-runs');
  const send = page.getByRole('button',{name:'发送消息',exact:true});
  await send.click();
  expect((await sent).postDataJSON()).toEqual({applicationVersionId:versionId,input:text,fileAccess:true});
  await expect(page.getByText(/旧版会话服务已停用/)).toHaveCount(1);
  await expect(page.getByText('核对本次提交')).toHaveCount(0);
  await expect(page.locator('.submission-notice')).toContainText('发送失败');
  await expect(input).toHaveValue(text);
  await expect(send).toBeEnabled();
  for (const [width,height] of [[1920,1080],[760,820]]) {
    await page.setViewportSize({width,height});
    await expect(send).toBeInViewport();
  }
});

test('旧会话带附件发送时使用网关新会话并复用草稿版本', async ({page}) => {
  await setup(page,'execution',false);
  let compileCount = 0;
  await page.route('**/api/agent-applications/'+appId+'/compile', route => {
    compileCount++;
    return route.abort();
  });
  await page.route('**/api/agent-runs', route => route.fulfill({status:422,json:{code:'SESSION_CONFIGURATION_CHANGED'}}));
  await page.goto(path);
  await expect(page.getByLabel('添加附件')).toBeVisible();
  await expect(page.getByLabel('权限策略',{exact:true})).toBeVisible();
  await expect(page.locator('.as-debug-panel')).toContainText('AgentScope Harness');
  const run = {id:runId,sessionId,applicationVersionId:versionId,engine:'agentscope-service-java-2.0.5',
    createdAt:'2026-12-16T08:00:00Z',status:'succeeded',input:text,result:{text:'已收到'},lastSequence:'2'};
  await page.route('**/api/agent-applications/'+appId+'/runs*', route => route.fulfill({json:{items:[run]}}));
  await page.route('**/api/agent-runs/'+runId+'?*', route => route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/'+runId+'/events?*', route => route.fulfill({json:{run,items:[],nextCursor:null}}));
  await page.route('**/v2/sessions/'+sessionId, route => route.fulfill({json:{
    id:sessionId,runner:'managed',officialSessionId:'official',officialRuntimeSessionId:'runtime',
  }}));
  await page.goto(path+'&session='+sessionId);
  await expect(page.getByLabel('添加附件')).toBeVisible();
  await expect(page.getByText(/仅本轮可读写文件/)).toHaveCount(0);
  await expect(page.getByLabel('权限策略')).toBeVisible();
  await expect(page.getByText('关闭网关会话')).toHaveCount(0);
  await page.getByLabel('选择本轮附件').setInputFiles({name:'sales.csv',mimeType:'text/csv',buffer:Buffer.from('abc')});
  await expect(page.getByLabel('移除附件 sales.csv')).toBeVisible();
  await expect(page.getByText(/仅本轮可读写文件/)).toHaveCount(0);
  await page.getByLabel('给 Agent 发送消息').fill(text);
  const sent = page.waitForRequest('**/api/agent-runs');
  await page.getByRole('button',{name:'发送消息',exact:true}).click();
  const body = (await sent).postDataJSON();
  expect(body.applicationVersionId).toBe(versionId);
  expect(body.sessionId).toBeUndefined();
  expect(body.attachments[0]).toMatchObject({name:'sales.csv',contentBase64:'YWJj'});
  expect(compileCount).toBe(0);
});

test('整会话隔离保留平台拒绝，不会改走原生服务', async ({page}) => {
  await setup(page,'required',true);
  await page.route('**/api/agent-runs', route => route.fulfill({status:422,json:{code:'SANDBOX_UNSUPPORTED_TEAM'}}));
  await page.goto(path);
  await expect(page.locator('.as-debug-panel')).toContainText('整会话隔离');
  await page.getByLabel('给 Agent 发送消息').fill(text);
  await page.getByRole('button',{name:'发送消息',exact:true}).click();
  await expect(page.getByText(/当前运行环境只支持单个智能体/)).toHaveCount(1);
  await expect(page.locator('.as-debug-panel')).not.toContainText('原生服务');
});

test('Java 验证入口首发才得知原生标记时，已选附件和文字均不自动发送', async ({page}) => {
  await setup(page,'execution',true);
  const sent: unknown[] = [];
  const session = {id:sessionId,agentId:appId,runner:'managed',officialSessionId:'official',officialRuntimeSessionId:'runtime'};
  await page.route('**/java.html/agents/**', async route =>
    route.fulfill({response:await page.request.get('/java.html')}));
  await page.route('**/v2/agents/'+appId, route => route.fulfill({json:{
    id:appId,revision:'1',definition:{name:'业务数据分析助手',members:[{name:'主成员'}]},
  }}));
  await page.route('**/v2/resources?*', route => route.fulfill({json:{models:[],mcpBindings:[]}}));
  await page.route('**/v2/sessions', route => route.fulfill({json:session}));
  await page.route('**/v2/sessions/'+sessionId, route => route.fulfill({json:session}));
  await page.route('**/v2/sessions/'+sessionId+'/events?*', route => route.fulfill({json:[]}));
  await page.route('**/v2/sessions/'+sessionId+'/messages', route => {
    sent.push(route.request().postDataJSON());
    return route.fulfill({status:202,json:{accepted:true}});
  });
  await page.goto('/java.html/agents/'+appId+'/chat');
  await expect(page.getByText('业务数据分析助手',{exact:true})).toBeVisible();
  await page.getByLabel('选择本轮附件').setInputFiles({name:'test.txt',mimeType:'text/plain',buffer:Buffer.from('test')});
  await expect(page.getByLabel('移除附件 test.txt')).toBeVisible();
  const input = page.getByLabel('发送消息',{exact:true});
  const send = page.getByRole('button',{name:'发送',exact:true});
  await input.fill(text);
  await send.click();
  await expect(page.getByRole('alert')).toContainText('本次消息和附件均未发送');
  await expect(page.locator('.conversation-top')).toContainText('AgentScope 原生服务');
  await expect(page.getByLabel('选择本轮附件')).toHaveCount(0);
  expect(sent).toEqual([]);
  await expect(input).toHaveValue(text);
  await send.click();
  await expect.poll(() => sent).toEqual([{text}]);
});

const captureDebug = (page: Page, name: string) => page.screenshot({
  animations:'disabled',path:(process.env.UI_SCREENSHOT_DIR ?? 'output/runs/agent-debug')+'/'+name+'.png',
});

test('发送开始即清空，接口明确失败后保留后续输入，未知不重复派发',async({page})=>{
  await setup(page,'execution',true);
  let release!:()=>void;
  let posts=0;
  const gate=new Promise<void>(resolve=>{release=resolve;});
  await page.route('**/api/agent-runs',async route=>{
    posts++;
    await gate;
    await route.fulfill({status:posts===1?422:502,json:{code:posts===1?'INVALID_INPUT':'DELIVERY_RESULT_UNKNOWN'}});
  });
  await page.goto(path);
  const input=page.getByLabel('给 Agent 发送消息');
  await input.fill(text);
  await input.press('Enter');
  await expect(page.locator('.as-message--user')).toHaveText(text);
  await expect(page.locator('.as-message--assistant')).toContainText('正在思考');
  await expect(input).toHaveValue('');
  await expect(page.locator('.as-message--user')).toHaveCount(1);
  await input.fill('另一条草稿');
  release();
  await expect(page.locator('.submission-notice')).toContainText('发送失败');
  await expect(input).toHaveValue('另一条草稿');
  await input.press('Enter');
  await expect(page.locator('.submission-notice').last()).toContainText('提交结果未知');
  await expect(input).toHaveValue('');
  await expect(page.getByRole('button',{name:'发送消息',exact:true})).toBeDisabled();
  expect(posts).toBe(2);
});

test('已受理首轮只查一次归属，同游标的原生正文逐段替换，终稿只出现一次',async({page})=>{
  await setup(page,'execution',true);
  const createdAt='2026-12-16T08:00:00Z';
  const run={id:runId,sessionId,applicationVersionId:versionId,engine:'agentscope-service-java-2.0.5',
    createdAt,status:'running',input:text,inputEventSeq:'1',inputEventId:'input-1',
    result:null as null|{text:string},lastSequence:'4'};
  const first='我可以核对订单',second=first+'，也可以汇总金额',final=second+'。';
  let current=first,lookups=0,posts=0;
  let release!:()=>void;
  const gate=new Promise<void>(resolve=>{release=resolve;});
  const cursors:string[]=[];
  await page.route('**/api/agent-runs',route=>{
    const headers=route.request().headers();
    expect(headers.prefer).toBe('respond-async, wait=0');
    posts++;
    return route.fulfill({status:202,json:{state:'submitting',sessionId,requestKey:headers['idempotency-key'],applicationVersionId:versionId,run:null}});
  });
  await page.route('**/api/agent-sessions/'+sessionId+'/submission?*',route=>{
    expect(route.request().method()).toBe('GET');
    const requestKey=new URL(route.request().url()).searchParams.get('requestKey');
    return route.fulfill({json:{accepted:true,sessionId,requestKey,run:null,
      receipt:{inputEventSeq:'1',inputEventId:'input-1',studio:{requestKey}}}});
  });
  await page.route('**/api/agent-applications/'+appId+'/runs*',async route=>{
    expect(new URL(route.request().url()).searchParams.get('sessionId')).toBe(sessionId);
    lookups++;
    await gate;
    await route.fulfill({json:{items:[run]}});
  });
  await page.route('**/api/agent-runs/'+runId+'?*',route=>route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/'+runId+'/events?*',route=>{
    const after=new URL(route.request().url()).searchParams.get('after')!;
    cursors.push(after);
    const items:unknown[]=after==='0'?[{runId,eventSequence:'4',eventType:'model.call.started',
      payload:{reply_id:'reply'},occurredAt:createdAt,completeness:'partial'}]:[];
    if(run.result)items.push({runId,eventSequence:'6',eventType:'agent.output.completed',
      payload:{reply_id:'reply',text:final},occurredAt:createdAt,completeness:'partial'});
    if(after==='4' && !run.result) {
      expect(route.request().headers().prefer).toBe('return=minimal');
      return route.fulfill({json:{unchanged:true,runId,sessionId,items,nextCursor:after,
        replyPreview:{runId,replyId:'reply',eventId:'evt_'+'a'.repeat(32),text:current}}});
    }
    return route.fulfill({json:{run,items,nextCursor:run.lastSequence,
      replyPreview:run.result?undefined:{runId,replyId:'reply',eventId:'evt_'+'a'.repeat(32),text:current}}});
  });
  await page.route('**/v2/sessions/'+sessionId,route=>route.fulfill({json:{
    id:sessionId,runner:'managed',officialSessionId:'official',officialRuntimeSessionId:'runtime',
  }}));
  await page.goto(path);
  const input=page.getByLabel('给 Agent 发送消息');
  await input.fill(text);
  await input.press('Enter');
  try {
    await expect(page.locator('.as-message--assistant')).toContainText('正在思考');
    await expect(page.locator('.as-message--user .submission-notice')).toHaveCount(0);
    await expect.poll(()=>lookups).toBe(1);
  } finally { release(); }
  const message=page.locator('.as-message--assistant');
  await expect(message.getByText(first,{exact:true})).toBeVisible();
  current=second;
  await expect(message.getByText(second,{exact:true})).toBeVisible();
  expect(cursors).toContain('4');
  expect((await message.innerText()).split(first)).toHaveLength(2);
  await expect(page.getByLabel('请求取消运行')).toBeVisible();
  run.status='succeeded';
  run.lastSequence='6';
  run.result={text:final};
  await expect(message.getByText(final,{exact:true})).toBeVisible();
  await expect(message).toHaveCount(1);
  await expect(message.locator('details')).toHaveCount(0);
  expect((await message.innerText()).split(first)).toHaveLength(2);
  expect(lookups).toBe(1);
  expect(posts).toBe(1);
});

test('调试页按原顺序显示原生临时正文、工具与正式回复，停止为黑色，摘要独立滚动',async({page})=>{
  await setup(page,'execution',true);
  const createdAt='2026-12-16T08:00:00Z';
  const run={id:runId,sessionId,applicationVersionId:versionId,engine:'agentscope-service-java-2.0.5',
    createdAt,status:'running',input:'请核对本月的订单金额',result:null as null|{text:string},lastSequence:'1'};
  const items: unknown[]=[];
  let preview:string|undefined='我先核对订单。';
  const add=(eventType:string,payload:Record<string,unknown>={})=>{
    const sequence=String(items.length+1);
    items.push({runId,eventSequence:sequence,eventType,payload,occurredAt:createdAt,completeness:'partial'});
    run.lastSequence=sequence;
  };
  add('model.call.started',{reply_id:'call-1'});
  await page.route('**/api/agent-applications/'+appId+'/runs*', route=>route.fulfill({json:{items:[run]}}));
  await page.route('**/api/agent-runs/'+runId+'?*',route=>route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/'+runId+'/events?*',route=>route.fulfill({json:{run,
    items:items.slice(Number(new URL(route.request().url()).searchParams.get('after'))),
    nextCursor:run.lastSequence,replyPreview:preview?{runId,replyId:run.lastSequence==='1'?'call-1':'call-2',eventId:'event',text:preview}:undefined}}));
  await page.route('**/v2/sessions/'+sessionId,route=>route.fulfill({json:{
    id:sessionId,runner:'managed',officialSessionId:'official',officialRuntimeSessionId:'runtime',
  }}));
  await page.goto(path+'&session='+sessionId);
  const message=page.locator('.as-message--assistant');
  await expect(message).toContainText(preview);
  const bar=page.locator('.as-chat-v2__bar');
  await expect(bar).not.toContainText('AgentScope');
  await expect(bar.getByLabel('刷新运行状态')).toHaveCount(0);
  await expect(page.getByLabel('请求取消运行')).toHaveCSS('background-color','rgb(32, 34, 38)');
  preview='金额已核对';
  add('tool.operation.arguments_ready',{toolName:'query_orders'});
  add('model.call.completed',{reply_id:'call-1',studioReply:'我先核对订单。'});
  add('tool.operation.succeeded',{toolName:'query_orders'});
  add('model.call.started',{reply_id:'call-2'});
  await expect(message).toContainText(/我先核对订单。.*准备调用工具.*已调用工具.*金额已核对/s);
  await expect(message.getByText('我先核对订单。')).toHaveCount(1);
  await captureDebug(page,'debug-steps');
  // Execution isolation no longer adds a separate row. Use a short viewport to force overflow.
  await page.setViewportSize({width:1440,height:360});
  const summary=page.locator('.as-debug-panel__scroll');
  await expect(page.locator('.as-debug-panel')).not.toContainText('实时事件流');
  await expect(page.locator('.as-debug-panel select, .as-debug-panel [role=combobox]')).toHaveCount(0);
  await expect.poll(()=>summary.evaluate(el=>el.scrollHeight-el.clientHeight)).toBeGreaterThan(0);
  await summary.hover();
  await page.mouse.wheel(0,500);
  await expect.poll(()=>summary.evaluate(el=>el.scrollTop)).toBeGreaterThan(0);
  await expect(summary.getByText('持久事件')).toBeInViewport();
  run.status='succeeded';
  run.result={text:'本月订单合计为 30 元。'};
  preview=undefined;
  add('model.call.completed');
  add('agent.output.completed',{output:run.result.text});
  await expect(message).toContainText(run.result.text);
  await expect(message.locator('details')).not.toHaveAttribute('open','');
  await expect(message.getByText('本月订单合计为 30 元。')).toHaveCount(1);
  await expect(message).not.toContainText('金额已核对');
});

test('侧栏分页、复制最后一轮真实 Trace ID、回读旧会话、确认删除和窄屏收起',async({page,context})=>{
  await setup(page,'execution',false);
  await context.grantPermissions(['clipboard-read','clipboard-write']);
  const stamp='2026-12-15T08:30:00Z';
  const trace='784511a0feed42478d08636cedbade01';
  const run={id:runId,sessionId,applicationVersionId:versionId,traceId:trace,engine:'agentscope-service-java-2.0.5',
    createdAt:stamp,status:'succeeded',input:'上周销售额是多少？',result:{text:'上周销售额为 600 元。'},lastSequence:'2'};
  const list=Array.from({length:13},(_,i)=>({sessionId:i===12?sessionId:'session-'+i,title:i===12?'销售数据核对':'订单统计 '+(i+1),
    lastRunId:runId,traceId:i===12?trace:null,createdAt:stamp,updatedAt:stamp,canDelete:i!==0}));
  let deletes=0;
  await page.route('**/api/agent-applications/'+appId+'/sessions?*', route=>{
    const params=new URL(route.request().url()).searchParams;
    const page=Number(params.get('page'));
    const pageSize=Number(params.get('pageSize'));
    return route.fulfill({json:{items:list.slice((page-1)*pageSize,page*pageSize),page,pageSize,total:list.length}});
  });
  await page.route('**/api/agent-applications/'+appId+'/sessions/'+sessionId,route=>{
    expect(route.request().method()).toBe('DELETE');
    deletes++;list.pop();return route.fulfill({json:{deleted:true,sessionId}});
  });
  await page.route('**/api/agent-applications/'+appId+'/runs?sessionId='+sessionId,route=>
    route.fulfill({json:{items:[run]}}));
  await page.route('**/api/agent-runs/'+runId+'?*',route=>route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/'+runId+'/events?*',route=>route.fulfill({json:{run,items:[],nextCursor:null}}));
  await page.route('**/v2/sessions/'+sessionId,route=>route.fulfill({json:{
    id:sessionId,runner:'managed',officialSessionId:'official',officialRuntimeSessionId:'runtime',
  }}));
  await page.goto(path);
  const toggle=page.getByRole('button',{name:'历史会话',exact:true});
  await toggle.click();
  const side=page.locator('.as-debug-session-history');
  await expect(side.locator('li')).toHaveCount(12);
  await expect(side.getByLabel('删除会话').first()).toBeDisabled();
  await expect(side.getByLabel('复制 Trace ID').first()).toBeDisabled();
  await side.getByLabel('下一页').click();
  await side.getByLabel('复制 Trace ID').click();
  await expect.poll(()=>page.evaluate(()=>navigator.clipboard.readText())).toBe(trace);
  await side.getByLabel('打开会话 销售数据核对').click();
  await expect(page.locator('.as-message--assistant')).toContainText('上周销售额为 600 元');
  await captureDebug(page,'debug-history');
  await side.getByLabel('删除会话').click();
  await page.getByRole('button',{name:'取消',exact:true}).click();
  expect(deletes).toBe(0);
  await side.getByLabel('删除会话').click();
  await page.getByRole('button',{name:'确认删除'}).click();
  await expect(side.locator('li')).toHaveCount(12);
  await expect(page.locator('.as-message--assistant')).toHaveCount(0);
  await expect(page).toHaveURL(/session=new/);
  expect(deletes).toBe(1);
  await page.setViewportSize({width:390,height:844});
  await expect(side.getByLabel('收起历史会话')).toBeInViewport();
  await captureDebug(page,'debug-history-mobile');
  await side.getByLabel('收起历史会话').click();
  await expect(toggle).toHaveAttribute('aria-expanded','false');
  await expect(page.getByRole('button',{name:'新会话',exact:true})).toBeInViewport();
});

test('广场异步受理按会话回执找到第十二轮，按真实增量更新且不重复发送',async({page})=>{
  await setup(page,'execution',true);
  const inputText='请查询当天的销售额';
  const createdAt='2026-12-16T08:12:00Z';
  const run={id:runId,sessionId,applicationVersionId:modelId,engine:'agentscope-service-java-2.0.5',
    createdAt,status:'running',input:inputText,inputEventSeq:'120',inputEventId:'current-input',
    result:null as null|{text:string},lastSequence:'122'};
  const previous=Array.from({length:11},(_,i)=>({...run,id:'previous-'+i,status:'succeeded',
    inputEventSeq:String((i+1)*10),inputEventId:'earlier-'+i,result:{text:'旧数据 '+i},
    createdAt:'2026-12-16T08:'+String(i).padStart(2,'0')+':00Z',lastSequence:String((i+1)*10+5)}));
  const first='今日销售额',second='为 120 元',answer=first+second+'。';
  const cursors:string[]=[];
  let submissions=0,lookups=0;
  await page.route('**/api/agent-deployments/'+versionId+'/agent-session-files',route=>
    route.fulfill({json:{enabled:true,scriptFiles:false}}));
  await page.route('**/api/agent-deployments/'+versionId+'/runs',route=>{
    const request=route.request();
    submissions++;
    expect(request.headers().prefer).toBe('respond-async, wait=0');
    return route.fulfill({status:202,json:{state:'submitting',sessionId,requestKey:request.headers()['idempotency-key'],applicationVersionId:modelId,run:null}});
  });
  await page.route('**/api/agent-sessions/'+sessionId+'/submission?*',route=>{
    const params=new URL(route.request().url()).searchParams;
    expect(params.get('deploymentId')).toBe(versionId);
    const requestKey=params.get('requestKey');
    return route.fulfill({json:{accepted:true,run:null,sessionId,requestKey,
      receipt:{inputEventSeq:run.inputEventSeq,inputEventId:run.inputEventId,studio:{requestKey}}}});
  });
  await page.route('**/api/agent-applications/'+appId+'/runs*',route=>{
    expect(Object.fromEntries(new URL(route.request().url()).searchParams)).toEqual({sessionId,deploymentId:versionId});
    lookups++;
    return route.fulfill({json:{items:lookups===1 ? previous : [...previous,run]}});
  });
  await page.route('**/api/agent-runs/*/events?*',route=>{
    const url=new URL(route.request().url());
    expect(url.pathname).toBe('/api/agent-runs/'+runId+'/events');
    expect(url.searchParams.get('sessionId')).toBe(sessionId);
    const after=url.searchParams.get('after')!;
    cursors.push(after);
    const items=[
      {eventSequence:'122',eventType:'agent.output.delta',payload:{reply_id:'current',delta:first}},
      {eventSequence:'123',eventType:'agent.output.delta',payload:{reply_id:'current',delta:second}},
      {eventSequence:'124',eventType:'agent.output.completed',payload:{text:answer}},
    ].filter(item=>Number(item.eventSequence)>Number(after)&&Number(item.eventSequence)<=Number(run.lastSequence))
      .map(event=>({...event,runId,occurredAt:createdAt,completeness:'partial'}));
    return route.fulfill({json:{run,items,nextCursor:run.lastSequence}});
  });
  await page.route('**/v2/sessions/'+sessionId,route=>route.fulfill({json:{
    id:sessionId,runner:'harness',officialSessionId:'exec_'+'1'.repeat(32),officialRuntimeSessionId:'exec_'+'1'.repeat(32),
  }}));
  await page.goto('/explore/agents/chat?application='+appId+'&deployment='+versionId+'&release='+modelId);
  const input=page.getByLabel('给 Agent 发送消息');
  await input.fill(inputText);
  await input.press('Enter');
  const latest=page.locator('.as-message--assistant').last();
  await expect(latest.getByText(first,{exact:true})).toBeVisible();
  run.lastSequence='123';
  await expect(latest.getByText(first+second,{exact:true})).toBeVisible();
  await expect(page.getByLabel('请求取消运行')).toBeVisible();
  run.status='succeeded';
  run.lastSequence='124';
  run.result={text:answer};
  await expect(latest.getByText(answer,{exact:true})).toBeVisible();
  expect((await latest.innerText()).split(first)).toHaveLength(2);
  expect(cursors[0]).toBe('0');
  expect(cursors).toContain('122');
  expect(cursors).toContain('123');
  expect(lookups).toBe(2);
  expect(submissions).toBe(1);
});

test('广场新对话不读取旧运行，按发布范围选择及删除会话，按原顺序展示回复和执行', async ({page})=>{
  await setup(page,'execution',true);
  await page.setViewportSize({width:1440,height:900});
  const createdAt='2026-12-16T08:00:00Z';
  const run={id:runId,sessionId,applicationVersionId:modelId,engine:'agentscope-service-java-2.0.5',
    createdAt,status:'succeeded',input:'查询本月销售额',inputEventSeq:'1',result:{text:'本月销售额合计 30 元。'},lastSequence:'4'};
  const items=['model.call.completed','tool.call','tool.result','agent.output.completed'].map((eventType,index)=>({
    eventType,runId,eventSequence:String(index+1),occurredAt:createdAt,completeness:'partial',
    payload:index===0?{studioReply:'我先查一下销售明细。'}:index===3?{output:run.result.text}:{toolName:'sales_total'},
  }));
  await page.route('**/api/agent-deployments/'+versionId+'/agent-session-files',route=>
    route.fulfill({json:{enabled:true,scriptFiles:false}}));
  const base='**/api/agent-applications/'+appId;
  let unrestricted=0, submitted=0, scoped=0, deleted=false;
  await page.route(base+'/runs*',route=>{
    const query=new URL(route.request().url()).searchParams;
    if(query.get('deploymentId')!==versionId || !query.get('sessionId')) unrestricted++;
    if(query.get('sessionId')===sessionId && query.get('deploymentId')===versionId) {
      scoped++;
      return route.fulfill({json:{items:[run]}});
    }
    return route.fulfill({status:502,json:{code:'OFFICIAL_RUNTIME_HTTP_404'}});
  });
  await page.route(base+'/sessions?*',route=>{
    const query=new URL(route.request().url()).searchParams;
    expect(Object.fromEntries(query)).toEqual({page:'1',pageSize:'12',deploymentId:versionId});
    const records=deleted?[]:[{sessionId:'expired',title:'过期会话',createdAt,updatedAt:createdAt,lastRunId:null,traceId:null,canDelete:true}];
    return route.fulfill({json:{items:records,total:records.length,page:1,pageSize:12}});
  });
  await page.route(base+'/sessions/expired?*',route=>{
    expect(new URL(route.request().url()).searchParams.get('deploymentId')).toBe(versionId);
    expect(route.request().method()).toBe('DELETE');
    deleted=true;
    return route.fulfill({json:{sessionId:'expired',deleted:true}});
  });
  await page.route('**/api/agent-deployments/'+versionId+'/runs',route=>{
    const request=route.request();
    expect(request.headers().prefer).toBe('respond-async, wait=0');
    submitted++;
    expect(request.postDataJSON()).toEqual({input:run.input,fileAccess:true});
    return route.fulfill({status:202,json:{accepted:true,sessionId,applicationVersionId:modelId,run:null,
      receipt:{inputEventSeq:'1',studio:{requestKey:request.headers()['idempotency-key']}}}});
  });
  await page.route('**/api/agent-runs/'+runId+'?*',route=>route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/'+runId+'/events?*',route=>route.fulfill({json:{run,items,nextCursor:'4'}}));
  await page.route('**/v2/sessions/'+sessionId,route=>route.fulfill({json:{
    id:sessionId,runner:'managed',officialSessionId:'official',officialRuntimeSessionId:'runtime',
  }}));
  await page.goto('/explore/agents/chat?application='+appId+'&deployment='+versionId+'&release='+modelId);
  const input=page.getByLabel('给 Agent 发送消息');
  await expect(page.getByLabel('返回 Agent 广场')).toBeVisible();
  await expect(input).toBeEnabled();
  await expect(page.locator('.as-chat-v2__bar')).toHaveCount(0);
  await expect(page.locator('.as-header').getByLabel('历史会话')).toBeVisible();
  await expect(page.locator('.as-header').getByLabel('新会话')).toBeVisible();
  await page.getByRole('button',{name:'历史会话',exact:true}).click();
  const side=page.locator('.as-debug-session-history');
  await side.getByLabel('打开会话 过期会话').click();
  await expect(page.getByText(/运行服务找不到这段会话/)).toBeVisible();
  await expect(page.getByText(/OFFICIAL_RUNTIME_HTTP_404/)).toHaveCount(0);
  await page.getByRole('button',{name:'新会话',exact:true}).click();
  await expect(input).toBeEnabled();
  await side.getByLabel('删除会话').click();
  await page.getByRole('button',{name:'确认删除'}).click();
  await expect(side.locator('li')).toHaveCount(0);
  await side.getByLabel('收起历史会话').click();
  await expect(page.getByLabel('添加附件')).toBeVisible();
  await expect(page.getByText(/仅本轮可读写文件/)).toHaveCount(0);
  await input.fill(run.input);
  await page.getByRole('button',{name:'发送消息',exact:true}).click();
  const message=page.locator('.as-message--assistant');
  await expect(message).toContainText(run.result.text);
  const steps=message.locator('details');
  await expect(steps).not.toHaveAttribute('open','');
  await steps.locator('summary').click();
  await expect(message).toContainText(/我先查一下销售明细。.*调用工具.*已调用工具.*本月销售额合计/s);
  await captureDebug(page,'gallery-conversation');
  expect(scoped).toBeGreaterThan(0);
  expect(unrestricted).toBe(0);
  expect(submitted).toBe(1);
  expect(deleted).toBe(true);
});

test('广场会话工具合并为单行，发布状态独立于失败轮次，保留具体错误和会话操作', async ({page}) => {
  await setup(page,'execution',true);
  const run={id:runId,sessionId,applicationVersionId:modelId,engine:'agentscope-service-java-2.0.5',
    createdAt:'2026-12-16T08:00:00Z',status:'failed',input:text,lastSequence:'1',errorCode:'MODEL_RESPONSE_UNAVAILABLE_HTTP_429'};
  await page.route('**/api/agent-applications/'+appId+'/runs?*',route=>route.fulfill({json:{items:[run]}}));
  await page.route('**/api/agent-runs/'+runId+'?*',route=>route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/'+runId+'/events?*',route=>route.fulfill({json:{run,items:[],nextCursor:null}}));
  await page.goto('/explore/agents/chat?application='+appId+'&deployment='+versionId+'&release='+modelId+'&session='+sessionId);
  const header=page.locator('.as-header');
  await expect(page.locator('.as-messages')).toContainText('模型服务限制了本次请求');
  await expect(header.locator('.as-header-pill')).toHaveText('已发布');
  await expect(page.locator('.as-chat-v2__bar')).toHaveCount(0);
  const controls=['返回 Agent 广场','历史会话','复制会话 ID','新会话','执行详情'];
  for(const [width,height] of [[1920,1080],[1440,900],[390,844]]) {
    await page.setViewportSize({width,height});
    const boxes=[];
    for(const name of controls) {
      const button=header.getByRole('button',{name,exact:true});
      await expect(button).toBeInViewport();
      boxes.push((await button.boundingBox())!);
    }
    expect(boxes.every((box,i)=>!i||box.x>=boxes[i-1].x+boxes[i-1].width)).toBe(true);
    const centers=boxes.map(box=>box.y+box.height/2);
    expect(Math.max(...centers)-Math.min(...centers)).toBeLessThan(2);
    expect(await header.evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1);
    await captureDebug(page,'gallery-header-'+width);
  }
  await page.evaluate(() => {
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {writeText: async (text: string) => { document.body.dataset.copiedSession = text; }},
    });
  });
  await header.getByRole('button',{name:'复制会话 ID'}).click();
  await expect(page.locator('body')).toHaveAttribute('data-copied-session',sessionId);
  await header.getByRole('button',{name:'执行详情'}).click();
  await expect(page.getByRole('complementary',{name:'执行详情'})).toBeVisible();
  await header.getByRole('button',{name:'历史会话'}).click();
  await expect(page.locator('.as-debug-session-history')).toBeVisible();
  await expect(page.locator('.as-debug-panel')).toHaveCount(0);
  await header.getByRole('button',{name:'新会话'}).click();
  await expect(page).toHaveURL(/session=new/);
  await expect(header.getByLabel('复制会话 ID')).toHaveCount(0);
});

test('广场缺少部署信息时不会读取调试会话或发送草稿',async({page})=>{
  await setup(page,'execution',true);
  const reads:string[]=[];
  page.on('request',request=>{
    if(/\/api\/(?:agent-applications\/[^/]+\/(?:runs|compile|sessions)|agent-runs|agent-python|agent-session-files)/.test(request.url()))
      reads.push(request.url());
  });
  await page.goto('/explore/agents/chat?application='+appId+'&session='+sessionId);
  await expect(page.getByText('体验链接不完整')).toBeVisible();
  await expect(page.getByLabel('给 Agent 发送消息')).toHaveCount(0);
  expect(reads).toEqual([]);
});
