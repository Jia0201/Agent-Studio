// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { Actor } from '@/shared/api/client';
import { MemoryRouter, useNavigate } from 'react-router';
import { PromptTemplates } from './PromptTemplates';
import { PromptTemplatePickerDialog } from './PromptTemplatePickerDialog';
import { promptReference, promptSnapshot, type PromptTemplate } from '@/shared/lib/promptTypes';

function Prompts({role = 'member'}: {role?: Actor['role']}) {
  const navigate = useNavigate();
  return <PromptTemplates actor={{ role, userId: 'user', workspaceId: 'workspace' } as Actor}
    onHref={href => void navigate(href)}/>;
}
const button = (text: string) => [...document.querySelectorAll('button')].find(item => item.textContent === text)!;
function enter(selector: string, value: string) {
  const node = host.querySelector<HTMLInputElement | HTMLTextAreaElement>(selector)!;
  Object.getOwnPropertyDescriptor(Object.getPrototypeOf(node), 'value')!.set!.call(node, value);
  node.dispatchEvent(new Event('input', { bubbles: true }));
}


const template = {
  id:'sample', name:'跨部门客户咨询与售后回访记录归纳', category:'售后服务团队',
  description:'根据客户反馈整理问题和改进建议。', supportedOperations:['chat','agent','skill'],
  updatedAt:'2026-12-15T10:00:00Z', variables:[], canEdit:false, currentVersion:2,
  content:'你好 {{name}}', createdByUserId:'other', workspaceId:'workspace', createdAt:'2026-12-14T10:00:00Z',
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
    <MemoryRouter initialEntries={['/prompts']}><Prompts/></MemoryRouter>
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

it('在独立页面新建提示词，只有三项菜单，提交原文和基本信息', async () => {
  expect(host.querySelector('[aria-label="刷新提示词"]')).toBeNull();
  expect(host.textContent).not.toContain(template.category);
  expect(host.textContent).not.toContain('个变量');
  expect(String(vi.mocked(fetch).mock.calls[0][0])).not.toMatch(/operation=|category=/);
  await flush(() => button('新建提示词').click());
  expect(document.querySelector('[role=dialog]')).toBeNull();
  expect([...host.querySelectorAll('nav button')].map(item => item.textContent)).toEqual(['基本信息', '提示词内容', '版本记录']);
  expect(host.textContent).not.toMatch(/适用场景|分类|标签|变量/);
  await flush(() => enter('input[aria-label="提示词名称"]', ' 模板 '));
  await flush(() => enter('textarea[aria-label="描述"]', '描述'));
  await flush(() => button('提示词内容').click());
  await flush(() => enter('textarea[aria-label="提示词内容"]', '正文 {{name}}'));
  await flush(() => button('保存').click());
  const write = vi.mocked(fetch).mock.calls.find(([, init]) => init?.method === 'POST');
  expect(write?.[0]).toBe('/api/prompt-templates');
  expect(JSON.parse(String(write?.[1]?.body))).toEqual({ name: '模板', description: '描述', content: '正文 {{name}}' });
  expect(host.querySelector('.prompts-page')).toBeTruthy();
});

it.each([true, false])('卡片右上是真实版本，底栏左侧为创建时间，右侧按权限显示操作（可编辑 %s）', async canEdit => {
  const item = {...template, canEdit, currentVersion:canEdit ? 17 : 1};
  await flush(() => { client.setQueriesData({queryKey:['prompt-templates']}, {items:[item], nextCursor:null}); });
  expect(host.querySelector('.prompt-card-main .prompt-card-version')?.textContent).toBe('v' + item.currentVersion);
  const meta = host.querySelector('.prompt-card footer.directory-card-footer')!;
  expect(meta.textContent).not.toMatch(/版本|v\d/);
  expect(meta.lastElementChild).toBe(meta.querySelector('.studio-card-quick-actions'));
  expect(meta.firstElementChild).toBe(meta.querySelector('time'));
  expect(meta.querySelector('time')?.dateTime).toBe(item.createdAt);
  expect(host.querySelector('.prompt-card button button, .prompt-card-more, .prompt-card-menu')).toBeNull();
  const actions = [...meta.querySelectorAll('button')];
  expect(actions.map(action => action.getAttribute('aria-label')))
    .toEqual((canEdit ? ['复制','编辑','删除'] : ['复制','删除']).map(label => label + '提示词 · ' + item.name));
  const remove = actions.at(-1)!;
  expect(remove.disabled).toBe(false);
  expect(remove.title).toBe('删除提示词');
  expect(fetch).toHaveBeenCalledTimes(1);
  vi.mocked(fetch).mockResolvedValueOnce(Response.json(item));
  await flush(() => actions[canEdit ? 1 : 0].click());
  await flush(() => {});
  expect(host.querySelector<HTMLInputElement>('[aria-label="提示词名称"]')?.value)
    .toBe(canEdit ? item.name : item.name + '（副本）');
  expect(fetch).toHaveBeenCalledTimes(2);
});

it('复制从详情取得完整正文，编辑副本后只新建一次，不改原模板', async () => {
  const original = {...template, canEdit:true, description:'完整描述', content:'完整正文 {{name}}'};
  await flush(() => { client.setQueriesData({queryKey:['prompt-templates']}, {items:[{...template, canEdit:true}], nextCursor:null}); });
  vi.mocked(fetch).mockResolvedValueOnce(Response.json(original));
  await flush(() => host.querySelector<HTMLButtonElement>('[aria-label^="复制提示词 · "]')!.click());
  await flush(() => {});
  expect(fetch).toHaveBeenLastCalledWith('/api/prompt-templates/sample', expect.anything());
  const writes = () => vi.mocked(fetch).mock.calls.filter(([,init]) => init?.method && init.method !== 'GET');
  expect(writes()).toHaveLength(0);
  expect(host.querySelector<HTMLInputElement>('[aria-label="提示词名称"]')?.value).toBe(template.name + '（副本）');
  await flush(() => button('提示词内容').click());
  expect(host.querySelector<HTMLTextAreaElement>('.prompt-content-editor')?.value).toBe(original.content);
  await flush(() => enter('.prompt-content-editor', '修改副本'));
  const save = button('保存');
  await flush(() => {save.click(); save.click();});
  expect(writes()).toHaveLength(1);
  const [url,init] = writes()[0];
  expect([url,init?.method]).toEqual(['/api/prompt-templates','POST']);
  expect(JSON.parse(String(init?.body))).toEqual({
    name:template.name + '（副本）', description:original.description, content:'修改副本',
  });
});

it('副本首次保存失败后保留编辑内容，可手动重试', async () => {
  const longName = '测'.repeat(115) + '🌱模板';
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({...template, name:longName}));
  await flush(() => host.querySelector<HTMLButtonElement>('[aria-label^="复制提示词 · "]')!.click());
  await flush(() => {});
  const name = host.querySelector<HTMLInputElement>('[aria-label="提示词名称"]')!;
  expect(name.value).toBe('测'.repeat(115) + '（副本）');
  await flush(() => enter('[aria-label="提示词名称"]', '我的独立副本'));
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({}, {status:422}));
  await flush(() => button('保存').click());
  expect(name.value).toBe('我的独立副本');
  expect(button('保存').disabled).toBe(false);
  await flush(() => button('保存').click());
  expect(vi.mocked(fetch).mock.calls.filter(([,init])=>init?.method==='POST')).toHaveLength(2);
  expect(host.querySelector('.prompts-page')).toBeTruthy();
});

