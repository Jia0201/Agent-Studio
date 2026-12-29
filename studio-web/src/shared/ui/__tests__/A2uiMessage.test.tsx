// @vitest-environment jsdom
import { act, createElement, StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import { MessageProcessor, NodeResolver, peekValue } from '@a2ui/web_core';
import { basicCatalog } from '@a2ui/web_core/catalogs/basic/v1';
import { A2uiMessage, validateA2uiPreview } from '../A2uiMessage';
import { A2UI_DEMO_PRESETS, parseA2uiMessages } from '@agent-studio/contracts/a2ui';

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

  it('rejects disallowed workspace components and unsafe bound media URLs', () => {
    const [create] = parseA2uiMessages(A2UI_DEMO_PRESETS[0].jsonl);
    const messages = [
      create,
      {
        version: '1.0',
        updateComponents: {
          surfaceId: 'order-card',
          components: [{ id: 'root', component: 'Image', url: { path: '/img' } }],
        },
      },
      {
        version: '1.0',
        updateDataModel: {
          surfaceId: 'order-card',
          path: '/',
          value: { img: '/api/me' },
        },
      },
    ];
    expect(validateA2uiPreview(messages, ['Card', 'Column', 'Row', 'Text'])).toContain('未允许的组件');
    expect(validateA2uiPreview(messages, ['Card', 'Column', 'Row', 'Text', 'Image'])).toContain('不安全的媒体链接');
  });
});

describe('A2UI draft validation', () => {
  it.each(A2UI_DEMO_PRESETS)('resolves every node in $id with the official catalog', ({ jsonl }) => {
    const messages = parseA2uiMessages(jsonl);
    expect(validateA2uiPreview(messages)).toBe('');
    const processor = new MessageProcessor([basicCatalog]);
    try {
      expect(processor.processMessagesWithErrors(messages)).toEqual([]);
      const [surface] = processor.getSurfaces().values();
      const resolver = new NodeResolver(surface);
      try {
        expect(peekValue(resolver.rootNode)?.type).toBe('Card');
        expect(resolver.activeNodeCount).toBe(surface.componentsModel.size);
      } finally {
        resolver.dispose();
      }
    } finally {
      processor.dispose();
    }
  });

  it('rejects a missing root, unknown type, broken child, cycle and invalid field', () => {
    const [create] = parseA2uiMessages(A2UI_DEMO_PRESETS[0].jsonl);
    const messages = (root: object) => [create, {
      version: '1.0', updateComponents: { surfaceId: 'order-card', components: [{ id: 'root', ...root }] },
    }];
    expect(validateA2uiPreview([])).toContain('卡片');
    expect(validateA2uiPreview([create])).toContain('root');
    expect(validateA2uiPreview(messages({ component: 'Unsupported' }))).toContain('组件');
    expect(validateA2uiPreview(messages({ component: 'Card', child: 'missing' }))).toContain('引用');
    expect(validateA2uiPreview(messages({ component: 'Card', child: 'root' }))).toContain('引用');
    expect(validateA2uiPreview(messages({ component: 'Text', text: '示例', variant: 'h2' }))).toContain('属性');
  });

  it('checks the completed graph across multiple component updates', () => {
    const [create] = parseA2uiMessages(A2UI_DEMO_PRESETS[0].jsonl);
    const update = (component: object) => ({
      version: '1.0', updateComponents: { surfaceId: 'order-card', components: [component] },
    });
    expect(validateA2uiPreview([
      create,
      update({ id: 'root', component: 'Card', child: 'later' }),
      update({ id: 'later', component: 'Text', text: '补全' }),
    ])).toBe('');
  });
});

// Lit renders its descendants in nested shadow roots.
function findNested(root: ParentNode, selector: string): HTMLElement[] {
  const matches: HTMLElement[] = [...root.querySelectorAll<HTMLElement>(selector)];
  for (const child of root.querySelectorAll('*')) {
    if (child.shadowRoot) matches.push(...findNested(child.shadowRoot, selector));
  }
  return matches;
}

