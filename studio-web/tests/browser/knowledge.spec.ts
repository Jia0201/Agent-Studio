import { expect, test, type Page } from '@playwright/test';
import { uiFixture } from './ui-fixtures';

test.use({channel:'chromium'});
test.setTimeout(90000);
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
async function prepare(page: Page, readOnly = false) {
  await uiFixture(page);
  const state = {created:readOnly, documents:readOnly ? [document] : [] as typeof document[],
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
    if (!path) return result({items:state.created ? [item] : [],scripts:[skill],sandboxEnabled:true});
    if (path === '/' + baseId && method === 'DELETE') {state.created = false; return result({deleted:true});}
    if (path === '/' + baseId) {state.visits++; return result({base:item,documents:state.documents});}
    if (path === '/' + baseId + '/documents') { state.documents.push(document); return result(document); }
    if (path === '/' + baseId + '/search') {
      state.searches.push(body);
      return result({mode:body.mode,tookMs:4,hits:[{documentId:docId,name:document.name,revision:'1',chunk:chunks[1],
        score:1,bm25:1.45,similarity:0.5,lexicalRank:1,characterRank:1,exact:true}]});
    }
    const sourcePath = '/' + baseId + '/documents/' + docId;
    if (path === sourcePath && method === 'DELETE') {state.documents=[]; return result({deleted:true});}
    if (path === sourcePath) return result({document,chunks});
    if (path === sourcePath + '/analyze') return result({output:'命中 1 条',operationId:'operation'});
    if (path === sourcePath + '/original') return route.fulfill({contentType:'application/octet-stream',body:chunks[1].text});
    return route.fulfill({status:404,json:{code:'UNKNOWN_PATH'}});
  });
  page.on('pageerror', error => console.error('浏览器错误',error.message));
  await page.goto('/knowledge');
  return state;
}

async function shot(page: Page, scene: string, width: number, height: number) {
  await page.setViewportSize({width,height});
  await page.screenshot({path:'output/playwright/knowledge-' + scene + '-' + width + '.png', animations:'disabled'});
  expect(await page.evaluate(() => globalThis.document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
}

test('同租户建库、导入、检索、定位、分析与删除', async ({page}) => {
  const state = await prepare(page);
  const button = (name:string) => page.getByRole('button',{name,exact:true});
  await button('新建知识库').click();
  await expect(page.getByRole('dialog')).toHaveCSS('position','fixed');
  await page.getByLabel('知识库名称').fill(base.name);
  await page.getByLabel('描述',{exact:true}).fill(base.description);
  await button('创建').click();
  await button('导入文档').click();
  await expect(page.getByText(/每份不超过 50 MiB/)).toBeVisible();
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
  await chooseSize(50 * 1024 * 1024);
  await expect(button('开始导入')).toBeEnabled();
  const buffer = Buffer.from(chunks.map(c=>c.text).join('\n'));
  await page.getByLabel('导入文档文件').setInputFiles({name:document.name, mimeType:'text/markdown', buffer});
  await button('开始导入').click();
  await expect(page.locator('.kb-file')).toContainText(document.name);
  await shot(page,'documents',1920,1080);
  await shot(page,'documents',390,844);
  await page.setViewportSize({width:1440,height:900});
  await button('检索测试').click();
  await page.getByLabel('检索词').fill('退货');
  await button('检索').click();
  await expect(page.locator('.kb-hit')).toContainText('RRF');
  expect(state.searches).toEqual([{mode:'hybrid',limit:5,query:'退货'}]);
  await shot(page,'search',1440,900);
  await page.locator('.kb-hit').click();
  await expect(page.locator('article[data-match="true"]')).toContainText(chunks[1].text);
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
  await expect(page.getByText('暂无 知识库')).toBeVisible();
  const keys = state.writes.map(w => w.key);
  expect(new Set(keys).size).toEqual(5);
  expect(keys.every(key=>/^[a-f0-9-]{36}$/.test(key))).toBe(true);
});

test('其他工作空间只读，停留期间自动刷新', async ({page}) => {
  const state = await prepare(page,true);
  await expect(page.locator('.rw-card')).toContainText('只读');
  await shot(page,'directory',1920,1080);
  await shot(page,'directory',390,844);
  state.documents = Array.from({length:28}, (_,i)=>({...document,name:'文档 ' + (i + 1) + '.md',
    id:document.id.slice(0,-2) + String(i).padStart(2,'0')}));
  await page.getByRole('button',{name:'查看详情'}).click();
  await expect(page.locator('.kb-file')).toHaveCount(28);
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
