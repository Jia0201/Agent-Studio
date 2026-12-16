import type { QueryClient } from '@tanstack/react-query';
import { clientUuid } from '@/shared/lib/uuid';
import { api, ApiError, type Actor } from './client';

// The logged-in session supplies identity on the server. This scope is only for client caches.
export function workbenchScope(client: QueryClient) {
  const actor = client.getQueryData<Actor>(['actor']);
  return [actor?.workspaceId, actor?.userId, actor?.role] as const;
}

export function serviceId(value: string) {
  if (!value || !/^[A-Za-z0-9_.:@-]{1,128}$/.test(value) || value === '.' || value === '..') {
    throw new Error('记录标识无效。');
  }
  return encodeURIComponent(value);
}

type EvalWrite = {
  method: 'POST' | 'PUT' | 'PATCH';
  body: string;
  key?: string;
  revision?: number;
};

export function evalFetch<T>(path: string, write?: EvalWrite) {
  return request<T>('eval', path, write);
}

export function obsFetch<T>(path: string) {
  return request<T>('observability', path);
}

async function request<T>(service: 'eval' | 'observability', path: string, write?: EvalWrite) {
  const headers = new Headers();
  if (write) {
    headers.set('Idempotency-Key', write.key || clientUuid());
    if (write.revision !== undefined) headers.set('If-Match', String(write.revision));
  }
  try {
    return await api<T>(`/${service}${path}`, {
      method: write?.method ?? 'GET',
      body: write?.body,
      headers,
      redirect: 'error',
      cache: 'no-store',
    });
  } catch (error) {
    if (write && (!(error instanceof ApiError) || error.code === 'EVALUATION_RESULT_UNKNOWN'
        || (error.status >= 500 && error.status !== 503))) {
      throw new Error('提交结果未知，请先刷新核对记录，避免重复提交。');
    }
    if (error instanceof ApiError) {
      const name = service === 'eval' ? '评测' : '观测';
      if (error.status === 401) throw new Error('登录已过期，请重新登录。');
      if (error.status === 403) throw new Error(`当前账号没有此空间的${name}操作权限。`);
      if (error.status === 503) throw new Error(`${name}服务暂不可用，请联系管理员检查服务配置。`);
      if (error.status === 409) throw new Error('提交内容与已有记录冲突，请刷新后核对。');
    }
    throw error;
  }
}
