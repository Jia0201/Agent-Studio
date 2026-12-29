// @vitest-environment jsdom
import { act, type ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { apiResponse } from '@/shared/api/client';
import { CitedAnswer } from './CitedAnswer';
import KnowledgePage from './KnowledgePage';
import KnowledgeActivity from './KnowledgeActivity';
import { AgentSidebar } from '@/layout/AgentSidebar';
import { KnowledgeItems } from './KnowledgeItems';
import { KnowledgeBinding } from './KnowledgeBinding';
import { fileProblem } from './Manage';
import { withChoices, fileDraft, fileSettings } from './UploadProcessing';
import { queryImage } from './SearchTab';
import { useRequest, type Citation } from './api';

const baseId = '11111111-1111-4111-8111-111111111111';
const documentId = '22222222-2222-4222-8222-222222222222';
const citation: Citation = {baseId,documentId,name:'售后条款.md',revision:'2',number:1,
  chunk:{index:1,page:0,startLine:3,endLine:7,heading:'退款'}};
const original = {document:{id:documentId,revision:'2'},chunks:[
  {...citation.chunk,index:0,text:'第一段'}, {...citation.chunk,text:'退款政策原文'},
]};
let root: Root;
let host: HTMLDivElement;
let client: QueryClient;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']});
  client = new QueryClient({defaultOptions:{queries:{gcTime:0,retry:false}}});
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});
afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});
async function flush(action?:()=>void) {
  await act(async () => { action?.(); await vi.advanceTimersByTimeAsync(20); });
  await act(async () => { await vi.advanceTimersByTimeAsync(20); });
}
const render = (children:ReactNode) => flush(() => root.render(
  <QueryClientProvider client={client}>{children}</QueryClientProvider>));
const click = (selector:string) => flush(() => document.querySelector<HTMLButtonElement>(selector)!.click());

it.each([12, 24, 48])('知识库每页 %i 项，切换到列表视图保留第二页', async size => {
  const initial = location.href;
  const items = Array.from({length:size + 1}, (_, i) => ({
    id:String(i), name:'资料' + i, canManage:true, documentCount:1,
    description:'资料', updatedAt:1, revision:'1', visibility:'tenant',
  }));
  vi.stubGlobal('fetch', async () => Response.json({items, scripts:[], sandboxEnabled:false}));
  try {
    history.replaceState(null, '', size === 12 ? '/knowledge' : '/knowledge?pageSize=' + size);
    await render(<KnowledgePage/>);
    expect(host.querySelectorAll('.studio-app-card')).toHaveLength(size);
    expect(host.querySelector('.studio-directory-scroll + .directory-pagination')?.textContent).toContain('1 / 2');
    await click('[aria-label="知识库下一页"]');
    await click('[aria-label="知识库列表视图"]');
    expect(host.querySelectorAll('.kb-list tbody tr')).toHaveLength(1);
    expect(host.querySelector('.kb-list-name')?.textContent).toContain('资料' + size);
    expect(host.querySelector('.directory-pagination')?.textContent).toContain('2 / 2');
  } finally {
    history.replaceState(null, '', initial);
  }
});

it('切换工作空间后保留新目录和只读权限，丢弃旧空间迟到的响应', async () => {
  const catalog = (name:string, canManage:boolean) => Response.json({items:[{
    id:baseId, name, canManage, documentCount:1, description:'资料', updatedAt:1, revision:'1', visibility:'tenant',
  }], scripts:[], sandboxEnabled:false});
  let resolveOld!: (response:Response)=>void;
  const old = new Promise<Response>(resolve => {resolveOld = resolve;});
  const fetch = vi.fn().mockReturnValueOnce(old).mockResolvedValueOnce(catalog('新空间资料', false));
  vi.stubGlobal('fetch',fetch);
  client.setQueryData(['actor'], {userId:'user', workspaceId:'first'});
  await render(<KnowledgePage key="first"/>);
  expect(host.querySelector('[aria-label="正在读取知识库"]')).not.toBeNull();
  client.setQueryData(['actor'], {userId:'user', workspaceId:'second'});
  await render(<KnowledgePage key="second"/>);
  expect(host.querySelector('.studio-app-card')?.textContent).toContain('新空间资料');
  await flush(() => resolveOld(catalog('旧空间资料', true)));
  await click('[aria-label="知识库列表视图"]');
  const list = host.querySelector('.kb-list')?.textContent;
  expect(list).toContain('新空间资料');
  expect(list).toContain('只读');
  expect(list).not.toContain('旧空间资料');
  expect(list).not.toContain('可管理');
  expect(fetch).toHaveBeenCalledTimes(2);
});

it('仅手动打开引用时获取原文，定位到对应片段，版本失效不回显已读内容', async () => {
  const fetch = vi.fn()
    .mockResolvedValueOnce(Response.json(original))
    .mockResolvedValueOnce(Response.json({...original,document:{id:documentId,revision:'3'}}));
  vi.stubGlobal('fetch',fetch);
  await render(<CitedAnswer text={'申请退货[1]；未授权的来源[2]。'} citations={[citation]} disableLinks/>);
  expect(fetch).not.toHaveBeenCalled();
  expect(host.querySelectorAll('.kb-inline')).toHaveLength(1);
  await click('.kb-inline');
  expect(fetch.mock.calls[0][0]).toBe('/api/knowledge-bases/' + baseId + '/documents/' + documentId);
  expect(document.querySelector('[data-match="true"]')?.textContent).toContain('退款政策原文');
  await click('[aria-label="关闭原文"]');
  await click('.kb-citations button');
  expect(fetch).toHaveBeenCalledTimes(2);
  expect(document.querySelector('[role="dialog"]')?.textContent).toContain('引用位置已不可用');
  expect(document.body.textContent).not.toContain('退款政策原文');
});
it('团队非入口成员不能添加挂载，允许解除原有挂载', async () => {
  vi.stubGlobal('fetch',async () => Response.json({items:[
    {id:baseId,revision:'3',name:'资料一',documentCount:1},
    {id:documentId,revision:'2',name:'资料二',documentCount:2},
  ]}));
  const onChange = vi.fn();
  await render(<KnowledgeBinding value={[{id:baseId,revision:'3'}]} locked={false} blocked onChange={onChange}/>);
  expect(host.querySelector<HTMLInputElement>('[aria-label="挂载 资料二"]')?.disabled).toBe(true);
  await click('[aria-label="挂载 资料一"]');
  expect(onChange).toHaveBeenCalledWith([]);
});
it('脚本执行结果未知时禁止重发，保留请求编号', async () => {
  function Operation() {
    const request = useRequest();
    return <button onClick={() => void request.submit('/knowledge-bases/test',{})}>{request.error || '运行'}</button>;
  }
  const fetch = vi.fn().mockResolvedValue(Response.json({code:'SKILL_EXECUTION_UNKNOWN'},{status:409}));
  vi.stubGlobal('fetch',fetch);
  await render(<Operation/>);
  await click('button');
  await click('button');
  expect(fetch).toHaveBeenCalledTimes(1);
  expect(host.textContent).toContain('请求编号 ' + fetch.mock.calls[0][1].headers.get('Idempotency-Key'));
});
it('允许五种文档和 PNG、JPEG 图片，空文件和超限文档不能提交', () => {
  for (const ext of ['txt','md','csv','PDF','docx','png','JPG','jpeg'])
    expect(fileProblem(new File(['ok'],'资料.'+ext))).toBe('');
  expect(fileProblem(new File(['ok'],'资料.js'))).toBeTruthy();
  expect(fileProblem(new File(['ok'],'图.svg'))).toBeTruthy();
  expect(fileProblem(new File([],'空文档.txt'))).toBeTruthy();
  expect(fileProblem({name:'文档.pdf',size:50 * 1024 * 1024})).toBe('');
  expect(fileProblem({name:'超限.pdf',size:50 * 1024 * 1024 + 1})).toContain('50 MiB');
});
it.each(['  指南/退换货 + 质保  ','  '])('直接提交二进制文件，目录为「%s」', async folder => {
  const file = new File([new Uint8Array([0,255,128,37,65])], '手册 + 100%.pdf',{type:'application/pdf'});
  const path = '/knowledge-bases/' + baseId + '/documents';
  function Upload() {
    const request = useRequest();
    return <button onClick={() => void request.upload(path,file,folder)}>导入</button>;
  }
  const fetch = vi.fn().mockResolvedValue(Response.json({id:documentId}));
  vi.stubGlobal('fetch',fetch);
  await render(<Upload/>);
  await click('button');
  expect(fetch).toHaveBeenCalledTimes(1);
  const [url,init] = fetch.mock.calls[0];
  expect(url).toBe('/api' + path);
  expect(init.method).toBe('POST');
  expect(init.body).toBe(file);
  expect(init.headers.get('Content-Type')).toBe('application/octet-stream');
  expect(init.headers.get('X-Knowledge-Name')).toBe(encodeURIComponent(file.name));
  expect(init.headers.get('X-Knowledge-Folder')).toBe(folder.trim() ? encodeURIComponent(folder.trim()) : null);
  expect(init.headers.get('X-Studio-Request')).toBe('1');
  expect(init.headers.get('Idempotency-Key')).toMatch(/^[a-f0-9-]{36}$/);
});
it('仅带显式类型的 Blob 保留类型，其他正文沿用默认 JSON 或表单行为', async () => {
  const fetch = vi.fn().mockResolvedValue(Response.json({}));
  vi.stubGlobal('fetch',fetch);
  const headers = {'Content-Type':'application/octet-stream'};
  await apiResponse('/test',{method:'POST',headers,body:new Blob(['text'])});
  await apiResponse('/test',{method:'POST',body:new Blob(['text'])});
  await apiResponse('/test',{method:'POST',headers,body:'{}'});
  await apiResponse('/test',{method:'POST',body:new FormData()});
  expect(fetch.mock.calls.map(([,init])=>init.headers.get('Content-Type'))).toEqual([
    'application/octet-stream','application/json','application/json',null,
  ]);
});

