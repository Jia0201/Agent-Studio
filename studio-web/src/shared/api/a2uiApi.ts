import { api } from './client';
import { clientUuid } from '@/shared/lib/uuid';
import type {
  A2uiCardGuide,
  A2uiCardGuideRecord,
  A2uiGenerateCardRequest,
  A2uiWorkspaceSettings,
  A2uiWorkspaceSettingsRecord,
} from '@agent-studio/contracts/a2ui';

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

export function fetchA2uiCards() {
  return api<{ items: A2uiCardGuideRecord[] }>('/studio/a2ui/cards');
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

export function generateA2uiCard(request: A2uiGenerateCardRequest) {
  return api<{
    a2uiJsonl: string;
    rawText: string;
    allowedComponents: string[];
  }>('/studio/a2ui/cards/generate', {
    method: 'POST',
    headers: { 'Idempotency-Key': clientUuid() },
    body: JSON.stringify(request),
  });
}
