import type { StudioContexts, StudioMe } from '@/features/studio/contracts';
import { settingsApi } from './settingsApi';

export async function readAccess(signal: AbortSignal) {
  const {platformAdmin, currentWorkspaceId} = await settingsApi<StudioContexts>('/me/contexts', {signal});
  if (typeof platformAdmin !== 'boolean' || typeof currentWorkspaceId !== 'string' || !currentWorkspaceId.trim()) {
    throw new Error('无法确认当前工作空间的权限。');
  }
  return {platformAdmin, currentWorkspaceId};
}

export async function readProfile(userId: string, workspaceId: string, signal: AbortSignal): Promise<StudioMe> {
  const profile = await settingsApi<StudioMe>('/me', {signal});
  const {id, displayName, phone, avatar, role, workspace} = profile;
  if (id !== userId || workspace?.id !== workspaceId || typeof workspace.name !== 'string'
      || typeof displayName !== 'string' || typeof phone !== 'string' || typeof role !== 'string'
      || (avatar !== null && (!avatar || typeof avatar.id !== 'string'
        || !/^[\w-]+$/.test(avatar.id) || avatar.url !== '/api/me/avatar?v=' + avatar.id))) {
    throw new Error('无法确认当前账号的资料。');
  }
  return {id, displayName, phone, role, workspace: {id: workspace.id, name: workspace.name},
    avatar: avatar && {id: avatar.id, url: avatar.url}};
}