const detailPath = '/api/knowledge-bases/' + baseId;
const doc = {
  ...original.document, name:'退款.md', folder:'', chunkCount:2, updatedAt:1, size:120, indexStatus:'outdated',
};
const base = {
  id:baseId, name:'售后', canManage:true, documentCount:1, description:'', updatedAt:1, revision:'1', visibility:'workspace',
};
const processing = {
  autoQuerySupported:true,
  revision:'5', canConfigure:true, enabled:true, parentChild:true, multimodal:true, elastic:false, elasticConfigured:false,
  embedding:{id:'embed',version:2}, vision:{id:'vision',version:3},
  models:[
    {id:'embed',version:2,name:'语义向量',embedding:true},
    {id:'vision',version:3,name:'图片助手',vision:true},
    {id:'rerank',version:1,name:'文本重排',rerank:true},
  ],
};
const detail = {base, documents:[doc], processing};
const documentPath = detailPath + '/documents/' + documentId;
async function workspace(response:{base:typeof base; documents:(typeof doc)[]; processing:Partial<typeof processing>} = detail,
  custom?:(path:string,init:RequestInit)=>Response) {
  const fetch = vi.fn(async (path:string,init:RequestInit) => {
    if (path === detailPath) return Response.json(response);
    if (path === '/api/knowledge-bases') return Response.json({items:[response.base],scripts:[],sandboxEnabled:false});
    return custom?.(path,init) ?? Response.json({},{status:404});
  });
  vi.stubGlobal('fetch', fetch);
  history.replaceState(null, '', '/knowledge?resource=' + baseId);
  try {await render(<KnowledgePage/>);}
  finally {history.replaceState(null, '', '/knowledge');}
  return fetch;
}
const enter = (selector:string, value:string) => flush(() => {
  const field = document.querySelector<HTMLInputElement|HTMLTextAreaElement>(selector)!;
  Object.getOwnPropertyDescriptor(Object.getPrototypeOf(field),'value')!.set!.call(field,value);
  field.dispatchEvent(new Event('input',{bubbles:true}));
});
const openSettings = async () => {
  history.replaceState(null, '', '/knowledge?resource=' + baseId);
  expect(host.textContent).not.toContain('检索与排序设置');
  await click('[aria-label="查询策略"]');
  expect(location.search).toContain('tab=query');
  expect(document.querySelector('[role="dialog"]')).toBeNull();
};
const openSearch = () => click('[aria-label="检索测试"]');

async function directory(item = base, custom?:(path:string,init:RequestInit)=>Response) {
  const fetch = vi.fn(async (path:string, init:RequestInit) => {
    if (path === '/api/knowledge-bases') return Response.json({items:[item],scripts:[],sandboxEnabled:false});
    return custom?.(path, init) ?? Response.json({}, {status:404});
  });
  vi.stubGlobal('fetch', fetch);
  history.replaceState(null, '', '/knowledge');
  await render(<KnowledgePage/>);
  return fetch;
}
const submitBase = '.kb-modal button[type="submit"]';
const selectFile = (...files:File[]) => flush(() => {
  const field = document.querySelector<HTMLInputElement>('[aria-label="导入文档文件"]')!;
  Object.defineProperty(field,'files',{value:files,configurable:true});
  field.dispatchEvent(new Event('change',{bubbles:true}));
});

it('知识库卡片保留更新时间，快捷操作和可选文本不会误打开详情', async () => {
  const open = vi.fn();
  const manage = vi.fn();
  await render(<KnowledgeItems view="cards" items={[{...base, visibility:'workspace'}]} onOpen={open} onManage={manage}/>);
  const footer = host.querySelector('.directory-card-footer')!;
  expect([...footer.querySelectorAll('.studio-card-quick-actions button')].map(btn => btn.getAttribute('aria-label')))
    .toEqual(['导入文档 · 售后', '编辑知识库 · 售后', '删除知识库 · 售后']);
  expect(footer.querySelector('.studio-card-quick-actions + button')?.getAttribute('aria-label')).toBe('查看详情 · 售后');
  expect(footer.firstElementChild).toBe(footer.querySelector('time'));
  expect(footer.querySelector('time')?.textContent).toContain('更新于');
  await click('.studio-card-icon-btn--danger');
  expect(manage).toHaveBeenCalledWith({id:base.id, action:'delete'});
  await click('.studio-app-card > p');
  await click('.studio-app-card footer time');
  expect(open).not.toHaveBeenCalled();
  await click('.studio-app-card');
  await click('.studio-card-open-btn');
  expect(open).toHaveBeenCalledTimes(2);
  expect(open).toHaveBeenLastCalledWith(base.id);
});

it.each([undefined, '6'])('从卡片直接编辑名称和描述，保留原可见范围，校验编辑版本 %s', async editRevision => {
  const item = {...base, description:'初始描述', editRevision};
  const fetch = await directory(item, () => {
    Object.assign(item, {name:'新名称',description:'新描述',editRevision:'7'});
    return Response.json(item);
  });
  await click('[aria-label="编辑知识库 · 售后"]');
  expect(document.querySelector<HTMLInputElement>('[aria-label="知识库名称"]')?.value).toBe('售后');
  expect(document.querySelector<HTMLTextAreaElement>('[aria-label="描述"]')?.value).toBe('初始描述');
  expect(document.querySelector<HTMLFieldSetElement>('.kb-visibility')?.disabled).toBe(true);
  expect(document.querySelector<HTMLButtonElement>(submitBase)?.disabled).toBe(true);
  await enter('[aria-label="知识库名称"]','  ');
  expect(document.querySelector<HTMLButtonElement>(submitBase)?.disabled).toBe(true);
  await enter('[aria-label="知识库名称"]','  新名称 ');
  await enter('[aria-label="描述"]','新描述 ');
  await click(submitBase);
  const posts = fetch.mock.calls.filter(([,init]) => init.method === 'POST');
  expect(posts).toHaveLength(1);
  expect(posts[0][0]).toBe(detailPath + '/edit');
  expect(JSON.parse(String(posts[0][1].body))).toEqual({name:'新名称',description:'新描述',revision:editRevision ?? '1'});
  expect((posts[0][1].headers as Headers).get('Idempotency-Key')).toBeTruthy();
  expect(document.querySelector('.kb-modal')).toBeNull();
  expect(host.textContent).toContain('新名称');
});

it('列表编辑草稿受离开确认保护，自动刷新发现其他人已保存时不覆盖新版本', async () => {
  const fetch = await directory();
  await click('[aria-label="编辑知识库 · 售后"]');
  await enter('[aria-label="描述"]','待保存');
  await click('.kb-modal [aria-label="关闭"]');
  expect(document.querySelector('.studio-confirm-dialog')?.textContent).toContain('放弃未保存的修改');
  await click('.studio-confirm-dialog button');
  await flush(() => client.setQueryData(['knowledge',undefined,undefined,'catalog'],
    {items:[{...base, editRevision:'2',description:'其他修改'}],scripts:[],sandboxEnabled:false}));
  expect(document.querySelector<HTMLTextAreaElement>('[aria-label="描述"]')?.value).toBe('待保存');
  expect(document.querySelector('.kb-modal [role="alert"]')?.textContent).toContain('知识库已变更');
  expect(document.querySelector<HTMLButtonElement>(submitBase)?.disabled).toBe(true);
  await click(submitBase);
  expect(fetch.mock.calls.some(([,init]) => init.method === 'POST')).toBe(false);
});

it('列表导入读取加工设置，多次选取依次追加，冲突时仅保留未完成的文档', async () => {
  const fetch = await directory(base, (path, init) => {
    if (path === detailPath) return Response.json(detail);
    return (init.headers as Headers).get('X-Knowledge-Name') === 'second.md'
      ? Response.json({code:'KNOWLEDGE_FILE_CONFLICT'}, {status:409}) : Response.json(doc);
  });
  await click('[aria-label="知识库列表视图"]');
  await click('[aria-label="导入文档 · 售后"]');
  expect(document.querySelector('.kb-import')).toBeNull();
  expect(location.search).not.toContain('tab=import');
  const first = new File(['one'], 'first.md');
  const second = new File(['two'], 'second.md');
  await selectFile(first);
  expect(document.querySelector('.kb-import')?.textContent).toContain('向量模型');
  await click('[name="kb-structure"]:not(:checked)');
  await selectFile(second);
  await click('.kb-plan-files li:nth-child(2) button:first-child');
  expect(document.querySelector<HTMLInputElement>('[name="kb-structure"]')?.checked).toBe(true);
  expect(document.querySelectorAll('.kb-plan-files li')).toHaveLength(2);
  await click('.kb-import button[type="submit"]');
  const uploads = fetch.mock.calls.filter(([path]) => path === detailPath + '/documents');
  expect(uploads.map(([,init]) => init.body)).toEqual([first,second]);
  const plans = uploads.map(([,init]) => JSON.parse(decodeURIComponent((init.headers as Headers).get('X-Knowledge-Processing')!)));
  expect(plans.map(item => item.parentChild)).toEqual([true,false]);
  for (const plan of plans) expect(plan).not.toHaveProperty('embedding');
  expect(document.querySelectorAll('.kb-plan-files li')).toHaveLength(1);
  expect(document.querySelector('.kb-plan-files')?.textContent).toContain('second.md');
  expect(document.querySelector('.kb-import [role="alert"]')?.textContent).toContain('同名文档');
});

it('空库和详情页先唤起文件选择，取消不导航，选完多份文件直接配置并保留追加入口', async () => {
  const fetch = await workspace({...detail,documents:[]});
  const picker = host.querySelector<HTMLInputElement>('[aria-label="导入文档文件"]')!;
  const open = vi.spyOn(picker,'click');
  await click('.kb-first-import');
  expect(open).toHaveBeenCalledTimes(1);
  await selectFile();
  expect(host.querySelector('.kb-import')).toBeNull();
  expect(location.search).not.toContain('tab=import');
  const upload = [...host.querySelectorAll<HTMLButtonElement>('.kb-top .kb-controls button')]
    .find(button => button.textContent?.trim() === '导入文档');
  expect(upload).toBeDefined();
  await flush(() => upload!.click());
  expect(open).toHaveBeenCalledTimes(2);
  const file = new File(['one'],'a.md');
  await selectFile(file,file,new File(['two'],'b.pdf'));
  expect(host.querySelectorAll('.kb-plan-files li')).toHaveLength(2);
  expect(host.querySelector('.kb-file-plan')).not.toBeNull();
  expect(host.querySelector('.kb-preview')).not.toBeNull();
  expect(host.querySelector('.kb-import')?.textContent).not.toMatch(/文档目录|已选 2 份|上下文衔接度|恢复切片默认值|合并连续空白|随原文参与向量生成/);
  expect(host.querySelector('.kb-features')?.textContent).toContain('切片摘要');
  expect(fetch.mock.calls.some(([,init]) => init.method === 'POST')).toBe(false);
  history.replaceState(null,'','/knowledge');
});

