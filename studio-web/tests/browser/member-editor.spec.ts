import { expect, test, type Page } from '@playwright/test';
import { uiFixture, appId, modelId } from './ui-fixtures';

const capture = async (page:Page, name:string) => page.screenshot({
  path:(process.env.UI_SCREENSHOT_DIR ?? 'output/runs/member-polish')+'/'+name+'.png', animations:'disabled',
});
const tab = (page:Page, name:string) => page.getByRole('navigation',{name:'配置分类'}).getByRole('button',{name,exact:false});

async function openEditor(page:Page, incompatible=false) {
  const control = await uiFixture(page);
  await page.route('**/agent-runtime/api/v1/runtimes',route=>route.fulfill({json:{
    activeRuntime:'agentscope',startupDefaultRuntime:'agentscope',sessionIsolation:'execution',
    enabledRuntimes:['agentscope'],bindings:{},runtimes:[{id:'agentscope',displayName:'AgentScope Java',version:'2.0.5',enabled:true,available:true}],
  }}));
  const definition = {kind:'single',templateKey:'single',members:[{
    key:'main',name:'售后服务助手',role:'客服',systemPrompt:'根据知识库提供售后指引，必要时调用已授权的工具查询订单。',deploymentId:modelId,
    ...(incompatible?{parameterSettings:{temperature:{mode:'custom',value:0}}}:{}),
    skillVersionIds:[],mcpConnectionIds:[],memoryResourceIds:['99999999-9999-4999-8999-999999999999']
  }]};
  await page.route('**/api/agent-applications/'+appId, route=>route.fulfill({json:{
    application:{id:appId,name:'售后服务助手',kind:'single',status:'pending_publish',source:'platform',memberCount:1,currentDraftRevision:1},
    draft:{applicationId:appId,revision:1,definition}
  }}));
  if(incompatible) await page.route('**/api/deployments/*/parameter-settings**',route=>route.fulfill({json:{
    definitions:[{key:'temperature',label:'温度',type:'number',support:'unsupported'}],personalDefaults:{}
  }}));
  await page.goto('/agents/members?application='+appId);
  await expect(page.locator('#member-name')).toBeVisible();
  await page.locator('#member-name').fill('售后服务助手（华东地区客户组）');
  await expect(page.locator('.as-header-pill')).toHaveText('未保存');
  return control;
}
for (const [width,height] of [[1920,1080],[1440,900],[390,844]]) {
  test('编排区适配可用宽度，标题、图标及状态对齐 '+width, async ({page})=>{
    await page.setViewportSize({width,height});
    await openEditor(page);
    await page.evaluate(()=>document.fonts.ready);
    await capture(page,'editor-'+width);
    const measures=await page.evaluate(()=>{
      function box(q:string){return document.querySelector(q)!.getBoundingClientRect()}
      const header=['.as-header__avatar','.as-header__identity h1 .name-text','.as-header-pill'].map(box);
      const centers=header.filter(b=>b.height>0).map(b=>b.top+b.height/2);
      return {offset:Math.max(...centers)-Math.min(...centers),
        unused:box('.as-member-page').right-box('.as-member-editor').right,
        overflow:document.documentElement.scrollWidth-innerWidth};
    });
    expect(measures.offset).toBeLessThanOrEqual(1);
    expect(measures.unused).toBeLessThanOrEqual(1);
    expect(measures.overflow).toBe(0);
    await expect(tab(page,'记忆')).toHaveCount(0);
    await expect(page.getByText('协作方式',{exact:true})).toHaveCount(0);
    await expect(page.locator('.as-builder-shortcuts')).toHaveCount(0);
    await page.getByText('执行限制',{exact:true}).click();
    await expect(page.getByRole('spinbutton',{name:'Token 上限'})).toBeVisible();
    await tab(page,'高级设置').click();
    await expect(page.getByText('高级参数',{exact:true}).or(page.getByText('温度',{exact:true})).first()).toBeVisible();
    const heights = await page.locator('.as-builder-identity-grid').evaluate(el =>
      Array.from(el.querySelectorAll('.as-icon-picker-trigger,#member-role,.select-trigger'), item => item.getBoundingClientRect().height));
    expect(heights).toEqual([36,36,36]);
    await capture(page,'advanced-'+width);
  });
}

