import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { MarkdownMessage, safeMarkdownUrl } from '../../apps/web/src/MarkdownMessage';

describe('模型 Markdown 渲染边界', () => {
  it.each(['javascript:alert(1)', 'data:text/html,x', 'vbscript:x', '//example.org', '/api/auth/logout', 'java\nscript:x'])('拒绝危险或不明确的链接 %s', url => {
    expect(safeMarkdownUrl(url, 'href')).toBeUndefined();
  });
  it('网页链接可用，所有图片均不加载', () => {
    expect(safeMarkdownUrl('https://example.org/path', 'href')).toBe('https://example.org/path');
    expect(safeMarkdownUrl('https://example.org/a.png', 'src')).toBeUndefined();
    const html = renderToStaticMarkup(createElement(MarkdownMessage, { text: '<script>alert(1)</script>\n\n![图](https://example.org/a.png)\n\n[安全](https://example.org)' }));
    expect(html).not.toMatch(/<script|<img|<iframe/);
    expect(html).toContain('rel="noopener noreferrer"');
    expect(html).toContain('&lt;script&gt;');
  });
  it('支持 GFM、换行和未闭合的流式片段', () => {
    const text = '# 标题\n\n**粗体** 和 ~~删除~~\n\n- 列表\n\n| A | B |\n| --- | --- |\n| 1 | 2 |\n\n> 引用\n\n第一行\n第二行\n\n```js\nconst x = 1;';
    const html = renderToStaticMarkup(createElement(MarkdownMessage, { text }));
    for (const tag of ['<h1>', '<strong>', '<del>', '<ul>', '<table>', '<blockquote>', '<pre>', '<br/>']) expect(html).toContain(tag);
    for (let i = 1; i < text.length; i += 7) expect(() => renderToStaticMarkup(createElement(MarkdownMessage, { text: text.slice(0, i) }))).not.toThrow();
  });
});
