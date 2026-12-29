import { expect, test, type Page } from '@playwright/test';
import { uiFixture } from './ui-fixtures';

test.use({channel:'chromium'});
test.setTimeout(90000);
test.afterEach(async ({page}) => expect(await page.pageErrors()).toEqual([]));
const baseId = '11111111-1111-4111-8111-111111111111';
const docId = '22222222-2222-4222-8222-222222222222';
const skill = {id:'33333333-3333-4333-8333-333333333333',revision:'3',name:'条款统计'};
const base = {id:baseId, name:'售后服务手册',description:'适用于门店及线上订单',revision:'1',
  updatedAt:1797350400000, canManage:true, visibility:'tenant'};
const document = {id:docId, name:'售后政策.md',folder:'客服/退换货',revision:'1',chunkCount:2,
  size:128,updatedAt:base.updatedAt};
const chunks = [
  {index:0, startLine:1, endLine:2, page:0, heading:'适用范围', text:'以下条款适用于未拆封商品。'},
  {index:1, startLine:3, endLine:5, page:0, heading:'退货时限', text:'签收后七天内可以申请退货，附订单编号。'},
];
async function prepare(page: Page, readOnly = false, extraBases: (typeof base & {documentCount:number})[] = []) {
  await uiFixture(page);
  const created = readOnly || extraBases.length > 0;
  const state = {created, documents:created ? [document] : [] as typeof document[],
    writes:[] as {body:unknown; key:string}[], searches:[] as unknown[], visits:0};
  await page.route(url => url.pathname.startsWith('/api/knowledge-bases'), route => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/knowledge-bases'.length);
    const method = request.method();
    const headers = request.headers();
    const body = path === '/' + baseId + '/documents' ? {
      name:headers['x-knowledge-name'], folder:headers['x-knowledge-folder'], type:headers['content-type'],
      csrf:headers['x-studio-request'], bytes:request.postDataBuffer(),
    } : request.postData() ? request.postDataJSON() : null;
    const result = (json:unknown) => route.fulfill({json});
    const item = {...base,canManage:!readOnly,documentCount:state.documents.length};
    if (method !== 'GET' && !path.endsWith('/search')) state.writes.push({body,key:request.headers()['idempotency-key']});
    if (!path && method === 'POST') { state.created = true; return result(item); }
    if (!path) return result({items:state.created ? [item, ...extraBases] : extraBases,scripts:[skill],sandboxEnabled:true});
    if (path === '/' + baseId && method === 'DELETE') {state.created = false; return result({deleted:true});}
    if (path === '/' + baseId) {state.visits++; return result({base:item,documents:state.documents});}
    if (path === '/' + baseId + '/documents') { state.documents.push(document); return result(document); }
    if (path === '/' + baseId + '/search') {
      state.searches.push(body);
      return result({mode:body.mode==='auto'?'hybrid':body.mode,tookMs:4,hits:[{documentId:docId,name:document.name,revision:'1',chunk:chunks[1],
        score:1,bm25:1.45,similarity:0.5,lexicalRank:1,characterRank:1,exact:true}]});
    }
    const sourcePath = '/' + baseId + '/documents/' + docId;
    if (path === sourcePath && method === 'DELETE') {state.documents=[]; return result({deleted:true});}
    if (path === sourcePath) return result({document,chunks});
    if (path === sourcePath + '/analyze') return result({output:'命中 1 条',operationId:'operation'});
    if (path === sourcePath + '/original') return route.fulfill({contentType:'application/octet-stream',body:chunks[1].text});
    return route.fulfill({status:404,json:{code:'UNKNOWN_PATH'}});
  });
  await page.goto('/knowledge');
  return state;
}

