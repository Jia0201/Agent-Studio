import { expect, test, type Page } from '@playwright/test';
import { modelId, uiFixture } from './ui-fixtures';

const output = 'output/playground-toolbar';
const toolbar = (page: Page) => page.getByTestId('chat-topbar');

test('调试面板始终在工具栏下方，展开时双模型选择器和各类型操作不移位', async ({page}) => {
  await uiFixture(page);
  await page.emulateMedia({reducedMotion:'reduce'});
  await page.goto('/playground/chat');
  const bar = toolbar(page);
  const trigger = bar.getByRole('button', {name:'调试', exact:true});
  const panel = page.getByRole('complementary', {name:'调试', exact:true});
  const input = page.getByTestId('chat-input');
  const geometry = () => bar.locator('nav, .segment, .model-picker-trigger, .topbar-actions > button')
    .evaluateAll(nodes => nodes.map(node => {
      const {x,y,width,height} = node.getBoundingClientRect();
      return {x,y,width,height};
    }));
  await bar.getByRole('button',{name:'双模型', exact:true}).click();
  await input.fill('保留我的消息');
  for (const width of [1920,1440,1120,820,390]) {
    await page.setViewportSize({width,height:width === 1920 ? 1080 : 900});
    await expect(bar.getByRole('button',{name:'模型 B',exact:true})).toBeInViewport();
    const before = await geometry();
    await trigger.click();
    await expect(panel.getByRole('tab',{name:'参数'})).toBeInViewport();
    await expect.poll(geometry).toEqual(before);
    const header = (await bar.boundingBox())!;
    const area = (await page.getByTestId('workarea').boundingBox())!;
    const debug = (await panel.boundingBox())!;
    expect(header.width).toBeCloseTo(area.width, 0);
    expect(debug.y).toBeGreaterThanOrEqual(header.y + header.height - 1);
    expect(debug.x + debug.width).toBeLessThanOrEqual(header.x + header.width + 1);
    await expect.poll(() => page.locator('.chat-topbar, .workarea, .debug-body')
      .evaluateAll(nodes => nodes.every(node => node.scrollWidth <= node.clientWidth + 1))).toBe(true);
    if (width >= 1440) {
      const field = (await input.boundingBox())!;
      expect(field.x + field.width).toBeLessThanOrEqual(debug.x);
    }
    await page.keyboard.press('Escape');
    await expect(trigger).toBeFocused();
    await expect(input).toHaveValue('保留我的消息');
  }
  await page.setViewportSize({width:1440,height:900});
  for (const label of ['视觉','图像','音频','视频']) {
    await bar.getByRole('button',{name:label,exact:true}).click();
    const before = await geometry();
    await trigger.click();
    await expect(panel).toBeInViewport();
    await expect.poll(geometry).toEqual(before);
    await panel.getByRole('button',{name:'关闭调试'}).click();
  }
});

test('决策和语言来回切换时导航位置稳定，未配置决策模型时选择为空且无法运行', async ({page}) => {
  await uiFixture(page);
  await page.emulateMedia({reducedMotion:'reduce'});
  await page.goto('/playground/chat');
  const types = page.getByRole('navigation', {name:'模型实验类型'});
  const decision = types.getByRole('button',{name:'决策 JEV',exact:true});
  const language = types.getByRole('button',{name:'语言',exact:true});
  const search = page.getByTestId('studio-topbar').getByRole('button',{name:'搜索 Agent、页面、资源'});
  for (const width of [1440,1120,820,390]) {
    await page.setViewportSize({width,height:800});
    await expect(language).toHaveAttribute('aria-current','page');
    await decision.hover();
    const before = await decision.boundingBox();
    const searchBefore = await search.boundingBox();
    const topbarBefore = await toolbar(page).boundingBox();
    await decision.click();
    await expect(decision).toHaveAttribute('aria-current','page');
    expect.soft(await decision.boundingBox(), '宽度 ' + width).toEqual(before);
    expect.soft(await search.boundingBox()).toEqual(searchBefore);
    expect.soft(await toolbar(page).boundingBox()).toEqual(topbarBefore);
    await expect(toolbar(page).getByRole('button',{name:/配置.*模型/})).toHaveCount(0);
    const picker = page.locator('.decision-fields .model-picker-trigger');
    await expect(picker).toBeInViewport();
    await expect(picker).toBeDisabled();
    await expect(picker).toHaveText('');
    await expect(page.getByRole('button',{name:'运行决策'})).toBeDisabled();
    await page.screenshot({path: `${output}/decision-empty-${width}.png`, animations:'disabled'});
    await language.click();
    await expect(language).toHaveAttribute('aria-current','page');
    expect.soft(await decision.boundingBox()).toEqual(before);
  }
});

