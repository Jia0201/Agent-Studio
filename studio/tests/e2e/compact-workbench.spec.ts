import { randomUUID } from 'node:crypto';
import type { Page } from '@playwright/test';
import { test, expect } from './fixtures';
import type { RunView, Submit } from '../../packages/contracts/index';
import type { Deployment } from '../../apps/web/src/api';

test('公共厂商卡片与连接预览不触发保存或厂商请求',async({page},info)=>{
  await page.goto('/#models');
  const tabs=page.locator('.configuration-layout .tabs button');await expect(tabs).toHaveCount(3);expect(await tabs.allTextContents()).toEqual(['厂商','模型配置','凭据']);
  await expect(page.getByText(/已配置 \d+ 个厂商/)).toBeVisible();
  await page.getByRole('button',{name:'公共模型厂商'}).first().click();
  const publicDialog=page.getByRole('dialog',{name:'公共模型厂商'}),cards=publicDialog.locator('.provider-card');await expect(cards).toHaveCount(10);
  await expect(cards.first()).toContainText('Qwen · 百炼');
  await cards.filter({hasText:'Qwen · 百炼'}).getByRole('button',{name:'配置',exact:true}).click();
  const dialog=page.getByRole('dialog',{name:'配置 Qwen · 百炼'});await expect(dialog.getByRole('heading',{name:'配置 Qwen · 百炼'})).toBeVisible();await expect(dialog.getByLabel('服务地域 / 连接方案')).toContainText('中国内地公共地址');await expect(dialog.getByLabel('百炼业务空间 ID')).toHaveCount(0);
  await dialog.getByLabel(/API Key/).fill('test-only-preview-key');await dialog.getByRole('button',{name:'预览推荐模型'}).click();await expect(dialog.getByText(/将加载 \d+ 个推荐模型/)).toBeVisible();await expect(dialog.getByText('状态为“未验证”，可用于首次正常调用')).toBeVisible();
  await page.screenshot({path:info.outputPath('公共厂商配置预览.png'),fullPage:true});await dialog.getByRole('button',{name:'取消'}).click();
});

test('新增自定义厂商时原子保存首个凭据并可立即用于模型配置',async({page})=>{
  const name=`自定义厂商 ${randomUUID().slice(0,8)}`,alias=`首个凭据 ${randomUUID().slice(0,8)}`;await page.goto('/#models');await page.locator('.chat-topbar:visible').getByRole('button',{name:'添加自定义厂商',exact:true}).click();const editor=page.locator('.configuration-editor');
  await editor.getByLabel('名称',{exact:true}).fill(name);await editor.getByLabel('协议类型').click();await page.getByRole('option',{name:'本地 Mock（协议与异常测试）',exact:true}).click();await editor.getByLabel('凭据别名').fill(alias);await editor.getByLabel('API Key',{exact:true}).fill('browser-custom-provider-secret');
  const created=page.waitForResponse(response=>response.url().endsWith('/api/provider-connections/custom')&&response.request().method()==='POST');await editor.getByRole('button',{name:'保存配置',exact:true}).click();expect((await created).status()).toBe(200);await expect(page.getByText(name,{exact:true})).toBeVisible();
  await page.locator('.configuration-tabs').getByRole('button',{name:'模型配置',exact:true}).click();await page.locator('.chat-topbar:visible').getByRole('button',{name:'新增模型配置',exact:true}).click();const modelEditor=page.locator('.configuration-editor');await modelEditor.getByLabel('厂商',{exact:true}).click();await page.getByRole('option',{name,exact:true}).click();await expect(modelEditor.getByLabel('使用凭据')).toContainText(alias);
});

