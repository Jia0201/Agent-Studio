import {test,expect,type Page} from '@playwright/test';
import {mkdir} from 'node:fs/promises';

// Browser fixtures only: no database, live vendor or authenticated integration claim.
const workspaceId='22222222-2222-4222-8222-222222222222',userId='44444444-4444-4444-8444-444444444444';
const menu=['首页','Agent 广场','模型广场','智能体验','Agent 操场','AI 对话首页','卡片配置','Skills','MCP 管理','工具','提示词模板','模型管理','知识服务','观测中心','评测中心','租户与空间','系统设置'];
const evidence = 'output/playwright/template-nav';
async function fixture(page:Page){
 await mkdir(evidence,{recursive:true});
 await page.route(url=>url.pathname.startsWith('/api/'),route=>{
  const path=new URL(route.request().url()).pathname.replace('/api','');
  const json=(value:unknown)=>route.fulfill({json:value});
  if(path==='/auth/me')return json({userId,workspaceId,workspaceName:'受控页面测试空间',role:'admin',environment:'test',mockEnabled:true});
  if(path==='/me')return json({id:userId,displayName:'受控页面测试用户',phone:'13800000000',avatar:null,role:'admin',workspace:{id:workspaceId,name:'受控页面测试空间'}});
  if(path==='/me/contexts')return json({platformAdmin:false,currentWorkspaceId:workspaceId,items:[{workspaceId,workspaceName:'受控页面测试空间',workspaceRole:'admin',tenantId:'33333333-3333-4333-8333-333333333333',tenantName:'受控租户',tenantRole:'admin',legacyUnassigned:false}]});
  if(path==='/providers')return json([{id:'provider-1',name:'受控测试厂商',protocol:'openai',baseUrl:'http://127.0.0.1:18107/v1'}]);
  if(path==='/credentials')return json([{id:'credential-1',providerId:'provider-1',alias:'受控凭据',mask:'****',enabled:true,revoked:false}]);
  if(path==='/deployments'){
   const base={id:'deployment-1',name:'受控测试模型',providerId:'provider-1',credentialId:'credential-1',version:1,config:{name:'受控测试模型',model:'controlled-model',providerId:'provider-1',credentialId:'credential-1',capabilities:{operations:['chat'],parameters:[],streaming:true},parameters:{}}};
   const params=new URL(route.request().url()).searchParams;
   if(!params.has('page'))return json([base]);
   const page=Number(params.get('page')),pageSize=Number(params.get('pageSize'));
   const search=params.get('search')??'', capability=params.get('capability')??'';
   const rows=Array.from({length:26},(_,i)=>{
    const name=['客服助手','文档分析','图文理解','写作助手'][i%4]+' '+(i+1);
    return {...base,id:'deployment-'+(i+1),name,available:true,
     config:{...base.config,model:'studio-'+(i+1),capabilities:{...base.config.capabilities,operations:[i===25?'video':'chat']}}};
   }).filter(row=>(row.name+' '+row.config.model).includes(search)&&(!capability||row.config.capabilities.operations.includes(capability)));
   return json({page,pageSize,total:rows.length,items:rows.slice((page-1)*pageSize,page*pageSize)});
  }
  if(path==='/model-default')return json({deploymentId:'deployment-1',models:[{id:'deployment-1',name:'客服助手 1',model:'studio-1'}]});
  if(path==='/provider-catalog')return json({providers:[]});
  if(path==='/studio/mcp-workspaces')return json({page:1,pageSize:12,total:0,items:[],capabilities:{create:true}});
  if(path==='/studio/gallery')return json({items:[{id:'agent-1',name:'业务数据分析助手',goal:'分析我的业务数据',applicationVersionId:'v1',releaseId:'r1',deploymentId:'deployment-1',memberCount:2}],nextCursor:null});
  if(path==='/studio/design-documents')return json({items:[]});
  if(path==='/studio/a2ui/settings')return json({revision:1,settings:{primaryColor:'#2563eb',borderRadius:'md',density:'comfortable',allowedComponents:['Card','Row','Column','Text']}});
  if(path==='/studio/a2ui/cards'){
   const surfaceId='orders';
   const components=[
    {id:'root',component:'Card',child:'summary'},
    {id:'summary',component:'Column',children:['title','status','amount']},
    {id:'title',component:'Text',text:'订单信息'},
    {id:'status',component:'Text',text:'已发货 · 预计明天送达'},
    {id:'amount',component:'Text',text:'实付金额 ¥ 129.00'},
   ];
   const a2uiJsonl=[
    {version:'1.0',createSurface:{surfaceId,catalogId:'https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json'}},
    {version:'1.0',updateComponents:{surfaceId,components}},
   ].map(item=>JSON.stringify(item)).join('\n');
   const document={name:'订单详情',category:'order',description:'查询订单的金额与配送进度',sampleData:{},a2uiJsonl};
   return json({page:1,pageSize:12,total:1,items:[{id:'card-1',versionId:'version-1',revision:2,document,status:'published',canEdit:true,updatedAt:'2026-12-20T05:40:00Z'}]});
  }
  if(path==='/deployments/deployment-1/parameter-settings')return json({deploymentId:'deployment-1',operation:'chat',definitions:[{key:'temperature',label:'温度',support:'supported',type:'number',min:0,max:2,step:0.1,platformDefaultMode:'provider-default',advanced:false}],personalDefaults:{},resolvedParameters:{},omittedParameters:['temperature'],parameterDefinitionVersion:1});
  if(['/runs','/conversations','/experiments'].includes(path))return json([]);
  if(path==='/studio/overview' && new URL(route.request().url()).searchParams.get('section')==='totals')return json({applications:{total:0,draft:0,published:0},cards:{total:0,published:0}});
  if(path==='/studio/overview')return json({counts:{applications:0,skills:0,mcp:0,runs:0},recentRuns:[],applications:[],resources:[]});
  if(path==='/agent-applications'){
   const params=new URL(route.request().url()).searchParams;
   return json({items:[],nextCursor:null,...(params.has('page') ? {page:Number(params.get('page')),pageSize:Number(params.get('pageSize')),total:0} : {})});
  }
  if(path==='/agent-model-options')return json({items:[]});
  if(path==='/agent-resources')return json({items:[]});
  return route.fulfill({status:404,json:{code:'UI_FIXTURE_UNHANDLED',message:'未提供页面测试数据：'+path}});
 });
}
test.describe('首页小熊',()=>{
 test.use({deviceScaleFactor:2,viewport:{width:1440,height:900}});
 test('趴在输入框上、挥爪走动，响应鼠标和键盘',async({page})=>{
  await fixture(page);
  await page.route('**/api/agent-builder/sessions',route=>route.fulfill({json:{items:[],preference:'auto',models:[{id:'deployment-1',name:'受控测试模型',model:'controlled-model'}]}}));
  await page.clock.install();
  await page.emulateMedia({reducedMotion:'reduce'});
  await page.goto('/home');
  const bear=page.getByRole('button',{name:'摸摸小熊'});
  const pose=(property:string)=>bear.evaluate((el,key)=>Number(getComputedStyle(el).getPropertyValue(key)),property);
  await expect(bear).toHaveAttribute('data-paused','');
  await expect(bear.locator('.cub-head')).toHaveCSS('stroke','none');
  const initial=await bear.boundingBox();
  const composer=await page.locator('.creation-stage .ab-initial').boundingBox();
  expect(Math.abs(initial!.y+initial!.height-composer!.y)).toBeLessThan(2);
  const clip={x:Math.floor(composer!.x-8),y:Math.floor(composer!.y-86),width:162,height:102};
  await page.screenshot({path:evidence+'/bear-peek.png',clip});
  // Wait for session bootstrap before stepping the animation independently of the frame rate.
  await page.clock.pauseAt(await page.evaluate(()=>Date.now()+2000));
  await page.emulateMedia({reducedMotion:'no-preference'});
  await expect(bear).not.toHaveAttribute('data-paused','');
  await page.clock.runFor(760);
  expect(await pose('--wave')).toBe(1);
  await page.screenshot({path:evidence+'/bear-wave.png',clip});
  await page.clock.runFor(3200);
  expect(await pose('--rise')).toBe(1);
  expect((await bear.boundingBox())!.x).toBeGreaterThan(initial!.x+7);
  expect(await pose('--turn')).toBe(1);
  await page.screenshot({path:evidence+'/bear-walk.png',clip:{...clip,y:clip.y-34,width:208,height:136}});
  await page.mouse.move(composer!.x+composer!.width*.8,composer!.y+22);
  await expect.poll(()=>pose('--look-x')).toBeGreaterThan(.4);
  await bear.click();
  await expect(bear).toHaveAttribute('data-happy','true');
  await expect(bear.locator('.cub-smile-eye').first()).toHaveCSS('opacity','1');
  await page.emulateMedia({reducedMotion:'reduce'});
  await expect.poll(()=>pose('--rise')).toBe(0);
  await page.clock.runFor(1400);
  await expect(bear).not.toHaveAttribute('data-happy','true');
  await page.setViewportSize({width:390,height:844});
  const narrowBear=await bear.boundingBox();
  const narrowComposer=await page.locator('.creation-stage .ab-initial').boundingBox();
  expect(Math.abs(narrowBear!.y+narrowBear!.height-narrowComposer!.y)).toBeLessThan(2);
  await page.screenshot({path:evidence+'/bear-mobile.png',clip:{x:0,y:0,width:390,height:362}});
  await bear.press('Enter');
  await expect(bear).toHaveAttribute('data-happy','true');
 });
});
test('首页资源分栏、模板直达和独立工具空页',async({page})=>{
 await fixture(page);
 const actor={userId,workspaceId,workspaceName:'受控页面测试空间',role:'admin',environment:'test',mockEnabled:false};
 const skills=['售后政策检索','订单信息提取','工单摘要','多余条目'].map((name,i)=>({
  id:'skill-'+i,name,publishedRevision:i===1?'0':'2',status:i===1?'draft':'published',
 }));
 const mcp=['物流查询','库存服务','客户服务'].map((name,i)=>({
  id:'mcp-'+i,name,sourceType:i===1?'http':'remote_mcp',toolsEnabled:2-i,status:i===2?'modified':'published',
 }));
 const directory=(items:unknown[])=>({items,page:1,pageSize:12,total:items.length,capabilities:{create:true}});
 await page.route('**/api/studio/resource-entry',route=>route.fulfill({json:{actor,skills:directory(skills),mcp:directory(mcp),homes:{items:[]}}}));
 await page.route('**/api/studio/design-documents**',route=>route.fulfill({json:{items:[]}}));
 await page.route('**/api/agent-builder/sessions',route=>route.fulfill({json:{items:[],preference:'auto',models:[{id:'deployment-1',name:'受控测试模型',model:'controlled-model'}]}}));
 await page.goto('/home');
 const nav=page.getByRole('navigation',{name:'工作台页面'});
 await expect(nav.locator('.studio-nav-group > a, .studio-kb-toggle')).toHaveText(menu);
 const lists=page.locator('.studio-home-directories');
 await expect(lists.locator('.studio-resource-row')).toHaveCount(6);
 await expect(lists).toContainText('已启用 0 个工具');
 await expect(page.getByText('精选模板')).toHaveCount(0);
 await mkdir('output/playwright/template-nav',{recursive:true});
 await expect(page.locator('.studio-topbar')).toHaveCSS('border-bottom-width','0px');
 await expect(page.locator('.studio-sidebar-brand')).toHaveCSS('border-bottom-width','0px');
 await expect(page.locator('.studio-global-search')).toHaveCSS('border-width','0px');
 await expect(page.getByText('正在读取创建助手模型…')).toHaveCount(0);
 for(const [width,height] of [[1920,1080],[1440,900],[390,844]]){
  await page.setViewportSize({width,height});
  await lists.scrollIntoViewIfNeeded();
  await expect.poll(()=>lists.evaluate(el=>el.scrollWidth<=el.clientWidth)).toBe(true);
  const [a,b]=await lists.locator('section').evaluateAll(nodes=>nodes.map(el=>el.getBoundingClientRect().top));
  expect(width>820?a===b:b>a).toBe(true);
  await page.screenshot({path:`output/playwright/template-nav/home-${width}.png`,animations:'disabled'});
 }
 await page.getByRole('button',{name:'打开侧边栏'}).click();
 await expect(nav.locator('.studio-nav-group > a, .studio-kb-toggle')).toHaveText(menu);
 await page.screenshot({path:'output/playwright/template-nav/sidebar-mobile.png',animations:'disabled'});
 await page.keyboard.press('Escape');
 await expect(nav).toBeHidden();
 await page.setViewportSize({width:1440,height:700});
 await page.getByRole('button',{name:'打开侧边栏'}).click();
 await expect(nav.getByRole('link',{name:'系统设置'})).toBeInViewport({ratio:1});
 await page.screenshot({path:'output/playwright/template-nav/sidebar-700.png',animations:'disabled'});
 await page.setViewportSize({width:1440,height:900});
 await page.getByRole('button',{name:'从模板创建应用'}).click();
 await expect(page.getByLabel('搜索应用模板')).toBeVisible();
 await nav.getByRole('link',{name:'工具',exact:true}).click();
 await expect(page).toHaveURL(/\/tools$/);
 await page.reload();
 await expect(nav.getByRole('link',{name:'工具',exact:true})).toHaveAttribute('aria-current','page');
 await expect(page.locator('.as-workspace__main')).toBeEmpty();
 await expect(page.locator('.studio-page-viewport')).not.toContainText('正在加载页面');
 await page.screenshot({path:'output/playwright/template-nav/tools.png',animations:'disabled'});
 await page.getByRole('button',{name:'收起侧边栏'}).click();
 await expect(nav.getByRole('link',{name:'工具',exact:true})).toHaveAttribute('aria-current','page');
 await expect(nav.locator('a[aria-current=page] span')).toBeHidden();
 await page.screenshot({path:'output/playwright/template-nav/sidebar-collapsed.png',animations:'disabled'});
});
test('模型广场保留工作台菜单和对话，不进入 Java 验证页',async({page})=>{
 await fixture(page);await page.goto('/playground/chat');
 const navigation=page.getByRole('navigation',{name:'工作台页面'});
 await expect(navigation).toBeVisible();
 await expect(navigation.locator('.studio-nav-group > a, .studio-kb-toggle')).toHaveText(menu);
 await expect(page.getByTestId('chat-input')).toBeVisible();
 await expect(page.getByRole('button',{name:'添加附件',exact:true})).toBeVisible();
 await expect(page.locator('select')).toHaveCount(0);
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
 await mkdir('output/browser/screenshots',{recursive:true});
 await page.screenshot({path:'output/browser/screenshots/workbench-1440.png'});
 await page.getByRole('button',{name:'双模型',exact:true}).click();
 await expect(page.getByRole('button',{name:'模型 A',exact:true})).toBeVisible();
 await expect(page.getByRole('button',{name:'模型 B',exact:true})).toBeVisible();
 await page.getByRole('button',{name:'调试',exact:true}).click();
 await expect(page.getByRole('complementary',{name:'调试',exact:true})).toBeVisible();
 await expect(page.getByRole('tab',{name:'参数',exact:true})).toBeVisible();
 await expect(page.getByRole('complementary',{name:'调试',exact:true}).getByText('温度',{exact:true})).toBeVisible();
 await expect(page.getByTestId('chat-input')).toBeVisible();
 await expect.poll(()=>page.getByRole('complementary',{name:'调试',exact:true}).evaluate(el=>{
  const inner=el.querySelector('.debug-inner')??el;const box=inner.getBoundingClientRect();
  return {settled:!inner.getAnimations().some(a=>a.playState==='running'),inside:box.x>=0&&box.right<=innerWidth+1};
 })).toEqual({settled:true,inside:true});
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
 const panel=page.getByRole('complementary',{name:'调试',exact:true});
 for(const button of await panel.getByRole('button').all())if(await button.isVisible())expect(await button.evaluate(el=>el.getBoundingClientRect().right<=innerWidth+1)).toBe(true);
 await page.screenshot({path:'output/browser/screenshots/dual-model-debug-1440.png'});
 await navigation.getByRole('link',{name:'Agent 操场',exact:true}).click();
 await expect(navigation.getByRole('link',{name:'Agent 操场',exact:true})).toHaveAttribute('aria-current','page');
 await expect(page.locator('.as-app-actions').getByRole('button',{name:'创建应用',exact:true})).toBeVisible();
});
async function checkToolbar(page:Page, selector:string, action:string, file:string) {
 for(const [width,height] of [[1920,1080],[1440,900],[390,844]]){
  await page.setViewportSize({width,height});
  const toolbar=page.locator(selector);
  await expect(toolbar).toBeVisible();
  const search=toolbar.locator('input').first();
  const primary=toolbar.getByRole('button',{name:action,exact:true});
  await expect(primary).toBeVisible();
  const field=await search.boundingBox(), button=await primary.boundingBox();
  expect(button!.x+button!.width).toBeLessThanOrEqual(width);
  expect(await toolbar.evaluate(el=>el.scrollWidth<=el.clientWidth+1)).toBe(true);
  if(width>=1440){
   expect(Math.abs(field!.y+field!.height/2-button!.y-button!.height/2)).toBeLessThanOrEqual(3);
   expect(field!.y).toBeLessThan(90);
  }
  await page.screenshot({path:evidence+'/'+file+'-'+width+'.png',animations:'disabled'});
 }
}

