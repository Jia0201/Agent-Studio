import { describe, expect, it } from 'vitest';
import { randomUUID } from 'node:crypto';
import { getTableConfig } from 'drizzle-orm/mysql-core';
import { readFileSync } from 'node:fs';
import { createTenantSchema, setTenantMemberSchema, switchWorkspaceSchema } from '../../packages/contracts/tenants';
import { assertRetainsTenantAdministrator, assertTenantAdmin, workspaceContext, type WorkspaceAccessRecord } from '../../packages/domain/tenants';
import { workspaces } from '../../packages/database/schema';
import { platformRoleGrants, tenantMemberships, tenantProvisioningKeys } from '../../packages/database/tenant-schema';

const row: WorkspaceAccessRecord = {
  workspaceId: randomUUID(), workspaceName: '研发空间', workspaceRole: 'member', tenantId: randomUUID(),
  tenantName: '测试租户', tenantEnabled: true, memberRole: 'member', memberEnabled: true,
};
describe('租户资格与兼容边界（纯合同，不冒充数据库联调）', () => {
  it('同一空间成员还必须拥有启用的租户资格', () => {
    expect(workspaceContext(row)).toMatchObject({ tenantId: row.tenantId, tenantRole: 'member', legacyUnassigned: false });
    for (const patch of [{ memberEnabled: false }, { tenantEnabled: false }, { memberRole: null }, { memberEnabled: null }, { tenantEnabled: null }]) {
      expect(workspaceContext({ ...row, ...patch })).toBeNull();
    }
    expect(workspaceContext(undefined)).toBeNull();
  });
  it('旧空间只保留现有空间资格，不推断或授予租户管理员', () => {
    expect(workspaceContext({ ...row, tenantId: null, tenantName: null, memberRole: null, tenantEnabled: null, memberEnabled: null, workspaceRole: 'admin' }))
      .toMatchObject({ workspaceRole: 'admin', tenantRole: null, tenantId: null, legacyUnassigned: true });
    expect(() => assertTenantAdmin(null, false, true)).toThrow('租户不存在');
  });
  it('普通租户成员不能获得管理权限，跨租户和停用使用相同404语义', () => {
    expect(() => assertTenantAdmin('admin', true, true)).not.toThrow();
    expect(() => assertTenantAdmin('member', true, true)).toThrow('租户管理员');
    for (const input of [[null, true, true], ['admin', false, true], ['admin', true, false]] as const) {
      try { assertTenantAdmin(input[0], input[1], input[2]); throw new Error('应拒绝'); } catch (error) { expect(error).toMatchObject({ statusCode: 404, code: 'TENANT_NOT_FOUND' }); }
    }
  });
  it('不能停用或降级最后管理员，替代管理员存在时允许', () => {
    const current = { role: 'admin' as const, enabled: true };
    for (const next of [{ role: 'member' as const, enabled: true }, { role: 'admin' as const, enabled: false }]) {
      expect(() => assertRetainsTenantAdministrator(current, next, 1)).toThrow('至少一名');
      expect(() => assertRetainsTenantAdministrator(current, next, 2)).not.toThrow();
    }
    expect(() => assertRetainsTenantAdministrator(null, current, 0)).not.toThrow();
  });
  it('拒绝自填平台权限或来源身份，默认空间名由合同提供', () => {
    const input = { name: '新租户', adminUserId: randomUUID() };
    expect(createTenantSchema.parse(input).workspaceName).toBe('默认空间');
    for (const extra of [{ userId: randomUUID() }, { platformAdmin: true }, { tenantId: randomUUID() }]) expect(createTenantSchema.safeParse({ ...input, ...extra }).success).toBe(false);
    expect(setTenantMemberSchema.safeParse({ role: 'platform_admin', enabled: true }).success).toBe(false);
    expect(switchWorkspaceSchema.safeParse({ workspaceId: row.workspaceId, userId: randomUUID() }).success).toBe(false);
  });
  it('唯一键按账号与幂等键隔离；旧空间tenantId允许空，不包含自动归属或权限提升SQL', () => {
    expect(getTableConfig(workspaces).columns.find(column => column.name === 'tenant_id')?.notNull).toBe(false);
    for (const [table, columns] of [[tenantMemberships, ['tenant_id', 'user_id']], [platformRoleGrants, ['user_id', 'role']], [tenantProvisioningKeys, ['user_id', 'idempotency_key']]] as const) {
      const indexes = getTableConfig(table).indexes;
      expect(indexes.some(index => index.config.unique && index.config.columns.map(column => 'name' in column ? column.name : '').join(',') === columns.join(','))).toBe(true);
    }
    const migration = readFileSync(new URL('../../packages/database/migrations/0016_tenant_foundation.sql', import.meta.url), 'utf8');
    expect(migration).toContain('CREATE TABLE `tenant_memberships`');
    expect(migration).toContain('ADD `tenant_id` varchar(36)');
    expect(migration).not.toMatch(/\b(?:DROP|TRUNCATE|DELETE|UPDATE|INSERT)\b/i);
  });
});
