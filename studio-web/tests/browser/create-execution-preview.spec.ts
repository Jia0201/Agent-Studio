import { expect, test, type Page } from '@playwright/test';

const preview = '/tests/builder-preview/index.html';

// 本地交互预览只需读取静态资源。即使预览意外接入真实 API，也不能把测试数据写出去。
async function preventWrites(page: Page) {
  const writes: string[] = [];
  await page.route('**/*', route => {
    const request = route.request();
    if (['GET', 'HEAD', 'OPTIONS'].includes(request.method())) return route.continue();
    writes.push(`${request.method()} ${new URL(request.url()).pathname}`);
    return route.abort('blockedbyclient');
  });
  return writes;
}

async function expectNoHorizontalOverflow(page: Page) {
  await expect.poll(() => page.evaluate(() =>
    document.documentElement.scrollWidth - document.documentElement.clientWidth,
  )).toBeLessThanOrEqual(1);
}

async function configureTeam(page: Page) {
  const mode = (name: string) => page.getByText(name, { exact: true });
  const setting = (name: string) => page.getByRole('switch', { name });
  const replan = setting('动态调整计划');
  const addMember = page.getByRole('button', { name: '添加成员' });

  await expect(mode('自主执行')).toBeVisible();
  await expect(mode('单智能体')).toBeVisible();
  await expect(replan).toBeHidden();
  await expect(addMember).toBeHidden();
  await mode('计划执行').click();
  await expect(replan).toBeVisible();
  await replan.check();
  await expect(replan).toBeChecked();

  await mode('主从协作').click();
  await expect(addMember).toBeHidden();
  await expect(setting('允许成员讨论')).toBeHidden();
  await mode('AI Teams').click();
  await expect(replan).toBeChecked();
  for (const name of ['共享任务进度', '允许成员讨论', '允许交叉审核']) {
    const control = setting(name);
    await expect(control).toBeVisible();
    const checked = await control.isChecked();
    await control.click();
    await expect(control).toBeChecked({ checked: !checked });
  }
  await addMember.click();
  await page.getByRole('textbox', { name: '成员 1 名称' }).fill('订单专员');
  await page.getByRole('textbox', { name: '成员 1 职责' }).fill('核对订单状态');
  await expectNoHorizontalOverflow(page);
}

async function openConfigurationPreview(page: Page) {
  await page.getByRole('button', { name: /^预览(配置)?$/ }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog.getByText('配置预览', { exact: true })).toBeVisible();
  await expect(dialog.getByText(/编排模型|决策模型/)).toHaveCount(0);
  await expect(dialog).toContainText('计划执行');
  await expect(dialog).toContainText('AI Teams');
  await expect(dialog).toContainText('订单专员');
  await expectNoHorizontalOverflow(page);
}

test('操场创建从空表单开始，按计划组织团队并预览配置', async ({ page }) => {
  const writes = await preventWrites(page);
  await page.goto(`${preview}?view=create&isolation=execution`);
  const name = page.locator('#member-name');
  await expect(name).toHaveValue('');
  await expect(page.locator('.as-member-list .as-pane-scroll button')).toHaveText(['主智能体']);
  await expect(page.locator('.as-sandbox-badge,.lucide-cpu')).toHaveCount(0);
  await expect(page.locator('.agent-execution-field .select-trigger')).toHaveCount(1);
  await expect(page.getByText(/编排模型|决策模型/)).toHaveCount(0);
  await name.fill('售后服务助手');
  await page.getByRole('button', {name:'添加成员'}).click();
  await name.fill('订单专员');
  await page.getByRole('button',{name:'Skills',exact:true}).click();
  await page.getByRole('checkbox',{name:/订单信息提取/}).check();
  await page.locator('.as-member-list').getByText('售后服务助手',{exact:true}).click();
  await expect(page.getByRole('checkbox',{name:/订单信息提取/})).not.toBeChecked();
  await page.getByRole('button',{name:'Agent 配置',exact:true}).click();
  await expect(name).toHaveValue('售后服务助手');
  await page.getByText('计划执行',{exact:true}).click();
  await page.getByText('AI Teams',{exact:true}).click();
  await openConfigurationPreview(page);
  expect(writes).toEqual([]);
});

