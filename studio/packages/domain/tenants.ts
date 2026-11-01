import type { CreateTenant, SetTenantMember, TenantMemberView, TenantScope, TenantSummary, TenantWorkspaceView, WorkspaceContext } from '../contracts/tenants';
import { AppError } from './security';

export type WorkspaceAccessRecord = {
  workspaceId: string; workspaceName: string; workspaceRole: 'admin' | 'member'; tenantId: string | null;
  tenantName: string | null; tenantEnabled: boolean | null; memberRole: 'admin' | 'member' | null; memberEnabled: boolean | null;
  defaultWorkspaceId?: string | null;
};
/** 仅兼容已经拥有 membership 的旧空间；缺失租户成员不是退回旧空间权限的理由。 */
export function workspaceContext(row: WorkspaceAccessRecord | undefined): WorkspaceContext | null {
  if (!row) return null;
  if (row.tenantId !== null && (!row.tenantEnabled || !row.memberEnabled || !row.memberRole)) return null;
  return {
    workspaceId: row.workspaceId, workspaceName: row.workspaceName, workspaceRole: row.workspaceRole,
    tenantId: row.tenantId, tenantName: row.tenantId ? row.tenantName : null,
    tenantRole: row.tenantId ? row.memberRole : null, legacyUnassigned: row.tenantId === null,
    isDefaultWorkspace: row.workspaceId === row.defaultWorkspaceId,
  };
}
export function assertTenantAdmin(role: 'admin' | 'member' | null, enabled: boolean, tenantEnabled: boolean) {
  // 跨租户与不存在统一 404，避免通过 ID 探测对象存在性。
  if (!role || !enabled || !tenantEnabled) throw new AppError(404, '租户不存在或无权访问', 'TENANT_NOT_FOUND');
  if (role !== 'admin') throw new AppError(403, '此操作需要租户管理员权限', 'TENANT_ADMIN_REQUIRED');
}
export function assertRetainsTenantAdministrator(current: SetTenantMember | null, next: SetTenantMember, activeAdministrators: number) {
  if (current?.role === 'admin' && current.enabled && (!next.enabled || next.role !== 'admin') && activeAdministrators <= 1) {
    throw new AppError(409, '租户必须保留至少一名启用的管理员', 'LAST_TENANT_ADMIN');
  }
}

export interface TenantRepository {
  contexts(scope: TenantScope): Promise<{ platformAdmin: boolean; currentWorkspaceId: string; items: WorkspaceContext[] }>;
  platformList(scope: TenantScope): Promise<TenantSummary[]>;
  createTenant(scope: TenantScope, input: CreateTenant, idempotencyKey: string): Promise<{ tenant: TenantSummary; workspace: TenantWorkspaceView }>;
  members(scope: TenantScope, tenantId: string): Promise<TenantMemberView[]>;
  setMember(scope: TenantScope, tenantId: string, userId: string, input: SetTenantMember): Promise<void>;
  addMemberByPhone(scope: TenantScope, tenantId: string, phone: string, role: 'admin' | 'member'): Promise<void>;
  workspaces(scope: TenantScope, tenantId: string): Promise<TenantWorkspaceView[]>;
  createWorkspace(scope: TenantScope, tenantId: string, name: string, idempotencyKey: string): Promise<TenantWorkspaceView>;
  renameWorkspace(scope: TenantScope, tenantId: string, workspaceId: string, name: string): Promise<void>;
  workspaceCandidates(scope: TenantScope, tenantId: string, workspaceId: string): Promise<TenantMemberView[]>;
  workspaceMembers(scope: TenantScope, tenantId: string, workspaceId: string): Promise<TenantMemberView[]>;
  setWorkspaceMember(scope: TenantScope, tenantId: string, workspaceId: string, userId: string, input: SetTenantMember): Promise<void>;
  switchWorkspace(scope: TenantScope, workspaceId: string): Promise<{ context: WorkspaceContext; token: string; expiresAt: Date }>;
}
