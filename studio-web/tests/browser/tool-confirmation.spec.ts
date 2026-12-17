import { expect, test, type Page } from '@playwright/test';
import type { AgentRunView, ToolConfirmationView } from '@agent-studio/contracts/legacy/agent/executions';
import { appId, sessionId, uiFixture } from './ui-fixtures';

const runId = '12345678-0000-4000-8000-000000000001';
const url = '/agents/debug?application=' + appId + '&session=' + sessionId + '&run=' + runId;
const order: ToolConfirmationView = {
  id:'550e8400-e29b-41d4-a716-446655440001', toolName:'lookup_order', canDecide:true,
  expiresAt:'2099-01-01T00:00:00Z', inputSha256:'a'.repeat(64),
};
const audit: ToolConfirmationView = {
  id:'550e8400-e29b-41d4-a716-446655440002', toolName:'check_status', canDecide:true, expiresAt:order.expiresAt,
};

// Isolate browser behavior at the network boundary. No model, database, or external tool is called.
async function controlledRun(page:Page, tickets:ToolConfirmationView[]) {
  await uiFixture(page);
  await page.route('**/agent-runtime/**', route => route.fulfill({json:{},status:503}));
  const run:AgentRunView = {
    id:runId, sessionId, applicationVersionId:appId, input:'核对订单', status:'waiting_tool_confirmation',
    engine:'agentscope-service-java-2.0.5', lastSequence:'4', createdAt:'2026-12-13T17:12:00Z', result:null,
    errorCode:null, safeMessage:null, toolConfirmations:tickets,
  };
  const submissions: {id:string;decision:string}[] = [];
  const control = {run, submissions, receipt:'ok' as 'ok'|'lost'|'wrong'|'denied'|'conflict', reads:0};
  await page.route('**/api/agent-applications/' + appId + '/runs*', route => route.fulfill({json:{items:[run]}}));
  await page.route('**/api/agent-runs/' + run.id + '?*', route => route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/' + run.id + '/events?*', route => {
    control.reads++;
    return route.fulfill({json:{run,nextCursor:null,items:[]}});
  });
  await page.route('**/api/agent-runs/*/tool-confirmations/*?*', route => {
    const req = route.request();
    const target = new URL(req.url());
    const id = target.pathname.split('/').pop()!;
    expect(target.pathname).toBe('/api/agent-runs/' + runId + '/tool-confirmations/' + id);
    expect(target.searchParams.get('sessionId')).toBe(sessionId);
    expect(req.method()).toBe('POST');
    expect(req.headers()['x-studio-request']).toBe('1');
    const body = req.postDataJSON();
    expect(body).toEqual({decision:expect.stringMatching(/^(approve|reject)$/)});
    submissions.push({id, decision:body.decision});
    if (control.receipt === 'lost') return route.abort('connectionreset');
    if (control.receipt === 'denied') return route.fulfill({status:403,json:{code:'FORBIDDEN'}});
    if (control.receipt === 'conflict') return route.fulfill({status:409,json:{code:'APPROVAL_EXPIRED'}});
    return route.fulfill({status:202,json:{accepted:true, confirmationId:control.receipt==='wrong' ? order.id : id}});
  });
  return control;
}

