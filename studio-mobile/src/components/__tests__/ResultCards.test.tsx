import { describe, it, expect } from 'vitest';
import { renderToStaticMarkup } from 'react-dom/server';
import { RunReply } from '../ResultCards';
import { MessageProcessor, NodeResolver, peekValue } from '@a2ui/web_core';
import { basicCatalog } from '@a2ui/web_core/catalogs/basic/v1';
import { A2UI_DEMO_PRESETS, A2UI_MAX_SURFACES, parseA2uiMessages } from '@agent-studio/contracts/a2ui';

describe('consumer A2UI dynamic card presentation', () => {
  it('renders plain Markdown safely when A2UI is not used and escapes hostile HTML', () => {
    const html = renderToStaticMarkup(
      <RunReply text={'订单金额 0，状态 false。<script>alert(1)</script> ![跟踪](https://attacker.example/pixel.png) [查看](https://docs.example/order)'} />
    );
    expect(html).toContain('0');
    expect(html).toContain('false');
    expect(html).not.toContain('<script>');
    expect(html).not.toContain('<img');
    expect(html).not.toContain('attacker.example');
    expect(html).toContain('[图片：跟踪]');
    expect(html).toContain('target="_blank"');
    expect(html).toContain('rel="noopener noreferrer"');
  });

  it('renders mixed Markdown and official @a2ui/react dynamic surface', () => {
    const reply = `已查到订单详情：\n\n\`\`\`a2ui\n${A2UI_DEMO_PRESETS[0].jsonl}\n\`\`\``;
    const html = renderToStaticMarkup(<RunReply text={reply} />);
    expect(html).toContain('已查到订单详情');
    expect(html).toContain('data-a2ui-surfaces="1"');
    expect(html).toContain('data-surface-id="order-card"');
  });

  it('keeps the colors of each preset in multi-surface replies', () => {
    for (let i = 0; i < A2UI_DEMO_PRESETS.length; i += A2UI_MAX_SURFACES) {
      const batch = A2UI_DEMO_PRESETS.slice(i, i + A2UI_MAX_SURFACES);
      const html = renderToStaticMarkup(<RunReply text={batch.map(p => p.jsonl).join('\n')} />);
      expect(html).toContain(`data-a2ui-surfaces="${batch.length}"`);
      for (const preset of batch) {
        const { createSurface } = JSON.parse(preset.jsonl.split('\n')[0]);
        const color = createSurface.metadata.extensions.studioCard.primaryColor ?? '#2563eb';
        const surface = html.split(`data-surface-id="${createSurface.surfaceId}"`)[1]?.split('>')[0];
        expect(surface, preset.id).toContain(`--a2ui-color-primary:${color}`);
      }
    }
  });

  it('limits one reply to the permitted number of surfaces', () => {
    const cards = Array.from({ length: A2UI_MAX_SURFACES + 1 }, (_, i) =>
      A2UI_DEMO_PRESETS[0].jsonl.replaceAll('order-card', `order-${i}`)
    );
    const html = renderToStaticMarkup(<RunReply text={cards.join('\n')} />);
    expect(html).toContain(`data-a2ui-surfaces="${A2UI_MAX_SURFACES}"`);
    expect(html).toContain(`data-surface-id="order-${A2UI_MAX_SURFACES - 1}"`);
    expect(html).not.toContain(`data-surface-id="order-${A2UI_MAX_SURFACES}"`);
  });

  it('falls back for invalid color metadata', () => {
    const invalid = A2UI_DEMO_PRESETS[1].jsonl.replace('#087963', 'url(bad)');
    const fallback = renderToStaticMarkup(<RunReply text={invalid} />);
    expect(fallback).not.toContain('url(bad)');
    expect(fallback).toContain('--a2ui-color-primary:#2563eb');
  });

  it('isolates the custom frame of a published card and rejects arbitrary CSS', () => {
    const original = A2UI_DEMO_PRESETS[0].jsonl;
    const [head, ...messages] = original.split('\n');
    const create = JSON.parse(head);
    const frame = { radius: 26, borderColor: '#005a6d', shadow: 'soft' };
    create.createSurface.metadata.extensions.studioCard.styles = { root: frame, title: { fontWeight: 700 } };
    const render = () => renderToStaticMarkup(<RunReply text={
      [JSON.stringify(create), ...messages, original.replaceAll('order-card', 'other-card')].join('\n')
    } />);
    const html = render();
    expect(html).toContain('--sv-shell-border:#005a6d');
    expect(html).toContain('--sv-shell-radius:26px');
    expect(html.split('data-surface-id="other-card"')[1]).not.toContain('--sv-shell');
    frame.borderColor = 'url(unsafe)';
    const invalid = render();
    expect(invalid).not.toContain('url(unsafe)');
    expect(invalid).not.toContain('--sv-shell');
  });

  it('resolves the old order card and preserves the business id and split weights', () => {
    const text = A2UI_DEMO_PRESETS[0].jsonl.replaceAll('card_body', 'card-body');
    const processor = new MessageProcessor([basicCatalog]);
    try {
      expect(processor.processMessagesWithErrors(parseA2uiMessages(text))).toEqual([]);
      const surface = processor.getSurface('order-card')!;
      const resolver = new NodeResolver(surface);
      try {
        const root = peekValue(resolver.rootNode);
        expect(root?.type).toBe('Card');
        expect(resolver.activeNodeCount).toBe(surface.componentsModel.size);
        expect(surface.componentsModel.get('amount_col')?.properties.weight).toBe(60);
        expect(surface.componentsModel.get('eta_col')?.properties.weight).toBe(40);
        expect(JSON.stringify(root?.toJSON())).toContain('ORD-20261215-8842');
      } finally {
        resolver.dispose();
      }
    } finally {
      processor.dispose();
    }
  });
});
