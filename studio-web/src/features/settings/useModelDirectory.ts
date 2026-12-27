import { useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { useResourceLocation } from '@/features/resources/lib/useResourceLocation';
import { api, type Actor, type Deployment } from '@/shared/api/client';

export const modelFilters = [
  { id: '', label: '全部' },
  { id: 'chat', label: '语言' },
  { id: 'image', label: '图像' },
  { id: 'image-edit', label: '图像编辑' },
  { id: 'video', label: '视频' },
  { id: 'tts', label: '语音' },
  { id: 'embedding', label: 'Embedding' },
  { id: 'rerank', label: 'Rerank' },
  { id: 'decision', label: '决策' },
] as const;

type Capability = typeof modelFilters[number]['id'];
type ModelPage = { items: Deployment[]; total: number; page: number; pageSize: number };

export function useModelDirectory(actor: Actor) {
  const { query, change, page, pageSize, search } = useResourceLocation();
  const capability = modelFilters.find(item => item.id === query.get('capability'))?.id ?? '';
  const [input, setInput] = useState(search);
  useEffect(() => setInput(search), [search]);
  useEffect(() => {
    if (input.trim() === search) return;
    const timer = setTimeout(() => change({ search: input.trim(), page: null }, true), 250);
    return () => clearTimeout(timer);
  }, [input, search, change]);

  const list = useQuery({
    queryKey: ['deployments', 'directory', actor.userId, actor.workspaceId, { page, pageSize, search, capability }],
    queryFn: async ({ signal }) => {
      const params = new URLSearchParams({ page: String(page), pageSize: String(pageSize), search, capability });
      const result = await api<ModelPage>('/deployments?' + params, { signal });
      if (result?.page !== page || result.pageSize !== pageSize ||
          !Number.isSafeInteger(result.total) || result.total < 0 ||
          !Array.isArray(result.items) || result.items.length > pageSize) {
        throw new Error('模型分页信息无效，请刷新后重试。');
      }
      return result;
    },
    retry: false,
  });
  const total = list.data?.total;
  const lastPage = total === undefined ? page : Math.max(1, Math.ceil(total / pageSize));
  useEffect(() => {
    if (page > lastPage) change({ page: String(lastPage) }, true);
  }, [page, lastPage, change]);

  return {
    input, setInput, search, capability, page, pageSize, list, correctingPage: page > lastPage,
    setCapability: (value: Capability) => change({ capability: value, page: null, search: input.trim() }),
    onPage: (value: number) => change({ page: String(value) }),
    onPageSize: (size: number) => change({ pageSize: String(size), page: null, search: input.trim() }),
    clear: () => {
      setInput('');
      change({ search: null, capability: null, page: null });
    },
  };
}
