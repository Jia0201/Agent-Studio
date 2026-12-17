import { expect, test, type Page } from '@playwright/test';
import { createHash } from 'node:crypto';
import { FALLBACK_RUNTIMES } from '../../src/shared/api/runtimeApi';
import { appId, modelId, sessionId, runId, uiFixture } from './ui-fixtures';

const path = '/agents/debug?application=' + appId;
const versionId = 'ffffffff-ffff-4fff-8fff-ffffffffffff';
const picker = (page: Page) => page.getByRole('button', {name:'权限策略', exact:true});
const menu = (page: Page) => page.getByRole('dialog', {name:'选择权限策略'});
const choice = (page: Page, name: string) => menu(page).getByRole('button', {name});

async function debugPage(page: Page, enabled = true, sessionEnabled = enabled) {
  await uiFixture(page);
  const detail = {
    application: {id:appId, name:'数据分析助手', goal:'汇总 CSV 数据，检查异常项。', source:'platform',
      kind:'single', status:'pending_publish', currentDraftRevision:1, memberCount:1, updatedAt:'2026-12-15T01:00:00Z'},
    draft: {id:'draft', applicationId:appId, revision:1, updatedAt:'2026-12-15T01:00:00Z', definition: {
      kind:'single', templateKey:'single', members:[{key:'main', name:'数据分析助手', role:'main',
        systemPrompt:'仅按需分析数据。', deploymentId:modelId, skillVersionIds:[], mcpConnectionIds:[]}],
    }},
  };
  await page.route('**/agent-runtime/**', route => route.fulfill({
    json: {...FALLBACK_RUNTIMES, sessionIsolation:'required', pythonAnalysis:enabled},
  }));
  await page.route('**/api/agent-applications/'+appId, route => route.fulfill({json:detail}));
  await page.route('**/api/agent-applications/'+appId+'/compile', route => route.fulfill({json:{versionId,sourceDraftRevision:1}}));
  await page.route('**/api/agent-session-files', route => route.fulfill({json:{enabled:true,scriptFiles:true}}));
  const state={sessions: [] as Array<string|null>};
  await page.route('**/api/agent-python?*', route => {
    const params = new URL(route.request().url()).searchParams;
    state.sessions.push(params.get('sessionId'));
    expect(params.get('applicationId')).toBe(appId);
    return route.fulfill({json:{enabled:params.has('sessionId') ? sessionEnabled : enabled}});
  });
  return state;
}

async function capture(page: Page, name: string) {
  if (process.env.UI_SCREENSHOT_DIR || process.env.STUDIO_CREATE_SCREENSHOTS)
    await page.screenshot({path:(process.env.UI_SCREENSHOT_DIR ?? 'output/runs/agent-python-ui')+'/'+name+'.png',animations:'disabled'});
}

