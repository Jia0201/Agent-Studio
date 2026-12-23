import { expect, test } from '@playwright/test';
import { uiFixture } from './ui-fixtures';

test('操场只读取当前页，下一页、上一页和每页数量会更新卡片', async ({page}) => {
  await uiFixture(page);
  const reads:string[]=[];
  await page.route('**/api/agent-applications?*',route=>{
    const params = new URL(route.request().url()).searchParams;
    const page = Number(params.get('page')), pageSize = Number(params.get('pageSize'));
    reads.push(page+'/'+pageSize);
    const start = (page-1)*pageSize;
    const items = Array.from({length:Math.min(pageSize,25-start)},(_,i)=>({
      id:'app-'+(start+i),name:'测试助手 '+(start+i+1),goal:'示例',status:'draft',source:'native',
      memberCount:1,updatedAt:'2026-12-20T00:00:00Z',
    }));
    return route.fulfill({json:{page,pageSize,items,total:25,nextCursor:null}});
  });
  await page.goto('/agents');
  const pager=page.getByLabel('Agent 操场分页');
  const cards=page.locator('.as-app-card');
  await expect(pager).toContainText('1 / 3');
  await expect(cards).toHaveCount(12);
  await pager.getByLabel('Agent 操场下一页').click();
  await expect(cards.first()).toContainText('测试助手 13');
  await pager.getByLabel('Agent 操场下一页').click();
  await expect(cards).toHaveCount(1);
  await expect(cards.first()).toContainText('测试助手 25');
  await expect(pager.getByLabel('Agent 操场下一页')).toBeDisabled();
  await pager.getByLabel('Agent 操场上一页').click();
  await expect(pager).toContainText('2 / 3');
  await pager.getByLabel('Agent 操场每页数量').click();
  await page.getByRole('option',{name:'每页 24 项'}).click();
  await expect(pager).toContainText('1 / 2');
  await expect(cards).toHaveCount(24);
  await expect(pager).toBeInViewport();
  expect(reads).toEqual(['1/12','2/12','3/12','2/12','1/24']);
});

test('操场创建时业务目标随应用提交，切换成员复用底座目录',async({page})=>{
  await uiFixture(page);
  let reads=0;
  await page.route('**/agent-runtime/api/v1/runtimes',route=>{
    reads++;
    return route.fulfill({json:{activeRuntime:'agentscope',startupDefaultRuntime:'agentscope',
      sessionIsolation:'execution',enabledRuntimes:['agentscope'],bindings:{},
      runtimes:[{id:'agentscope',displayName:'AgentScope Java',enabled:true,available:true}]}});
  });
  await page.goto('/agents/new');
  await expect(page.getByLabel('执行底座',{exact:true})).toHaveText('AgentScope Java');
  expect(reads).toBe(1);
  const goal=page.getByLabel('业务目标（可选）');
  await expect(goal).toHaveAttribute('maxlength','500');
  await goal.fill('回答订单进度问题');
  await page.locator('#member-name').fill('订单助手');
  if (process.env.UI_SCREENSHOT_DIR) await page.screenshot({path:process.env.UI_SCREENSHOT_DIR+'/create-goal.png'});
  await page.locator('.as-member-list').getByLabel('添加成员').click();
  await page.locator('#member-name').fill('核对员');
  await page.locator('.as-member-list').getByText('订单助手').click();
  await expect(goal).toHaveValue('回答订单进度问题');
  await expect(page.getByLabel('执行底座',{exact:true})).toHaveText('AgentScope Java');
  expect(reads).toBe(1);
  const sent=page.waitForRequest(request=>request.method()==='POST' && request.url().endsWith('/api/agent-applications'));
  await page.getByRole('button',{name:'创建智能体',exact:true}).click();
  expect((await sent).postDataJSON()).toMatchObject({goal:'回答订单进度问题',definition:{kind:'multi'}});
});
