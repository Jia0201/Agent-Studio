// @vitest-environment jsdom
import { act } from 'react';
import { expect, it, vi } from 'vitest';
import { click, field, fill, flush, host, mount, serve, session, writes } from './builderHarness';

async function begin(reduced = false) {
  let stream!: ReadableStreamDefaultController<Uint8Array>;
  serve(() => new Response(new ReadableStream<Uint8Array>({start(controller) { stream = controller; }}),
    {headers: {'Content-Type': 'text/event-stream'}}));
  await mount(session);
  await fill('补充 Agent 创建要求', '继续');
  await click('发送补充要求');
  vi.stubGlobal('matchMedia', () => ({matches: reduced}));
  vi.useFakeTimers({toFake: ['performance', 'requestAnimationFrame', 'cancelAnimationFrame', 'setTimeout', 'clearTimeout']});
  const send = (frame: unknown) => flush(() => {
    stream.enqueue(new TextEncoder().encode('data: ' + JSON.stringify(frame) + '\n\n'));
  });
  for (const record of session.turns[0].records!.slice(0, 2)) await send({type:'progress',record});
  return {
    delta: (text: string) => send({type: 'delta', text}),
    progress: (step: 'draft'|'reply', field?: string, members?: number) =>
      send({type:'progress', record:{step, at:'2026-12-26T07:00:01Z', field, members}}),
    fail: () => send({type: 'error', status: 502, error: 'BUILDER_INVALID_PROPOSAL'}),
    done: (reply: string, draft = session.draft) => send({type: 'done', session: {
      ...session, draft, revision: 2, lastRequestKey: writes[0].key,
      turns: [...session.turns, {...session.turns[0], input: '继续', reply}],
    }}),
  };
}

const answer = () => host.querySelector('.ab-log > div:last-child p:not(.ab-user):not([role])')?.textContent;
const advance = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });

it('正文结束后跟随真实配置进度与成员数，收到最终回执才更新草稿', async () => {
  const run = await begin(true);
  const reply = '下面是团队配置草案。';
  await run.delta(reply);
  const status = () => host.querySelector('.ab-log > div:last-child [role=status]')?.textContent;
  expect(status()).toBe('正在接收回复');
  await run.progress('draft', 'systemPrompt');
  expect(answer()).toBe(reply);
  expect(host.querySelector('.ab-reply-stream')).toBeNull();
  expect(host.querySelector('.ab-state')?.textContent).toBe('正在生成配置');
  expect(status()).toBe('正在生成主智能体描述');
  await run.progress('draft', 'execution');
  expect(status()).toBe('正在生成执行与协作配置');
  await run.progress('draft', 'execution', 1);
  expect(status()).toContain('已收到 1 个成员配置');
  await run.progress('draft', 'execution', 2);
  expect(status()).toContain('已收到 2 个成员配置');
  expect(field('Agent 名称').value).toBe(session.draft.name);
  expect(field('Agent 名称').disabled).toBe(true);
  await run.progress('reply');
  expect(status()).toBe('正在校验配置');
  await run.done(reply, {...session.draft, name:'新团队'});
  expect(status()).toBeUndefined();
  expect(field('Agent 名称').value).toBe('新团队');
  expect(field('Agent 名称').disabled).toBe(false);
  expect(writes).toHaveLength(1);
});

it('配置生成中途失败时撤下进度并保留原稿', async () => {
  const run = await begin(true);
  await run.delta('即将给出配置。');
  await run.progress('draft', 'execution');
  await run.progress('draft', 'execution', 1);
  expect(host.textContent).toContain('已收到 1 个成员配置');
  await run.fail();
  expect(host.textContent).not.toContain('已收到 1 个成员配置');
  expect(field('主智能体描述').value).toBe(session.draft.systemPrompt);
  expect(field('补充 Agent 创建要求').value).toBe('继续');
  expect(writes).toHaveLength(1);
});

it('首字立即显示，分批到达的正文和终稿从当前字素接续，不重放历史', async () => {
  const run = await begin();
  const prefix = '👩‍💻正在整理你的需求';
  const final = prefix + '，已经完成配置。';
  await run.delta(prefix);
  expect(answer()).toBe('👩‍💻');
  expect(host.textContent).toContain('请提供业务范围');
  await advance(55);
  const partial = answer()!;
  expect(partial.length).toBeGreaterThan('👩‍💻'.length);
  expect(partial.length).toBeLessThan(prefix.length);
  await run.delta('，已经');
  await run.done(final);
  expect(answer()?.startsWith(partial)).toBe(true);
  expect(answer()).not.toBe(final);
  expect(host.querySelector('.ab-log [aria-busy="true"]')).not.toBeNull();
  await advance(600);
  expect(answer()).toBe(final);
  expect(host.querySelector('.ab-reply-stream')).toBeNull();
  expect(writes).toHaveLength(1);
});

it('仅终态到达的长回复也从首字开始，积压时加速，不阻塞下一条输入', async () => {
  const run = await begin();
  const text = '好' + '完整回复'.repeat(450);
  await run.done(text);
  expect(answer()).toBe('好');
  expect(host.querySelector<HTMLTextAreaElement>('[aria-label="补充 Agent 创建要求"]')?.disabled).toBe(false);
  await advance(600);
  expect(answer()).toBe(text);
});

it('终稿纠正增量后立刻替换，不继续播放旧字', async () => {
  const run = await begin();
  await run.delta('旧的临时文字');
  await run.done('最终答复');
  expect(answer()).toBe('最终答复');
  await advance(600);
  expect(answer()).toBe('最终答复');
});

it('减少动态效果时直接显示已到达的文字', async () => {
  const run = await begin(true);
  await run.delta('直接显示');
  expect(answer()).toBe('直接显示');
  await run.done('直接显示完整结果');
  expect(answer()).toBe('直接显示完整结果');
});

it('上翻查看历史时不抢滚动位置，失败后取消剩下的文字并保留输入', async () => {
  const run = await begin();
  await run.delta('未确认的配置建议');
  const log = host.querySelector<HTMLElement>('.ab-log')!;
  Object.defineProperties(log, {scrollHeight: {value: 840}, clientHeight: {value: 300}});
  log.scrollTop = 100;
  await flush(() => log.dispatchEvent(new Event('scroll')));
  await run.delta('不会覆盖原有配置');
  await advance(40);
  expect(log.scrollTop).toBe(100);
  await run.fail();
  await advance(600);
  expect(log.textContent).not.toContain('未确认');
  expect(host.querySelector<HTMLTextAreaElement>('[aria-label="补充 Agent 创建要求"]')?.value).toBe('继续');
  expect(writes).toHaveLength(1);
});