test('跨页保存时定位缺失的职责，修正前不发送请求', async ({page}) => {
  const control = await openEditor(page);
  await tab(page,'高级设置').click();
  await page.locator('#member-role').fill('   ');
  await tab(page,'Skills').click();
  const save = page.locator('.as-header').getByRole('button',{name:'保存',exact:true});
  await save.click();
  await expect(page.locator('.as-route-warning')).toContainText('请填写职责');
  await expect(page.locator('#member-role')).toBeFocused();
  expect(control.savedBodies).toHaveLength(0);
  await page.locator('#member-role').fill('售后服务专员');
  await save.click();
  await expect(page.locator('.as-save-notice')).toContainText('已保存');
  expect(control.savedBodies).toHaveLength(1);
});

test('拒绝不兼容参数后定位到该成员，并保留未展示的历史绑定', async ({page}) => {
  await page.setViewportSize({width:1440,height:900});
  const control = await openEditor(page,true);
  const save=page.locator('.as-header').getByRole('button',{name:'保存',exact:true});
  await page.route('**/api/agent-applications/'+appId+'/draft',route=>route.fulfill({status:400,json:{
    code:'PARAMETER_UNSUPPORTED',memberIndex:0,parameterLabel:'温度',message:'第 1 位成员的「温度」不受当前模型支持。请在高级设置中修改该项或恢复默认。'
  }}),{times:1});
  await save.click();
  await expect(page.locator('.as-route-warning')).toContainText('温度');
  await expect(page.locator('.as-route-warning')).not.toContainText('PARAMETER_UNSUPPORTED');
  const remove=page.getByRole('button',{name:'移除不兼容参数'});
  await expect(remove).toBeVisible();
  await capture(page,'save-error');
  await remove.click();
  await save.click();
  await expect(page.locator('.as-save-notice')).toContainText('已保存');
  expect(control.savedBodies.at(-1)).toMatchObject({definition:{members:[{
    name:'售后服务助手（华东地区客户组）',memoryResourceIds:['99999999-9999-4999-8999-999999999999']
  }]}});
});

test('资源区双列、搜索、翻页和已选状态', async ({page})=>{
  await page.setViewportSize({width:1440,height:900});
  await openEditor(page);
  const names=['售后退款','物流查询','退换货规则','订单明细','发票开具','用户身份','工单追踪','会员权益','库存查询','支付状态','商品信息','配送说明','地址维护'];
  const items = ['skill','mcp'].flatMap((type,t)=>names.map((name,i)=>({
    name,type,id:'id-'+type+i,versionId:'10101010-1010-4101-9101-'+String(110000000000+100*t+i),currentRevision:1+i%3,
  })));
  await page.route('**/api/agent-resources',route=>route.fulfill({json:{items}}));
  await page.route('**/api/knowledge-bases',route=>route.fulfill({json:{items:names.map((name,i)=>({
    name,id:items[i].versionId,documentCount:i+1,revision:'1',
  }))}}));
  for(const [name,label] of [['Skills','skills'],['MCP 工具','mcp'],['知识库','knowledge']]){
    await tab(page,name).click();
    const choices=page.locator('.binding-picker__choice');
    await expect(choices).toHaveCount(12);
    const one=await choices.first().boundingBox(), two=await choices.nth(1).boundingBox();
    expect(one!.y).toBe(two!.y);
    expect(two!.x).toBeGreaterThan(one!.x);
    await choices.first().click();
    await capture(page,label+'-1440');
    await page.getByRole('button',{name:'下一页'}).click();
    await expect(choices).toHaveCount(1);
    await page.getByRole('searchbox').fill('售后');
    await expect(choices.first().getByRole('checkbox')).toBeChecked();
  }
});

