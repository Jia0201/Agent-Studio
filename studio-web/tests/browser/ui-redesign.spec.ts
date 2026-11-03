import {test,expect,type Page} from '@playwright/test';
import {mkdir} from 'node:fs/promises';
import {uiFixture,appId,homeId,longName} from './ui-fixtures';
// Controlled data validates UI states, not vendor execution or production deployment.
const output='output/ui-redesign/screenshots';
async function shot(page:Page,name:string){await expect.poll(()=>page.locator('.workarea,.debug-inner').evaluateAll(nodes=>nodes.flatMap(node=>node.getAnimations()).filter(a=>a.playState==='running').length)).toBe(0);await mkdir(output,{recursive:true});await page.screenshot({path:`${output}/${name}-1920.png`});}
const toolbar=(page:Page)=>page.locator('.as-header');
async function openPreview(page:Page){await page.goto('/#/agents');await page.locator('.as-app-card').click();await expect(page).toHaveURL(/agents\/overview/);await expect(toolbar(page).getByRole('button',{name:'编排',exact:true})).toBeVisible();await expect(page.getByText('只读预览',{exact:true})).toHaveCount(0);}
test('模型工具栏同排、双模型独立与固定操作不重复',async({page})=>{
 await uiFixture(page);await page.goto('/#/playground/chat');
 const bar=page.getByTestId('chat-topbar');await expect(bar).toBeVisible();
 expect(await page.locator('.chat-topbar').count()).toBe(1);
 const tags=page.getByRole('navigation',{name:'模型实验类型'}),mode=page.getByRole('button',{name:'双模型',exact:true}),action=bar.getByRole('button',{name:'调试',exact:true});
 const a=await tags.boundingBox(),b=await mode.boundingBox(),c=await action.boundingBox();expect(Math.abs(a!.y-b!.y)).toBeLessThan(15);expect(Math.abs(b!.y-c!.y)).toBeLessThan(15);
 await shot(page,'model-single-long-name');await mode.click();await expect(page.getByRole('button',{name:'模型 B',exact:true})).toBeVisible();await shot(page,'model-dual');
 await action.click();await expect(page.getByRole('complementary',{name:'调试',exact:true})).toBeVisible();await expect(page.getByTestId('chat-input')).toBeVisible();await shot(page,'model-debug-open');
 const panel=page.getByRole('complementary',{name:'调试',exact:true});await expect.poll(()=>panel.evaluate(el=>el.getBoundingClientRect().right<=innerWidth+1)).toBe(true);
 await page.getByTestId('chat-input').fill('尚未发送的输入');await bar.getByRole('button',{name:'新对话',exact:true}).click();await expect(page.getByRole('dialog')).toContainText('新建对话');await page.getByRole('button',{name:'取消',exact:true}).click();await expect(page.getByTestId('chat-input')).toHaveValue('尚未发送的输入');
 await page.getByRole('navigation',{name:'模型实验类型'}).getByRole('button',{name:'图像',exact:true}).click();await expect(page.getByRole('button',{name:'双模型',exact:true})).toHaveCount(0);
});
test('Agent 默认只读预览、长名称和版本抽屉',async({page})=>{
 await uiFixture(page);await openPreview(page);await expect(page.getByLabel('成员名称',{exact:true})).toHaveCount(0);await expect(page.locator('.as-tabs')).toHaveCount(0);await expect(toolbar(page).getByRole('button',{name:'运行记录',exact:true})).toBeVisible();await shot(page,'agent-preview');
 await toolbar(page).getByRole('button',{name:'运行记录',exact:true}).click();await expect(page.getByRole('dialog')).toBeVisible();await shot(page,'agent-preview-runs');await page.getByRole('button',{name:'关闭运行记录'}).click();await expect(page).toHaveURL(/agents\/overview/);
 await toolbar(page).getByRole('button',{name:'版本',exact:true}).click();await expect(page.getByRole('dialog')).toContainText('正式版本');const box=await page.getByRole('dialog').boundingBox();expect(Math.abs(box!.x+box!.width/2-960)).toBeLessThan(2);expect(Math.abs(box!.y+box!.height/2-540)).toBeLessThan(2);await shot(page,'versions-published');await page.getByRole('button',{name:'关闭版本'}).click();
 const name=page.locator('.as-header h1 .name-text');await name.focus();await expect(page.getByRole('tooltip')).toHaveText(longName);await page.keyboard.press('Escape');
});
test('编排直接进入成员配置主页面，基础配置优先且保存保留输入',async({page})=>{
 const control=await uiFixture(page);await openPreview(page);
 const views=page.getByRole('group',{name:'预览视图'});await expect(views).toBeVisible();await expect(toolbar(page).getByRole('button',{name:'关系画布',exact:true})).toHaveCount(0);
 await page.getByRole('button',{name:'放大画布'}).click();await views.getByRole('button',{name:'成员列表',exact:true}).click();await shot(page,'agent-preview-member-list');await views.getByRole('button',{name:'关系画布',exact:true}).click();
 await toolbar(page).getByRole('button',{name:'编排',exact:true}).click();await expect(page).toHaveURL(/agents\/members/);await expect(page.locator('.as-member-config--page')).toBeVisible();await expect(page.locator('.as-editing-layout')).toBeHidden();await expect(page.locator('.as-member-drawer')).toHaveCount(0);
 await expect(toolbar(page).getByRole('button',{name:'运行记录',exact:true})).toHaveCount(0);await expect(page.getByRole('button',{name:'JSON 配置',exact:true})).toHaveCount(0);await expect(page.getByText('测试对比',{exact:true})).toHaveCount(0);await expect(page.getByLabel('最大轮次',{exact:true})).toHaveCount(0);
 await page.getByLabel('成员名称',{exact:true}).fill('主智能体改名');await expect(page.getByText('未保存',{exact:true})).toBeVisible();await shot(page,'agent-member-page-unsaved');
 await page.locator('.as-member-list button').filter({hasText:'客户服务智能体'}).click();await expect(page.getByLabel('系统提示词',{exact:true})).toHaveValue('回答售后政策问题。');await page.locator('.as-member-list button').filter({hasText:'主智能体改名'}).click();await expect(page.getByLabel('成员名称',{exact:true})).toHaveValue('主智能体改名');
 await page.getByText('上下文与运行限制',{exact:true}).click();await expect(page.getByLabel('最大轮次',{exact:true})).toBeVisible();await shot(page,'agent-member-advanced');await page.getByText('上下文与运行限制',{exact:true}).click();
 control.failSave=true;await toolbar(page).getByRole('button',{name:'保存',exact:true}).click();await expect(page.locator('.as-route-warning')).toContainText('配置保存失败');await expect(page.getByLabel('成员名称',{exact:true})).toHaveValue('主智能体改名');await shot(page,'agent-member-save-failed');
 control.failSave=false;await toolbar(page).getByRole('button',{name:'保存',exact:true}).click();await expect(page.getByRole('status').filter({hasText:'已保存'})).toBeVisible();await expect(page).toHaveURL(/agents\/members/);await expect(page.getByLabel('成员名称',{exact:true})).toHaveValue('主智能体改名');expect((control.savedBodies.at(-1) as any).definition.members[0].memoryResourceIds).toEqual(['99999999-9999-4999-8999-999999999999']);
 await toolbar(page).getByRole('button',{name:'返回',exact:true}).click();await expect(page.getByRole('button',{name:'重置画布缩放'})).toHaveText('110%');await toolbar(page).getByRole('button',{name:'编排',exact:true}).click();
 await page.getByLabel('成员名称',{exact:true}).fill('调试前未保存');await toolbar(page).getByRole('button',{name:'调试',exact:true}).click();await expect(page.getByRole('dialog')).toContainText('保存修改后调试');await page.getByRole('button',{name:'取消',exact:true}).click();await expect(page.getByLabel('成员名称',{exact:true})).toHaveValue('调试前未保存');await toolbar(page).getByRole('button',{name:'调试',exact:true}).click();await page.getByRole('button',{name:'保存并调试',exact:true}).click();await expect(page).toHaveURL(/agents\/debug/);await expect(page.getByRole('textbox',{name:'给 Agent 发送消息'})).toBeVisible();await shot(page,'agent-debug-empty');
});
for(const status of ['running','succeeded','failed'])test(`网页调试 ${status} 保留真实状态反馈和继续发送`,async({page})=>{
 const control=await uiFixture(page);control.status=status;await page.goto(`/#/agents/overview?application=${appId}`);await toolbar(page).getByRole('button',{name:'调试',exact:true}).click();await page.getByRole('textbox',{name:'给 Agent 发送消息'}).fill('查询订单');await page.getByRole('button',{name:'发送消息',exact:true}).click();
 if(status==='running')await expect(page.getByRole('button',{name:'请求取消运行'})).toBeVisible();else if(status==='succeeded')await expect(page.getByText('已完成本次查询。',{exact:true})).toBeVisible();else{await expect(page.getByText('受控接口返回错误，请修改输入后继续。',{exact:true})).toBeVisible();await page.getByRole('textbox',{name:'给 Agent 发送消息'}).fill('继续查询');await expect(page.getByRole('button',{name:'发送消息',exact:true})).toBeEnabled();}await shot(page,'agent-debug-'+status);
});
test('观测中心四标签保持同一外壳和各自筛选，运行进入 Debug',async({page})=>{
 await uiFixture(page);await page.goto('/#/observability');const nav=page.getByRole('navigation',{name:'工作台页面'}),tabs=page.getByRole('tablist',{name:'观测中心标签'});await expect(tabs).toBeVisible();await page.getByRole('textbox',{name:'搜索运行'}).fill('查询订单');await shot(page,'observation-agents');await page.getByRole('button',{name:'链路',exact:true}).click();await expect(tabs.getByRole('tab',{name:'Debug',exact:true})).toHaveAttribute('aria-selected','true');await expect(page.getByRole('region',{name:'调用记录',exact:true}).getByText('入口 Agent',{exact:true})).toBeVisible();await expect(nav.getByRole('link',{name:'观测中心',exact:true})).toHaveAttribute('aria-current','page');await shot(page,'observation-debug');
 await tabs.getByRole('tab',{name:'Agent 运行',exact:true}).click();await expect(page.getByRole('textbox',{name:'搜索运行'})).toHaveValue('查询订单');
 await tabs.getByRole('tab',{name:'模型记录',exact:true}).click();await page.getByRole('textbox',{name:'搜索记录'}).fill('回归');await shot(page,'observation-model-records');await tabs.getByRole('tab',{name:'模型统计',exact:true}).click();await expect(page.locator('.metric-label').getByText('总 Token',{exact:true})).toBeVisible();await shot(page,'observation-model-statistics');await tabs.getByRole('tab',{name:'模型记录',exact:true}).click();await expect(page.getByRole('textbox',{name:'搜索记录'})).toHaveValue('回归');await page.reload();await expect(tabs.getByRole('tab',{name:'模型记录',exact:true})).toHaveAttribute('aria-selected','true');await expect(page.getByRole('textbox',{name:'搜索记录'})).toHaveValue('回归');
});
test('记忆管理入口移除，旧地址明确提示',async({page})=>{
 await uiFixture(page);await page.goto('/#/memory');await expect(page.getByText('该功能暂未开放',{exact:true})).toBeVisible();await expect(page.getByRole('navigation',{name:'工作台页面'}).getByRole('link',{name:'记忆',exact:true})).toHaveCount(0);await page.getByRole('button',{name:'搜索 Agent、页面、资源',exact:true}).click();await page.getByRole('dialog').getByRole('textbox').fill('记忆');await expect(page.getByRole('dialog').getByRole('button',{name:'记忆',exact:true})).toHaveCount(0);
});
test('H5 手机预览通过 iframe、精确来源握手和一次性票据展示首页聊天卡片',async({page})=>{
 const control=await uiFixture(page);control.h5Delay=1200;await page.goto(`/#/experience?home=${homeId}&application=${appId}`);await expect(page.locator('iframe[title="实际 H5 Chatbot"]')).toBeVisible();await expect(page.getByText('正在加载 H5',{exact:true})).toBeVisible();await shot(page,'h5-loading');
 await expect(page.locator('.h5-connection')).toHaveCount(0);const h5=page.frameLocator('iframe[title="实际 H5 Chatbot"]');await expect(h5.getByText('受控 H5 首页')).toBeVisible();expect(control.ticketCount).toBe(1);await shot(page,'h5-home');await h5.getByRole('button',{name:'开始聊天'}).click();await shot(page,'h5-chat');await h5.getByRole('button',{name:'发送',exact:true}).click();await expect(h5.getByText('订单状态卡片 · 配送中')).toBeVisible();await shot(page,'h5-card');
 expect(page.url()).not.toContain('ticket');expect(await page.locator('iframe').getAttribute('src')).not.toContain('ticket');expect(await page.locator('.h5-device-screen').evaluate(el=>Math.round(el.getBoundingClientRect().width))).toBe(393);
});
test('H5 连接失败在手机区域内显示，不回退模拟聊天',async({page})=>{
 const control=await uiFixture(page);control.bootstrapFailure=true;await page.goto(`/#/experience?home=${homeId}`);await expect(page.getByText('连接失败',{exact:true})).toBeVisible();await expect(page.getByRole('button',{name:'重新连接'})).toBeVisible();await shot(page,'h5-connection-failed');
});