test('模型配置按当前搜索、能力与每页数量请求对应页',async({page})=>{
 const urls:URL[]=[];
 page.on('request',r=>{const url=new URL(r.url());if(url.pathname==='/api/deployments')urls.push(url);});
 await fixture(page);await page.goto('/models');
 const cards=page.locator('.model-card');
 await expect(cards).toHaveCount(12);
 await expect(page.getByRole('navigation',{name:'工作台页面'}).getByRole('link',{name:'模型管理',exact:true})).toHaveAttribute('aria-current','page');
 await checkToolbar(page,'.models-toolbar','新增模型','models');
 await page.setViewportSize({width:1440,height:900});
 const next=page.getByLabel('模型下一页');
 await next.click();
 await expect(cards.first()).toContainText('studio-13');
 await next.click();
 await expect(cards).toHaveCount(2);
 await expect(next).toBeDisabled();
 await page.getByLabel('搜索模型',{exact:true}).fill('studio-26');
 await expect(cards).toHaveCount(1);
 await expect(cards.first()).toContainText('studio-26');
 await expect(page.getByLabel('模型分页')).toContainText('1 / 1');
 await page.getByLabel('搜索模型',{exact:true}).clear();
 await expect(cards).toHaveCount(12);
 const pager=page.getByLabel('模型分页');
 for(const size of [24,48]){
  await page.getByLabel('模型每页数量').click();
  await expect(page.getByRole('option')).toHaveText(['每页 12 项','每页 24 项','每页 48 项']);
  await page.getByRole('option',{name:'每页 '+size+' 项',exact:true}).click();
  await expect(cards).toHaveCount(Math.min(size,26));
  await expect(pager).toContainText('1 / '+Math.ceil(26/size));
  await expect.poll(()=>urls.at(-1)?.searchParams.get('pageSize')).toBe(String(size));
  expect(urls.at(-1)?.searchParams.get('page')).toBe('1');
  await cards.last().scrollIntoViewIfNeeded();
  await expect(pager).toBeInViewport({ratio:0.99});
 }
 await page.locator('.models-toolbar').getByRole('button',{name:'视频'}).click();
 await expect(cards).toHaveCount(1);
 expect(urls.at(-1)?.searchParams.get('capability')).toBe('video');
 expect(await pager.evaluate(el=>Math.abs(window.innerHeight-el.getBoundingClientRect().bottom))).toBeLessThanOrEqual(28);
 expect(urls.every(url=>url.searchParams.has('page')&&url.searchParams.has('pageSize'))).toBe(true);
 await page.getByRole('navigation',{name:'工作台页面'}).getByRole('link',{name:'系统设置',exact:true}).click();
 await expect(page.getByRole('navigation',{name:'设置分类'})).toBeVisible();
 await page.setViewportSize({width:390,height:844});
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
});

