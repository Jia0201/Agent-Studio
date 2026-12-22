// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { AGENT_BUILTIN_ICONS, agentIconSchema, type AgentIcon } from '@agent-studio/contracts/legacy/agent/applications';
import { AgentIconPicker } from '../components/AgentIconPicker';

let host: HTMLDivElement;
let root: Root;
const change = vi.fn();
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  change.mockClear();
  vi.unstubAllGlobals();
});

async function open(value?: AgentIcon) {
  await act(async () => root.render(<AgentIconPicker label="应用图标" value={value} onChange={change} />));
  await act(async () => host.querySelector('button')!.click());
  return document.querySelector<HTMLElement>('[role="dialog"]')!;
}

it('应用图标覆盖全部内置选项，默认选中智能助手，选择后能按合同回显', async () => {
  const dialog = await open();
  expect(dialog.querySelector('h2')!.textContent).toBe('选择应用图标');
  const choices = [...dialog.querySelectorAll<HTMLButtonElement>('button[aria-pressed]')];
  expect(choices).toHaveLength(AGENT_BUILTIN_ICONS.length);
  expect(choices.every(choice => choice.querySelector('svg.as-agent-mascot') && choice.textContent)).toBe(true);
  const gradients = [...document.querySelectorAll('svg.as-agent-mascot radialGradient')];
  expect(new Set(gradients.map(gradient => gradient.id)).size).toBe(choices.length + 1);
  expect(dialog.querySelector('[aria-pressed="true"]')!.textContent).toBe('智能助手');
  await act(async () => choices.find(choice => choice.textContent === '数据分析')!.click());
  expect(change).toHaveBeenCalledWith({kind: 'builtin', name: 'chart'});
  expect(document.querySelector('[role="dialog"]')).toBeNull();
  const reopened = await open(agentIconSchema.parse(change.mock.calls[0][0]));
  expect(reopened.querySelector('[aria-pressed="true"]')!.textContent).toBe('数据分析');
  expect(host.textContent).toContain('数据分析');
});

it('自定义图片不选中任何内置图标，上传错误或关闭时保留原图', async () => {
  const dialog = await open({kind: 'upload', assetId: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'});
  expect(dialog.querySelector('[aria-pressed="true"]')).toBeNull();
  const input = dialog.querySelector('input[type="file"]')!;
  Object.defineProperty(input, 'files', {value: [new File(['x'], 'bad.txt', {type:'text/plain'})]});
  await act(async () => { input.dispatchEvent(new Event('change', {bubbles:true})); });
  expect(dialog.querySelector('[role="alert"]')!.textContent).toContain('5MB');
  await act(async () => dialog.querySelector<HTMLButtonElement>('button[aria-label="关闭"]')!.click());
  expect(change).not.toHaveBeenCalled();
  expect(host.querySelector('img')!.getAttribute('src')).toContain('/api/agent-icons/');
});