it('mounts under StrictMode, dispatches bound actions once and recovers after malformed output', async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  // jsdom does not implement adopted stylesheets.
  if (!CSSStyleSheet.prototype.replaceSync) CSSStyleSheet.prototype.replaceSync = () => {};
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const action = vi.fn();
  const render = async (text: string) => {
    await act(async () => root.render(<StrictMode><A2uiMessage text={text} onAction={action} /></StrictMode>));
  };
  try {
    await render(A2UI_DEMO_PRESETS[0].jsonl);
    expect(findNested(host, 'strong').some((el) => el.textContent?.includes('订单'))).toBe(true);
    expect(findNested(host, '.a2ui-text-caption').some((el) => el.textContent?.includes('运输中'))).toBe(true);
    const columns = findNested(host, 'a2ui-basic-column').map((el) => el.style.flexGrow);
    expect(columns).toEqual(expect.arrayContaining(['60', '40']));
    const button = findNested(host, 'button.a2ui-button-primary')[0];
    await act(async () => button.click());
    expect(action).toHaveBeenCalledTimes(1);
    expect(action.mock.calls[0][0]).toMatchObject({ name: 'track_shipment', context: { carrier: 'SF-Express' } });

    await render(A2UI_DEMO_PRESETS[0].jsonl.replace('"card_body"', '"missing"'));
    expect(host.querySelector('[role=alert]')?.textContent).toContain('引用');
    expect(findNested(host, 'button')).toHaveLength(0);

    await render(A2UI_DEMO_PRESETS[1].jsonl);
    expect(host.querySelector<HTMLElement>('.a2ui-surface-host')?.style.getPropertyValue('--a2ui-color-primary')).toBe('#087963');
    const input = findNested(host, 'input[type=text]')[0] as HTMLInputElement;
    await act(async () => {
      input.value = '新备注';
      input.dispatchEvent(new Event('input', { bubbles: true }));
    });
    await render(A2UI_DEMO_PRESETS[1].jsonl);
    await act(async () => findNested(host, 'button.a2ui-button-primary')[0].click());
    expect(action).toHaveBeenCalledTimes(2);
    expect(action.mock.calls[1][0]).toMatchObject({ name: 'submit_refund_approval', context: { comment: '新备注' } });
  } finally {
    await act(async () => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
  }
});

