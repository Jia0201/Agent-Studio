// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { StudioSettings } from '../StudioSettings';

const runtimes = [
  {id: 'agentscope', version: '2.0.5', enabled: true, available: true, capabilities: ['mcp', 'skills', 'execution-isolation']},
  {id: 'pi', version: '1.10.0', enabled: true, available: false, capabilities: ['session-tree', 'skills']},
  {id: 'google-adk', version: '1.16.0', enabled: false, available: false, capabilities: ['mcp']},
];
const gateway = '/agent-runtime/api/v1/runtimes';
const hook = '/api/settings/hooks/context-compaction';
const sandbox = '/api/settings/sandbox';
const policy = {configuredMode: 'execution', gatewayMode: 'execution', effectiveMode: 'execution',
  scriptsEnabled: true, gatewayScripts: true, policies: [{name: '报表脚本', network: 'deny', timeoutSeconds: 15, maxOutputBytes: 32768}]};
const catalog = {sessionIsolation: 'execution', runtimes};
const http = vi.fn<typeof fetch>();
let client: QueryClient;
let host: HTMLDivElement;
let root: Root;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('fetch', http);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({defaultOptions: {queries: {retry: false, staleTime: Infinity}}});
  client.setQueryData(['actor'], {userId: 'test', workspaceId: 'a'});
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
  await act(async () => {await new Promise(resolve => setTimeout(resolve, 10));});
}
async function mount(platformAdmin = false) {
  client.setQueryData(['studio-contexts', 'test', 'a'], {platformAdmin, currentWorkspaceId: 'a'});
  await settle(() => root.render(<QueryClientProvider client={client}>
    <StudioSettings selectedTab="runtime"/>
  </QueryClientProvider>));
}

it('所有人只读查看实时底座数量、版本、状态和能力，普通成员不请求管理策略', async () => {
  http.mockResolvedValueOnce(Response.json(catalog));
  await mount();
  const panel = host.querySelector('[aria-label="执行底座"]')!;
  expect(panel.textContent).toContain('共 3 个 · 1 个可用');
  expect(panel.textContent).not.toMatch(/仅执行时隔离|默认底座|随应用配置|Docker|Apache/);
  expect(panel.querySelector('select,[aria-haspopup=listbox],input,[role=switch]')).toBeNull();
  for (const name of ['AgentScope', 'v2.0.5', 'Pi Agent', 'v1.10.0', 'Google ADK', 'v1.16.0', '未启用', '不可用', '会话分支'])
    expect(panel.textContent).toContain(name);
  expect(panel.querySelectorAll('tbody [aria-label="支持"]')).toHaveLength(5);
  expect(http.mock.calls.map(([url]) => url)).toEqual([gateway]);
});

it('管理员看到当前空间的真实开关，策略读取失败不沿用旧值', async () => {
  let fail = false;
  http.mockImplementation(async url => {
    if (url === gateway) return Response.json(catalog);
    if (fail) return Response.json({}, {status: 403});
    if (url === hook) return Response.json({enabled: true, revision: 0, records: []});
    if (url === sandbox) return Response.json(policy);
    throw Error();
  });
  await mount(true);
  expect(host.textContent).toContain('对话压缩已开启');
  expect(host.textContent).toContain('报表脚本');
  fail = true;
  expect(host.querySelector('[aria-label="刷新"]')).toBeNull();
  await settle(() => { void client.invalidateQueries({queryKey: ['settings', 'runtime']}); });
  expect(host.textContent).not.toContain('报表脚本');
  expect(host.textContent).toContain('无查看权限');
  expect(host.textContent).toContain('AgentScope');
  expect(http.mock.calls.every(([, init]) => (init?.method ?? 'GET') === 'GET')).toBe(true);
});

