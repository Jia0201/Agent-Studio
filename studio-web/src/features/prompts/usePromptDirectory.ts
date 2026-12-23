import { useCallback, useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { api } from '@/shared/api/client';
import type { PromptTemplate } from '@/shared/lib/promptTypes';
import { defaultPageSize } from '@/shared/lib/pagination';

type Filters = {
  search: string;
  category: string;
  operation: string;
  sort?: string;
  enabled?: boolean;
};

export function usePromptDirectory({ search, category, operation, sort, enabled = true }: Filters) {
  const [pageSize, setPageSize] = useState(defaultPageSize);
  const [cursors, setCursors] = useState(['']);
  const resetPage = useCallback(() => setCursors(current => current.length === 1 ? current : ['']), []);
  const cursor = cursors.at(-1) ?? '';
  const query = useQuery({
    queryKey: ['prompt-templates', search, category, operation, sort, cursor, pageSize],
    enabled,
    queryFn: ({ signal }) => {
      const params = new URLSearchParams({ search, category, cursor, limit: String(pageSize) });
      if (operation) params.set('operation', operation);
      if (sort) params.set('sort', sort);
      return api<{ items: PromptTemplate[]; nextCursor: string | null }>('/prompt-templates?' + params, { signal });
    },
  });

  // After deleting the last item on a page, return to the previous valid cursor.
  useEffect(() => {
    if (enabled && !query.isFetching && cursor && query.data?.items.length === 0 && !query.data.nextCursor) {
      setCursors(current => current.slice(0, -1));
    }
  }, [enabled, cursor, query.data, query.isFetching]);

  const nextCursor = query.data?.nextCursor;
  const pagination = {
    label: '提示词',
    page: cursors.length,
    pageSize,
    hasNext: !!nextCursor,
    loading: query.isFetching,
    onPage(next: number) {
      if (next < cursors.length) setCursors(cursors.slice(0, -1));
      else if (nextCursor) setCursors([...cursors, nextCursor]);
    },
    onPageSize(size: number) {
      setPageSize(size);
      resetPage();
    },
  };
  return { query, pagination, resetPage };
}
