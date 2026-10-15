import { randomUUID } from 'node:crypto';
import Fastify from 'fastify';
import cookie from '@fastify/cookie';
import { Redis } from 'ioredis';
import { and, eq, inArray } from 'drizzle-orm';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { connectDatabase, memberships, sessions, users, workspaces } from '../../packages/database/index';
import { platformRoleGrants, tenantAuditEvents, tenantMemberships, tenantProvisioningKeys, tenants } from '../../packages/database/tenant-schema';
import { redisOptions, type Env } from '../../packages/domain/env';
import { hmac, token } from '../../packages/domain/security';
import { initializeAdmin, registerAuth } from '../../apps/api/auth';
import { registerTenants } from '../../apps/api/tenants';
import { bootstrapPlatformAdministrator, DrizzleTenantRepository } from '../../packages/domain/tenant-repository';
import { applyLegacyWorkspaceAssignment, previewLegacyWorkspaceAssignment } from '../../packages/domain/tenant-migration';
import { loadEnvironment, testPassword, testPhone } from '../../scripts/cli';

/** 不启动数据库、不执行迁移；远程测试也必须经过同一目标和传输保护。 */
async function safeEnvironment() {
  return loadEnvironment(true);
}

describe('租户真实数据库与认证会话（仅安全隔离测试库）', () => {
  let env: Env, connection: ReturnType<typeof connectDatabase> | undefined, repository: DrizzleTenantRepository;
  let app: ReturnType<typeof Fastify> | undefined, redis: Redis | undefined;
  const accounts: { userId: string; workspaceId: string; sessionId: string; cookie: string }[] = [];
  const spaceIds: string[] = [], tenantIds: string[] = [];
  beforeAll(async () => {
    env = await safeEnvironment();
    connection = connectDatabase({ ...env, MYSQL_CONNECTION_LIMIT: 4 });
    // 不以测试启动顺便改库。要求操作员先执行经过核对的迁移。
    await connection.db.select({ id: tenants.id }).from(tenants).limit(1);
    repository = new DrizzleTenantRepository(connection.db, env.SESSION_TOKEN_PEPPER);
    for (let index = 0; index < 3; index++) {
      const account = await initializeAdmin(connection.db, testPhone(), testPassword(), 'tenant-integration-' + randomUUID());
      spaceIds.push(account.workspaceId); const sessionId = randomUUID(), value = token();
      accounts.push({ ...account, sessionId, cookie: value });
      await connection.db.insert(sessions).values({ id: sessionId, tokenHash: hmac(env.SESSION_TOKEN_PEPPER, value), userId: account.userId, workspaceId: account.workspaceId, lastSeenAt: new Date(), expiresAt: new Date(Date.now() + 3600_000) });
    }
    app = Fastify({ logger: false }); await app.register(cookie);
    redis = new Redis({ ...redisOptions(env), lazyConnect: true }); redis.on('error', () => {});
    await registerAuth(app, connection.db, redis, env); registerTenants(app, connection.db, env); await app.ready();
  });
  afterAll(async () => {
    await app?.close(); redis?.disconnect();
    if (!connection) return;
    try {
      const userIds = accounts.map(account => account.userId);
      if (userIds.length) {
        // 失败中断时也仅通过本文件创建的账号恢复精确清理清单。
        const createdTenants = await connection.db.select({ id: tenants.id }).from(tenants).where(inArray(tenants.createdByUserId, userIds));
        for (const tenant of createdTenants) if (!tenantIds.includes(tenant.id)) tenantIds.push(tenant.id);
        if (tenantIds.length) {
          const createdSpaces = await connection.db.select({ id: workspaces.id }).from(workspaces).where(inArray(workspaces.tenantId, tenantIds));
          for (const space of createdSpaces) if (!spaceIds.includes(space.id)) spaceIds.push(space.id);
          await connection.db.delete(tenantMemberships).where(inArray(tenantMemberships.tenantId, tenantIds));
        }
        await connection.db.delete(tenantAuditEvents).where(inArray(tenantAuditEvents.userId, userIds));
        await connection.db.delete(tenantProvisioningKeys).where(inArray(tenantProvisioningKeys.userId, userIds));
        await connection.db.delete(platformRoleGrants).where(inArray(platformRoleGrants.userId, userIds));
        await connection.db.delete(sessions).where(inArray(sessions.userId, userIds));
        await connection.db.delete(memberships).where(inArray(memberships.userId, userIds));
        if (spaceIds.length) await connection.db.delete(workspaces).where(inArray(workspaces.id, spaceIds));
        if (tenantIds.length) await connection.db.delete(tenants).where(inArray(tenants.id, tenantIds));
        await connection.db.delete(users).where(inArray(users.id, userIds));
      }
    } finally { await connection.pool.end(); }
  });
  const request = (account: typeof accounts[number], method: 'GET' | 'POST', url: string, payload?: Record<string, unknown>) => app!.inject({
    method, url, payload, headers: { cookie: 'studio_session=' + account.cookie, origin: env.WEB_ORIGIN, 'x-studio-request': '1' },
  });

  it('独立平台授权、并发幂等、跨租户拒绝、上下文token轮换和即时撤权', async () => {
    const [platform, second, member] = accounts;
    await expect(repository.platformList(platform)).rejects.toMatchObject({ statusCode: 403 });
    await bootstrapPlatformAdministrator(connection!.db, platform.userId, '租户专项隔离测试授权');
    const input = { name: '租户 A', adminUserId: platform.userId, workspaceName: '空间 A' }, key = randomUUID();
    const results = await Promise.all(Array.from({ length: 3 }, () => repository.createTenant(platform, input, key)));
    const a = results[0]; tenantIds.push(a.tenant.id); spaceIds.push(a.workspace.id);
    expect(new Set(results.map(result => result.tenant.id)).size).toBe(1);
    await expect(repository.createTenant(platform, { ...input, name: '冲突' }, key)).rejects.toMatchObject({ code: 'IDEMPOTENCY_CONFLICT' });
    const b = await repository.createTenant(platform, { name: '租户 B', adminUserId: second.userId, workspaceName: '空间 B' }, randomUUID());
    tenantIds.push(b.tenant.id); spaceIds.push(b.workspace.id);
    await expect(repository.members(second, a.tenant.id)).rejects.toMatchObject({ statusCode: 404 });
    await expect(repository.setWorkspaceMember(platform, a.tenant.id, b.workspace.id, member.userId, { role: 'member', enabled: true })).rejects.toMatchObject({ statusCode: 404 });
    await repository.setMember(platform, a.tenant.id, member.userId, { role: 'member', enabled: true });
    await repository.setWorkspaceMember(platform, a.tenant.id, a.workspace.id, member.userId, { role: 'member', enabled: true });
    const contexts = (await request(member, 'GET', '/api/me/contexts')).json();
    expect(contexts.items.some((item: { tenantId: string }) => item.tenantId === b.tenant.id)).toBe(false);
    const oldCookie = member.cookie;
    const switched = await request(member, 'POST', '/api/me/context', { workspaceId: a.workspace.id });
    expect(switched.statusCode).toBe(200); expect(switched.json()).toMatchObject({ context: { tenantId: a.tenant.id }, resetClientState: true });
    member.cookie = switched.cookies.find((value: { name: string; value: string }) => value.name === 'studio_session')!.value;
    expect(member.cookie).not.toBe(oldCookie);
    expect((await request({ ...member, cookie: oldCookie }, 'GET', '/api/auth/me')).statusCode).toBe(401);
    expect((await request(member, 'GET', '/api/auth/me')).json().tenantId).toBe(a.tenant.id);
    await repository.setMember(platform, a.tenant.id, member.userId, { role: 'member', enabled: false });
    expect((await request(member, 'GET', '/api/auth/me')).statusCode).toBe(401);
    const [row] = await connection!.db.select().from(sessions).where(and(eq(sessions.userId, member.userId), eq(sessions.tokenHash, hmac(env.SESSION_TOKEN_PEPPER, member.cookie))));
    expect(row.revoked).toBe(true);
  });

  it('旧空间明确预览后归属、重复执行不产生重复记录，也不提升旧空间admin为tenantadmin', async () => {
    const [platform, second] = accounts;
    const target = tenantIds[0], plan = await previewLegacyWorkspaceAssignment(connection!.db, platform.userId, second.workspaceId, target);
    expect(plan.members.find(member => member.userId === second.userId)?.workspaceRole).toBe('admin');
    expect((await applyLegacyWorkspaceAssignment(connection!.db, platform.userId, plan)).applied).toBe(true);
    expect((await applyLegacyWorkspaceAssignment(connection!.db, platform.userId, plan)).replayed).toBe(true);
    const [member] = await connection!.db.select().from(tenantMemberships).where(and(eq(tenantMemberships.userId, second.userId), eq(tenantMemberships.tenantId, target)));
    expect(member.role).toBe('member');
    const [workspaceMember] = await connection!.db.select().from(memberships).where(and(eq(memberships.userId, second.userId), eq(memberships.workspaceId, second.workspaceId)));
    expect(workspaceMember.role).toBe('admin');
  });
  it('普通用户建多个项目空间并邀请同租户成员；候选、隔离、默认登录及权限可追踪',async()=>{
    const [platform,second,member]=accounts,tenantId=tenantIds[0];
    await repository.setMember(platform,tenantId,member.userId,{role:'member',enabled:true});
    const spaces=await Promise.all(['项目一','项目二'].map(name=>repository.createWorkspace(member,tenantId,name,randomUUID())));
    spaceIds.push(...spaces.map(s=>s.id));
    expect((await repository.workspaces(member,tenantId)).filter(s=>s.canManageMembers).map(s=>s.id)).toEqual(expect.arrayContaining(spaces.map(s=>s.id)));
    expect((await repository.contexts(member)).items[0].isDefaultWorkspace).toBe(true);
    const choices=await repository.workspaceCandidates(member,tenantId,spaces[0].id);
    expect(choices.map(c=>c.userId)).toContain(second.userId);
    await repository.setWorkspaceMember(member,tenantId,spaces[0].id,second.userId,{role:'member',enabled:true});
    expect((await repository.workspaces(second,tenantId)).map(s=>s.id)).toContain(spaces[0].id);
    expect((await repository.workspaces(second,tenantId)).map(s=>s.id)).not.toContain(spaces[1].id);
    await expect(repository.workspaceCandidates(second,tenantId,spaces[0].id)).rejects.toMatchObject({code:'WORKSPACE_ADMIN_REQUIRED'});
    await expect(repository.setMember(member,tenantId,second.userId,{role:'admin',enabled:true})).rejects.toMatchObject({code:'TENANT_ADMIN_REQUIRED'});
    await repository.renameWorkspace(member,tenantId,spaces[0].id,'项目一改名');
    expect((await repository.workspaces(member,tenantId)).find(s=>s.id===spaces[0].id)?.name).toBe('项目一改名');
    await expect(repository.setWorkspaceMember(member,tenantId,spaces[0].id,member.userId,{role:'member',enabled:false})).rejects.toMatchObject({code:'LAST_WORKSPACE_ADMIN'});
    await repository.setWorkspaceMember(member,tenantId,spaces[0].id,second.userId,{role:'member',enabled:false});
    expect((await repository.workspaces(second,tenantId)).map(s=>s.id)).not.toContain(spaces[0].id);
  });
});
