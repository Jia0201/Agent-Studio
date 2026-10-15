import { randomUUID } from 'node:crypto';
import { and, asc, eq } from 'drizzle-orm';
import { z } from 'zod';
import type { Database, Transaction } from '../database/index';
import { memberships, sessions, users, workspaces } from '../database/schema';
import { platformRoleGrants, tenantAuditEvents, tenantMemberships, tenantProvisioningKeys, tenants } from '../database/tenant-schema';
import { AppError, sha256 } from './security';

type Reader = Database | Transaction;
const memberSchema = z.object({ userId: z.uuid(), workspaceRole: z.enum(['admin', 'member']), accountDisabled: z.boolean(), tenantRole: z.enum(['admin', 'member']).nullable(), tenantEnabled: z.boolean().nullable() }).strict();
export const tenantAssignmentPlanSchema = z.object({
  schemaVersion: z.literal('tenant-assignment/1'), workspaceId: z.uuid(), tenantId: z.uuid(), tenantRevision: z.number().int().positive(),
  fromTenantId: z.null(), members: z.array(memberSchema), planHash: z.string().regex(/^[a-f0-9]{64}$/),
}).strict();
export type TenantAssignmentPlan = z.infer<typeof tenantAssignmentPlanSchema>;
async function platformAdmin(db: Reader, userId: string) {
  const [grant] = await db.select({ id: platformRoleGrants.id }).from(platformRoleGrants)
    .innerJoin(users, and(eq(users.id, platformRoleGrants.userId), eq(users.disabled, false)))
    .where(and(eq(platformRoleGrants.userId, userId), eq(platformRoleGrants.role, 'platform_admin'), eq(platformRoleGrants.enabled, true)));
  if (!grant) throw new AppError(403, '旧空间归属操作需要独立的平台管理员授权', 'PLATFORM_ADMIN_REQUIRED');
}
function fingerprint(plan: Omit<TenantAssignmentPlan, 'planHash'>) { return sha256(JSON.stringify(plan)); }
async function preview(db: Reader, operatorUserId: string, workspaceId: string, tenantId: string, lock: boolean): Promise<TenantAssignmentPlan> {
  await platformAdmin(db, operatorUserId);
  const tenantQuery = db.select().from(tenants).where(and(eq(tenants.id, tenantId), eq(tenants.enabled, true)));
  const [tenant] = await (lock ? tenantQuery.for('update') : tenantQuery);
  if (!tenant) throw new AppError(404, '目标租户不存在或已停用', 'TENANT_NOT_FOUND');
  const spaceQuery = db.select().from(workspaces).where(eq(workspaces.id, workspaceId));
  const [workspace] = await (lock ? spaceQuery.for('update') : spaceQuery);
  if (!workspace || workspace.tenantId !== null) throw new AppError(409, '仅允许明确迁移尚未归属租户的旧空间', 'WORKSPACE_ALREADY_ASSIGNED');
  const memberQuery = db.select({ userId: users.id, workspaceRole: memberships.role, accountDisabled: users.disabled, tenantRole: tenantMemberships.role, tenantEnabled: tenantMemberships.enabled })
    .from(memberships).innerJoin(users, eq(users.id, memberships.userId))
    .leftJoin(tenantMemberships, and(eq(tenantMemberships.userId, users.id), eq(tenantMemberships.tenantId, tenantId)))
    .where(eq(memberships.workspaceId, workspaceId)).orderBy(asc(users.id));
  const members = await (lock ? memberQuery.for('update') : memberQuery);
  const plan = { schemaVersion: 'tenant-assignment/1' as const, workspaceId, tenantId, tenantRevision: tenant.revision, fromTenantId: null, members };
  return { ...plan, planHash: fingerprint(plan) };
}
export function previewLegacyWorkspaceAssignment(db: Database, operatorUserId: string, workspaceId: string, tenantId: string) {
  return preview(db, operatorUserId, workspaceId, tenantId, false);
}
/** 输入必须是人工复核的预览；CAS 失败不会猜测新归属，不复制凭据或修改历史。 */
export async function applyLegacyWorkspaceAssignment(db: Database, operatorUserId: string, raw: TenantAssignmentPlan) {
  const plan = tenantAssignmentPlanSchema.parse(raw), { planHash, ...content } = plan;
  if (fingerprint(content) !== planHash) throw new AppError(400, '归属预览指纹无效', 'ASSIGNMENT_PLAN_INVALID');
  return db.transaction(async tx => {
    await platformAdmin(tx, operatorUserId);
    // 同一目标租户的归属操作先串行化，再读取幂等键，避免空唯一键间隙锁竞争。
    const [target] = await tx.select({ id: tenants.id }).from(tenants).where(and(eq(tenants.id, plan.tenantId), eq(tenants.enabled, true))).for('update');
    if (!target) throw new AppError(404, '目标租户不存在或已停用', 'TENANT_NOT_FOUND');
    const key = `assign-workspace:${plan.workspaceId}`;
    const [previous] = await tx.select().from(tenantProvisioningKeys).where(and(eq(tenantProvisioningKeys.userId, operatorUserId), eq(tenantProvisioningKeys.idempotencyKey, key))).for('update');
    if (previous) {
      if (previous.requestHash !== planHash) throw new AppError(409, '此空间已有不同的归属记录', 'ASSIGNMENT_CONFLICT');
      const [current] = await tx.select().from(workspaces).where(and(eq(workspaces.id, plan.workspaceId), eq(workspaces.tenantId, plan.tenantId)));
      if (!current) throw new AppError(409, '当前归属不再匹配原迁移记录', 'ASSIGNMENT_CONFLICT');
      return { applied: false, replayed: true, workspaceId: plan.workspaceId, tenantId: plan.tenantId };
    }
    const current = await preview(tx, operatorUserId, plan.workspaceId, plan.tenantId, true);
    if (current.planHash !== planHash) throw new AppError(409, '成员、权限或目标租户已变化，请重新预览后确认', 'ASSIGNMENT_PLAN_STALE');
    await tx.insert(tenantProvisioningKeys).values({ id: randomUUID(), userId: operatorUserId, idempotencyKey: key, requestHash: planHash, tenantId: plan.tenantId, workspaceId: plan.workspaceId });
    for (const member of plan.members) if (member.tenantRole === null) {
      // 旧 workspace admin 仅保留原空间权限，绝不自动升级为 tenant admin。
      await tx.insert(tenantMemberships).values({ id: randomUUID(), tenantId: plan.tenantId, userId: member.userId, role: 'member', enabled: !member.accountDisabled });
    }
    await tx.update(workspaces).set({ tenantId: plan.tenantId }).where(eq(workspaces.id, plan.workspaceId));
    await tx.update(sessions).set({ revoked: true }).where(eq(sessions.workspaceId, plan.workspaceId));
    await tx.insert(tenantAuditEvents).values({ id: randomUUID(), userId: operatorUserId, tenantId: plan.tenantId, action: 'tenant.workspace.assigned', targetId: plan.workspaceId, detail: { fromTenantId: null, toTenantId: plan.tenantId, planHash, members: plan.members.length } });
    return { applied: true, replayed: false, workspaceId: plan.workspaceId, tenantId: plan.tenantId };
  });
}