it('混合导入按文件识别行切分，切换文件保留各自配置', async () => {
  const fetch = await workspace({...detail,documents:[]}, path =>
    path.endsWith('/preview') ? Response.json({chunkCount:0,chunks:[]}) : Response.json(doc));
  await click('.kb-first-import');
  await selectFile(new File(['one'],'handbook.md'),new File(['two'],'sheet.XLSX'),new File(['three'],'slides.pptx'));
  expect(host.querySelector('.kb-file-plan')?.textContent).not.toMatch(/按文件结构|按已有问答/);
  expect(host.querySelector('[aria-label="标题层级"]')).not.toBeNull();
  await enter('[aria-label="切片长度"]','5000');
  await click('.kb-plan-files li:nth-child(2) button:first-child');
  expect(host.querySelector('[aria-label="切片长度"]')).toBeNull();
  expect(host.querySelector('[name="kb-table"]:checked')?.getAttribute('value')).toBe('rows');
  await click('[name="kb-table"][value="group"]');
  await enter('[aria-label="每片行数"]','3');
  await click('.kb-plan-files li:nth-child(3) button:first-child');
  expect(host.querySelector('.kb-file-plan')?.textContent).toContain('按幻灯片切分');
  expect(host.querySelector('[aria-label="每片行数"]')).toBeNull();
  await click('.kb-plan-files li:nth-child(2) button:first-child');
  expect(host.querySelector<HTMLInputElement>('[aria-label="每片行数"]')?.value).toBe('3');
  await click('.kb-import button[type="submit"]');
  const plans = fetch.mock.calls.filter(([path]) => path === detailPath + '/documents')
    .map(([,init]) => JSON.parse(decodeURIComponent((init.headers as Headers).get('X-Knowledge-Processing')!)).chunking);
  expect(plans[0]).toMatchObject({size:5000,mode:'paragraph',tableMode:'whole'});
  expect(plans[1]).toMatchObject({tableMode:'rows',rowsPerChunk:3});
  expect(plans[2]).toMatchObject({tableMode:'whole'});
  history.replaceState(null,'','/knowledge');
});

it('标题层级和行切分仅在所选策略下提交，普通切片上限为 5000 字', () => {
  const md = {name:'manual.md'};
  const draft = fileDraft(md);
  draft.chunking.headingLevel = '2';
  expect(fileSettings(md,draft).plan?.chunking.headingLevel).toBe(2);
  draft.chunking.mode = 'fixed';
  expect(fileSettings(md,draft).plan?.chunking).not.toHaveProperty('headingLevel');
  draft.chunking.size = '5001';
  expect(fileSettings(md,draft).plan).toBeUndefined();
  for (const name of ['a.xls','b.XLSX','c.csv']) {
    const file = {name};
    const plan = fileDraft(file);
    expect(fileSettings(file,plan).plan?.chunking.rowsPerChunk).toBe(1);
    plan.chunking.tableMode = 'whole';
    expect(fileSettings(file,plan).plan?.chunking).not.toHaveProperty('rowsPerChunk');
  }
});

it('独立导入页首批文件预选平台模型，语义预览不写配置，确认后只初始化一次', async () => {
  let saved = false;
  const fetch = await directory(base,(path) => {
    const defaults = {models:processing.models.map(m => ({...m,chat:m.id === 'vision'})),generation:processing.vision,
      enrichment:{queryRewrite:true,queryExpand:true,queryPolicy:{rewrite:'auto',expand:'auto',limit:2}}};
    const fresh = {...processing,...defaults,revision:'0',enabled:false,embedding:undefined,vision:undefined,multimodal:false};
    const configured = {...processing,...defaults,revision:'1',rerank:{id:'rerank',version:1}};
    if (path === detailPath) return Response.json({...detail,documents:[],processing:saved ? configured : fresh});
    if (path === detailPath + '/processing') { saved = true; return Response.json({saved}); }
    if (path === detailPath + '/preview') return Response.json({chunkMode:'semantic',chunkCount:1,chunks:[{index:0,text:'预览结果'}]});
    return Response.json(doc);
  });
  await click('[aria-label="导入文档 · 售后"]');
  expect(location.search).not.toContain('tab=import');
  await selectFile(new File(['one'],'a.md'));
  expect(location.search).toContain('tab=import');
  expect(document.querySelector('.kb-modal')).toBeNull();
  expect(host.querySelector('.kb-import-models')?.textContent).toContain('语义向量');
  expect(host.querySelectorAll('.kb-import-models .select-trigger')).toHaveLength(2);
  expect(host.querySelector('.kb-import-models')?.textContent).toContain('文本重排');
  expect(host.textContent).not.toContain('不精排');
  await click('[name="kb-chunk-mode"][value="semantic"]');
  await click('.kb-preview button');
  expect(host.textContent).toContain('预览结果');
  const preview = fetch.mock.calls.find(([path]) => path.endsWith('/preview'))![1];
  const plan = JSON.parse(decodeURIComponent((preview.headers as Headers).get('X-Knowledge-Processing')!));
  expect(plan.segmentation).toEqual(processing.embedding);
  expect(saved).toBe(false);
  await selectFile(new File(['two'],'b.txt'));
  expect(document.querySelector('.kb-consent')).toBeNull();
  await click('.kb-import button[type="submit"]');
  const policy = fetch.mock.calls.filter(([path]) => path.endsWith('/processing'));
  expect(policy).toHaveLength(1);
  expect(JSON.parse(String(policy[0][1].body))).toMatchObject({
    revision:'0',embedding:processing.embedding,rerank:{id:'rerank',version:1},retrieval:{mode:'hybrid',fusion:'weighted',recallDepth:20,semanticWeight:0.75},
    generation:processing.vision,enrichment:{queryRewrite:true,queryExpand:true,
      queryPolicy:{rewrite:'auto',expand:'auto',limit:2,vocabulary:''}},
  });
  const uploads = fetch.mock.calls.filter(([path]) => path.endsWith('/documents'));
  expect(uploads).toHaveLength(2);
  for (const [,init] of uploads) expect((init.headers as Headers).get('X-Knowledge-Profile-Revision')).toBe('1');
  expect(location.search).not.toContain('tab=import');
});

it('改写与扩写按库独立保存，不覆盖原向量和检索阈值', async () => {
  const profile = {...processing,models:processing.models.map(m => ({...m,chat:m.id === 'vision'})),
    librarySummary:'售后条款与仓储规范',
    retrieval:{mode:'hybrid',fusion:'weighted',vectorMin:0.42}};
  const fetch = await workspace({...detail,processing:profile}, () => Response.json({saved:true}));
  history.replaceState(null, '', '/knowledge?resource=' + baseId);
  try {
    await click('[aria-label="查询策略"]');
    expect(location.search).toContain('tab=query');
    expect(host.querySelector<HTMLDetailsElement>('.kb-library-summary')?.open).toBe(false);
    expect(host.querySelector('.kb-library-summary')?.textContent).toContain(profile.librarySummary);
    expect(host.querySelector('[name="rewrite"], [name="expand"], [aria-label="领域词表"], [aria-label="最多扩写"]')).toBeNull();
    expect(host.querySelector('[aria-label="查询模型"]')?.textContent).toContain('图片助手');
    await click('[aria-label="Query 改写"]');
    await click('[aria-label="Query 扩写"]');
    await click('.kb-query-page header button:last-child');
    const writes = fetch.mock.calls.filter(([path]) => path.endsWith('/processing'));
    expect(writes).toHaveLength(1);
    expect(JSON.parse(String(writes[0][1].body))).toMatchObject({
      generation:processing.vision,embedding:processing.embedding,retrieval:profile.retrieval,
      enrichment:{queryRewrite:true,queryExpand:true,queryDecompose:false,
        queryPolicy:{rewrite:'auto',expand:'auto',limit:2,vocabulary:''}},
    });
    expect(location.search).not.toContain('tab=query');
  } finally {history.replaceState(null,'','/knowledge');}
});

it('连接旧平台时沿用已有策略，不向旧接口发送 auto 枚举', async () => {
  const queryPolicy = {rewrite:'keywords',expand:'domain',limit:1,vocabulary:'保修 = 质保'};
  const profile = {...processing,autoQuerySupported:undefined,generation:processing.vision,
    models:processing.models.map(m => ({...m,chat:m.id === 'vision'})),
    enrichment:{queryRewrite:true,queryExpand:false,queryPolicy}};
  const fetch = await workspace({...detail,processing:profile},()=>Response.json({saved:true}));
  await openSettings();
  await click('[aria-label="Query 扩写"]');
  await click('.kb-query-page button[type="submit"]');
  const write = fetch.mock.calls.find(([path])=>path.endsWith('/processing'))!;
  expect(JSON.parse(String(write[1].body)).enrichment).toMatchObject({queryExpand:true,queryPolicy});
});

it('旧库保留独立开关，查询模型失效时可关闭已开启的改写', async () => {
  const profile = {...processing,generation:{id:'expired',version:1},enrichment:{queryRewrite:true,queryExpand:false,
    queryPolicy:{rewrite:'keywords',expand:'aliases',limit:1,vocabulary:'旧词表'}}};
  const fetch = await workspace({...detail,processing:profile},()=>Response.json({saved:true}));
  await openSettings();
  const submit = host.querySelector<HTMLButtonElement>('.kb-query-page button[type="submit"]')!;
  expect(submit.disabled).toBe(true);
  expect(host.querySelector<HTMLInputElement>('[aria-label="Query 改写"]')?.checked).toBe(true);
  expect(host.querySelector<HTMLInputElement>('[aria-label="Query 扩写"]')?.disabled).toBe(true);
  await click('[aria-label="Query 改写"]');
  expect(submit.disabled).toBe(false);
  await click('.kb-query-page button[type="submit"]');
  const write = fetch.mock.calls.find(([path])=>path.endsWith('/processing'))!;
  const value = JSON.parse(String(write[1].body));
  expect(value).not.toHaveProperty('generation');
  expect(value.enrichment).toMatchObject({queryRewrite:false,queryExpand:false,
    queryPolicy:{rewrite:'auto',expand:'auto',limit:2,vocabulary:'旧词表'}});
});

it('可从默认模型切换到 RRF 并清理模型阈值，再切回精排', () => {
  const profile = {...processing,rerank:{id:'rerank',version:1},
    models:processing.models.map(m => ({embedding:false,vision:false,multimodal:false,rerank:false,...m})),
    retrieval:{mode:'text' as const,fusion:'weighted' as const,rerankMin:0.8}};
  const rrf = withChoices(profile,{rerank:''});
  expect(rrf?.rerank).toBeUndefined();
  expect(rrf?.retrieval).toMatchObject({fusion:'rrf',mode:'hybrid',rerankMin:0});
  expect(withChoices(rrf,{rerank:'rerank:1'})?.rerank).toEqual(profile.rerank);
});

