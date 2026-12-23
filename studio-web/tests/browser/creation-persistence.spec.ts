import { expect, test, type Page } from '@playwright/test';
import type { AgentDraftDefinition, CreateAgentFromDraft } from '@agent-studio/contracts/legacy/agent/applications';
import { appId, modelId, sessionId, uiFixture } from './ui-fixtures';
import type { Draft } from '../../src/features/studio/builder/session';

// Fetch is intercepted at the HTTP boundary. These tests cover UI behavior only, never database writes.
async function capture(page: Page, name: string) {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
  if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({path:'output/create-review/' + name + '.png', animations:'disabled'});
}

async function configure(page: Page) {
  await page.getByText('计划执行', {exact:true}).click();
  await page.getByText('AI Teams', {exact:true}).click();
  await page.getByRole('button', {name:'添加成员'}).click();
  await page.getByLabel('成员 1 名称').fill('核对员');
  await page.getByLabel('成员 1 职责').fill('检查清单');
  await page.getByRole('switch',{name:'共享任务进度'}).uncheck();
}

test('真实操场路由通过 POST 提交策略，刷新后通过 PATCH 保存变更（受控接口）', async ({ page }) => {
  await uiFixture(page);
  await page.route("**/agent-runtime/**", route => route.fulfill({json:{}, status:503}));
  let posted:CreateAgentFromDraft|undefined;
  let definition:AgentDraftDefinition;
  let rev = 1;
  const detail = () => ({
    application:{ id:appId, name:'审核组', kind:'multi', templateKey:'supervisor', status:'draft', currentDraftRevision:rev },
    draft:{ applicationId:appId, revision:rev, definition },
  });
  await page.route('**/api/agent-applications', async route => {
    const request = route.request();
    if(request.method() !== 'POST') return route.fallback();
    expect(request.headers()['idempotency-key']).toBeTruthy();
    posted = request.postDataJSON();
    definition = posted!.definition;
    expect(definition.members[0].allowTargets).toEqual([definition.members[1].key]);
    expect(definition.members[1].systemPrompt).toBe('检查清单');
    return route.fulfill({status:201, json:detail()});
  });
  await page.route('**/api/agent-applications/' + appId, route => route.fulfill({json:detail()}));
  await page.route('**/api/agent-applications/' + appId + '/draft', async route => {
    expect(route.request().method()).toBe('PATCH');
    expect(route.request().headers()['if-match']).toBe(String(rev));
    definition = route.request().postDataJSON().definition;
    rev++;
    return route.fulfill({json:detail()});
  });
  await page.setViewportSize({width:1440, height:900});
  await page.goto('/agents/new');
  await page.locator('#member-name').fill('审核组');
  await page.getByRole('button',{name:'Agent 模型'}).click();
  await page.getByRole('option', {name:/受控模型配置很长/}).click();
  await page.getByText('计划执行',{exact:true}).click();
  await page.getByRole('button',{name:'添加成员'}).click();
  await page.locator('#member-name').fill('核对员');
  await page.locator('#member-prompt').fill('检查清单');
  await page.getByText('AI Teams',{exact:true}).click();
  await page.getByRole('switch',{name:'共享任务进度'}).uncheck();
  await page.locator('summary').filter({hasText:'执行限制'}).click();
  await page.getByRole('spinbutton',{name:'Token 上限'}).fill('0');
  await page.getByText('计划执行',{exact:true}).evaluate(el=>el.scrollIntoView({block:'start'}));
  await capture(page, 'wired-create-1440');
  await page.getByRole('button', { name:'创建智能体', exact:true }).click();
  await expect(page).toHaveURL(/agents\/overview/);
  expect(posted?.definition).toMatchObject({kind:'multi',templateKey:'supervisor',execution:{mode:'plan',collaboration:'teams',maxTokens:0,shareProgress:false}});
  await page.getByRole('button', {name:'编排', exact:true}).click();
  await expect(page).toHaveURL(/agents\/members/);
  await page.reload();
  await page.locator('summary').filter({hasText:'执行限制'}).click();
  await expect(page.getByRole('switch',{name:'共享任务进度'})).not.toBeChecked();
  await expect(page.getByRole('spinbutton',{name:'Token 上限'})).toHaveValue('0');
  await page.getByRole('switch',{name:'共享任务进度'}).check();
  await page.getByRole('spinbutton',{name:'最大计划步骤'}).fill('27');
  await page.getByText('计划执行',{exact:true}).evaluate(el=>el.scrollIntoView({block:'start'}));
  await capture(page, 'wired-edit-1440');
  await page.getByRole('button',{name:'保存', exact:true}).click();
  await expect.poll(()=>rev).toBe(2);
  await page.reload();
  await page.locator('summary').filter({hasText:'执行限制'}).click();
  await expect(page.getByRole('switch',{name:'共享任务进度'})).toBeChecked();
  await expect(page.getByRole('spinbutton',{name:'最大计划步骤'})).toHaveValue('27');
});

