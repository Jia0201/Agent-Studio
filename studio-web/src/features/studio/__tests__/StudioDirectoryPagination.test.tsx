// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { StudioGallery } from '../StudioDirectory';
import { TemplatesPage } from '../TemplatesPage';

it.each([
  { key: 'studio-gallery', label: 'Agent 广场', Page: StudioGallery },
  { key: 'studio-templates', label: '应用模板', Page: TemplatesPage },
])('$label 默认十二项，分页在滚动区外，筛选从第一页开始', async ({ key, label, Page }) => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  const client = new QueryClient({defaultOptions: {queries: {staleTime: Infinity}}});
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const items = Array.from({ length: 13 }, (_, i) => {
    const id = String(i), name = '条目' + id;
    return key === 'studio-gallery'
      ? { id, name, goal: '', memberCount: 1 }
      : { id, revision: 1, document: { name, category: 'general', description: '', definition: { members: [] } } };
  });
  client.setQueryData([key], { items, nextCursor: null });
  try {
    await act(async () => root.render(<QueryClientProvider client={client}>
      <Page onHref={vi.fn()}/>
    </QueryClientProvider>));
    const cards = () => host.querySelectorAll('.studio-app-card');
    const pager = () => host.querySelector('.studio-directory-scroll + .directory-pagination');
    expect(cards()).toHaveLength(12);
    expect(pager()?.textContent).toContain('1 / 2');
    await act(async () => pager()!.querySelector<HTMLButtonElement>(`[aria-label="${label}下一页"]`)!.click());
    expect(cards()).toHaveLength(1);
    expect(cards()[0].textContent).toContain('条目12');
    const input = host.querySelector<HTMLInputElement>('.studio-search-field input')!;
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, '条目0');
      input.dispatchEvent(new Event('input', {bubbles: true}));
    });
    expect(cards()).toHaveLength(1);
    expect(cards()[0].textContent).toContain('条目0');
    expect(pager()?.textContent).toContain('1 / 1');
  } finally {
    await act(async () => root.unmount());
    host.remove();
    client.clear();
    vi.unstubAllGlobals();
  }
});