test('首页统一执行模式只保留主智能体及成员执行模型', async ({ page }) => {
  const writes = await preventWrites(page);
  await page.goto(preview + '?view=plan&isolation=execution');
  await expect(page.getByRole('button',{name:'首页 Agent 模型连接'})).toBeVisible();
  await expect(page.getByRole('button',{name:'成员 2 模型'})).toBeVisible();
  await expect(page.getByText(/编排模型|决策模型/)).toHaveCount(0);
  await expectNoHorizontalOverflow(page);
  expect(writes).toEqual([]);
});

for (const viewport of [{ width: 1440, height: 900 }, { width: 390, height: 844 }]) {
  test(`首页回车生成草稿后预览计划与团队配置（${viewport.width}px）`, async ({ page }) => {
    await page.setViewportSize(viewport);
    const writes = await preventWrites(page);
    await page.goto(preview);
    const demand = '创建一个客服 Agent，查询订单和物流进度。';
    const input = page.getByRole('textbox', { name: '描述 Agent 创建需求' });
    await input.fill(demand);
    await input.press('Enter');
    await expect(page.getByRole('log')).toContainText(demand);
    if (viewport.width === 390) {
      await page.getByRole('button', { name: 'Agent 配置', exact: true }).click();
    }
    const name = page.getByRole('textbox', { name: 'Agent 名称' });
    await expect(name).not.toHaveValue('');
    await expect(page.getByText(/编排模型|决策模型/)).toHaveCount(0);
    await configureTeam(page);
    await openConfigurationPreview(page);
    expect(writes).toEqual([]);
  });
}

