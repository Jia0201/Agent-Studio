// @vitest-environment jsdom
import { readFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';
import { act, lazy, Suspense } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { WorkbenchErrorBoundary } from '@/shared/ui/WorkbenchErrorBoundary';
import { watchUpdates } from '../watchUpdates';

const html = readFileSync('index.html', 'utf8');
let host: HTMLDivElement;
let root: Root;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => root.unmount());
  delete window.__aiStudioRoot;
  host.remove();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it.each([true, false])('入口模块完成状态 %s，只有无法启动时才替换加载提示', started => {
  const doc = new DOMParser().parseFromString(html, 'text/html');
  const script = doc.querySelector('script:not([src])')!;
  // Run only the document guard. No application or network module is evaluated.
  runInNewContext(script.textContent!, {document: doc, window: {__aiStudioRoot: started ? root : undefined}});
  doc.dispatchEvent(new Event('DOMContentLoaded'));
  const notice = doc.getElementById('studio-load-error')!;
  expect(notice.hidden).toBe(started);
  expect(Boolean(doc.querySelector('.studio-startup'))).toBe(started);
  expect(notice.querySelector('[role="alert"]')?.textContent).toBe(serviceUnavailable);
  expect(notice.querySelector('a')?.getAttribute('href')).toBe('');
});

it('热更新错误不改动草稿，可关闭并在更新后恢复，不移除真正的启动异常', () => {
  const notice = new DOMParser().parseFromString(html, 'text/html').getElementById('studio-load-error')!;
  const events = new Map<string, () => void>();
  const dispose = watchUpdates({
    on: (name, listener) => { events.set(name, () => listener({} as never)); },
    off: name => { events.delete(name); },
  }, notice);
  const input = document.createElement('input');
  input.value = '尚未保存';
  host.append(input);
  window.__aiStudioRoot = root;
  events.get('vite:error')!();
  expect(notice.hidden).toBe(false);
  expect(notice.hasAttribute('data-notice')).toBe(true);
  notice.querySelector('button')!.click();
  expect(notice.hidden).toBe(true);
  events.get('vite:error')!();
  events.get('vite:afterUpdate')!();
  expect(notice.hidden).toBe(true);
  expect(host.querySelector('input')?.value).toBe('尚未保存');
  delete window.__aiStudioRoot;
  notice.hidden = false;
  events.get('vite:error')!();
  events.get('vite:afterUpdate')!();
  expect(notice.hidden).toBe(false);
  dispose();
  expect(events.size).toBe(0);
});

it.each(['render', 'lazy'])('%s 失败只在当前页面显示通用提示，其他编辑器与导航保留', async kind => {
  const error = new Error('编译详情 /src/internal.ts:38');
  const diagnostics = vi.spyOn(console, 'error').mockImplementation(() => {});
  const Broken = kind === 'render' ? () => { throw error; } : lazy(async () => { throw error; });
  const renderPage = (key: string, active = true) => act(async () => root.render(<>
    <input/>
    <WorkbenchErrorBoundary active={active} routeKey={key}>
      <Suspense>{key === 'broken' ? <Broken/> : <p>页面内容</p>}</Suspense>
    </WorkbenchErrorBoundary>
  </>));
  await renderPage('start');
  const draft = host.querySelector('input')!;
  draft.value = '待保存的配置';
  await renderPage('broken');
  expect(host.querySelector('[role="alert"]')?.textContent).toBe(serviceUnavailable);
  expect(host.textContent).not.toContain(error.message);
  expect(host.querySelector('button')?.textContent).toBe('重新加载页面');
  expect(diagnostics).toHaveBeenCalled();
  await renderPage('broken', false);
  expect(host.querySelector('[role="alert"]')).toBeNull();
  await renderPage('another');
  expect(host.textContent).toBe('页面内容');
  expect(host.querySelector('input')).toBe(draft);
  expect(draft.value).toBe('待保存的配置');
});
