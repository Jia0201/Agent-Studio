import {expect, test, type Locator, type Page} from '@playwright/test';
import {uiFixture} from './ui-fixtures';

const id = '10000000-0000-4000-9000-000000000004';
const skills = '/api/skill-workspaces', detail = skills + '/' + id;
const policy = '10000000-0000-4000-9000-000000000005';
const entrypoint = 'scripts/main.py';
const markdown = [
  '---', 'name: order-check', 'description: 核对订单金额并给出处理建议。', '---',
  '', '# 订单检查', '', '## 输入', '', '订单编号与金额。', '', '## 检查规则', '',
  '1. 校验订单编号是否为空。', '2. 核对订单金额是否为负数。', '3. 输出检查结论和处理建议。',
  '', '## 输入示例', '', '```json', '{"order_id":"S001","total":12}', '```',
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
const validation = {
  valid:false, runtimeVerified:false, contentDigest:draft.contentDigest, ruleSet:'studio-skill/1', ruffVersion:'0.14.3',
  issues:[
    {path:entrypoint,line:3,column:8,severity:'warning',rule:'F401',message:'`json` imported but unused'},
    {path:entrypoint,line:1,column:1,severity:'error',rule:'F821',
      message:'Undefined name total'},
  ],
};

async function checkWidth(page:Page, regions:Locator[]) {
  await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
  for (const region of regions) {
    await expect(region).toBeVisible();
    await expect.poll(()=>region.evaluate(el=>el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1);
  }
}

test('Skill 草稿编辑页展示容量限制，校验后可展开原因、定位问题行并关闭结果', async ({page,baseURL}) => {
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
      if (path !== detail+'/validate' || request.method() !== 'POST') return route.abort();
      expect(request.postDataJSON()).toEqual({contentDigest:draft.contentDigest});
      return json(validation);
    }
    if (path === '/api/studio/resource-entry') return json({actor,skills:list,mcp:{items:[],total:0}});
    if (path === '/api/agent-sandbox/policies') return json({status:'configured',runtimeStatus:'not_verified',
      items:[{id:policy,name:'隔离环境',timeoutSeconds:20,draftExecution:false}]});
    if (path === skills) return json(list);
    if (path === detail) return json(draft);
    return route.fallback();
  });

  const workspace = page.getByLabel('Skill 文件工作区');
  const button = (name:string) => workspace.getByRole('button',{name,exact:true});
  const diagnostics = page.getByRole('region',{name:'Skill 校验结果'});
  const sidebar = workspace.locator('.rw-file-sidebar');
  const footer = workspace.locator('.rw-code-footer');
  const split = workspace.locator('.rw-split');
  const screenshot = async (title:string) => {
    if (process.env.SKILL_LIVE_SCREENSHOTS) {
      await page.screenshot({path:'output/skill-builder/live-detail-'+title+'.png',animations:'disabled'});
    }
  };
  const sizes = {desktop:{width:1920,height:1080},narrow:{width:390,height:844}};
  for (const [view,size] of Object.entries(sizes)) {
    await test.step(view,async () => {
      await page.setViewportSize(size);
      await page.goto('/skills?resource='+id);
      await button('编辑').click();
      await expect(workspace.getByLabel('编辑 SKILL.md')).toBeEditable();
      await expect(workspace.getByLabel('Skill 名称',{exact:true})).toHaveValue(draft.name);
      const summary = workspace.getByRole('textbox',{name:'摘要',exact:true});
      await expect(summary).toHaveValue(draft.description);
      await expect(summary).toBeEditable();
      await expect(button('Python 版本')).toHaveCount(0);
      await expect(button('执行策略')).not.toBeVisible();
      await expect(workspace.getByLabel('packageHash')).not.toBeVisible();
      await expect(diagnostics).toHaveCount(0);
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
      await button('运行设置').click();
      const settings = page.getByRole('dialog',{name:/运行设置/});
      await expect(settings.getByRole('button',{name:'执行环境',exact:true})).toContainText('选择执行环境');
      await expect(settings.getByRole('button',{name:'试跑脚本',exact:true})).toContainText('选择 Python 文件');
      await expect(settings.getByRole('button',{name:'Python 版本',exact:true})).toBeEnabled();
      await expect(settings.getByRole('button',{name:'在沙箱运行',exact:true})).toBeDisabled();
      await screenshot('settings-'+view);
      await page.keyboard.press('Escape');
      await expect(settings).toHaveCount(0);
      await button('校验').click();
      await expect(diagnostics).toContainText('校验未通过');
      await expect(diagnostics.getByRole('status')).toContainText('1 个错误 · 1 个警告');
      const issues = diagnostics.locator('details');
      await expect(issues).toHaveCount(2);
      await expect(diagnostics.getByRole('status')).toBeInViewport({ratio:0.99});
      await screenshot('checked-'+view);
      const warning = issues.filter({hasText:'F401'});
      const undefinedName = issues.filter({hasText:'F821'});
      await expect(undefinedName.locator('summary')).toContainText('变量未定义');
      await undefinedName.locator('summary').click();
      await expect(undefinedName).toHaveJSProperty('open',true);
      await expect(undefinedName.getByText(/检查变量名拼写/)).toBeVisible();
      await expect(warning.locator('summary')).toContainText('导入的模块未使用');
      await warning.locator('summary').click();
      await expect(warning).toHaveJSProperty('open',true);
      await expect(warning.getByText(validation.issues[0].message,{exact:false})).toBeVisible();
      await checkWidth(page,[workspace,split,diagnostics,diagnostics.locator('.rw-check-list')]);
      await diagnostics.scrollIntoViewIfNeeded();
      await diagnostics.getByRole('status').scrollIntoViewIfNeeded();
      await expect(diagnostics.getByRole('status')).toBeInViewport({ratio:0.99});
      if (view === 'desktop') {
        const code = await workspace.locator('.rw-code').boundingBox();
        expect((await diagnostics.boundingBox())!.x).toBeGreaterThanOrEqual(code!.x+code!.width-1);
      }
      await screenshot('validation-'+view);
      await warning.getByRole('button',{name:'定位到文件'}).click();
      const editor = workspace.getByLabel('编辑 '+entrypoint);
      await expect(editor).toBeFocused();
      await expect(editor.locator('.cm-activeLine')).toHaveText('import json');
      await expect(footer).toContainText(script.split('\n').length+' 行');
      await checkWidth(page,[footer,sidebar]);
      await screenshot('location-'+view);
      await diagnostics.getByRole('button',{name:'关闭校验结果'}).click();
      await expect(diagnostics).toHaveCount(0);
      await expect(editor).toBeEditable();
      await expect(editor).toBeInViewport();
      await button('校验').click();
      await expect(diagnostics).toBeVisible();
      await summary.fill('更新后的订单检查摘要');
      await expect(diagnostics).toHaveCount(0);
      await expect(button('校验')).toBeDisabled();
      await expect(button('保存草稿')).toBeEnabled();
      await summary.fill(draft.description);
      await expect(button('保存草稿')).toBeDisabled();
    });
  }
  expect(writes).toEqual(Array(4).fill(detail+'/validate'));
  expect(external).toEqual([]);
});