for(const [width,height] of [[1920,1080],[1440,900],[390,844]]) test('版本与发布四页签及对外调用示例 '+width,async({page})=>{
  await page.setViewportSize({width,height});
  await openEditor(page);
  await page.route('**/api/agent-applications/'+appId+'/releases',async route=>{
    await route.fulfill({json:{
      items:[{id:'r1',applicationVersionId:'v1',version:2,createdAt:'2026-11-01T08:00:00Z'},{id:'r0',applicationVersionId:'v0',version:1,createdAt:'2026-10-31T08:00:00Z'}],
      deployment:{id:'published',revision:1,releaseId:'r1',previousReleaseId:'r0',publishedVersion:2,configurationRevision:1},
      channels:{web:true,mobile:true,external:true},streamPath:'/agent/chat_stream/'+modelId+'/'+appId,
    }});
  });
  await expect(page.locator('.as-header').getByText('运行记录')).toHaveCount(0);
  await page.locator('.as-header').getByRole('button',{name:'版本与发布'}).click();
  const dialog=page.getByRole('dialog');
  const section=dialog.getByRole('navigation',{name:'版本与发布'});
  await expect(section.getByRole('button')).toHaveText(['发布','开放接口','版本记录','版本对比']);
  await expect(dialog.getByText('当前正式版')).toBeVisible();
  await page.evaluate(()=>document.fonts.ready);
  const frame = async () => {
    const box = await dialog.boundingBox();
    const header = await section.boundingBox();
    expect(box!.x).toBeGreaterThanOrEqual(0);
    expect(box!.y).toBeGreaterThanOrEqual(0);
    expect(box!.x + box!.width).toBeLessThanOrEqual(width);
    expect(box!.y + box!.height).toBeLessThanOrEqual(height);
    return {box,header};
  };
  const initial = await frame();
  expect(Math.abs(initial.header!.x + initial.header!.width/2 - initial.box!.x - initial.box!.width/2)).toBeLessThan(1);
  await expect(dialog.locator('header h2').first()).not.toContainText('版本与发布');
  await expect(dialog.getByText('查看手机体验')).toHaveCount(0);
  await expect(dialog.getByText('发布智能体',{exact:true})).toBeDisabled();
  await capture(page,'release-'+width);
  await section.getByText('开放接口').click();
  const pre=dialog.locator('.as-api-code pre');
  await expect(pre).toContainText('"stream": true');
  await expect(pre).toContainText('contentBase64');
  await expect(pre).toContainText('text/event-stream');
  expect.soft(await frame()).toEqual(initial);
  await capture(page,'api-sse-'+width);
  await dialog.getByRole('switch',{name:'流式输出'}).click();
  await expect(pre).toContainText('"stream": false');
  await expect(pre).toContainText('Accept: application/json');
  await capture(page,'api-json-'+width);
  await dialog.getByLabel('携带附件').uncheck();
  await expect(pre).not.toContainText('attachments');
  await expect(pre).not.toContainText('fileAccess');
  await expect(dialog.getByText('调用说明')).toBeVisible();
  await dialog.getByText('返回示例与运行状态',{exact:true}).click();
  await dialog.locator('.as-release-page').evaluate(el=>{el.scrollTop=el.scrollHeight;});
  expect.soft(await frame()).toEqual(initial);
  expect(await dialog.evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1);
  await section.getByText('版本记录').click();
  await expect(dialog.locator('tbody tr')).toHaveCount(2);
  expect.soft(await frame()).toEqual(initial);
  await capture(page,'history-'+width);
  await section.getByText('版本对比').click();
  await expect(dialog.getByText('与最新正式版对比')).toBeVisible();
  expect.soft(await frame()).toEqual(initial);
  await capture(page,'compare-'+width);
});