it('列表删除需要确认，取消不写入，确认只删除目标知识库', async () => {
  const fetch = await directory(base, () => Response.json({deleted:true}));
  await click('[aria-label="知识库列表视图"]');
  await click('[aria-label="删除知识库 · 售后"]');
  expect(document.querySelector('.kb-modal')?.textContent).toContain('「售后」及库内文档');
  await click('.kb-modal footer button');
  expect(fetch.mock.calls.some(([,init]) => init.method === 'DELETE')).toBe(false);
  await click('[aria-label="删除知识库 · 售后"]');
  await click('.kb-remove');
  const removes = fetch.mock.calls.filter(([,init]) => init.method === 'DELETE');
  expect(removes).toHaveLength(1);
  expect(removes[0][0]).toBe(detailPath);
  expect(document.querySelector('.kb-modal')).toBeNull();
});

it('列表只读成员没有快捷操作，显示维护权限说明，导入前再次核对最新权限', async () => {
  const fetch = await directory(base, () => Response.json({...detail,base:{...base,canManage:false}}));
  await click('[aria-label="导入文档 · 售后"]');
  await selectFile(new File(['one'],'a.md'));
  expect(document.querySelector('[aria-label="导入文档文件"]')).toBeNull();
  expect(host.querySelector('[role="alert"]')?.textContent).toContain('管理员');
  await click('.kb-state button');
  await flush(() => client.setQueryData(['knowledge',undefined,undefined,'catalog'],
    {items:[{...base,canManage:false}],scripts:[],sandboxEnabled:false}));
  expect(host.querySelector('.studio-card-quick-actions')).toBeNull();
  await click('[aria-label="知识库列表视图"]');
  expect(host.querySelector('.studio-card-quick-actions')).toBeNull();
  expect(host.querySelector('.kb-readonly')?.getAttribute('aria-label')).toContain('创建者');
  expect(fetch.mock.calls.some(([,init]) => init.method === 'POST')).toBe(false);
});

it('仅当前空间可见，限制只读成员的编辑、重建入口和模型详情', async () => {
  const profile = {...processing,canConfigure:false,librarySummary:'不可见的摘要',generation:processing.vision};
  await workspace({...detail, base:{...base,canManage:false}, processing:profile});
  expect(host.textContent).toContain('知识库 ID');
  expect(host.textContent).toContain('请重建索引');
  expect(host.textContent).not.toContain('导入文档');
  expect(host.querySelector('[aria-label="编辑知识库"],[aria-label="删除知识库"]')).toBeNull();
  expect(host.querySelector('.kb-shelf-title .btn')).toBeNull();
  expect(host.querySelector('[aria-label^="重建索引"]')).toBeNull();
  await openSettings();
  const settings = document.querySelector('.kb-query-page')!;
  expect(settings.textContent).not.toContain('仅当前空间');
  expect(settings.textContent).toContain('由库管理员配置');
  expect(settings.querySelector('button[type="submit"]')).toBeNull();
  expect(settings.textContent).not.toContain('语义向量');
  expect(settings.textContent).not.toContain('图片助手');
  expect(settings.textContent).not.toContain(profile.librarySummary);
  expect(settings.querySelector('[aria-label="查询模型"]')).toBeNull();
});

it('仅修改混排方式复用原授权，保存检索参数并保留模型版本，不自动重建', async () => {
  const fetch = await workspace(detail, () => Response.json({saved:true}));
  await openSettings();
  const submit = () => document.querySelector<HTMLButtonElement>('.kb-query-page button[type="submit"]')!;
  expect(submit().disabled).toBe(false);
  expect(host.querySelector('.kb-library-summary')).toBeNull();
  expect(host.querySelector<HTMLInputElement>('[aria-label="Query 改写"]')?.disabled).toBe(true);
  expect(host.querySelector<HTMLInputElement>('[aria-label="Query 扩写"]')?.disabled).toBe(true);
  expect(document.querySelector('[aria-label="向量模型"]')?.textContent).toContain('语义向量');
  expect(document.querySelector('[aria-label="图片理解模型"]')?.textContent).toContain('图片助手');
  expect(document.querySelector('.kb-query-page .kb-consent')).toBeNull();
  expect(document.querySelector('details [aria-label="FAQ 最低分"]')).not.toBeNull();
  expect(document.querySelector('details [aria-label="实体标签最低分"]')).not.toBeNull();
  expect(document.querySelector<HTMLInputElement>('[aria-label="单路召回数"]')?.value).toBe('20');
  expect(host.textContent).toContain('关键词 25% · 语义 75%');
  await click('[name="kb-ranking"][value="weighted"]');
  expect(document.querySelector('[aria-label="排序方式"]')?.textContent).toContain('RRF 重排');
  expect(document.querySelector('[aria-label="精排模型"]')).toBeNull();
  await enter('[aria-label="BM25 最低分"]','1.02');
  expect(submit().disabled).toBe(true);
  await enter('[aria-label="BM25 最低分"]','0.76');
  await enter('[aria-label="最低余弦相似度"]','-0.25');
  await enter('[aria-label="FAQ 最低分"]','0.55');
  await click('.kb-query-page button[type="submit"]');
  const posts = fetch.mock.calls.filter(([,init]) => init.method === 'POST');
  expect(posts).toHaveLength(1);
  expect(posts[0][0]).toBe(detailPath + '/processing');
  expect((posts[0][1].headers as Headers).get('Idempotency-Key')).toBeTruthy();
  const profile = JSON.parse(String(posts[0][1].body));
  expect(profile).toMatchObject({
    revision:'5', embedding:processing.embedding, vision:processing.vision, shareWithTenant:true,
    multimodal:true, elastic:false, parentChild:true, retrieval:{mode:'hybrid',fusion:'weighted',bm25Min:.76,vectorMin:-.25,faqMin:.55},
  });
  expect(profile).not.toHaveProperty('chunking');
  expect(profile).not.toHaveProperty('vector');
  expect(profile.enrichment).not.toHaveProperty('faq');
});

it('未开启多模态时，图片走基础索引并提供单份调整入口', async () => {
  const image = {...doc,name:'商品.jpeg',mimeType:'image/jpeg',indexStatus:'unconfigured',indexError:'KNOWLEDGE_MULTIMODAL_REQUIRED'};
  await workspace({...detail, documents:[image], processing:{...processing, multimodal:false}});
  expect(host.textContent).not.toContain('基础索引');
  expect([...host.querySelectorAll('.kb-state-filter button')].map(b => b.textContent)).toEqual(['排队中','加工中','已完成']);
  expect(host.querySelector('[aria-label^="重建索引"]')).not.toBeNull();
  await openSearch();
  await click('.kb-query .segment button:last-child');
  expect(document.querySelector('.kb-search')?.textContent).toContain('未开启多模态检索');
  expect(host.querySelector('[aria-label="检索图片"]')).toBeNull();
});

it('关闭增强不携带模型引用，撤销成员调用授权', async () => {
  const fetch = await workspace(detail, () => Response.json({saved:true}));
  await openSettings();
  await click('[name="kb-embedding"][value=""]');
  await click('.kb-query-page button[type="submit"]');
  const post = fetch.mock.calls.find(([path]) => path.endsWith('/processing'))!;
  const disabled = JSON.parse(String(post[1].body));
  expect(disabled).not.toHaveProperty('embedding');
  expect(disabled).not.toHaveProperty('vision');
  expect(disabled).toMatchObject({
    revision:'5', shareWithTenant:false, multimodal:false, elastic:false, parentChild:true,
  });
});

it('文档列表只为失败项提供重新加工，确认后仅提交该文档并刷新状态', async () => {
  const failed = {...doc,id:baseId,name:'售后说明.md',indexStatus:'failed',indexError:'KNOWLEDGE_STORAGE_UNAVAILABLE'};
  const path = detailPath + '/documents/' + failed.id + '/reindex';
  const fetch = await workspace({...detail,documents:[doc,failed,{...doc,id:documentId.replace(/^2/,'3'),indexStatus:'processing'}]}, url => {
    if (url === path) {
      failed.indexStatus = 'pending';
      return Response.json({accepted:true});
    }
    return Response.json(original);
  });
  expect(host.querySelectorAll('.kb-file-choice .kb-retry')).toHaveLength(1);
  await click('.kb-shelf-title button.btn');
  expect(host.querySelector('.kb-retry')).toBeNull();
  await click('.kb-shelf-title button.btn');
  await click('[aria-label="重新加工 售后说明.md"]');
  expect(document.querySelector('[role="dialog"]')?.textContent).toContain('售后说明.md');
  expect(fetch.mock.calls.some(([,init]) => init.method === 'POST')).toBe(false);
  await click('[role="dialog"] .btn.primary');
  const posts = fetch.mock.calls.filter(([,init]) => init.method === 'POST');
  expect(posts).toHaveLength(1);
  expect(posts[0][0]).toBe(path);
  expect(posts[0][1].body).toBe('{}');
  expect(host.querySelector('.kb-retry')).toBeNull();
  expect(host.querySelector('.kb-file-list')?.textContent).toContain('排队中');
});

it('只读成员在文档列表能查看失败状态但不能重新加工', async () => {
  await workspace({...detail,base:{...base,canManage:false},documents:[{...doc,indexStatus:'failed'}]});
  expect(host.querySelector('.kb-file-list')?.textContent).toContain('加工失败');
  expect(host.querySelector('.kb-retry')).toBeNull();
});

it('批量重建逐份提交并保持幂等键独立，遇到未知结果停下，不把排队视为加工完成', async () => {
  const items = [doc,{...doc,id:baseId,name:'图片.jpg'},{...doc,id:documentId.replace(/^2/,'3'),name:'在途.md',indexStatus:'pending'}];
  const fetch = await workspace({...detail,documents:items}, path => path.startsWith(documentPath)
    ? Response.json({accepted:true}) : Response.json({code:'UNKNOWN'},{status:503}));
  await click('.kb-shelf-title button.btn');
  await click('.kb-multi input');
  await click('.kb-multi .btn');
  expect(document.querySelector('[role="dialog"]')?.textContent).toContain('2 份待处理文档');
  await click('[role="dialog"] .btn.primary');
  const posts = fetch.mock.calls.filter(([path]) => path.endsWith('/reindex'));
  expect(posts).toHaveLength(2);
  expect(posts[0][0]).toBe(documentPath + '/reindex');
  expect(posts.map(([,i]) => i.body)).toEqual(['{}','{}']);
  expect(new Set(posts.map(([,i]) => (i.headers as Headers).get('Idempotency-Key'))).size).toBe(2);
  expect(document.querySelector('[role="dialog"]')?.textContent).toContain('已提交 1 / 2');
  expect(document.querySelector('[role="alert"]')?.textContent).toContain('请求编号');
  expect(document.querySelector<HTMLButtonElement>('[role="dialog"] .btn.primary')?.disabled).toBe(true);
});

