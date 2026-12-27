// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { Records } from '../Records';

let host: HTMLDivElement;
let root: Root;
let client: QueryClient;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  host = document.createElement('div');
  root = createRoot(host);
  client = new QueryClient({defaultOptions:{queries:{retry:false}}});
});

afterEach(() => {
  act(() => root.unmount());
  client.clear();
  vi.unstubAllGlobals();
  history.replaceState(null, '', '/');
});

async function flush(work?: () => void) {
  await act(async () => {
    work?.();
    await new Promise(resolve => setTimeout(resolve, 0));
  });
}

it.each([
  ['usage', 'group=model'],
  ['usage', 'group=records'],
  ['history', 'recordType=requests'],
  ['history', 'recordType=experiments'],
  ['history', 'recordType=conversations'],
] as const)('%s 读取失败时隐藏旧内容、空态和重复的配置提示，重试可恢复 %s', async (route, query) => {
  history.replaceState(null, '', '/observability/' + route + '?' + query);
  let offline = true;
  vi.stubGlobal('fetch', vi.fn(async (url: RequestInfo | URL) => {
    if (offline) return Response.json({code:'SERVICE_UNAVAILABLE'}, {status:503});
    return Response.json(String(url).includes('/usage') ? {records:[], series:[], limit:100} : []);
  }));
  await flush(() => root.render(<QueryClientProvider client={client}>
    <Records embedded route={route} topbar={{sidebarOpen:true, openSidebar:vi.fn()}} deployments={[]}
      deploymentError={<button>重新加载配置</button>}
      onRestore={vi.fn()} onReplay={vi.fn()} onInspect={vi.fn()} notify={vi.fn()}/>
  </QueryClientProvider>));
  await flush();
  expect(host.querySelectorAll('.records-page > .studio-query-error')).toHaveLength(1);
  expect(host.querySelector('[role=alert]')?.textContent).toBe('服务暂时不可用，请稍后再试～');
  expect(host.querySelector('.table-wrap, .history-list, .section-note, .obs-metrics')).toBeNull();
  expect(host.textContent).not.toMatch(/暂无|还没有|重新加载配置/);

  offline = false;
  await flush(() => host.querySelector<HTMLButtonElement>('.studio-query-error button')!.click());
  await flush();
  expect(host.querySelector('.studio-query-error')).toBeNull();
  expect(host.textContent).toMatch(/暂无|还没有/);
  expect(host.textContent?.includes('重新加载配置')).toBe(route === 'usage');
  expect(fetch).toHaveBeenCalledTimes(2);
});

it('paginates model conversations server-side and resets with search and calendar filters', async () => {
  history.replaceState(null,'','/observability/history?recordType=experiments&from=2026-01-01&to=2026-01-31');
  const requests:URLSearchParams[] = [];
  vi.stubGlobal('fetch',vi.fn(async (url:RequestInfo | URL)=>{
    const parsed = new URL(String(url),location.origin);
    expect(parsed.pathname).toBe('/api/conversations');
    const query = parsed.searchParams;
    requests.push(query);
    const page = Number(query.get('page')), pageSize = Number(query.get('pageSize'));
    return Response.json({total:204,page,pageSize,items:[{id:'thread-'+page,title:'记录 '+page,createdAt:'2026-01-10T00:00:00Z'}]});
  }));
  await flush(()=>root.render(<QueryClientProvider client={client}>
    <Records embedded route="history" topbar={{sidebarOpen:true,openSidebar:vi.fn()}} deployments={[]}
      onRestore={vi.fn()} onReplay={vi.fn()} onInspect={vi.fn()} notify={vi.fn()}/>
  </QueryClientProvider>));
  await flush();
  expect(host.querySelector('[aria-label="模型记录类型"]')).toBeNull();
  expect(host.querySelector('input[type=date]')).toBeNull();
  expect(host.querySelector('[aria-label="对话记录分页"]')?.textContent).toContain('1 / 17');
  await flush(()=>host.querySelector<HTMLButtonElement>('[aria-label="对话记录下一页"]')!.click());
  await flush();
  expect(host.textContent).toContain('记录 2');
  expect(requests.at(-1)?.get('page')).toBe('2');
  const input = host.querySelector<HTMLInputElement>('[aria-label="搜索记录"]')!;
  await flush(()=>{
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(input,'报销');
    input.dispatchEvent(new Event('input',{bubbles:true}));
  });
  await flush(()=>{input.dispatchEvent(new KeyboardEvent('keydown',{bubbles:true,key:'Enter'}));});
  await flush();
  expect(requests.at(-1)?.get('page')).toBe('1');
  expect(requests.at(-1)?.get('search')).toBe('报销');
  expect(requests.at(-1)?.get('to')).toBe(new Date('2026-01-31T23:59:59.999').toISOString());
  await flush(()=>host.querySelector<HTMLButtonElement>('[aria-label="清除日期范围"]')!.click());
  await flush();
  expect(requests.at(-1)?.has('from')).toBe(false);
  expect(requests.at(-1)?.has('to')).toBe(false);
});
