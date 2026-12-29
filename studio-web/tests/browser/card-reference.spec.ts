import { test, expect } from '@playwright/test';
import { uiFixture, modelId, sessionId, appId } from './ui-fixtures';
import {
  A2UI_V1_BASIC_CATALOG_ID, DEFAULT_A2UI_WORKSPACE_SETTINGS as settings, parseA2uiMessages,
  type A2uiCardGuide, type A2uiGenerateCardRequest,
} from '../../../studio-contracts/typescript/a2ui.ts';

// Controlled model replies exercise the actual renderer, upload, refinement and draft UI.
function proposal(revised: boolean) {
  const styles = {
    root: { padding: 0, radius: 24, shadow: 'soft' },
    body: { gap: 0 },
    header: { background: '#112F36', gradientTo: revised ? '#147961' : '#246576', padding: 26, gap: 14, color: '#ffffff' },
    brand: { fontSize: 15, fontWeight: 600, color: '#ffffff' },
    level: { background: '#FBE4B4', color: '#483E2D', fontWeight: 700, fontSize: 12, radius: 10, padding: 6 },
    balance: { fontSize: revised ? 44 : 36, fontWeight: 700, color: '#FFFFFF' },
    info: { fontSize: 13, color: '#C3E7DE' },
    benefits: { padding: 22, gap: 18, background: '#FFFFFF' },
    coupons: { fontSize: 22, fontWeight: 700, color: '#162F39' },
    more: { fontSize: 22, fontWeight: 700, color: '#162F39' },
    redeem: { background: '#116554', color: '#FFFFFF', padding: 12, radius: 12 },
  };
  const text = (id: string, value: string | Record<string, string>, variant = 'body') =>
    ({id, component: 'Text', text: value, variant});
  const components = [
    {id: 'root', component: 'Card', child: 'body'},
    {id: 'body', component: 'Column', children: ['header', 'benefits']},
    {id: 'header', component: 'Column', children: ['top', 'balance', 'info']},
    {id: 'top', component: 'Row', justify: 'spaceBetween', children: ['brand', 'level']},
    text('brand', '青屿咖啡   /   ISLE COFFEE'), text('level', '金卡会员'),
    text('balance', {'@path': '/points'}), text('info', '可用积分   ·   本月已累积 320 分'),
    {id: 'benefits', component: 'Column', children: ['details', 'redeem']},
    {id: 'details', component: 'Row', children: ['left', 'right']},
    {id: 'left', component: 'Column', weight: 50, children: ['couponTitle', 'coupons']},
    {id: 'right', component: 'Column', weight: 50, children: ['progressTitle', 'more']},
    text('couponTitle', '可用优惠券', 'caption'), text('coupons', '3 张'),
    text('progressTitle', '距下次升级还差', 'caption'), text('more', '1,360 分'),
    {id: 'redeem', component: 'Button', child: 'redeemText', variant: 'primary',
      action: { event: {name: 'redeem', userMessage: '查看可兑换的权益', context: {}} }},
    text('redeemText', '查看可兑换的权益'),
  ];
  const surfaceId = 'member';
  return [
    {createSurface: {surfaceId, catalogId: A2UI_V1_BASIC_CATALOG_ID,
      metadata: {extensions: {studioCard: {visual: 'plain', styles}}}}},
    {updateComponents: {surfaceId, components}},
    {updateDataModel: {surfaceId, path: '/', value: {points: '8,640'}}},
  ].map(value => JSON.stringify({version: '1.0', ...value})).join('\n');
}