it('展示实际召回、降级提示和零分结果，可从命中子片段回溯父片段', async () => {
  const source = {...original,chunks:[original.chunks[0],{...original.chunks[1],chunkId:documentId,parentIndex:0,parentText:'完整的退货条件和例外'}]};
  const fetch = await workspace(detail, path => {
    if (path === documentPath) return Response.json(source);
    return Response.json({mode:'hybrid', tookMs:35, thresholds:{bm25Min:0.76,vectorMin:0,fusionMin:.015}, stages:['bm25','vector','rrf'], warnings:['KNOWLEDGE_RERANK_UNAVAILABLE'],
      hits:[{...citation,chunk:source.chunks[1],score:0.025, bm25:1.34,lexicalRank:2,characterRank:0,
        vectorScore:0,vectorRank:1,rrfScore:.025,elasticRank:3,elasticScore:4,elasticRelative:.8}]});
  });
  await openSearch();
  await enter('[aria-label="检索词"]','  退货  ');
  await click('.kb-query button[type="submit"]');
  const search = fetch.mock.calls.find(([path]) => path.endsWith('/search'))!;
  expect(JSON.parse(String(search[1].body))).toEqual({query:'退货',mode:'auto'});
  expect(document.querySelector('.kb-search')?.textContent).toContain('向量召回');
  expect(document.querySelector('.kb-search')?.textContent).toContain('重排模型暂不可用');
  expect(host.querySelector('.kb-match-body')?.getAttribute('aria-expanded')).toBe('false');
  expect(host.querySelector('.kb-match .kb-scores')).toBeNull();
  await click('.kb-match-body');
  expect(document.querySelector('.kb-search')?.textContent).toContain('向量 第 1 名 0.0000');
  expect(document.querySelector('.kb-search')?.textContent).toContain('ES 第 3 名 0.8000');
  expect(document.querySelector('.kb-search')?.textContent).toContain('RRF 0.0250');
  expect(location.search).toContain('tab=retrieval');
  expect(host.querySelector('.kb-results')?.textContent).not.toContain('阈值');
  expect(document.querySelector('.kb-match .kb-identifier code')?.textContent).toBe(documentId);
  expect(document.querySelector('.kb-match-body')?.textContent).toContain('退款政策原文');
  await click('.kb-hit');
  expect(document.querySelector('[data-match="true"] summary')?.textContent).toContain('父片段 #1');
  expect(document.querySelector('[data-match="true"] details')?.textContent).toContain('完整的退货条件和例外');
});

it('切片独立折叠，展开整表和附图时不影响召回明细及其它切片', async () => {
  const table = '表头\n命中行\n其它行';
  const fetch = await workspace(detail, () => Response.json({
    mode:'text',tookMs:17,thresholds:{bm25Min:.65},stages:['bm25'],hits:[
      {...citation,score:.91,chunk:{...original.chunks[0],text:table,table:true,matchStart:3,matchLength:3}},
      {...citation,score:.87,chunk:{...original.chunks[1],imageCaptions:['退货单示例']}},
    ],
  }));
  await openSearch();
  await enter('[aria-label="检索词"]','退货');
  await click('.kb-query button[type="submit"]');
  expect(host.querySelectorAll('.kb-match-preview')).toHaveLength(2);
  expect(host.querySelector('.kb-match-preview')?.textContent).toContain('命中行');
  expect(host.querySelector('.kb-match-preview')?.textContent).not.toContain('其它行');
  expect(host.querySelector('.kb-results')?.textContent).toContain('最终得分 0.9100');
  expect(host.querySelector('.kb-results')?.textContent).not.toMatch(/本次阈值|命中 2 个切片/);
  const diagnostics=host.querySelector<HTMLDetailsElement>('.kb-diagnostics')!;
  expect(diagnostics.open).toBe(false);
  await click('.kb-diagnostics > summary');
  expect(diagnostics.open).toBe(true);
  await click('.kb-match-body');
  expect(host.querySelector('.kb-match-full')?.textContent).toContain(table);
  expect(host.querySelectorAll('.kb-match-preview')).toHaveLength(1);
  await click('.kb-match:last-child .kb-match-body');
  expect(host.querySelectorAll('.kb-match-body[aria-expanded="true"]')).toHaveLength(2);
  expect(host.querySelector('.kb-figure-hit')?.textContent).toContain('退货单示例');
  await click('.kb-match-body');
  expect(host.querySelectorAll('.kb-match-full')).toHaveLength(1);
  expect(host.querySelector('.kb-match:last-child .kb-match-full')).not.toBeNull();
  expect(diagnostics.open).toBe(true);
  expect(fetch.mock.calls.filter(([path]) => path.endsWith('/search'))).toHaveLength(1);
});

it('临时查询图片仅走向量检索，压缩超限后重新编码，不携带历史查询词', async () => {
  const fetch = await workspace(detail,() => Response.json({mode:'vector',tookMs:13,hits:[]}));
  const close = vi.fn();
  vi.stubGlobal('createImageBitmap', async () => ({width:2200,height:1800,close}));
  const image = 'data:image/jpeg;base64,AAAA';
  const drawImage = vi.fn();
  const context = vi.spyOn(HTMLCanvasElement.prototype,'getContext').mockReturnValue({drawImage, fillRect:vi.fn()} as unknown as CanvasRenderingContext2D);
  const convert = vi.spyOn(HTMLCanvasElement.prototype,'toDataURL')
    .mockReturnValueOnce(image + 'A'.repeat(1024 * 1024)).mockReturnValueOnce(image);
  try {
    await openSearch();
    await enter('[aria-label="检索词"]','不应携带的查询词');
    await click('.kb-query .segment button:last-child');
    const field = document.querySelector<HTMLInputElement>('[aria-label="检索图片"]')!;
    const file = new File(['img'],'示例.png',{type:'image/png'});
    await flush(() => {
      Object.defineProperty(field,'files',{value:[file]});
      field.dispatchEvent(new Event('change',{bubbles:true}));
    });
    expect(drawImage).toHaveBeenCalledTimes(2);
    expect(close).toHaveBeenCalledOnce();
    expect(host.querySelector('.kb-query-preview img')?.getAttribute('src')).toBe(image);
    await click('.kb-query button[type="submit"]');
    const search = fetch.mock.calls.find(([path]) => path.endsWith('/search'))!;
    expect(JSON.parse(String(search[1].body))).toEqual({imageDataUrl:image,mode:'vector'});
    expect(await queryImage(new File(['img'],'图.svg'))).toBeUndefined();
  } finally {
    context.mockRestore();
    convert.mockRestore();
  }
});

it('原图仅在打开原文并核对版本后请求，关闭后释放临时地址，忽略外部链接', async () => {
  const imageDoc = {...doc,name:'商品.jpg',mimeType:'image/jpeg'};
  const revoke = vi.fn();
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL = () => 'blob:preview';
    static revokeObjectURL = revoke;
  });
  const fetch = await workspace({...detail,documents:[imageDoc]},path => path.endsWith('/original') ?
    new Response('img') : Response.json({document:imageDoc,chunks:[
      {...original.chunks[0],kind:'image',caption:'商品图像描述',imageUrl:'https://example.org/untrusted'},
    ]}));
  expect(fetch.mock.calls.some(([path]) => path.endsWith('/original'))).toBe(false);
  await click('.kb-content-tools .btn');
  await flush();
  expect(fetch.mock.calls.at(-1)?.[0]).toBe(documentPath + '/original');
  expect(document.querySelector('.kb-original-image')?.getAttribute('src')).toBe('blob:preview');
  const dialog = document.querySelector('[role="dialog"]')!;
  expect(dialog.textContent).toContain('下载原件');
  for (const label of ['商品图像描述','沙箱分析','片段','加工','切片 ID','版本']) expect(dialog.textContent).not.toContain(label);
  expect(document.querySelector('[role="dialog"]')?.textContent).not.toContain('复制原图链接');
  await click('[aria-label="关闭原文"]');
  expect(revoke).toHaveBeenCalledWith('blob:preview');
});

it('新建默认本租户全部空间，可选择仅当前空间并在请求中明确指定', async () => {
  const fetch = vi.fn(async (_path:string, init:RequestInit) => init.method === 'POST'
    ? Response.json({code:'KNOWLEDGE_NAME_CONFLICT'},{status:409})
    : Response.json({items:[],scripts:[],sandboxEnabled:false}));
  vi.stubGlobal('fetch',fetch);
  history.replaceState(null, '', '/knowledge');
  await render(<KnowledgePage/>);
  await click('.kb-directory-actions .btn.primary');
  expect(document.querySelector<HTMLInputElement>('.kb-visibility :checked')?.value).toBe('tenant');
  await enter('[aria-label="知识库名称"]','空间资料');
  await enter('[aria-label="知识库 ID"]','售后资料-01');
  await click('.kb-visibility input[value="workspace"]');
  await click('.kb-modal button[type="submit"]');
  expect(JSON.parse(String(fetch.mock.calls.at(-1)?.[1].body))).toEqual({name:'空间资料',knowledgeId:'售后资料-01',description:'',visibility:'workspace'});
});

it('配置版本冲突显示可操作提示，设置面板保留选项', async () => {
  await workspace(detail, () => Response.json({code:'KNOWLEDGE_VERSION_CONFLICT'},{status:409}));
  await openSettings();
  await click('[name="kb-ranking"][value="model"]');
  expect(document.querySelector('.kb-consent')).toBeNull();
  await click('.kb-query-page button[type="submit"]');
  expect(document.querySelector('.kb-query-page [role="alert"]')?.textContent).toContain('配置已变更');
  expect(document.querySelector('.kb-query-page [aria-label="精排模型"]')?.textContent).toContain('文本重排');
});

it('从基础模式启用增强，使用普通向量模型、图像描述、重排和已配置的 Elasticsearch', async () => {
  const initial = {
    ...processing, enabled:false, revision:'0', multimodal:false, elasticConfigured:true,
    embedding:undefined, vision:undefined,
  };
  const fetch = await workspace({...detail,processing:initial}, () => Response.json({saved:true}));
  await openSettings();
  expect(document.querySelector<HTMLInputElement>('[name="kb-embedding"]:checked')?.value).toBe('embed:2');
  expect(document.querySelector('[aria-label="使用 Elasticsearch 索引"]')).toBeNull();
  expect(document.querySelector('[aria-label="图片理解模型"]')?.textContent).toContain('图片助手');
  expect(document.querySelector<HTMLInputElement>('[name="kb-ranking"]:checked')?.value).toBe('model');
  expect(document.querySelector('[aria-label="RRF 常数 K"]')).toBeNull();
  expect(document.querySelector('.kb-consent')).toBeNull();
  await click('.kb-query-page button[type="submit"]');
  const post = fetch.mock.calls.find(([path]) => path.endsWith('/processing'))!;
  expect(JSON.parse(String(post[1].body))).toMatchObject({
    revision:'0', shareWithTenant:true, multimodal:true, elastic:true, parentChild:true,
    embedding:processing.embedding, vision:processing.vision, rerank:{id:'rerank',version:1},
  });
});


