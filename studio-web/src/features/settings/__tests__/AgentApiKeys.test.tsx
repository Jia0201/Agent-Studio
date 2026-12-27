// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { AgentApiKeys } from '../AgentApiKeys';
import { createKey, updateKey, updateKeyRate, defaultKeyRate, type KeyView, type AgentOption } from '../agentKeys';

const path = '/api/agent-api-keys';
const creation = JSON.parse(readFileSync('../studio-contracts/fixtures/agent-api-key-create.json', 'utf8'));
const edits = JSON.parse(readFileSync('../studio-contracts/fixtures/agent-api-key-update.json', 'utf8'));
const limitation = JSON.parse(readFileSync('../studio-contracts/fixtures/agent-api-key-limit.json', 'utf8'));
const directory = JSON.parse(readFileSync('../studio-contracts/fixtures/agent-api-key-directory.json', 'utf8'));
const options: AgentOption[] = directory.optionPage.valid[0].items;
const sample: KeyView = {...directory.keyPage.valid[0].items[0], expiresAt: new Date(Date.now() + 86400000).toISOString()};
const urlOf = (url: RequestInfo | URL) => new URL(String(url), 'https://studio.test');
function pageResponse(url: RequestInfo | URL, items: unknown[]) {
  const query = urlOf(url).searchParams;
  const page = Number(query.get('page')), pageSize = Number(query.get('pageSize'));
  if (!page || !pageSize) return Response.json({error: 'INVALID_QUERY'}, {status: 400});
  return Response.json({items: items.slice((page - 1) * pageSize, page * pageSize), total: items.length, page, pageSize});
}
const http = vi.fn<typeof fetch>();
let client: QueryClient;
let host: HTMLDivElement;
let root: Root;
let list: KeyView[];
let marker: string;
const submit = () => document.querySelector<HTMLButtonElement>('button[type=submit]')!;
const button = (label: string) => [...document.querySelectorAll('button')].find(node => node.textContent?.trim() === label)!;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.stubGlobal('fetch', http);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({defaultOptions: {queries: {retry: false, staleTime: Infinity}}});
  client.setQueryData(['actor'], {userId: 'test', workspaceId: 'a'});
  list = [];
  marker = crypto.randomUUID();
  http.mockImplementation(async (url, init) => {
    const {pathname, searchParams} = urlOf(url);
    const search = searchParams.get('search') ?? '';
    if (pathname === path + '/options') return pageResponse(url, options.filter(option => option.name.includes(search)));
    if (init?.method === 'POST') {
      const {requestsPerSecond, expiresInDays} = JSON.parse(String(init.body));
      list = [{...sample, requestsPerSecond, expiresAt: expiresInDays === 0 ? null : sample.expiresAt}];
      return Response.json({...list[0], secret: marker}, {status: 201});
    }
    if (init?.method === 'PUT') {
      const {expiresInDays, ...changes} = JSON.parse(String(init.body));
      const source = list[0] ?? sample;
      const expiresAt = expiresInDays === 0 ? null : expiresInDays ? sample.expiresAt : source.expiresAt;
      list = [{...source, ...changes, expiresAt, revision: changes.revision + 1}];
      return Response.json(list[0]);
    }
    if (init?.method === 'DELETE' && pathname.endsWith('/record')) {
      list = [];
      return Response.json({id: sample.id, deleted: true});
    }
    if (init?.method === 'DELETE') {
      list = [{...sample, revokedAt: new Date().toISOString()}];
      return Response.json(list[0]);
    }
    if (pathname === path + '/' + sample.id) return Response.json(list[0]);
    return pageResponse(url, list.filter(entry => [entry.name, ...entry.applicationIds.map(id =>
      options.find(option => option.id === id)?.name ?? id)].some(value => value.includes(search))));
  });
});
afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  http.mockReset();
  vi.unstubAllGlobals();
});

