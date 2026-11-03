import { z } from 'zod';

export const tenantRoleSchema = z.enum(['admin', 'member']);
export const createTenantSchema = z.object({
  name: z.string().trim().min(1).max(120), adminUserId: z.uuid(),
  workspaceName: z.string().trim().min(1).max(80).default('默认空间'),
}).strict();
export const createTenantWorkspaceSchema = z.object({ name: z.string().trim().min(1).max(80) }).strict();
export const setTenantMemberSchema = z.object({ role: tenantRoleSchema, enabled: z.boolean() }).strict();
export const addTenantMemberSchema = z.object({ phone: z.string().trim().min(6).max(24), role: tenantRoleSchema.default('member') }).strict();
export const renameTenantWorkspaceSchema = z.object({ name: z.string().trim().min(1).max(80) }).strict();
export const switchWorkspaceSchema = z.object({ workspaceId: z.uuid() }).strict();
export const tenantIdempotencySchema = z.string().regex(/^[a-zA-Z0-9._:-]{1,120}$/);
export type TenantRole = z.infer<typeof tenantRoleSchema>;
export type CreateTenant = z.infer<typeof createTenantSchema>;
export type SetTenantMember = z.infer<typeof setTenantMemberSchema>;
export type WorkspaceContext = {
  workspaceId: string; workspaceName: string; workspaceRole: TenantRole;
  tenantId: string | null; tenantName: string | null; tenantRole: TenantRole | null; legacyUnassigned: boolean;
  isDefaultWorkspace?: boolean;
};
export type TenantSummary = { id: string; name: string; enabled: boolean; revision: number; createdAt: string };
export type TenantMemberView = { userId: string; displayName: string | null; phone: string; role: TenantRole; enabled: boolean };
export type TenantWorkspaceView = { id: string; name: string; tenantId: string; memberCount?: number; currentRole?: TenantRole | null; canManageMembers?: boolean; isDefault?: boolean };
export type TenantScope = { userId: string; workspaceId: string; sessionId: string };

/** 该响应不含会话明文。resetClientState 要求清缓存、关闭旧 SSE，但不能取消运行。 */
export type SwitchWorkspaceResponse = { context: WorkspaceContext; resetClientState: true };
