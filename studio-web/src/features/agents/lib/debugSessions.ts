import { api } from '@/shared/api/client';

export type DebugSession = {
  agentId?: string;
  sessionId: string;
  title: string;
  createdAt: string;
  updatedAt: string;
  lastRunId: string | null;
  traceId: string | null;
  canDelete: boolean;
  deleteBlockedReason?: 'SESSION_ACTIVE' | 'SESSION_STATE_UNKNOWN';
};

export type SessionPage = { items: DebugSession[]; page: number; pageSize: number; total: number };
const PAGE_SIZE = 10;
const path = (applicationId: string) => '/agent-applications/' + encodeURIComponent(applicationId) + '/sessions';

export async function listDebugSessions(applicationId: string | undefined, page: number, signal: AbortSignal, deploymentId?: string | null) {
  const endpoint = applicationId === undefined ? '/agent-debug/sessions' : path(applicationId);
  const params = new URLSearchParams({ page: String(page), pageSize: String(PAGE_SIZE) });
  if (deploymentId) params.set('deploymentId', deploymentId);
  const result = await api<SessionPage>(endpoint + '?' + params,
    { signal, cache: 'no-store' });
  if (result?.page !== page || result.pageSize !== PAGE_SIZE || !Number.isSafeInteger(result.total)
    || result.total < 0 || !Array.isArray(result.items) || result.items.length > PAGE_SIZE) {
    throw new Error('会话分页信息无效');
  }
  const ids = new Set<string>();
  for (const item of result.items) {
    if (!item || typeof item.sessionId !== 'string' || !item.sessionId || ids.has(item.sessionId)
      || typeof item.title !== 'string' || typeof item.updatedAt !== 'string' || !Number.isFinite(Date.parse(item.updatedAt))
      || !(item.lastRunId === null || (typeof item.lastRunId === 'string' && item.lastRunId))) {
      throw new Error('会话记录无效');
    }
    ids.add(item.sessionId);
  }
  return result;
}

export async function deleteDebugSession(applicationId: string, sessionId: string, deploymentId?: string | null) {
  const scope = deploymentId ? '?deploymentId=' + encodeURIComponent(deploymentId) : '';
  const result = await api<{deleted: boolean; sessionId: string}>(path(applicationId) + '/' + encodeURIComponent(sessionId) + scope,
    { method: 'DELETE' });
  if (result?.deleted !== true || result.sessionId !== sessionId) throw new Error('无法确认删除结果');
}
