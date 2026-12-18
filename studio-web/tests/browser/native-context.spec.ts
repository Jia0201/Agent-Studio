import { expect, test, type Page } from '@playwright/test';
import type { AgentDraftDefinition, CreateAgentApplication } from '@agent-studio/contracts/legacy/agent/applications';
import { appId, modelId, uiFixture } from './ui-fixtures';

async function setup(page: Page) {
  await uiFixture(page);
  await page.route('**/agent-runtime/api/v1/runtimes', route => route.fulfill({json:{
    activeRuntime:'agentscope', startupDefaultRuntime:'agentscope', sessionIsolation:'execution', bindings:{},
    runtimes:[['agentscope','AgentScope'],['pi','Pi'],['google-adk','Google ADK']]
      .map(([id, displayName]) => ({id, displayName, enabled:true, available:true})),
  }}));
}

test('开发服务允许契约更新，创建和编排可加载同一个提示词上限', async ({page}) => {
  await setup(page);
  const errors: string[] = [];
  page.on('pageerror', error => errors.push(error.message));
  let cacheControl: string | undefined;
  page.on('response', response => {
    if (new URL(response.url()).pathname.endsWith('/legacy/agent/applications.ts')) {
      cacheControl = response.headers()['cache-control'];
    }
  });
  await page.goto('/agents/new');
  await expect(page.locator('#agent-instructions')).toHaveAttribute('maxlength', '32768');
  expect(cacheControl).toBe('no-cache');
  await page.goto('/agents/members?application=' + appId);
  await expect(page.locator('#member-prompt')).toHaveAttribute('maxlength', '32768');
  expect(errors).toEqual([]);
});

async function capture(page: Page, name: string) {
  await page.evaluate(()=>document.fonts.ready);
  await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth - innerWidth)).toBeLessThanOrEqual(1);
  if (process.env.STUDIO_CREATE_SCREENSHOTS) await page.screenshot({
    path:'output/native-context-1216/'+name+'.png', animations:'disabled',
  });
}

for (const [width,height] of [[1920,1080],[1440,900],[390,844]]) {
  test('创建页仅传所选底座的压缩设置，刷新后可在编排中修改 '+width, async ({page})=>{
    await page.setViewportSize({width,height});
    await setup(page);
    let posted: CreateAgentApplication | undefined;
    let definition: AgentDraftDefinition;
    let revision = 1;
    const detail = () => ({
      application:{id:appId,name:'订单助手',kind:'single',source:'native',status:'draft',currentDraftRevision:revision},
      draft:{applicationId:appId,revision,definition},
    });
    await page.route('**/api/agent-applications', route=>{
      if (route.request().method() !== 'POST') return route.fallback();
      posted = route.request().postDataJSON();
      const {members,resources,...execution} = posted!.execution!;
      definition = {kind:'single',templateKey:'single',runtime:posted!.runtime,execution,members:[{
        key:'main',name:'订单助手',role:'客服',systemPrompt:'',deploymentId:modelId,skillVersionIds:[],mcpConnectionIds:[],
      }]};
      return route.fulfill({status:201,json:detail()});
    });
    await page.route('**/api/agent-applications/'+appId, route=>route.fulfill({json:detail()}));
    await page.route('**/api/agent-applications/'+appId+'/draft',route=>{
      definition = route.request().postDataJSON().definition;
      revision++;
      return route.fulfill({json:detail()});
    });
    await page.goto('/agents/new');
    await page.getByRole('textbox',{name:/^名称/}).fill('订单助手');
    await page.getByText('进阶配置',{exact:true}).click();
    const select = async (name:string) => {
      await page.getByRole('button',{name:'执行底座',exact:true}).click();
      await page.getByRole('option',{name:name === 'Pi' ? /^Pi(?: Agent)?$/ : name,exact:true}).click({timeout:8000});
    };
    const create = page.getByRole('button',{name:'创建智能体',exact:true});
    const field = (name:string) => page.getByRole('spinbutton',{name,exact:true});
    await expect(field('触发消息数')).toHaveValue('50');
    await field('触发消息数').fill('21');
    await field('Token 上限').fill('0');
    await expect(field('触发消息数')).toHaveCount(0);
    await expect(create).toBeDisabled();
    await field('Token 上限').fill('');
    await expect(field('触发消息数')).toHaveValue('21');
    await select('Pi');
    await expect(field('触发消息数')).toHaveCount(0);
    await expect(page.getByRole('radio',{name:'AI Teams'})).toBeDisabled();
    await field('预留 Token').fill('65535');
    await expect(create).toBeDisabled();
    await field('预留 Token').fill('0');
    await expect(create).toBeEnabled();
    await select('Google ADK');
    await expect(field('预留 Token')).toHaveCount(0);
    await field('重叠轮数').fill('8');
    await expect(create).toBeDisabled();
    await field('重叠轮数').fill('2');
    await page.locator('.exe-context').evaluate(node=>node.scrollIntoView({block:'center'}));
    await capture(page,'create-adk-'+width);
    await create.click();
    await expect.poll(()=>posted?.runtime).toBe('google-adk');
    expect(posted?.execution).toMatchObject({adkCompaction:{compactionInterval:8,overlapSize:2}});
    expect(posted?.execution).not.toHaveProperty('piCompaction');
    expect(posted?.execution).not.toHaveProperty('harnessCompaction');
    await page.goto('/agents/members?application='+appId);
    const advanced = page.getByRole('button',{name:'高级设置',exact:true});
    await advanced.click();
    await expect(field('重叠轮数')).toHaveValue('2');
    await select('Pi');
    await field('保留最近消息 Token').fill('12000');
    await capture(page,'member-pi-'+width);
    await page.locator('.as-header').getByRole('button',{name:'保存',exact:true}).click();
    await expect.poll(()=>revision).toBe(2);
    expect(definition!.execution).toMatchObject({piCompaction:{reserveTokens:16384,keepRecentTokens:12000}});
    expect(definition!.execution).not.toHaveProperty('adkCompaction');
  });
}
