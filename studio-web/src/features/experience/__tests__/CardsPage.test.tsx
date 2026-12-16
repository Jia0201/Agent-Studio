import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';
import { CardsPage } from '../CardsPage';
import { a2uiCardsQueryKey, a2uiSettingsQueryKey } from '@/shared/api/a2uiApi';
import {
  A2UI_DEMO_PRESETS,
  DEFAULT_A2UI_WORKSPACE_SETTINGS,
} from '@agent-studio/contracts/a2ui';

describe('CardsPage (Direction B: A2UI guides, theme & whitelist center)', () => {
  it('renders saved business card guides with workspace theme and management tabs', () => {
    const client = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    const preset = A2UI_DEMO_PRESETS[0];
    client.setQueryData(a2uiSettingsQueryKey, {
      revision: 2,
      settings: {
        ...DEFAULT_A2UI_WORKSPACE_SETTINGS,
        primaryColor: '#059669',
        allowedComponents: ['Card', 'Column', 'Row', 'Text', 'Button'],
      },
      updatedAt: '2026-12-15T12:00:00Z',
    });
    client.setQueryData(a2uiCardsQueryKey, {
      items: [
        {
          id: '11111111-1111-4111-8111-111111111111',
          revision: 3,
          versionId: '22222222-2222-4222-8222-222222222222',
          document: {
            name: preset.title,
            category: preset.category,
            description: preset.description,
            sampleData: preset.sampleData,
            a2uiJsonl: preset.jsonl,
          },
          createdAt: '2026-12-15T11:00:00Z',
          updatedAt: '2026-12-15T12:00:00Z',
        },
      ],
    });

    const html = renderToStaticMarkup(
      createElement(
        QueryClientProvider,
        { client },
        createElement(CardsPage, { deployments: [], onHref: vi.fn() })
      )
    );

    expect(html).toContain('业务卡片范例');
    expect(html).toContain('主题与组件白名单');
    expect(html).toContain('关联智能体');
    expect(html).toContain('5/18');
    expect(html).toContain('订单详情动态卡片');
    expect(html).toContain('data-surface-id="order-card"');
    expect(html).toContain('--a2ui-color-primary:#059669');
  });
});
