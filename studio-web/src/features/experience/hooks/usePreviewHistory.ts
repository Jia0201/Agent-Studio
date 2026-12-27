import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { ExperiencePreviewSessionPage } from '@agent-studio/contracts/experience-applications';
import { ApiError, errorText } from '@/shared/api/client';
import { defaultPageSize } from '@/shared/lib/pagination';
import { directoryScope } from '../api/directory';
import { previewSessions } from '../api/experienceApi';

export type PreviewHistory = ExperiencePreviewSessionPage & {
  loading: boolean;
  denied?: boolean;
  error?: string;
  retry: () => void;
  onPage: (page: number) => void;
  onPageSize: (pageSize: number) => void;
};

export function usePreviewHistory(id: string, enabled: boolean, pending: boolean, open = true) {
  const client = useQueryClient();
  const key = ['experience-preview-sessions', ...directoryScope(client), id];
  const scope = JSON.stringify(key);
  const [position, setPosition] = useState({ scope, page: 1, pageSize: defaultPageSize });
  const { page, pageSize } = position.scope === scope ? position : { page: 1, pageSize: defaultPageSize };
  const query = useQuery({
    queryKey: [...key, page, pageSize],
    queryFn: ({ signal }) => previewSessions(id, { page, pageSize }, signal),
    enabled: Boolean(id) && enabled && open,
    refetchOnWindowFocus: false,
    retry: false,
    staleTime: 30000,
  });
  const total = query.data?.total;
  useEffect(() => {
    if (total === undefined) return;
    const last = Math.max(1, Math.ceil(total / pageSize));
    if (page > last) setPosition({ scope, page: last, pageSize });
  }, [scope, page, pageSize, total]);

  const history: PreviewHistory = {
    page, pageSize, items: query.data?.items ?? [], total: total ?? 0,
    loading: pending || query.isFetching,
    denied: (!pending && !enabled) || (query.error instanceof ApiError && query.error.status === 403),
    error: query.error ? errorText(query.error) : undefined,
    retry: () => void query.refetch(),
    onPage: next => setPosition({ scope, page: next, pageSize }),
    onPageSize: size => setPosition({ scope, page: 1, pageSize: size }),
  };
  const refreshHistory = (sessionId: string) => {
    if (history.items.some(item => item.sessionId === sessionId)) return;
    if (page !== 1) history.onPage(1);
    void client.invalidateQueries({ queryKey: key, refetchType: page === 1 ? 'active' : 'none' });
  };
  return { history, refreshHistory };
}
