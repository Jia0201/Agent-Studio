// @vitest-environment jsdom
import { act, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import type { AgentDraftDefinition } from '../types';
import { blankApplication, createRequestBody } from '../components/ApplicationCreate';
import { SandboxSettings } from '../components/SandboxSettings';
import { validateDraftSave } from '../creation/execution';

const defaults = {
  languages: ['python', 'node', 'java', 'shell'], mode: 'auto',
  read: true, write: true, skills: true, workspace: true,
};
const disabledPolicy = {
  languages: [], mode: 'disabled' as const,
  read: false, write: false, skills: false, workspace: false,
};

it('新建和编排保存采用相同的按需默认值，保留主动关闭的配置', () => {
  const draft = blankApplication();
  draft.definition.members[0].name = '售后';
  expect(JSON.parse(createRequestBody(draft)).definition.sandbox).toEqual(defaults);
  delete draft.definition.sandbox;
  expect(validateDraftSave(draft.definition, '').data?.definition.sandbox).toEqual(defaults);
  draft.definition.sandbox = disabledPolicy;
  expect(JSON.parse(createRequestBody(draft)).definition.sandbox).toEqual(disabledPolicy);
  expect(validateDraftSave(draft.definition, '').data?.definition.sandbox).toEqual(disabledPolicy);
});

it('缺省时直接展开沙箱且不触发编辑，支持逐项关闭、禁止执行和回读', async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  const node = document.createElement('div');
  document.body.append(node);
  const root = createRoot(node);
  const policies: AgentDraftDefinition['sandbox'][] = [];
  function Editor() {
    const [value, update] = useState<AgentDraftDefinition['sandbox']>();
    return <SandboxSettings disabled={false} value={value} onChange={next => { policies.push(next); update(next); }}/>;
  }
  try {
    await act(async () => root.render(<Editor/>));
    expect(policies).toEqual([]);
    expect(node.querySelector('details')?.open).toBe(true);
    const checks = () => [...node.querySelectorAll<HTMLInputElement>('input[type=checkbox]')];
    expect(checks().filter(input => input.checked)).toHaveLength(8);
    const select = node.querySelector<HTMLButtonElement>('[aria-label="自主编程"]')!;
    expect(select.textContent).toBe('按需执行');
    await act(async () => checks()[3].click());
    await act(async () => checks()[7].click());
    expect(policies.at(-1)).toEqual({...defaults, languages:['python','node','java'], workspace:false});
    await act(async () => select.click());
    const off = [...document.querySelectorAll<HTMLButtonElement>('[role=option]')].find(el => el.textContent === '禁止执行')!;
    await act(async () => off.click());
    expect(checks()[0].disabled).toBe(true);
    expect(policies.at(-1)?.mode).toBe('disabled');
    await act(async () => root.render(<SandboxSettings disabled value={disabledPolicy} onChange={vi.fn()}/>));
    expect(checks().some(input => input.checked)).toBe(false);
    expect(node.querySelector<HTMLButtonElement>('[aria-label="自主编程"]')?.disabled).toBe(true);
  } finally {
    await act(async () => root.unmount());
    node.remove();
    vi.unstubAllGlobals();
  }
});