async function shot(page: Page, scene: string, width: number, height: number) {
  await page.setViewportSize({width,height});
  await page.mouse.move(0,0);
  await page.screenshot({path:'output/playwright/kb-ui-knowledge/' + scene + '-' + width + '.png', animations:'disabled'});
  expect(await page.evaluate(() => globalThis.document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
  const overflow = await page.locator('.kb-directory .studio-directory-scroll').evaluateAll(
    nodes => nodes.filter(node => node.scrollWidth > node.clientWidth).length
  );
  expect(overflow).toBe(0);
}

test('知识图谱按库展示，点选实体可查看同片共现和原文', async ({page}) => {
  await prepare(page,true);
  await page.route('**/api/knowledge-bases/'+baseId+'/documents/'+docId+'/graph', route=>route.fulfill({json:{
    id:docId,chunkRevision:'1',chunks:[
      {index:0,entities:['线上商城','客服中心','售后服务部','未拆封商品'],keywords:['服务范围','签收','退换货']},
      {index:1,entities:['客服中心','售后服务部','订单编号','门店'],keywords:['七天退货','退货时限','签收','退运费']},
    ],
  }}));
  await page.goto('/knowledge/graph');
  const node=page.getByRole('button',{name:'实体 客服中心'});
  await expect(node).toBeVisible();
  await shot(page,'graph',1920,1080);
  await node.locator('circle').last().click();
  const panel=page.getByLabel('节点详情',{exact:true});
  await expect(panel.getByRole('heading',{name:'客服中心'})).toBeVisible();
  await expect(panel.getByRole('button',{name:'查看切片 #2'})).toContainText(chunks[1].text);
  await expect(page.locator('.kg-scene')).not.toHaveAttribute('data-transition','focus');
  await shot(page,'graph-details',1280,800);
  await shot(page,'graph-details',390,844);
  await expect(page.locator('.kg-counts')).toBeHidden();
  await panel.getByRole('button',{name:'关闭节点详情'}).click();
  await expect(panel).toBeHidden();
});

test('知识图谱合并连续缩放，旋转后查看节点并返回保留概览视角',async ({page})=>{
  const fixture=await prepare(page,true);
  for (let i=3;i<=6;i++) fixture.documents.push({...document,id:docId.slice(0,-1)+i,name:'政策 '+i});
  const entities=Array.from({length:120},(_,i)=>'服务点 '+i);
  await page.route('**/api/knowledge-bases/'+baseId+'/documents/*/graph',route=>route.fulfill({json:{
    id:route.request().url().split('/').at(-2),chunkRevision:'1',chunks:[{index:0,entities,keywords:[]}],
  }}));
  await page.goto('/knowledge/graph');
  const surface=page.locator('.kg-scene');
  await expect(surface.locator('[data-node]')).toHaveCount(92);
  const file=surface.getByRole('button',{name:'文档 售后政策.md'});
  const crossLinks=surface.locator('.kg-context');
  await expect(crossLinks).toHaveAttribute('d',/^M/);
  const home=await file.getAttribute('transform');
  const bounds=(await surface.boundingBox())!;
  await page.mouse.move(bounds.x+60,bounds.y+60);
  await page.mouse.down();
  await page.mouse.move(bounds.x+180,bounds.y+130,{steps:10});
  await expect(crossLinks).toHaveAttribute('d','');
  await page.mouse.up();
  await expect(crossLinks).toHaveAttribute('d',/^M/);
  await expect(file).not.toHaveAttribute('transform',home!);
  await expect(page.getByLabel('节点详情',{exact:true})).toHaveCount(0);
  const changes=await file.evaluate(async node=>{
    const svg=node.closest('svg')!;
    const bounds=svg.getBoundingClientRect();
    let writes=0;
    const counter=new MutationObserver(records=>{writes+=records.length;});
    counter.observe(node,{attributeFilter:['transform']});
    for (let i=0;i<48;i++) svg.dispatchEvent(new WheelEvent('wheel',{
      deltaY:-2,clientX:bounds.x+bounds.width/2,clientY:bounds.y+bounds.height/2,cancelable:true,
    }));
    const immediate=counter.takeRecords().length;
    await new Promise(requestAnimationFrame);
    counter.disconnect();
    return {immediate,writes};
  });
  expect(changes).toEqual({immediate:0,writes:1});
  await expect(surface).not.toHaveClass(/kg-interacting/);
  const rotated=await file.getAttribute('transform');
  await file.press('Enter');
  const panel=page.getByLabel('节点详情',{exact:true});
  await expect(panel).toBeVisible();
  await panel.getByRole('button',{name:'关闭节点详情'}).click();
  await expect(file).toHaveAttribute('transform',rotated!);
  await page.emulateMedia({reducedMotion:'reduce'});
  await page.getByRole('button',{name:'复位视角'}).click();
  await expect(file).toHaveAttribute('transform',home!);
  await expect(surface).not.toHaveClass(/kg-interacting/);
});

test('检索范围双栏搜索和指定文档能用于试算', async ({page}) => {
  const state=await prepare(page,true);
  await page.goto('/knowledge/test');
  await page.getByRole('button',{name:'选择知识库'}).click();
  const picker=page.getByRole('dialog');
  await picker.getByLabel('搜索知识库').fill('手册');
  await picker.getByLabel('搜索文档').fill('售后');
  await picker.getByLabel('选择文档 '+document.name).check();
  await shot(page,'search-scope',1920,1080);
  await shot(page,'search-scope',390,844);
  await picker.getByRole('button',{name:'确定'}).click();
  await page.getByLabel('检索词').fill('退货时限');
  await shot(page,'composer-focus',1280,800);
  await page.getByRole('button',{name:'检索',exact:true}).click();
  await expect.poll(()=>state.searches[0]).toMatchObject({documentIds:[docId]});
  expect(state.writes).toHaveLength(0);
});

test('知识库卡片和列表在宽窄屏均可筛选、切换并打开详情', async ({page}) => {
  const extraBases = [
    ['产品使用指南', '产品操作流程和使用说明。'],
    ['平台开发文档', '开发、部署与联调文档。'],
    ['品牌设计规范', '品牌色、字体与设计系统。'],
    ['销售常见问题', '销售团队常见咨询汇总。'],
    ['新员工入职培训和跨部门协作参考资料', ''],
  ].map(([name,description],i) => ({
    ...base, id:baseId.slice(0,-1) + (i+2), name, description, documentCount:i*3, canManage:i%2===1,
  }));
  const state = await prepare(page,false,extraBases);
  const directory = page.getByRole('region',{name:'知识库管理'});
  const cards = directory.getByRole('article');
  const table = directory.getByRole('table',{name:'知识库列表'});
  const button = (name:string) => directory.getByRole('button',{name,exact:true});
  const search = directory.getByRole('searchbox',{name:'搜索知识库'});
  const access = async (name:string) => {
    await button('知识库权限').click();
    await page.getByRole('option',{name,exact:true}).click();
  };
  await expect(cards).toHaveCount(6);
  await expect(cards.first()).toContainText('可管理');
  await expect(cards.last()).toContainText('只读');
  for (const [width,height] of [[1920,1080],[1440,900],[1024,768],[390,844]]) {
    await shot(page,'cards',width,height);
    for (const control of [search,button('知识库权限'),button('新建知识库'),button('知识库列表视图')]) {
      await expect(control).toBeInViewport({ratio:1});
    }
    await button('知识库列表视图').click();
    await expect(button('知识库列表视图')).toHaveAttribute('aria-pressed','true');
    await expect(table.getByRole('button',{name:'查看详情'})).toHaveCount(6);
    await shot(page,'list',width,height);
    if (width === 390) {
      await expect(table.getByRole('button',{name:'查看详情'}).nth(3)).toBeInViewport({ratio:1});
    }
    await button('知识库卡片视图').click();
    await expect(button('知识库卡片视图')).toHaveAttribute('aria-pressed','true');
  }
  const last = cards.last().getByRole('button',{name:/查看详情/});
  await last.scrollIntoViewIfNeeded();
  await expect(last).toBeInViewport({ratio:1});
  await expect(search).toBeInViewport();
  await access('只读');
  await expect(cards).toHaveCount(3);
  await search.fill('字体');
  await expect(cards).toHaveCount(1);
  await expect(cards).toContainText('品牌设计规范');
  await button('知识库列表视图').click();
  await expect(table.getByRole('button',{name:'查看详情'})).toHaveCount(1);
  await access('可管理');
  await expect(directory.getByText('没有匹配的知识库')).toBeVisible();
  await button('清除筛选').click();
  await expect(search).toHaveValue('');
  await expect(button('知识库权限')).toContainText('全部权限');
  await expect(table.getByRole('button',{name:'查看详情'})).toHaveCount(6);
  await access('可管理');
  await expect(table.getByRole('button',{name:'查看详情'})).toHaveCount(3);
  await search.fill('售后');
  await table.getByRole('button',{name:'查看详情'}).click();
  await expect(page.getByRole('button',{name:'检索测试'})).toBeInViewport();
  await page.getByRole('button',{name:'返回知识库',exact:true}).click();
  await expect(search).toHaveValue('售后');
  await expect(table.getByRole('button',{name:'查看详情'})).toHaveCount(1);
  expect(state.writes).toHaveLength(0);
});

test('自动查询策略在宽窄屏展示摘要并遵循减少动态效果偏好', async ({page}) => {
  await uiFixture(page);
  await page.emulateMedia({reducedMotion:'no-preference'});
  const embedding = {id:docId,version:1};
  const generation = {id:skill.id,version:1};
  const librarySummary = '退货政策和保修范围，包含门店及线上订单的售后服务。';
  const processing = {revision:'1', enabled:true, canConfigure:true, parentChild:true,
    multimodal:false,elastic:true,elasticConfigured:true,embedding,generation,librarySummary,
    enrichment:{queryRewrite:true,queryExpand:true,queryPolicy:{rewrite:'auto',expand:'auto',limit:2}},
    models:[{...embedding,embedding:true,name:'文档向量模型'},
      {...generation,chat:true,name:'知识检索与文本处理模型'}]};
  await page.route('**/api/knowledge-bases/'+baseId, route => route.fulfill({json:{
    base:{...base,documentCount:1},documents:[document],processing,
  }}));
  await page.goto('/knowledge?resource='+baseId+'&tab=query');
  const policy = page.locator('.kb-strategies');
  await expect(policy.getByLabel('查询模型')).toContainText('知识检索与文本处理模型');
  await expect(policy).toHaveCSS('animation-name','studio-item-in');
  for (const name of ['Query 改写','Query 扩写']) {
    await expect(policy.getByRole('checkbox',{name})).toBeChecked();
  }
  await expect(policy.getByText(librarySummary)).toBeHidden();
  await policy.getByText('知识库摘要',{exact:true}).click();
  await expect(policy.getByText(librarySummary)).toBeVisible();
  for (const [width,height] of [[1920,1080],[390,844]]) {
    await page.setViewportSize({width,height});
    await policy.scrollIntoViewIfNeeded();
    await page.screenshot({path:'output/playwright/kb-ui-knowledge/query-'+width+'.png',animations:'disabled'});
    expect((await policy.getByLabel('查询模型').boundingBox())?.height).toBeGreaterThanOrEqual(32);
    expect(await page.locator('.kb-query-scroll').evaluate(node => node.scrollWidth - node.clientWidth)).toBeLessThanOrEqual(1);
  }
  await page.emulateMedia({reducedMotion:'reduce'});
  await expect(policy).toHaveCSS('animation-name','none');
  await policy.getByRole('checkbox',{name:'Query 扩写'}).uncheck();
  await expect(policy.getByRole('checkbox',{name:'Query 改写'})).toBeChecked();
  await expect(page.getByRole('button',{name:'保存策略',exact:true})).toBeEnabled();
});

test('同租户建库、导入、检索、定位、分析与删除', async ({page}) => {
  const state = await prepare(page);
  const button = (name:string) => page.getByRole('button',{name,exact:true});
  await expect(page.getByText('暂无知识库')).toBeVisible();
  await shot(page,'empty',1440,900);
  await button('新建知识库').click();
  await expect(page.getByRole('dialog')).toHaveCSS('position','fixed');
  await page.getByLabel('知识库名称').fill(base.name);
  await page.getByLabel('描述',{exact:true}).fill(base.description);
  await shot(page,'create',1440,900);
  await shot(page,'create',390,844);
  await button('创建').click();
  const picking = page.waitForEvent('filechooser');
  await button('导入文档').click();
  const chooser = await picking;
  await expect(page.getByRole('heading',{name:'导入文档'})).toHaveCount(0);
  const buffer = Buffer.from(chunks.map(c=>c.text).join('\n'));
  await chooser.setFiles({name:document.name,mimeType:'text/markdown',buffer});
  await expect(page.getByRole('heading',{name:'导入文档'})).toBeVisible();
  await expect(page.locator('.kb-plan-files')).toContainText(document.name);
  await page.getByRole('textbox',{name:'文档目录'}).fill('  ' + document.folder + '  ');
  const chooseSize = (size:number) => page.getByLabel('导入文档文件').evaluate((input:HTMLInputElement, bytes) => {
    const selection = new DataTransfer();
    selection.items.add(new File([new ArrayBuffer(bytes)], '手册.pdf', {type:'application/pdf'}));
    input.files = selection.files;
    input.dispatchEvent(new Event('change',{bubbles:true}));
  },size);
  await chooseSize(50 * 1024 * 1024 + 1);
  await expect(button('开始导入')).toBeDisabled();
  await expect(page.getByRole('alert')).toContainText('超过 50 MiB');
  await button('移除 手册.pdf').click();
  await chooseSize(50 * 1024 * 1024);
  await expect(button('开始导入')).toBeEnabled();
  await button('移除 手册.pdf').click();
  await shot(page,'import',390,844);
  await shot(page,'import',1440,900);
  await button('开始导入').click();
  await expect(page.locator('.kb-file')).toContainText(document.name);
  await shot(page,'documents',1920,1080);
  await shot(page,'documents',390,844);
  await page.setViewportSize({width:1440,height:900});
  await button('检索测试').click();
  await page.getByLabel('检索词').fill('退货');
  await button('检索').click();
  await expect(page.locator('.kb-results')).toContainText('RRF');
  expect(state.searches).toEqual([{mode:'auto',query:'退货'}]);
  await shot(page,'search',1440,900);
  await shot(page,'search',390,844);
  await page.locator('.kb-hit').click();
  await expect(page.locator('article[data-match="true"]')).toContainText(chunks[1].text);
  await shot(page,'source',390,844);
  await shot(page,'source',1440,900);
  const download = page.waitForEvent('download');
  await page.getByText('下载原件').click();
  expect((await download).suggestedFilename()).toBe(document.name);
  await button('沙箱分析').click();
  await button('分析脚本').click();
  await page.getByRole('option',{name:/条款统计/}).click();
  await page.getByLabel('分析问题').fill('统计条款');
  await button('运行脚本').click();
  await expect(page.getByText('命中 1 条')).toBeVisible();
  expect(state.writes.map(w => w.body)).toEqual([
    {name:base.name,description:base.description},
    {name:encodeURIComponent(document.name),folder:encodeURIComponent(document.folder),
      type:'application/octet-stream',csrf:'1',bytes:buffer},
    {skillId:skill.id, revision:skill.revision, startIndex:1,count:1,question:'统计条款'},
  ]);
  await shot(page,'analysis',1440,900);
  await shot(page,'analysis',390,844);
  await expect(page.getByText('命中 1 条')).toBeInViewport();
  await button('关闭原文').click();
  await page.locator('.kb-tabs button').first().click();
  await button('删除 ' + document.name).click();
  await button('确认删除').click();
  await expect(page.getByText('还没有文档')).toBeVisible();
  await button('删除知识库').click();
  await button('确认删除').click();
  await expect(page.getByText('暂无知识库')).toBeVisible();
  const keys = state.writes.map(w => w.key);
  expect(new Set(keys).size).toEqual(5);
  expect(keys.every(key=>/^[a-f0-9-]{36}$/.test(key))).toBe(true);
});

test('其他工作空间只读，停留期间自动刷新', async ({page}) => {
  const state = await prepare(page,true);
  await expect(page.locator('.kb-directory .studio-app-card')).toContainText('只读');
  await shot(page,'directory',1920,1080);
  await shot(page,'directory',390,844);
  const samples = ['售后服务流程.md','退换货政策.pdf','门店服务网点.csv','售后补偿标准.docx','客户咨询记录.txt','客服操作指南.md','订单信息整理.csv'];
  state.documents = Array.from({length:28}, (_,i)=>({...document,name:samples[i%samples.length],
    folder:['客服/退换货','客服/国内订单','客服/跨境订单','客服/自营门店'][Math.floor(i/samples.length)],
    chunkCount:i+2, size:1024*(i+1)*6, id:document.id.slice(0,-2) + String(i).padStart(2,'0')}));
  await page.getByRole('button',{name:'查看详情'}).click();
  await expect(page.locator('.kb-file')).toHaveCount(28);
  await shot(page,'files',1920,1080);
  await shot(page,'files',1440,900);
  await shot(page,'files',390,844);
  await page.locator('.kb-file').last().scrollIntoViewIfNeeded();
  await expect(page.locator('.kb-file').last()).toBeInViewport();
  await expect(page.getByRole('button',{name:'检索测试'})).toBeInViewport();
  await expect(page.getByText('导入文档')).toHaveCount(0);
  await expect(page.locator('.kb-space [aria-label^="删除"]')).toHaveCount(0);
  state.documents=[];
  await expect(page.getByText('还没有文档')).toBeVisible({timeout:8500});
  expect(state.visits).toBeGreaterThanOrEqual(2);
  expect(state.writes).toHaveLength(0);
});
