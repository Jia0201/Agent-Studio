import { mysqlTable, varchar, boolean, int, json, timestamp, uniqueIndex, index } from 'drizzle-orm/mysql-core';

const id = () => varchar('id', { length: 36 }).primaryKey();
const created = () => timestamp('created_at', { fsp: 3 }).defaultNow().notNull();
const updated = () => timestamp('updated_at', { fsp: 3 }).defaultNow().notNull();

/** 租户不是用户凭据的所有者；现有 workspace + ownerUserId 边界保持不变。 */
export const tenants = mysqlTable('tenants', {
  id: id(), name: varchar('name', { length: 120 }).notNull(), enabled: boolean('enabled').default(true).notNull(),
  systemKey: varchar('system_key', { length: 32 }), defaultWorkspaceId: varchar('default_workspace_id', { length: 36 }),
  revision: int('revision').default(1).notNull(), createdByUserId: varchar('created_by_user_id', { length: 36 }).notNull(),
  createdAt: created(), updatedAt: updated(),
}, t => [uniqueIndex('tenant_system_key').on(t.systemKey)]);
export const tenantMemberships = mysqlTable('tenant_memberships', {
  id: id(), tenantId: varchar('tenant_id', { length: 36 }).notNull(), userId: varchar('user_id', { length: 36 }).notNull(),
  role: varchar('role', { length: 12 }).$type<'admin' | 'member'>().notNull(), enabled: boolean('enabled').default(true).notNull(),
  createdAt: created(), updatedAt: updated(),
}, t => [uniqueIndex('tenant_member_unique').on(t.tenantId, t.userId), index('tenant_member_user').on(t.userId, t.enabled)]);

/** 只能由明确的引导／授权流程写入，绝不从旧工作空间 admin 自动派生。 */
export const platformRoleGrants = mysqlTable('platform_role_grants', {
  id: id(), userId: varchar('user_id', { length: 36 }).notNull(),
  role: varchar('role', { length: 24 }).$type<'platform_admin'>().notNull(), enabled: boolean('enabled').default(true).notNull(),
  grantedByUserId: varchar('granted_by_user_id', { length: 36 }), reason: varchar('reason', { length: 240 }).notNull(), createdAt: created(),
}, t => [uniqueIndex('platform_role_user').on(t.userId, t.role)]);
export const tenantProvisioningKeys = mysqlTable('tenant_provisioning_keys', {
  id: id(), userId: varchar('user_id', { length: 36 }).notNull(), idempotencyKey: varchar('idempotency_key', { length: 120 }).notNull(),
  requestHash: varchar('request_hash', { length: 64 }).notNull(), tenantId: varchar('tenant_id', { length: 36 }).notNull(),
  workspaceId: varchar('workspace_id', { length: 36 }).notNull(), createdAt: created(),
}, t => [uniqueIndex('tenant_provisioning_idempotency').on(t.userId, t.idempotencyKey)]);
export const tenantAuditEvents = mysqlTable('tenant_audit_events', {
  id: id(), tenantId: varchar('tenant_id', { length: 36 }), userId: varchar('user_id', { length: 36 }).notNull(),
  action: varchar('action', { length: 80 }).notNull(), targetId: varchar('target_id', { length: 36 }).notNull(),
  detail: json('detail').$type<Record<string, string | boolean | number | null>>().notNull(), createdAt: created(),
}, t => [index('tenant_audit_scope_created').on(t.tenantId, t.createdAt)]);