it('侧栏检索测试从空选择开始，可直接选库，切换参数不离开测试页',async()=>{
  const before = location.href;
  vi.stubGlobal('fetch',async (path:string) => path === detailPath ? Response.json(detail) :
    Response.json({items:[base],scripts:[],sandboxEnabled:false}));
  history.replaceState(null,'','/knowledge/test');
  try {
    await render(<KnowledgePage testing/>);
    expect(host.querySelector<HTMLButtonElement>('.kb-query button[type="submit"]')?.disabled).toBe(true);
    await click('.kb-attachments button');
    await click('.kb-pick-list input');
    await click('.kb-picker footer button:last-child');
    await enter('[aria-label="检索词"]','原始输入');
    await click('[aria-label="查询策略"]');
    expect(host.querySelector('[role="dialog"][aria-modal="false"]')).not.toBeNull();
    expect(location.pathname).toBe('/knowledge/test');
    expect(host.querySelector<HTMLInputElement>('[aria-label="检索词"]')?.value).toBe('原始输入');
    expect(host.querySelector('.kb-attachments + .kb-query')).not.toBeNull();
    expect(host.textContent).not.toContain('检索选项');
  } finally {history.replaceState(null,'',before);}
});

it.each(['auto','context','keywords'])('试算沿用查询处理设置，%s 按策略传递同库上一问',async rewrite=>{
  const profile = {...processing,models:processing.models.map(m => ({...m,chat:m.id === 'vision'})),
    generation:processing.vision,enrichment:{queryRewrite:true,queryExpand:true,queryPolicy:{rewrite,expand:'auto'}}};
  const fetch = await workspace({...detail,processing:profile},()=>Response.json({mode:'hybrid',tookMs:1,hits:[]}));
  await openSearch();
  await click('[aria-label="查询策略"]');
  const overview = host.querySelector('.kb-trial-query');
  expect(overview?.textContent).toContain('改写已开');
  expect(overview?.textContent).toContain('扩写已开');
  expect(overview?.textContent).toContain('图片助手 · v3');
  expect(overview?.querySelector('input,select,button')).toBeNull();
  await click('[aria-label="关闭查询策略"]');
  for (const question of ['如何退款','那退货呢？']) {
    await enter('[aria-label="检索词"]',question);
    await click('.kb-query button[type="submit"]');
  }
  const searches = fetch.mock.calls.filter(([url]) => url.endsWith('/search')).map(([,init]) => JSON.parse(String(init.body)));
  expect(searches).toHaveLength(2);
  expect(searches[0]).not.toHaveProperty('previousQuestion');
  expect(searches[1].previousQuestion).toBe(rewrite === 'keywords' ? undefined : '如何退款');
  expect(searches[1]).not.toHaveProperty('generation');
  expect(searches[1]).not.toHaveProperty('enrichment');
});

it('可试算查询模型和改写扩写，提交搜索不保存，保存时只更新改动项',async()=>{
  const profile={...processing,queryTrialSupported:true,queryConfigured:false,
    models:processing.models.map(m=>({...m,chat:m.id==='vision'}))};
  const fetch=await workspace({...detail,processing:profile},url=>Response.json(url.endsWith('/search') ?
    {mode:'hybrid',tookMs:1,hits:[]} : {saved:true}));
  await openSearch();
  await click('[aria-label="查询策略"]');
  expect(host.querySelector('.kb-trial-query [aria-label="查询模型"]')?.textContent).toContain('图片助手');
  await click('.kb-trial-query [aria-label="Query 改写"]');
  await click('.kb-trial-query [aria-label="Query 扩写"]');
  await enter('[aria-label="检索词"]','怎么退货');
  await click('.kb-query button[type="submit"]');
  const expected={profileRevision:'5',queryProcessing:{generation:processing.vision,queryRewrite:true,
    queryExpand:true,queryDecompose:false,semanticConfirm:false}};
  const calls=(suffix:string)=>fetch.mock.calls.filter(([url])=>url.endsWith(suffix)).map(([,init])=>JSON.parse(String(init.body)));
  expect(calls('/search')).toEqual([{query:'怎么退货',mode:'auto',...expected}]);
  expect(calls('/retrieval')).toHaveLength(0);
  await click('.kb-trial footer button:last-child');
  expect(calls('/retrieval')).toEqual([expected]);
});

it('阈值仅用于本轮试算，重检保留旧结果，明确保存时只写参数和原版本',async()=>{
  const fetch = await workspace(detail,(url,init)=>{
    if (url.endsWith('/retrieval')) return Response.json({saved:true});
    const body = JSON.parse(String(init.body));
    return Response.json({mode:'hybrid',tookMs:1,hits:[],thresholds:{bm25Min:body.retrieval.bm25Min}});
  });
  await openSearch();
  await click('[aria-label="查询策略"]');
  await enter('[aria-label="BM25 最低分"]','0.72');
  await enter('[aria-label="最低余弦相似度"]','-0.13');
  await click('.kb-filter-list input');
  await enter('[aria-label="检索词"]','如何退款');
  await click('.kb-query button[type="submit"]');
  await enter('[aria-label="BM25 最低分"]','0.61');
  await click('[aria-label="关闭查询策略"]');
  await click('.kb-question-line button');
  const searches = fetch.mock.calls.filter(([,init]) => init.method === 'POST');
  expect(searches.map(([url]) => url)).toEqual([detailPath + '/search',detailPath + '/search']);
  expect(JSON.parse(String(searches[0][1].body))).toMatchObject({mode:'auto',query:'如何退款',profileRevision:'5',
    documentIds:[documentId],retrieval:{bm25Min:.72,vectorMin:-.13}});
  expect(JSON.parse(String(searches[1][1].body)).retrieval.bm25Min).toBe(.61);
  expect(host.querySelectorAll('.kb-round .kb-trial-label')).toHaveLength(2);
  expect(host.querySelector('.kb-cutoffs')).toBeNull();
  await click('[aria-label="查询策略"]');
  await click('.kb-trial footer button:last-child');
  const writes = fetch.mock.calls.filter(([url]) => url.endsWith('/retrieval'));
  expect(writes).toHaveLength(1);
  expect(JSON.parse(String(writes[0][1].body))).toEqual({profileRevision:'5',
    retrieval:JSON.parse(String(searches[1][1].body)).retrieval});
  expect((writes[0][1].headers as Headers).get('Idempotency-Key')).toBeTruthy();
});

it('只读成员可临时试算，精排模型不可同时使用 RRF，配置变更后停止使用过期参数',async()=>{
  const readOnly = {...detail,base:{...base,canManage:false},processing:{...processing,canConfigure:false,modelRerank:true,
    generation:processing.vision,models:processing.models.map(m => ({...m,chat:m.id === 'vision'}))}};
  await workspace(readOnly);
  await openSearch();
  await click('[aria-label="查询策略"]');
  expect(host.querySelector('.kb-trial')?.textContent).toContain('Rerank 精排');
  expect(host.querySelector('.kb-trial')?.textContent).not.toContain('RRF');
  expect(host.querySelector('.kb-trial')?.textContent).not.toContain('保存到知识库');
  expect(host.querySelector('.kb-trial-query')?.textContent).not.toContain('图片助手');
  await enter('[aria-label="BM25 最低分"]','0.5');
  await enter('[aria-label="检索词"]','售后');
  expect(host.querySelector<HTMLButtonElement>('.kb-query button[type="submit"]')?.disabled).toBe(false);
  await flush(() => { client.setQueriesData({queryKey:['knowledge'],predicate:q=>q.queryKey.includes('base')},
    {...readOnly,processing:{...readOnly.processing,revision:'6'}}); });
  expect(host.querySelector('.kb-trial')?.textContent).toContain('查询策略已更新');
  expect(host.querySelector<HTMLButtonElement>('.kb-query button[type="submit"]')?.disabled).toBe(true);
});

it('检索范围左右独立搜索和翻页，选定文档跨库保留，取消不改变本次试算', async () => {
  const previous = location.href;
  const items = Array.from({length:13},(_,i) => ({...base,id:baseId.slice(0,-2)+String(i).padStart(2,'0'),name:'知识库'+i}));
  const docs = Array.from({length:13},(_,i) => ({...doc,id:documentId.slice(0,-2)+String(i).padStart(2,'0'),name:'说明'+i+'.md'}));
  const fetch = vi.fn(async (url:string,init:RequestInit) => {
    if (url === '/api/knowledge-bases') return Response.json({items,scripts:[],sandboxEnabled:false});
    if (init.method === 'POST') return Response.json({mode:'hybrid',tookMs:7,hits:[]});
    const b = items.find(item => url.endsWith(item.id))!;
    return Response.json({...detail,base:b,documents:b === items[0] ? docs : [doc]});
  });
  vi.stubGlobal('fetch',fetch);
  history.replaceState(null,'','/knowledge/test');
  try {
    await render(<KnowledgePage testing/>);
    await click('.kb-attachments button');
    await click('.kb-picker [aria-label="文档下一页"]');
    await click('[aria-label="选择文档 说明12.md"]');
    await enter('[aria-label="搜索文档"]','说明2');
    await click('[aria-label="选择文档 说明2.md"]');
    await click('.kb-picker [aria-label="知识库下一页"]');
    await click('[aria-label="查看文档 知识库12"]');
    await click('[aria-label="选择文档 退款.md"]');
    await enter('[aria-label="搜索知识库"]','知识库0');
    expect(document.querySelector<HTMLInputElement>('[aria-label="选择文档 说明2.md"]')?.checked).toBe(true);
    await click('.kb-picker footer button:last-child');
    expect(host.querySelector('.kb-attachments')?.textContent).toContain('2 份');
    await click('.kb-attachments button');
    await click('.kb-pick-documents input');
    await click('.kb-picker footer button:first-of-type');
    await enter('[aria-label="检索词"]','如何退货');
    await click('.kb-query button[type="submit"]');
    const posts=fetch.mock.calls.filter(([,init]) => init.method === 'POST');
    expect(posts.map(([url]) => url)).toEqual([items[0],items[12]].map(b => '/api/knowledge-bases/'+b.id+'/search'));
    expect(posts.map(([,init]) => JSON.parse(String(init.body)).documentIds)).toEqual([[docs[12].id,docs[2].id],[doc.id]]);
  } finally {history.replaceState(null,'',previous);}
});

