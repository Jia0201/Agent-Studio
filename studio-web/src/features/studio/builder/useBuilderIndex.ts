import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, type Actor } from '@/shared/api/client';
import { a2uiCardsQueryKey, fetchPublishedA2uiCards } from '@/shared/api/a2uiApi';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { defaultPageSize } from '@/shared/lib/pagination';
import { sessionsPath, type SessionIndex } from './session';

export function useBuilderCards(enabled: boolean) {
  const client = useQueryClient();
  return useQuery({
    enabled,
    queryKey: [...a2uiCardsQueryKey, 'published', ...workbenchScope(client)],
    queryFn: fetchPublishedA2uiCards,
    staleTime: 30_000,
    retry: false,
  });
}

export function useBuilderIndex(active: boolean, actor?: Actor) {
  return useQuery({
    queryKey: ['agent-builder', 'sessions', actor?.userId, actor?.workspaceId, 1, defaultPageSize],
    queryFn: ({ signal }) => api<SessionIndex>(sessionsPath + '?includeHistory=false', { signal }),
    enabled: active,
    retry: false,
    staleTime: 0,
  });
}
