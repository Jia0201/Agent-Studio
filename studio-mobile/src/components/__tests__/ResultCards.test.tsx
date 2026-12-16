import { describe, it, expect } from 'vitest';
import { renderToStaticMarkup } from 'react-dom/server';
import { RunReply } from '../ResultCards';
import { A2UI_DEMO_PRESETS } from '@agent-studio/contracts/a2ui';

describe('consumer A2UI dynamic card presentation', () => {
  it('renders plain Markdown safely when A2UI is not used and escapes hostile HTML', () => {
    const html = renderToStaticMarkup(
      <RunReply text={'订单金额 0，状态 false。<script>alert(1)</script>'} />
    );
    expect(html).toContain('0');
    expect(html).toContain('false');
    expect(html).not.toContain('<script>');
  });

  it('renders mixed Markdown and official @a2ui/react dynamic surface', () => {
    const reply = `已查到订单详情：\n\n\`\`\`a2ui\n${A2UI_DEMO_PRESETS[0].jsonl}\n\`\`\``;
    const html = renderToStaticMarkup(<RunReply text={reply} />);
    expect(html).toContain('已查到订单详情');
    expect(html).toContain('data-a2ui-surfaces="1"');
    expect(html).toContain('data-surface-id="order-card"');
  });
});