it('多库独立检索，零命中保留过滤原因和折叠的召回明细', async () => {
  const other = {...base,id:documentId,name:'手册'};
  const fetch = vi.fn(async (url:string,init:RequestInit) => {
    if (url === '/api/knowledge-bases') return Response.json({items:[base,other],scripts:[],sandboxEnabled:false});
    const secondary = url.includes(other.id);
    if (init.method === 'POST') return Response.json({mode:'hybrid',tookMs:7,hits:[],
      thresholds:{vectorMin:secondary ? .3 : .72,fusionMin:.8},
      counts:{unique:1,bm25:0,vector:1,character:0,faq:0,entity:0,fused:0,ranked:0,confirmed:0,returned:0}});
    return Response.json({...detail,base:secondary ? other : base});
  });
  vi.stubGlobal('fetch',fetch);
  history.replaceState(null,'','/knowledge?resource=' + baseId + '&tab=retrieval');
  try {
    await render(<KnowledgePage/>);
    await enter('[aria-label="检索词"]','第一轮');
    await click('.kb-attachments button');
    await click('[aria-label="选择整库 手册"]');
    await click('.kb-picker footer button:last-child');
    await click('.kb-query button[type="submit"]');
    expect(host.querySelectorAll('.kb-round .kb-results')).toHaveLength(2);
    expect(host.querySelectorAll('.kb-results .kb-diagnostics:not([open])')).toHaveLength(2);
    expect(host.querySelector('.kb-cutoffs,.kb-run')).toBeNull();
    expect(host.querySelector('.kb-miss')?.textContent).toContain('融合阈值');
    await click('[aria-label="移除 手册"]');
    await enter('[aria-label="检索词"]','第二轮');
    await click('.kb-query button[type="submit"]');
    expect(host.querySelectorAll('.kb-round')).toHaveLength(2);
    expect(host.querySelectorAll('.kb-results')).toHaveLength(3);
    const calls = fetch.mock.calls.filter(([,init]) => init.method === 'POST');
    expect(calls.map(([url]) => url)).toEqual([detailPath + '/search','/api/knowledge-bases/' + documentId + '/search',detailPath + '/search']);
    expect(JSON.parse(String(calls[2][1].body))).toEqual({query:'第二轮',mode:'auto'});
  } finally {history.replaceState(null,'','/knowledge');}
});

it('切片显示 ID、标签和时间，全文实体跨切片去重且不受筛选影响', async () => {
  await workspace(detail,() => Response.json({...original,chunks:[
    {...original.chunks[0],chunkId:documentId,keywords:['通知'],entities:['上海','AI'],times:['下周一']},
    {...original.chunks[1],entities:['ai','北京']},
  ]}));
  expect(host.querySelector('.kb-passage .kb-identifier code')?.textContent).toBe(documentId);
  expect(host.querySelector('.kb-side-notes')?.textContent).toContain('全文 3 个');
  expect(host.querySelector('.kb-side-notes')?.textContent).toContain('下周一');
  await click('[aria-label="切片标签"] button');
  expect(host.querySelectorAll('.kb-passage')).toHaveLength(1);
  expect(host.querySelector('.kb-side-notes')?.textContent).toContain('全文 3 个');
});

it('原文直接显示未加工文本，过滤到零个切片仍然可以打开原件', async () => {
  const fetch = await workspace(detail,path => path.endsWith('/original') ?
    new Response('原件正文 <b>保留标记</b>') : Response.json({...original,document:doc}));
  await enter('[aria-label="搜索文档切片"]','绝不匹配的内容');
  await click('.kb-content-tools .btn');
  await flush();
  expect(fetch.mock.calls.at(-1)?.[0]).toBe(documentPath + '/original');
  expect(document.querySelector('.kb-original-preview pre')?.textContent).toBe('原件正文 <b>保留标记</b>');
  expect(document.querySelector('.kb-original-preview b')).toBeNull();
});

it('查询策略只写一次，选择 RRF 移除精排模型并保留改写、图片设置', async () => {
  const profile = {...processing,rerank:{id:'rerank',version:1},retrieval:{mode:'hybrid',fusion:'weighted',rerankMin:.8},
    models:processing.models.map(m => ({...m,chat:m.id === 'vision'}))};
  const fetch = await workspace({...detail,processing:profile},() => Response.json({saved:true}));
  await openSettings();
  await click('[name="kb-ranking"][value="rrf"]');
  await click('.kb-strategies section:first-of-type input[type="checkbox"]');
  expect(host.querySelector('[aria-label="精排模型"]')).toBeNull();
  await click('.kb-query-page button[type="submit"]');
  const writes = fetch.mock.calls.filter(([path]) => path.endsWith('/processing'));
  expect(writes).toHaveLength(1);
  const data = JSON.parse(String(writes[0][1].body));
  expect(data).not.toHaveProperty('rerank');
  expect(data).toMatchObject({vision:processing.vision,retrieval:{fusion:'rrf',rerankMin:0},enrichment:{queryRewrite:true}});
});

it('知识服务菜单展开后保留知识库，任务和记录分别走独立路由',async()=>{
  const go=vi.fn();
  await render(<AgentSidebar page="P00" expanded onNavigate={go} close={()=>{}}/>);
  await click('[aria-label="知识服务"]');
  expect([...host.querySelectorAll('.studio-kb-links a')].map(a=>a.textContent)).toEqual(['知识库','加工任务','召回记录','检索测试','知识图谱']);
  await click('[href="/knowledge/graph"]');
  expect(go).toHaveBeenCalledWith('knowledge-graph');
  await click('[href="/knowledge/tasks"]');
  expect(go).toHaveBeenCalledWith('knowledge-tasks');
  await click('[href="/knowledge/recalls"]');
  expect(go).toHaveBeenCalledWith('knowledge-recalls');
  await click('[href="/knowledge/test"]');
  expect(go).toHaveBeenCalledWith('knowledge-test');
});
it.each(['tasks','recalls'] as const)('知识服务 %s 从列表读取详情和当次步骤',async kind=>{
  const before=location.href;
  const task=kind==='tasks';
  const item={id:documentId,baseId,query:'退货',name:'条款.pdf',status:task?'processing':'hit',mode:'hybrid',
    time:100,updated:101,progress:35,stage:'enrichment',tookMs:320,count:1};
  const details=task?{...item,document:doc,generation:'taskid',started:100,steps:[{stage:'pending',progress:0,time:100}]}:
    {...item,policy:{revision:'2',queryRewrite:true,queryExpand:true,modelRerank:true},
      counts:{unique:2,fused:2,ranked:1},trace:{rerankInputs:2,rerankQuery:'如何申请退货',preparation:[
        {stage:'query_rewrite',output:['如何申请退货'],ms:32,sharedCall:true},
        {stage:'query_expand',output:['退货流程'],ms:0,sharedCall:true}]},
      hits:[{...citation,score:0.89,chunk:original.chunks[1]}]};
  vi.stubGlobal('fetch',async (path:string,init:RequestInit)=>{
    if(path==='/api/knowledge-bases') return Response.json({items:[base]});
    expect(path).toBe('/api/knowledge-bases/'+kind);
    return Response.json(JSON.parse(String(init.body)).id?details:{items:[item]});
  });
  try{
    history.replaceState(null,'','/knowledge/'+kind);
    await render(<KnowledgeActivity kind={kind}/>);
    await click('.ka-row');
    expect(host.textContent).toContain(task?'等待调度':'退货流程');
    if(!task){
      expect(host.textContent).toContain('退款政策原文');
      expect(host.textContent).toContain('合并用时');
      expect(host.textContent).toContain('与改写共用一次调用');
      expect(host.textContent).toContain('精排查询　如何申请退货');
    }
    await click('[aria-label="返回列表"]');
    expect(host.querySelector('.ka-row')).toBeTruthy();
  }finally{history.replaceState(null,'',before);}
});

it('召回记录按目录分页，支持数字跳页、详情返回、改变每页数量及筛选重置',async()=>{
  const before=location.href;
  const requests=vi.fn();
  const item={id:documentId,baseId,query:'退货',source:'test',status:'hit',mode:'hybrid',
    month:'2026-12',time:Date.parse('2026-12-01T00:00:03+08:00'),tookMs:31,count:1};
  vi.stubGlobal('fetch',async (path:string,init:RequestInit)=>{
    if(path==='/api/knowledge-bases') return Response.json({items:[base],recallPagination:true});
    const body=JSON.parse(String(init.body));
    if(body.id) return Response.json({...item,policy:{},trace:{},hits:[]});
    requests(body);
    return Response.json({items:[item],pageSize:body.pageSize,total:70,cursor:'next'});
  });
  try {
    history.replaceState(null,'','/knowledge/recalls');
    await render(<KnowledgeActivity kind="recalls"/>);
    expect(requests.mock.lastCall?.[0].pageSize).toBe(12);
    expect(host.querySelector('.pagination-total')?.textContent).toContain('70');
    expect(host.querySelector('.pagination-position')?.textContent).toBe('1 / 6');
    await click('[aria-label="召回记录第 4 页"]');
    expect(requests.mock.lastCall?.[0]).toMatchObject({pageSize:12,offset:36});
    expect(requests.mock.lastCall?.[0]).not.toHaveProperty('cursor');
    const scroll=host.querySelector<HTMLElement>('.studio-directory-scroll')!;
    scroll.scrollTop=164;
    await click('.ka-row');
    await click('[aria-label="返回列表"]');
    expect(host.querySelector('.pagination-position')?.textContent).toBe('4 / 6');
    expect(host.querySelector('.studio-directory-scroll')?.scrollTop).toBe(164);
    await click('[aria-label="召回记录下一页"]');
    expect(requests.mock.lastCall?.[0]).toMatchObject({pageSize:12,cursor:'next'});
    expect(requests.mock.lastCall?.[0]).not.toHaveProperty('offset');
    await click('[aria-label="召回记录上一页"]');
    expect(requests.mock.lastCall?.[0]).toMatchObject({pageSize:12,offset:36});
    await click('[aria-label="召回记录每页数量"]');
    await click('[role="listbox"] [role="option"]:nth-child(2)');
    expect(requests.mock.lastCall?.[0]).toMatchObject({pageSize:24});
    expect(host.querySelector('.pagination-position')?.textContent).toBe('1 / 3');
    await click('[aria-label="召回记录下一页"]');
    await click('[aria-label="召回来源"]');
    await click('[role="listbox"] [role="option"]:nth-child(3)');
    expect(requests.mock.lastCall?.[0]).toMatchObject({source:'test',pageSize:24});
    expect(requests.mock.lastCall?.[0]).not.toHaveProperty('cursor');
    expect(host.querySelector('.pagination-position')?.textContent).toBe('1 / 3');
  } finally {history.replaceState(null,'',before);}
});

