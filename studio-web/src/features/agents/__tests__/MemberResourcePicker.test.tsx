// @vitest-environment jsdom
import { act, useState, type ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { KnowledgeBinding } from '@/features/knowledge/KnowledgeBinding';
import { ResourceBinding, type RuntimeResource } from '../components/ResourceBinding';

let host: HTMLDivElement;
let root: Root;
let client: QueryClient;
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity } } });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  vi.unstubAllGlobals();
});

const render = (children: ReactNode) => act(() => root.render(
  <QueryClientProvider client={client}>{children}</QueryClientProvider>,
));
const click = (selector: string) => act(() => host.querySelector<HTMLElement>(selector)!.click());
const choices = () => Array.from(host.querySelectorAll<HTMLInputElement>('input[type="checkbox"]'));

async function search(text: string) {
  const input = host.querySelector<HTMLInputElement>('input[type="search"]')!;
  await act(() => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, text);
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
  await click('[aria-label="搜索"]');
}

it.each(['skill', 'mcp'] as const)('%s 在全部版本中搜索，翻页保留已选版本', async type => {
  const items = Array.from({ length: 27 }, (_, i) => ({
    type, id: 'id-' + i, name: 'Order-' + i, versionId: 'v-' + i, currentRevision: 3,
  }));
  client.setQueryData<RuntimeResource[]>(['agent-resources'], [
    ...items, { ...items[0], type: 'memory', name: '不应出现' },
  ]);
  const save = vi.fn();
  function Editor() {
    const [ids, set] = useState(['v-0']);
    return <ResourceBinding editor type={type} selected={ids} onChange={next => { save(next); set(next); }}/>;
  }
  await render(<Editor/>);
  expect(choices()).toHaveLength(12);
  expect(choices()[0].checked).toBe(true);
  expect(host.textContent).not.toMatch(/管理资源|已绑定|不应出现/);
  await click('[aria-label="下一页"]');
  await click('input[type="checkbox"]');
  expect(save).toHaveBeenLastCalledWith(['v-0', 'v-12']);
  await search(' order-26 ');
  expect(choices()).toHaveLength(1);
  expect(host.textContent).toContain('已关联 2 项');
  expect(host.querySelector('[role=alert]')).toBeNull();
  await click('input[type="checkbox"]');
  expect(save).toHaveBeenLastCalledWith(['v-0', 'v-12', 'v-26']);
  await search('none');
  expect(choices()).toHaveLength(0);
  await search('');
  expect(choices()[0].checked).toBe(true);
  expect(host.textContent).toContain('共 27 项');
});

it('旧版知识库不可静默升级，非入口成员只可解除绑定', async () => {
  client.setQueryData(['knowledge', undefined, undefined, 'catalog'], { items: [
    { id: 'a', name: '退款', revision: '3', documentCount: 1 },
    { id: 'b', name: '退货', revision: '2', documentCount: 2 },
    { id: 'c', name: '发货', revision: '1', documentCount: 3 },
  ] });
  const save = vi.fn();
  const pins = [{ id: 'a', revision: '1' }, { id: 'b', revision: '2' }];
  const panel = (locked: boolean, blocked = false) => <KnowledgeBinding editor locked={locked}
    blocked={blocked} value={pins} onChange={save}/>;
  await render(panel(true));
  expect(choices().every(item => item.disabled)).toBe(true);
  expect(host.querySelector<HTMLButtonElement>('[role=alert] button')?.disabled).toBe(true);
  await render(panel(false));
  expect(choices().map(item => item.disabled)).toEqual([true, false, false]);
  await render(panel(false, true));
  expect(choices().map(item => item.disabled)).toEqual([true, false, true]);
  await click('[aria-label="挂载 退货"]');
  expect(save).toHaveBeenLastCalledWith([pins[0]]);
  await search('发货');
  await click('[role=alert] button');
  expect(save).toHaveBeenLastCalledWith([pins[1]]);
});

it('资源目录加载时不将现有绑定误判为失效', async () => {
  vi.stubGlobal('fetch', () => new Promise(() => {}));
  await render(<ResourceBinding editor type="skill" selected={['v1']} onChange={vi.fn()}/>);
  expect(host.querySelector('[role=status]')).not.toBeNull();
  expect(host.textContent).not.toContain('移除不可用引用');
});

it('MCP 跨页达到绑定上限后仍可移除，保存中不可改动', async () => {
  const items = Array.from({ length: 33 }, (_, i) => ({
    type: 'mcp', id: 'connection-' + i, versionId: 'pin-' + i, name: 'MCP ' + i, currentRevision: 2,
  }));
  client.setQueryData(['agent-resources'], items);
  const selected = items.slice(0, 32).map(item => item.versionId);
  const save = vi.fn();
  const panel = (locked: boolean) => <ResourceBinding editor type="mcp" locked={locked}
    selected={selected} onChange={save}/>;
  await render(panel(false));
  await click('[aria-label="下一页"]');
  await click('[aria-label="下一页"]');
  expect(choices().at(-1)?.disabled).toBe(true);
  await click('input[type="checkbox"]');
  expect(save).toHaveBeenCalledWith(selected.filter(pin => pin !== 'pin-24'));
  await render(panel(true));
  expect(choices().every(item => item.disabled)).toBe(true);
});