test('提示词游标翻页和切换数量时不虚构总数，分页始终贴底',async({page})=>{
 await fixture(page);
 const requests:URLSearchParams[]=[];
 await page.route('**/api/prompt-templates?*',route=>{
  const params=new URL(route.request().url()).searchParams;
  requests.push(params);
  const start=params.get('cursor')==='after-twelve' ? 12 : 0;
  const limit=Number(params.get('limit'));
  const items=Array.from({length:Math.min(13-start,limit)},(_,i)=>({
   id:String(start+i),name:'提示词 '+(start+i+1),description:'测试',category:'测试',
   updatedAt:'2026-12-01T00:00:00Z',supportedOperations:['chat'],variables:[],canEdit:false,
  }));
  return route.fulfill({json:{items,nextCursor:start+limit<13?'after-twelve':null}});
 });
 await page.goto('/prompts');
 const cards=page.locator('.prompt-card');
 const pager=page.getByLabel('提示词分页');
 await expect(cards).toHaveCount(12);
 expect(requests.at(-1)?.get('limit')).toBe('12');
 await page.getByLabel('提示词下一页').click();
 await expect(cards).toHaveCount(1);
 await expect(pager).toContainText('第 2 页');
 await expect(pager).not.toContainText('共');
 expect(requests.at(-1)?.get('cursor')).toBe('after-twelve');
 expect(await pager.evaluate(el=>Math.abs(window.innerHeight-el.getBoundingClientRect().bottom))).toBeLessThanOrEqual(28);
 await page.getByLabel('提示词每页数量').click();
 await page.getByRole('option',{name:'每页 48 项',exact:true}).click();
 await expect(cards).toHaveCount(13);
 expect(requests.at(-1)?.get('cursor')).toBe('');
 expect(requests.at(-1)?.get('limit')).toBe('48');
 await expect(page.getByLabel('提示词上一页')).toBeDisabled();
 await expect(page.getByLabel('提示词下一页')).toBeDisabled();
 await page.setViewportSize({width:390,height:844});
 await cards.last().scrollIntoViewIfNeeded();
 await expect(pager).toBeInViewport({ratio:0.99});
});