for (const [view, width, height] of [
  ['plan', 1920, 1080], ['team', 1920, 1080], ['create', 1440, 900], ['plan', 1440, 900],
  ['team', 1440, 900], ['team', 390, 844],
] as const) {
  test(`创建页预览 ${view} ${width}×${height}`, async ({ page }) => {
    const writes = await preventWrites(page);
    await page.setViewportSize({ width, height });
    await page.goto(`${preview}?view=${view}`);
    await expect(page.getByText('计划执行', { exact: true })).toBeVisible();
    if (view !== 'create') {
      await expect(page.getByRole('switch', {name:'动态调整计划'})).toBeChecked();
      await expect(page.getByRole('switch', {name:'共享任务进度'})).toBeChecked();
      if (view === 'plan') await expect(page.getByLabel('成员 2 名称')).toHaveValue('架构师');
      else await expect(page.locator('.as-member-list .as-pane-scroll button')).toHaveCount(4);
    }
    await expectNoHorizontalOverflow(page);
    await expect.poll(() => page.locator('.exe-settings').evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
    if (process.env.STUDIO_CREATE_SCREENSHOTS) {
      await page.screenshot({ path:`output/create-review/${view}-${width}.png`, animations:'disabled' });
      if (view !== 'create') {
        await page.getByRole('switch', {name:'共享任务进度'}).scrollIntoViewIfNeeded();
        await page.screenshot({ path:`output/create-review/${view}-${width}-rules.png`, animations:'disabled' });
      }
    }
    expect(writes).toEqual([]);
  });
}

test('操场预览资源、零值上限与负责人切换', async ({page}) => {
  const writes = await preventWrites(page);
  await page.goto(preview + '?view=team');
  const leader = page.getByRole('button', {name:'团队负责人'});
  await leader.click();
  await page.getByRole('option', {name:'架构师'}).click();
  await expect(leader).toContainText('架构师');
  await leader.click();
  await page.getByRole('option',{name:'项目负责人'}).click();
  await page.getByRole('button', {name:/MCP 工具/}).click();
  await page.getByRole('checkbox', {name:/订单查询/}).check();
  await page.getByRole('button',{name:'Agent 配置',exact:true}).click();
  await page.locator('summary').filter({hasText:'执行限制'}).click();
  await page.getByRole('spinbutton', {name:'Token 上限'}).fill('0');
  await page.getByRole('spinbutton', {name:'超时（秒）'}).fill('500');
  const show = page.getByRole('button',{name:'预览配置'});
  await expect(show).toBeDisabled();
  await page.getByRole('spinbutton', {name:'超时（秒）'}).fill('60');
  await show.click();
  const dialog = page.getByRole('dialog');
  await expect(dialog).toContainText('MCP 1');
  await expect(dialog).toContainText('Token 上限0');
  await expect(dialog).toContainText('60 秒');
  if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({path:'output/create-review/summary.png', animations:'disabled'});
  await page.getByRole('button', {name:'继续编辑'}).click();
  await page.getByRole('button',{name:/MCP 工具/}).click();
  await expect(page.getByRole('checkbox', {name:/订单查询/})).toBeChecked();
  expect(writes).toEqual([]);
});

for (const [width,height] of [[1920,1080],[1440,900],[390,844]] as const) {
  test(`首页主从协作的成员与资源预览 ${width}×${height}`, async ({page}) => {
    await page.setViewportSize({width,height});
    const writes = await preventWrites(page);
    await page.goto(preview + '?view=workspace');
    const input = page.getByRole('textbox', {name:'描述 Agent 创建需求'});
    await input.fill('创建一个客服 Agent，回答订单和物流问题。');
    await input.press('Enter');
    await expect(page.getByRole('log')).toContainText('创建一个客服 Agent');
    await expect(page.getByRole('button', {name:'创建会话',exact:true})).toHaveCount(0);
    if (width === 390) await page.getByRole('button',{name:'Agent 配置',exact:true}).click();
    const editor = page.getByRole('region',{name:'Agent 创建配置'});
    await expect(editor.locator('.ab-shortcuts')).toHaveCount(0);
    const runtime = editor.getByRole('button',{name:'应用执行底座'});
    await expect(runtime).toContainText('AgentScope');
    const model = editor.getByRole('button',{name:'首页 Agent 模型连接'});
    await expect(model).toContainText('Qwen');
    await runtime.click();
    for (const name of ['AgentScope','Pi','Google ADK'])
      await expect(page.getByRole('option',{name,exact:true})).toBeEnabled();
    if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({path:`output/create-review/builder-runtime-${width}.png`,animations:'disabled'});
    await page.getByRole('option',{name:'Pi',exact:true}).click();
    await expect(runtime).toContainText('Pi');
    await expect(model).toContainText('请选择兼容模型');
    await expect(page.getByRole('button',{name:'保存 Agent'})).toBeDisabled();
    await model.click();
    await expect(page.getByRole('option',{name:/Qwen/})).toHaveCount(0);
    await page.getByRole('option',{name:/DeepSeek/}).click();
    await expect(model).toContainText('DeepSeek');
    await expect(editor.getByRole('radio',{name:'主从协作'})).toBeDisabled();
    await expect(editor.getByRole('radio',{name:'计划执行'})).toBeDisabled();
    await runtime.click();
    await page.getByRole('option',{name:'AgentScope',exact:true}).click();
    await editor.getByText('主从协作',{exact:true}).click();
    for (const [n, name, responsibility] of [[1,'订单专员','核对订单与退款进度'],[2,'物流专员','查询包裹与配送时效']] as const) {
      await editor.getByRole('button',{name:'添加子智能体'}).click();
      await editor.getByLabel(`子智能体 ${n} 名称`).fill(name);
      await editor.getByLabel(`子智能体 ${n} 职责`).fill(responsibility);
    }
    await runtime.click();
    await page.getByRole('option',{name:'Pi',exact:true}).click();
    await expect(page.getByRole('button',{name:'保存 Agent'})).toBeDisabled();
    await expect(runtime).toContainText('Pi');
    await runtime.click();
    await page.getByRole('option',{name:'Google ADK',exact:true}).click();
    await expect(runtime).toContainText('Google ADK');
    await expect(model).toContainText('DeepSeek');
    await runtime.click();
    await page.getByRole('option',{name:'AgentScope',exact:true}).click();
    await model.click();
    await page.getByRole('option',{name:/Qwen/}).click();
    await editor.getByRole('button',{name:'子智能体 2 模型'}).click();
    await page.getByRole('option',{name:/DeepSeek/}).click();
    const nav = editor.getByRole('navigation',{name:'配置分类'});
    await expect(nav.getByRole('button',{name:'记忆'})).toHaveCount(0);
    await nav.getByRole('button',{name:/Skills/}).click();
    await editor.getByRole('checkbox',{name:/客服回答规范/}).check();
    await editor.getByRole('button',{name:'Skills 挂载对象'}).click();
    await page.getByRole('option',{name:/订单专员/}).click();
    await expect(editor.getByRole('checkbox',{name:/客服回答规范/})).not.toBeChecked();
    await editor.getByRole('checkbox',{name:/订单信息提取/}).check();
    await nav.getByRole('button',{name:/MCP/}).click();
    await expect(editor.getByRole('button',{name:'MCP 挂载对象'})).toContainText('订单专员');
    await editor.getByRole('checkbox',{name:/订单查询/}).check();
    await editor.getByRole('button',{name:'MCP 挂载对象'}).click();
    await page.getByRole('option',{name:/物流专员/}).click();
    await expect(editor.getByRole('checkbox',{name:/订单查询/})).not.toBeChecked();
    await editor.getByRole('checkbox',{name:/物流查询/}).check();
    if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({path:`output/create-review/builder-binding-${width}.png`,animations:'disabled'});
    await nav.getByRole('button',{name:'Agent 配置'}).click();
    const open = editor.getByRole('button',{name:'预览',exact:true});
    await expect(open).toBeInViewport();
    await expect(page.getByRole('button',{name:'保存 Agent'})).toBeEnabled();
    await editor.getByRole('button',{name:'添加子智能体'}).evaluate(el => el.scrollIntoView({block:'center'}));
    await expectNoHorizontalOverflow(page);
    if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({path:`output/create-review/builder-edit-${width}.png`,animations:'disabled'});
    await open.click();
    const dialog = page.getByRole('dialog',{name:'配置预览'});
    for (const text of ['共 3 个智能体','主从协作','订单专员','物流专员','核对订单与退款进度','qwen-plus','deepseek-chat','客服回答规范','订单查询','知识库','未挂载'])
      await expect(dialog).toContainText(text);
    const roster = dialog.getByRole('listitem');
    await expect(roster).toHaveCount(3);
    await expect(roster.nth(0)).toContainText('客服回答规范');
    await expect(roster.nth(0)).not.toContainText('订单查询');
    await expect(roster.nth(1)).toContainText('订单信息提取');
    await expect(roster.nth(1)).toContainText('订单查询');
    await expect(roster.nth(1)).not.toContainText('物流查询');
    await expect(roster.nth(2)).toContainText('物流查询');
    await expect(roster.nth(2)).toContainText('未挂载');
    await expect.poll(() => dialog.evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
    if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({path:`output/create-review/builder-resources-${width}.png`,animations:'disabled'});
    await page.keyboard.press('Escape');
    await expect(dialog).toHaveCount(0);
    await expect(editor.getByLabel('子智能体 2 名称')).toHaveValue('物流专员');
    await expect(open).toBeFocused();
    expect(writes).toEqual([]);
  });
}

for (const sandbox of [false, true]) {
  test('首页流式回复在终态前可见，完整配置只在最后一帧生效 · ' + (sandbox ? '隔离' : '普通'), async ({page}) => {
    await page.setViewportSize({width:1440,height:900});
    const writes = await preventWrites(page);
    await page.goto(preview+'?view=workspace');
    const input = page.getByRole('textbox',{name:'描述 Agent 创建需求'});
    await input.fill('创建营销助手');
    // Gate the last frame on a browser assertion, not on an arbitrary network delay.
    await page.evaluate(isolated => {
      const original = window.fetch;
      window.fetch = async (url, init) => {
        if (init?.method !== 'POST' || !String(url).includes('/agent-builder/sessions/')) return original(url,init);
        if (new Headers(init.headers).get('Accept') !== 'text/event-stream') throw Error('Missing stream request');
        const reply = await original(url,init);
        const session = await reply.json();
        session.turns[0].reply = '建议创建营销助手，负责内容规划。';
        session.draft.name = '营销助手';
        const environment = isolated ? {environment:'sandbox',runner:'harness'} : {environment:'agentscope'};
        const records = ['accepted','catalog','runtime','submitted','model','reply',
          ...(isolated ? ['sandbox_closed'] : []),'validated'].map((step,i) => ({
          step, at:new Date(Date.UTC(2026,11,15,1,2,3+i)).toISOString(),
          ...(step==='catalog' ? {models:2,skills:2,mcp:2,memory:1} : {}),
          ...(step==='runtime' && isolated ? environment : {}),
        }));
        Object.assign(session.turns[0], {records, ...environment, tools:[], scripts:[]});
        const body = new ReadableStream({
          start(controller) {
            const emit = (event:unknown) => controller.enqueue(new TextEncoder().encode('data: '+JSON.stringify(event)+'\n\n'));
            for (const record of records.slice(0,5)) emit({type:'progress',record});
            window.addEventListener('test:first-reply', () => emit({type:'delta',text:'建议创建营销助手'}),{once:true});
            window.addEventListener('test:finish-reply', () => {
              emit({type:'delta',text:'，负责内容规划。'});
              for (const record of records.slice(5)) emit({type:'progress',record});
              emit({type:'done',session});
              controller.close();
            },{once:true});
          },
        });
        return new Response(body,{headers:{'Content-Type':'text/event-stream'}});
      };
    }, sandbox);
    await input.press('Enter');
    const log = page.getByRole('log');
    const name = page.getByRole('textbox',{name:'Agent 名称'});
    await expect(log.getByText('收到，我会先核对当前配置和可用资源。')).toBeVisible();
    await expect(log.getByText('正在等待模型回复')).toBeVisible();
    await expect(log.getByText(/Skills 2 · MCP 2/)).toBeVisible();
    await expect(log.getByText('已调用模型')).toBeVisible();
    await expect(log.getByText(/建议创建营销助手/)).toHaveCount(0);
    if (sandbox) await expect(log.getByText('已确认整会话隔离')).toBeVisible();
    await expect(log.getByText('已确认隔离会话关闭')).toHaveCount(0);
    const prefix = 'output/create-review/builder-' + (sandbox ? 'sandbox-' : '');
    if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({path:prefix+'progress-1440.png',animations:'disabled'});
    await page.evaluate(() => {window.dispatchEvent(new Event('test:first-reply'));});
    await expect(log.getByText('建议创建营销助手',{exact:true})).toBeVisible();
    await expect(name).toHaveValue('');
    await expect(page.getByRole('button',{name:'保存 Agent'})).toBeDisabled();
    await page.evaluate(() => {window.dispatchEvent(new Event('test:finish-reply'));});
    await expect(log.getByText('建议创建营销助手，负责内容规划。',{exact:true})).toBeVisible();
    await expect(log.getByText(/建议创建营销助手/)).toHaveCount(1);
    await expect(name).toHaveValue('营销助手');
    await log.getByText(sandbox ? '执行记录 · 8' : '执行记录 · 7').click();
    await expect(log.getByText('本轮未调用业务工具')).toBeVisible();
    await expect(log.getByText('本轮未执行脚本')).toBeVisible();
    if (sandbox) {
      await expect(log.getByText('AgentScope Harness · 整会话隔离')).toBeVisible();
      await expect(log.getByText('已确认隔离会话关闭')).toBeVisible();
    } else await expect(log.getByText('AgentScope · 整会话沙箱未启用')).toBeVisible();
    if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({path:prefix+'records-1440.png',animations:'disabled'});
    expect(writes).toEqual([]);
  });
}