it.each(['普通成员', '创建者', '空间管理员'])('%s删除前需确认，取消不发送请求，成功后更新列表', async who => {
  const item = {...template, createdByUserId:who === '创建者' ? 'user' : 'other', canEdit:who !== '普通成员'};
  if (who === '空间管理员') {
    await flush(() => root.render(<QueryClientProvider client={client}>
      <MemoryRouter initialEntries={['/prompts']}><Prompts role="admin"/></MemoryRouter>
    </QueryClientProvider>));
  }
  await flush(() => { client.setQueriesData({queryKey:['prompt-templates']}, {items:[item], nextCursor:null}); });
  const remove = async () => {
    await flush(() => host.querySelector<HTMLButtonElement>('[aria-label^="删除提示词 · "]')!.click());
    const dialog = document.querySelector('.prompt-confirm-dialog')!;
    expect(dialog.textContent).toContain(template.name);
    expect(dialog.textContent).toContain('空间内所有成员');
    expect(fetch).toHaveBeenCalledTimes(1);
  };
  await remove();
  await flush(() => button('取消').click());
  await remove();
  const confirm = button('确认删除');
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({ok:true}))
    .mockResolvedValueOnce(Response.json({items:[], nextCursor:null}));
  await flush(() => {confirm.click(); confirm.click();});
  await flush(() => {});
  expect(vi.mocked(fetch).mock.calls.filter(([, init]) => init?.method === 'DELETE').map(([url]) => url))
    .toEqual(['/api/prompt-templates/sample']);
  expect(document.querySelector('.prompt-confirm-dialog')).toBeNull();
  expect(host.querySelector('.prompt-card')).toBeNull();
  expect(host.textContent).toContain('还没有提示词');
});