test('单选决策按 Query、描述和候选项录入，展示所选文字并保留高级模式', async ({page}) => {
  await uiFixture(page);
  const id = '22222222-2222-4222-8222-222222222222';
  await page.route('**/api/deployments', route => route.fulfill({json:[{
    id,name:'JEV',providerId:'provider',credentialId:'credential',protocol:'jev',version:1,available:true,
    config:{name:'JEV',model:'jev-latest',providerId:'provider',credentialId:'credential',
      capabilities:{operations:['decision'],parameters:[],vision:false,cancel:false},parameters:{}},
  }]}));
  const requests: unknown[] = [];
  await page.route('**/api/decision/run', route => {
    const request = route.request().postDataJSON();
    requests.push(request);
    return route.fulfill({json:{
      deploymentId:id, model:'jev-latest', latencyMs:152, usage:{input_tokens:54,output_tokens:6},
      answers:{decision:{type:'choice',choice:'option_2',confidence:0.91,
        probabilities:{option_1:0.06,option_2:0.91,option_3:0.03}}},
      requestPayload:request,rawResponse:{},
    }});
  });
  await page.goto('/playground/decision');
  const button = (name:string) => page.getByRole('button',{name,exact:true});
  const input = (name:string) => page.getByRole('textbox',{name,exact:true});
  const run = button('运行决策');
  await expect(run).toBeDisabled();
  await button('模型').click();
  await page.getByRole('option',{name:/jev-latest/}).click();
  await expect(run).toBeEnabled();
  await expect(page.locator('.decision-choice textarea, .decision-choice input')
    .evaluateAll(elements => elements.map(el => el.getAttribute('aria-label')))).resolves
    .toEqual(['用户 Query','决策描述','候选项 1','候选项 2']);
  const query = '我上周买的耳机还没收到，能帮我查一下到哪了吗？';
  const prompt = '根据用户的主要诉求，选择最适合处理这条消息的客服。';
  await input('用户 Query').fill(query);
  await input('决策描述').fill(prompt);
  await input('候选项 1').fill('售前咨询');
  await input('候选项 2').fill('物流查询');
  await input('候选项 2').press('Enter');
  await expect(input('候选项 3')).toBeFocused();
  await run.click();
  await expect(page.getByRole('alert')).toContainText('请填写第 3 个候选项');
  await input('候选项 3').fill('物流查询');
  await run.click();
  await expect(page.getByRole('alert')).toContainText('候选项重复');
  expect(requests).toHaveLength(0);
  await button('删除候选项 3').click();
  await button('添加候选项').click();
  await input('候选项 3').fill('退换货服务');
  await button('高级模式').click();
  await expect(page.getByLabel('问题标识',{exact:true})).toHaveCount(3);
  await button('单选决策').click();
  await expect(input('用户 Query')).toHaveValue(query);
  await expect(input('候选项 3')).toHaveValue('退换货服务');
  for (const [width,height] of [[1920,1080],[1440,900],[390,844]]) {
    await page.setViewportSize({width,height});
    await expect(run).toBeInViewport({ratio:1});
    await expect.poll(() => page.locator('.decision-split, .decision-builder, .chat-topbar')
      .evaluateAll(elements => elements.every(el => el.scrollWidth <= el.clientWidth + 1))).toBe(true);
    await page.screenshot({path:`${output}/decision-${width}.png`, animations:'disabled'});
  }
  await run.click();
  const answer = page.locator('.decision-winner');
  await expect(answer).toHaveText('物流查询');
  await expect(answer).toBeInViewport();
  expect(requests).toEqual([{deploymentId:id,state:query,questions:{decision:{
    type:'choice',instructions:prompt,criteria:{option_1:'售前咨询',option_2:'物流查询',option_3:'退换货服务'},
  }}}]);
  await page.setViewportSize({width:1440,height:900});
  await page.screenshot({path:`${output}/decision-result.png`,animations:'disabled'});
  await input('候选项 2').fill('查物流');
  await expect(answer).toHaveCount(0);
});