async function settle(action: () => void) {
  await act(async () => {action();});
  await act(async () => {await new Promise(resolve => setTimeout(resolve, 20));});
}
const mount = (workspaceId = 'a') => settle(() => root.render(<QueryClientProvider client={client}>
  <AgentApiKeys workspaceId={workspaceId} key={workspaceId}/>
</QueryClientProvider>));
function fill(label: string, value: string) {
  const input = document.querySelector<HTMLInputElement>('input[aria-label="' + label + '"]')!;
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
  input.dispatchEvent(new Event('input', {bubbles: true}));
}
async function search(label: string, text: string) {
  await settle(() => fill(label, text));
  await act(async () => {await new Promise(resolve => setTimeout(resolve, 210));});
  await settle(() => {});
}
async function prepare() {
  await mount();
  await settle(() => button('创建 API Key').click());
  await settle(() => submit().click());
  expect(document.body.textContent).toContain('请至少选择一个智能体');
  await settle(() => fill('密钥名称', ' 售后 '));
  await search('搜索可授权的智能体', '物流');
  expect(document.querySelectorAll('[type=checkbox]')).toHaveLength(1);
  await settle(() => document.querySelector<HTMLInputElement>('[type=checkbox]')!.click());
  await search('搜索可授权的智能体', '订单');
  expect(document.querySelector('[aria-label="移除 物流助手"]')).not.toBeNull();
}

