import { useEffect, useState, useSyncExternalStore } from 'react';
import { useQuery } from '@tanstack/react-query';
import type { AgentApplicationPage } from '@agent-studio/contracts/legacy/agent/applications';
import { commitStudioLocation, currentPathname, currentSearchParams, subscribeLocationChange } from '@/router';
import { api, type Actor } from '@/shared/api/client';
import { readDirectoryPage, normalizeDirectoryPage } from '@/shared/lib/pagination';
import { connectionKey, listConnections } from '../lib/externalConnections';

const readSearch = () => window.location.search;
const directoryKeys = ['page', 'pageSize', 'search', 'source', 'status', 'sort'];

// Carry directory state through the editor without carrying a run or session back to the list.
export function applicationDirectoryParams() {
  const params = normalizeDirectoryPage(currentSearchParams());
  const result = new URLSearchParams();
  for (const key of directoryKeys) {
    const value = params.get(key);
    if (value) result.set(key, value);
  }
  return result;
}

type Navigate = (params: URLSearchParams) => void;
function changeLocation(changes: Record<string, string | number | null>, navigate?: Navigate) {
  const params = normalizeDirectoryPage(currentSearchParams());
  for (const [key, value] of Object.entries(changes)) {
    if (value === null || value === '') params.delete(key);
    else params.set(key, String(value));
  }
  if (navigate) navigate(params);
  else commitStudioLocation(currentPathname() + (params.size ? '?' + params : ''), true);
}

export function useApplicationDirectory(active: boolean, actor: Actor | undefined, navigate: Navigate) {
  const params = new URLSearchParams(useSyncExternalStore(subscribeLocationChange, readSearch, () => ''));
  const { page, pageSize } = readDirectoryPage(params);
  const rawSource = params.get('source');
  const source = rawSource === 'platform' || rawSource === 'external' ? rawSource : 'all';
  const rawStatus = params.get('status');
  const status = rawStatus === 'pending_publish' || rawStatus === 'published' || rawStatus === 'archived'
    ? rawStatus : 'all';
  const sort = params.get('sort') === 'name' ? 'name' : 'updated';
  const search = (params.get('search') ?? '').slice(0, 120).trim();
  const [input, setInput] = useState(search);
  useEffect(() => setInput(search), [search]);
  useEffect(() => {
    if (!active || input.trim() === search) return;
    const timer = setTimeout(() => changeLocation({search:input.trim(), page:null}), 300);
    return () => clearTimeout(timer);
  }, [input, search, active]);

  const external = source === 'external';
  const scope = external ? connectionKey(actor) : ['agent-applications', actor?.userId, actor?.workspaceId];
  const result = useQuery({
    queryKey: [...scope, {page, pageSize, search, source, status, sort}],
    enabled: active && !!actor,
    retry: false,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    gcTime: 0,
    queryFn: async ({signal}) => {
      // Private connections are drafts only. Never probe a connection from the directory.
      if (external && status !== 'all' && status !== 'pending_publish') return {items: [], total: 0};
      const request = new URLSearchParams({page:String(page), pageSize:String(pageSize), sort});
      if (search) request.set('search', search);
      if (source === 'platform') request.set('source', 'native');
      if (!external && status !== 'all') request.set('status', status);
      const data = external
        ? await listConnections(request, signal)
        : await api<AgentApplicationPage>('/agent-applications?' + request, {signal});
      if (data.page !== page || data.pageSize !== pageSize || !Number.isSafeInteger(data.total) ||
          data.total < 0 || !Array.isArray(data.items) || data.items.length > pageSize) {
        throw new Error('分页数据不完整，请重新加载。');
      }
      return data;
    },
  });
  const total = result.data?.total;
  const last = Math.max(1, Math.ceil((total ?? 0) / pageSize));
  const outOfRange = result.isSuccess && page > last;
  useEffect(() => {
    if (active && outOfRange) changeLocation({page:last});
  }, [active, outOfRange, last, page]);

  const filter = (key: string, value: string | number | null) =>
    changeLocation({[key]: value, page:null, search:input.trim()}, navigate);
  return {
    page, pageSize, source, status, sort, search, input, setInput,
    items: result.data?.items ?? [], total: total ?? 0, loading: result.isPending || outOfRange,
    error: result.error, retry: result.refetch,
    onPage: (value: number) => changeLocation({page:value}, navigate),
    onPageSize: (size: number) => filter('pageSize', size),
    setSource: (value: string) => filter('source', value === 'all' ? null : value),
    setStatus: (value: string) => filter('status', value === 'all' ? null : value),
    setSort: (value: string) => filter('sort', value === 'updated' ? null : value),
    clear: () => {
      setInput('');
      changeLocation({page:null, source:null, status:null, search:null}, navigate);
    },
  };
}
