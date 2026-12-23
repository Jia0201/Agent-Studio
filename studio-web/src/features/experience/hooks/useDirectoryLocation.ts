import { useCallback, useEffect, useState, useSyncExternalStore } from 'react';
import { commitStudioLocation, currentSearchParams, studioHref, subscribeLocationChange } from '@/router';
import { readDirectoryPage, normalizeDirectoryPage } from '@/shared/lib/pagination';

const readSearch = () => window.location.search;
const emptySearch = () => '';

/** Share URL state between a directory and its detail, including browser history. */
export function useDirectoryLocation(id: 'P17' | 'P18', onHref: (href: string) => void) {
  const query = new URLSearchParams(useSyncExternalStore(subscribeLocationChange, readSearch, emptySearch));
  const { page, pageSize } = readDirectoryPage(query);
  const rawStatus = query.get('status');
  const status = rawStatus === 'published' || rawStatus === 'draft' || (id === 'P17' && rawStatus === 'offline')
    ? rawStatus : 'all';
  const search = (query.get('search') ?? '').slice(0, 120).trim();
  const [input, setInput] = useState(search);
  const navigate = useCallback((changes: Record<string, string | null>, replace = false) => {
    const next = normalizeDirectoryPage(currentSearchParams());
    for (const [key, value] of Object.entries(changes)) {
      if (value === null || value === '') next.delete(key);
      else next.set(key, value);
    }
    const href = studioHref(id, next);
    if (replace) commitStudioLocation(href, true);
    else onHref(href);
  }, [id, onHref]);

  useEffect(() => setInput(search), [search]);
  const inList = !query.get('home') && !query.get('experience') && query.get('tab') !== 'templates';
  useEffect(() => {
    if (!inList || input.trim() === search) return;
    const timer = setTimeout(() => navigate({ search: input.trim(), page: null }, true), 300);
    return () => clearTimeout(timer);
  }, [inList, input, search, navigate]);

  return {
    query, navigate, search, input, setInput, page, pageSize, status,
    onPage: (value: number) => navigate({ page: String(value) }),
    onPageSize: (size: number) => navigate({ pageSize: String(size), page: null, search: input.trim() }),
    onStatus: (value: string) => navigate({ status: value === 'all' ? null : value, page: null, search: input.trim() }),
    clearFilters: () => {
      setInput('');
      navigate({ search: null, status: null, page: null });
    },
  } as const;
}

export function usePageBounds(
  { page, pageSize, navigate }: ReturnType<typeof useDirectoryLocation>,
  total: number | undefined
) {
  useEffect(() => {
    if (total === undefined) return;
    const last = Math.max(1, Math.ceil(total / pageSize));
    if (page > last) navigate({ page: String(last) }, true);
  }, [page, pageSize, total, navigate]);
}