test('参数面板按后端定义展示温度、Top-p、Top-k并保留合法零值',async({page})=>{
  const response=await page.request.get('/api/deployments'),deployments=await response.json() as Deployment[],source=deployments.find(item=>item.config.capabilities.operations.includes('chat'))!,name=`参数定义 ${randomUUID().slice(0,8)}`;
  const created=await page.request.post('/api/deployments',{headers:{origin:new URL(response.url()).origin,'x-studio-request':'1'},data:{...source.config,name,capabilities:{...source.config.capabilities,parameters:[...new Set([...source.config.capabilities.parameters,'top_k'])]}}});expect(created.status()).toBe(200);
  await page.goto('/#chat');await page.getByRole('button',{name:'模型 A'}).click();await page.getByLabel('搜索模型 A').fill(name);await page.getByRole('option',{name:new RegExp(name)}).click();await page.getByRole('button',{name:'调试',exact:true}).click();await page.getByRole('tab',{name:'参数',exact:true}).click();
  await expect(page.getByText('温度',{exact:true})).toBeVisible();await expect(page.getByText('Temperature',{exact:true})).toHaveCount(0);
  await page.getByRole('button',{name:'温度来源'}).click();await page.getByRole('option',{name:'自定义',exact:true}).click();
  const temperature=page.getByLabel('温度数值');await temperature.fill('0');await expect(temperature).toHaveValue('0');
  await page.getByText('高级参数',{exact:true}).click();await expect(page.getByText('Top-k',{exact:true})).toBeVisible();
  await page.getByRole('button',{name:'Top-k来源'}).click();await page.getByRole('option',{name:'厂商默认',exact:true}).click();
  await expect(page.getByRole('button',{name:'保存为我的默认参数'})).toBeVisible();
});

test('B 参数从编辑器进入提交载荷、运行快照和实际请求',async({page})=>{
  await page.goto('/#chat');await page.getByRole('button',{name:'新对话',exact:true}).click();await page.getByRole('button',{name:'双模型',exact:true}).click();await page.getByRole('button',{name:'调试',exact:true}).click();
  const panel=page.getByRole('complementary',{name:'调试',exact:true});await panel.getByRole('button',{name:'B · 模型',exact:true}).click();await panel.getByRole('tab',{name:'参数',exact:true}).click();
  await panel.getByRole('button',{name:'系统提示词来源'}).click();await page.getByRole('option',{name:'自定义',exact:true}).click();
  const systemPrompt='无论用户输入什么，都只回复：参数测试-B-927';await panel.getByLabel('系统提示词',{exact:true}).fill(systemPrompt);
  await panel.getByRole('button',{name:'温度来源'}).click();await page.getByRole('option',{name:'自定义',exact:true}).click();await panel.getByLabel('温度数值').fill('0');
  await page.getByTestId('chat-input').fill('任意一句话');const submitted=page.waitForResponse(response=>response.url().endsWith('/api/runs')&&response.request().method()==='POST');await page.getByRole('button',{name:'发送',exact:true}).click();const response=await submitted;
  const payload=response.request().postDataJSON() as Submit,bVariant=payload.variants.find(variant=>variant.side==='B')!;expect(bVariant.parameters).toMatchObject({system:systemPrompt,temperature:0});expect(payload.variants.find(variant=>variant.side==='A')?.parameters.system).not.toBe(systemPrompt);
  const created=await response.json() as RunView[],bRun=created.find(run=>run.side==='B')!;let stored:RunView|undefined;
  await expect.poll(async()=>{stored=await(await page.request.get(`/api/runs/${bRun.id}`)).json() as RunView;return stored.status;},{timeout:45000}).toBe('succeeded');
  expect(stored!.snapshot.parameters).toMatchObject({system:systemPrompt,temperature:0});const request=stored!.attempts!.at(-1)!.request as {body:{temperature:number;messages:Array<{role:string;content:string}>}};
  expect(request.body.temperature).toBe(0);expect(request.body.messages.filter(message=>message.role==='system')).toEqual([{role:'system',content:systemPrompt}]);
  await panel.getByRole('tab',{name:'请求',exact:true}).click();await expect(panel).toContainText(systemPrompt);await expect(panel.getByRole('button',{name:'历史运行'})).toContainText('mock-chat');
});

test('从语言模型切换到媒体工作区不会提交遗留的系统提示词',async({page})=>{
  await page.goto('/#chat');await page.getByRole('button',{name:'调试',exact:true}).click();const panel=page.getByRole('complementary',{name:'调试',exact:true});await panel.getByRole('tab',{name:'参数',exact:true}).click();
  await panel.getByRole('button',{name:'系统提示词来源'}).click();await page.getByRole('option',{name:'自定义',exact:true}).click();await panel.getByLabel('系统提示词',{exact:true}).fill('仅属于语言模型的系统提示词');
  await page.getByRole('button',{name:'模型实验',exact:true}).click();await page.getByRole('link',{name:'图像编辑',exact:true}).click();await page.getByTestId('chat-input').fill('生成一张回归测试图');const submitted=page.waitForResponse(response=>response.url().endsWith('/api/runs')&&response.request().method()==='POST');await page.getByRole('button',{name:'运行',exact:true}).click();const response=await submitted,payload=response.request().postDataJSON() as Submit;
  expect(payload.operation).toBe('image');expect(payload.variants[0].parameters.system).toBeUndefined();expect(payload.variants[0].parameterSettings?.system).toBeUndefined();
});