it.each(['目录', '选择弹窗'])('提示词%s读取失败只显示一次重试，重试成功后恢复列表和分页', async view => {
  vi.mocked(fetch).mockResolvedValueOnce(Response.json({}, {status: 503}));
  await flush(() => {
    if (view === '目录') void client.invalidateQueries({queryKey:['prompt-templates']});
    else root.render(<QueryClientProvider client={client}>
      <PromptTemplatePickerDialog open onOpenChange={() => {}} currentValue="" onApply={vi.fn()}/>
    </QueryClientProvider>);
  });
  await flush(() => {});
  expect(document.querySelectorAll('.studio-query-error')).toHaveLength(1);
  expect(document.body.textContent).not.toMatch(/还没有提示词|没有找到符合条件的提示词/);
  expect(document.querySelector('[aria-label="提示词分页"]')).toBeNull();
  await flush(() => button('重新加载').click());
  await flush(() => {});
  expect(document.querySelector('.studio-query-error')).toBeNull();
  expect(document.body.textContent).toContain(template.name);
  expect(document.querySelector('[aria-label="提示词分页"]')).toBeTruthy();
});

it('旧模板只读详情可查历史，直接进入编辑地址也不会越权', async () => {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => Response.json(url.endsWith('/versions')
    ? {items:[{...template, version:1, content:'旧版 {{name}}'}]} : template)));
  await flush(() => root.render(<QueryClientProvider client={client}>
    <MemoryRouter key="edit" initialEntries={['/prompts?mode=edit&id=sample']}><Prompts/></MemoryRouter>
  </QueryClientProvider>));
  await flush(() => {});
  expect(host.querySelector<HTMLTextAreaElement>('.prompt-content-editor')?.readOnly).toBe(true);
  expect(button('保存')).toBeUndefined();
  expect(fetch).toHaveBeenCalledTimes(1);
  await flush(() => button('版本记录').click());
  await flush(() => {});
  expect(host.querySelector('pre')?.textContent).toBe('旧版 {{name}}');
  expect(fetch).toHaveBeenCalledTimes(2);
});

it('保存旧模板发送版本号和文本，不覆盖旧属性', async () => {
  vi.stubGlobal('fetch', vi.fn(async (url: string) => Response.json(url.includes('?')
    ? {items: [template], nextCursor: null} : {...template, canEdit: true})));
  await flush(() => host.querySelector<HTMLButtonElement>('.prompt-card-main')!.click());
  await flush(() => {});
  expect(host.querySelector<HTMLTextAreaElement>('.prompt-content-editor')?.value).toBe(template.content);
  await flush(() => button('编辑').click());
  await flush(() => {});
  await flush(() => enter('textarea[aria-label="描述"]', '新描述'));
  await flush(() => button('保存').click());
  const write = vi.mocked(fetch).mock.calls.find(([, init]) => init?.method === 'PATCH');
  expect(write?.[0]).toBe('/api/prompt-templates/sample');
  expect(JSON.parse(String(write?.[1]?.body))).toEqual({
    name: template.name, description: '新描述', content: template.content, expectedVersion: 2,
  });
});

it('任意场景可以直接插入旧模板，无需填写变量，编辑后的文本不再提交不匹配的版本快照', async () => {
  const applied = vi.fn();
  await flush(() => root.render(<QueryClientProvider client={client}>
    <PromptTemplatePickerDialog open onOpenChange={() => {}} currentValue="" onApply={applied}/>
  </QueryClientProvider>));
  await flush(() => {});
  expect(String(vi.mocked(fetch).mock.calls.at(-1)?.[0])).not.toMatch(/operation=|category=/);
  await flush(() => document.querySelector<HTMLButtonElement>('.prompt-picker-item')!.click());
  expect(document.querySelector('[role=dialog]')!.textContent).not.toContain('变量');
  await flush(() => button('确认插入').click());
  const snapshot = promptSnapshot(template);
  expect(applied).toHaveBeenCalledWith(template.content, snapshot);
  expect(promptReference(snapshot, template.content)?.templateVersion).toBe(2);
  expect(promptReference(snapshot, '追加' + template.content)).toBeUndefined();
});

it('保留旧默认值且不递归解释，缺失的占位符保留原样', () => {
  const legacy: PromptTemplate = { ...template, content: '{{name}} {{unknown}} {{constructor}}',
    variables: [{ name:'name', displayName:'姓名', defaultValue:'$& {{bonus}}', description:'', required:true }] };
  expect(promptSnapshot(legacy).renderedPrompt).toBe('$& {{bonus}} {{unknown}} {{constructor}}');
});
