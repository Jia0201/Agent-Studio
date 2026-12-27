// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { AgentStudioRoute } from '../AgentStudioRoute';

const path = '/api/studio/external-agent-connections';
const firstPage = path + '?page=1&pageSize=12&sort=updated';
const metadata = {page:1, pageSize:12, total:1};
const configuration = {
  name: '订单客服', url: 'https://orders.example.test/agent', goal: '查询订单状态',
  observationMode: 'basic', credentialAlias: '', timeoutSeconds: 30,
};
const draft = {
  id: '11111111-1111-4111-8111-111111111111', revision: 1,
  versionId: '22222222-2222-4222-8222-222222222222', configuration,
  createdAt: '2026-12-15T00:00:00Z', updatedAt: '2026-12-16T00:00:00Z',
  contentSha256: 'a'.repeat(64), configurationStatus: 'draft',
  configurationValidation: 'valid', connectionStatus: 'not_tested',
  authenticationStatus: 'not_tested', capabilitiesStatus: 'not_tested',
  executionEnabled: false,
};
const request = vi.fn<typeof fetch>();
let host: HTMLDivElement;
let root: Root;
let client: QueryClient;

function button(text: string) {
  const target = [...document.querySelectorAll('button')].find(
    el => el.textContent?.trim() === text || el.getAttribute('aria-label') === text
  );
  if (!target) throw new Error('找不到按钮 ' + text);
  return target;
}
const click = (text: string) => act(async () => button(text).click());
const field = (name: string) => document.querySelector<HTMLInputElement | HTMLTextAreaElement>('#external-' + name)!;
function fill(name: string, value: string) {
  const target = field(name);
  Object.getOwnPropertyDescriptor(Object.getPrototypeOf(target), 'value')!.set!.call(target, value);
  target.dispatchEvent(new Event('input', { bubbles:true }));
}
async function create(url = configuration.url) {
  await click('接入外部 Agent');
  await act(async () => {
    fill('name', '  ' + configuration.name + '  ');
    fill('url', url);
    fill('goal', configuration.goal);
  });
  await click('保存草稿');
}
async function render(workspaceId = 'workspace') {
  client.setQueryData(['actor'], { userId:'user', workspaceId });
  await act(async () => root.render(
    <QueryClientProvider client={client}>
      <AgentStudioRoute key={workspaceId} sidebarOpen openSidebar={() => {}} />
    </QueryClientProvider>
  ));
}
beforeEach(async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  window.history.replaceState(null, '', '/agents');
  vi.stubGlobal('fetch', (url:string, init:RequestInit) => url.startsWith('/api/agent-applications?')
    ? Promise.resolve(Response.json({...metadata, total:0, nextCursor:null, items:[]}))
    : request(url, init));
  client = new QueryClient({ defaultOptions:{ queries:{retry:false, staleTime:Infinity} } });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  await render();
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  request.mockReset();
  window.history.replaceState(null, '', '/');
  vi.unstubAllGlobals();
});

it('只在选中外部接入时列出草稿，创建与编辑带幂等键，不触发执行或外呼', async () => {
  const saved = {...draft, configuration:{...configuration, observationMode:'enhanced', timeoutSeconds:60, credentialAlias:'orders'}};
  request.mockResolvedValueOnce(Response.json(draft, {status:201}));
  expect(request).not.toHaveBeenCalled();
  await create();
  const [url, init] = request.mock.calls[0];
  expect(url).toBe(path);
  expect(init?.method).toBe('POST');
  expect(JSON.parse(String(init?.body))).toEqual(configuration);
  expect(new Headers(init?.headers).get('X-Studio-Request')).toBe('1');
  const key = new Headers(init?.headers).get('Idempotency-Key');
  expect(key).toBeTruthy();
  expect(document.querySelector('#external-name')).toBeNull();
  expect(host.textContent).toContain('草稿已保存');
  request.mockResolvedValueOnce(Response.json({...metadata,items:[saved]}));
  await click('外部接入');
  await act(async () => { await vi.waitFor(() => expect(host.textContent).toContain(configuration.name)); });
  expect(request.mock.calls[1][0]).toBe(firstPage);
  expect(host.textContent).toContain('未验证');
  expect(host.querySelector('[aria-label="删除 订单客服"]')).toBeNull();
  const footer = host.querySelector('.as-app-card .directory-card-footer')!;
  expect(footer.querySelectorAll('button')).toHaveLength(1);
  expect(footer.querySelector('.studio-card-quick-actions .studio-card-icon-btn')?.getAttribute('aria-label'))
    .toBe('修改连接 订单客服');
  expect(footer.firstElementChild?.querySelector('time')?.dateTime).toBe(saved.updatedAt);
  await click('编辑连接草稿 订单客服');
  expect(field('goal').value).toBe(configuration.goal);
  await act(async () => fill('goal', '查询物流'));
  const changed = {...saved.configuration, goal:'查询物流'};
  const edited = {...saved, configuration:changed, revision:2};
  request.mockResolvedValueOnce(Response.json(edited))
    .mockResolvedValueOnce(Response.json({...metadata,items:[edited]}));
  await click('保存草稿');
  const [address, patch] = request.mock.calls[2];
  expect(address).toBe(path + '/' + draft.id);
  expect(patch?.method).toBe('PATCH');
  expect(new Headers(patch?.headers).get('If-Match')).toBe('1');
  expect(new Headers(patch?.headers).get('Idempotency-Key')).not.toBe(key);
  expect(JSON.parse(String(patch?.body))).toEqual(changed);
  expect(request).toHaveBeenCalledTimes(4);
  expect(request.mock.calls[3][0]).toBe(firstPage);
  await act(async () => { await vi.waitFor(() => expect(host.textContent).toContain(changed.goal)); });
});