test('调试中选择脚本权限与附件一起发送，最大权限不带到新会话', async ({page}) => {
  const state = await debugPage(page);
  let run:Record<string, unknown> | undefined;
  await page.route('**/api/agent-applications/'+appId+'/runs*', route => route.fulfill({json:{items:run?[run]:[]}}));
  await page.route('**/api/agent-runs/'+runId+'?*', route => route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/'+runId+'/events?*', route => route.fulfill({json:{items:[],run,nextCursor:null}}));
  await page.route('**/api/agent-runs', route => {
    const request = route.request();
    run = {
      id:runId, sessionId, applicationVersionId:versionId, input:request.postDataJSON().input,
      engine:'agentscope-service-java-2.0.5', lastSequence:'2', createdAt:'2026-12-15T01:00:00Z',
      status:'succeeded', inputEventSeq:'1', result:{text:'测试汇总成功'},
    };
    return route.fulfill({json:{run,accepted:true,sessionId,
      receipt:{inputEventSeq:'1', studio:{requestKey:request.headers()['idempotency-key']}}}});
  });
  await page.goto(path);
  await expect(picker(page)).toHaveText('权限策略 · 按需执行');
  await page.getByLabel('给 Agent 发送消息').fill('请按地区汇总销售额，找出销售额最高的地区。');
  await page.getByLabel('选择本轮附件').setInputFiles({
    name:'sales.csv', mimeType:'text/csv', buffer:Buffer.from('region,sales\n杭州,10\n上海,20\n'),
  });
  await expect(page.getByRole('button',{name:'移除附件 sales.csv'})).toBeVisible();
  for (const [width,height] of [[1920,1080],[1440,900],[760,820]]) {
    await page.setViewportSize({width,height});
    await picker(page).click();
    await expect(choice(page,'按需执行')).toHaveAttribute('aria-pressed','true');
    await expect(choice(page,'每次确认')).toBeVisible();
    await expect(choice(page,'最大权限')).toHaveAttribute('aria-pressed','false');
    await expect(menu(page).locator('small')).toHaveCount(3);
    await expect(menu(page).getByText(/独立禁网沙箱/)).toBeInViewport();
    await expect(menu(page)).toBeInViewport({ratio:1});
    await capture(page,'python-modes-'+width);
    await page.keyboard.press('Escape');
    await expect(menu(page)).toHaveCount(0);
    await expect(picker(page)).toBeInViewport();
    await expect(page.getByRole('button',{name:'发送消息'})).toBeInViewport();
  }
  await page.setViewportSize({width:1440,height:900});
  await picker(page).click();
  await choice(page,'最大权限').click();
  const next = page.waitForRequest(r=>r.method()==='POST' && r.url().endsWith('/api/agent-runs'));
  await page.getByRole('button',{name:'发送消息'}).click();
  const body=(await next).postDataJSON();
  expect(body.scriptMode).toBe('full');
  expect(body.attachments[0].name).toBe('sales.csv');
  expect(body).not.toHaveProperty('code');
  expect(body).not.toHaveProperty('scriptContext');
  await expect.poll(() => state.sessions).toEqual([null,sessionId]);
  await expect(picker(page)).toHaveText('权限策略 · 最大权限');
  await page.getByRole('button',{name:'新会话',exact:true}).first().click();
  await expect(picker(page)).toHaveText('权限策略 · 按需执行');
  expect(state.sessions).toEqual([null,sessionId,null]);
});

test('无权限时隐藏选择器，普通提交不携带脚本权限', async ({page}) => {
  await debugPage(page,false);
  await page.goto(path);
  await page.getByLabel('给 Agent 发送消息').fill('你好');
  await expect(picker(page)).toHaveCount(0);
  const next = page.waitForRequest(r=>r.method()==='POST' && r.url().endsWith('/api/agent-runs'));
  await page.getByRole('button',{name:'发送消息'}).click();
  expect((await next).postDataJSON()).not.toHaveProperty('scriptMode');
});

test('已发布的体验入口不查询和展示脚本权限', async ({page}) => {
  const state = await debugPage(page);
  await page.goto(path+'&deployment='+versionId);
  await expect(page.getByLabel('给 Agent 发送消息')).toBeVisible();
  await expect(picker(page)).toHaveCount(0);
  expect(state.sessions).toEqual([]);
});

for (const [mode,label] of [['auto','按需执行'],['confirm','每次确认']] as const) {
  test('无附件的本人调试提交使用'+label, async ({page}) => {
    await debugPage(page);
    await page.goto(path);
    await expect(picker(page)).toHaveText('权限策略 · 按需执行');
    if (mode === 'confirm') {
      await picker(page).click();
      await expect(choice(page,'按需执行')).toBeFocused();
      await page.keyboard.press('ArrowDown');
      await expect(choice(page,label)).toBeFocused();
      await page.keyboard.press('Enter');
      await expect(picker(page)).toHaveText('权限策略 · 每次确认');
    }
    await page.getByLabel('给 Agent 发送消息').fill('算出这组数字的中位数 3、4、5');
    const next = page.waitForRequest(r=>r.method()==='POST' && r.url().endsWith('/api/agent-runs'));
    await page.getByRole('button',{name:'发送消息'}).click();
    const body=(await next).postDataJSON();
    expect(body.scriptMode).toBe(mode);
    expect(body.attachments ?? []).toEqual([]);
    expect(body).not.toHaveProperty('scriptContext');
  });
}

async function openExistingSession(page: Page, fields: Record<string, unknown>, sessionEnabled = true) {
  const state = await debugPage(page,true,sessionEnabled);
  const run = {
    id:runId, sessionId, applicationVersionId:versionId, input:'请计算季度销售额的中位数。',
    engine:'agentscope-service-java-2.0.5', lastSequence:'4', createdAt:'2026-12-15T01:00:00Z', result:null,
    errorCode:null, safeMessage:null, ...fields,
  };
  await page.route('**/api/agent-applications/'+appId+'/runs*', route => route.fulfill({json:{items:[run]}}));
  await page.route('**/api/agent-runs/'+runId+'?*', route => route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/'+runId+'/events?*', route => route.fulfill({json:{items:[],run,nextCursor:null}}));
  await page.setViewportSize({width:1440,height:900});
  await page.goto(path+'&session='+sessionId+'&run='+runId);
  return state;
}

test('应用具备脚本权限但历史会话未授权时仅能普通发送', async ({page}) => {
  const state = await openExistingSession(page,{status:'succeeded'},false);
  await expect.poll(() => state.sessions).toEqual([sessionId]);
  await expect(page.getByText('请计算季度销售额的中位数。').first()).toBeVisible();
  await expect(picker(page)).toHaveCount(0);
  await page.getByLabel('给 Agent 发送消息').fill('谢谢');
  const next = page.waitForRequest(r=>r.method()==='POST' && r.url().endsWith('/api/agent-runs'));
  await page.getByRole('button',{name:'发送消息'}).click();
  const body = (await next).postDataJSON();
  expect(body.sessionId).toBe(sessionId);
  expect(body).not.toHaveProperty('scriptMode');
});

test('编译版本发生变化时禁止将原会话的最大权限带到隐式新会话', async ({page}) => {
  let attempts = 0;
  await openExistingSession(page, {status:'succeeded',applicationVersionId:'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'});
  await page.route('**/api/agent-runs', route => {
    attempts++;
    return route.fulfill({json:{},status:400});
  });
  await expect(page.getByText('请计算季度销售额的中位数。').first()).toBeVisible();
  await picker(page).click();
  await choice(page,'最大权限').click();
  await page.getByLabel('给 Agent 发送消息').fill('换一个季度');
  await page.getByRole('button',{name:'发送消息'}).click();
  await expect(page.getByText(/请新建会话并重新选择权限策略/).first()).toBeVisible();
  expect(attempts).toBe(0);
});

const approvalId = '550e8400-e29b-41d4-a716-446655440001';
const code = [
  '# 按季度统计销售额',
  'from statistics import median',
  '',
  'sales = [12300, 14800, 15700, 16900]',
  'print("销售额中位数", median(sales))',
].join('\n');
const inputSha256 = createHash('sha256').update(code).digest('hex');

async function openApproval(page: Page) {
  await openExistingSession(page, {status:'waiting_tool_confirmation', toolConfirmations:[{
    id:approvalId, toolName:'studio_python', canDecide:true,
    expiresAt:new Date(Date.now()+180000).toISOString(), inputSha256, code:'print(12345)',
  }]});
  const approval=page.getByRole('article',{name:'studio_python'});
  await expect(approval.getByRole('button',{name:'查看脚本'})).toBeVisible();
  return approval;
}

test('无需先预览即可直接决定，提交结果未知时不重复提交',async ({page}) => {
  const approval = await openApproval(page);
  await approval.getByText('调用标识').click();
  await expect(approval.getByText(/脚本摘要/)).toBeVisible();
  await expect(approval.getByText(/独立禁网沙箱/)).toBeVisible();
  await expect(page.getByText('print(12345)')).toHaveCount(0);
  await capture(page,'python-approval-1440');
  const decisions:unknown[]=[];
  await page.route('**/api/agent-runs/'+runId+'/tool-confirmations/**', route => {
    expect(new URL(route.request().url()).searchParams.get('sessionId')).toBe(sessionId);
    decisions.push(route.request().postDataJSON());
    return route.abort('connectionclosed');
  });
  const approve = approval.getByRole('button',{name:'同意本次调用'});
  await approve.click();
  await expect(approval.getByText(/不会重复提交/)).toBeVisible();
  await expect(approve).toHaveCount(0);
  expect(decisions).toEqual([{decision:'approve'}]);
});

test('只在查看脚本时请求、核对待执行的脚本，收起后重新获取，拒绝时清除源码', async ({page}) => {
  let reads = 0;
  page.on('request', request => {
    if (request.url().includes('/api/agent-python/approvals/')) reads++;
  });
  const approval = await openApproval(page);
  expect(reads).toBe(0);
  await page.route('**/api/agent-python/approvals/**', route => {
    const url = new URL(route.request().url());
    expect(url.pathname).toBe('/api/agent-python/approvals/'+approvalId);
    expect(url.searchParams.get('runId')).toBe(runId);
    expect(url.searchParams.get('sessionId')).toBe(sessionId);
    return route.fulfill({json:{code, approvalId, inputSha256, runId}});
  });
  const source = approval.locator('pre');
  await approval.getByRole('button',{name:'查看脚本'}).click();
  await expect(source).toHaveText(code);
  await expect(approval.getByRole('button',{name:'同意本次调用'})).toBeEnabled();
  await capture(page,'python-source-1440');
  await approval.getByRole('button',{name:'收起脚本'}).click();
  await expect(source).toHaveCount(0);
  await approval.getByRole('button',{name:'查看脚本'}).click();
  await expect(source).toHaveText(code);
  expect(reads).toBe(2);
  await page.route('**/api/agent-runs/'+runId+'/tool-confirmations/**', route => {
    expect(route.request().postDataJSON()).toEqual({decision:'reject'});
    return route.fulfill({json:{accepted:true,confirmationId:approvalId}});
  });
  await approval.getByRole('button',{name:'拒绝'}).click();
  await expect(source).toHaveCount(0);
  await expect(approval.getByText(/决定已受理/)).toBeVisible();
});

test('返回的脚本内容与摘要不一致时阻止同意且不展示源码', async ({page}) => {
  const approval = await openApproval(page);
  await page.route('**/api/agent-python/approvals/**', route =>
    route.fulfill({json:{code:code+'\nprint(0)',approvalId, inputSha256, runId}}));
  await approval.getByRole('button',{name:'查看脚本'}).click();
  await expect(approval.getByRole('alert')).toBeVisible();
  await expect(approval.locator('pre')).toHaveCount(0);
  await expect(approval.getByRole('button',{name:'同意本次调用'})).toBeDisabled();
  await expect(approval.getByRole('button',{name:'拒绝'})).toBeEnabled();
});