test('卡片编辑器的服务与附件错误不挤动工具栏、输入区或预览', async ({page}, testInfo) => {
  test.setTimeout(90_000);
  await uiFixture(page);
  await page.route('**/api/studio/resource-entry', route => route.fulfill({json: {
    actor: {userId: 'user', workspaceId: 'workspace', workspaceName: '页面验收空间',
      tenantId: 'tenant', role: 'admin', environment: 'test', mockEnabled: false},
    skills: {items: []}, mcp: {items: []},
  }}));
  await page.route('**/api/model-default', route => route.fulfill({json: {
    deploymentId: modelId, models: [{id: modelId, name: '视觉模型（测试）', model: ''}],
  }}));
  await page.route('**/api/studio/a2ui/settings', route => route.fulfill({json: {settings, revision: 1}}));
  await page.route('**/api/studio/a2ui/cards/generate', route =>
    route.fulfill({status: 502, json: {code: 'BUILDER_SANDBOX_EXECUTION_FAILED'}}));
  await page.goto('/cards/edit?mode=ai');
  const generate = page.getByRole('button', {name: '发送消息'});
  const prompt = page.getByRole('textbox', {name: '卡片需求'});
  const close = page.getByRole('button', {name: '关闭提示'});
  const alert = page.locator('.cd-feedback').getByRole('alert');
  await prompt.fill('帮我制作运动消耗周报');
  await expect(generate).toBeEnabled({timeout: 35000});
  await page.evaluate(() => document.fonts.ready);
  const positions = () => page.locator('.cd-toolbar, .cd-workspace, .cd-preview, .cd-prompt, .cd-generate')
    .evaluateAll(nodes => nodes.map(node => node.getBoundingClientRect().toJSON()));
  for (const width of [1920, 613, 390]) {
    await page.setViewportSize({width, height: width === 1920 ? 1080 : 816});
    await generate.scrollIntoViewIfNeeded();
    const before = await positions();
    await generate.click();
    await expect(alert).toContainText('服务暂时不可用');
    expect(await positions()).toEqual(before);
    await expect(close).toBeInViewport();
    if (width < 700) {
      const message = await alert.boundingBox();
      const input = await prompt.boundingBox();
      expect(message!.y + message!.height).toBeLessThan(input!.y);
    }
    await page.screenshot({path: testInfo.outputPath('error-' + width + '.png')});
    await close.click();
    await expect(alert).toHaveCount(0);
    await expect(prompt).toHaveValue('帮我制作运动消耗周报');
    expect(await positions()).toEqual(before);
    await page.getByLabel('UI 参考图', {exact: true}).setInputFiles({
      name: 'invalid.txt', mimeType: 'text/plain', buffer: Buffer.from('not an image'),
    });
    await expect(alert).toContainText('PNG');
    expect(await positions()).toEqual(before);
    await close.click();
  }
});

