// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { Actor } from '@/shared/api/client';
import { PromptTemplates } from './PromptTemplates';

const template = {
  id:'sample', name:'跨部门客户咨询与售后回访记录归纳', category:'售后服务团队',
  description:'根据客户反馈整理问题和改进建议。', supportedOperations:['chat','agent','skill'],
  updatedAt:'2026-12-15T10:00:00Z', variables:[], canEdit:false,
};
let root: Root;
let host: HTMLDivElement;
let client: QueryClient;
const observers = new Map<Element, ResizeObserverCallback[]>();

async function flush(action: () => void) {
  await act(async () => { action(); await vi.advanceTimersByTimeAsync(300); });
  await act(async () => { await vi.advanceTimersByTimeAsync(20); });
}

beforeEach(async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']});
  vi.stubGlobal('ResizeObserver', class {
    constructor(readonly measure: ResizeObserverCallback) {}
    observe(node:Element) { observers.set(node,[...observers.get(node) ?? [], this.measure]); }
    unobserve() {}
    disconnect() {}
  });
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({items:[template], nextCursor:null})));
  client = new QueryClient({defaultOptions:{queries:{retry:false, gcTime:0}}});
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  await flush(() => root.render(<QueryClientProvider client={client}>
    <PromptTemplates actor={{role:'member',userId:'user'} as Actor}/>
  </QueryClientProvider>));
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  observers.clear();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

it.each([
  ['name',template.name],
  ['description',template.description],
  ['category',template.category],
  ['scenes','语言模型 / Agent 模板 / Skills 模板'],
])('提示词 %s 只在文字溢出时悬停显示全文，宽度恢复后收起', async (field, text) => {
  const line = host.querySelector<HTMLElement>('.prompt-card-' + field)!;
  expect(line.textContent).toBe(text);
  const hover = () => line.dispatchEvent(new MouseEvent('pointermove',{bubbles:true}));
  const tooltip = () => document.querySelector('.prompt-line-tooltip [role="tooltip"]');
  Object.defineProperties(line, {scrollWidth:{value:180}, clientWidth:{value:200,configurable:true}});
  await flush(hover);
  expect(tooltip()).toBeNull();
  await flush(() => line.dispatchEvent(new MouseEvent('pointerout',{bubbles:true})));
  Object.defineProperty(line,'clientWidth',{value:90});
  await flush(hover);
  expect(tooltip()?.textContent).toBe(text);
  Object.defineProperty(line,'clientWidth',{value:180});
  await flush(() => {
    const entry: ResizeObserverEntry = {
      target: line, contentRect: line.getBoundingClientRect(),
      borderBoxSize: [], contentBoxSize: [], devicePixelContentBoxSize: [],
    };
    for (const measure of observers.get(line) ?? []) measure([entry], {} as ResizeObserver);
  });
  expect(tooltip()).toBeNull();
  expect(fetch).toHaveBeenCalledTimes(1);
});
