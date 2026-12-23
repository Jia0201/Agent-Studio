import { renderToStaticMarkup } from 'react-dom/server';
import { expect, it } from 'vitest';
import { ReloadButton } from '../ReloadButton';

it('重新加载按钮有刷新图标，忙碌时禁止重复触发', () => {
  for (const busy of [false, true]) {
    const html = renderToStaticMarkup(<ReloadButton busy={busy} onReload={() => {}} />);
    expect(html).toContain('重新加载');
    expect(html).toContain('<svg aria-hidden="true"');
    expect(html).toContain('type="button"');
    expect(html).toContain(`aria-busy="${busy}"`);
    expect(html.includes('disabled')).toBe(busy);
  }
});