test('参考图设计、继续调整、点选改样式、保存后重开', async ({page}, testInfo) => {
  test.setTimeout(180_000);
  await uiFixture(page);
  await page.setViewportSize({width: 1440, height: 900});
  let saved: A2uiCardGuide | undefined;
  let uploads = 0, analyses = 0, published = false;
  const requests: A2uiGenerateCardRequest[] = [];
  const brief = '深绿色渐变，上方为浅色徽章与大号积分，白色底栏。';
  const record = () => ({id: appId, revision: published ? 2 : 1, canEdit: true,
    status: published ? 'published' : 'draft', document: saved, updatedAt: '2026-12-26T05:00:00Z'});
  await page.route('**/api/**', route => {
    const req = route.request(), url = new URL(req.url());
    const reply = (json: unknown) => route.fulfill({json});
    switch (url.pathname) {
      case '/api/studio/resource-entry':
        return reply({actor: {userId: 'user', workspaceId: 'workspace', workspaceName: '页面验收空间',
          tenantId: 'tenant', role: 'admin', environment: 'test', mockEnabled: false}, skills: {items: []}, mcp: {items: []}});
      case '/api/model-default': return reply({deploymentId: modelId, models: [{id: modelId, name: '视觉模型（测试）', model: ''}]});
      case '/api/asset-sessions': return reply({id: sessionId});
      case '/api/artifacts':
        uploads++;
        expect(req.headers()['content-type']).toContain('multipart/form-data');
        return reply({id: 'image', status: 'ready', sessionId, versionId: 'v', revision: 1, sha256: 'a'.repeat(64), mime: 'image/png'});
      case '/api/asset-library/analyses':
        analyses++;
        expect(req.postDataJSON()).toMatchObject({mode: 'vision', deploymentId: modelId, pin: {id: 'image', sessionId}});
        return reply({requestId: req.postDataJSON().requestId, mode: 'vision', vision: {status: 'succeeded', text: brief}});
      case '/api/studio/a2ui/settings': return reply({settings, revision: 1});
      case '/api/studio/a2ui/cards/generate':
        requests.push(req.postDataJSON());
        return reply({a2uiJsonl: proposal(requests.length > 1), allowedComponents: settings.allowedComponents});
      case '/api/studio/a2ui/cards':
        if (req.method() === 'POST') { saved = req.postDataJSON(); return reply(record()); }
        return reply({items: saved ? [record()] : [], total: saved ? 1 : 0,
          page: Number(url.searchParams.get('page')), pageSize: Number(url.searchParams.get('pageSize'))});
      case '/api/studio/a2ui/cards/' + appId: return reply(record());
      case '/api/studio/a2ui/cards/' + appId + '/publish':
        expect(req.headers()['if-match']).toBe('1');
        published = true;
        return reply(record());
      default: return route.fallback();
    }
  });
  await page.goto('/cards/edit?mode=ai');
  const button = (name: string) => page.getByRole('button', {name, exact: true});
  await expect(page.getByLabel('选择生成模型')).toBeEnabled({timeout: 35000});
  const templateImage = async (name: string) => {
    await button('选择模板').click();
    await page.getByLabel('搜索模板').fill(name);
    await button('查看 ' + name).click();
    const image = await page.locator('.card-template-stage > div').screenshot({animations:'disabled'});
    await button('关闭模板').click();
    return image;
  };
  const sample = await templateImage('会员权益');
  const layout = await templateImage('活动入场券');
  const checkPanes = async () => {
    const panels = await page.locator('.cd-workspace > *').evaluateAll(elements => elements.map(el => ({
      name: el.getAttribute('aria-label'), x: el.getBoundingClientRect().left, width: el.clientWidth, height: el.clientHeight,
    })));
    expect(panels.map(p => p.name)).toEqual(['卡片设计助手', '实时预览', '卡片自定义配置']);
    expect(panels[0].x).toBeLessThan(panels[1].x);
    expect(panels[1].x).toBeLessThan(panels[2].x);
    expect(panels[1].width).toBeGreaterThan(panels[0].width);
    expect(new Set(panels.map(p => p.height)).size).toBe(1);
    for (const selector of ['.cd-settings', '.cd-stage', '.cd-assistant', '.cd-conversation'])
      expect(await page.locator(selector).evaluate(el => el.scrollWidth - el.clientWidth), selector).toBeLessThanOrEqual(1);
  };
  await checkPanes();
  await page.screenshot({path: testInfo.outputPath('new.png'), animations:'disabled'});
  const prompt = page.getByLabel('卡片需求', {exact: true});
  await prompt.fill('咖啡会员卡，展示会员等级、剩余积分和可兑换的权益。');
  await page.locator('input[type=file][aria-label="UI 参考图"]').setInputFiles([
    {name: '示例参考.png', mimeType: 'image/png', buffer: sample},
    {name: '排版参考.png', mimeType: 'image/png', buffer: layout},
    {name: '积分.json', mimeType: 'application/json', buffer: Buffer.from('{"points":8640}')},
  ]);
  await expect(page.locator('.cd-assistant textarea')).toHaveCount(1);
  await expect(prompt).toHaveValue('咖啡会员卡，展示会员等级、剩余积分和可兑换的权益。\n{"points":8640}');
  await expect(page.locator('.cd-reference-list img')).toHaveCount(2);
  await expect(page.getByAltText('卡片设计参考图')).toBeVisible();
  await page.screenshot({path: testInfo.outputPath('compose.png'), animations:'disabled'});
  expect(uploads).toBe(0);
  await button('发送消息').click();
  const points = page.locator('.cd-surface [data-studio-component-id="balance"] .a2ui-text');
  await expect(points).toHaveText('8,640', {timeout: 20000});
  expect(requests[0]).toMatchObject({sampleData: {points:8640}, deploymentId: modelId});
  expect(requests[0].referenceBrief?.split(brief)).toHaveLength(3);
  await expect(page.getByRole('log').locator('img')).toHaveCount(2);
  await page.getByLabel('修改要求', {exact: true}).fill('放大积分，卡头改为墨绿渐变，保留底部按钮。');
  await button('发送消息').click();
  await expect(points).toHaveCSS('font-size', '44px', {timeout: 15000});
  expect(requests[1]).toMatchObject({referenceBrief: requests[0].referenceBrief, currentJsonl: proposal(false)});
  expect([analyses, uploads]).toEqual([2, 2]);
  await button('对照原图').click();
  await expect(points).toBeHidden();
  await button('返回卡片').click();
  await button('点选改样式').click();
  await points.click();
  const input = page.getByLabel('文字色值', {exact: true});
  await input.fill('#FFE0A6');
  await input.blur();
  await expect(points).toHaveCSS('color', 'rgb(255, 224, 166)');
  await expect(page.locator('.cd-surface .a2ui-card')).toHaveCSS('overflow', 'clip');
  await button('后移').click();
  await expect(page.locator('.cd-surface [data-studio-component-id="header"]')).toHaveText(/本月已累积.*8,640/s);
  await button('前移').click();
  await expect(page.locator('.cd-surface [data-studio-component-id="header"]')).toHaveText(/8,640.*本月已累积/s);
  await page.locator('.cd-settings').evaluate(node => {node.scrollTop = 0;});
  await checkPanes();
  await page.screenshot({path: testInfo.outputPath('editor.png'), animations:'disabled'});
  await page.setViewportSize({width: 1920, height: 1080});
  await checkPanes();
  await page.screenshot({path: testInfo.outputPath('wide.png'), animations:'disabled'});
  await page.locator('.cd-surface').screenshot({path: testInfo.outputPath('card.png')});
  await page.setViewportSize({width: 1080, height: 840});
  await button('配置').click();
  await expect(page.locator('.cd-assistant')).toBeHidden();
  await expect(page.locator('.cd-config')).toBeVisible();
  expect((await page.locator('.cd-preview').boundingBox())!.x).toBeLessThan((await page.locator('.cd-config').boundingBox())!.x);
  await button('AI 助手').click();
  expect((await page.locator('.cd-assistant').boundingBox())!.x).toBeLessThan((await page.locator('.cd-preview').boundingBox())!.x);
  await page.setViewportSize({width: 390, height: 844});
  await button('AI 助手').click();
  await expect(page.getByRole('log')).toContainText('放大积分');
  await page.screenshot({path: testInfo.outputPath('chat.png'), animations:'disabled'});
  await button('配置').click();
  await expect(page.getByLabel('卡片名称', {exact: true})).toBeVisible();
  await button('预览').click();
  await expect(points).toBeVisible();
  expect(await page.locator('.cd-stage').evaluate(el => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
  await page.screenshot({path: testInfo.outputPath('narrow.png'), animations:'disabled'});
  await page.setViewportSize({width: 1920, height: 1080});
  // A later message can bring a different picture and JSON without losing manual edits.
  await page.getByLabel('UI 参考图', {exact: true}).setInputFiles({
    name:'新排版.png', mimeType:'image/png', buffer:layout,
  });
  const modify = page.getByLabel('修改要求', {exact:true});
  await modify.fill('按新图调整 {"points":8640,"level":"金卡"}');
  await modify.press('Enter');
  await expect(page.locator('.cd-exchange')).toHaveCount(3);
  expect(requests[2]).toMatchObject({sampleData:{points:8640,level:'金卡'}, referenceBrief:brief, instruction:'按新图调整'});
  expect(requests[2].currentJsonl).toContain('#FFE0A6');
  expect([analyses, uploads]).toEqual([3, 3]);
  await button('撤回生成').click();
  await expect(points).toHaveCSS('color', 'rgb(255, 224, 166)');
  await button('创建卡片').click();
  await expect(button('编辑卡片')).toBeVisible({timeout:15000});
  expect(saved?.a2uiJsonl).toContain('#FFE0A6');
  const actionLabel = '查看可兑换的权益';
  expect(parseA2uiMessages(saved!.a2uiJsonl, {strict: true})).toContainEqual(expect.objectContaining({
    updateComponents: expect.objectContaining({
      components: expect.arrayContaining([expect.objectContaining({
        id: 'redeem', action: {event: {name: 'redeem', userMessage: actionLabel, context: {}}},
      })]),
    }),
  }));
  expect(JSON.stringify(saved)).not.toContain(brief);
  expect(published).toBe(false);
  await button('发布卡片').click();
  await button('确认发布').click();
  await expect(page.locator('.card-state')).toHaveText('已发布');
  await button('编辑卡片').click();
  await expect(points).toHaveCSS('color', 'rgb(255, 224, 166)');
  await expect(page.locator('input[type=file]')).toHaveValue('');
  // The editor previews the saved action without executing it or starting another turn.
  const writes: string[] = [];
  page.on('request', request => {
    if (request.method() !== 'GET' && new URL(request.url()).pathname.startsWith('/api/'))
      writes.push(request.method() + ' ' + new URL(request.url()).pathname);
  });
  await button(actionLabel).click();
  await expect(points).toHaveText('8,640');
  await expect(page.getByText('交互记录')).toHaveCount(0);
  expect(writes).toEqual([]);
});
