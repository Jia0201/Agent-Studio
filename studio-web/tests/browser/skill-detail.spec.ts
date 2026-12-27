import {expect, test, type Locator, type Page} from '@playwright/test';
import {uiFixture} from './ui-fixtures';

const id = '10000000-0000-4000-9000-000000000004';
const skills = '/api/skill-workspaces', detail = skills + '/' + id;
const entrypoint = 'scripts/main.py';
const markdown = [
  '---', 'name: order-check', 'description: 核对订单金额并给出处理建议。', '---',
  '', '# 订单检查', '', '## 输入', '', '订单编号与金额。', '', '## 检查规则', '',
  '1. 核对订单编号是否为空。', '2. 核对订单金额是否为负数。', '3. 输出检查结论和处理建议。',
  '', '## 输入示例', '', '```json', '{"order_id":"S001","total":12}', '```',
  ...Array.from({length:80},(_,index)=>'用例 '+(index+1)),
].join('\n');
const script = [
  '"""核对订单编号与金额。"""', '', 'import json', '', 'order = STUDIO_INPUT',
  'if not order.get("order_id"):', '    print("请填写订单编号")', 'elif order["total"] < 0:',
  '    print("金额不能为负")', 'else:', '    print("订单检查通过")',
].join('\n');
const file = (path:string, text:string) => ({path,contentBase64:Buffer.from(text).toString('base64')});
const draft = {
  id, name:'订单检查', description:'检查订单编号和金额，提示缺失的订单信息和无效金额。',
  status:'draft', draftRevision:'1', publishedRevision:'0', basePublishedRevision:'0', canEdit:true,
  contentDigest:'d'.repeat(64), packageHash:'a'.repeat(64),
  files:[file('SKILL.md',markdown), file(entrypoint,script), file('examples/input.json','{"order_id":"S001","total":12}')],
  capabilities:{binaryUpload:true,zipImport:true,scriptExecution:false,staticPython:'configured',runtimeAttachments:true},
  limits:{maxFiles:128,maxFileBytes:1048576,maxTotalBytes:2097152,maxImportBytes:3200000,maxDefinitionBytes:8388608},
};
async function checkWidth(page:Page, regions:Locator[]) {
  await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
  for (const region of regions) {
    await expect(region).toBeVisible();
    await expect.poll(()=>region.evaluate(el=>el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
  }
}

test('Skill 详情切换编辑时保留正文高度、滚动位置和顶部操作，摘要与标题可直接修改', async ({page,baseURL}) => {
  test.setTimeout(90_000);
  await uiFixture(page);
  const actor = {userId:'user',workspaceId:'workspace',workspaceName:'页面验收空间',
    tenantId:'tenant',role:'admin',environment:'test',mockEnabled:false};
  const list = {items:[draft],total:1,page:1,pageSize:12,limits:draft.limits,capabilities:draft.capabilities};
  const writes: string[] = [], external: string[] = [];
  await page.route('**/*', async route => {
    const request = route.request(), url = new URL(request.url()), path = url.pathname;
    if (url.origin !== new URL(baseURL!).origin) {
      external.push(url.origin);
      return route.abort();
    }
    const json = (value:unknown) => route.fulfill({json:value});
    if (request.method() !== 'GET' && path.startsWith('/api/')) {
      writes.push(path);
      return route.abort();
    }
    if (path === '/api/studio/resource-entry') return json({actor,skills:list,mcp:{items:[],total:0}});
    if (path === skills) return json(list);
    if (path === detail) return json(draft);
    return route.fallback();
  });

  const workspace = page.getByLabel('Skill 文件工作区');
  const button = (name:string) => workspace.getByRole('button',{name,exact:true});
  const header = workspace.locator('.rw-workspace-header');
  const editor = workspace.locator('.rw-code .cm-scroller');
  const sidebar = workspace.locator('.rw-file-sidebar');
  const footer = workspace.locator('.rw-code-footer');
  const split = workspace.locator('.rw-split');
  const screenshot = async (title:string) => {
    if (process.env.SKILL_LIVE_SCREENSHOTS) {
      await page.screenshot({path:'output/skill-builder/live-detail-'+title+'.png',animations:'disabled'});
    }
  };
  const sizes = {desktop:{width:1920,height:1080},laptop:{width:1440,height:900},narrow:{width:390,height:844}};
  for (const [view,size] of Object.entries(sizes)) {
    await test.step(view,async () => {
      await page.setViewportSize(size);
      await page.goto('/skills?resource='+id);
      await expect(workspace.locator('.rw-workspace-footer')).toHaveCount(0);
      await expect(workspace.locator('.rw-resizer')).toHaveCount(0);
      const summary = workspace.getByRole('textbox',{name:'摘要',exact:true});
      await expect(summary).toBeEditable();
      await expect(summary).toHaveValue(draft.description);
      await expect(button('导出 ZIP')).toBeVisible();
      await expect(button('版本记录')).toBeVisible();
      await expect(button('运行设置')).toHaveCount(0);
      await expect(workspace.getByRole('button',{name:/功能评测/})).toHaveCount(0);
      await checkWidth(page,[workspace,split,sidebar,footer]);
      await expect(editor).toBeVisible();
      await editor.evaluate(el=>{el.scrollTop=200;});
      await expect.poll(()=>editor.evaluate(el=>el.scrollTop)).toBeGreaterThan(0);
      const geometry = () => editor.evaluate(el=>{
        const {top,height}=el.getBoundingClientRect();
        return {top,height,offset:el.scrollTop};
      });
      const actions = () => header.locator('.rw-skill-actions button').evaluateAll(buttons => buttons.map(button=>{
        const {x,y,width,height}=button.getBoundingClientRect();
        return {x,y,width,height};
      }));
      await expect(header.locator('.rw-skill-actions button')).toHaveText(['编辑','保存','发布']);
      await expect(button('保存')).toBeDisabled();
      await expect(button('保存')).toHaveCSS('color','rgb(255, 255, 255)');
      await expect(button('保存').locator('svg')).toHaveCount(0);
      await expect(footer).toHaveText(markdown.split('\n').length+' 行 · UTF-8');
      const before = await geometry(), positions = await actions();
      expect(positions[0].width).toBe(positions[1].width);
      expect(positions[0].height).toBe(positions[1].height);
      await screenshot('view-'+view);
      await button('编辑').click();
      await expect(workspace.getByLabel('编辑 SKILL.md')).toBeEditable();
      await expect(header.getByRole('heading',{name:draft.name})).toBeVisible();
      await expect(workspace.getByLabel('Skill 名称',{exact:true})).toHaveCount(0);
      await expect(header.locator('.rw-skill-actions button')).toHaveText(['取消','保存','发布']);
      await expect.poll(actions).toEqual(positions);
      await expect(workspace.locator('.rw-workspace-footer')).toHaveCount(0);
      for (const name of ['保存','发布','取消']) {
        await expect(header.getByRole('button',{name,exact:true})).toBeVisible();
      }
      await expect(button('发布')).toBeDisabled();
      await expect(button('保存')).toBeDisabled();
      await expect(button('校验')).toHaveCount(0);
      await expect(button('格式化')).toHaveCount(0);
      await expect.poll(geometry).toEqual(before);
      await checkWidth(page,[header,workspace,split,sidebar,footer]);
      await button('取消').click();
      await expect(button('编辑')).toBeEnabled();
      await expect.poll(actions).toEqual(positions);
      await expect(button('发布')).toBeEnabled();
      await expect.poll(geometry).toEqual(before);
      await summary.fill('直接修改摘要');
      await expect(summary).toBeFocused();
      await expect(button('保存')).toBeEnabled();
      await expect(button('保存')).toHaveCSS('background-color','rgb(39, 39, 39)');
      await expect(button('发布')).toBeDisabled();
      await button('取消').click();
      await page.getByRole('button',{name:'放弃修改并离开'}).click();
      await expect(summary).toHaveValue(draft.description);
      await expect.poll(geometry).toEqual(before);
      await button('修改 Skill 名称').click();
      await expect(workspace.getByLabel('Skill 名称',{exact:true})).toBeFocused();
      await expect(workspace.getByLabel('编辑 SKILL.md')).toBeEditable();
      await expect(workspace.getByLabel('Skill 名称',{exact:true})).toHaveValue(draft.name);
      await expect(summary).toHaveValue(draft.description);
      await expect(summary).toBeEditable();
      await expect(button('Python 版本')).toHaveCount(0);
      await expect(button('执行策略')).not.toBeVisible();
      await expect(workspace.getByLabel('packageHash')).not.toBeVisible();
      const limits = sidebar.getByLabel('文件限制');
      await expect(limits.locator('dt')).toHaveText(['Agent 最大支持','单个文件最大','最大文件数量']);
      await expect(limits.locator('dd')).toHaveText(['8 MiB','1 MiB','128 个']);
      await expect(footer).toContainText(markdown.split('\n').length+' 行');
      await checkWidth(page,[workspace,split,sidebar,limits,footer]);
      await sidebar.scrollIntoViewIfNeeded();
      await expect(limits).toBeInViewport();
      await screenshot('edit-'+view);
      const help = limits.getByRole('button',{name:'Agent 上限说明'});
      await help.hover();
      await expect(page.getByRole('tooltip')).toContainText('单个 Skill 的文件合计不能超过 2 MiB');
      await button(entrypoint).click();
      await expect(workspace.getByLabel('编辑 '+entrypoint)).toBeEditable();
      await expect(footer).toContainText(script.split('\n').length+' 行');
      await expect(button('格式化')).toHaveCount(0);
      await button('取消').click();
      await expect(workspace.locator('.rw-file-header strong')).toHaveText(entrypoint);
    });
  }
  expect(writes).toEqual([]);
  expect(external).toEqual([]);
});