test('首页会话保存后刷新恢复计划和成员（受控接口）', async ({ page }) => {
  await uiFixture(page);
  let resourceReads = 0;
  await page.route('**/api/agent-resources', route => {
    resourceReads++;
    return route.fulfill({json:{items:['skill','mcp'].map((type,i)=>({
      id:'resource-'+i, versionId:'revision-'+i, name:['核对规范','订单查询'][i],type,currentRevision:1
    }))}});
  });
  await page.route("**/agent-runtime/**", route => route.fulfill({json:{}, status:503}));
  await page.setViewportSize({width:1920,height:1080});
  const session = {
    id:sessionId, mode:'smart', revision:1, builderDeploymentId:modelId,
    draft:{name:'审核组', deploymentId:modelId, systemPrompt:'检查清单',skillVersionIds:[],mcpConnectionIds:[],memoryResourceIds:[]} as Draft,
    turns: [{input:'创建一个审核组', reply:'已整理审核组配置。', state:'applied', summary:['填写名称']}],
  };
  const index = {defaultDeploymentId:modelId, models:[{id:modelId,name:'受控模型',model:'controlled-chat'}],items:[],preference:'smart'};
  await page.route('**/api/agent-builder/sessions', route => route.fulfill({json:index}));
  await page.route('**/api/agent-builder/sessions/' + sessionId, async route => {
    if(route.request().method() === 'POST') {
      const command = route.request().postDataJSON();
      expect(command).toMatchObject({action:'save', revision:1, draft:{execution:{mode:'plan',collaboration:'teams', shareProgress:false}}});
      Object.assign(session, {draft:command.draft, saved:command.draft, revision:2,
        lastRequestKey:route.request().headers()['idempotency-key'], application:{application:{id:appId}}});
    }
    return route.fulfill({json:session});
  });
  await page.goto('/home?builder=' + sessionId);
  await configure(page);
  const tabs = page.locator('.ab-tabs');
  const initialReads = resourceReads;
  await tabs.getByRole('button',{name:'Skills'}).click();
  await expect(page.getByText('核对规范',{exact:true})).toBeVisible();
  await tabs.getByRole('button',{name:'MCP'}).click();
  await expect(page.getByText('订单查询',{exact:true})).toBeVisible();
  expect(resourceReads).toBe(initialReads);
  await tabs.getByRole('button',{name:'Agent 配置'}).click();
  await page.getByRole('button',{name:'保存 Agent'}).click();
  await expect(page.getByRole('button',{name:'打开操场'})).toBeEnabled();
  await page.reload();
  await expect(page.getByLabel('成员 1 名称')).toHaveValue('核对员');
  await expect(page.getByRole('button',{name:'保存 Agent'})).toBeDisabled();
  await page.getByRole('switch',{name:'共享任务进度'}).scrollIntoViewIfNeeded();
  await capture(page, 'wired-home-1920');
});

test('对话调试只展示当前运行授权展示的计划事件（受控接口）', async ({page}) => {
  await uiFixture(page);
  await page.route('**/agent-runtime/**', route => route.fulfill({json:{}, status:503}));
  const run = {
    id:'12345678-0000-4000-8000-000000000001', applicationId:appId, sessionId, input:'审核订单', status:'running',
    engine:'agentscope-service-java-2.0.5', lastSequence:'4', createdAt:'2026-12-13T17:12:00Z',
  };
  await page.route('**/api/agent-applications/' + appId + '/runs', route => route.fulfill({json:{items:[run]}}));
  await page.route('**/api/agent-runs/' + run.id + '?*', route => route.fulfill({json:{run}}));
  await page.route('**/api/agent-runs/' + run.id + '/events?*', route => route.fulfill({json:{run, nextCursor:null,items:[
    {eventSequence:'3',runId:run.id, eventType:'tool.operation.succeeded',payload:{studioProgress:{kind:'studio_plan', visible:true, revision:2, completed:1, total:3}}},
    {eventSequence:'4',runId:'another-run', eventType:'tool.operation.succeeded',payload:{studioProgress:{kind:'studio_plan', visible:true, revision:9, completed:2, total:2}}},
  ]}}));
  await page.setViewportSize({width:1440,height:900});
  await page.goto('/agents/debug?application=' + appId + '&session=' + sessionId + '&run=' + run.id);
  await expect(page.getByRole('progressbar',{name:'计划进度'})).toHaveAttribute('value','1');
  await expect(page.getByText('已完成 1 / 3 步')).toBeVisible();
  await capture(page, 'wired-plan-1440');
});