it('styles SDK components by id within each surface while preserving actions', async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  if (!CSSStyleSheet.prototype.replaceSync) CSSStyleSheet.prototype.replaceSync = () => {};
  const host = document.body.appendChild(document.createElement('div'));
  const root = createRoot(host);
  const action = vi.fn();
  const original = A2UI_DEMO_PRESETS[0].jsonl;
  const [head, ...messages] = original.split('\n');
  const create = JSON.parse(head);
  create.createSurface.metadata.extensions.studioCard.styles = {
    root: { background: '#16102c', padding: 18, radius: 31, shadow: 'raised' },
    hero: { background: '#252244', gradientTo: '#282044', angle: 95, gap: 6 },
    meta_row: { gap: 11, borderColor: '#ffaaaa' },
    amount_col: { background: '#ffffcc', padding: 16, radius: 12 },
    amount_val: { color: '#14432b', fontSize: 34, fontWeight: 800, align: 'right' },
    btn_track: { background: '#ffc344', radius: 22, padding: 13 },
  };
  const render = async () => {
    const text = [JSON.stringify(create), ...messages, original.replaceAll('order-card', 'unchanged')].join('\n');
    await act(async () => root.render(<StrictMode><A2uiMessage text={text} onAction={action} /></StrictMode>));
  };
  try {
    await render();
    const [styled, plain] = host.querySelectorAll<HTMLElement>('.studio-card');
    const style = (selector: string) => styled.querySelector<HTMLElement>(selector)!.style;
    expect(plain.querySelector('[data-studio-component-id="root"]')).not.toBeNull();
    expect(plain.querySelector('[data-studio-component-id="hero"]')).not.toBeNull();
    expect(styled.style.getPropertyValue('--sv-shell-radius')).toBe('31px');
    expect(style('.sv-hero').background).toContain('linear-gradient(95deg');
    expect(style('.sv-hero').getPropertyValue('--sv-ink')).toBe('#ffffff');
    expect(style('.a2ui-card').padding).toBe('18px');
    expect(style('a2ui-basic-row').gap).toBe('11px');
    expect(style('a2ui-basic-row > a2ui-basic-column').padding).toBe('16px');
    expect(style('a2ui-basic-row > a2ui-basic-column').flexGrow).toBe('60');
    const amount = styled.querySelector<HTMLElement>('[data-studio-component-id="amount_val"] .a2ui-text')!;
    expect(amount.style.fontSize).toBe('34px');
    expect(amount.style.fontWeight).toBe('800');
    expect(amount.style.textAlign).toBe('right');
    const button = styled.querySelector<HTMLButtonElement>('button.a2ui-button-primary')!;
    expect(button.style.borderRadius).toBe('22px');
    expect(button.style.getPropertyValue('--a2ui-color-on-primary')).toBe('#000000');
    expect(plain.querySelector<HTMLElement>('button.a2ui-button-primary')!.style.borderRadius).toBe('');
    await act(async () => button.click());
    expect(action).toHaveBeenCalledTimes(1);
    expect(action.mock.calls[0][0].name).toBe('track_shipment');

    create.createSurface.metadata.extensions.studioCard.styles.root.background = 'url(unsafe)';
    await render();
    expect(host.innerHTML).not.toContain('url(unsafe)');
    expect(host.querySelector<HTMLElement>('.a2ui-card')!.style.padding).toBe('');

    const [metrics, update, data] = A2UI_DEMO_PRESETS[2].jsonl.split('\n').map(line => JSON.parse(line));
    // Both tabs use Column so Lit may recycle one host for the two component ids.
    update.updateComponents.components.find((item: { id: string }) => item.id === 'kpi_row').component = 'Column';
    metrics.createSurface.metadata.extensions.studioCard.styles = { kpi_row: { padding: 8 }, alerts_col: { gap: 23 } };
    const text = [metrics, update, data].map(msg => JSON.stringify(msg)).join('\n');
    await act(async () => root.render(<StrictMode><A2uiMessage text={text} /></StrictMode>));
    expect(host.querySelector('[data-studio-component-id="alerts_col"]')).toBeNull();
    await act(async () => host.querySelectorAll<HTMLButtonElement>('[role=tab]')[1].click());
    const alerts = host.querySelector<HTMLElement>('[data-studio-component-id="alerts_col"]')!;
    expect(alerts.style.gap).toBe('23px');
    expect(alerts.style.padding).toBe('');
  } finally {
    await act(async () => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
  }
});

it('plots the supplied series and lets keyboard users inspect each time point', async () => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  if (!CSSStyleSheet.prototype.replaceSync) CSSStyleSheet.prototype.replaceSync = () => {};
  const host = document.body.appendChild(document.createElement('div'));
  const root = createRoot(host);
  try {
    const { jsonl } = A2UI_DEMO_PRESETS[2];
    await act(async () => root.render(<StrictMode><A2uiMessage text={jsonl} /></StrictMode>));
    const track = host.querySelector<HTMLInputElement>('.sv-track')!;
    expect(track.max).toBe('11');
    track.value = '2';
    track.dispatchEvent(new Event('input'));
    expect(track.getAttribute('aria-valuetext')).toBe('12/06  ·  200,000');
    const [create, update, data] = jsonl.split('\n').map(line => JSON.parse(line));
    data.updateDataModel.value.studioVisual = { label: '<img src=bad>', value: 0 };
    const simple = [create, update, data].map(x => JSON.stringify(x)).join('\n');
    await act(async () => root.render(<A2uiMessage text={simple} />));
    expect(host.querySelector('.sv-hero img')).toBeNull();
    expect(host.querySelector('.sv-label')?.textContent).toBe('<img src=bad>');
    expect(host.querySelector('.sv-value')?.textContent).toBe('0');
    expect(host.querySelector('.sv-chart')).toBeNull();
  } finally {
    await act(async () => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
  }
});