test('双模型回复标题只用圆角边框显示模型名，长名称不会挤掉版本和调试', async ({page}) => {
  await uiFixture(page);
  const sessionId = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';
  const names = ['gpt-6.2-sol', 'deepseek-flash'];
  await page.route('**/api/deployments', route => route.fulfill({json:names.map((name, index) => ({
    id: index ? 'model-b' : modelId, name, providerId:'provider', credentialId:'credential',
    protocol:'openai', version:1, available:true,
    config:{name,model:name,providerId:'provider',credentialId:'credential',
      capabilities:{operations:['chat'],parameters:[],vision:false,cancel:true},parameters:{}},
  }))}));
  await page.route('**/api/asset-sessions', route => route.fulfill({json:{id:sessionId}}));
  await page.route('**/api/runs', route => {
    if (route.request().method() !== 'POST') return route.fallback();
    const input = route.request().postDataJSON();
    return route.fulfill({json:input.variants.map((variant:{side:string}, i:number) => ({
      id: 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeee' + i, side:variant.side, status:'succeeded',
      conversationId:sessionId, turnId:'turn', branchId:null,
      snapshot:{...input,...variant,model:names[i],deploymentVersion:1,
        capabilities:{operations:['chat'],parameters:[],vision:true,cancel:true}},
      attemptId:'attempt', text: i ? '请上传方案或粘贴正文，我会按目标、实现方式和风险梳理。' : '可以，把方案发来吧。我会先提炼核心目标和关键取舍。',
      result:null, error:null, usage:null, createdAt:'2026-11-07T00:00:00Z',
    }))});
  });
  await page.setViewportSize({width:1440,height:800});
  await page.goto('/playground/chat');
  await toolbar(page).getByRole('button',{name:'双模型'}).click();
  const input = page.getByTestId('chat-input');
  await input.fill('帮我总结这份技术方案的核心要点');
  await input.press('Enter');
  const heads = page.locator('.dual-conversation .answer-head');
  await expect(heads).toHaveCount(2);
  await expect(heads.locator('.side-tag')).toHaveCount(0);
  await expect(heads.locator('strong')).toHaveText(names);
  await expect(heads.locator('.hint')).toHaveText(['v1','v1']);
  for (const name of await heads.locator('strong').all()) {
    await expect(name).toHaveCSS('border-top-width','1px');
    await expect(name).toHaveCSS('border-radius','6px');
  }
  await page.screenshot({path: `${output}/dual-replies.png`,animations:'disabled'});
  await heads.locator('strong').first().evaluate(el => { el.textContent = 'long-model-'.repeat(18); });
  await page.setViewportSize({width:1120,height:740});
  await expect.poll(() => heads.first().evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
  await expect(heads.first().getByRole('button',{name:'查看 A 调试'})).toBeInViewport();
});

test('模型广场将模型选择与模式放在同一工具栏，单模型隐藏分支标记', async ({page}) => {
  await uiFixture(page);
  await page.goto('/playground/chat');
  const bar = toolbar(page);
  await expect(bar).toBeVisible();
  const picker = bar.getByRole('button', { name: '模型', exact: true });
  await expect(picker).toBeVisible();
  await expect(page.locator('.chat-empty-sub, .composer-inline-hint')).toHaveCount(0);
  await bar.getByRole('button',{name:'调试',exact:true}).click();
  const debug = page.getByRole('complementary',{name:'调试'});
  await debug.getByRole('tab',{name:'用量'}).click();
  await expect(debug.getByText('暂无用量数据')).toBeVisible();
  await expect(debug.locator('.kv')).toHaveCount(0);
  await debug.getByRole('tab',{name:'请求'}).click();
  await expect(debug.getByRole('button',{name:'复制脱敏请求'})).toHaveCount(0);
  await debug.getByRole('button',{name:'关闭调试'}).click();
  await expect(bar.locator('.side-tag')).toHaveCount(0);
  await picker.click();
  const search = page.getByRole('textbox', { name: '搜索模型', exact: true });
  await search.fill('第二');
  await page.getByRole('option', {name: /第二模型/}).click();
  await expect(picker).toContainText('第二模型');
  await picker.click();
  await expect(search).toHaveValue('');
  await page.keyboard.press('Escape');
  await bar.getByRole('button', {name:'双模型',exact:true}).click();
  await expect(bar.getByRole('button', {name:'模型 A',exact:true})).toContainText('第二模型');
  await expect(bar.getByRole('button', {name:'模型 B',exact:true})).toBeVisible();
  await bar.getByRole('button', {name:'单模型',exact:true}).click();
  for (const [width, height] of [[1920,1080], [1440,900], [390,844]]) {
    await page.setViewportSize({width,height});
    await expect.poll(() => bar.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
    await expect(picker).toBeInViewport();
    await expect(bar.getByRole('button', { name:'新对话' })).toBeInViewport();
    if (width > 1000) {
      const centers = await bar.locator('nav, .segment, .model-picker-trigger, .topbar-actions')
        .evaluateAll(elements => elements.map(el => {
          const box = el.getBoundingClientRect();
          return box.y + box.height / 2;
        }));
      expect(Math.max(...centers) - Math.min(...centers)).toBeLessThan(2);
    }
    await page.screenshot({path: `${output}/toolbar-${width}.png`, animations: 'disabled'});
  }
});

test('对话输入框按内容增高，长回复底部和消息操作始终能滚到输入框上方', async ({page}) => {
  await uiFixture(page);
  const sessionId = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';
  await page.route('**/api/asset-sessions', route => route.fulfill({json:{id:sessionId}}));
  await page.route('**/api/runs', route => {
    if (route.request().method() !== 'POST') return route.fallback();
    const input = route.request().postDataJSON();
    return route.fulfill({json:[{
      id: 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee', side: 'A', status:'succeeded',
      conversationId:sessionId, turnId:'turn', branchId:null,
      snapshot:{...input, model:'controlled-chat', deploymentVersion:1, deploymentId:modelId,
        capabilities:{operations:['chat'],parameters:[],vision:true,cancel:true},parameters:{}},
      attemptId:'attempt', text: Array.from({length: 40}, (_, i) => '第 ' + (i + 1) + ' 段回复').join('\n\n'),
      result:null, error:null, usage:null, createdAt:'2026-11-07T00:00:00Z',
    }]});
  });
  await page.goto('/playground/chat');
  const input = page.getByTestId('chat-input');
  await input.fill('你好');
  await input.press('Enter');
  const metrics = page.locator('.run-metrics').last();
  await expect(metrics).toBeVisible();
  await expect(page.locator('.answer-head .side-tag')).toHaveCount(0);
  await expect(page.locator('.answer-head strong')).toHaveText('controlled-chat');
  const box = page.locator('.floating-composer');
  await expect.poll(() => box.evaluate(el => el.clientHeight)).toBeLessThan(92);
  const lastMessageVisible = () => page.evaluate(() => {
    const message = document.querySelector('.run-metrics')!.getBoundingClientRect();
    const composer = document.querySelector('.floating-composer')!.getBoundingClientRect();
    const scroll = document.querySelector('.chat-stage .chat-scroll')!.getBoundingClientRect();
    return message.top >= scroll.top && message.bottom <= scroll.bottom + 1 && scroll.bottom <= composer.top;
  });
  await expect.poll(lastMessageVisible).toBe(true);
  await page.screenshot({path: `${output}/conversation.png`, animations:'disabled'});
  await input.fill('下一条消息\n'.repeat(15));
  await expect.poll(() => input.evaluate(el => el.clientHeight)).toBeGreaterThan(50);
  await expect.poll(() => input.evaluate(el => el.clientHeight)).toBeLessThanOrEqual(144);
  await expect.poll(lastMessageVisible).toBe(true);
  await input.fill('');
  await expect.poll(() => box.evaluate(el => el.clientHeight)).toBeLessThan(92);
  for (const [width, height] of [[1440, 720], [390, 844]]) {
    await page.setViewportSize({width, height});
    await expect.poll(lastMessageVisible).toBe(true);
    await page.screenshot({path: `${output}/conversation-${width}.png`, animations: 'disabled'});
  }
  const history = page.getByTestId('chat-scroll');
  await history.evaluate(el => { el.scrollTop = 0; });
  await expect(metrics).not.toBeInViewport();
  await input.fill('正在阅读上文\n'.repeat(6));
  await expect.poll(() => history.evaluate(el => el.scrollTop)).toBe(0);
});

test('单模型和双模型下切换实验类型不重复渲染模型选择器', async ({page}) => {
  await uiFixture(page);
  await page.goto('/playground/chat');
  const types = page.getByRole('navigation', {name:'模型实验类型'});
  await toolbar(page).getByRole('button', {name:'双模型',exact:true}).click();
  for (const width of [1440, 1120, 820, 390]) {
    await page.setViewportSize({width,height:844});
    await expect.poll(() => toolbar(page).evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
    await expect(toolbar(page).getByRole('button',{name:'模型 B',exact:true})).toBeInViewport();
  }
  await page.setViewportSize({width:1440,height:900});
  for (const label of ['视觉','图像','音频','视频','决策 JEV','语言']) {
    await types.getByRole('button',{name:label,exact:true}).click();
    await expect(types.getByRole('button',{name:label,exact:true})).toHaveAttribute('aria-current','page');
    await expect(page.locator('.chat-topbar')).toHaveCount(1);
    await expect(page.locator('.chat-empty-sub, .media-empty p')).toHaveCount(0);
    if (['图像','音频','视频'].includes(label)) {
      await expect(page.locator('.media-empty')).toHaveCount(1);
      await page.screenshot({path:`${output}/media-${label}.png`,animations:'disabled'});
    }
    const controls = page.locator('.chat-topbar .playground-pickers');
    await expect(controls).toHaveCount(['语言','视觉','决策 JEV'].includes(label) ? 1 : 0);
  }
});