test('调试页逐项决定，受理后仍等待同一运行结果，双击不重复提交', async ({page}) => {
  const fixture = await controlledRun(page, [Object.assign({},order,{arguments:{detail:'绝不可展示'}}),audit]);
  await page.setViewportSize({width:1440,height:900});
  await page.goto(url);
  const first = page.getByRole('article',{name:order.toolName});
  const second = page.getByRole('article',{name:audit.toolName});
  await expect(first.getByRole('button',{name:'同意本次调用'})).toBeVisible();
  await expect(page.getByText(/^配置 \d+ · 等待工具确认$/)).toBeVisible();
  await expect(page.getByText('绝不可展示')).toHaveCount(0);
  await first.getByText('调用标识').click();
  await expect(first.getByText(order.inputSha256!)).toBeVisible();
  if (process.env.STUDIO_CREATE_SCREENSHOTS)
    await page.screenshot({path:'output/create-review/approval-1440.png',animations:'disabled'});
  await first.getByRole('button',{name:'同意本次调用'}).evaluate(el => {
    (el as HTMLButtonElement).click();
    (el as HTMLButtonElement).click();
  });
  await expect(first.getByText('决定已受理，等待本次运行更新。')).toBeVisible();
  await expect(first.getByRole('button')).toHaveCount(0);
  await expect(page.getByRole('button',{name:'发送消息'})).toHaveCount(0);
  await second.getByRole('button',{name:'拒绝'}).click();
  await expect(second.getByText('决定已受理，等待本次运行更新。')).toBeVisible();
  expect(fixture.submissions).toEqual([{id:order.id,decision:'approve'},{id:audit.id,decision:'reject'}]);
  fixture.run.status = 'succeeded';
  fixture.run.result = {text:'本轮核对已结束'};
  await page.getByRole('button',{name:'刷新运行状态'}).click();
  await expect(page.getByText('本轮核对已结束')).toBeVisible();
  await expect(page.getByRole('region',{name:'工具调用确认'})).toHaveCount(0);
  await page.getByLabel('给 Agent 发送消息').fill('下一轮');
  await expect(page.getByRole('button',{name:'发送消息'})).toBeEnabled();
  expect(fixture.submissions).toHaveLength(2);
});

test('断线和错票只读核对，重载和刷新不重新派发', async ({page}) => {
  const fixture = await controlledRun(page,[order,audit]);
  fixture.receipt = 'lost';
  await page.goto(url);
  const first = page.getByRole('article',{name:order.toolName});
  await first.getByRole('button',{name:'拒绝'}).click();
  await expect(first.getByText(/决定是否送达尚不明确/)).toBeVisible();
  const reads = fixture.reads;
  await page.getByRole('button',{name:'刷新确认状态'}).click();
  await expect.poll(()=>fixture.reads).toBeGreaterThan(reads);
  await page.reload();
  await expect(first.getByText(/决定是否送达尚不明确/)).toBeVisible();
  await expect(first.getByRole('button')).toHaveCount(0);
  // A mismatched response must never be shown as accepted.
  fixture.receipt = 'wrong';
  const second = page.getByRole('article',{name:audit.toolName});
  await second.getByRole('button',{name:'同意本次调用'}).click();
  await expect(second.getByText(/决定是否送达尚不明确/)).toBeVisible();
  expect(fixture.submissions).toEqual([{id:order.id,decision:'reject'},{id:audit.id,decision:'approve'}]);
});

test('票据过期、无权决定、跨会话或取消时不能确认', async ({page}) => {
  const fixture=await controlledRun(page,[{...order,expiresAt:'2020-01-01T00:00:00Z'},{...audit,canDecide:false}]);
  await page.goto(url);
  await expect(page.getByText('确认单已过期。')).toBeVisible();
  await expect(page.getByText('当前不可提交决定。')).toBeVisible();
  await expect(page.getByRole('button',{name:'同意本次调用'})).toHaveCount(0);
  fixture.run.toolConfirmations = [order];
  await page.goto(url.replace(sessionId,'another-session'));
  await expect(page.getByRole('region',{name:'工具调用确认'})).toHaveCount(0);
  fixture.run.status='cancel_requested';
  await page.goto(url);
  await expect(page.getByText(/正在等待执行器确认取消/)).toBeVisible();
  await expect(page.getByRole('region',{name:'工具调用确认'})).toHaveCount(0);
  expect(fixture.submissions).toEqual([]);
});

test('明确拒绝授权可在刷新后复核权限，已失效确认单禁止再发',async ({page}) => {
  const fixture=await controlledRun(page,[order]);
  fixture.receipt='denied';
  await page.goto(url);
  const approve=page.getByRole('button',{name:'同意本次调用'});
  await approve.click();
  await expect(page.getByText(/请核对权限并刷新/)).toBeVisible();
  await page.getByRole('button',{name:'刷新确认状态'}).click();
  fixture.receipt='conflict';
  await approve.click();
  await expect(page.getByText(/确认单已处理或失效/)).toBeVisible();
  await page.getByRole('button',{name:'刷新确认状态'}).click();
  await expect(approve).toHaveCount(0);
  expect(fixture.submissions).toHaveLength(2);
});