test('提示词、模型配置、历史与统计的内容工具栏在桌面端保持同一行',async({page},info)=>{
  await page.setViewportSize({width:1440,height:900});
  for(const [route,selector] of [['prompts','.prompt-list-content .content-filterbar'],['models','.configuration-content-toolbar'],['history','.records-page .content-filterbar'],['usage','.records-page .content-filterbar']] as const){
    await page.goto(`/#${route}`);const toolbar=page.locator(selector);await expect(toolbar).toBeVisible();const geometry=await toolbar.evaluate(element=>{const children=[...element.children].filter(child=>getComputedStyle(child).display!=='none').map(child=>child.getBoundingClientRect()).filter(rect=>rect.height>0);return {centers:children.map(rect=>Math.round(rect.top+rect.height/2)),scrollWidth:element.scrollWidth,clientWidth:element.clientWidth};});expect(Math.max(...geometry.centers)-Math.min(...geometry.centers),`${route} 控件应在同一横行垂直居中`).toBeLessThanOrEqual(1);expect(geometry.scrollWidth).toBeLessThanOrEqual(geometry.clientWidth+1);await page.screenshot({path:info.outputPath(`${route}-内容工具栏.png`),fullPage:true});
  }
});

// 仅渲染验收使用显式浏览器 Mock，已有业务 E2E 继续走真实 API、Worker 和存储。
async function mockAnswers(page: Page, texts: string[]) {
  const deployments = await (await page.request.get('/api/deployments')).json() as Deployment[];
  await page.route('**/api/asset-sessions', route => route.fulfill({ json: { id: randomUUID() } }));
  await page.route('**/api/runs', async route => {
    if (route.request().method() !== 'POST') return route.continue();
    const body = route.request().postDataJSON() as Submit;
    const turnId = randomUUID(), conversationId = body.conversationId ?? randomUUID();
    const runs: RunView[] = body.variants.map((variant, index) => {
      const deployment = deployments.find(item => item.id === variant.deploymentId)!;
      return {
        id: randomUUID(), side: variant.side, status: 'succeeded', conversationId, turnId,
        branchId: randomUUID(), attemptId: randomUUID(), text: texts[index] ?? texts[0],
        result: null, error: null, usage: null, createdAt: new Date().toISOString(),
        snapshot: { ...deployment.config, operation: body.operation, deploymentId: deployment.id,
          deploymentVersion: deployment.version, protocol: 'mock', baseUrl: 'http://127.0.0.1:4319/v1',
          input: body.input, attachments: [], messages: [], parameters: variant.parameters },
      };
    });
    await route.fulfill({ json: runs });
  });
}

