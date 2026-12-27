// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { DateRangePicker, validDay } from '../DateRangePicker';

it('chooses a cross-month range, applies shortcuts, supports leap days and cancels pending edits', async () => {
  expect(validDay('2024-02-29')).toBe(true);
  expect(validDay('2026-02-29')).toBe(false);
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  const host = document.body.appendChild(document.createElement('div'));
  const root = createRoot(host);
  const onChange = vi.fn();
  const click = (selector:string) => act(async()=>document.querySelector<HTMLButtonElement>(selector)!.click());
  try {
    await act(async()=>root.render(<DateRangePicker start="" end="" today="2026-02-02" onChange={onChange}/>));
    await click('[aria-label="选择日期范围"]');
    await click('[aria-label="2026-01-31"]');
    await click('[aria-label="2026-02-01"]');
    expect(onChange).not.toHaveBeenCalled();
    await click('.studio-calendar footer button:last-child');
    expect(onChange).toHaveBeenCalledWith({start:'2026-01-31',end:'2026-02-01'});
    await click('[aria-label="选择日期范围"]');
    await click('.sc-shortcuts button:nth-child(2)');
    expect(onChange).toHaveBeenLastCalledWith({start:'2026-01-27',end:'2026-02-02'});
    await click('[aria-label="选择日期范围"]');
    await click('.studio-calendar footer button:first-child');
    expect(onChange).toHaveBeenCalledTimes(2);
  } finally {
    await act(async()=>root.unmount());
    host.remove();
    vi.unstubAllGlobals();
  }
});
