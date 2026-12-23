// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { EvaluationActions } from '../EvaluationActions';

it('四个评测集入口分别触发对应操作，禁用后均不可触发', async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  const host = document.createElement('div');
  const root = createRoot(host);
  const onBegin = vi.fn();
  const actions = [
    ['生成评测集', 'generate'],
    ['新建评测集', 'new'],
    ['导入 YAML/ADK', 'import'],
    ['从 Trace 挖掘', 'mine'],
  ] as const;
  try {
    for (const disabled of [false, true]) {
      await act(async () => root.render(<EvaluationActions disabled={disabled} onBegin={onBegin} />));
      const buttons = [...host.querySelectorAll<HTMLButtonElement>('section[aria-label="创建评测集"] button')];
      expect(buttons).toHaveLength(actions.length);
      for (const [label, mode] of actions) {
        const button = buttons.find(b => (b.getAttribute('aria-label') ?? b.textContent?.trim()) === label);
        expect(button?.disabled, label).toBe(disabled);
        onBegin.mockClear();
        await act(async () => button!.click());
        expect(onBegin.mock.calls, label).toEqual(disabled ? [] : [[mode]]);
      }
    }
  } finally {
    await act(async () => root.unmount());
    vi.unstubAllGlobals();
  }
});