test('统一输入框：居中、自适应高度、中文输入法、文本操作及隐藏向量和页面工具栏', async ({ page }, info) => {
  const browserErrors:string[]=[];page.on('pageerror',error=>browserErrors.push(error.message));
  await page.goto('/#chat');
  const input = page.getByTestId('chat-input');
  await input.fill('单行文字');
  const geometry = await input.evaluate(el => {
    const rect = el.getBoundingClientRect(), frame = el.closest('.floating-composer')!.getBoundingClientRect();
    const style = getComputedStyle(el);
    return { delta: Math.abs(rect.y + rect.height / 2 - frame.y - frame.height / 2), height: rect.height, lineHeight: style.lineHeight, top: style.paddingTop, bottom: style.paddingBottom };
  });
  await info.attach('输入框尺寸', { body: JSON.stringify(geometry, null, 2), contentType: 'application/json' });
  expect(geometry.delta).toBeLessThanOrEqual(1);
  expect(geometry.height).toBe(24); expect(geometry.lineHeight).toBe('24px'); expect(geometry.top).toBe(geometry.bottom);
  await input.fill('第一行\n第二行\n第三行');
  expect((await input.boundingBox())!.height).toBeGreaterThanOrEqual(72);
  await input.fill(Array(20).fill('自动增高测试').join('\n'));
  expect((await input.boundingBox())!.height).toBe(144);
  expect(await input.evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true);
  await input.fill('中文输入法'); await input.dispatchEvent('compositionstart');
  await input.dispatchEvent('keydown', { key: 'Enter', code: 'Enter', isComposing: true }); await expect(page.locator('.answer')).toHaveCount(0); await expect(input).toHaveValue('中文输入法');
  await input.dispatchEvent('compositionend'); await input.fill(''); expect((await input.boundingBox())!.height).toBe(24);
  for (const [route, name] of [['text', '文本视觉']] as const) {
    await page.goto(`/#${route}`); await expect(page.locator('.floating-composer-wrap')).toBeVisible();
    await expect(page.locator('.workbench-host h1')).toHaveCount(0);
    await page.getByTestId('chat-input').fill(`${name}输入`);
    await page.screenshot({ path: info.outputPath(`${name}.png`), fullPage: true });
  }
  await page.goto('/#vector');
  await expect(page.getByTestId('chat-topbar')).toBeVisible();
  await expect(page.getByRole('link',{name:'向量',exact:true})).toHaveCount(0);
  await expect(page.getByRole('button',{name:'Rerank',exact:true})).toHaveCount(0);
  for (const route of ['image', 'audio', 'video']) {
    await page.goto(`/#${route}`); await expect(page.locator('.media-controls')).toBeVisible();
    await expect(page.locator('.floating-composer-wrap')).toHaveCount(0);
    await expect(page.locator('.workbench-host h1')).toHaveCount(0);
  }
  for (const route of ['models', 'history', 'usage', 'agent']) {
    await page.goto(`/#${route}`);
    // Agent 草稿工作区保留挂载；只检查当前页面。R2 使用紧凑应用头部，不再是旧预览占位页。
    if (route === 'agent') {
      await expect(page.locator('.as-header:visible')).toHaveCount(1);
      await expect(page.locator('.as-header:visible h1')).toHaveCSS('font-size', '18px');
      await expect(page.locator('.as-workspace h1:visible')).toHaveCount(0);
    } else {
      await expect(page.locator('.page-viewport h1:visible')).toHaveCount(0);
      await expect(page.locator('.chat-topbar:visible')).toBeVisible();
    }
    if (route === 'models') {
      await expect(page.locator('.chat-topbar:visible').getByText('模型配置', { exact: true })).toBeVisible();
      await page.locator('.configuration-layout .tabs').getByRole('button', { name: '模型配置', exact: true }).click();
      await expect(page.locator('.chat-topbar:visible').getByRole('button', { name: '新增模型配置', exact: true })).toBeVisible();
      await page.screenshot({ path: info.outputPath('模型配置.png'), fullPage: true });
    }
  }
  expect(browserErrors).toEqual([]);
});