for (const [width,height] of [[1920,1080],[1440,900],[390,844]]) test('未发布也能查看接口，长名称不挤偏页签 '+width, async ({page})=>{
  await page.setViewportSize({width,height});
  await uiFixture(page);
  const streamPath='/agent/chat_stream/'+modelId+'/'+appId;
  await page.route('**/api/agent-applications/'+appId+'/releases', route => route.fulfill({
    json:{items:[],deployment:null,channels:{external:true,mobile:true,web:true},streamPath},
  }));
  await page.goto('/agents/overview?application='+appId);
  await page.getByRole('button',{name:'版本与发布',exact:true}).click();
  const dialog = page.getByRole('dialog');
  const nav = dialog.getByRole('navigation',{name:'版本与发布'});
  await expect(dialog.getByText('尚未发布',{exact:true}).first()).toBeVisible();
  const title = dialog.locator('header h2').first();
  await expect(title).not.toContainText('版本与发布');
  await expect(title).toContainText('企业售后服务');
  await page.evaluate(()=>document.fonts.ready);
  const frame = await dialog.boundingBox();
  const tabs = await nav.boundingBox();
  const name = await title.boundingBox();
  const close = await dialog.getByRole('button',{name:'关闭版本与发布'}).boundingBox();
  expect(Math.abs(tabs!.x + tabs!.width/2 - frame!.x - frame!.width/2)).toBeLessThan(1);
  expect(name!.x+name!.width).toBeLessThanOrEqual(close!.x);
  if(width>860) expect(name!.x+name!.width).toBeLessThanOrEqual(tabs!.x);
  else expect(name!.y+name!.height).toBeLessThanOrEqual(tabs!.y);
  await capture(page,'unpublished-'+width);
  await nav.getByText('开放接口').click();
  const url = new URL(streamPath,page.url()).href;
  await expect(dialog.getByLabel('开放接口地址')).toHaveValue(url);
  await expect(dialog.getByText(/发布后可调用/)).toBeVisible();
  await expect(dialog.getByRole('button',{name:'复制地址'})).toBeEnabled();
  await expect(dialog.getByRole('button',{name:'复制示例'})).toBeEnabled();
  await expect(dialog.getByText('调用说明')).toBeVisible();
  await expect(dialog.locator('.as-api-code pre')).toContainText(url);
  await capture(page,'unpublished-api-'+width);
  await dialog.getByRole('switch',{name:'流式输出'}).click();
  await expect(dialog.locator('.as-api-code pre')).toContainText('"stream": false');
  expect(await dialog.boundingBox()).toEqual(frame);
  expect(await dialog.locator('.as-release-page').evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1);
});

for (const [width,height] of [[1440,900],[390,844]]) test('团队发布受限时说明处理办法，提示不改变弹窗大小，可以返回编排 '+width, async ({page})=>{
  await page.setViewportSize({width,height});
  await uiFixture(page);
  let posts = 0;
  await page.route('**/api/agent-applications/'+appId+'/releases', route=>
    route.fulfill({json:{items:[],deployment:null}}));
  await page.route('**/api/agent-applications/'+appId+'/publish', route=>{
    posts++;
    const code = 'PUBLICATION_LOAD_FAILED_SANDBOX_UNSUPPORTED_TEAM';
    return route.fulfill({status:422,json:{
      ...(width === 1440 ? {code} : {}), message:'操作未完成（'+code+'）'
    }});
  });
  await page.goto('/agents/overview?application='+appId);
  await page.getByRole('button',{name:'版本与发布',exact:true}).click();
  const dialog = page.getByRole('dialog');
  const publish = dialog.getByRole('button',{name:'发布智能体',exact:true});
  await expect(publish).toBeEnabled();
  const initial = await dialog.boundingBox();
  await publish.click();
  const alert = dialog.getByRole('alert');
  await expect(alert).toBeVisible();
  await capture(page,'release-team-error-'+width);
  const message = await alert.innerText();
  expect.soft(message).not.toMatch(/PUBLICATION|SANDBOX|操作未完成/);
  expect.soft(message).toMatch(/单个智能体|一个成员/);
  expect.soft(message).toMatch(/返回编排.*保存.*发布/);
  expect.soft(message).toContain('管理员');
  expect(await alert.evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1);
  expect.soft(await dialog.boundingBox()).toEqual(initial);
  await dialog.getByRole('button',{name:'返回编排'}).click();
  await expect(page.locator('#member-name')).toBeVisible();
  expect(posts).toBe(1);
});