test('卡片配置将筛选与四个操作合并到第一行',async({page})=>{
 await fixture(page);await page.goto('/cards');
 await expect(page.getByText('订单详情',{exact:true}).first()).toBeVisible();
 await expect(page.getByRole('heading',{name:'卡片库'})).toHaveCount(0);
 await expect(page.locator('.card-library-actions button')).toHaveCount(4);
 await checkToolbar(page,'.card-library-toolbar','新建卡片','cards');
});

test('Agent 广场去掉顶部冗余说明，保留卡片发布状态',async({page})=>{
 await fixture(page);await page.goto('/explore/agents');
 await expect(page.getByText('业务数据分析助手',{exact:true})).toBeVisible();
 await expect(page.locator('.studio-agent-gallery .studio-content-toolbar')).not.toContainText(/进入操场|已发布|当前账户可用/);
 await expect(page.getByText('已发布',{exact:true})).toHaveCount(1);
 await page.screenshot({path:evidence+'/gallery.png',animations:'disabled'});
});

test('服务异常隐藏内部状态，保持查询条件并单次刷新恢复',async({page})=>{
 await fixture(page);
 let release!:()=>void;
 const waitForRetry=new Promise<void>(resolve=>{release=resolve;});
 const queries:string[]=[];
 await page.route('**/api/studio/experiences?*',async route=>{
  const url=new URL(route.request().url());queries.push(url.search);
  if(queries.length===1)return route.fulfill({status:400,json:{code:'INVALID_EXPERIENCE_QUERY',message:'操作未完成（INVALID_EXPERIENCE_QUERY）'}});
  await waitForRetry;
  return route.fulfill({json:{items:[],page:1,pageSize:12,total:0,capabilities:{create:true}}});
 });
 await page.setViewportSize({width:1440,height:900});
 await page.goto('/experience?status=published');
 const alert=page.locator('.ex-list [role=alert]');
 await expect(alert).toHaveText('服务暂时不可用，请稍后再试～');
 await expect(page.locator('body')).not.toContainText(/INVALID_EXPERIENCE_QUERY|操作未完成|400/);
 const button=page.getByRole('button',{name:'重新加载',exact:true});
 await expect(button).toBeEnabled();
 await page.screenshot({path:evidence+'/error-1440.png',animations:'disabled'});
 await page.setViewportSize({width:390,height:844});
 await page.screenshot({path:evidence+'/error-390.png',animations:'disabled'});
 await button.click();
 await expect(button).toBeDisabled();
 await expect(button).toHaveAttribute('aria-busy','true');
 await expect(button.locator('svg')).toHaveCSS('animation-name','studio-refresh-turn');
 await page.emulateMedia({reducedMotion:'reduce'});
 await expect(button.locator('svg')).toHaveCSS('animation-name','none');
 release();
 await expect(alert).toHaveCount(0);
 await expect(page.getByLabel('刷新体验列表')).toHaveCount(0);
 await expect(page.getByLabel('体验发布状态')).toHaveText('已发布');
 expect(queries).toHaveLength(2);
 expect(queries[1]).toBe(queries[0]);
});
test('未接入账户接口时明确失败，不伪造登录；Java 验证入口独立',async({page,request})=>{
 const response=await request.get('/api/auth/me');expect(response.status()).toBe(503);
 expect((await response.json()).code).toBe('PLATFORM_API_UNAVAILABLE');
 await page.goto('/');await expect(page.getByText('服务暂时不可用，请稍后再试～',{exact:true})).toBeVisible();
 await page.route('**/v2/agents',route=>route.fulfill({json:[]}));
 await page.goto('/java.html');await expect(page.getByRole('button',{name:'新建 Agent',exact:true})).toBeVisible();
 await expect(page.getByRole('navigation',{name:'工作台页面'})).toHaveCount(0);
});

test('资源页面不加载无关的 Agent 列表或运行记录',async({page})=>{
 const requests:string[]=[];page.on('request',r=>{if(r.url().includes('/api/'))requests.push(new URL(r.url()).pathname);});
 await fixture(page);await page.goto('/models');await expect(page.locator('.model-card')).toHaveCount(12);
 await page.getByRole('navigation',{name:'工作台页面'}).getByRole('link',{name:'MCP 管理',exact:true}).click();
 await expect(page.getByRole('button',{name:'新建 MCP',exact:true})).toBeVisible();
 expect(requests.some(path=>path==='/api/agent-applications'||path.includes('/runs'))).toBe(false);
});