test('短回复没有假滚动，正文与操作栏紧邻，四种视口可操作', async ({ page }, info) => {
  await mockAnswers(page, ['简短回复。']);
  for (const width of [1440, 1280, 840, 390]) {
    await page.setViewportSize({ width, height: 900 }); await page.goto('/#chat');
    await page.getByRole('button', { name: '新对话', exact: true }).click();
    if (await page.getByRole('button', { name: '调试', exact: true }).getAttribute('aria-expanded') === 'true') await page.getByRole('button', { name: '关闭调试', exact: true }).click();
    if (width <= 840 && await page.getByRole('button', { name: '关闭侧边栏', exact: true }).isVisible()) await page.getByRole('button', { name: '关闭侧边栏', exact: true }).click();
    await page.getByTestId('chat-input').fill('简短问题'); await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect(page.locator('.markdown-message')).toContainText('简短回复。');
    const dimensions = await page.getByTestId('chat-scroll').evaluate(el => ({ scrollHeight: el.scrollHeight, clientHeight: el.clientHeight, scrollTop: el.scrollTop }));
    await info.attach(`短回复尺寸-${width}`, { body: JSON.stringify(dimensions, null, 2), contentType: 'application/json' });
    expect(dimensions.scrollHeight).toBeLessThanOrEqual(dimensions.clientHeight + 1); expect(dimensions.scrollTop).toBe(0);
    const body = (await page.locator('.answer-body').boundingBox())!, actions = (await page.locator('.answer-actions').boundingBox())!;
    expect(actions.y - body.y - body.height).toBeGreaterThanOrEqual(15); expect(actions.y - body.y - body.height).toBeLessThanOrEqual(17);
    const composer = (await page.locator('.floating-composer').boundingBox())!;
    expect(actions.y + actions.height).toBeLessThan(composer.y);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width + 1);
    await page.screenshot({ path: info.outputPath(`首页-${width}.png`), fullPage: true });
    await page.getByRole('button', { name: '调试', exact: true }).click();
    await expect(page.getByTestId('chat-input')).toBeVisible();
    const help = page.getByRole('button', { name: '参数说明', exact: true });
    await help.hover(); await expect(page.getByRole('tooltip')).toContainText('参数修改仅影响下一次运行');
    await page.keyboard.press('Escape'); await expect(page.getByRole('tooltip')).toHaveCount(0);
    await page.getByRole('tab', { name: '参数', exact: true }).focus(); await help.focus();
    await expect(page.getByRole('tooltip')).toContainText('不会改写'); await page.keyboard.press('Escape');
    await page.getByRole('tab', { name: '参数', exact: true }).focus();
    await help.dispatchEvent('pointerdown', { pointerType: 'touch' }); await help.focus(); await help.dispatchEvent('click');
    await expect(page.getByRole('tooltip')).toContainText('不会改写'); await page.keyboard.press('Escape');
    await expect(page.locator('.debug-note')).toHaveCount(0);
    await page.getByTestId('chat-input').fill('调试中仍可发送'); await expect(page.getByRole('button', { name: '发送', exact: true })).toBeEnabled();
  }
});

