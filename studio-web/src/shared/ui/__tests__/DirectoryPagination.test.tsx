// @vitest-environment jsdom
import { act, type ComponentProps } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { defaultPageSize, DirectoryPagination } from '../DirectoryPagination';

const props = { label: '目录', pageSize: defaultPageSize, onPage: vi.fn(), onPageSize: vi.fn() };
let host: HTMLDivElement;
let root: Root;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
  vi.clearAllMocks();
});

async function render(values: ComponentProps<typeof DirectoryPagination>) {
  await act(async () => root.render(<DirectoryPagination {...values} />));
}

function button(label: string) {
  const control = host.querySelector<HTMLButtonElement>(`button[aria-label="目录${label}"]`);
  if (!control) throw Error('未找到分页操作 ' + label);
  return control;
}

it.each([
  { page: 1, expected: ['1', '2', '3', '4', '5', '…', '100'] },
  { page: 50, expected: ['1', '…', '49', '50', '51', '…', '100'] },
  { page: 100, expected: ['1', '…', '96', '97', '98', '99', '100'] },
])('长列表第 $page 页保留首尾、当前页和可用方向', async ({ page, expected }) => {
  await render({ ...props, page, total: 1189 });
  expect(Array.from(host.querySelectorAll('.pagination-pages > *'), el => el.textContent)).toEqual(expected);
  expect(host.querySelectorAll('[aria-current="page"]')).toHaveLength(1);
  expect(button(`第 ${page} 页`).getAttribute('aria-current')).toBe('page');
  expect(button('上一页').disabled).toBe(page === 1);
  expect(button('下一页').disabled).toBe(page === 100);
});

it('短列表展示全部页码，当前页不重复请求，其他页可直接跳转', async () => {
  await render({ ...props, page: 4, total: 84 });
  expect(Array.from(host.querySelectorAll('.pagination-pages button'), el => el.textContent))
    .toEqual(['1', '2', '3', '4', '5', '6', '7']);
  await act(async () => {
    button('第 4 页').click();
    button('第 7 页').click();
  });
  expect(props.onPage.mock.calls).toEqual([[7]]);
});

it('默认每页 12 项，只有选择不同的每页数量时才通知调用者', async () => {
  await render({ ...props, page: 1, total: 100 });
  expect(button('每页数量').textContent).toBe('每页 12 项');
  for (const index of [0, 1, 2]) {
    await act(async () => button('每页数量').click());
    const choices = document.querySelectorAll<HTMLButtonElement>('[role="option"]');
    expect(Array.from(choices, option => option.textContent)).toEqual(['每页 12 项', '每页 24 项', '每页 48 项']);
    await act(async () => choices[index].click());
  }
  expect(props.onPageSize.mock.calls).toEqual([[24], [48]]);
  expect(props.onPage).not.toHaveBeenCalled();
});

it.each([true, false])('游标列表只显示已知页次，下一页可用性由 hasNext=%s 决定', async hasNext => {
  await render({ ...props, page: 3, hasNext });
  expect(host.querySelector('.pagination-total')).toBeNull();
  expect(host.querySelector('.pagination-pages')).toBeNull();
  expect(host.querySelector('[aria-live="polite"]')?.textContent).toBe('第 3 页');
  expect(button('下一页').disabled).toBe(!hasNext);
  await act(async () => {
    button('上一页').click();
    button('下一页').click();
  });
  expect(props.onPage.mock.calls).toEqual(hasNext ? [[2], [4]] : [[2]]);
});

it('加载中禁用每页数量、直接跳页和前后翻页', async () => {
  await render({ ...props, page: 2, total: 60, loading: true });
  for (const label of ['每页数量', '上一页', '第 3 页', '下一页']) {
    expect(button(label).disabled).toBe(true);
    await act(async () => button(label).click());
  }
  expect(props.onPage).not.toHaveBeenCalled();
  expect(props.onPageSize).not.toHaveBeenCalled();
  expect(document.querySelector('[role="listbox"]')).toBeNull();
});

it('空列表隐藏分页，读取失败时不展示错误的总数或末页', async () => {
  await render({ ...props, total: 0, page: 1 });
  expect(host.querySelector('nav')).toBeNull();
  await render({ ...props, total: 0, page: 2, error: '加载失败' });
  expect(host.textContent).toContain('数量未读取');
  expect(host.querySelector('.pagination-pages')).toBeNull();
  expect(button('上一页').disabled).toBe(false);
  expect(button('下一页').disabled).toBe(true);
});
