// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import {
  A2UI_DEMO_PRESETS, A2UI_REQUIRED_COMPONENTS, DEFAULT_A2UI_WORKSPACE_SETTINGS,
  type A2uiCardGuideRecord, type A2uiCardStatus,
} from '@agent-studio/contracts/a2ui';
import { a2uiCardsQueryKey, a2uiSettingsQueryKey } from '@/shared/api/a2uiApi';
import { CardsPage } from '../CardsPage';
import { initialCard } from '../cardDraft';

// 内置模板恰好填满第一页，增加一个测试模板以覆盖跨页预览。
vi.mock('@agent-studio/contracts/a2ui', async importOriginal => {
  const actual = await importOriginal<typeof import('@agent-studio/contracts/a2ui')>();
  const extra = { ...actual.A2UI_DEMO_PRESETS[0], id: 'page-two', title: '第二页测试卡片' };
  return { ...actual, A2UI_DEMO_PRESETS: [...actual.A2UI_DEMO_PRESETS, extra] };
});

const cards = '/api/studio/a2ui/cards';
const settings = '/api/studio/a2ui/settings';
const theme = {
  revision: 2,
  settings: { ...DEFAULT_A2UI_WORKSPACE_SETTINGS, primaryColor: '#059669' },
  updatedAt: '2026-12-15T12:00:00Z',
};
const navigate = vi.fn();
const defaults = { search: '', category: 'all', status: 'all', page: 1, pageSize: 12 };

function card(index: number, status: A2uiCardStatus, canEdit = true): A2uiCardGuideRecord {
  return {
    id: '11111111-1111-4111-8111-11111111111' + index,
    versionId: '22222222-2222-4222-8222-22222222222' + index,
    revision: 3, document: initialCard(A2UI_DEMO_PRESETS[index]), status, canEdit,
    createdAt: '2026-12-15T11:00:00Z', updatedAt: theme.updatedAt,
  };
}

let client: QueryClient, host: HTMLDivElement, root: Root;
let page: { items: A2uiCardGuideRecord[]; total: number };
let queries: Record<string, string>[];
let writes: { path: string; method: string; headers: Headers; body?: unknown }[];
let responses: Response[];
let detail: A2uiCardGuideRecord | undefined;
let unexpected: string[];

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  if (!CSSStyleSheet.prototype.replaceSync) CSSStyleSheet.prototype.replaceSync = () => {};
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
  host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
  navigate.mockReset();
  page = { items: [], total: 0 };
  queries = [];
  writes = [];
  responses = [];
  detail = undefined;
  unexpected = [];
  vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
    const url = new URL(input, location.origin);
    const method = init.method ?? 'GET';
    if (method !== 'GET') {
      writes.push({ method, path: url.pathname, headers: new Headers(init.headers),
        body: init.body ? JSON.parse(String(init.body)) : undefined });
      return responses.shift() ?? Response.error();
    }
    if (url.pathname === settings) return Response.json(theme);
    if (url.pathname === cards) {
      const params = Object.fromEntries(url.searchParams);
      queries.push(params);
      return Response.json({ ...page, page: Number(params.page), pageSize: Number(params.pageSize) });
    }
    if (detail && url.pathname === cards + '/' + detail.id) return Response.json(detail);
    unexpected.push(url.pathname);
    return Response.error();
  });
});

afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  vi.useRealTimers();
  vi.unstubAllGlobals();
  expect(unexpected).toEqual([]);
});

const view = (editId?: string) => (
  <QueryClientProvider client={client}>
    <CardsPage editId={editId} onHref={navigate} />
  </QueryClientProvider>
);

async function interact(action: () => void, wait = 10) {
  await act(async () => { action(); });
  await act(async () => { await vi.advanceTimersByTimeAsync(wait); });
  // React Query notifies its subscribers in a separate task.
  await act(async () => { await vi.advanceTimersByTimeAsync(10); });
}

const mount = (editId?: string) => interact(() => root.render(view(editId)));
const dialog = () => document.querySelector<HTMLElement>('[role="dialog"]')!;
function button(label: string, scope: ParentNode = host) {
  const found = [...scope.querySelectorAll('button')].find(node =>
    node.getAttribute('aria-label') === label || node.textContent?.trim() === label);
  if (!found) throw new Error('缺少按钮 ' + label);
  return found;
}
const click = (label: string, scope?: ParentNode) => interact(() => button(label, scope).click());
const article = (record: A2uiCardGuideRecord) => button('查看 ' + record.document.name).closest('article')!;
async function choose(label: string, option: string) {
  await click(label);
  await click(option, document.querySelector('[role="listbox"]')!);
}
const fill = (label: string, value: string, wait?: number) => interact(() => {
  const field = document.querySelector<HTMLInputElement>(`input[aria-label="${label}"]`)!;
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(field, value);
  field.dispatchEvent(new Event('input', { bubbles: true }));
}, wait);

