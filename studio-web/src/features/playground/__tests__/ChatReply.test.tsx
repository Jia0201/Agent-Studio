// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { RunView, Status } from '@agent-studio/contracts/legacy/index';
import { RunResult } from '../components/RunResult';

let host: HTMLDivElement;
let root: Root;
const body = (side = 'A') => host.querySelector(`[data-side="${side}"] .markdown-message`)?.textContent;
const advance = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });
const reply = (status: Status, text: string, attemptId = 'first', side = 'A') => {
  const run = { id: side, side, attemptId, status, text, result: null,
    snapshot: { operation: 'chat', model: 'test', deploymentVersion: 1 } } as RunView;
  return <RunResult key={run.id} run={run} reconnecting={false} isAdmin={false}
    update={vi.fn()} debug={vi.fn()} notify={vi.fn()} />;
};

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('matchMedia', () => ({ matches: false }));
  vi.useFakeTimers();
  host = document.createElement('div');
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => root.unmount());
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

it('逐字显示新增快照，终稿接续当前文字并保留 Markdown', async () => {
  const first = '👩‍💻请发来技术方案';
  await act(async () => root.render(reply('queued', '')));
  await act(async () => root.render(reply('running', first)));
  expect(body()).toBe('👩‍💻');
  await advance(65);
  const prefix = body()!;
  expect(prefix.length).toBeGreaterThan('👩‍💻'.length);
  expect(first.startsWith(prefix)).toBe(true);
  expect(prefix).not.toBe(first);
  await act(async () => root.render(reply('succeeded', first + '。\n\n我会**总结**。')));
  expect(body()?.startsWith(prefix)).toBe(true);
  expect(body()).not.toContain('总结');
  await advance(2000);
  expect(body()).toBe(first + '。\n我会总结。');
  expect(host.querySelector('.markdown-message strong')?.textContent).toBe('总结');
});

it('大段追赶有上限，重复快照不重播，正文被更正时丢弃旧内容', async () => {
  const chunk = '这里有一段很长的技术方案。'.repeat(60);
  await act(async () => root.render(reply('running', chunk)));
  await advance(150);
  const partial = body()!;
  expect(partial.length).toBeGreaterThan(1);
  expect(partial.length).toBeLessThan(chunk.length);
  await act(async () => root.render(reply('running', chunk)));
  expect(body()).toBe(partial);
  await advance(1600);
  expect(body()).toBe(chunk);
  await act(async () => root.render(reply('running', chunk + '还在生成的文字')));
  await act(async () => root.render(reply('succeeded', '更正后的正文')));
  await advance(500);
  expect(body()).toBe('更正后的正文');
});

it('历史正文不重播，重试即使只收到终稿也逐字展示，双模型独立更新', async () => {
  await act(async () => root.render(reply('succeeded', '历史正文')));
  expect(body()).toBe('历史正文');
  await act(async () => root.render([reply('running', '', 'retry'), reply('running', '', 'other', 'B')]));
  await act(async () => root.render([
    reply('succeeded', '重试的最终答复', 'retry'), reply('running', '另一侧的文字', 'other', 'B'),
  ]));
  expect(body()).toBe('重');
  expect(body('B')).toBe('另');
  await advance(2000);
  expect(body()).toBe('重试的最终答复');
  expect(body('B')).toBe('另一侧的文字');
});

it('停止时立即显示已收到的文字，减少动态效果时跳过逐字显示', async () => {
  await act(async () => root.render(reply('running', '尚未完整输出')));
  await act(async () => root.render(reply('cancelled', '已停止')));
  await advance(500);
  expect(body()).toBe('已停止');
  vi.stubGlobal('matchMedia', () => ({ matches: true }));
  await act(async () => root.render(reply('running', '直接显示完整答案', 'next')));
  expect(body()).toBe('直接显示完整答案');
});
