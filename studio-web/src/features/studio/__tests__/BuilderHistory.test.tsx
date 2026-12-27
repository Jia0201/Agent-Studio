// @vitest-environment jsdom
import { describe, expect, it } from 'vitest';
import {
  button, click, field, fill, flush, host, id, index, path, reads, renderHome, serve, session, writes,
} from './builderHarness';

const history = path + '/history?';
const listReads = () => reads.filter(url => url.startsWith(history));
const drawer = () => document.querySelector('.ab-history');
const selectItem = () => flush(() => drawer()!.querySelector<HTMLButtonElement>('.ab-history-list button')!.click());
const noSubmit = () => { throw Error('不应提交助手请求'); };

describe('创建会话历史', () => {
  it('按需读取右侧分页列表，选择旧会话只取一次详情，恢复草稿和历史问答', async () => {
    index.persistentQueue = true;
    serve(noSubmit, () => {
      const url = reads.at(-1)!;
      if (url === path + '/' + id) return Response.json({...session, queue: {items: []}});
      const page = Number(new URL(url, location.origin).searchParams.get('page'));
      const items = page === 1 ? Array.from({length: 12}, (_, i) =>
        ({...index.items[0], id:'new-' + i, name:'近期需求 ' + i})) : index.items;
      return Response.json({items, total:13, page, pageSize:12});
    });
    await renderHome();
    expect(listReads()).toEqual([]);
    expect(reads).toContain(path + '?includeHistory=false');
    expect(button('创建助手模型').parentElement).toBe(button('创建会话历史').parentElement);
    await fill('描述 Agent 创建需求', '未发送的想法');
    await click('创建会话历史');
    await flush();
    expect(drawer()?.textContent).toContain('近期需求 0');
    await click('创建会话下一页');
    await flush();
    expect(drawer()?.textContent).toContain('订单专员');
    expect(listReads()).toEqual([history + 'page=1&pageSize=12', history + 'page=2&pageSize=12']);
    await selectItem();
    await flush();
    expect(drawer()).toBeNull();
    expect(field('Agent 名称').value).toBe(session.draft.name);
    expect(host.textContent).toContain('请提供业务范围');
    expect(location.search).toBe('?builder=' + id);
    await click('创建会话历史');
    await flush();
    expect(drawer()?.querySelector('[aria-current=true]')?.textContent).toContain('订单专员');
    await selectItem();
    expect(reads.filter(url => url === path + '/' + id)).toHaveLength(1);
    await click('返回首页');
    await flush();
    expect(field('描述 Agent 创建需求').value).toBe('未发送的想法');
    expect(writes).toHaveLength(0);
  });

  it('模型目录为空时也能打开历史并重试，空会话不触发生成', async () => {
    index.models = [];
    serve(noSubmit, () => listReads().length === 1
      ? Response.json({error:'TEMPORARY_ERROR'}, {status:503})
      : Response.json({items:[], page:1, pageSize:12, total:0}));
    await renderHome();
    await click('创建会话历史');
    await flush();
    expect(drawer()?.querySelector('[role=alert]')).toBeTruthy();
    await click('重新加载');
    await flush();
    expect(drawer()?.textContent).toContain('暂无创建会话');
    await click('关闭创建会话历史');
    expect(writes).toHaveLength(0);
  });
});
