import {test,expect,type Page} from '@playwright/test';
import {mkdir} from 'node:fs/promises';

// Browser fixtures only: no database, live vendor or authenticated integration claim.
const workspaceId='22222222-2222-4222-8222-222222222222',userId='44444444-4444-4444-8444-444444444444';
const menu=['首页','Agent 广场','模型广场','智能体验','Agent 操场','模板中心','AI 对话首页','卡片配置','Skills','MCP 管理','提示词模板','模型管理','知识服务','观测中心','租户与空间','系统设置'];
async function fixture(page:Page){
 await page.route('**/api/**',route=>{
  const path=new URL(route.request().url()).pathname.replace('/api','');
  const json=(value:unknown)=>route.fulfill({json:value});
  if(path==='/auth/me')return json({userId,workspaceId,workspaceName:'受控页面测试空间',role:'admin',environment:'test',mockEnabled:true});
  if(path==='/me')return json({id:userId,displayName:'受控页面测试用户',phone:'13800000000',avatar:null,role:'admin',workspace:{id:workspaceId,name:'受控页面测试空间'}});
  if(path==='/me/contexts')return json({platformAdmin:false,currentWorkspaceId:workspaceId,items:[{workspaceId,workspaceName:'受控页面测试空间',workspaceRole:'admin',tenantId:'33333333-3333-4333-8333-333333333333',tenantName:'受控租户',tenantRole:'admin',legacyUnassigned:false}]});
  if(path==='/providers')return json([{id:'provider-1',name:'受控测试厂商',protocol:'openai',baseUrl:'http://127.0.0.1:18107/v1'}]);
  if(path==='/credentials')return json([{id:'credential-1',providerId:'provider-1',alias:'受控凭据',mask:'****',enabled:true,revoked:false}]);
  if(path==='/deployments')return json([{id:'deployment-1',name:'受控测试模型',providerId:'provider-1',credentialId:'credential-1',version:1,config:{name:'受控测试模型',model:'controlled-model',providerId:'provider-1',credentialId:'credential-1',capabilities:{operations:['chat'],parameters:[],streaming:true},parameters:{}}}]);
  if(path==='/deployments/deployment-1/parameter-settings')return json({deploymentId:'deployment-1',operation:'chat',definitions:[{key:'temperature',label:'温度',support:'supported',type:'number',min:0,max:2,step:0.1,platformDefaultMode:'provider-default',advanced:false}],personalDefaults:{},resolvedParameters:{},omittedParameters:['temperature'],parameterDefinitionVersion:1});
  if(['/runs','/conversations','/experiments'].includes(path))return json([]);
  if(path==='/studio/overview' && new URL(route.request().url()).searchParams.get('section')==='totals')return json({applications:{total:0,draft:0,published:0},cards:{total:0,published:0}});
  if(path==='/studio/overview')return json({counts:{applications:0,skills:0,mcp:0,runs:0},recentRuns:[],applications:[],resources:[]});
  if(path==='/agent-applications')return json({items:[],nextCursor:null});
  if(path==='/agent-model-options')return json({items:[]});
  if(path==='/agent-resources')return json({items:[]});
  return route.fulfill({status:404,json:{code:'UI_FIXTURE_UNHANDLED',message:'未提供页面测试数据：'+path}});
 });
}
test('默认入口保留本轮 16 项菜单和模型对话，不进入 Java 验证页',async({page})=>{
 await fixture(page);await page.goto('/#chat');
 const navigation=page.getByRole('navigation',{name:'工作台页面'});
 await expect(navigation).toBeVisible();
 expect(await navigation.getByRole('link').allTextContents()).toEqual(menu);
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
test('模型配置与系统设置仍使用原页面，窄屏无横向溢出',async({page})=>{
 await fixture(page);await page.goto('/#models');
 await expect(page.getByRole('navigation',{name:'工作台页面'}).getByRole('link',{name:'模型管理',exact:true})).toHaveAttribute('aria-current','page');
 await expect(page.getByText('受控测试厂商',{exact:true}).first()).toBeVisible();
 await page.screenshot({path:'output/browser/screenshots/models-1440.png'});
 await page.getByRole('navigation',{name:'工作台页面'}).getByRole('link',{name:'系统设置',exact:true}).click();
 await expect(page.getByText('个人资料',{exact:true})).toBeVisible();
 await page.screenshot({path:'output/browser/screenshots/settings-1440.png'});
 await page.setViewportSize({width:390,height:844});
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
 await page.screenshot({path:'output/browser/screenshots/settings-390.png'});
});
test('未接入账户接口时明确失败，不伪造登录；Java 验证入口独立',async({page,request})=>{
 const response=await request.get('/api/auth/me');expect(response.status()).toBe(503);
 expect((await response.json()).code).toBe('PLATFORM_API_UNAVAILABLE');
 await page.goto('/');await expect(page.getByText('服务暂不可用，请稍后重试。',{exact:true})).toBeVisible();
 await page.route('**/v2/agents',route=>route.fulfill({json:[]}));
 await page.goto('/java.html');await expect(page.getByRole('button',{name:'新建 Agent',exact:true})).toBeVisible();
 await expect(page.getByRole('navigation',{name:'工作台页面'})).toHaveCount(0);
});

test('资源页面不加载无关的 Agent 列表或运行记录',async({page})=>{
 const requests:string[]=[];page.on('request',r=>{if(r.url().includes('/api/'))requests.push(new URL(r.url()).pathname);});
 await fixture(page);await page.goto('/#models');await expect(page.getByText('受控测试厂商',{exact:true}).first()).toBeVisible();
 await page.getByRole('navigation',{name:'工作台页面'}).getByRole('link',{name:'MCP 管理',exact:true}).click();
 await expect(page.getByRole('button',{name:'新建MCP',exact:true})).toBeVisible();
 expect(requests.some(path=>path==='/api/agent-applications'||path.includes('/runs'))).toBe(false);
});