it('服务端渲染使用当前分页缓存、草稿状态和空间主色', () => {
  const item = card(0, 'draft');
  client.setQueryData(a2uiSettingsQueryKey, theme);
  client.setQueryData([...a2uiCardsQueryKey, 'library', defaults], {
    items: [item], total: 1, page: 1, pageSize: 12,
  });
  const html = renderToStaticMarkup(view());
  expect(html).toContain('aria-label="卡片库"');
  expect(html).not.toContain('<h2>卡片库</h2>');
  expect(html).toContain('主题与组件白名单');
  expect(html).toContain(item.document.name);
  expect(html).toContain('data-state="draft"');
  expect(html).toContain('data-surface-id="order-card"');
  expect(html).toContain('--a2ui-color-primary:#059669');
  expect(html).not.toContain('关联智能体');
});

it('空卡片库不混入模板，手动新建与 AI 创建分别进入对应编辑页', async () => {
  await mount();
  const toolbar = host.querySelector('.card-library-toolbar')!;
  expect(toolbar.querySelector('input[aria-label="按卡片名称搜索"]')).not.toBeNull();
  for (const label of ['卡片业务分类', '发布状态', '主题与组件白名单', '卡片模板', 'AI 创建卡片', '新建卡片']) {
    expect(button(label, toolbar)).toBeDefined();
  }
  expect(host.textContent).toContain('还没有卡片');
  expect(host.textContent).not.toContain('关联智能体');
  expect(host.querySelector('article, [data-surface-id], [aria-label="分页"]')).toBeNull();
  expect(dialog()).toBeNull();
  await click('新建卡片');
  await click('AI 创建卡片');
  expect(navigate.mock.calls).toEqual([['/cards/edit?mode=manual'], ['/cards/edit?mode=ai']]);
  expect(writes).toEqual([]);
});

it('名称搜索去掉两端空格并合并连续输入，分页、分类与状态交给服务端，清除时保留每页数量', { timeout: 15_000 }, async () => {
  page = { items: [card(0, 'draft')], total: 25 };
  await mount();
  expect(queries).toEqual([{ page: '1', pageSize: '12' }]);
  expect(button('上一页').disabled).toBe(true);
  await click('下一页');
  expect(queries.at(-1)).toEqual({ page: '2', pageSize: '12' });
  await choose('每页数量', '每页 24 项');
  expect(queries.at(-1)).toEqual({ page: '1', pageSize: '24' });
  await click('下一页');
  const before = queries.length;
  await fill('按卡片名称搜索', '订');
  await fill('按卡片名称搜索', '  订单 & 配送  ', 260);
  const search = { page: '1', pageSize: '24', search: '订单 & 配送' };
  expect(queries.slice(before)).toEqual([search]);
  await click('下一页');
  await choose('卡片业务分类', '订单交易');
  expect(queries.at(-1)).toEqual({ ...search, category: 'order' });
  await click('下一页');
  page = { items: [], total: 0 };
  await choose('发布状态', '已发布');
  expect(queries.at(-1)).toEqual({ ...search, category: 'order', status: 'published' });
  expect(host.textContent).toContain('没有找到符合条件的卡片');
  expect(host.textContent).not.toContain('浏览模板');
  await click('清除筛选');
  expect(queries.at(-1)).toEqual({ page: '1', pageSize: '24' });
  expect(host.querySelector<HTMLInputElement>('input[type=search]')?.value).toBe('');
});

it('模板弹窗独立分页和搜索，预览后选择模板进入编辑页，不写入卡片库', { timeout: 15_000 }, async () => {
  await mount();
  await click('浏览模板');
  expect(dialog().querySelectorAll('article')).toHaveLength(12);
  await click('下一页', dialog());
  const template = A2UI_DEMO_PRESETS[12];
  expect(dialog().textContent).toContain(template.title);
  await click('每页数量', dialog());
  await click('每页 24 项', document.querySelector('[role="listbox"]')!);
  expect(dialog().querySelectorAll('article')).toHaveLength(A2UI_DEMO_PRESETS.length);
  expect(button('上一页', dialog()).disabled).toBe(true);
  await fill('搜索模板', '不存在的模板名');
  expect(dialog().textContent).toContain('没有符合条件的模板');
  await fill('搜索模板', template.title);
  expect(dialog().querySelectorAll('article')).toHaveLength(1);
  await click('查看 ' + template.title, dialog());
  expect(dialog().querySelector('[data-surface-id]')).not.toBeNull();
  expect(navigate).not.toHaveBeenCalled();
  await click('全部模板', dialog());
  await click('查看 ' + template.title, dialog());
  await click('使用此模板', dialog());
  expect(navigate).toHaveBeenCalledWith('/cards/edit?preset=' + template.id);
  expect(dialog()).toBeNull();
  expect(queries).toHaveLength(1);
  expect(writes).toEqual([]);
});

