import { api } from '@/shared/api/client';
import { defaultPageSize } from '@/shared/lib/pagination';

export const builderAgentId = 'studio-internal-builder-v2';
const builderReadOnly = 'BUILDER_SESSION_READ_ONLY';

export type DebugSession = {
  agentId?: string;
  sessionId: string;
  title: string;
  createdAt: string;
  updatedAt: string;
  lastRunId: string | null;
  traceId: string | null;
  summaryPending?: boolean;
  canDelete: boolean;
  deleteBlockedReason?: 'SESSION_ACTIVE' | 'SESSION_STATE_UNKNOWN' | typeof builderReadOnly;
};

export type SessionPage = { items: DebugSession[]; page: number; pageSize: number; total: number };
const path = (applicationId: string) => '/agent-applications/' + encodeURIComponent(applicationId) + '/sessions';
const sessionPath = (applicationId: string, sessionId: string, deploymentId?: string | null) =>
  path(applicationId) + '/' + encodeURIComponent(sessionId)
    + (deploymentId ? '?deploymentId=' + encodeURIComponent(deploymentId) : '');

function validBuilderSummary(item: DebugSession) {
  if (item.agentId !== builderAgentId) return item.deleteBlockedReason !== builderReadOnly;
  // Older receipts lacked a reason. They may only be read when deletion was explicitly disabled.
  return item.canDelete === false &&
    (item.deleteBlockedReason === undefined || item.deleteBlockedReason === builderReadOnly) &&
    item.title.length > 0 && Array.from(item.title).length <= 60;
}

function validateSession(item: DebugSession) {
  if (!item || typeof item.sessionId !== 'string' || !item.sessionId
    || typeof item.title !== 'string' || !validBuilderSummary(item)
    || !Number.isFinite(Date.parse(item.createdAt))
    || typeof item.updatedAt !== 'string' || !Number.isFinite(Date.parse(item.updatedAt))
    || (item.summaryPending !== undefined && typeof item.summaryPending !== 'boolean')
    || !(item.lastRunId === null || (typeof item.lastRunId === 'string' && item.lastRunId))) {
    throw new Error('会话记录无效');
  }
}

export async function listDebugSessions(
  applicationId: string | undefined, page: number, signal: AbortSignal, deploymentId?: string | null,
  pageSize: number = defaultPageSize,
) {
  const endpoint = applicationId === undefined ? '/agent-debug/sessions' : path(applicationId);
  const params = new URLSearchParams({ page: String(page), pageSize: String(pageSize) });
  if (deploymentId) params.set('deploymentId', deploymentId);
  const result = await api<SessionPage>(endpoint + '?' + params,
    { signal, cache: 'no-store' });
  if (result?.page !== page || result.pageSize !== pageSize || !Number.isSafeInteger(result.total)
    || result.total < 0 || !Array.isArray(result.items) || result.items.length > pageSize) {
    throw new Error('会话分页信息无效');
  }
  const ids = new Set<string>();
  for (const item of result.items) {
    validateSession(item);
    if (ids.has(item.sessionId)) throw new Error('会话记录重复');
    ids.add(item.sessionId);
  }
  return result;
}

export async function readDebugSession(applicationId: string, sessionId: string, signal: AbortSignal, deploymentId?: string | null) {
  const item = await api<DebugSession>(sessionPath(applicationId, sessionId, deploymentId),
    { signal, cache: 'no-store' });
  validateSession(item);
  if (item.sessionId !== sessionId || (item.agentId !== undefined && item.agentId !== applicationId)
    || typeof item.canDelete !== 'boolean') throw new Error('未能核实会话信息');
  return item;
}

export async function deleteDebugSession(applicationId: string, sessionId: string, deploymentId?: string | null) {
  const result = await api<{deleted: boolean; sessionId: string}>(sessionPath(applicationId, sessionId, deploymentId),
    { method: 'DELETE' });
  if (result?.deleted !== true || result.sessionId !== sessionId) throw new Error('无法确认删除结果');
}
