// @vitest-environment jsdom
import { act, type ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { apiResponse } from '@/shared/api/client';
import { CitedAnswer } from './CitedAnswer';
import KnowledgePage from './KnowledgePage';
import { KnowledgeBinding } from './KnowledgeBinding';
import { fileProblem } from './Manage';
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
it('仅允许五种文档，空文件和超限文档不能提交', () => {
  for (const ext of ['txt','md','csv','PDF','docx'])
    expect(fileProblem(new File(['ok'],'资料.'+ext))).toBe('');
  expect(fileProblem(new File(['ok'],'资料.js'))).toBeTruthy();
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
