import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {revealReply} from '../useReplyText';

beforeEach(() => {
  vi.useFakeTimers();
  vi.stubGlobal('document', {hidden:false});
  vi.stubGlobal('matchMedia', () => ({matches:false}));
  vi.stubGlobal('requestAnimationFrame', (tick: FrameRequestCallback) => setTimeout(() => tick(performance.now()), 16));
  vi.stubGlobal('cancelAnimationFrame', clearTimeout);
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

it('paints the first grapheme immediately and reveals a single delta over successive frames', () => {
  const frames: string[] = [];
  revealReply('', '👩‍💻你好e\u0301。', text => frames.push(text));
  expect(frames).toEqual(['👩‍💻']);
  vi.advanceTimersByTime(160);
  expect(frames).toEqual(['👩‍💻', '👩‍💻你', '👩‍💻你好', '👩‍💻你好e\u0301', '👩‍💻你好e\u0301。']);
  expect(vi.getTimerCount()).toBe(0);
});

it('continues from what was painted when the final snapshot overtakes the stream', () => {
  let shown = '';
  const show = (value: string) => { shown = value; };
  const stop = revealReply('', '第一段还没结束', show);
  vi.advanceTimersByTime(32);
  expect(shown).toBe('第一');
  stop?.();
  const final = '第一段还没结束，第二段也到了。';
  revealReply(shown, final, show);
  expect(shown).toBe('第一段');
  vi.advanceTimersByTime(400);
  expect(shown).toBe(final);
  expect(vi.getTimerCount()).toBe(0);
});

it('does not jump over ordinary characters after one slow paint', () => {
  let callback!: FrameRequestCallback;
  vi.stubGlobal('requestAnimationFrame', (tick: FrameRequestCallback) => { callback = tick; return 1; });
  const show = vi.fn();
  revealReply('', '浏览器绘制较慢', show);
  callback(performance.now() + 65);
  expect(show).toHaveBeenLastCalledWith('浏览');
  callback(performance.now() + 900);
  expect(show).toHaveBeenLastCalledWith('浏览器绘制较慢');
});

it('spreads a burst across paints when two deltas and the final state arrive together', () => {
  let callback!: FrameRequestCallback;
  vi.stubGlobal('requestAnimationFrame', (tick: FrameRequestCallback) => { callback = tick; return 1; });
  const lengths: number[] = [];
  const text = '字'.repeat(37);
  revealReply('', text, value => lengths.push(value.length));
  const start = performance.now();
  for (let frame = 1; frame < text.length; frame++) callback(start + frame * 45);
  expect(lengths).toEqual(Array.from({length:37}, (_, i) => i + 1));
});

it('shares the next paint time across snapshots arriving in one frame', () => {
  const show = vi.fn();
  const nextPaint = performance.now() + 20;
  revealReply('一', '一二三', show, nextPaint)?.();
  revealReply('一', '一二三四', show, nextPaint);
  expect(show).not.toHaveBeenCalled();
  vi.advanceTimersByTime(32);
  expect(show.mock.calls).toEqual([['一二']]);
  vi.advanceTimersByTime(80);
  expect(show).toHaveBeenLastCalledWith('一二三四');
});

it('bounds the delay for a large burst and cancels outstanding work on navigation', () => {
  const show = vi.fn();
  const burst = '长回复'.repeat(500);
  revealReply('', burst, show);
  expect(show).toHaveBeenCalledWith('长');
  vi.advanceTimersByTime(800);
  expect(show).toHaveBeenLastCalledWith(burst);
  revealReply(burst, burst + '未完待续', show)?.();
  expect(vi.getTimerCount()).toBe(0);
});

it('applies corrections and structured cards intact, and respects reduced motion', () => {
  const show = vi.fn();
  revealReply('旧内容', '新内容', show);
  const card = '下单\n```a2ui\n{}\n```';
  revealReply('', card, show);
  vi.stubGlobal('matchMedia', () => ({matches:true}));
  revealReply('', '减少动态效果', show);
  expect(show.mock.calls).toEqual([['新内容'], [card], ['减少动态效果']]);
  expect(vi.getTimerCount()).toBe(0);
});
