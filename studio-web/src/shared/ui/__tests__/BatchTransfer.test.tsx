// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { BatchTransfer } from '../BatchTransfer';
import { parseBatch } from '../../lib/batchTransfer';
import { downloadJson } from '../../api/client';

vi.mock('../../api/client', async original => ({
  ...await original<typeof import('../../api/client')>(), downloadJson: vi.fn(),
}));
const first = { id:'a', name:'甲', ownerId:'private' };
const second = { id:'b', name:'乙', ownerId:'private' };
const file = (value: unknown) => ({size:100, text: async () => JSON.stringify(value)}) as File;
let root: Root;
let host: HTMLElement;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
  vi.clearAllMocks();
});

async function click(label: string) {
  const control = Array.from(document.querySelectorAll('button')).find(button =>
    button.getAttribute('aria-label') === label || button.textContent?.trim() === label);
  if (!control) throw new Error('未找到操作 ' + label);
  await act(async () => control.click());
}
const toggle = () => act(async () => document.querySelector<HTMLInputElement>('.batch-rows input')!.click());

it('跨页多选，只导出选中资源的配置，下载包可重新读取', async () => {
  const load = vi.fn(async () => [second]);
  await act(async () => root.render(<BatchTransfer kind="card" label="卡片" items={[first]}
    total={13} loadPage={load} exportItem={async item => ({name:item.name})} />));
  await click('批量导出 卡片');
  expect(load).not.toHaveBeenCalled();
  await toggle();
  await click('批量导出 卡片下一页');
  expect(load).toHaveBeenCalledWith(2, 12, expect.any(AbortSignal));
  await toggle();
  await click('确认导出');
  expect(downloadJson).toHaveBeenCalledOnce();
  const packet = vi.mocked(downloadJson).mock.calls[0][1];
  expect(packet).toEqual({format:'agent-studio-card-batch/1', items:[{name:'甲'},{name:'乙'}]});
  expect(await parseBatch('card', [file(packet)], raw => raw)).toEqual([{name:'甲'},{name:'乙'}]);
});

it('连续导入在结果不明时停止，刷新列表，不重复提交', async () => {
  const create = vi.fn().mockResolvedValueOnce({}).mockRejectedValueOnce(new Error('响应超时'));
  const refresh = vi.fn();
  await act(async () => root.render(<BatchTransfer kind="tool" label="工具" items={[]}
    exportItem={async () => ({})} parseItem={value => ({name:String(value)})}
    importItem={create} onImported={refresh} />));
  await click('批量导入 工具');
  await act(async () => {
    const input = document.querySelector<HTMLInputElement>('input[type=file]')!;
    Object.defineProperty(input, 'files', {value:[file('一'),file(['二','三'])]});
    input.dispatchEvent(new Event('change', {bubbles:true}));
  });
  expect(create).not.toHaveBeenCalled();
  await click('确认导入');
  expect(create.mock.calls).toEqual([[{name:'一'}],[{name:'二'}]]);
  expect(refresh).toHaveBeenCalledOnce();
  expect(document.body.textContent).toContain('已确认 1 / 3 项');
  expect(document.body.textContent).not.toContain('确认导入');
});

it('拒绝类型错误、超过数量和大小限制的包', async () => {
  const parse = vi.fn();
  await expect(parseBatch('card', [file({format:'agent-studio-tool-batch/1',items:[first]})], parse)).rejects.toThrow('不匹配');
  await expect(parseBatch('card', [file(Array(101).fill(first))], parse)).rejects.toThrow('100');
  await expect(parseBatch('card', [{size:33*1024*1024} as File], parse)).rejects.toThrow('32 MB');
  expect(parse).not.toHaveBeenCalled();
});