it.each(['https://user@service.example.test','https://service.example.test/?test=1','https://service.example.test/#test','file:///sample'])(
  '拒绝 URL 内认证信息、查询、片段或无效协议 %s', async url => {
    await create(url);
    expect(request).not.toHaveBeenCalled();
    expect(document.querySelector('[role=alert]')?.textContent).toContain('服务地址');
    expect(field('goal').value).toBe(configuration.goal);
  }
);

it('未知结果不自动重试，用户明确重试时沿用原请求和幂等键', async () => {
  request.mockRejectedValueOnce(new TypeError('network error'));
  await create();
  expect(document.body.textContent).toContain('结果未知');
  expect(field('goal').disabled).toBe(true);
  expect(request).toHaveBeenCalledTimes(1);
  request.mockResolvedValueOnce(Response.json(draft, {status:201}));
  await click('按原请求重试');
  expect(request).toHaveBeenCalledTimes(2);
  const [a,b] = request.mock.calls.map(([,init])=>init!);
  expect(a.body).toBe(b.body);
  expect(new Headers(a.headers).get('Idempotency-Key')).toBe(new Headers(b.headers).get('Idempotency-Key'));
});

it('冲突保留输入，关闭前需确认，切换空间后不保留上一个空间的输入', async () => {
  request.mockResolvedValueOnce(Response.json({code:'REVISION_CONFLICT'}, {status:409}));
  await create();
  expect(document.body.textContent).toContain('冲突');
  expect(field('name').value.trim()).toBe(configuration.name);
  await click('取消');
  expect(document.body.textContent).toContain('放弃修改');
  await click('继续编辑');
  expect(field('goal').value).toBe(configuration.goal);
  await render('other');
  await click('接入外部 Agent');
  expect(field('goal').value).toBe('');
  expect(request).toHaveBeenCalledTimes(1);
});

it('拒绝虚构已连接的列表响应，手动重读后展示合同中的未验证草稿', async () => {
  const lists = (JSON.parse(readFileSync('../studio-contracts/fixtures/external-agent-connections.json', 'utf8'))
    .cases as {definition:string; valid:boolean; value:object}[]).filter(item => item.definition === 'list');
  request.mockResolvedValueOnce(Response.json({...metadata, ...lists.find(item => !item.valid)?.value}));
  await click('外部接入');
  await act(async () => { await vi.waitFor(() => expect(host.textContent).toContain('连接草稿加载失败')); });
  expect(host.textContent).not.toContain('Orders');
  request.mockResolvedValueOnce(Response.json({...metadata, ...lists.find(item => item.valid)?.value}));
  await click('重新加载');
  await act(async () => { await vi.waitFor(() => expect(host.textContent).toContain('Orders')); });
  expect(host.textContent).toContain('未验证');
  expect(request).toHaveBeenCalledTimes(2);
});

it('保存过程中不重复发送，切换空间即中止请求，迟到的回执不会覆盖新表单', async () => {
  let finish!: (response: Response) => void;
  request.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  await create();
  const form = field('name').form!;
  await act(async () => { form.dispatchEvent(new Event('submit', { cancelable: true, bubbles: true })); });
  expect(request).toHaveBeenCalledTimes(1);
  await render('other');
  expect(request.mock.calls[0][1]?.signal?.aborted).toBe(true);
  await click('接入外部 Agent');
  await act(async () => fill('name', '新空间的客服'));
  await act(async () => finish(Response.json(draft, { status:201 })));
  expect(field('name').value).toBe('新空间的客服');
  expect(host.textContent).not.toContain('草稿已保存');
});

it('外部连接按页读取，翻页时不加载全部连接或重复读取首页', async () => {
  const name = '第二页的外部连接';
  request.mockResolvedValueOnce(Response.json({...metadata, total:13, items:[draft]}))
    .mockResolvedValueOnce(Response.json({...metadata, total:13, page:2,
      items:[{...draft, configuration:{...configuration, name}}]}));
  await click('外部接入');
  await act(async () => { await vi.waitFor(() => expect(host.textContent).toContain('1 / 2')); });
  await click('Agent 操场下一页');
  await act(async () => { await vi.waitFor(() => expect(host.textContent).toContain(name)); });
  expect(request.mock.calls.map(([url]) => url)).toEqual([firstPage, path + '?page=2&pageSize=12&sort=updated']);
  expect(host.textContent).not.toContain(configuration.name);
});