it('批量导入先确认筛选结果，只创建个人草稿并跳过本人同名卡片', async () => {
  await mount();
  const incident = card(9, 'draft');
  await click('卡片模板');
  await fill('搜索模板', '运维告警');
  await click('批量导入', dialog());
  expect(dialog().textContent).toContain('这 1 个模板');
  expect(writes).toHaveLength(0);
  responses.push(Response.json(incident));
  await click('确认导入', dialog());
  expect(writes).toHaveLength(1);
  expect(writes[0]).toMatchObject({ path: cards, method: 'POST', body: { name: '运维告警' } });
  expect(dialog()).toBeNull();
  page = { items: [{ ...incident, document: writes[0].body as A2uiCardGuideRecord['document'] }], total: 1 };
  await click('卡片模板');
  await fill('搜索模板', '运维告警');
  await click('批量导入', dialog());
  await click('确认导入', dialog());
  expect(writes).toHaveLength(1);
  expect(host.textContent).toContain('跳过 1 个同名模板');
});

it('主题弹窗锁定核心组件，保留未保存提醒，按打开时的版本保存并刷新主题', async () => {
  await mount();
  await click('主题与组件白名单');
  expect(dialog().querySelectorAll('input[type=checkbox]:disabled')).toHaveLength(A2UI_REQUIRED_COMPONENTS.length);
  expect(button('保存设置', dialog()).disabled).toBe(true);
  await click('玫瑰红', dialog());
  expect(dialog().querySelector<HTMLElement>('[data-surface-id]')?.style.getPropertyValue('--a2ui-color-primary')).toBe('#e11d48');
  await click('关闭主题设置', dialog());
  expect(dialog().textContent).toContain('未保存');
  await click('继续编辑', dialog());
  const updated = { ...theme.settings, primaryColor: '#e11d48' };
  responses.push(Response.json({ ...theme, settings: updated, revision: 3 }));
  await click('保存设置', dialog());
  expect(writes).toHaveLength(1);
  expect(writes[0]).toMatchObject({ path: settings, method: 'PUT', body: updated });
  expect(writes[0].headers.get('If-Match')).toBe('2');
  expect(dialog()).toBeNull();
  expect(client.getQueryData(a2uiSettingsQueryKey)).toMatchObject({ revision: 3, settings: updated });
});

it('仅本人草稿和有新草稿的卡片可发布，同空间其他成员可以查看并复制为自己的草稿', async () => {
  const draft = card(0, 'draft'), changed = card(1, 'modified'), live = card(2, 'published');
  const shared = card(3, 'published', false);
  page = { items: [draft, changed, live, shared], total: 4 };
  await mount();
  for (const item of [draft, changed]) expect(article(item).textContent).toContain('发布卡片');
  expect(article(live).textContent).not.toContain('发布卡片');
  expect(article(live).textContent).toContain('编辑卡片');
  expect(article(shared).textContent).toContain('空间共享');
  expect(article(shared).textContent).not.toMatch(/编辑卡片|发布卡片/);
  expect(article(shared).querySelector('[aria-label^="删除"]')).toBeNull();
  await click('查看卡片', article(shared));
  expect(dialog().textContent).toContain(shared.document.name);
  responses.push(Response.json(card(0, 'draft'), { status: 201 }));
  await click('复制为我的草稿', dialog());
  expect(writes).toHaveLength(1);
  expect(writes[0]).toMatchObject({ method: 'POST', path: cards });
  expect(writes[0].body).toEqual({ ...shared.document, name: shared.document.name + ' 副本' });
  expect(navigate).not.toHaveBeenCalled();
});

it('确认后按版本发布，失败时保留幂等键供手动重试，成功刷新列表和统计', async () => {
  const item = card(0, 'modified');
  page = { items: [item], total: 1 };
  const totals = ['studio-overview', 'totals'];
  const invalidations = vi.spyOn(client, 'invalidateQueries');
  await mount();
  await click('发布卡片');
  expect(dialog().textContent).toContain('脱敏');
  await click('取消', dialog());
  expect(writes).toHaveLength(0);
  await click('发布卡片');
  responses.push(Response.json({ message: '发布结果待核实' }, { status: 503 }));
  await click('确认发布', dialog());
  expect(dialog().textContent).toContain('发布结果待核实');
  expect(writes).toHaveLength(1);
  expect(writes[0]).toMatchObject({ method: 'POST', path: cards + '/' + item.id + '/publish' });
  expect(writes[0].headers.get('If-Match')).toBe(String(item.revision));
  const key = writes[0].headers.get('Idempotency-Key');
  expect(key).toMatch(/^[\da-f-]{36}$/i);
  page = { items: [card(0, 'published')], total: 1 };
  responses.push(Response.json(page.items[0]));
  await click('确认发布', dialog());
  expect(writes).toHaveLength(2);
  expect(writes[1].headers.get('Idempotency-Key')).toBe(key);
  expect(dialog()).toBeNull();
  expect(queries).toHaveLength(2);
  expect(article(item).textContent).not.toContain('发布卡片');
  expect(article(item).querySelector('[data-state="published"]')).not.toBeNull();
  expect(invalidations).toHaveBeenCalledWith({ queryKey: totals });
});

it('直接访问其他成员的编辑链接也不会进入编辑器或请求整库', async () => {
  detail = card(1, 'published', false);
  await mount(detail.id);
  expect(host.textContent).toContain('仅创建者可以编辑原卡片');
  expect(queries).toHaveLength(0);
  await click('返回卡片库');
  expect(navigate).toHaveBeenCalledWith('/cards');
  expect(writes).toHaveLength(0);
});
