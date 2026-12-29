import { api } from './client';
import { clientUuid } from '@/shared/lib/uuid';
import type {
  A2uiCardGuide,
  A2uiCardGuideRecord, A2uiCardListParams, A2uiCardPage,
  A2uiGenerateCardRequest,
  A2uiWorkspaceSettings,
  A2uiWorkspaceSettingsRecord,
} from '@agent-studio/contracts/a2ui';
import type { BuilderAgentStep } from '@agent-studio/contracts/skill-workspace';

export const a2uiSettingsQueryKey = ['studio-a2ui', 'settings'] as const;
export const a2uiCardsQueryKey = ['studio-a2ui', 'cards'] as const;

export function fetchA2uiSettings() {
  return api<A2uiWorkspaceSettingsRecord>('/studio/a2ui/settings');
}

export function saveA2uiSettings(
  settings: A2uiWorkspaceSettings,
  revision?: number
) {
  return api<A2uiWorkspaceSettingsRecord>('/studio/a2ui/settings', {
    method: 'PUT',
    headers: {
      'Idempotency-Key': clientUuid(),
      ...(revision && revision > 0 ? { 'If-Match': String(revision) } : {}),
    },
    body: JSON.stringify(settings),
  });
}

export async function fetchA2uiCards(params: A2uiCardListParams, signal?: AbortSignal) {
  const query = new URLSearchParams({ page: String(params.page), pageSize: String(params.pageSize) });
  if (params.search) query.set('search', params.search);
  if (params.category !== 'all') query.set('category', params.category);
  if (params.status !== 'all') query.set('status', params.status);
  const result = await api<A2uiCardPage>(`/studio/a2ui/cards?${query}`, { signal });
  if (result?.page !== params.page || result.pageSize !== params.pageSize ||
      !Number.isSafeInteger(result.total) || result.total < 0 ||
      !Array.isArray(result.items) || result.items.length > params.pageSize) {
    throw new Error('卡片分页信息无效，请重新加载。');
  }
  return result;
}

export function fetchPublishedA2uiCards() {
  return api<{ items: A2uiCardGuideRecord[] }>('/studio/a2ui/cards?publishedOnly=true');
}

export function fetchA2uiCard(id: string) {
  return api<A2uiCardGuideRecord>(`/studio/a2ui/cards/${encodeURIComponent(id)}`);
}

export function publishA2uiCard(id: string, revision: number, requestKey: string) {
  return api<A2uiCardGuideRecord>(`/studio/a2ui/cards/${encodeURIComponent(id)}/publish`, {
    method: 'POST',
    headers: { 'Idempotency-Key': requestKey, 'If-Match': String(revision) },
  });
}

export function createA2uiCard(document: A2uiCardGuide) {
  return api<A2uiCardGuideRecord>('/studio/a2ui/cards', {
    method: 'POST',
    headers: { 'Idempotency-Key': clientUuid() },
    body: JSON.stringify(document),
  });
}

export function updateA2uiCard(
  id: string,
  revision: number,
  document: A2uiCardGuide
) {
  return api<A2uiCardGuideRecord>(`/studio/a2ui/cards/${encodeURIComponent(id)}`, {
    method: 'PATCH',
    headers: {
      'Idempotency-Key': clientUuid(),
      'If-Match': String(revision),
    },
    body: JSON.stringify(document),
  });
}

export function deleteA2uiCard(id: string) {
  return api<{ deleted: boolean; id: string }>(
    `/studio/a2ui/cards/${encodeURIComponent(id)}`,
    { method: 'DELETE' }
  );
}

export type A2uiCardGenerationReceipt = (
  | { reply: string; a2uiJsonl?: never; allowedComponents?: never }
  | { a2uiJsonl: string; allowedComponents: string[]; reply?: never }
) & { agentSteps?: Array<BuilderAgentStep & { tool?: 'load_skill_through_path' }> };

export function readA2uiCardGeneration(requestKey: string, signal: AbortSignal) {
  return api<A2uiCardGenerationReceipt>('/studio/a2ui/cards/generate', {
    method: 'GET',
    headers: { 'Idempotency-Key': requestKey },
    cache: 'no-store',
    signal,
  });
}

export function generateA2uiCard(
  request: A2uiGenerateCardRequest,
  requestKey: string,
  signal: AbortSignal
) {
  return api<A2uiCardGenerationReceipt>('/studio/a2ui/cards/generate', {
    method: 'POST',
    headers: { 'Idempotency-Key': requestKey },
    signal,
    body: JSON.stringify(request),
  });
}