it('按选择的范围只创建一次，密钥不进入查询缓存，关闭后无法再次读取', async () => {
  await prepare();
  await settle(() => {submit().click(); submit().click();});
  const writes = http.mock.calls.filter(([,init]) => init?.method === 'POST');
  expect(writes).toHaveLength(1);
  expect(JSON.parse(String(writes[0][1]?.body))).toEqual({
    name: '售后', applicationIds: ['demo-service'], expiresInDays: 30, requestsPerSecond: 30,
  });
  expect(document.querySelector('textarea')?.value === marker).toBe(true);
  expect(JSON.stringify(client.getQueryCache().getAll().map(q => q.state.data)).includes(marker)).toBe(false);
  expect(new Headers(writes[0][1]?.headers).get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
  await settle(() => button('已保存，关闭').click());
  expect(host.querySelector('[aria-label="刷新"]')).toBeNull();
  expect(host.querySelector('.key-filters > .btn:last-child')?.textContent).toContain('创建 API Key');
  expect(document.querySelector('textarea')).toBeNull();
  expect(document.body.textContent?.includes(marker)).toBe(false);
  expect(host.querySelector('tbody')?.textContent).toContain('物流助手');
  expect(host.querySelector('.key-actions')?.textContent).toBe('');
  await settle(() => button('售后').click());
  await settle(() => button('撤销').click());
  expect(document.querySelector('[role=dialog]')?.textContent).toContain('物流助手');
  await settle(() => button('取消').click());
  expect(http.mock.calls.some(([,init]) => init?.method === 'DELETE')).toBe(false);
  await settle(() => button('售后').click());
  await settle(() => button('撤销').click());
  await settle(() => button('确认撤销').click());
  expect(http.mock.calls.filter(([,init]) => init?.method === 'DELETE').map(([url]) => url)).toEqual([path + '/' + sample.id]);
  expect(host.querySelector('tbody')?.textContent).toContain('已撤销');
  expect(button('撤销')).toBeUndefined();
});

const editRate = () => host.querySelector<HTMLButtonElement>('[aria-label="修改 售后 的请求上限"]');

it('每秒请求上限仅接受范围内的正整数，服务端校验失败后可以继续修改', async () => {
  await prepare();
  for (const value of ['', '0', '1.2', '1e2', '2147483648']) {
    await settle(() => fill('每秒请求上限', value));
    await settle(() => submit().click());
    expect(document.querySelector('[aria-label="每秒请求上限"]')?.getAttribute('aria-invalid')).toBe('true');
  }
  expect(http.mock.calls.some(([,init]) => init?.method === 'POST')).toBe(false);
  http.mockResolvedValueOnce(Response.json({error: 'INVALID_KEY_RATE_LIMIT'}, {status: 400}));
  await settle(() => fill('每秒请求上限', '1'));
  await settle(() => submit().click());
  expect(document.querySelector('[role=dialog] [role=alert]')?.textContent).toContain('整数');
  await settle(() => fill('每秒请求上限', '2147483647'));
  await settle(() => submit().click());
  expect(document.querySelector('textarea')?.value === marker).toBe(true);
  expect(host.textContent).toContain('2147483647 次/秒');
});

it('创建回执上限不匹配时不展示一次性密钥', async () => {
  await prepare();
  http.mockResolvedValueOnce(Response.json({...sample, requestsPerSecond: 99, secret: marker}, {status: 201}));
  await settle(() => submit().click());
  expect(document.body.textContent).toContain('未能确认操作结果');
  expect(document.querySelector('textarea')).toBeNull();
});

it('旧密钥默认每秒 30 次，修改仅提交限额、版本与幂等键', async () => {
  list = [sample];
  await mount();
  expect(host.textContent).toContain('30 次/秒');
  await settle(() => editRate()!.click());
  expect(submit().disabled).toBe(true);
  await settle(() => fill('每秒请求上限', '50'));
  await settle(() => {submit().click(); submit().click();});
  const writes = http.mock.calls.filter(([,init]) => init?.method === 'PUT');
  expect(writes).toHaveLength(1);
  expect(writes[0][0]).toBe(path + '/' + sample.id + '/rate-limit');
  expect(JSON.parse(String(writes[0][1]?.body))).toEqual({requestsPerSecond: 50, revision: 1});
  expect(new Headers(writes[0][1]?.headers).get('Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
  expect(host.textContent).toContain('50 次/秒');
  expect(document.querySelector('[role=dialog]')).toBeNull();
});

it('版本冲突后保留输入，仅用户再次确认时才提交最新修订号', async () => {
  list = [sample];
  await mount();
  await settle(() => editRate()!.click());
  await settle(() => fill('每秒请求上限', '25'));
  list = [{...sample, requestsPerSecond: 60, revision: 2}];
  http.mockResolvedValueOnce(Response.json({error: 'KEY_REVISION_CONFLICT'}, {status: 409}));
  await settle(() => submit().click());
  expect(document.body.textContent).toContain('密钥已更新');
  expect(submit()).toBeNull();
  await settle(() => button('刷新列表').click());
  expect(document.querySelector<HTMLInputElement>('[aria-label="每秒请求上限"]')?.value).toBe('25');
  expect(submit().disabled).toBe(false);
  expect(host.textContent).toContain('60 次/秒');
  expect(http.mock.calls.filter(([,init]) => init?.method === 'PUT')).toHaveLength(1);
  list = [{...sample, requestsPerSecond: 25, revision: 3}];
  http.mockResolvedValueOnce(Response.json(list[0]));
  await settle(() => submit().click());
  const writes = http.mock.calls.filter(([,init]) => init?.method === 'PUT');
  expect(writes).toHaveLength(2);
  expect(JSON.parse(String(writes[1][1]?.body))).toEqual({requestsPerSecond: 25, revision: 2});
  expect(host.textContent).toContain('25 次/秒');
});

it('缺少修订号时只显示请求上限', async () => {
  list = [{...sample, revision: undefined}];
  await mount();
  expect(host.textContent).toContain('30 次/秒');
  expect(editRate()).toBeNull();
});

it('创建超时后保留标识和输入，只核对原请求回执，不重放请求', async () => {
  await prepare();
  http.mockRejectedValueOnce(new DOMException('timeout', 'TimeoutError'));
  await settle(() => submit().click());
  expect(document.body.textContent).toContain('未能确认操作结果');
  expect(submit()).toBeNull();
  const key = new Headers(http.mock.calls.find(([, init]) => init?.method === 'POST')![1]?.headers).get('Idempotency-Key');
  http.mockResolvedValueOnce(Response.json({error:'KEY_REQUEST_NOT_FOUND'}, {status:404}));
  await settle(() => button('核对结果').click());
  expect(http.mock.calls.at(-1)?.[0]).toBe(path + '/requests/' + key + '?operation=create');
  expect(document.querySelector<HTMLInputElement>('[aria-label="密钥名称"]')?.value).toBe(' 售后 ');
  expect(submit()).toBeNull();
  list = [sample];
  http.mockResolvedValueOnce(Response.json(sample));
  await settle(() => button('核对结果').click());
  expect(http.mock.calls.filter(([url]) => String(url).includes('/requests/' + key))).toHaveLength(2);
  expect(document.querySelector('textarea')).toBeNull();
  expect(document.body.textContent).toContain('已创建');
  expect(http.mock.calls.filter(([,init]) => init?.method === 'POST')).toHaveLength(1);
  expect(document.querySelector('[role=dialog]')).toBeNull();
});

it('到期或撤销的密钥不能再撤销，按授权对象搜索，切换空间清除旧列表', async () => {
  list = [{...sample, expiresAt: '2020-01-01T00:00:00Z'}, {...sample, id:crypto.randomUUID(), name: '咨询',
    applicationIds: ['demo-order'], revokedAt: new Date().toISOString()}];
  await mount();
  expect(host.textContent).toContain('已过期');
  expect(host.querySelector('[title="修改请求上限"]')).toBeNull();
  expect(button('撤销')).toBeUndefined();
  await search('搜索名称或智能体', '订单');
  expect(host.querySelectorAll('tbody tr')).toHaveLength(1);
  expect(host.querySelector('tbody')?.textContent).toContain('咨询');
  list = [];
  await mount('b');
  expect(host.textContent).not.toContain('咨询');
  expect(host.textContent).toContain('尚未创建');
});

it('同名智能体通过标识区分，授权对象失效后保留输入并阻止重试', async () => {
  const sameName = options.map(item => ({...item, name: '同名助手'}));
  let choices = sameName;
  http.mockImplementation(async (url, init) => {
    if (init?.method === 'POST') {
      choices = sameName.slice(0, 1);
      return Response.json({error: 'AGENT_NOT_FOUND'}, {status: 404});
    }
    return pageResponse(url, urlOf(url).pathname === path ? [] : choices);
  });
  await mount();
  await settle(() => button('创建 API Key').click());
  await settle(() => fill('密钥名称', '内部调用'));
  const second = [...document.querySelectorAll('.key-options label')].find(item => item.textContent?.includes('同名助手 · demo-service'));
  await settle(() => second!.querySelector('input')!.click());
  await settle(() => submit().click());
  expect(document.querySelector<HTMLInputElement>('[aria-label="密钥名称"]')?.value).toBe('内部调用');
  expect(document.body.textContent).toContain('请移除已失效的智能体');
  expect(submit().disabled).toBe(true);
});

it('列表拒绝访问时明确显示权限状态，不把服务端回显写入查询缓存', async () => {
  http.mockImplementation(async url => urlOf(url).pathname === path
    ? Response.json({message: '上游回显' + marker, details: {secret: marker}}, {status: 403})
    : pageResponse(url, options));
  await mount();
  const errors = client.getQueryCache().getAll().map(q => q.state.error);
  expect(JSON.stringify(errors).includes(marker)).toBe(false);
  expect(document.body.textContent?.includes(marker)).toBe(false);
  expect(host.querySelector('[role=alert]')?.textContent).toContain('权限');
  expect(button('创建 API Key').disabled).toBe(true);
  expect(button('撤销')).toBeUndefined();
});

it('授权候选列表拒绝访问时保留可读密钥列表并禁止创建', async () => {
  http.mockImplementation(async url => urlOf(url).pathname === path
    ? pageResponse(url, [sample]) : Response.json({}, {status: 403}));
  await mount();
  expect(host.textContent).toContain('售后');
  expect(host.querySelector('[role=alert]')?.textContent).toContain('权限');
  expect(button('创建 API Key').disabled).toBe(true);
});

it('跨空间切换后丢弃迟到的创建回执，不恢复旧查询或显示一次性密钥', async () => {
  await prepare();
  let finish!: (response: Response) => void;
  http.mockReturnValueOnce(new Promise(resolve => {finish = resolve;}));
  await settle(() => submit().click());
  await mount('b');
  client.removeQueries({queryKey: ['agent-api-keys', 'test', 'a']});
  await settle(() => finish(Response.json({...sample, secret: marker}, {status: 201})));
  expect(client.getQueryCache().findAll({queryKey: ['agent-api-keys', 'test', 'a']}).length).toBe(0);
  expect(document.querySelector('textarea')).toBeNull();
  expect(host.textContent).not.toContain('售后');
  expect(host.textContent).toContain('尚未创建');
});

it('服务端拒绝有效期时定位字段，保留输入且不回显上游内容', async () => {
  await prepare();
  http.mockResolvedValueOnce(Response.json({error: 'INVALID_KEY_EXPIRY', message: '上游回显' + marker}, {status: 400}));
  await settle(() => submit().click());
  expect(document.querySelector('[role=dialog] [role=alert]')?.textContent).toContain('有效期');
  expect(document.querySelector<HTMLInputElement>('[aria-label="密钥名称"]')?.value).toBe(' 售后 ');
  expect(document.body.textContent?.includes(marker)).toBe(false);
  expect(http.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1);
});

it('授权候选标识重复时不展示有歧义的操作入口', async () => {
  http.mockImplementation(async url => pageResponse(url, urlOf(url).pathname === path ? [] : [options[0], options[0]]));
  await mount();
  expect(button('创建 API Key').disabled).toBe(true);
  expect(host.querySelector('[role=alert]')?.textContent).toContain('无法读取');
});

it('密钥与授权候选分别请求服务端分页，授权跨页保留，搜索后回到第一页', async () => {
  list = Array.from({length: 13}, (_, i) => ({...sample, id: crypto.randomUUID(), name: '密钥' + (i + 1)}));
  const agents = Array.from({length: 13}, (_, i) => ({id: 'app-' + i, name: '助手' + (i + 1)}));
  http.mockImplementation(async url => {
    const {pathname, searchParams} = urlOf(url);
    const source = pathname === path ? list : agents;
    return pageResponse(url, source.filter(item => item.name.includes(searchParams.get('search') ?? '')));
  });
  await mount();
  expect(host.querySelectorAll('tbody tr')).toHaveLength(12);
  await settle(() => host.querySelector<HTMLButtonElement>('[aria-label="API Key下一页"]')!.click());
  expect(http.mock.calls.at(-1)?.[0]).toBe(path + '?page=2&pageSize=12');
  expect(host.querySelectorAll('tbody tr')).toHaveLength(1);
  expect(host.querySelector('tbody')?.textContent).toContain('密钥13');
  await search('搜索名称或智能体', '密钥12');
  expect(urlOf(http.mock.calls.at(-1)![0]).searchParams.get('page')).toBe('1');
  expect(host.querySelector('tbody')?.textContent).toContain('密钥12');
  await settle(() => button('创建 API Key').click());
  await settle(() => document.querySelector<HTMLInputElement>('[type=checkbox]')!.click());
  await settle(() => document.querySelector<HTMLButtonElement>('[aria-label="授权智能体下一页"]')!.click());
  expect(http.mock.calls.at(-1)?.[0]).toBe(path + '/options?page=2&pageSize=12');
  await settle(() => document.querySelector<HTMLInputElement>('[type=checkbox]')!.click());
  expect(document.querySelector('.key-selection')?.textContent).toContain('助手1 · app-0');
  expect(document.querySelector('.key-selection')?.textContent).toContain('助手13 · app-12');
});

it('修改超时只核对原修改回执，未确认时保留输入且不重复写入', async () => {
  list = [sample];
  await mount();
  await settle(() => editRate()!.click());
  await settle(() => fill('每秒请求上限', '40'));
  http.mockResolvedValueOnce(Response.json({}, {status: 503}));
  await settle(() => submit().click());
  const key = new Headers(http.mock.calls.at(-1)![1]?.headers).get('Idempotency-Key');
  http.mockResolvedValueOnce(Response.json({error: 'KEY_REQUEST_NOT_FOUND'}, {status: 404}));
  await settle(() => button('核对结果').click());
  expect(http.mock.calls.at(-1)?.[0]).toBe(path + '/requests/' + key + '?operation=rate-limit');
  expect(document.querySelector<HTMLInputElement>('[aria-label="每秒请求上限"]')?.value).toBe('40');
  expect(submit()).toBeNull();
  list = [{...sample, revision: 2, requestsPerSecond: 40}];
  http.mockResolvedValueOnce(Response.json(list[0]));
  await settle(() => button('核对结果').click());
  expect(host.textContent).toContain('40 次/秒');
  expect(http.mock.calls.filter(([,init]) => init?.method === 'PUT')).toHaveLength(1);
  expect(document.querySelector('[role=dialog]')).toBeNull();
});

it('已过期或已撤销的密钥收到明确错误并锁定提交', async () => {
  list = [sample];
  await mount();
  await settle(() => editRate()!.click());
  await settle(() => fill('每秒请求上限', '40'));
  list = [{...sample, revokedAt: new Date().toISOString()}];
  http.mockResolvedValueOnce(Response.json({error: 'API_KEY_INACTIVE'}, {status: 409}));
  await settle(() => submit().click());
  expect(document.querySelector('[role=dialog]')?.textContent).toContain('已过期、已撤销');
  expect(submit()).toBeNull();
  await settle(() => button('关闭').click());
  expect(editRate()).toBeNull();
});

it('创建请求重放的公开回执不展示一次性密钥，提示用户先撤销再重建', async () => {
  await prepare();
  list = [sample];
  http.mockResolvedValueOnce(Response.json(sample));
  await settle(() => submit().click());
  expect(host.textContent).toContain('请先撤销');
  expect(document.querySelector('textarea')).toBeNull();
  expect(document.querySelector('[role=dialog]')).toBeNull();
});

it('共享创建和修改样例按合同传输，仅提交白名单字段，非法值不会触发请求', async () => {
  for (const input of creation.valid) {
    const {name, applicationIds, expiresInDays, requestsPerSecond = defaultKeyRate} = input;
    http.mockResolvedValueOnce(Response.json({...sample, name, applicationIds, requestsPerSecond, expiresAt: expiresInDays === 0 ? null : sample.expiresAt, secret: marker}, {status: 201}));
    await createKey(crypto.randomUUID(), name, applicationIds, expiresInDays, requestsPerSecond);
    expect(JSON.parse(String(http.mock.calls.at(-1)?.[1]?.body))).toEqual({...input, requestsPerSecond});
  }
  for (const input of limitation.valid) {
    const {revision, requestsPerSecond} = input;
    http.mockResolvedValueOnce(Response.json({...sample, revision: revision + 1, requestsPerSecond}));
    await updateKeyRate(crypto.randomUUID(), {...sample, revision}, requestsPerSecond);
    expect(JSON.parse(String(http.mock.calls.at(-1)?.[1]?.body))).toEqual(input);
  }
  for (const input of limitation.invalid) {
    const {revision, requestsPerSecond} = input;
    if (input.name) {
      await updateKeyRate(crypto.randomUUID(), {...sample, ...input}, requestsPerSecond);
      expect(JSON.parse(String(http.mock.calls.at(-1)?.[1]?.body))).toEqual({revision, requestsPerSecond});
    } else {
      await expect(updateKeyRate(crypto.randomUUID(), {...sample, revision}, requestsPerSecond)).rejects.toThrow();
    }
  }
  for (const input of creation.invalid) {
    await expect(createKey(crypto.randomUUID(), input.name, input.applicationIds, input.expiresInDays, input.requestsPerSecond)).rejects.toThrow();
  }
  for (const id of directory.keyId.invalid) {
    await expect(updateKeyRate(crypto.randomUUID(), {...sample, id}, 40)).rejects.toThrow();
  }
  expect(http).toHaveBeenCalledTimes(creation.valid.length + limitation.valid.length + 1);
});

async function chooseExpiry(label: string) {
  await settle(() => document.querySelector<HTMLButtonElement>('button[aria-label="有效期"]')!.click());
  await settle(() => button(label).click());
}

it('新建支持长期，未填写频率时保留每秒 30 次的初始值', async () => {
  await prepare();
  await chooseExpiry('长期');
  await settle(() => submit().click());
  const write = http.mock.calls.find(([, init]) => init?.method === 'POST')!;
  expect(JSON.parse(String(write[1]?.body))).toMatchObject({expiresInDays: 0, requestsPerSecond: 30});
  await settle(() => button('已保存，关闭').click());
  expect(host.querySelector('[data-label="到期时间"]')?.textContent).toBe('长期');
  expect(host.querySelector('[data-label="状态"]')?.textContent).toBe('有效');
});

it('从名称打开详情，编辑名称、授权和上限不自动延期，密钥不出现在表单或请求中', async () => {
  list = [{...sample, secret: marker} as KeyView];
  await mount();
  await settle(() => button('售后').click());
  expect(document.querySelector('[role=dialog]')?.textContent).toContain('API Key 详情');
  await settle(() => document.querySelector<HTMLButtonElement>('[role=dialog] footer .primary')!.click());
  expect(document.querySelector('textarea')).toBeNull();
  expect(document.querySelector<HTMLInputElement>('[aria-label="密钥名称"]')?.value).toBe('售后');
  expect(submit().disabled).toBe(true);
  await settle(() => fill('密钥名称', ' 订单 '));
  await settle(() => fill('每秒请求上限', '50'));
  await settle(() => button('清空').click());
  await settle(() => document.querySelector<HTMLInputElement>('.key-options input')!.click());
  list = [sample];
  await settle(() => {submit().click(); submit().click();});
  const writes = http.mock.calls.filter(([, init]) => init?.method === 'PUT');
  expect(writes).toHaveLength(1);
  expect(writes[0][0]).toBe(path + '/' + sample.id);
  expect(JSON.parse(String(writes[0][1]?.body))).toEqual({name: '订单', revision: 1, applicationIds: ['demo-order'], requestsPerSecond: 50});
  expect(list[0].expiresAt).toBe(sample.expiresAt);
  expect(document.body.innerHTML.includes(marker)).toBe(false);
  expect(document.querySelector('[role=dialog]')).toBeNull();
  expect(host.textContent).toContain('已更新');
});

it('过期密钥需要明确选择新期限才可续期，支持转为长期', async () => {
  list = [{...sample, expiresAt: '2020-01-01T00:00:00Z'}];
  await mount();
  await settle(() => host.querySelector<HTMLButtonElement>('[aria-label="编辑 售后"]')!.click());
  await settle(() => fill('每秒请求上限', '40'));
  expect(submit().disabled).toBe(true);
  await chooseExpiry('长期');
  await settle(() => submit().click());
  expect(list[0].expiresAt).toBeNull();
  expect(host.querySelector('[data-label="状态"]')?.textContent).toBe('有效');
  expect(host.textContent).toContain('40 次/秒');
});

it('铅笔图标打开已撤销密钥，名称、有效期、上限可保存，保留原授权和撤销状态', async () => {
  const revokedAt = new Date().toISOString();
  list = [{...sample, revokedAt}];
  await mount();
  const edit = host.querySelector<HTMLButtonElement>('[aria-label="编辑 售后"]')!;
  expect(edit.textContent).toBe('');
  expect(edit.querySelector('svg')).not.toBeNull();
  await settle(() => edit.click());
  expect(document.querySelector('[role=dialog]')?.textContent).toContain('保存后仍为已撤销');
  expect(document.querySelector('.key-options')).toBeNull();
  expect(document.querySelector('textarea')).toBeNull();
  expect(submit().disabled).toBe(true);
  await settle(() => fill('密钥名称', '新名称'));
  await settle(() => fill('每秒请求上限', '45'));
  await chooseExpiry('长期');
  await settle(() => submit().click());
  const writes = http.mock.calls.filter(([,init]) => init?.method === 'PUT');
  expect(writes).toHaveLength(1);
  expect(JSON.parse(String(writes[0][1]?.body))).toEqual({
    revision: sample.revision, name: '新名称', requestsPerSecond: 45, applicationIds: sample.applicationIds, expiresInDays: 0,
  });
  expect(list[0]).toMatchObject({revokedAt, expiresAt: null});
  expect(host.textContent).toContain('已更新「新名称」');
  expect(host.querySelector('[data-label="状态"]')?.textContent).toBe('已撤销');
  expect(document.querySelector('[role=dialog]')).toBeNull();
});

it('已撤销密钥只调上限时保留有效期，版本冲突后可以核对并重新提交', async () => {
  const revokedAt = new Date().toISOString();
  list = [{...sample, revokedAt}];
  await mount();
  await settle(() => host.querySelector<HTMLButtonElement>('[aria-label="编辑 售后"]')!.click());
  await settle(() => fill('每秒请求上限', '35'));
  list = [{...list[0], name: '新名称', revision: 2}];
  http.mockResolvedValueOnce(Response.json({code: 'KEY_REVISION_CONFLICT'}, {status: 409}));
  await settle(() => submit().click());
  await settle(() => button('刷新列表').click());
  expect(document.querySelector<HTMLInputElement>('[aria-label="密钥名称"]')!.value).toBe('新名称');
  expect(submit().disabled).toBe(false);
  await settle(() => submit().click());
  expect(list[0]).toMatchObject({name: '新名称', revision: 3, revokedAt, expiresAt: sample.expiresAt, requestsPerSecond: 35});
  expect(document.querySelector('[role=dialog]')).toBeNull();
});

it('已撤销密钥禁止改变授权，拒绝将撤销状态丢失的回包识别为成功', async () => {
  const revoked = {...sample, revokedAt: new Date().toISOString()};
  const change = {name: '新名称', requestsPerSecond: 35, applicationIds: sample.applicationIds};
  await expect(updateKey(crypto.randomUUID(), revoked, {...change, applicationIds: ['other']})).rejects.toThrow();
  expect(http).not.toHaveBeenCalled();
  http.mockResolvedValueOnce(Response.json({...sample, ...change, revision: 2}));
  await expect(updateKey(crypto.randomUUID(), revoked, change)).rejects.toThrow('未能确认修改结果');
});

it('已撤销密钥可以查看和删除，取消删除不发请求，确认后重新读取列表', async () => {
  list = [{...sample, revokedAt: new Date().toISOString()}];
  await mount();
  expect(host.querySelector('.settings-keys > header')).toBeNull();
  expect(host.querySelector('.key-actions')?.querySelectorAll('button')).toHaveLength(2);
  expect(host.querySelector('[aria-label="API Key分页"]')?.textContent).toContain('共 1 项');
  await settle(() => button('售后').click());
  expect(document.querySelector('[role=dialog]')?.textContent).toContain('编辑');
  await settle(() => button('删除').click());
  await settle(() => button('取消').click());
  expect(http.mock.calls.some(([,init]) => init?.method === 'DELETE')).toBe(false);
  await settle(() => host.querySelector<HTMLButtonElement>('[aria-label="删除 售后"]')!.click());
  await settle(() => button('确认删除').click());
  expect(http.mock.calls.filter(([,init]) => init?.method === 'DELETE').map(([url]) => url)).toEqual([path + '/' + sample.id + '/record']);
  expect(host.textContent).toContain('尚未创建');
});

it('编辑请求超时只核对原回执，不重复续期', async () => {
  list = [sample];
  await mount();
  await settle(() => host.querySelector<HTMLButtonElement>('[aria-label="编辑 售后"]')!.click());
  await chooseExpiry('90 天');
  http.mockResolvedValueOnce(Response.json({}, {status: 503}));
  await settle(() => submit().click());
  const key = new Headers(http.mock.calls.at(-1)![1]?.headers).get('Idempotency-Key');
  list = [{...sample, revision: 2, expiresAt: new Date(Date.now() + 90 * 86400000).toISOString()}];
  http.mockResolvedValueOnce(Response.json(list[0]));
  await settle(() => button('核对结果').click());
  expect(http.mock.calls.some(([url]) => url === path + '/requests/' + key + '?operation=update')).toBe(true);
  expect(http.mock.calls.filter(([,init]) => init?.method === 'PUT')).toHaveLength(1);
  expect(document.querySelector('[role=dialog]')).toBeNull();
});

it('编辑遵循接口合同，白名单外的字段无法提交给服务端', async () => {
  for (const input of edits.valid) {
    const {revision, expiresInDays} = input;
    http.mockResolvedValueOnce(Response.json({...sample, ...input, revision: revision + 1, expiresAt: expiresInDays === 0 ? null : sample.expiresAt}));
    await updateKey(crypto.randomUUID(), {...sample, revision}, {...input, secretHash: marker, secret: marker});
    expect(JSON.parse(String(http.mock.calls.at(-1)?.[1]?.body))).toEqual(input);
  }
  for (const input of edits.invalid) {
    if ('secret' in input || 'secretHash' in input || 'revokedAt' in input) continue;
    await expect(updateKey(crypto.randomUUID(), {...sample, revision: input.revision}, input)).rejects.toThrow();
  }
  expect(http).toHaveBeenCalledTimes(edits.valid.length);
});
