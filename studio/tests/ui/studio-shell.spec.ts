import { test, expect, type Page } from '@playwright/test';
import { mkdir, readFile } from 'node:fs/promises';
import type { DesignDocument, ResultCard } from '../../packages/contracts/agent/design-documents';
import type { SandboxPackageInput } from '../../packages/contracts/agent/sandbox';
import { validateSandboxPackage } from '../../packages/domain/agent-sandbox';
import { buildSkillPackage } from '../../apps/web/src/features/studio/skillPackage';
import { mobileHomeFixture } from './mobile-home-fixture';
import { parameterDefinitionSchema, type ParameterSettings } from '../../packages/contracts';
import { resolveParameterSettings } from '../../packages/domain/parameter-settings';
import { serializeChatParameters } from '../../packages/model-executor';

// 仅证明新 UI 的合同、导航和交互，不代表数据库、AgentScope 或 Live 厂商通过。
const appId='11111111-1111-4111-8111-111111111111',workspaceId='22222222-2222-4222-8222-222222222222',tenantId='33333333-3333-4333-8333-333333333333',userId='44444444-4444-4444-8444-444444444444';
async function fixture(page:Page){
  const writes:{path:string;body:Record<string,unknown>;headers:Record<string,string>}[]=[];
  let contextId=workspaceId;
  const secondWorkspaceId='66666666-6666-4666-8666-666666666666';
  type Card={id:string;revision:number;versionId:string;publishedVersionId:string|null;document:ResultCard;createdAt:string};
  const cards:Card[]=[],cardVersions=new Map<string,Card[]>();
  const templates:{id:string;versionId:string;revision:number;document:Extract<DesignDocument,{kind:'application_template'}>}[]=[];
  const skillPackages:(SandboxPackageInput&{id:string;versionId:string;revision:number;contentHash:string})[]=[];
  const policyId='99999999-9999-4999-8999-999999999999';
  const versionId=(revision:number)=>`77777777-7777-4777-8777-${String(revision).padStart(12,'0')}`;
  let draft={application:{id:appId,name:'受控测试应用',goal:'测试界面合同',kind:'single',templateKey:'single',source:'native',status:'draft',memberCount:1,currentDraftRevision:1,latestVersion:null,createdAt:'2026-09-27T00:00:00Z',updatedAt:'2026-09-27T00:00:00Z'},draft:{applicationId:appId,revision:1,schemaVersion:'agent-contract/0.1.0',definition:{kind:'single',templateKey:'single',members:[{key:'main',name:'主 Agent',role:'执行成员',systemPrompt:'',deploymentId:null,skillVersionIds:[],mcpConnectionIds:[]}]},definitionHash:'fixture',updatedAt:'2026-09-27T00:00:00Z'}};
  await page.route('**/api/**',async route=>{
    const request=route.request(),path=new URL(request.url()).pathname.replace('/api',''),method=request.method();
    const json=async(value:unknown,status=200)=>route.fulfill({status,contentType:'application/json',body:JSON.stringify(value)});
    if(method!=='GET'){const body=request.postDataJSON() as Record<string,unknown>;writes.push({path,body,headers:request.headers()});
      if(path==='/me/context'){contextId=String(body.workspaceId);return json({context:{workspaceId:contextId},resetClientState:true});}
      if(path==='/agent-skill-packages'){const payload=validateSandboxPackage(body as SandboxPackageInput).input;const item={...payload,id:`aaaaaaaa-aaaa-4aaa-8aaa-${String(skillPackages.length+1).padStart(12,'0')}`,versionId:`bbbbbbbb-bbbb-4bbb-8bbb-${String(skillPackages.length+1).padStart(12,'0')}`,revision:1,contentHash:payload.packageHash};skillPackages.unshift(item);return json({id:item.id,versionId:item.versionId,packageHash:item.packageHash,status:'ready'},201);}
      if(path==='/studio/design-documents'&&body.kind==='application_template'){const item={id:'88888888-8888-4888-8888-888888888888',versionId:versionId(1),revision:1,document:body as Extract<DesignDocument,{kind:'application_template'}>};templates.unshift(item);return json(item,201);}
      if(path.endsWith('/use-template')){draft={...draft,application:{...draft.application,name:String(body.name)}};return json({applicationId:appId});}
      if(path==='/studio/design-documents'){const card:Card={id:`55555555-5555-4555-8555-${String(cards.length+1).padStart(12,'0')}`,revision:1,versionId:versionId(1),publishedVersionId:null,document:body as ResultCard,createdAt:'2026-09-27T00:00:00Z'};cards.unshift(card);cardVersions.set(card.id,[card]);return json(card,201);}
      if(path.startsWith('/studio/design-documents/')){const card=cards.find(item=>path.includes(item.id));if(!card)return json({message:'卡片不存在'},404);const next:Card={...card,revision:card.revision+1,versionId:versionId(card.revision+1),...(path.endsWith('/publish')?{publishedVersionId:String(body.versionId)}:{document:body as ResultCard})};cards.splice(cards.indexOf(card),1,next);cardVersions.set(card.id,[next,...cardVersions.get(card.id)!]);return json(next);}
      if(path==='/agent-applications'){draft={...draft,application:{...draft.application,name:String(body.name),goal:String(body.goal)}};return json(draft,201);}if(path===`/agent-applications/${appId}/draft`){const definition=body.definition as typeof draft.draft.definition;draft={...draft,application:{...draft.application,name:definition.kind==='single'?definition.members[0].name:String(body.applicationName??draft.application.name),kind:definition.kind,memberCount:definition.members.length,currentDraftRevision:draft.draft.revision+1},draft:{...draft.draft,revision:draft.draft.revision+1,definition}};return json(draft);}return json({ok:true});}
    if(path==='/auth/me')return json({userId,workspaceId:contextId,workspaceName:contextId===workspaceId?'受控测试空间':'第二个测试空间',role:'admin',environment:'test',mockEnabled:true});
    if(path==='/me')return json({id:userId,displayName:'测试用户',phone:'13800000000',avatar:null,role:'admin',workspace:{id:workspaceId,name:'受控测试空间'}});
    if(path==='/me/contexts')return json({platformAdmin:false,currentWorkspaceId:contextId,items:[{workspaceId,workspaceName:'受控测试空间',workspaceRole:'admin',tenantId,tenantName:'受控测试租户',tenantRole:'admin',legacyUnassigned:false},{workspaceId:secondWorkspaceId,workspaceName:'第二个测试空间',workspaceRole:'admin',tenantId,tenantName:'受控测试租户',tenantRole:'admin',legacyUnassigned:false}]});
    if(['/providers','/credentials','/deployments'].includes(path))return json([]);
    if(path==='/agent-model-options')return json({items:[]});
    if(path==='/agent-sandbox/policies')return json({items:[{id:policyId,name:'受控离线 Python 环境',image:`python-runtime@sha256:${'a'.repeat(64)}`,network:{versionId:policyId,mode:'deny',allowedHosts:[],maxRequests:0,maxResponseBytes:0},timeoutSeconds:30,maxOutputBytes:1048576}]});
    if(path==='/agent-resources')return json({items:skillPackages.map(item=>({id:item.id,name:item.name,type:'skill',currentRevision:item.revision,versionId:item.versionId,executionMode:'sandbox',scriptsDeclared:true}))});
    if(path.startsWith('/agent-skill-packages/')){const item=skillPackages.find(item=>path.endsWith(item.versionId));return item?json(item):json({message:'Skill 包不存在或无权访问'},404);}
    if(path==='/studio/overview')return json({applications:{total:contextId===workspaceId?1:0,draft:contextId===workspaceId?1:0,published:0},resources:{skill:0,mcp:0,memory:0},recentRuns:[],templates:[]});
    if(path==='/studio/design-documents'){const kind=new URL(request.url()).searchParams.get('kind');return json({items:kind==='application_template'?templates:kind==='result_card'?cards:[]});}
    if(path.startsWith('/studio/design-documents/')&&path.endsWith('/versions')){const card=cards.find(item=>path.includes(item.id));return json({items:(cardVersions.get(card?.id??'')??[]).map(item=>({...item,id:item.versionId,resourceId:card?.id}))});}
    if(path==='/studio/gallery')return json({items:[{id:appId,name:'受控发布应用',goal:'这里只用于界面合同验证',applicationVersionId:'version-fixture',releaseId:'release-fixture',deploymentId:'deployment-fixture',memberCount:1}],nextCursor:null});
    if(path==='/agent-applications')return json({items:contextId===workspaceId?[draft.application]:[],nextCursor:null});
    if(path===`/agent-applications/${appId}`)return json(draft);
    if(path.endsWith('/test-suites')||path.endsWith('/versions'))return json({items:[]});
    if(path.endsWith('/releases'))return json({items:[],deployment:null});
    if(path.endsWith('/runs'))return json({items:[]});
    if(path===`/tenants/${tenantId}/workspaces`)return json({items:[{id:workspaceId,name:'受控测试空间',tenantId,currentRole:'admin',canManageMembers:true,memberCount:1,isDefault:true}]});
    if(path.endsWith('/candidates'))return json({items:[{userId,displayName:'测试用户',phone:'13800000000',role:'member',enabled:true}]});
    if(path.endsWith('/members'))return json({items:[{userId,displayName:'测试用户',phone:'13800000000',role:'admin',enabled:true}]});
    return json({code:'UI_FIXTURE_UNHANDLED',message:`未配置的 UI fixture：${path}`},404);
  });
  return writes;
}
test.beforeEach(async({page})=>{await fixture(page);});

