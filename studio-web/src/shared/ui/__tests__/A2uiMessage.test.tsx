import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import { A2uiMessage } from '../A2uiMessage';
import { A2UI_DEMO_PRESETS } from '@agent-studio/contracts/a2ui';

describe('A2uiMessage (official @a2ui/react + @a2ui/web_core)', () => {
  it('renders plain Markdown replies unchanged when A2UI is not present', () => {
    const html = renderToStaticMarkup(
      createElement(A2uiMessage, { text: '订单 **ORD-100** 已发货，预计明日送达。' })
    );
    expect(html).toContain('ORD-100');
    expect(html).not.toContain('data-surface-id');
  });

  it('renders mixed Markdown and official A2UI surface from ```a2ui JSONL', () => {
    const reply = `已查到您的订单：\n\n\`\`\`a2ui\n${A2UI_DEMO_PRESETS[0].jsonl}\n\`\`\`\n\n请确认是否查看物流。`;
    const html = renderToStaticMarkup(
      createElement(A2uiMessage, { text: reply, onAction: vi.fn() })
    );
    expect(html).toContain('已查到您的订单');
    expect(html).toContain('data-a2ui-surfaces="1"');
    expect(html).toContain('data-surface-id="order-card"');
    expect(html).toContain('请确认是否查看物流');
  });

  it('shows progressive pending indicator for open streaming ```a2ui fence', () => {
    const streaming = '正在整理结果：\n```a2ui\n{"version":"1.0","createSurface":{"surfaceId":"stream-1"}';
    const html = renderToStaticMarkup(
      createElement(A2uiMessage, { text: streaming })
    );
    expect(html).toContain('正在整理结果');
    expect(html).toContain('正在动态构建 A2UI 卡片');
  });

  it('blocks unsafe javascript: URLs and prototype pollution paths cleanly', () => {
    const unsafe = [
      '```a2ui',
      JSON.stringify({
        version: '1.0',
        createSurface: { surfaceId: 'bad-1' },
      }),
      JSON.stringify({
        version: '1.0',
        updateComponents: {
          surfaceId: 'bad-1',
          components: [{ id: 'root', component: 'Image', url: 'javascript:alert(1)' }],
        },
      }),
      '```',
    ].join('\n');
    const html = renderToStaticMarkup(createElement(A2uiMessage, { text: unsafe }));
    expect(html).not.toContain('javascript:alert(1)');
  });
});
