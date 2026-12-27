// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { Deployment } from '@/shared/api/client';
import { AssetLibrary } from './AssetLibrary';
import type { Asset } from './service';

const pin = { id: 'image', sessionId: 'session', versionId: 'v1', revision: 1, sha256: 'a'.repeat(64) };
const image: Asset = { ...pin, mime: 'image/png', name: '示例.png', size: 1024,
  createdAt: '2026-12-15T10:00:00Z', status: 'ready' };
const audio = { ...image, id: 'audio', versionId: 'v2', mime: 'audio/wav', name: '语音.wav' };
const base = '/api/asset-library';
const request = vi.fn<typeof fetch>();
let host: HTMLDivElement;
let root: Root;

function button(name: string) {
  const found = [...document.querySelectorAll('button')].find(node =>
    node.getAttribute('aria-label') === name || node.textContent?.trim() === name);
  if (!found) throw new Error('缺少按钮 ' + name);
  return found;
}
const click = async (name: string) => act(async () => button(name).click());
const selectFirst = async () => act(async () => document.querySelector<HTMLButtonElement>('.asset-row')!.click());
const reply = (body: unknown) => request.mockResolvedValueOnce(Response.json(body));
const sent = (index: number) => JSON.parse(String(request.mock.calls[index][1]?.body));
function deployment(name: string, available: boolean, vision: boolean, operations: string[]) {
  return { id: name, name, available, config: { capabilities: { vision, operations } } } as Deployment;
}
async function mount(items = [image], nextCursor: string | null = null) {
  reply({ items, nextCursor });
  await act(async () => root.render(<AssetLibrary onClose={() => {}} deployments={[
    deployment('可用模型', true, true, ['chat']), deployment('未启用', false, true, ['chat']),
    deployment('纯文本', true, false, ['chat']), deployment('生成图片', true, true, ['image']),
  ]}/>));
}

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.stubGlobal('fetch', request.mockReset());
  host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
});

it('附件读取失败才能重试，成功后不保留刷新入口', async () => {
  request.mockResolvedValueOnce(Response.json({}, {status: 503}));
  await mount();
  await click('重新加载');
  expect(document.querySelector('.asset-row')).toBeTruthy();
  expect(document.querySelector('[aria-label="刷新附件列表"], [aria-label="重新加载"]')).toBeNull();
  expect(request).toHaveBeenCalledTimes(2);
});

it('附件游标分页按所选数量请求，切换数量后从第一页读取', async () => {
  await mount([image], 'next+/=');
  expect(request.mock.calls[0][0]).toBe(base + '?limit=12');
  expect(button('附件上一页').disabled).toBe(true);
  reply({ items: [audio], nextCursor: null });
  await click('附件下一页');
  expect(request.mock.calls[1][0]).toBe(base + '?limit=12&cursor=next%2B%2F%3D');
  expect(button('附件下一页').disabled).toBe(true);
  expect(document.querySelector('.directory-pagination')?.textContent).toContain('第 2 页');
  await click('附件每页数量');
  reply({ items: [image, audio], nextCursor: null });
  await click('每页 48 项');
  expect(request.mock.calls[2][0]).toBe(base + '?limit=48');
  expect(button('附件上一页').disabled).toBe(true);
  expect(document.querySelectorAll('.asset-row')).toHaveLength(2);
});

it('仅按需预览图片与音频，超限附件不提供识别，确认后按固定版本删除', async () => {
  await mount([audio, { ...image, size: 32 * 1024 * 1024 + 1 }, { ...image, mime: 'video/mp4' }]);
  expect(document.querySelectorAll('.asset-row')).toHaveLength(2);
  expect(document.querySelector('audio,img')).toBeNull();
  await selectFirst();
  expect(document.querySelector('audio')?.getAttribute('src')).toBe(base + '/audio/content?versionId=v2');
  expect(document.querySelector('.asset-analysis')).toBeNull();
  await act(async () => document.querySelectorAll<HTMLButtonElement>('.asset-row')[1].click());
  const url = base + '/image/content?versionId=v1';
  expect(document.querySelector('img')?.getAttribute('src')).toBe(url);
  expect(document.querySelector('a[download]')?.getAttribute('href')).toBe(url + '&download=1');
  expect(document.body.textContent).toContain('32 MiB');
  await click('删除');
  expect(request).toHaveBeenCalledTimes(1);
  reply({ deleted: true });
  reply({ items: [audio], nextCursor: null });
  await click('确认删除');
  expect(request.mock.calls[1][0]).toBe(base + '/delete');
  expect(sent(1)).toEqual(pin);
  expect(document.querySelectorAll('.asset-row')).toHaveLength(1);
});

it('OCR 不传模型和问题，取消使用同一请求号，查看历史不重复提交', async () => {
  await mount();
  await selectFirst();
  const result = { mode: 'ocr', createdAt: image.createdAt, ocr: { status: 'running' } };
  reply(result);
  await click('开始识别');
  expect(sent(1)).toEqual({ pin, requestId: expect.any(String), mode: 'ocr' });
  const requestId = sent(1).requestId;
  const cancelled = { ...result, requestId, ocr: { status: 'cancelled' } };
  reply(cancelled);
  await click('取消识别');
  expect(request.mock.calls[2][0]).toBe(base + '/cancel');
  expect(sent(2)).toEqual({ pin, requestId });
  expect(document.body.textContent).toContain('已取消');
  reply({ items: [cancelled] });
  await click('识别历史');
  expect(request.mock.calls[3][0]).toBe(base + '/image/analyses?versionId=v1');
  expect(document.querySelectorAll('.asset-history details')).toHaveLength(1);
  expect(document.querySelector('.asset-history')?.textContent).not.toMatch(/刷新历史|核对识别状态/);
  expect(request).toHaveBeenCalledTimes(4);
});

it.each([['视觉问答', 'vision'], ['同时识别', 'both']])('%s 显式选择可用视觉模型并填写问题', async (label, mode) => {
  await mount();
  await selectFirst();
  await click(label);
  expect(document.body.textContent).toContain('可能产生费用');
  expect(button('开始识别').disabled).toBe(true);
  await click('视觉模型');
  expect(document.querySelectorAll('[role=option]')).toHaveLength(2);
  await click('可用模型');
  expect(button('开始识别').disabled).toBe(true);
  await act(async () => {
    const field = document.querySelector('textarea')!;
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(field, ' 图中有什么？ ');
    field.dispatchEvent(new Event('input', { bubbles: true }));
  });
  expect(request).toHaveBeenCalledTimes(1);
  reply({ requestId: 'test', mode, createdAt: image.createdAt, ...(mode === 'both'
    ? { ocr: { status: 'succeeded', text: '<img src=x>' }, vision: { status: 'failed', error: 'VISION_FAILED' } }
    : { vision: { status: 'succeeded', text: '图中有文字' } }) });
  await click('开始识别');
  expect(request.mock.calls[1][0]).toBe(base + '/analyses');
  expect(sent(1)).toEqual({ pin, requestId: expect.any(String), mode, deploymentId: '可用模型', prompt: '图中有什么？' });
  if (mode === 'both') {
    expect(document.body.textContent).toContain('<img src=x>');
    expect(document.querySelectorAll('img')).toHaveLength(1);
    expect(document.body.textContent).toContain('识别失败');
  } else expect(document.body.textContent).toContain('图中有文字');
});
