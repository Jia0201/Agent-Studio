import { randomUUID } from 'node:crypto';
import { getTableName, type SQL } from 'drizzle-orm';
import { MySqlDialect } from 'drizzle-orm/mysql-core';
import { describe, expect, it } from 'vitest';
import type { Database } from '../../packages/database/index';
import { DrizzleTenantRepository, getWorkspaceContext } from '../../packages/domain/tenant-repository';
import { hmac, sha256 } from '../../packages/domain/security';
import { applyLegacyWorkspaceAssignment, previewLegacyWorkspaceAssignment } from '../../packages/domain/tenant-migration';
import { migrateDefaultTenant, createDefaultTenantAccount } from '../../packages/domain/tenant-defaults';

/** 只核对生产仓库发出的查询、锁及写入；不冒充 MySQL 提交、回滚、并发验证。 */
type Command = { kind: string; table?: string; data?: unknown; where?: ReturnType<MySqlDialect['sqlToQuery']>; locked?: boolean };
function scriptedDatabase(selectResults: unknown[][]) {
  const results = [...selectResults], commands: Command[] = [], dialect = new MySqlDialect();
  const events: string[] = [];
  const builder = (kind: string, table?: Parameters<typeof getTableName>[0]) => {
    const command: Command = { kind, ...(table ? { table: getTableName(table) } : {}) }; commands.push(command);
    const query = {
      from(value: Parameters<typeof getTableName>[0]) { command.table = getTableName(value); return query; },
      innerJoin() { return query; }, leftJoin() { return query; }, orderBy() { return query; }, limit() { return query; }, groupBy() { return query; },
      where(value: SQL) { command.where = dialect.sqlToQuery(value); return query; },
      for() { command.locked = true; return query; },
      values(data: unknown) { command.data = data; return query; }, set(data: unknown) { command.data = data; return query; },
      then(resolve: (value: unknown) => unknown, reject: (error: unknown) => unknown) {
        if (kind === 'select' && results.length === 0) return Promise.reject(new Error(`缺少查询脚本: ${command.table}`)).then(resolve, reject);
        return Promise.resolve(kind === 'select' ? results.shift() : [{ affectedRows: 1 }]).then(resolve, reject);
      },
    }; return query;
  };
  const raw = {
    select: () => builder('select'), insert: (table: Parameters<typeof getTableName>[0]) => builder('insert', table),
    update: (table: Parameters<typeof getTableName>[0]) => builder('update', table), delete: (table: Parameters<typeof getTableName>[0]) => builder('delete', table),
    async transaction(callback: (tx: unknown) => unknown) { events.push('begin'); try { const value = await callback(raw); events.push('commit'); return value; } catch (error) { events.push('rollback'); throw error; } },
  };
  return { db: raw as unknown as Database, commands, events, remaining: () => results.length };
}
const userId = randomUUID(), tenantId = randomUUID(), workspaceId = randomUUID(), sessionId = randomUUID();
const scope = { userId, workspaceId, sessionId }, targetWorkspaceId = randomUUID(), adminUserId = randomUUID();
const tenant = { id: tenantId, name: '租户', enabled: true, revision: 1, createdAt: new Date('2026-09-27T00:00:00Z') };
const tenantAdmin = { tenant, member: { role: 'admin', enabled: true } };
const context = { workspaceId: targetWorkspaceId, workspaceName: '目标空间', workspaceRole: 'member', tenantId, tenantName: '租户', tenantEnabled: true, memberRole: 'member', memberEnabled: true };
describe('租户生产仓库查询与事务边界（脚本化数据库适配器）', () => {
  it('普通租户成员能创建项目空间，但只成为该空间管理员', async () => {
    const access={tenant,member:{role:'member',enabled:true}};
    const h=scriptedDatabase([[access],[],[access]]);
    const result=await new DrizzleTenantRepository(h.db,'pepper').createWorkspace(scope,tenantId,'项目 B','member-space');
    expect(h.events).toEqual(['begin','commit']);
    expect(h.commands.find(c=>c.kind==='insert'&&c.table==='memberships')?.data).toMatchObject({userId,workspaceId:result.id,role:'admin'});
    expect(h.commands.some(c=>c.kind!=='select'&&c.table==='tenant_memberships')).toBe(false);
  });
  it('普通成员空间列表的 SQL 绑定当前用户，返回可管理角色和真实成员数', async () => {
    const h=scriptedDatabase([[{tenant:{...tenant,defaultWorkspaceId:workspaceId},member:{role:'member'}}],[{id:workspaceId,name:'默认空间',currentRole:'admin'}],[{workspaceId,total:2}]]);
    expect(await new DrizzleTenantRepository(h.db,'pepper').workspaces(scope,tenantId)).toEqual([{id:workspaceId,name:'默认空间',currentRole:'admin',tenantId,isDefault:true,memberCount:2,canManageMembers:true}]);
    expect(h.commands[1].where?.params).toEqual([tenantId,userId]);
  });
  it('空间管理员邀请同租户账号，只写空间成员关系', async () => {
    const h=scriptedDatabase([[{tenant,member:{role:'member'}}],[{id:workspaceId,tenantId}],[{role:'admin'}],[{role:'member',enabled:true}],[{id:adminUserId}],[]]);
    await new DrizzleTenantRepository(h.db,'pepper').setWorkspaceMember(scope,tenantId,workspaceId,adminUserId,{role:'member',enabled:true});
    expect(h.commands.find(c=>c.kind==='insert'&&c.table==='memberships')?.data).toMatchObject({userId:adminUserId,workspaceId,role:'member'});
    expect(h.commands.some(c=>c.kind!=='select'&&c.table==='tenant_memberships')).toBe(false);
  });
  it('非管理员不能获取同租户的邀请候选账号', async () => {
    const h=scriptedDatabase([[{tenant,member:{role:'member'}}],[{id:workspaceId,tenantId}],[{role:'member'}]]);
    await expect(new DrizzleTenantRepository(h.db,'pepper').workspaceCandidates(scope,tenantId,workspaceId)).rejects.toMatchObject({code:'WORKSPACE_ADMIN_REQUIRED'});
    expect(h.commands).toHaveLength(3);
  });
  it('空间管理员不能邀请其他租户的账号', async () => {
    const h=scriptedDatabase([[{tenant,member:{role:'member'}}],[{id:workspaceId,tenantId}],[{role:'admin'}],[]]);
    await expect(new DrizzleTenantRepository(h.db,'pepper').setWorkspaceMember(scope,tenantId,workspaceId,adminUserId,{role:'admin',enabled:true})).rejects.toMatchObject({code:'TENANT_MEMBER_NOT_FOUND'});
    expect(h.commands.every(c=>c.kind==='select')).toBe(true);
  });
  it('默认空间不可移除启用的租户成员，项目空间不可移除最后一位管理员', async () => {
    const h=scriptedDatabase([[{...tenantAdmin,tenant:{...tenant,defaultWorkspaceId:workspaceId}}],[{id:workspaceId}],[{enabled:true}],[{id:adminUserId}],[{id:'membership',role:'member'}]]);
    await expect(new DrizzleTenantRepository(h.db,'pepper').setWorkspaceMember(scope,tenantId,workspaceId,adminUserId,{role:'member',enabled:false})).rejects.toMatchObject({code:'DEFAULT_WORKSPACE_MEMBERSHIP_REQUIRED'});
    const h2=scriptedDatabase([[tenantAdmin],[{id:workspaceId}],[{enabled:true}],[{id:userId}],[{id:'membership',role:'admin'}],[{id:'membership'}]]);
    await expect(new DrizzleTenantRepository(h2.db,'pepper').setWorkspaceMember(scope,tenantId,workspaceId,userId,{role:'member',enabled:true})).rejects.toMatchObject({code:'LAST_WORKSPACE_ADMIN'});
    expect(h2.events).toEqual(['begin','rollback']);
  });
  it('租户成员启用后自动加入默认空间，不复制模型或凭据', async () => {
    const h=scriptedDatabase([[{...tenantAdmin,tenant:{...tenant,defaultWorkspaceId:workspaceId}}],[{id:adminUserId}],[],[{id:userId}],[{id:workspaceId}],[]]);
    await new DrizzleTenantRepository(h.db,'pepper').setMember(scope,tenantId,adminUserId,{role:'member',enabled:true});
    expect(h.commands.find(c=>c.kind==='insert'&&c.table==='memberships')?.data).toMatchObject({workspaceId,userId:adminUserId,role:'member'});
    expect(h.commands.filter(c=>c.kind==='insert').map(c=>c.table)).toEqual(['tenant_memberships','memberships','tenant_audit_events']);
  });
  it('默认租户预览不写入；重复应用已归属数据不再改写或撤销会话', async () => {
    const base={...tenant,systemKey:'default',defaultWorkspaceId:workspaceId};
    const admin={id:userId,disabled:false};
    const preview=scriptedDatabase([[admin],[],[base]]);
    expect(await migrateDefaultTenant(preview.db,userId)).toMatchObject({mode:'preview',unassigned:[]});
    expect(preview.commands.every(c=>c.kind==='select')).toBe(true);
    const h=scriptedDatabase([[admin],[],[base],[admin],[base],[{id:workspaceId,tenantId}],[],[{user:admin,space:workspaceId}],[{id:'tm',tenantId,role:'admin',enabled:true}],[{tenantId}],[{id:'wm',role:'admin'}]]);
    expect(await migrateDefaultTenant(h.db,userId,true)).toMatchObject({mode:'applied',addedMembers:0,assignedSpaces:0});
    expect(h.commands.every(c=>c.kind==='select')).toBe(true);
    expect(h.remaining()).toBe(0);
  });
  it('后台开通账号绑定默认空间，不生成无归属空间；已有手机号不重置密码', async () => {
    const base={...tenant,defaultWorkspaceId:workspaceId};
    const h=scriptedDatabase([[base],[{id:workspaceId,tenantId}],[]]);
    const result=await createDefaultTenantAccount(h.db,'+8613800000000','hashed-fixture','member');
    expect(result.workspaceId).toBe(workspaceId);
    expect(h.commands.filter(c=>c.kind==='insert').map(c=>c.table)).toEqual(['users','tenant_memberships','memberships','tenant_audit_events']);
    const duplicate=scriptedDatabase([[base],[{id:workspaceId,tenantId}],[{id:userId}]]);
    await expect(createDefaultTenantAccount(duplicate.db,'+8613800000000','other','member')).rejects.toMatchObject({statusCode:409});
    expect(duplicate.commands.every(c=>c.kind==='select')).toBe(true);
  });
  it('旧默认空间原地绑定，保留空间 ID，撤销旧会话；旧空间管理员不自动成为租户管理员', async()=>{
    const admin={id:userId,disabled:false},other={id:adminUserId,disabled:false};
    const base={...tenant,systemKey:'default',defaultWorkspaceId:null};
    const h=scriptedDatabase([[admin],[{id:workspaceId}],[],[admin],[],[base],[{id:workspaceId,name:'默认工作空间'}],[{id:workspaceId,tenantId}],[],[{user:admin,space:workspaceId},{user:other,space:workspaceId}],[],[{tenantId}],[{id:'admin-member',role:'admin'}],[],[{tenantId}],[{id:'other-member',role:'admin'}]]);
    expect(await migrateDefaultTenant(h.db,userId,true)).toMatchObject({defaultWorkspaceId:workspaceId,assignedSpaces:1,addedMembers:2});
    expect(h.commands.filter(c=>c.kind==='insert'&&c.table==='tenant_memberships').map(c=>c.data)).toEqual(expect.arrayContaining([expect.objectContaining({userId,role:'admin'}),expect.objectContaining({userId:adminUserId,role:'member'})]));
    expect(h.commands.find(c=>c.kind==='update'&&c.table==='sessions')?.where?.params).toEqual([workspaceId]);
    expect(h.commands.some(c=>['credentials','providers','deployment_versions','runs','run_events'].includes(c.table??''))).toBe(false);
    expect(h.remaining()).toBe(0);
  });
  it('空间资格查询绑定账号+空间，并拒绝有workspace成员但没有tenant成员的记录', async () => {
    const harness = scriptedDatabase([[{ ...context, memberRole: null, memberEnabled: null }]]);
    expect(await getWorkspaceContext(harness.db, userId, targetWorkspaceId)).toBeNull();
    const query = harness.commands[0].where!;
    expect(query.sql).toContain('`memberships`.`user_id`'); expect(query.sql).toContain('`workspaces`.`id`');
    expect(query.params).toEqual([userId, targetWorkspaceId]);
  });
  it('平台权限不从workspace角色推断，没有独立grant时连创建幂等记录也不查询', async () => {
    const harness = scriptedDatabase([[]]); const repository = new DrizzleTenantRepository(harness.db, 'test-pepper');
    await expect(repository.createTenant(scope, { name: '租户', adminUserId, workspaceName: '默认空间' }, 'create-1')).rejects.toMatchObject({ statusCode: 403, code: 'PLATFORM_ADMIN_REQUIRED' });
    expect(harness.commands).toHaveLength(1); expect(harness.commands[0].table).toBe('platform_role_grants');
    expect(harness.commands[0].where?.params).toEqual([userId, 'platform_admin', true]);
  });
  it('租户创建在单事务中保存幂等记录、租户、成员和空间，不接触个人凭据', async () => {
    const harness = scriptedDatabase([[{ id: 'grant' }], [], [{ id: 'grant' }], [{ id: adminUserId }]]);
    const repository = new DrizzleTenantRepository(harness.db, 'test-pepper');
    const result = await repository.createTenant(scope, { name: '租户', adminUserId, workspaceName: '默认空间' }, 'create-1');
    expect(harness.events).toEqual(['begin', 'commit']);
    const writes = harness.commands.filter(command => command.kind === 'insert');
    expect(writes.map(command => command.table)).toEqual(['tenant_provisioning_keys', 'tenants', 'tenant_memberships', 'workspaces', 'memberships', 'tenant_audit_events']);
    expect(writes[2].data).toMatchObject({ tenantId: result.tenant.id, userId: adminUserId, role: 'admin' });
    expect(writes[3].data).toMatchObject({ tenantId: result.tenant.id, id: result.workspace.id });
    expect(writes[4].data).toMatchObject({ workspaceId: result.workspace.id, userId: adminUserId, role: 'admin' });
    expect(writes.some(command => ['providers', 'credentials', 'deployments'].includes(command.table!))).toBe(false);
    expect(harness.remaining()).toBe(0);
  });
  it('相同幂等键不同请求内容冲突，绝不继续创建或扩大权限', async () => {
    const harness = scriptedDatabase([[{ id: 'grant' }], [{ requestHash: 'different' }]]);
    const repository = new DrizzleTenantRepository(harness.db, 'test-pepper');
    await expect(repository.createTenant(scope, { name: '租户', adminUserId, workspaceName: '默认空间' }, 'create-1')).rejects.toMatchObject({ statusCode: 409, code: 'IDEMPOTENCY_CONFLICT' });
    expect(harness.events).toEqual([]); expect(harness.commands.every(command => command.kind === 'select')).toBe(true);
  });
  it('停用成员锁定租户且撤销该账号在本租户空间的会话', async () => {
    const harness = scriptedDatabase([[tenantAdmin], [{ id: adminUserId }], [{ id: 'member', role: 'member', enabled: true }], [{ id: 'admin' }], [{ id: workspaceId }, { id: targetWorkspaceId }]]);
    const repository = new DrizzleTenantRepository(harness.db, 'test-pepper');
    await repository.setMember(scope, tenantId, adminUserId, { role: 'member', enabled: false });
    expect(harness.commands[0]).toMatchObject({ table: 'tenants', locked: true });
    const revoke = harness.commands.find(command => command.kind === 'update' && command.table === 'sessions')!;
    expect(revoke.data).toEqual({ revoked: true }); expect(revoke.where?.params).toEqual([adminUserId, workspaceId, targetWorkspaceId]);
    expect(harness.commands.filter(command => command.kind === 'update').map(command => command.table)).toEqual(['tenant_memberships', 'sessions']);
  });
  it('最后一名管理员撤销在写入前失败', async () => {
    const harness = scriptedDatabase([[tenantAdmin], [{ id: userId }], [{ id: 'member', role: 'admin', enabled: true }], [{ id: 'admin' }]]);
    await expect(new DrizzleTenantRepository(harness.db, 'test-pepper').setMember(scope, tenantId, userId, { role: 'member', enabled: true })).rejects.toMatchObject({ code: 'LAST_TENANT_ADMIN' });
    expect(harness.events).toEqual(['begin', 'rollback']); expect(harness.commands.every(command => command.kind === 'select')).toBe(true);
  });
  it('不能给来自其他租户的workspace分配成员', async () => {
    const harness = scriptedDatabase([[tenantAdmin], []]);
    await expect(new DrizzleTenantRepository(harness.db, 'test-pepper').setWorkspaceMember(scope, tenantId, targetWorkspaceId, adminUserId, { role: 'admin', enabled: true })).rejects.toMatchObject({ statusCode: 404 });
    expect(harness.commands[1].where?.params).toEqual([targetWorkspaceId, tenantId]);
    expect(harness.commands.every(command => command.kind === 'select')).toBe(true);
  });
  it('切换上下文检查有效会话，持锁读取目标资格，旧token撤销、新token仅保存HMAC且不延长寿命', async () => {
    const expiresAt = new Date('2030-01-01');
    const harness = scriptedDatabase([[{ tenantId }], [{ id: tenantId }], [{ id: sessionId, expiresAt }], [context]]);
    const result = await new DrizzleTenantRepository(harness.db, 'test-pepper').switchWorkspace(scope, targetWorkspaceId);
    expect(harness.commands.slice(0, 4).map(command => [command.table, command.locked ?? false])).toEqual([['workspaces', false], ['tenants', true], ['sessions', true], ['memberships', true]]);
    expect(harness.commands[2].where?.params.slice(0, 4)).toEqual([sessionId, userId, workspaceId, false]);
    const insert = harness.commands.find(command => command.kind === 'insert' && command.table === 'sessions')!;
    expect(insert.data).toMatchObject({ userId, workspaceId: targetWorkspaceId, tokenHash: hmac('test-pepper', result.token), expiresAt });
    expect(JSON.stringify(harness.commands)).not.toContain(result.token);
    expect(result.token).toHaveLength(64); expect(result.expiresAt).toEqual(expiresAt);
    expect(harness.events).toEqual(['begin', 'commit']);
  });
  it('目标租户资格已撤销时，不撤销旧会话也不创建新会话', async () => {
    const harness = scriptedDatabase([[{ tenantId }], [{ id: tenantId }], [{ id: sessionId, expiresAt: new Date('2030-01-01') }], [{ ...context, memberEnabled: false }]]);
    await expect(new DrizzleTenantRepository(harness.db, 'test-pepper').switchWorkspace(scope, targetWorkspaceId)).rejects.toMatchObject({ statusCode: 404 });
    expect(harness.events).toEqual(['begin', 'rollback']); expect(harness.commands.every(command => command.kind === 'select')).toBe(true);
  });
  it('旧空间归属预览不写入，只列现有成员及明确目标', async () => {
    const members = [{ userId, workspaceRole: 'admin', accountDisabled: false, tenantRole: null, tenantEnabled: null }];
    const harness = scriptedDatabase([[{ id: 'grant' }], [tenant], [{ id: workspaceId, tenantId: null }], members]);
    const plan = await previewLegacyWorkspaceAssignment(harness.db, userId, workspaceId, tenantId);
    expect(plan).toMatchObject({ workspaceId, tenantId, fromTenantId: null, tenantRevision: 1, members });
    expect(plan.planHash).toHaveLength(64); expect(harness.commands.every(command => command.kind === 'select')).toBe(true);
  });
  it('旧空间归属的篡改计划在任何查询之前拒绝', async () => {
    const harness = scriptedDatabase([]);
    await expect(applyLegacyWorkspaceAssignment(harness.db, userId, { schemaVersion: 'tenant-assignment/1', workspaceId, tenantId, tenantRevision: 1, fromTenantId: null, members: [], planHash: '0'.repeat(64) })).rejects.toMatchObject({ code: 'ASSIGNMENT_PLAN_INVALID' });
    expect(harness.commands).toHaveLength(0);
  });
  it('明确归属仅增加租户member，不提升旧workspace admin，不改密钥与历史，撤销旧会话', async () => {
    const members = [{ userId, workspaceRole: 'admin' as const, accountDisabled: false, tenantRole: null, tenantEnabled: null }];
    const content = { schemaVersion: 'tenant-assignment/1' as const, workspaceId, tenantId, tenantRevision: 1, fromTenantId: null, members };
    const plan = { ...content, planHash: sha256(JSON.stringify(content)) };
    const harness = scriptedDatabase([[{ id: 'grant' }], [{ id: tenantId }], [], [{ id: 'grant' }], [tenant], [{ id: workspaceId, tenantId: null }], members]);
    expect((await applyLegacyWorkspaceAssignment(harness.db, userId, plan)).applied).toBe(true);
    const newMember = harness.commands.find(command => command.kind === 'insert' && command.table === 'tenant_memberships');
    expect(newMember?.data).toMatchObject({ userId, tenantId, role: 'member', enabled: true });
    expect(harness.commands.filter(command => command.kind === 'update').map(command => command.table)).toEqual(['workspaces', 'sessions']);
    expect(harness.commands.some(command => ['providers', 'credentials', 'runs', 'deployment_versions', 'memberships'].includes(command.table!) && command.kind !== 'select')).toBe(false);
  });
});