for(const status of ['failed','unknown'] as const)for(const mode of ['conversation','mobile-preview'])test(`失败后继续发送：${status} / ${mode}`,async({page})=>{
  const old={id:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',sessionId:'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',applicationVersionId:appId,status,input:'原来的消息',result:null,errorCode:status==='unknown'?'DISPATCH_UNKNOWN':'RUNTIME_IMAGE_MISMATCH',safeMessage:'受控失败，不是模型回答',lastSequence:'1',createdAt:'2026-10-15T00:00:00Z'};
  const runs:Record<string,unknown>[]=[old],submissions:{body:Record<string,unknown>;key:string}[]=[];
  await page.route(`**/api/agent-applications/${appId}/runs`,route=>route.fulfill({json:{items:runs}}));
  await page.route('**/api/agent-runs/**',route=>{
    const path=new URL(route.request().url()).pathname;
    if(path.endsWith('/stream'))return route.fulfill({status:204});
    if(path.endsWith('/events'))return route.fulfill({json:{items:[],nextCursor:'1'}});
    return route.fulfill({json:{run:runs.find(run=>path.endsWith(String(run.id)))}});
  });
  await page.route(`**/api/agent-deployments/${appId}/runs`,route=>{
    const body=route.request().postDataJSON() as Record<string,unknown>;
    submissions.push({body,key:route.request().headers()['idempotency-key']});
    const next={...old,id:'cccccccc-cccc-4ccc-8ccc-cccccccccccc',sessionId:body.sessionId??'dddddddd-dddd-4ddd-8ddd-dddddddddddd',input:body.input,status:'failed',createdAt:'2026-10-15T00:01:00Z'};runs.unshift(next);
    return route.fulfill({json:{run:next},status:202});
  });
  if(mode==='mobile-preview')await page.setViewportSize({width:390,height:844});
  await page.goto(`/#agent?view=${mode}&application=${appId}&deployment=${appId}&run=${old.id}&session=${old.sessionId}`);
  await expect(page.getByText('受控失败，不是模型回答').first()).toBeVisible();
  await page.getByLabel('给 Agent 发送消息').fill('这是新问题，不重试上一轮');
  await expect(page.getByRole('button',{name:'发送消息',exact:true})).toBeEnabled();
  if(status==='unknown')await expect(page.getByText(/本次发送将开启新会话/)).toBeVisible();
  await page.getByRole('button',{name:'发送消息',exact:true}).click();
  await expect(page.getByLabel('给 Agent 发送消息')).toHaveValue('');
  expect(submissions).toHaveLength(1);expect(submissions[0].key).toBeTruthy();
  expect(submissions[0].body).toEqual({input:'这是新问题，不重试上一轮',...(status==='failed'?{sessionId:old.sessionId}:{})});
  await expect(page.locator('.as-conversation')).toHaveAttribute('data-run-id','cccccccc-cccc-4ccc-8ccc-cccccccccccc');
  await page.getByLabel('给 Agent 发送消息').fill('再问一次');
  await expect(page.getByRole('button',{name:'发送消息',exact:true})).toBeEnabled();
  await page.getByRole('button',{name:'发送消息',exact:true}).click();
  await expect(page.getByLabel('给 Agent 发送消息')).toHaveValue('');
  expect(submissions).toHaveLength(2);expect(submissions[1].key).not.toBe(submissions[0].key);
});

test('SSE断开后读到终态就移除重连提示并恢复发送',async({page})=>{
  const run={id:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',sessionId:'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',applicationVersionId:appId,status:'running',input:'正在运行的消息',result:null,errorCode:null,safeMessage:null,lastSequence:'0',createdAt:'2026-10-15T00:00:00Z'};
  await page.route(`**/api/agent-applications/${appId}/runs`,route=>route.fulfill({json:{items:[run]}}));
  await page.route('**/api/agent-runs/**',route=>{
    const path=new URL(route.request().url()).pathname;
    if(path.endsWith('/stream')){run.status='failed';return route.fulfill({status:200,contentType:'text/event-stream',body:': closed\n\n'});}
    if(path.endsWith('/events'))return route.fulfill({json:{items:[],nextCursor:'0'}});
    return route.fulfill({json:{run}});
  });
  await page.goto(`/#agent?view=conversation&application=${appId}&deployment=${appId}&run=${run.id}&session=${run.sessionId}`);
  await page.getByLabel('给 Agent 发送消息').fill('失败后继续');
  await expect(page.getByRole('button',{name:'发送消息',exact:true})).toBeEnabled();
  await expect(page.getByText('事件连接已断开，正在重新读取持久状态；运行不会因此停止。')).toHaveCount(0);
});

for(const known of [true,false])test(`发布入口提交失败：${known?'加载拒绝可继续发送':'不明503只核对原提交'}`,async({page})=>{
  const submissions:{input:string;key:string}[]=[],runs:Record<string,unknown>[]=[];
  await page.route(`**/api/agent-applications/${appId}/runs`,route=>route.fulfill({json:{items:runs}}));
  await page.route('**/api/agent-runs/**',route=>{
    const path=new URL(route.request().url()).pathname;
    if(path.endsWith('/events'))return route.fulfill({json:{items:[],nextCursor:'0'}});
    return route.fulfill({json:{run:runs[0]}});
  });
  await page.route(`**/api/agent-deployments/${appId}/runs`,route=>{
    submissions.push({input:route.request().postDataJSON().input,key:route.request().headers()['idempotency-key']});
    if(submissions.length===1)return route.fulfill({status:503,json:{message:'本次服务加载失败',...(known?{code:'RUNTIME_LOAD_FAILED'}:{})}});
    const run={id:'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee',sessionId:'ffffffff-ffff-4fff-8fff-ffffffffffff',applicationVersionId:appId,status:'succeeded',input:submissions.at(-1)!.input,result:{text:'受控结果'},errorCode:null,safeMessage:null,lastSequence:'1',createdAt:'2026-10-15T00:00:00Z'};
    runs.push(run);return route.fulfill({status:202,json:{run}});
  });
  await page.goto(`/#agent?view=conversation&application=${appId}&deployment=${appId}`);
  await page.getByLabel('给 Agent 发送消息').fill('保留本条输入');
  await page.getByRole('button',{name:'发送消息',exact:true}).click();
  await expect(page.getByRole('alert').first()).toContainText('本次服务加载失败');
  await expect(page.getByLabel('给 Agent 发送消息')).toHaveValue('保留本条输入');
  const send=page.getByRole('button',{name:'发送消息',exact:true});
  if(known){await expect(send).toBeEnabled();await expect(page.getByRole('button',{name:'核对本次提交',exact:true})).toHaveCount(0);await send.click();}
  else {await expect(send).toBeDisabled();await page.getByRole('button',{name:'核对本次提交',exact:true}).first().click();}
  await expect(page.getByLabel('给 Agent 发送消息')).toHaveValue('');
  expect(submissions).toHaveLength(2);expect(submissions[0].input).toBe(submissions[1].input);
  expect(submissions[0].key===submissions[1].key).toBe(!known);
});

test('模型配置不读取 Agent 状态，成员无需工具元数据即可选择模型',async({page})=>{
  const writes=await fixture(page),id='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',requests:string[]=[];
  page.on('request',request=>{if(request.url().includes('/api/agent-model-options'))requests.push(request.url());});
  await page.route('**/api/agent-model-options',route=>route.fulfill({status:503,json:{message:'不应依赖该状态'}}));
  await page.route('**/api/deployments',route=>route.fulfill({json:[{id,name:'基础对话模型',version:1,providerId:'provider',credentialId:'credential',config:{model:'controlled-chat',capabilities:{operations:['chat'],parameters:[]}}}]}));
  await page.route(`**/api/deployments/${id}/parameter-settings?operation=chat`,route=>route.fulfill({json:{deploymentId:id,operation:'chat',definitions:[],personalDefaults:{},resolvedParameters:{},omittedParameters:[],parameterDefinitionVersion:1}}));
  await page.goto('/#/models');await page.getByRole('button',{name:'模型配置',exact:true}).click();
  await expect(page.getByRole('cell',{name:'基础对话模型 controlled-chat',exact:true})).toBeVisible();
  await expect(page.getByRole('columnheader',{name:'Agent 执行'})).toHaveCount(0);
  await page.screenshot({path:'output/playwright/studio-ui-20260927/models-basic-binding.png'});
  await page.goto(`/#/agents/members?application=${appId}`);
  await page.getByRole('button',{name:'成员模型配置',exact:true}).click();
  await page.getByRole('option',{name:'基础对话模型 · controlled-chat',exact:true}).click();
  await page.getByRole('button',{name:'保存并继续',exact:true}).first().click();
  await expect(page.getByText('当前编辑配置',{exact:true})).toBeVisible();
  const saved=writes.find(item=>item.path.endsWith('/draft'));
  expect((saved?.body.definition as {members:{deploymentId:string}[]}).members[0].deploymentId).toBe(id);
  expect(requests).toEqual([]);
});

async function multiTeamFixture(page: Page) {
  const member = (key: string, name: string, role: string) => ({ key, name, role, systemPrompt: '仅用于界面回归', deploymentId: null, skillVersionIds: [], mcpConnectionIds: [], icon: { kind: 'builtin', name: 'headset' } });
  let definition = { kind: 'multi', templateKey: 'supervisor', members: [
    { ...member('coordinator', '主智能体', 'coordinator'), allowTargets: ['service', 'ticket', 'product'] },
    member('service', '客户服务Agent「小服」', 'worker'), member('ticket', '工单提交处理Agent「小工」', 'worker'), member('product', '产品介绍Agent「小介」', 'worker'),
  ] };
  let revision = 8, name = '企业服务中心';
  const writes: string[] = [];
  const detail = () => ({ application: { id: appId, name, goal: '企业服务', kind: 'multi', templateKey: definition.templateKey, source: 'native', status: 'draft', memberCount: definition.members.length, currentDraftRevision: revision, latestVersion: null }, draft: { applicationId: appId, revision, schemaVersion: 'agent-contract/0.1.0', definition, definitionHash: 'fixture', updatedAt: '2026-09-28T00:00:00Z' } });
  await page.route(`**/api/agent-applications/${appId}{,/**}`, async route => {
    const path = new URL(route.request().url()).pathname;
    if (route.request().method() !== 'GET') {
      writes.push(path);
      if (path.endsWith('/draft')) { const body = route.request().postDataJSON(); definition = body.definition; name = body.applicationName ?? name; revision++; return route.fulfill({ json: detail() }); }
      return route.fallback();
    }
    if (path.endsWith(appId)) return route.fulfill({ json: detail() });
    return route.fallback();
  });
  return writes;
}

test('P05 多团队编排保持紧凑信息栏、真实关系连线及可达的成员详情', async ({ page }) => {
  await multiTeamFixture(page);
  await page.goto(`/#/agents/orchestration?application=${appId}`);
  await expect(page.getByLabel('应用名称', { exact: true })).toHaveValue('企业服务中心');
  const icon = page.getByRole('button', { name: '选择图标', exact: true });
  await page.screenshot({ path: 'output/playwright/studio-ui-20260927/p05-layout-current.png' });
  expect((await icon.boundingBox())!.width).toBeLessThan(200);
  expect((await page.locator('.as-application-name').boundingBox())!.height).toBeLessThan(120);
  await expect(page.locator('.as-flow-node')).toHaveCount(4);
  await expect(page.locator('.as-flow-edge')).toHaveCount(3);
  const canvas = page.getByRole('region', { name: '成员编排预览' });
  const bounds = (await canvas.boundingBox())!;
  expect(bounds.height).toBeGreaterThan(350);
  expect(bounds.y + bounds.height).toBeLessThanOrEqual(901);
  await page.locator('.as-flow-node').filter({ hasText: '客户服务Agent「小服」' }).click();
  await expect(page.getByRole('complementary', { name: '选中成员详情' })).toContainText('客户服务Agent「小服」');
  await page.getByRole('button', { name: '放大画布', exact: true }).click();
  await expect(page.getByRole('button', { name: '重置画布缩放', exact: true })).toContainText('110%');
  await page.getByRole('button', { name: '重置画布缩放', exact: true }).click();
  await page.screenshot({ path: 'output/playwright/studio-ui-20260927/p05-layout-desktop.png' });
  for (const width of [1280, 1024, 390]) {
    await page.setViewportSize({ width, height: 900 });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
    await expect(page.getByRole('button', { name: '成员列表', exact: true })).toBeVisible();
    await page.getByRole('button', { name: '成员列表', exact: true }).click();
    await expect(page.getByRole('button', { name: /客户服务Agent「小服」.*worker/ })).toBeVisible();
    await page.screenshot({ path: `output/playwright/studio-ui-20260927/p05-layout-${width}.png` });
    await page.getByRole('button', { name: '关系画布', exact: true }).click();
  }
  await page.getByRole('button', { name: '成员列表', exact: true }).click();
  await page.getByRole('button', { name: /产品介绍Agent「小介」.*worker/ }).click();
  await page.getByRole('button', { name: '编辑成员配置', exact: true }).click();
  await expect(page.getByLabel('成员名称', { exact: true })).toHaveValue('产品介绍Agent「小介」');
});

test('P12 保存后等待发布，不显示草稿版本或单独冻结入口', async ({ page }) => {
  const writes = await multiTeamFixture(page);
  await page.goto(`/#/agents/orchestration?application=${appId}`);
  await page.getByLabel('应用名称', { exact: true }).fill('企业服务中心 · 已保存');
  await page.getByRole('button', { name: '保存并继续', exact: true }).click();
  await expect(page).toHaveURL(/#\/agents\/releases\?/);
  const draft = page.getByRole('region', { name: '当前智能体配置' });
  await expect(draft).toContainText('企业服务中心 · 已保存');
  await expect(draft).toContainText('等待发布');
  await expect(page.getByRole('button', { name: /冻结/ })).toHaveCount(0);
  await expect(draft).not.toContainText('d9');
  await expect(draft).toContainText('4 个成员');
  await expect(draft).toContainText('主智能体');
  await expect(page.getByText('尚无固定版本，先保存并冻结草稿。')).toHaveCount(0);
  await expect(page.getByRole('button', { name: '发布智能体', exact: true })).toBeEnabled();
  expect(writes).toEqual([`/api/agent-applications/${appId}/draft`]);
  await page.screenshot({ path: 'output/playwright/studio-ui-20260927/p12-saved-draft.png' });
  const publishKeys: string[] = [];
  await page.route(`**/api/agent-applications/${appId}/publish`, route => {
    publishKeys.push(route.request().headers()['idempotency-key']);
    expect(route.request().postDataJSON()).toEqual({ expectedRevision: 9, expectedDeploymentRevision: 0 });
    return route.fulfill({ status: 503, json: { message: '服务暂不可用，配置保持不变', code: 'RUNTIME_UNAVAILABLE' } });
  });
  for (let attempt = 0; attempt < 2; attempt++) {
    await page.getByRole('button', { name: '发布智能体', exact: true }).click();
    await expect(page.getByRole('alert')).toContainText('服务暂不可用');
    await expect(draft).toContainText('企业服务中心 · 已保存');
  }
  expect(publishKeys[0]).toBeTruthy(); expect(publishKeys[1]).toBe(publishKeys[0]);
  await page.setViewportSize({ width: 390, height: 844 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
  await page.screenshot({ path: 'output/playwright/studio-ui-20260927/p12-saved-draft-mobile.png' });
  await page.getByRole('button', { name: '返回编辑', exact: true }).click();
  await expect(page.getByLabel('应用名称', { exact: true })).toHaveValue('企业服务中心 · 已保存');
});

test('P12 直接发布先保存，正式版递增，回退保留待发布编辑', async ({ page }) => {
  const writes = await fixture(page);
  type Release = { id: string; applicationVersionId: string; version: number };
  const versions: { id: string; version: number; releaseId: string; createdAt: string; definition: Record<string, unknown> }[] = [];
  const releases: Release[] = [];
  let pointer: { id: string; revision: number; releaseId: string; previousReleaseId: string | null; publishedVersion: number; configurationRevision: number } | null = null;
  let rollbackCount = 0;
  await page.route(`**/api/agent-applications/${appId}/versions`, route => route.fulfill({ json: { items: versions } }));
  await page.route(`**/api/agent-applications/${appId}/releases`, route => route.fulfill({ json: { items: releases, deployment: pointer } }));
  await page.route(`**/api/agent-applications/${appId}/publish`, route => {
    const body = route.request().postDataJSON();
    writes.push({ path: `/agent-applications/${appId}/publish`, body, headers: route.request().headers() });
    const version = versions.length + 1, id = `aaaaaaaa-aaaa-4aaa-8aaa-${String(version).padStart(12, '0')}`;
    const release = { id, applicationVersionId: id, version };
    releases.unshift(release);
    versions.unshift({ id, version, releaseId: id, createdAt: '2026-09-28T00:00:00Z', definition: {} });
    expect(body.expectedDeploymentRevision).toBe(pointer?.revision ?? 0);
    pointer = { id: appId, revision: (pointer?.revision ?? 0) + 1, releaseId: id, previousReleaseId: pointer?.releaseId ?? null, publishedVersion: version, configurationRevision: body.expectedRevision };
    return route.fulfill({ json: { release, deployment: pointer } });
  });
  await page.route(`**/api/agent-deployments/${appId}/rollback`, route => {
    const body = route.request().postDataJSON(), release = releases.find(item => item.id === body.releaseId)!;
    expect(body.expectedRevision).toBe(pointer!.revision);
    rollbackCount++;
    pointer = { ...pointer!, revision: pointer!.revision + 1, previousReleaseId: pointer!.releaseId, releaseId: release.id, publishedVersion: release.version, configurationRevision: 2 };
    return route.fulfill({ json: pointer });
  });
  await page.goto(`/#/agents/members?application=${appId}`);
  await page.getByLabel('系统提示词', { exact: true }).fill('首次直接发布的配置');
  await page.getByRole('button', { name: '版本与部署', exact: true }).click();
  await expect(page.getByRole('region', { name: '当前智能体配置' })).toContainText('未保存 · 等待发布');
  await page.getByRole('button', { name: '发布智能体', exact: true }).click();
  await expect(page.getByRole('status').filter({ hasText: '发布成功 · v1' })).toBeVisible();
  expect(writes.map(item => item.path)).toEqual([`/agent-applications/${appId}/draft`, `/agent-applications/${appId}/publish`]);
  expect(writes[1].body.expectedRevision).toBe(2);
  await expect(page.getByRole('region', { name: '当前智能体配置' })).toContainText('与当前正式版一致');
  await expect(page.getByRole('button', { name: '回退上一版本', exact: true })).toBeDisabled();
  await page.getByRole('button', { name: '返回编辑', exact: true }).click();
  await page.getByLabel('系统提示词', { exact: true }).fill('第二次正式发布的配置');
  await page.locator('.as-pane-footer').getByRole('button', { name: '保存并继续', exact: true }).click();
  await expect(page.getByRole('region', { name: '当前智能体配置' })).toContainText('已保存 · 等待发布');
  await expect(page.getByRole('region', { name: '正式版本记录' }).locator('tbody tr')).toHaveCount(1);
  await page.getByRole('button', { name: '发布智能体', exact: true }).click();
  await expect(page.getByRole('status').filter({ hasText: '发布成功 · v2' })).toBeVisible();
  await page.getByRole('button', { name: '返回编辑', exact: true }).click();
  await page.getByLabel('系统提示词', { exact: true }).fill('回退时必须保留的未保存编辑');
  await page.getByRole('button', { name: '版本与部署', exact: true }).click();
  await page.getByRole('button', { name: '回退上一版本', exact: true }).click();
  await page.getByRole('dialog').getByRole('button', { name: '取消', exact: true }).click();
  expect(rollbackCount).toBe(0);
  await page.getByRole('button', { name: '回退上一版本', exact: true }).click();
  await page.getByRole('dialog').getByRole('button', { name: '确认回退', exact: true }).click();
  await expect(page.getByRole('status').filter({ hasText: '已回退到 v1' })).toBeVisible();
  expect(rollbackCount).toBe(1);
  await expect(page.getByRole('region', { name: '当前正式版' })).toContainText('v1');
  await expect(page.getByRole('region', { name: '正式版本记录' }).locator('tbody tr')).toHaveCount(2);
  await expect(page.getByRole('region', { name: '当前智能体配置' })).toContainText('未保存 · 等待发布');
  await expect(page.getByRole('button', { name: /冻结/ })).toHaveCount(0);
  await page.screenshot({ path: 'output/playwright/studio-ui-20260927/p12-release-workflow-1440.png' });
  await page.setViewportSize({ width: 390, height: 844 });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
  await page.getByRole('button', { name: '回退上一版本', exact: true }).scrollIntoViewIfNeeded();
  await expect(page.getByRole('button', { name: '回退上一版本', exact: true })).toBeVisible();
  await page.screenshot({ path: 'output/playwright/studio-ui-20260927/p12-release-workflow-390.png' });
  await page.getByRole('button', { name: '返回编辑', exact: true }).click();
  await expect(page.getByLabel('系统提示词', { exact: true })).toHaveValue('回退时必须保留的未保存编辑');
  expect(writes.some(item => item.path.endsWith('/compile'))).toBe(false);
});

test('P08 调用实例树、真实时间条、输出折叠和窄屏；JSON 与成员表单同源',async({page})=>{
  const runId='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',instance='cccccccc-cccc-4ccc-8ccc-cccccccccccc',span='dddddddd-dddd-4ddd-8ddd-dddddddddddd';
  const run={id:runId,sessionId:'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee',applicationVersionId:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',status:'succeeded',input:'检查订单',result:{text:'订单已确认'},errorCode:null,safeMessage:null,lastSequence:'6',createdAt:'2026-09-28T00:00:00Z'};
  const event=(sequence:number,type:string,payload:Record<string,unknown>={})=>({schemaVersion:'agent-event/0.1.0',eventId:`aaaaaaaa-aaaa-4aaa-8aaa-${String(sequence).padStart(12,'0')}`,sourceId:'official-test-fixture',sourceEventId:String(sequence),sourceSeq:String(sequence),eventSequence:String(sequence),runId,instanceId:instance,spanId:type.startsWith('agent.instance')?instance:span,...(!type.startsWith('agent.instance')?{parentSpanId:instance}:{}),eventType:type,occurredAt:new Date(Date.parse(run.createdAt)+sequence*100).toISOString(),completeness:'redacted',payload:{memberKey:'main',serviceEntry:'agentscope.app.ChatService.run',frameworkEvent:{reply_id:'reply-1'},...payload}});
  const events=[event(1,'agent.instance.started'),event(2,'model.call.started'),event(3,'agent.output.delta',{outputGroup:'reply-1:model-1',frameworkEvent:{reply_id:'reply-1',delta:'订单'}}),event(4,'agent.output.delta',{outputGroup:'reply-1:model-1',frameworkEvent:{reply_id:'reply-1',delta:'已确认'}}),event(5,'model.call.completed'),event(6,'agent.instance.completed')];
  await page.route(`**/api/agent-applications/${appId}/runs`,route=>route.fulfill({json:{items:[run]}}));
  await page.route(`**/api/agent-runs/${runId}`,route=>route.fulfill({json:{run}}));
  await page.route(`**/api/agent-runs/${runId}/events?**`,route=>route.fulfill({json:{items:new URL(route.request().url()).searchParams.get('after')==='0'?events:[],nextCursor:'6'}}));
  await page.goto(`/#/agents/trace?application=${appId}`);
  await expect(page.getByRole('region',{name:'调用实例树和时间轴'})).toBeVisible();
  await expect(page.locator('.as-call-row')).toHaveCount(3);
  const output=page.getByRole('button',{name:/回复输出.*2 个片段/});
  await expect(output).toHaveAttribute('aria-expanded','false');await output.click();
  await expect(page.locator('.as-call-output')).toHaveText('订单已确认');
  await expect(page.locator('.as-call-track i')).toHaveCount(3);
  await expect(page.getByText('高级日志 · 6 个原始持久事件')).toBeVisible();
  await page.screenshot({path:'output/playwright/studio-ui-20260927/p08-official-desktop.png'});
  await page.setViewportSize({width:390,height:844});
  await expect(output).toBeVisible();
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth+1)).toBe(true);
  await page.screenshot({path:'output/playwright/studio-ui-20260927/p08-official-mobile.png'});
  await page.setViewportSize({width:1440,height:900});
  await page.goto(`/#/agents/members?application=${appId}`);
  await page.getByRole('button',{name:'JSON 配置',exact:true}).click();
  const json=page.getByRole('textbox',{name:'应用 JSON 配置',exact:true});const definition=JSON.parse(await json.inputValue());definition.members[0].systemPrompt='从 JSON 编辑，未发布';
  await json.fill(JSON.stringify(definition));await page.getByRole('button',{name:'校验',exact:true}).click();
  await expect(page.getByText('结构校验通过',{exact:true})).toBeVisible();
  await page.getByRole('button',{name:'应用到配置',exact:true}).click();
  await expect(page.getByLabel('系统提示词',{exact:true})).toHaveValue('从 JSON 编辑，未发布');
});

test('Agent 操场的运行记录和上下文不跳主菜单，刷新及历史导航保持一致', async ({ page }) => {
  await page.goto(`/#/agents/members?application=${appId}`);
  const menu = page.getByRole('navigation', { name: '工作台页面' });
  await page.getByRole('button', { name: '运行记录', exact: true }).click();
  await expect(menu.getByRole('link', { name: 'Agent 操场', exact: true })).toHaveAttribute('aria-current', 'page');
  await expect(menu.locator('[aria-current="page"]')).toHaveCount(1);
  await expect(page.getByTestId('studio-topbar')).toContainText('Agent 操场');
  await page.reload();
  await expect(menu.getByRole('link', { name: 'Agent 操场', exact: true })).toHaveAttribute('aria-current', 'page');
  await page.getByRole('button', { name: '版本与部署', exact: true }).click();
  await expect(page).toHaveURL(/\/agents\/releases\?/);
  await page.goBack();
  await expect(page).toHaveURL(/\/agents\/trace\?/);
  await expect(page.locator('.as-tabs [aria-current="page"]')).toHaveText('运行记录');
  await page.goForward();
  await expect(page.locator('.as-tabs [aria-current="page"]')).toHaveText('版本与部署');
  await page.goto(`/#/agents/context?application=${appId}`);
  await expect(menu.getByRole('link', { name: 'Agent 操场', exact: true })).toHaveAttribute('aria-current', 'page');
  await page.goto(`/#/agents/preview?application=${appId}`);
  await expect(menu.getByRole('link', { name: 'Agent 操场', exact: true })).toHaveAttribute('aria-current', 'page');
  await expect(page).toHaveTitle('手机预览 · AgentStudio');
});

test('观测中心共用运行组件但保留独立地址、菜单和返回入口', async ({ page }) => {
  const runId='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
  const run={id:runId,sessionId:'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee',applicationVersionId:appId,status:'succeeded',input:'路由归属验证',result:{text:'仅界面合同'},errorCode:null,safeMessage:null,lastSequence:'0',createdAt:'2026-09-28T00:00:00Z'};
  await page.route('**/api/studio/overview',route=>route.fulfill({json:{applications:{total:1,draft:1,published:0},resources:{skill:0,mcp:0,memory:0},recentRuns:[{...run,applicationId:appId,applicationName:'受控测试应用'}],templates:[]}}));
  await page.route(`**/api/agent-applications/${appId}/runs`,route=>route.fulfill({json:{items:[run]}}));
  await page.route(`**/api/agent-runs/${runId}`,route=>route.fulfill({json:{run}}));
  await page.route(`**/api/agent-runs/${runId}/events?**`,route=>route.fulfill({json:{items:[],nextCursor:'0'}}));
  await page.goto('/#/observability');
  const menu=page.getByRole('navigation',{name:'工作台页面'});
  await page.getByRole('button',{name:'链路',exact:true}).click();
  await expect(page).toHaveURL(/#\/observability\/agents\/trace\?/);
  await expect(menu.getByRole('link',{name:'观测中心',exact:true})).toHaveAttribute('aria-current','page');
  await expect(page.locator('.as-tabs')).not.toContainText('版本与部署');
  await page.getByRole('button',{name:'选择 Agent 运行',exact:true}).click();
  await page.getByRole('option',{name:/路由归属验证/}).click();
  await expect(page).toHaveURL(new RegExp(`#/observability/agents/trace\\?.*session=${run.sessionId}`));
  await page.locator('.as-tabs').getByRole('button',{name:'上下文检查',exact:true}).click();
  await expect(page).toHaveURL(/#\/observability\/agents\/context\?/);
  await page.reload();
  await expect(menu.getByRole('link',{name:'观测中心',exact:true})).toHaveAttribute('aria-current','page');
  await expect(page.locator('.as-tabs [aria-current="page"]')).toHaveText('上下文检查');
  await page.getByRole('button',{name:'返回观测中心',exact:true}).click();
  await expect(page).toHaveURL(/#\/observability$/);
  await page.goto(`/#/agents/trace?application=${appId}&run=${runId}`);
  await expect(menu.getByRole('link',{name:'Agent 操场',exact:true})).toHaveAttribute('aria-current','page');
  await page.screenshot({path:'output/playwright/studio-ui-20260927/routing-agent-trace.png'});
  await menu.getByRole('link',{name:'Skills',exact:true}).click();
  await expect(page).toHaveURL(/#\/skills$/);
  await expect(menu.getByRole('link',{name:'Skills',exact:true})).toHaveAttribute('aria-current','page');
  await menu.getByRole('link',{name:'Agent 操场',exact:true}).click();
  await expect(page).toHaveURL(/#\/agents$/);
});

test('广场详情和发布体验归属广场，明确进入编辑时才进入操场',async({page})=>{
  await page.goto('/#/explore/agents');
  const menu=page.getByRole('navigation',{name:'工作台页面'});
  await page.getByRole('button',{name:'打开应用',exact:true}).click();
  await expect(page).toHaveURL(/#\/explore\/agents\/detail\?/);
  await page.getByRole('button',{name:'开始体验',exact:true}).click();
  await expect(page).toHaveURL(/#\/explore\/agents\/preview\?/);
  await expect(menu.getByRole('link',{name:'Agent 广场',exact:true})).toHaveAttribute('aria-current','page');
  await expect(page.locator('.as-tabs')).not.toContainText('版本与部署');
  await page.locator('.as-tabs').getByRole('button',{name:'运行记录',exact:true}).click();
  await expect(page).toHaveURL(/#\/explore\/agents\/trace\?/);
  await page.reload();
  await expect(menu.getByRole('link',{name:'Agent 广场',exact:true})).toHaveAttribute('aria-current','page');
  await page.getByRole('button',{name:'返回 Agent 广场',exact:true}).click();
  await expect(page).toHaveURL(/#\/explore\/agents$/);
  await page.getByRole('button',{name:'打开应用',exact:true}).click();
  await page.getByRole('button',{name:'进入操场编辑',exact:true}).click();
  await expect(page).toHaveURL(/#\/agents\/orchestration\?/);
  await expect(menu.getByRole('link',{name:'Agent 操场',exact:true})).toHaveAttribute('aria-current','page');
});

test('资源编辑和模型子页只有所属主菜单被选中',async({page})=>{
  for(const [path,label] of [['skills/edit','Skills'],['mcp/tools','MCP 管理'],['cards/edit?id=missing','卡片配置'],['playground/image','模型广场'],['observability/history','观测中心']] as const){
    await page.goto(`/#/${path}`);
    const menu=page.getByRole('navigation',{name:'工作台页面'});
    await expect(menu.getByRole('link',{name:label,exact:true})).toHaveAttribute('aria-current','page');
    await expect(menu.locator('[aria-current="page"]')).toHaveCount(1);
  }
});

test('切换应用不沿用上一个应用 ID，刷新与前进后退同步应用标题',async({page})=>{
  const secondId='abababab-abab-4bab-8bab-abababababab';
  const application={id:secondId,name:'第二个团队',goal:'独立路由测试',kind:'single',templateKey:'single',source:'native',status:'draft',memberCount:1,currentDraftRevision:1,latestVersion:null,createdAt:'2026-09-28T00:00:00Z',updatedAt:'2026-09-28T00:00:00Z'};
  await page.route('**/api/agent-applications?*',route=>route.fulfill({json:{items:[application],nextCursor:null}}));
  await page.route(`**/api/agent-applications/${secondId}`,route=>route.fulfill({json:{application,draft:{applicationId:secondId,revision:1,schemaVersion:'agent-contract/0.1.0',definition:{kind:'single',templateKey:'single',members:[{key:'second',name:'第二个成员',role:'assistant',systemPrompt:'独立成员',deploymentId:null,skillVersionIds:[],mcpConnectionIds:[]}]},definitionHash:'fixture-second',updatedAt:application.updatedAt}}}));
  await page.goto(`/#/agents/members?application=${appId}`);
  await expect(page.locator('.as-header')).toContainText('受控测试应用');
  await page.getByRole('button',{name:'返回应用',exact:true}).click();
  await page.getByText('第二个团队',{exact:true}).click();
  await expect(page).toHaveURL(new RegExp(`#/agents/orchestration\\?application=${secondId}$`));
  await expect(page.locator('.as-header')).toContainText('第二个团队');
  await expect(page.locator('.studio-current-application a')).toHaveAttribute('href',`#/agents/orchestration?application=${secondId}`);
  await page.reload();
  await expect(page.locator('.as-header')).toContainText('第二个团队');
  await page.goBack();await expect(page).toHaveURL(/#\/agents$/);
  await page.goBack();await expect(page).toHaveURL(new RegExp(`application=${appId}$`));
  await expect(page.locator('.as-header')).toContainText('受控测试应用');
  await expect(page.getByLabel('成员名称',{exact:true})).toHaveValue('主 Agent');
});

test('规范地址、单一菜单选中、前进后退与刷新；隐藏环境徽标不改变后端模式',async({page})=>{
  await page.goto('/#P00');
  await expect(page.getByTestId('studio-topbar')).toBeVisible({timeout:15000});
  await expect(page).toHaveURL(/#\/home$/);
  await expect(page).toHaveTitle('首页 · AgentStudio');
  const navigation=page.getByRole('navigation',{name:'工作台页面'});
  for(const name of ['本地 Mock','测试环境','开发环境'])await expect(page.getByText(name,{exact:true})).toHaveCount(0);
  await expect(page.getByTestId('studio-topbar').getByRole('button',{name:/切换工作空间/})).toBeVisible();
  await navigation.getByRole('link',{name:'智能体验',exact:true}).click();
  await expect(page).toHaveURL(/#\/experience$/);
  await expect(page).toHaveTitle('智能体验 · AgentStudio');
  await expect(navigation.locator('[aria-current="page"]')).toHaveCount(1);
  await expect(navigation.getByRole('link',{name:'智能体验',exact:true})).toHaveAttribute('aria-current','page');
  await page.goBack();await expect(page).toHaveURL(/#\/home$/);
  await page.goForward();await expect(page).toHaveURL(/#\/experience$/);
  await page.reload();await expect(page).toHaveURL(/#\/experience$/);
  await expect(navigation.getByRole('link',{name:'智能体验',exact:true})).toHaveAttribute('aria-current','page');
  await page.screenshot({path:'output/playwright/studio-ui-20260927/semantic-routes.png'});
  await page.goto(`/#P06?application=${appId}`);
  await expect(page).toHaveURL(new RegExp(`#/agents/members\\?application=${appId}$`));
  await expect(page.getByLabel('系统提示词',{exact:true})).toBeVisible();
  await page.getByRole('button',{name:'调试',exact:true}).click();
  await expect(page).toHaveURL(new RegExp(`#/agents/debug\\?application=${appId}$`));
  await page.reload();await expect(page).toHaveTitle('对话调试 · AgentStudio');
  await expect(page.getByText('受控测试应用',{exact:true}).first()).toBeVisible();
});

for(const hash of ['#P17','#/agents/members?application=old-app'])test(`从 ${hash} 登录成功统一进入首页`,async({page})=>{
  let authenticated=false;
  await page.route('**/api/auth/**',route=>{
    const path=new URL(route.request().url()).pathname;
    if(path.endsWith('/me'))return authenticated?route.fallback():route.fulfill({status:401,json:{message:'请先登录'}});
    if(path.endsWith('/captcha'))return route.fulfill({json:{challengeId:'fixture-challenge',image:`data:image/svg+xml,${encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg"><text>T3ST</text></svg>')}`}});
    if(path.endsWith('/login/password')){authenticated=true;return route.fulfill({json:{ok:true}});}
    return route.fallback();
  });
  await page.goto(`/${hash}`);
  await page.getByLabel('手机号',{exact:true}).fill('13800000000');
  await page.getByLabel('密码',{exact:true}).fill('ui-fixture-password');
  await page.getByLabel('图形验证码',{exact:true}).fill('T3ST');
  await page.getByRole('button',{name:'登录',exact:true}).click();
  await expect(page).toHaveURL(/#\/home$/);
  await expect(page.getByRole('heading',{name:'从一个想法，构建你的专属 Agent'})).toBeVisible();
  await expect(page).toHaveTitle('首页 · AgentStudio');
});

test('资源提示词模板独立入口，Agent/Skills 场景插入对应编辑字段且不自动保存或执行',async({page})=>{
  const writes=await fixture(page),operations:string[]=[];
  await page.route('**/api/prompt-templates**',async route=>{
    const operation=new URL(route.request().url()).searchParams.get('operation')??'agent';operations.push(operation);
    await route.fulfill({contentType:'application/json',body:JSON.stringify({items:[{id:'12121212-1212-4212-8212-121212121212',name:operation==='skill'?'Skills 受控模板':'Agent 受控模板',description:'仅模板内容，不执行模型',content:operation==='skill'?'# 审核技能\n只读授权输入':'你是 {{role}}',category:'通用',supportedOperations:[operation],variables:operation==='skill'?[]:[{name:'role',displayName:'角色',required:true,defaultValue:''}],currentVersion:1,updatedAt:'2026-09-27T00:00:00Z'}],nextCursor:null})});
  });
  await page.goto('/#prompts');await expect(page.getByRole('navigation',{name:'工作台页面'}).getByRole('link',{name:'提示词模板',exact:true})).toHaveAttribute('aria-current','page');
  await page.getByRole('button',{name:'新建提示词',exact:true}).click();await expect(page.getByRole('checkbox',{name:'Agent 模板',exact:true})).toBeVisible();await expect(page.getByRole('checkbox',{name:'Skills 模板',exact:true})).toBeVisible();await page.keyboard.press('Escape');
  await page.goto(`/#agent?view=member&application=${appId}`);await page.getByLabel('系统提示词',{exact:true}).fill('已有内容\n');
  await page.getByRole('button',{name:'选择提示词',exact:true}).click();await page.getByRole('button',{name:/Agent 受控模板/}).click();
  await expect(page.getByRole('button',{name:'确认插入',exact:true})).toBeDisabled();await page.getByLabel('角色',{exact:true}).fill('受控助手');await page.getByRole('button',{name:'确认插入',exact:true}).click();
  await expect(page.getByLabel('系统提示词',{exact:true})).toHaveValue('已有内容\n你是 受控助手');await expect(page.getByLabel('系统提示词',{exact:true})).toBeFocused();expect(writes).toHaveLength(0);
  await page.goto('/#agent?view=skills');await page.getByRole('button',{name:'新建脚本 Skill',exact:true}).click();
  await page.getByRole('button',{name:'选择提示词',exact:true}).click();await page.getByRole('button',{name:/Skills 受控模板/}).click();await page.getByRole('button',{name:'替换当前内容',exact:true}).click();await page.getByRole('button',{name:'确认插入',exact:true}).click();
  await expect(page.getByLabel('编辑 SKILL.md')).toHaveValue('# 审核技能\n只读授权输入');await expect(page.getByLabel('编辑 SKILL.md')).toBeFocused();expect(writes).toHaveLength(0);expect(operations).toContain('agent');expect(operations).toContain('skill');
});

test('模型配置撤下厂商异步任务，保留厂商、凭据及媒体工作台入口',async({page})=>{
  const taskRequests:string[]=[];
  page.on('request',request=>{if(new URL(request.url()).pathname.startsWith('/api/model-tasks'))taskRequests.push(request.url());});
  await page.route('**/api/provider-catalog',route=>route.fulfill({json:{revision:'fixture',providers:[]}}));
  await page.goto('/#/models');
  await expect(page.getByTestId('studio-topbar')).toBeVisible({timeout:15000});
  await expect(page.getByRole('button',{name:'厂商异步任务',exact:true})).toHaveCount(0);
  await expect(page.locator('#model-task-trigger')).toHaveCount(0);
  await page.getByRole('button',{name:'添加自定义厂商',exact:true}).first().click();
  await expect(page.getByRole('heading',{name:'新增厂商',exact:true})).toBeVisible();
  await page.getByRole('button',{name:'取消',exact:true}).click();
  await page.getByRole('button',{name:'公共模型厂商',exact:true}).first().click();
  await expect(page.getByRole('dialog')).toContainText('公共模型厂商');await page.keyboard.press('Escape');
  await page.getByRole('button',{name:'模型配置',exact:true}).click();
  await expect(page.getByRole('button',{name:'新增模型配置',exact:true})).toBeVisible();
  await page.getByRole('button',{name:'凭据',exact:true}).click();
  await expect(page.getByRole('button',{name:'新增凭据',exact:true})).toBeVisible();
  await page.getByRole('button',{name:'厂商',exact:true}).click();
  await page.screenshot({path:'output/playwright/studio-ui-20260927/models-without-async-tasks.png'});
  for(const [path,label] of [['image','生成图像'],['video','生成视频']]){
    await page.goto('/#/playground/'+path);
    const run=page.getByRole('button',{name:'运行',exact:true});
    await expect(run).toBeVisible();await expect(run).toContainText(label);
  }
  expect(taskRequests).toEqual([]);
});

for(const width of [1920,1440,1280,1024,390])test(`首页原型对齐：${width}px 版心、首屏、统计卡片和输入区域`,async({page,browser})=>{
  await page.setViewportSize({width,height:width===390?844:900});await page.goto('/#P00');
  await expect(page.getByRole('heading',{name:'从一个想法，构建你的专属 Agent'})).toBeVisible();
  await expect(page.getByLabel('AI 对话首页统计')).toHaveAttribute('aria-busy','false');
  const dashboard=(await page.locator('.studio-home-dashboard').boundingBox())!,hero=(await page.locator('.studio-home-hero').boundingBox())!,form=(await page.locator('.studio-demand').boundingBox())!;
  expect(dashboard.width).toBeLessThanOrEqual(1540);expect(form.width).toBeLessThanOrEqual(760);
  expect(form.height).toBeGreaterThanOrEqual(56);expect(form.height).toBeLessThanOrEqual(58);
  expect(Math.abs(form.x+form.width/2-(hero.x+hero.width/2))).toBeLessThanOrEqual(1);
  if(width>=1280){
    // 在独立、禁止联网的页面渲染冻结原型，直接比较同视口几何值。
    // 原型只作为测试基准，不进入产品页面，不复用其示例数据。
    const reference=await browser.newPage({viewport:{width,height:900}});
    const html=await readFile('docs/agent-studio/handoff-20260927/03-UI/prototype.html','utf8');
    await reference.route('**/*',route=>route.request().url()==='http://prototype.test/'?route.fulfill({contentType:'text/html',body:html}):route.abort());
    try{await reference.goto('http://prototype.test/#P00');await expect(reference.locator('.hb-hero')).toBeVisible();const expectedHero=(await reference.locator('.hb-hero').boundingBox())!,expectedForm=(await reference.locator('.hb-start-form').boundingBox())!;expect(Math.abs(hero.height-expectedHero.height)).toBeLessThanOrEqual(1);expect(Math.abs(form.width-expectedForm.width)).toBeLessThanOrEqual(1);expect(Math.abs(form.y-hero.y-(expectedForm.y-expectedHero.y))).toBeLessThanOrEqual(1);}
    finally{await reference.close();}
    const heads=await page.locator('.studio-home-link-head').evaluateAll(elements=>elements.map(el=>el.getBoundingClientRect().y));expect(Math.max(...heads)-Math.min(...heads)).toBeLessThanOrEqual(1);
  }
  if(width===1920){expect(dashboard.width).toBe(1540);const parent=(await page.locator('.studio-home').boundingBox())!;expect(Math.abs(dashboard.x-parent.x-(parent.width-dashboard.width)/2)).toBeLessThanOrEqual(1);}
  const boxes=await page.locator('.studio-home-link-stats').evaluateAll(elements=>elements.map(el=>({y:el.getBoundingClientRect().y,height:el.getBoundingClientRect().height})));
  expect(boxes).toHaveLength(4);expect(boxes.every(box=>box.height>45)).toBeTruthy();
  await expect(page.getByLabel('AI 对话首页统计').locator('b')).toHaveText(['0','0','0']);
  await expect(page.getByText('暂无可用模板',{exact:true})).toBeVisible();
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
  const input=page.getByLabel('描述 Agent 创建需求');const initial=(await input.boundingBox())!.height;
  const centers=await page.locator('.studio-demand').evaluate(el=>{const form=el.getBoundingClientRect(),input=el.querySelector('textarea')!.getBoundingClientRect();return {form:form.y+form.height/2,input:input.y+input.height/2};});expect(Math.abs(centers.form-centers.input)).toBeLessThanOrEqual(1);
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});await page.screenshot({path:`output/playwright/studio-ui-20260927/screenshots/home-aligned-empty-${width}.png`});
  await input.fill(Array.from({length:20},(_,i)=>`多行需求 ${i}`).join('\n'));expect((await input.boundingBox())!.height).toBe(110);expect(await input.evaluate(el=>el.scrollHeight>el.clientHeight)).toBe(true);
  await page.getByRole('button',{name:'创建一个客服 Agent',exact:true}).click();expect((await input.boundingBox())!.height).toBe(initial);await expect(input).toBeFocused();
});

test('首页模板与管理统计来自接口，使用固定版本并保留失败重试幂等键',async({page})=>{
  const writes=await fixture(page);
  const items=['general','customer_service','knowledge','business'].map((category,index)=>({id:`88888888-8888-4888-8888-${String(index+1).padStart(12,'0')}`,versionId:`77777777-7777-4777-8777-${String(index+1).padStart(12,'0')}`,revision:1,document:{kind:'application_template',name:`接口模板 ${index+1}`,description:'这条内容只来自测试接口，用于验证真实列表渲染与版本传递。',category,goal:'验证版本化模板',definition:{kind:'single',templateKey:'single',members:[{key:'main',name:'主 Agent',role:'执行成员',systemPrompt:'',deploymentId:null,skillVersionIds:[],mcpConnectionIds:[]}]}}}));
  await page.route('**/api/studio/design-documents?**',async route=>{const kind=new URL(route.request().url()).searchParams.get('kind');return route.fulfill({json:{items:kind==='application_template'?items:kind==='mobile_home'?[{id:'home-1',publishedVersionId:'v1'},{id:'home-2',publishedVersionId:null}]:[{id:'card-1',publishedVersionId:null}]}});});
  await page.goto('/#P00');await expect(page.locator('.studio-home-template')).toHaveCount(4);
  await expect(page.getByLabel('AI 对话首页统计').locator('b')).toHaveText(['2','1','1']);await expect(page.getByLabel('卡片配置统计').locator('b')).toHaveText(['1','0','1']);
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/home-aligned-template-fixture-1440.png'});
  await page.setViewportSize({width:390,height:844});await page.locator('.studio-home-template').last().scrollIntoViewIfNeeded();expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/home-aligned-template-fixture-390.png'});
  await page.setViewportSize({width:1440,height:900});const trigger=page.locator('.studio-home-template').first().getByRole('button',{name:'使用模板',exact:true});await trigger.click();await page.getByLabel('新应用名称',{exact:true}).fill('独立副本');await page.getByLabel('新应用名称',{exact:true}).press('Escape');await expect(page.getByRole('dialog')).toHaveCount(0);await expect(trigger).toBeFocused();
  await trigger.click();await page.getByLabel('新应用名称',{exact:true}).fill('独立副本');const keys:string[]=[];
  await page.route('**/api/studio/design-documents/*/use-template',async route=>{keys.push(route.request().headers()['idempotency-key']);if(keys.length===1)return route.fulfill({status:503,json:{message:'暂时无法创建，请重试'}});return route.fallback();});
  await page.getByRole('button',{name:'创建草稿',exact:true}).click();await expect(page.getByRole('alert')).toContainText('暂时无法创建');await expect(page.getByLabel('新应用名称',{exact:true})).toHaveValue('独立副本');await page.getByRole('button',{name:'创建草稿',exact:true}).click();await expect(page).toHaveURL(/#\/agents\/members\?/);
  expect(keys).toHaveLength(2);expect(keys[0]).toBeTruthy();expect(keys[1]).toBe(keys[0]);expect(writes.at(-1)?.body).toEqual({versionId:items[0].versionId,name:'独立副本'});expect(writes.some(item=>/runs|compile/.test(item.path))).toBe(false);
});

test('首页请求失败不伪装零统计或空模板，重试后恢复',async({page})=>{
  let failed=true;
  await page.route('**/api/studio/design-documents?**',async route=>failed?route.fulfill({status:503,json:{message:'受控读取失败'}}):route.fallback());
  await page.goto('/#P00');await expect(page.getByRole('button',{name:'重新加载模板',exact:true})).toBeVisible({timeout:15000});
  await expect(page.getByLabel('AI 对话首页统计').locator('b')).toHaveText(['—','—','—']);await expect(page.getByText('暂无可用模板',{exact:true})).toHaveCount(0);
  failed=false;await page.getByRole('button',{name:'重新加载模板',exact:true}).click();await expect(page.getByText('暂无可用模板',{exact:true})).toBeVisible();
  await page.locator('.studio-home-link').first().getByRole('button',{name:'重试',exact:true}).click();await expect(page.getByLabel('AI 对话首页统计').locator('b')).toHaveText(['0','0','0']);
});

test('手机首页：保存发布、固定旧会话、真实 JSON 卡片映射与双视口',async({page})=>{
  const contract=await mobileHomeFixture(page);await page.goto('/#P18');
  await page.getByRole('button',{name:'自定义首页',exact:true}).click();
  await expect(page.getByRole('button',{name:'返回首页模板',exact:true})).toBeVisible();
  await page.getByLabel('首页应用显示名称').fill('受控服务助手');await page.getByLabel('首屏文字',{exact:true}).fill('今天有什么需要协助？');await page.getByLabel('补充文字（选填）').fill('合同验收界面，不代表 Live 调用');await page.getByLabel('快捷提问（每行一条，最多 6 条）').fill('查询测试结果\n查看任务状态');await expect(page.getByText('关联结果卡片',{exact:true})).toHaveCount(0);
  await page.getByRole('button',{name:'保存草稿',exact:true}).click();await expect(page.getByText('已保存草稿 · d2',{exact:true})).toBeVisible();
  expect(contract.writes.map(item=>item.method)).toEqual(['POST','PATCH']);expect(contract.submissions.size).toBe(0);expect(contract.current?.document.cardVersionIds).toEqual([]);expect(contract.current?.document.applicationId).toBeNull();
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});await page.locator('.mh-config-scroll').evaluate(element=>element.scrollTop=0);await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/mobile-home-1440.png'});
  await page.getByRole('button',{name:'发布首页',exact:true}).click();await expect(page.getByRole('dialog',{name:'发布首页固定版本'})).toBeVisible();await page.keyboard.press('Escape');await expect(page.getByRole('button',{name:'发布首页',exact:true})).toBeFocused();
  await page.getByRole('button',{name:'发布首页',exact:true}).click();await page.getByRole('button',{name:'确认发布',exact:true}).click();await expect(page.getByRole('dialog')).toHaveCount(0);expect(contract.submissions.size).toBe(0);
  const frozenVersion=contract.current!.publishedVersionId;await page.getByRole('button',{name:'体验已发布首页',exact:true}).click();await expect(page).toHaveURL(/#\/experience\?home=/);
  await page.getByRole('button',{name:'查询测试结果',exact:false}).click();await expect(page.getByLabel('手机体验消息')).toHaveValue('查询测试结果');expect(contract.submissions.size).toBe(0);
  await page.getByRole('button',{name:'发送手机消息',exact:true}).click();await expect(page.locator('.experience-result-cards')).toContainText('接口返回的受控结果');
  const result=page.locator('.experience-result-cards');await expect(result.locator('dd')).toHaveText(['接口返回的受控结果','0','false','未提供','<img src=x onerror="window.__unsafeMobile=true">']);await expect(result.locator('img')).toHaveCount(0);await expect(page.getByText('SAMPLE-SHOULD-NEVER-RENDER',{exact:false})).toHaveCount(0);await expect(page.getByText('SAMPLE-MISSING-FALLBACK',{exact:false})).toHaveCount(0);
  const oldSession=[...contract.sessions.keys()][0];expect(contract.sessions.get(oldSession)?.presentation.versionId).toBe(frozenVersion);expect(await page.evaluate(()=>Reflect.get(window,'__unsafeMobile'))).toBeUndefined();
  await page.getByRole('tab',{name:'对话日志',exact:true}).click();await expect(page.locator('.mh-log-message')).toHaveCount(2);await page.getByRole('tab',{name:'执行链路',exact:true}).click();await expect(page.locator('.mh-event')).toHaveCount(1);await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/mobile-experience-1440.png'});
  await page.getByRole('button',{name:'修改首页配置',exact:true}).click();await page.getByLabel('首页应用显示名称').fill('新版本服务助手');await page.getByLabel('首屏文字',{exact:true}).fill('新版本欢迎文字');await page.getByRole('button',{name:'保存草稿',exact:true}).click();await expect(page.getByRole('button',{name:'发布首页',exact:true})).toBeEnabled();await page.getByRole('button',{name:'发布首页',exact:true}).click();await page.getByRole('button',{name:'确认发布',exact:true}).click();await expect(page.getByRole('dialog')).toHaveCount(0);
  expect(contract.current!.publishedVersionId).not.toBe(frozenVersion);
  await page.goto(`/#P17?home=${contract.ids.home}&session=${oldSession}`);await expect(page.locator('.mh-phone>header>strong')).toHaveText('受控服务助手');await expect(page.locator('.experience-result-cards')).toContainText('接口返回的受控结果');await page.reload();await expect(page.locator('.mh-phone>header>strong')).toHaveText('受控服务助手');expect(contract.submissions.size).toBe(1);
  await page.setViewportSize({width:390,height:844});expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(391);await page.getByRole('button',{name:'发送手机消息',exact:true}).scrollIntoViewIfNeeded();await expect(page.getByRole('button',{name:'发送手机消息',exact:true})).toBeInViewport();await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/mobile-experience-390.png'});
  await result.scrollIntoViewIfNeeded();await expect(result).toBeInViewport();await page.getByRole('button',{name:'新建会话',exact:true}).click();await page.getByRole('button',{name:'确认新建',exact:true}).click();await expect(page.locator('.mh-phone>header>strong')).toHaveText('新版本服务助手');await expect(page.getByRole('heading',{name:'新版本欢迎文字',exact:true})).toBeVisible();expect(contract.submissions.size).toBe(1);
  await page.goto(`/#P18?home=${contract.ids.home}`);await expect(page.getByRole('button',{name:'保存草稿',exact:true})).toBeInViewport();await page.getByLabel('快捷提问（每行一条，最多 6 条）').scrollIntoViewIfNeeded();await expect(page.getByLabel('快捷提问（每行一条，最多 6 条）')).toBeVisible();expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(391);await page.locator('.mh-editor-layout').evaluate(element=>element.scrollTop=0);await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/mobile-home-390.png'});
  expect(contract.writes.filter(item=>item.path.endsWith('/runs'))).toHaveLength(1);
});

test('手机体验提交未知：禁止再次生成，核对原提交复用固定会话与幂等键',async({page})=>{
  const contract=await mobileHomeFixture(page,{published:true,unknownFirstSubmit:true});await page.goto(`/#P17?home=${contract.ids.home}`);
  await page.getByLabel('手机体验消息').fill('仅提交一次的受控测试');await page.getByRole('button',{name:'发送手机消息',exact:true}).click();await expect(page.getByRole('alert')).toContainText('提交结果尚未确认');await expect(page.getByRole('button',{name:'发送手机消息',exact:true})).toBeDisabled();await expect(page.getByRole('button',{name:'新建会话',exact:true})).toBeDisabled();
  await expect(page.getByLabel('手机体验消息')).toHaveValue('仅提交一次的受控测试');expect(contract.submissions.size).toBe(1);await page.getByRole('button',{name:'核对原提交',exact:true}).click();await expect(page.getByLabel('手机体验消息')).toHaveValue('');await expect(page.locator('.experience-result-cards')).toContainText('接口返回的受控结果');
  const attempts=contract.writes.filter(item=>item.path.endsWith('/runs'));expect(attempts).toHaveLength(2);expect(attempts[0].headers['idempotency-key']).toBe(attempts[1].headers['idempotency-key']);expect(attempts[0].body).toEqual(attempts[1].body);expect(contract.submissions.size).toBe(1);expect(contract.sessions.size).toBe(1);
});

test('Skill 包编辑、真实保存合同、受控执行策略、详情导出与窄屏',async({page})=>{
  const writes=await fixture(page);await page.goto('/#agent?view=skills');
  await page.getByRole('button',{name:'新建脚本 Skill',exact:true}).click();
  await page.getByLabel('Skill 包标识').fill('report_review');await page.getByLabel('Skill 包用途').fill('受控测试：文件包编辑与后端摘要合同');
  await page.getByRole('button',{name:'Skill 执行环境',exact:true}).click();await page.getByRole('option',{name:'受控离线 Python 环境',exact:true}).click();
  await page.getByLabel('编辑 SKILL.md').fill('# 测试 Skill\n只允许读取授权输入。');
  await page.getByRole('button',{name:'添加包文件',exact:true}).click();await page.getByLabel('新文件相对路径').fill('../escape.py');await page.getByRole('button',{name:'添加',exact:true}).click();await expect(page.getByRole('dialog').getByRole('alert')).toContainText('合法相对路径');
  await page.getByLabel('新文件相对路径').fill('scripts/helper.py');await page.getByRole('button',{name:'添加',exact:true}).click();await page.getByLabel('编辑 scripts/helper.py').fill('def value():\n    return 0\n');
  await page.getByRole('navigation',{name:'Skill 包文件'}).getByRole('button',{name:'scripts/main.py',exact:true}).click();await page.getByLabel('编辑 scripts/main.py').fill('import json\nprint(json.dumps({"result": STUDIO_INPUT}, ensure_ascii=False))\n');
  await page.getByRole('button',{name:'结构校验',exact:true}).click();await expect(page.getByRole('status').filter({hasText:'包结构校验通过'})).toBeVisible();
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/skill-editor-1440.png'});
  await page.getByRole('button',{name:'保存 Skill 包',exact:true}).click();await expect(page.getByRole('status').filter({hasText:'Skill 包已归档并保存'})).toBeVisible();
  const payload=writes.find(item=>item.path==='/agent-skill-packages')?.body as SandboxPackageInput;expect(validateSandboxPackage(payload).manifest).toHaveLength(3);expect(payload.instructions).toBe('# 测试 Skill\n只允许读取授权输入。');expect(payload.policyVersionId).toBe('99999999-9999-4999-8999-999999999999');
  await expect(page.getByRole('heading',{name:'report_review',exact:true})).toBeVisible();await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/skills-1440.png'});
  await page.getByRole('button',{name:'查看详情',exact:true}).click();await expect(page.getByRole('dialog').getByText(payload.packageHash,{exact:true})).toBeVisible();
  const downloadPromise=page.waitForEvent('download');await page.getByRole('button',{name:'导出 JSON',exact:true}).click();expect((await downloadPromise).suggestedFilename()).toBe('report_review.json');
  await page.getByRole('button',{name:'另存为新 Skill',exact:true}).click();await expect(page.getByLabel('Skill 包标识')).toHaveValue('report_review_copy');
  await page.setViewportSize({width:390,height:844});await expect(page.getByRole('button',{name:'保存 Skill 包',exact:true})).toBeInViewport();
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(391);
  await page.getByLabel('编辑 SKILL.md').scrollIntoViewIfNeeded();await expect(page.getByLabel('编辑 SKILL.md')).toBeVisible();await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/skill-editor-390.png'});
  await page.getByRole('button',{name:'返回 Skills',exact:true}).click();await expect(page.getByRole('dialog',{name:'放弃未保存的 Skill 包？'})).toBeVisible();await page.getByRole('button',{name:'放弃编辑并返回',exact:true}).click();
  expect(writes.filter(item=>/invoke|execute|\/runs$/.test(item.path))).toHaveLength(0);
});

test('成员参数默认自定义，保存零值、留空、来源切换与思考模式限制',async({page})=>{
  const writes=await fixture(page),deploymentId='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
  const definitions=[
    {key:'temperature',label:'温度',type:'number',min:0,max:2,step:.1,disabledWhen:[{key:'thinking_mode',equals:'enabled',reason:'当前思考模式不支持调整温度'}]},
    {key:'top_p',label:'Top-p（核采样）',type:'number',min:0,max:1,step:.05},
    {key:'thinking_mode',label:'思考模式',type:'enum',options:['enabled','disabled']},
    {key:'max_tokens',label:'最大输出 Token',type:'integer',min:1,max:8192,step:1,advanced:true},
  ].map(item=>parameterDefinitionSchema.parse({...item,support:'supported',definitionVersion:1}));
  await page.route('**/api/deployments',route=>route.fulfill({json:[{id:deploymentId,name:'参数测试模型',config:{model:'controlled-model',capabilities:{operations:['chat'],parameters:definitions.map(item=>item.key)}}}]}));
  await page.route('**/api/agent-model-options',route=>route.fulfill({json:{items:[{id:deploymentId,available:true,reason:null}]}}));
  await page.route(`**/api/deployments/${deploymentId}/parameter-settings?operation=chat`,route=>route.fulfill({json:{deploymentId,operation:'chat',definitions,personalDefaults:{},resolvedParameters:{},omittedParameters:definitions.map(item=>item.key),parameterDefinitionVersion:1}}));
  await page.goto(`/#/agents/members?application=${appId}`);
  await page.getByRole('button',{name:'成员模型配置',exact:true}).click();
  await page.getByRole('option',{name:'参数测试模型 · controlled-model',exact:true}).click();
  for(const label of ['温度','Top-p（核采样）','思考模式'])await expect(page.getByRole('button',{name:`${label}来源`,exact:true})).toContainText('自定义');
  const temperature=page.getByLabel('温度数值',{exact:true});
  await expect(temperature).toBeEnabled();await expect(temperature).toHaveValue('');
  await expect(page.getByRole('button',{name:'思考模式',exact:true})).toContainText('选择值');
  expect(writes).toHaveLength(0);
  await page.getByRole('button',{name:'思考模式',exact:true}).scrollIntoViewIfNeeded();
  await page.screenshot({path:'output/playwright/studio-ui-20260927/member-parameters-custom.png'});
  await temperature.fill('0');
  await page.getByLabel('Top-p（核采样）数值',{exact:true}).fill('0.9');
  await page.getByRole('button',{name:'思考模式',exact:true}).click();await page.getByRole('option',{name:'disabled',exact:true}).click();
  const save=page.locator('.as-pane-footer').getByRole('button',{name:'保存并继续',exact:true});
  await save.click();await expect(page).toHaveURL(/#\/agents\/releases\?/);
  const saved=writes.find(item=>item.path.endsWith('/draft'))?.body.definition as {members:{parameterSettings:ParameterSettings}[]};
  expect(saved.members[0].parameterSettings).toEqual({temperature:{mode:'custom',value:0},top_p:{mode:'custom',value:.9},thinking_mode:{mode:'custom',value:'disabled'}});
  const resolved=resolveParameterSettings(definitions,{},saved.members[0].parameterSettings);
  expect(serializeChatParameters(resolved.parameters,'deepseek')).toEqual({temperature:0,top_p:.9,thinking:{type:'disabled'}});
  expect(resolved.omittedParameters).toContain('max_tokens');
  await page.goto(`/#/agents/members?application=${appId}`);await expect(temperature).toHaveValue('0');
  await page.getByRole('button',{name:'思考模式',exact:true}).click();await page.getByRole('option',{name:'enabled',exact:true}).click();
  await expect(temperature).toBeDisabled();await expect(page.getByText('当前思考模式不支持调整温度',{exact:true})).toBeVisible();
  await page.getByRole('button',{name:'思考模式',exact:true}).click();await page.getByRole('option',{name:'disabled',exact:true}).click();
  await temperature.fill('');await expect(temperature).toHaveValue('');
  await page.getByRole('button',{name:'Top-p（核采样）来源',exact:true}).click();await page.getByRole('option',{name:'默认',exact:true}).click();
  await page.getByRole('button',{name:'思考模式来源',exact:true}).click();await page.getByRole('option',{name:'默认',exact:true}).click();
  await save.click();await expect(page).toHaveURL(/#\/agents\/releases\?/);await page.goto(`/#/agents/members?application=${appId}`);
  await expect(page.getByRole('button',{name:'温度来源',exact:true})).toContainText('自定义');
  await expect(temperature).toHaveValue('');
  await expect(page.getByRole('button',{name:'Top-p（核采样）来源',exact:true})).toContainText('默认');
  await expect(page.getByRole('button',{name:'思考模式来源',exact:true})).toContainText('默认');
  expect(writes.filter(item=>/\/runs$/.test(item.path))).toHaveLength(0);
  await page.getByRole('button',{name:'思考模式来源',exact:true}).scrollIntoViewIfNeeded();
  await page.screenshot({path:'output/playwright/studio-ui-20260927/member-parameters-saved-modes.png'});
});

test('成员编辑刷新保留真实保存的值与 view 身份',async({page})=>{
  const writes=await fixture(page);
  for(const width of [1440,390]){
    await page.setViewportSize({width,height:900});await page.goto(`/#agent?view=member&application=${appId}`);
    await expect(page.getByLabel('系统提示词',{exact:true})).toBeVisible();await page.getByLabel('系统提示词',{exact:true}).fill(`刷新验证-${width}`);
    await page.locator('.as-pane-footer').getByRole('button',{name:'保存并继续',exact:true}).click();await expect(page).toHaveURL(/#\/agents\/releases\?/);
    await page.goto(`/#/agents/members?application=${appId}`);await page.reload();await expect(page).toHaveURL(new RegExp(`#/agents/members\\?application=${appId}`));await expect(page.getByLabel('系统提示词',{exact:true})).toHaveValue(`刷新验证-${width}`);
  }
  expect(writes.filter(item=>item.path.endsWith('/draft'))).toHaveLength(2);
});

test('Skill JSON 导入校验、归档失败保留文件与幂等键、不执行脚本',async({page})=>{
  const writes=await fixture(page);await page.goto('/#agent?view=skills');
  const payload=await buildSkillPackage({name:'imported_skill',description:'导入测试',policyVersionId:'99999999-9999-4999-8999-999999999999',entrypoint:'run.py',files:[{path:'SKILL.md',content:'# Imported\n不得联网'},{path:'run.py',content:'print(0)\n'}]},'dddddddd-dddd-4ddd-8ddd-dddddddddddd');
  await page.getByLabel('导入 Skill JSON 包').setInputFiles({name:'tampered.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify({...payload,packageHash:'0'.repeat(64)}))});await expect(page.getByRole('alert').filter({hasText:'摘要不匹配'})).toBeVisible();expect(writes).toHaveLength(0);
  await page.getByLabel('导入 Skill JSON 包').setInputFiles({name:'valid.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(payload))});await expect(page.getByLabel('Skill 包标识')).toHaveValue('imported_skill');await expect(page.getByLabel('编辑 SKILL.md')).toHaveValue('# Imported\n不得联网');
  const retries:string[]=[];await page.route('**/api/agent-skill-packages',async route=>{const body=route.request().postDataJSON() as SandboxPackageInput;retries.push(body.idempotencyKey);if(retries.length===1)return route.fulfill({status:503,contentType:'application/json',body:JSON.stringify({message:'私有对象存储暂不可用'})});return route.fallback();});
  await page.getByRole('button',{name:'保存 Skill 包',exact:true}).click();await expect(page.getByRole('alert').filter({hasText:'私有对象存储暂不可用'})).toBeVisible();await expect(page.getByLabel('编辑 SKILL.md')).toHaveValue('# Imported\n不得联网');await expect(page.getByText(/Skill 包已归档并保存/)).toHaveCount(0);
  await page.getByRole('button',{name:'保存 Skill 包',exact:true}).click();await expect(page.getByText(/Skill 包已归档并保存/)).toBeVisible();expect(retries).toHaveLength(2);expect(retries[0]).toBe(retries[1]);
  expect(writes.map(item=>item.path)).toEqual(['/agent-skill-packages']);
});

test('新版首页和 16 项导航：尺寸、数据状态、旧页面兼容',async({page})=>{
  await page.goto('/');await expect(page.getByRole('heading',{name:'从一个想法，构建你的专属 Agent'})).toBeVisible();
  const links=page.getByRole('navigation',{name:'工作台页面'}).getByRole('link');
  await expect(links).toHaveText(['首页','Agent 广场','模型广场','智能体验','Agent 操场','模板中心','AI 对话首页','卡片配置','Skills','MCP 管理','提示词模板','模型管理','记忆','知识服务','观测中心','租户与空间','系统设置']);
  expect((await page.getByTestId('studio-topbar').boundingBox())!.height).toBe(64);
  expect((await page.locator('.studio-sidebar').boundingBox())!.width).toBe(232);
  await expect(page.getByText('暂无运行记录',{exact:true})).toBeVisible();
  await page.getByRole('link',{name:'模型广场',exact:true}).click();await expect(page.getByTestId('chat-input')).toBeVisible();
  await page.getByTestId('chat-input').fill('切换菜单后保留的草稿');
  await page.getByRole('link',{name:'首页',exact:true}).click();await page.getByRole('link',{name:'模型广场',exact:true}).click();
  await expect(page.getByTestId('chat-input')).toHaveValue('切换菜单后保留的草稿');
  await page.getByRole('navigation',{name:'模型实验类型'}).getByRole('button',{name:'图像',exact:true}).click();await expect(page).toHaveURL(/#\/playground\/image$/);
  await page.getByRole('navigation',{name:'模型实验类型'}).getByRole('button',{name:'视频',exact:true}).click();await expect(page).toHaveURL(/#\/playground\/video$/);
});

test('首页真实接口合同：创建与保存，不自动提交模型运行',async({page})=>{
  const writes=await fixture(page);await page.goto('/#P00');
  await page.getByLabel('描述 Agent 创建需求').fill('客服草稿验收');await page.getByRole('button',{name:'创建 Agent',exact:true}).click();
  await page.getByRole('dialog').getByLabel('应用名称',{exact:true}).fill('首页手动草稿');await page.getByRole('button',{name:'创建智能体',exact:true}).click();
  await expect(page.getByText('智能体已创建，等待发布。请配置模型和系统提示词后调试。')).toBeVisible();
  await page.getByLabel('Agent 系统提示词',{exact:true}).fill('只回答当前账户授权范围内的问题。');
  await page.getByRole('button',{name:'保存 Agent',exact:true}).click();await expect(page.getByText('配置已保存，等待发布。未自动执行。')).toBeVisible();
  expect(writes.map(item=>item.path)).toEqual(['/agent-applications',`/agent-applications/${appId}/draft`]);
  expect(JSON.stringify(writes[1].body)).toContain('只回答当前账户授权范围内的问题。');
});

test('广场固定发布身份、租户管理与键盘搜索',async({page})=>{
  const writes=await fixture(page);await page.goto('/#P01');
  await page.getByRole('button',{name:'打开应用',exact:true}).click();await expect(page.getByText('version-fixture',{exact:true})).toBeVisible();
  await page.getByRole('button',{name:'开始体验',exact:true}).click();await expect(page).toHaveURL(/deployment=deployment-fixture/);
  await page.getByRole('link',{name:'租户与空间',exact:true}).click();await page.getByRole('button',{name:'成员与角色',exact:true}).click();
  await page.getByRole('button',{name:'编辑权限',exact:true}).click();await expect(page.getByRole('dialog')).toBeVisible();await page.getByRole('button',{name:'保存',exact:true}).click();
  expect(writes.at(-1)?.path).toBe(`/tenants/${tenantId}/workspaces/${workspaceId}/members/${userId}`);
  await page.getByRole('button',{name:'搜索 Agent、页面、资源',exact:true}).click();await expect(page.getByRole('dialog')).toBeVisible();
  await page.keyboard.press('Escape');await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(page.getByRole('button',{name:'搜索 Agent、页面、资源',exact:true})).toBeFocused();
});

test('项目空间创建、改名、按同租户账号邀请及手机号添加均提交正确作用域',async({page})=>{
  const writes=await fixture(page);await page.goto('/#P23');
  await page.getByRole('button',{name:'创建空间',exact:true}).click();
  await page.getByLabel('空间名称',{exact:true}).fill('研发项目');await page.getByRole('button',{name:'保存',exact:true}).click();
  await expect(page.getByRole('dialog')).toHaveCount(0);expect(writes.at(-1)?.body).toEqual({name:'研发项目'});expect(writes.at(-1)?.headers['idempotency-key']).toBeTruthy();
  await page.getByRole('button',{name:'修改空间名称：受控测试空间',exact:true}).click();await page.getByLabel('空间名称',{exact:true}).fill('新版名称');await page.getByRole('button',{name:'保存',exact:true}).click();
  await expect(page.getByRole('dialog')).toHaveCount(0);expect(writes.at(-1)?.path).toBe(`/tenants/${tenantId}/workspaces/${workspaceId}`);
  await page.getByRole('button',{name:'成员与角色',exact:true}).click();await page.getByRole('button',{name:'邀请成员',exact:true}).click();
  await expect(page.getByLabel('成员账户 ID',{exact:true})).toHaveCount(0);await page.getByLabel('搜索可邀请成员',{exact:true}).fill('1380');
  await page.getByRole('button',{name:'选择空间成员',exact:true}).click();await page.getByRole('option',{name:/13800000000/}).click();await page.getByRole('button',{name:'保存',exact:true}).click();
  await expect(page.getByRole('dialog')).toHaveCount(0);expect(writes.at(-1)).toMatchObject({path:`/tenants/${tenantId}/workspaces/${workspaceId}/members/${userId}`,body:{role:'member',enabled:true}});
  await page.getByRole('button',{name:'租户成员',exact:true}).click();await page.getByRole('button',{name:'添加成员',exact:true}).click();await page.getByLabel('成员手机号',{exact:true}).fill('13800000000');await page.getByRole('button',{name:'保存',exact:true}).click();
  await expect(page.getByRole('dialog')).toHaveCount(0);expect(writes.at(-1)).toMatchObject({path:`/tenants/${tenantId}/members`,body:{phone:'13800000000',role:'member'}});
});

test('390px 空间成员弹窗固定操作区可达，角色下拉保持键盘可用',async({page})=>{
  await page.setViewportSize({width:390,height:844});await page.goto('/#P23');
  await page.getByRole('button',{name:'成员与角色',exact:true}).click();await page.getByRole('button',{name:'邀请成员',exact:true}).click();
  const dialog=page.getByRole('dialog');await expect(dialog).toBeVisible();
  const box=await dialog.getByRole('button',{name:'保存',exact:true}).boundingBox();expect(box!.y+box!.height).toBeLessThan(844);
  await dialog.getByRole('button',{name:'成员角色',exact:true}).click();await page.keyboard.press('ArrowDown');await page.keyboard.press('Enter');
  await expect(dialog.getByRole('button',{name:'成员角色',exact:true})).toContainText('空间管理员');
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/tenant-invite-390.png'});
  await page.keyboard.press('Escape');await expect(dialog).toHaveCount(0);
});

test('四种视口不横向溢出，移动抽屉 Escape 与截图',async({page})=>{
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});
  for(const viewport of [{width:1440,height:900},{width:1280,height:800},{width:1024,height:768},{width:390,height:844}]){
    await page.setViewportSize(viewport);await page.goto('/#P00');await expect(page.getByRole('heading',{name:'从一个想法，构建你的专属 Agent'})).toBeVisible();
    const metrics=await page.evaluate(()=>({width:innerWidth,body:document.body.scrollWidth,root:document.documentElement.scrollWidth}));expect(metrics.body).toBeLessThanOrEqual(metrics.width+1);expect(metrics.root).toBeLessThanOrEqual(metrics.width+1);
    await page.screenshot({path:`output/playwright/studio-ui-20260927/screenshots/home-${viewport.width}.png`});
  }
  await page.getByRole('button',{name:'打开侧边栏',exact:true}).click();await expect(page.getByRole('dialog',{name:'工作台导航'})).toBeVisible();
  await page.keyboard.press('Escape');await expect(page.getByRole('dialog')).toHaveCount(0);
  await page.emulateMedia({reducedMotion:'reduce'});await page.getByRole('button',{name:'打开侧边栏',exact:true}).click();await page.getByRole('link',{name:'Agent 广场',exact:true}).click();
  await expect(page.getByRole('heading',{name:'受控发布应用',exact:true})).toBeVisible();await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('卡片真实接口合同：新建、字段、保存、版本、发布及安全预览',async({page})=>{
  const writes=await fixture(page);await page.goto('/#P25');
  await page.getByRole('button',{name:'新建卡片',exact:true}).first().click();await page.getByLabel('新卡片名称').fill('订单结果卡');await page.getByRole('button',{name:'创建并编辑',exact:true}).click();
  await expect(page).toHaveURL(/#\/cards\/edit\?id=/);await expect(page.getByLabel('卡片名称',{exact:true})).toHaveValue('订单结果卡');
  await page.getByLabel('预览样例 JSON').fill(JSON.stringify({result:'<img src=x onerror="window.__cardPwned=1">',count:0,enabled:false}));
  await page.getByRole('button',{name:'添加字段',exact:true}).click();await page.getByLabel('字段 2 标签').fill('数量');await page.getByLabel('字段 2 路径').fill('count');
  await expect(page.locator('.studio-card-preview-panel dd').nth(1)).toHaveText('0');
  await expect(page.locator('.studio-card-preview-panel img')).toHaveCount(0);expect(await page.evaluate(()=>Reflect.get(window,'__cardPwned'))).toBeUndefined();
  await page.getByLabel('预览样例 JSON').fill(JSON.stringify({result:'订单已受理（测试样例）',count:0,enabled:false}));
  await page.getByRole('button',{name:'保存草稿',exact:true}).click();await expect(page.getByText('已保存草稿 · d2')).toBeVisible();
  const save=writes.find(item=>item.headers['if-match']==='1');expect(save?.body).toMatchObject({kind:'result_card',fields:[{label:'结果',path:'result'},{label:'数量',path:'count'}],sampleData:{count:0,enabled:false}});expect(save?.headers['idempotency-key']).toBeTruthy();
  await page.getByRole('button',{name:'版本管理',exact:true}).click();await expect(page.getByRole('dialog',{name:'卡片版本管理'}).getByText('修订 d1',{exact:true})).toBeVisible();
  await page.getByRole('button',{name:'发布选中版本',exact:true}).click();await page.getByRole('button',{name:'确认发布',exact:true}).click();
  await expect(page.getByRole('dialog',{name:'发布固定卡片版本'})).toHaveCount(0);expect(writes.at(-1)?.body).toMatchObject({versionId:'77777777-7777-4777-8777-000000000002',expectedRevision:2});
  await page.getByRole('dialog',{name:'卡片版本管理'}).getByRole('button',{name:'关闭',exact:true}).click();
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});await page.locator('.studio-card-editor-fields').evaluate(element=>{element.scrollTop=0;});await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/card-editor-1440.png'});
  await page.getByRole('button',{name:'返回卡片配置',exact:true}).click();await expect(page.getByText('有已发布版本',{exact:true}).last()).toBeVisible();await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/cards-1440.png'});
  await page.getByRole('button',{name:'复制 订单结果卡',exact:true}).click();await expect(page.getByLabel('卡片名称',{exact:true})).toHaveValue('订单结果卡 副本');
  expect(writes.filter(item=>item.path==='/studio/design-documents')).toHaveLength(2);
  await page.setViewportSize({width:390,height:844});await expect(page.getByLabel('卡片名称',{exact:true})).toBeVisible();await page.getByLabel('预览样例 JSON').scrollIntoViewIfNeeded();await expect(page.getByLabel('预览样例 JSON')).toBeVisible();
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(391);await page.locator('.studio-card-editor-body').evaluate(element=>{element.scrollTop=0;});await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/card-editor-390.png'});await page.setViewportSize({width:1440,height:900});
  await page.getByLabel('卡片名称',{exact:true}).fill('尚未保存的私有修改');await page.getByRole('link',{name:'首页',exact:true}).click();await expect(page.getByRole('dialog',{name:'放弃未保存的修改？'})).toBeVisible();
  await page.getByRole('button',{name:'继续编辑',exact:true}).click();await expect(page.getByLabel('卡片名称',{exact:true})).toHaveValue('尚未保存的私有修改');
  await page.getByRole('button',{name:'返回卡片配置',exact:true}).click();await page.getByRole('button',{name:'放弃修改并离开',exact:true}).click();await expect(page.getByRole('heading',{name:'订单结果卡 副本',exact:true})).toBeVisible();
});

test('切换空间卸载私有草稿和缓存，不取消后台运行',async({page})=>{
  const writes=await fixture(page);await page.goto('/#P00');await page.getByLabel('描述 Agent 创建需求').fill('不能跨空间保留的首页草稿');await page.getByRole('button',{name:'创建 Agent',exact:true}).click();await page.getByRole('button',{name:'创建智能体',exact:true}).click();
  await page.getByLabel('Agent 系统提示词',{exact:true}).fill('旧空间未保存的私有内容');
  await page.getByRole('button',{name:'切换工作空间，当前受控测试空间',exact:true}).click();await page.getByRole('button',{name:/第二个测试空间/}).click();
  await page.getByRole('button',{name:'确认切换',exact:true}).click();await expect(page.getByRole('button',{name:'切换工作空间，当前第二个测试空间',exact:true})).toBeVisible();
  await expect(page.getByRole('heading',{name:'从一个想法，构建你的专属 Agent',exact:true})).toBeVisible();await expect(page.getByLabel('描述 Agent 创建需求')).toHaveValue('');
  expect(writes.filter(item=>item.path==='/me/context')).toHaveLength(1);expect(writes.some(item=>/cancel|stop/.test(item.path))).toBe(false);
});

test('新版关键业务页面截图与固定头部',async({page})=>{
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});
  for(const [hash,name] of [['P01','gallery'],['P23','tenants'],['P28','settings'],[`agent?view=member&application=${appId}`,'member'],[`agent?view=tests&application=${appId}`,'tests'],[`agent?view=releases&application=${appId}`,'releases']]){
    await page.goto(`/#${hash}`);await expect(page.getByTestId('studio-topbar')).toBeVisible();await expect(page.locator('.boot-state')).toHaveCount(0);
    await page.screenshot({path:`output/playwright/studio-ui-20260927/screenshots/${name}-1440.png`});
    expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(1441);
  }
});

test('卡片失败与取消：保留输入、拒绝危险路径、重试复用幂等键',async({page})=>{
  await page.goto('/#P25');await page.getByRole('button',{name:'新建卡片',exact:true}).first().click();await page.getByLabel('新卡片名称').fill('需要保留的输入');
  await page.keyboard.press('Escape');await expect(page.getByRole('dialog',{name:'放弃新卡片内容？'})).toBeVisible();await page.getByRole('button',{name:'继续填写',exact:true}).click();await expect(page.getByLabel('新卡片名称')).toHaveValue('需要保留的输入');
  await page.getByRole('button',{name:'创建并编辑',exact:true}).click();await page.getByLabel('字段 1 路径').fill('constructor.prototype');await page.getByRole('button',{name:'保存草稿',exact:true}).click();await expect(page.getByRole('alert')).toContainText('不允许访问对象原型');
  await page.getByLabel('字段 1 路径').fill('result');await page.getByLabel('用途说明').fill('服务端冲突时应保留');const keys:string[]=[];
  await page.route('**/api/studio/design-documents/*',async route=>{if(route.request().method()!=='PATCH')return route.fallback();keys.push(route.request().headers()['idempotency-key']);await route.fulfill({status:409,contentType:'application/json',body:JSON.stringify({message:'配置已被其他页面更新，请保留输入后刷新',code:'REVISION_CONFLICT'})});});
  await page.getByRole('button',{name:'保存草稿',exact:true}).click();await expect(page.getByRole('alert')).toContainText('配置已被其他页面更新');await expect(page.getByLabel('用途说明')).toHaveValue('服务端冲突时应保留');
  await page.getByRole('button',{name:'保存草稿',exact:true}).click();await expect.poll(()=>keys.length).toBe(2);expect(keys[0]).toBeTruthy();expect(keys[1]).toBe(keys[0]);
});

test('模板中心：从应用保存模板并复制为独立草稿',async({page})=>{
  const writes=await fixture(page);await page.goto('/#P26');await page.getByRole('button',{name:'从应用创建模板',exact:true}).click();await page.getByRole('button',{name:'来源应用',exact:true}).click();await page.getByRole('option',{name:'受控测试应用',exact:true}).click();await page.getByLabel('模板名称',{exact:true}).fill('受控客服模板');await page.getByLabel('用途说明',{exact:true}).fill('模板复制链路的受控合同验证');await page.getByRole('button',{name:'保存模板',exact:true}).click();
  await expect(page.getByRole('heading',{name:'受控客服模板',exact:true})).toBeVisible();const saved=writes.find(item=>item.path==='/studio/design-documents');expect(saved?.body).toMatchObject({kind:'application_template',name:'受控客服模板'});expect(saved?.headers['idempotency-key']).toBeTruthy();
  const definition=saved!.body.definition as {members:{deploymentId:string|null;skillVersionIds:string[];mcpConnectionIds:string[]}[]};expect(definition.members[0].deploymentId).toBeNull();expect(definition.members[0].skillVersionIds).toEqual([]);expect(definition.members[0].mcpConnectionIds).toEqual([]);
  await page.getByRole('button',{name:'预览',exact:true}).click();await expect(page.getByRole('dialog',{name:'受控客服模板'})).toBeVisible();await page.getByRole('button',{name:'关闭',exact:true}).click();
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/templates-1440.png'});
  await page.getByRole('button',{name:'使用模板',exact:true}).click();await page.getByLabel('新应用名称',{exact:true}).fill('复制得到的独立应用');await page.getByRole('button',{name:'创建草稿',exact:true}).click();await expect(page).toHaveURL(/#\/agents\/members\?/);
  expect(writes.at(-1)?.path).toBe('/studio/design-documents/88888888-8888-4888-8888-888888888888/use-template');expect(writes.at(-1)?.body).toEqual({versionId:'77777777-7777-4777-8777-000000000001',name:'复制得到的独立应用'});expect(writes.some(item=>/runs|compile/.test(item.path))).toBe(false);
});

test('三套已发布首页模板：直接体验、返回、无场景创建副本及未保存确认',async({page})=>{
  const contract=await mobileHomeFixture(page,{templates:true});await page.goto('/#/experience');
  await expect(page.locator('.mh-library-grid>article')).toHaveCount(3);
  await page.locator('.mh-library-grid>article').first().getByRole('button',{name:'直接使用',exact:true}).click();
  await expect(page).toHaveURL(/#\/experience\?home=/);
  await page.goBack();
  await expect(page).toHaveURL(/#\/experience$/);
  await expect(page.locator('.mh-library-grid>article')).toHaveCount(3);
  await page.goForward();
  await expect(page).toHaveURL(/#\/experience\?home=/);
  await expect(page.getByRole('button',{name:'发送手机消息',exact:true})).toBeDisabled();
  await expect(page.getByRole('button',{name:'对话智能体',exact:true})).toBeVisible();
  expect(contract.submissions.size).toBe(0);
  await page.getByRole('button',{name:'修改首页配置',exact:true}).click();
  await page.getByRole('button',{name:'使用模板并自定义',exact:true}).click();
  await expect(page.getByLabel('首页应用显示名称')).toHaveValue('简洁对话 副本');
  expect(contract.current?.document.applicationId).toBeNull();
  await page.getByRole('button',{name:'返回首页模板',exact:true}).click();
  await expect(page.locator('.mh-library-grid>article')).toHaveCount(4);
  await mkdir('output/playwright/studio-ui-20260927/screenshots',{recursive:true});
  await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/home-template-library-1440.png'});
  await page.setViewportSize({width:390,height:844});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(391);
  await page.screenshot({path:'output/playwright/studio-ui-20260927/screenshots/home-template-library-390.png'});
  await page.getByRole('button',{name:'编辑首页',exact:true}).click();
  await page.getByLabel('首页应用显示名称').fill('未保存的修改');
  await page.getByRole('button',{name:'返回首页模板',exact:true}).click();
  await expect(page.getByRole('dialog')).toContainText('未保存');
  expect(contract.submissions.size).toBe(0);
});

test('单智能体保存同步顶部和列表；多智能体由用户独立命名且不随成员更改',async({page})=>{
  const writes=await fixture(page);
  await page.goto(`/#/agents/members?application=${appId}`);
  await page.getByLabel('成员名称',{exact:true}).fill('智能客服助手“小智”');
  await page.locator('.as-pane-footer').getByRole('button',{name:'保存并继续',exact:true}).click();
  await expect(page).toHaveURL(/#\/agents\/releases\?/);
  await expect(page.locator('.as-header')).toContainText('智能客服助手“小智”');
  await page.reload();await expect(page.locator('.as-header')).toContainText('智能客服助手“小智”');
  await page.getByRole('button',{name:'返回应用',exact:true}).click();
  await expect(page.getByText('智能客服助手“小智”',{exact:true}).first()).toBeVisible();
  await page.goto(`/#/agents/members?application=${appId}`);
  await page.getByRole('button',{name:'添加成员',exact:true}).filter({visible:true}).click();
  await expect(page.getByLabel('应用名称',{exact:true})).toHaveValue('');
  const saves=writes.filter(item=>item.path.endsWith('/draft')).length;
  await page.locator('.as-pane-footer').getByRole('button',{name:'保存并继续',exact:true}).click();
  await expect(page.getByRole('alert')).toContainText('请填写应用名称');
  expect(writes.filter(item=>item.path.endsWith('/draft'))).toHaveLength(saves);
  await page.getByLabel('应用名称',{exact:true}).fill('售后服务团队');
  await page.getByLabel('成员名称',{exact:true}).fill('订单查询成员');
  await page.locator('.as-pane-footer').getByRole('button',{name:'保存并继续',exact:true}).click();
  await expect(page.locator('.as-header')).toContainText('售后服务团队');
  await page.goto(`/#/agents/members?application=${appId}`);
  await page.getByLabel('成员名称',{exact:true}).fill('再次修改成员');
  await page.locator('.as-pane-footer').getByRole('button',{name:'保存并继续',exact:true}).click();
  await expect(page.locator('.as-header')).toContainText('售后服务团队');
  expect(writes.filter(item=>item.path.endsWith('/draft')).at(-1)?.body.applicationName).toBe('售后服务团队');
  expect(writes.filter(item=>/\/runs$|\/publish$/.test(item.path))).toHaveLength(0);
});

test('图标内置和上传、保存转发布、一键发布、外部地址与密钥管理',async({page})=>{
  const writes=await fixture(page),assetId='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',keyId='cccccccc-cccc-4ccc-8ccc-cccccccccccc';
  let published=false,revoked=false,created=false;
  await page.route('**/api/agent-icons',route=>route.fulfill({json:{kind:'upload',assetId}}));
  await page.route(`**/api/agent-applications/${appId}/publish`,route=>{published=true;return route.fulfill({json:{ok:true}});});
  await page.route(`**/api/agent-applications/${appId}/releases`,route=>route.fulfill({json:{streamPath:`/agent/chat_stream/${workspaceId}/${appId}`,items:published?[{id:appId,applicationVersionId:appId,digestEvidence:'runtime-configuration-loaded'}]:[],deployment:published?{id:appId,revision:1,releaseId:appId,previousReleaseId:null}:null}}));
  const secret='ast_'+keyId+'_'+'a'.repeat(43);
  const key=()=>({id:keyId,name:'对外测试',mask:'ast_••••aaaaaa',applicationIds:[appId],expiresAt:'2027-01-01T00:00:00Z',revokedAt:revoked?'2026-09-27T00:00:00Z':null,lastUsedAt:null,createdAt:'2026-09-27T00:00:00Z'});
  await page.route('**/api/agent-api-keys',route=>{if(route.request().method()==='POST'){created=true;return route.fulfill({json:{...key(),secret}});}return route.fulfill({json:{items:created?[key()]:[]}});});
  await page.route(`**/api/agent-api-keys/${keyId}`,route=>{revoked=true;return route.fulfill({json:{ok:true}});});
  await page.goto(`/#/agents/members?application=${appId}`);
  await page.getByRole('button',{name:'选择图标',exact:true}).click();await page.getByRole('button',{name:'客服',exact:true}).click();
  await page.screenshot({path:'output/playwright/studio-ui-20260927/member-icon.png'});
  await page.getByRole('button',{name:'选择图标',exact:true}).click();await expect(page.getByRole('button',{name:'客服',exact:true})).toHaveAttribute('aria-pressed','true');
  await page.getByLabel('上传智能体图标').setInputFiles({name:'icon.png',mimeType:'image/png',buffer:Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==','base64')});
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await page.locator('.as-pane-footer').getByRole('button',{name:'保存并继续',exact:true}).click();await expect(page).toHaveURL(/#\/agents\/releases\?/);
  expect(JSON.stringify(writes.at(-1)?.body)).toContain(assetId);
  await page.getByRole('button',{name:'发布智能体',exact:true}).click();await expect(page.getByRole('status').filter({hasText:'发布成功'})).toBeVisible();
  await page.getByText('对外调用接口', { exact: true }).click();
  await expect(page.getByLabel('外部流式调用地址（POST）')).toHaveValue(new RegExp(`/agent/chat_stream/${workspaceId}/${appId}$`));
  await page.screenshot({path:'output/playwright/studio-ui-20260927/agent-published.png'});
  await page.getByRole('link',{name:'管理 API Key',exact:true}).click();
  await page.getByRole('button',{name:'创建 API Key',exact:true}).click();
  await page.getByLabel('密钥名称').fill('对外测试');await page.getByRole('dialog').getByRole('checkbox').check();
  await page.getByRole('button',{name:'创建密钥',exact:true}).click();await expect(page.getByLabel('新建 API Key（仅显示一次）')).toHaveValue(secret);
  await page.getByRole('button',{name:'已保存，关闭',exact:true}).click();await expect(page.getByLabel('新建 API Key（仅显示一次）')).toHaveCount(0);
  expect(await page.evaluate(()=>JSON.stringify(localStorage))).not.toContain(secret);
  await page.screenshot({path:'output/playwright/studio-ui-20260927/api-key-management.png'});
  await page.getByRole('button',{name:'撤销',exact:true}).click();await page.getByRole('button',{name:'确认撤销',exact:true}).click();await expect(page.getByText('已撤销',{exact:true})).toBeVisible();
});