const planEvent = (sequence:string,completed:number) => ({
  eventSequence:sequence,runId,eventType:'tool.operation.succeeded',
  payload:{studioProgress:{kind:'studio_plan',visible:true,revision:1,completed,total:1}},
});

test('委派显示固定成员名称，成功状态只在持久事件翻页完成后展示', async ({page})=>{
  const member={...order,toolName:'agent_spawn',targetMemberName:'审核'};
  const fixture=await controlledRun(page,[member]);
  let finalPage=false;
  let release!:()=>void;
  const gate=new Promise<void>(resolve=>{release=resolve;});
  const done={...fixture.run,lastSequence:'27',status:'succeeded',result:{text:'负责人已完成汇总'}};
  await page.route('**/api/agent-runs/' + runId + '/events?*',async route=>{
    const after=new URL(route.request().url()).searchParams.get('after');
    if(!fixture.submissions.length) return route.fulfill({json:{run:fixture.run,items:[planEvent('4',0)],nextCursor:'4'}});
    if(after==='0') return route.fulfill({json:{run:done,items:[planEvent('4',0)],nextCursor:'11'}});
    expect(after).toBe('11');
    finalPage=true;
    await gate;
    return route.fulfill({json:{run:done,items:[planEvent('26',1)],nextCursor:'27'}});
  });
  await page.goto(url);
  const panel=page.getByRole('article',{name:'agent_spawn'}).filter({hasText:member.id});
  await expect(panel.getByText('委派给 审核')).toBeVisible();
  await expect(panel.locator('code').filter({hasText:'agent_spawn'})).toBeVisible();
  await expect(page.getByText('已完成 0 / 1 步')).toBeVisible();
  await panel.getByRole('button',{name:'同意本次调用'}).click();
  await expect.poll(()=>finalPage).toBe(true);
  await expect(page.locator('.as-conversation__toolbar .as-status')).toHaveText('等待工具确认');
  release();
  await expect(page.locator('.as-conversation__toolbar .as-status')).toHaveText('已完成');
  await expect(page.getByText('已完成 1 / 1 步')).toBeVisible();
  await expect(page.locator('.as-execution-facts > div').filter({hasText:'持久事件'}).locator('dd')).toHaveText('2');
  expect(fixture.submissions).toEqual([{id:order.id,decision:'approve'}]);
});

test('详情先收到终态，稍后到达的旧事件页不覆盖终态并补读最后进度', async ({page})=>{
  const fixture=await controlledRun(page,[order]);
  const waiting={...fixture.run};
  let finalReads=0;
  let release!:()=>void;
  const gate=new Promise<void>(resolve=>{release=resolve;});
  await page.route('**/api/agent-runs/' + runId + '/events?*',async route=>{
    if(fixture.run.status==='succeeded') {
      finalReads++;
      if(finalReads===1) await gate;
      else return route.fulfill({json:{run:fixture.run,items:[planEvent('4',0),planEvent('26',1)],nextCursor:'27'}});
    }
    return route.fulfill({json:{run:waiting,items:[planEvent('4',0)],nextCursor:'4'}});
  });
  await page.goto(url);
  await expect(page.getByText('已完成 0 / 1 步')).toBeVisible();
  Object.assign(fixture.run,{lastSequence:'27',status:'succeeded',result:{text:'负责人已完成汇总'}});
  await page.getByRole('button',{name:'刷新运行状态'}).click();
  await expect(page.locator('.as-conversation__toolbar .as-status')).toHaveText('已完成');
  release();
  await expect(page.getByText('已完成 1 / 1 步')).toBeVisible();
  await expect(page.locator('.as-conversation__toolbar .as-status')).toHaveText('已完成');
  expect(finalReads).toBe(2);
  expect(fixture.submissions).toHaveLength(0);
});