it('读取失败、空目录和异常数据均不展示前端兜底信息', async () => {
  http.mockResolvedValueOnce(Response.json({}, {status: 503}))
    .mockResolvedValueOnce(Response.json({runtimes: [{id:'pi'}]}))
    .mockResolvedValueOnce(Response.json({runtimes: []}));
  await mount();
  for (let i = 0; i < 2; i++) {
    expect(host.querySelector('[role=alert]')?.textContent).toContain('无法读取');
    expect(host.textContent).not.toContain('AgentScope');
    await settle(() => host.querySelector<HTMLButtonElement>('[aria-label="重新加载"]')!.click());
  }
  expect(host.textContent).toContain('暂未接入执行底座');
});

it('管理员的底座目录和运行策略同时失败时仅展示一个目录错误，重试后恢复策略', async () => {
  let offline = true;
  http.mockImplementation(async url => {
    if (offline) return Response.json({}, {status: 503});
    if (url === gateway) return Response.json(catalog);
    if (url === hook) return Response.json({enabled: true, revision: 0, records: []});
    if (url === sandbox) return Response.json(policy);
    throw Error();
  });
  await mount(true);
  expect(host.querySelectorAll('.studio-query-error')).toHaveLength(1);
  expect(host.textContent).not.toMatch(/暂未接入执行底座|读取失败|暂无能力信息/);
  offline = false;
  await settle(() => host.querySelector<HTMLButtonElement>('[aria-label="重新加载"]')!.click());
  expect(host.querySelector('.studio-query-error')).toBeNull();
  expect(host.textContent).toContain('AgentScope');
  expect(host.textContent).toContain('报表脚本');
});

it('支持压缩不代表当前空间已开启，策略未生效时隐藏规则，撤销权限后隐藏管理数据', async () => {
  http.mockImplementation(async url => {
    if (url === gateway) return Response.json({...catalog, runtimes: [{...runtimes[0], capabilities: ['native-compaction']}]});
    if (url === hook) return Response.json({enabled: false, revision: 3, records: []});
    return Response.json({...policy, gatewayScripts: false});
  });
  await mount(true);
  expect(host.textContent).toContain('原生对话压缩');
  expect(host.textContent).toContain('对话压缩已关闭');
  expect(host.textContent).not.toContain('报表脚本');
  await settle(() => client.setQueryData(['studio-contexts', 'test', 'a'], {platformAdmin: false, currentWorkspaceId: 'a'}));
  const policies = host.querySelector('[aria-label="运行策略"]')!;
  expect(policies.textContent).not.toContain('对话压缩');
  expect(policies.textContent).not.toContain('脚本沙箱');
  expect(host.querySelector('table')?.textContent).toContain('原生对话压缩');
});

it('目录读取使用工作台请求超时，缓存仅保留展示字段', async () => {
  const timeout = vi.spyOn(AbortSignal, 'timeout');
  const marker = crypto.randomUUID();
  try {
    http.mockResolvedValueOnce(Response.json({...catalog, runtimes: [{...runtimes[0], detail: marker}]}));
    await mount();
    expect(timeout).toHaveBeenCalledWith(20000);
    expect(http.mock.calls[0][1]?.credentials).toBe('same-origin');
    expect(JSON.stringify(client.getQueriesData({queryKey: ['settings', 'runtime']})).includes(marker)).toBe(false);
  } finally {
    timeout.mockRestore();
  }
});

it('同一个账户切换空间，旧请求被取消且迟到响应不会覆盖新策略', async () => {
  let finish!: (response: Response) => void;
  let signal: AbortSignal | null | undefined;
  http.mockImplementation(async (url, init) => {
    if (url === gateway) return Response.json(catalog);
    if (url === hook) return Response.json({enabled: false, revision: 0, records: []});
    if (!signal) {
      signal = init?.signal;
      return new Promise(resolve => {finish = resolve;});
    }
    return Response.json({...policy, policies: []});
  });
  await mount(true);
  await settle(() => client.setQueryData(['studio-contexts', 'test', 'a'], {platformAdmin: true, currentWorkspaceId: 'b'}));
  expect(signal?.aborted).toBe(true);
  await settle(() => finish(Response.json(policy)));
  expect(host.textContent).toContain('未配置');
  expect(host.textContent).not.toContain('报表脚本');
});
