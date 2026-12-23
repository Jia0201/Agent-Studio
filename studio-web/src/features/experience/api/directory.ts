import type { QueryClient } from '@tanstack/react-query';
import { api, type Actor } from '@/shared/api/client';

export function directoryScope(client: QueryClient) {
  const actor = client.getQueryData<Actor>(['actor']);
  return [actor?.userId, actor?.workspaceId] as const;
}

export type DirectoryParams = {
  search: string;
  status: string;
  page: number;
  pageSize: number;
};

export async function readDirectory<T extends { items: unknown[]; total: number; page: number; pageSize: number }>(
  path: string, { search, status, page, pageSize }: DirectoryParams, signal: AbortSignal
) {
  const query = new URLSearchParams({ search, status, page: String(page), pageSize: String(pageSize) });
  const result = await api<T>(path + (path.includes('?') ? '&' : '?') + query, { signal });
  if (!result || result.page !== page || result.pageSize !== pageSize ||
      !Number.isSafeInteger(result.total) || result.total < 0 ||
      !Array.isArray(result.items) || result.items.length > pageSize) {
    throw new Error('列表分页信息无效，请刷新后重试。');
  }
  return result;
}
