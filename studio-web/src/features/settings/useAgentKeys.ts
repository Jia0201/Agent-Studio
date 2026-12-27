import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { Actor } from '@/shared/api/client';
import { defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { keyOptions, listKeys, type KeyFilter } from './agentKeys';

const fresh = {retry: false, gcTime: 0, staleTime: 0, refetchOnWindowFocus: false} as const;
const initial = {search: '', status: '' as KeyFilter, page: 1, pageSize: defaultPageSize};

function useDirectory() {
  const [query, setQuery] = useState(initial);
  const [search, setSearch] = useState('');
  useEffect(() => {
    if (search.trim() === query.search) return;
    const timer = setTimeout(() => setQuery(old => ({...old, search: search.trim(), page: 1})), 200);
    return () => clearTimeout(timer);
  }, [search, query.search]);
  return {
    query, search, setSearch, searching: query.search !== search.trim(),
    setFilter: (status: KeyFilter) => setQuery(old => ({...old, page: 1, status})),
    reset: () => {setSearch(''); setQuery(old => ({...initial, pageSize: old.pageSize}));},
    pagination: {
      page: query.page, pageSize: query.pageSize,
      onPage: (page: number) => setQuery(old => ({...old, page})),
      onPageSize: (pageSize: number) => setQuery(old => ({...old, pageSize, page: 1})),
    },
  };
}

function useLastPage(total: number | undefined, directory: ReturnType<typeof useDirectory>) {
  const {page, pageSize, onPage} = directory.pagination;
  useEffect(() => {
    if (total === undefined) return;
    const last = Math.max(1, Math.ceil(total / pageSize));
    if (page > last) onPage(last);
  }, [total, page, pageSize, onPage]);
}

export function useAgentKeys(workspaceId?: string) {
  const client = useQueryClient();
  const actor = client.getQueryData<Actor>(['actor']);
  const scope = ['agent-api-keys', actor?.userId, workspaceId ?? actor?.workspaceId];
  const list = [...scope, 'list'];
  const directory = useDirectory();
  const picker = useDirectory();
  const keys = useQuery({queryKey: [...list, directory.query],
    queryFn: ({signal}) => listKeys(directory.query, signal), ...fresh});
  const options = useQuery({queryKey: [...scope, 'options', picker.query],
    queryFn: ({signal}) => keyOptions(picker.query, signal), ...fresh});
  useLastPage(keys.data?.total, directory);
  useLastPage(options.data?.total, picker);
  const busy = keys.isFetching || options.isFetching;
  const refresh = () => Promise.all([keys.refetch(), options.refetch()]);

  function accept(created: boolean) {
    void client.cancelQueries({queryKey: list});
    if (created) directory.reset();
    const {page, status, search} = directory.query;
    if (!created || (page === 1 && !status && !search)) void client.invalidateQueries({queryKey: list});
  }

  return {keys, options, busy, refresh, accept, directory, picker};
}
export type KeyPicker = ReturnType<typeof useAgentKeys>['picker'];