test('Markdown 格式和安全边界，长短双列及调试布局', async ({ page }, info) => {
  const markdown = '# 一级\n\n## 二级\n\n### 三级\n\n#### 四级\n\n##### 五级\n\n###### 六级\n\n**粗体** *斜体* ~~删除~~\n\n- 无序项\n\n1. 有序项\n\n> 引用\n\n`行内代码`\n\n---\n\n| 列一 | 列二 | 列三 | 列四 | 列五 | 列六 |\n| --- | --- | --- | --- | --- | --- |\n| 内容 | 内容 | 内容 | 内容 | 内容 | 内容 |\n\n```js\n' + 'const value = "很长的代码";'.repeat(40) + '\n```\n\n[安全](https://example.org) [危险](javascript:alert(1)) [数据](data:text/html,test)\n\n![远程图](https://invalid.example/pixel.png)\n\n<script>alert(1)</script>\n\n<iframe src="https://invalid.example"></iframe>\n\n<img src=x onerror=alert(1)>\n\n<style>body{display:none}</style>\n\n<object data="https://invalid.example"></object>\n\n第一行\n第二行';
  let dialogs = 0, remoteRequests = 0;
  page.on('dialog', dialog => { dialogs++; void dialog.dismiss(); });
  page.on('request', request => { if (request.url().includes('invalid.example')) remoteRequests++; });
  await mockAnswers(page, [markdown, '短列回答。']); await page.goto('/#chat');
  await page.getByRole('button', { name: '双模型', exact: true }).click();
  await page.getByTestId('chat-input').fill('**用户纯文本**'); await page.getByRole('button', { name: '发送', exact: true }).click();
  const message = page.locator('.markdown-message').first();
  await expect(message).toHaveCSS('white-space', 'normal');
  for (const selector of ['h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'strong', 'em', 'del', 'ul', 'ol', 'blockquote', 'pre', 'table', 'hr']) await expect(message.locator(selector).first()).toBeVisible();
  await expect(message.locator('br')).toHaveCount(1);
  expect(await message.locator('p').last().evaluate(el => { const first=document.createRange(),last=document.createRange();const offset=el.lastChild!.textContent!.indexOf('第二');first.setStart(el.firstChild!,0);first.setEnd(el.firstChild!,1);last.setStart(el.lastChild!,offset);last.setEnd(el.lastChild!,offset+1);return last.getBoundingClientRect().y-first.getBoundingClientRect().y; })).toBeGreaterThanOrEqual(24);
  await expect(page.locator('.user-message strong')).toHaveCount(0); await expect(page.locator('.user-message')).toHaveText(['**用户纯文本**','**用户纯文本**']);
  await expect(message.locator('script,iframe,img,style,object,[onerror]')).toHaveCount(0);
  await expect(message.locator('a[href^="javascript:"],a[href^="data:"]')).toHaveCount(0);
  await expect(message.getByRole('link', { name: '安全', exact: true })).toHaveAttribute('rel', 'noopener noreferrer');
  expect(remoteRequests).toBe(0); expect(dialogs).toBe(0);
  const short = page.locator('.answer[data-side="B"]');
  expect((await short.boundingBox())!.height).toBeLessThan(180);
  const shortBody = (await short.locator('.answer-body').boundingBox())!, shortActions = (await short.locator('.answer-actions').boundingBox())!;
  expect(shortActions.y - shortBody.y - shortBody.height).toBeLessThanOrEqual(17);
  expect(await page.getByTestId('branch-scroll-A').evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true);
  expect(await page.getByTestId('branch-scroll-B').evaluate(el => el.scrollHeight <= el.clientHeight+1)).toBe(true);
  for (const width of [1440, 1280, 840, 390]) {
    await page.setViewportSize({ width, height: 900 });
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width + 1);
    expect(await message.locator('pre').evaluate(el => el.scrollWidth > el.clientWidth)).toBe(true);
    expect(await message.locator('.markdown-table').evaluate(el => el.scrollWidth > el.clientWidth)).toBe(true);
    expect(await page.locator('.answer').evaluateAll(nodes => nodes.every(node => node.scrollHeight <= node.clientHeight + 1))).toBe(true);
  }
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.getByTestId('branch-scroll-A').evaluate(el => { el.scrollTop = 0; });
  await page.getByRole('button', { name: '调试', exact: true }).click();
  await expect.poll(async () => Math.round((await page.locator('#debug-panel').boundingBox())!.width)).toBe(334);
  await expect(page.locator('.debug-inner')).toHaveCSS('transform', 'matrix(1, 0, 0, 1, 0, 0)');
  await expect(message.locator('h1')).toBeVisible(); await expect(page.getByTestId('chat-input')).toBeVisible();
  await page.screenshot({ path: info.outputPath('调试与Markdown.png'), fullPage: true });
  await page.getByTestId('branch-scroll-A').evaluate(el => { el.scrollTop = el.scrollHeight; });
  const scroll = (await page.getByTestId('branch-scroll-A').boundingBox())!, composer = (await page.locator('.floating-composer').boundingBox())!;
  expect(scroll.y + scroll.height).toBeLessThanOrEqual(composer.y);
  await page.emulateMedia({ reducedMotion: 'reduce' }); await page.getByRole('button', { name: '关闭调试', exact: true }).click();
  await page.getByRole('button', { name: '模型 A', exact: true }).click(); await expect(page.getByRole('listbox')).toBeVisible(); await page.keyboard.press('Escape');
});

test('流式输出在用户上翻后保留滚动和文本选择', async ({ page }) => {
  await page.goto('/#chat');
  await page.getByTestId('chat-input').fill('[scenario:slow] ' + '这是一段用于验证长回答持续输出与阅读位置的内容。'.repeat(55));
  await page.getByRole('button', { name: '发送', exact: true }).click();
  const scroll = page.getByTestId('chat-scroll'), message = page.locator('.markdown-message');
  await expect(message).toBeVisible(); await expect.poll(() => scroll.evaluate(el => el.scrollHeight - el.clientHeight)).toBeGreaterThan(300);
  await scroll.evaluate(el => { el.scrollTop = 100; el.dispatchEvent(new Event('scroll')); });
  const length = (await message.textContent())!.length;
  await message.locator('p').first().evaluate(el => { const range = document.createRange(); range.setStart(el.firstChild!, 0); range.setEnd(el.firstChild!, 5); const selection = window.getSelection()!; selection.removeAllRanges(); selection.addRange(range); });
  const selection = await page.evaluate(() => window.getSelection()!.toString());
  await expect.poll(async () => (await message.textContent())!.length).toBeGreaterThan(length + 30);
  expect(await scroll.evaluate(el => el.scrollTop)).toBe(100); expect(await page.evaluate(() => window.getSelection()!.toString())).toBe(selection);
  await page.getByRole('button', { name: '停止 A', exact: true }).click();
  await expect(page.locator('.answer')).toHaveAttribute('data-status', 'cancelled', { timeout: 30000 });
});