it('超过 ES 窗口的召回记录仍显示精确总数并用游标逐页读取',async()=>{
  const before=location.href;
  const requests=vi.fn();
  vi.stubGlobal('fetch',async (path:string,init:RequestInit)=>{
    if(path==='/api/knowledge-bases') return Response.json({items:[base],recallPagination:true});
    requests(JSON.parse(String(init.body)));
    return Response.json({items:[],total:20001,pageSize:12,cursor:'next'});
  });
  try {
    history.replaceState(null,'','/knowledge/recalls');
    await render(<KnowledgeActivity kind="recalls"/>);
    expect(host.querySelector('.ka-recall-pagination')?.textContent).toContain('共 20001 项 · 1667 页');
    expect(host.querySelector('.pagination-pages')).toBeNull();
    await click('[aria-label="召回记录下一页"]');
    expect(requests.mock.lastCall?.[0]).toMatchObject({cursor:'next',pageSize:12});
    expect(requests.mock.lastCall?.[0]).not.toHaveProperty('offset');
    expect(host.querySelector('.pagination-position')?.textContent).toBe('第 2 页');
  } finally {history.replaceState(null,'',before);}
});

it('召回记录按北京时间跨月筛选，翻页游标随区间重置，详情按记录所属月份读取',async()=>{
  const before=location.href;
  const now=vi.spyOn(Date,'now').mockReturnValue(Date.parse('2026-03-02T10:00:00+08:00'));
  const item={id:documentId,baseId,query:'退货',source:'test',status:'hit',mode:'hybrid',
    time:Date.parse('2026-02-01T00:00:03+08:00'),tookMs:31,count:1};
  const requests=vi.fn();
  vi.stubGlobal('fetch',async (path:string,init:RequestInit)=>{
    if(path==='/api/knowledge-bases') return Response.json({items:[base]});
    const body=JSON.parse(String(init.body));
    requests(body);
    return Response.json(body.id ? {...item,policy:{},trace:{},hits:[]} : {items:[item],cursor:'next'});
  });
  try {
    history.replaceState(null,'','/knowledge/recalls');
    await render(<KnowledgeActivity kind="recalls"/>);
    expect(host.querySelector('[aria-label="召回记录状态"],[aria-label="刷新"],[type="month"]')).toBeNull();
    expect(requests).toHaveBeenLastCalledWith({from:Date.parse('2026-03-01T00:00:00+08:00'),
      to:Date.parse('2026-03-02T23:59:59.999+08:00')});
    await click('[aria-label="下一页"]');
    expect(requests.mock.lastCall?.[0].cursor).toBe('next');
    await enter('[aria-label="开始时间"]','2026-01-31T23:59');
    await enter('[aria-label="结束时间"]','2026-02-01T00:00');
    expect(requests).toHaveBeenLastCalledWith({from:Date.parse('2026-01-31T23:59:00+08:00'),
      to:Date.parse('2026-02-01T00:00:59.999+08:00')});
    const count=requests.mock.calls.length;
    await enter('[aria-label="开始时间"]','2026-02-01T00:01');
    expect(requests.mock.calls).toHaveLength(count);
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('开始时间不能晚于结束时间');
    await enter('[aria-label="开始时间"]','2026-01-31T23:59');
    await click('.ka-row');
    expect(requests).toHaveBeenLastCalledWith({id:documentId,baseId,month:'2026-02'});
  } finally {now.mockRestore();history.replaceState(null,'',before);}
});

it.each(['列表','详情'])('失败任务可在%s重新加工，提交时防止连点并刷新排队状态',async locationName=>{
  const before=location.href;
  const retry=vi.fn();
  const item={id:documentId,baseId,name:doc.name,status:'failed',started:10,updated:11,
    progress:0,stage:'failed',generation:baseId,revision:'3'};
  let accept!:()=>void;
  const accepted=new Promise<void>(resolve=>{accept=resolve;});
  vi.stubGlobal('fetch',async (path:string,init:RequestInit)=>{
    if(path==='/api/knowledge-bases') return Response.json({items:[base]});
    if(path===documentPath+'/resume') {
      retry(JSON.parse(String(init.body)),new Headers(init.headers).get('Idempotency-Key'));
      await accepted;
      item.status=item.stage='pending';
      return Response.json({accepted:true});
    }
    if(path!=='/api/knowledge-bases/tasks') throw Error(path);
    return Response.json(JSON.parse(String(init.body)).id?
      {...item,document:doc,steps:[],canRetry:true,error:item.status==='failed'?'KNOWLEDGE_VERSION_CONFLICT':undefined}:{items:[item]});
  });
  try {
    history.replaceState(null,'','/knowledge/tasks');
    await render(<KnowledgeActivity kind="tasks"/>);
    if(locationName==='详情') {
      await click('.ka-row');
      expect(host.textContent).toContain('加工任务版本冲突');
    }
    const button=host.querySelector<HTMLButtonElement>('.ka-start')!;
    expect(button.textContent).toBe('重新加工');
    expect(retry).not.toHaveBeenCalled();
    await flush(()=>{button.click();button.click();});
    expect(button.disabled).toBe(true);
    expect(retry).toHaveBeenCalledExactlyOnceWith({generation:baseId,revision:'3'},expect.any(String));
    await flush(accept);
    expect(host.querySelector('.ka-status')?.textContent).toBe('排队中');
    expect(host.querySelector('.ka-start')).toBeNull();
    expect(!!host.querySelector('.ka-row')).toBe(locationName==='列表');
  } finally {history.replaceState(null,'',before);}
});

it('只读成员无法在列表和详情重新加工失败任务',async()=>{
  const before=location.href;
  const item={id:documentId,baseId,name:doc.name,status:'failed',progress:0,generation:baseId,revision:'3'};
  vi.stubGlobal('fetch',async (path:string,init:RequestInit)=>path==='/api/knowledge-bases'
    ?Response.json({items:[{...base,canManage:false}]})
    :Response.json(JSON.parse(String(init.body)).id?{...item,document:doc,steps:[],canRetry:false}:{items:[item]}));
  try {
    history.replaceState(null,'','/knowledge/tasks');
    await render(<KnowledgeActivity kind="tasks"/>);
    expect(host.querySelector('.ka-start')).toBeNull();
    await click('.ka-row');
    expect(host.querySelector('.ka-status')?.textContent).toBe('失败');
    expect(host.querySelector('.ka-start')).toBeNull();
  } finally {history.replaceState(null,'',before);}
});

it('服务中断后等待手动继续，仅提交当前加工代次和版本',async()=>{
  const before=location.href;
  const resume=vi.fn();
  const item={id:documentId,baseId,name:'条款.pdf',status:'paused',started:10,updated:11,
    progress:65,stage:'embedding',generation:baseId,revision:'9'};
  vi.stubGlobal('fetch',async (path:string,init:RequestInit)=>{
    if(path==='/api/knowledge-bases') return Response.json({items:[{...base,canManage:true}]});
    if(path===documentPath+'/resume') {
      resume(JSON.parse(String(init.body)));
      return Response.json({accepted:true});
    }
    if(path!=='/api/knowledge-bases/tasks') throw Error(path);
    return Response.json(JSON.parse(String(init.body)).id?
      {...item,document:{...doc,id:documentId},steps:[],nextStage:'embedding',canResume:true}:{items:[item]});
  });
  try {
    history.replaceState(null,'','/knowledge/tasks');
    await render(<KnowledgeActivity kind="tasks"/>);
    expect(host.querySelector('.ka-start')?.textContent).toBe('开始加工');
    await click('.ka-row');
    expect(host.textContent).toContain('从「向量化」继续');
    expect(host.querySelectorAll('.ka-node button[data-state="已中断"]')).toHaveLength(1);
    expect(host.querySelector('.ka-track')?.textContent?.match(/向量化/g)).toHaveLength(1);
    await click('.ka-node button[data-state="未开始"]');
    expect(host.querySelector('.ka-inspect')?.textContent).toContain('写入关键词与向量索引');
    expect(resume).not.toHaveBeenCalled();
    await click('.ka-resume button');
    expect(resume).toHaveBeenCalledExactlyOnceWith({generation:baseId,revision:'9'});
  } finally {history.replaceState(null,'',before);}
});

it('选择加工链路步骤时只展示当前步骤的指标和调用', async()=>{
  const before=location.href;
  const steps=[
    {stage:'pending',time:10,updated:10,progress:0},
    {stage:'parse',time:20,updated:20,progress:5},
    {stage:'vision',time:30,updated:32,progress:15,item:{ordinal:1,total:2,chunk:2},
      calls:[{op:'describe',time:31,ms:6,count:1,chunk:2,model:'图片模型',chars:90,tokens:12}]},
    {stage:'enrichment',time:33,updated:36,progress:35,
      calls:[{op:'summary',time:34,ms:2,count:1,model:'对话模型',version:2,chars:26,tokens:7}]},
    {stage:'embedding',time:40,updated:40,progress:65},
    {stage:'ready',time:50,updated:50,progress:100},
  ];
  vi.stubGlobal('fetch',async (path:string)=>path==='/api/knowledge-bases'?Response.json({items:[base]}):
    Response.json({status:'ready',generation:baseId,document:doc,started:10,updated:50,dimensions:1024,steps}));
  try {
    history.replaceState(null,'','/knowledge/tasks?resource='+baseId+'&record='+documentId);
    await render(<KnowledgeActivity kind="tasks"/>);
    const facts=()=>host.querySelector('.ka-inspect')?.textContent;
    expect(facts()).toContain('已发布切片');
    await click('.ka-node:nth-child(3) button');
    expect(facts()).toContain('图片模型');
    expect(facts()).toContain('切片 #2');
    expect(facts()).not.toContain('已发布切片');
    await click('.ka-node:nth-child(4) button');
    expect(facts()).toContain('知识库摘要 · 对话模型 · v2');
    await click('.ka-node:nth-child(2) button');
    expect(facts()).toContain('切片方式');
    expect(facts()).not.toContain('图片模型');
    expect(host.querySelector('.ka-summary')?.textContent).toContain('任务 ID');
  } finally {history.replaceState(null,'',before);}
});
