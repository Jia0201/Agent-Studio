import { randomUUID } from 'node:crypto';
import { and, asc, eq, gt, inArray, count } from 'drizzle-orm';
import type { Database, Transaction } from '../database/index';
import { memberships, sessions, users, workspaces } from '../database/schema';
import { platformRoleGrants, tenantAuditEvents, tenantMemberships, tenantProvisioningKeys, tenants } from '../database/tenant-schema';
import { createTenantSchema, type CreateTenant, type SetTenantMember, type TenantScope, type TenantSummary, type WorkspaceContext } from '../contracts/tenants';
import { AppError, hmac, sha256, token, normalizePhone } from './security';
import { assertRetainsTenantAdministrator, assertTenantAdmin, workspaceContext, type TenantRepository } from './tenants';

type Reader = Database | Transaction;
const accessProjection = {
  workspaceId: workspaces.id, workspaceName: workspaces.name, workspaceRole: memberships.role, tenantId: workspaces.tenantId,
  tenantName: tenants.name, tenantEnabled: tenants.enabled, memberRole: tenantMemberships.role, memberEnabled: tenantMemberships.enabled,
  defaultWorkspaceId: tenants.defaultWorkspaceId,
};
function accessQuery(db: Reader, userId: string, workspaceId?: string) {
  return db.select(accessProjection).from(memberships)
    .innerJoin(users, and(eq(users.id, memberships.userId), eq(users.disabled, false)))
    .innerJoin(workspaces, eq(workspaces.id, memberships.workspaceId))
    .leftJoin(tenants, eq(tenants.id, workspaces.tenantId))
    .leftJoin(tenantMemberships, and(eq(tenantMemberships.tenantId, workspaces.tenantId), eq(tenantMemberships.userId, userId)))
    .where(and(eq(memberships.userId, userId), ...(workspaceId ? [eq(workspaces.id, workspaceId)] : [])));
}
export async function getWorkspaceContext(db: Reader, userId: string, workspaceId: string, lock = false): Promise<WorkspaceContext | null> {
  const query = accessQuery(db, userId, workspaceId).limit(1);
  const [row] = await (lock ? query.for('update') : query);
  return workspaceContext(row);
}
export async function listWorkspaceContexts(db: Reader, userId: string): Promise<WorkspaceContext[]> {
  const rows = await accessQuery(db, userId).orderBy(asc(workspaces.createdAt), asc(workspaces.id));
  return rows.map(workspaceContext).filter((row): row is WorkspaceContext => row !== null).sort((a,b)=>Number(b.isDefaultWorkspace)-Number(a.isDefaultWorkspace));
}
/** 队列、Runtime grant、资源代理不使用浏览器会话，必须重新校验冻结 owner 的当前资格。 */
export async function assertWorkspaceExecutionAccess(db: Reader, userId: string, workspaceId: string) {
  const context = await getWorkspaceContext(db, userId, workspaceId);
  if (!context) throw new AppError(403, '运行所属账号已失去租户或空间访问资格', 'EXECUTION_SCOPE_REVOKED');
  return context;
}
async function isPlatformAdmin(db: Reader, userId: string) {
  const [grant] = await db.select({ id: platformRoleGrants.id }).from(platformRoleGrants)
    .innerJoin(users, and(eq(users.id, platformRoleGrants.userId), eq(users.disabled, false)))
    .where(and(eq(platformRoleGrants.userId, userId), eq(platformRoleGrants.role, 'platform_admin'), eq(platformRoleGrants.enabled, true))).limit(1);
  return Boolean(grant);
}
async function requirePlatformAdmin(db: Reader, userId: string) {
  if (!await isPlatformAdmin(db, userId)) throw new AppError(403, '此操作需要平台管理员权限', 'PLATFORM_ADMIN_REQUIRED');
}
async function tenantAdmin(db: Reader, userId: string, tenantId: string, lock = false) {
  const query = db.select({ tenant: tenants, member: tenantMemberships }).from(tenants)
    .leftJoin(tenantMemberships, and(eq(tenantMemberships.tenantId, tenants.id), eq(tenantMemberships.userId, userId)))
    .where(eq(tenants.id, tenantId));
  const [row] = await (lock ? query.for('update') : query);
  assertTenantAdmin(row?.member?.role ?? null, row?.member?.enabled ?? false, row?.tenant.enabled ?? false);
  return row!.tenant;
}
async function tenantMember(db: Reader, userId: string, tenantId: string, lock = false) {
  const query=db.select({tenant:tenants,member:tenantMemberships}).from(tenants)
    .innerJoin(tenantMemberships,and(eq(tenantMemberships.tenantId,tenants.id),eq(tenantMemberships.userId,userId)))
    .innerJoin(users,and(eq(users.id,userId),eq(users.disabled,false)))
    .where(and(eq(tenants.id,tenantId),eq(tenants.enabled,true),eq(tenantMemberships.enabled,true)));
  const [row]=await(lock?query.for('update'):query);
  if(!row)throw new AppError(404,'租户不存在或无权访问','TENANT_NOT_FOUND');
  return row;
}
async function workspaceManager(db:Reader,userId:string,tenantId:string,workspaceId:string,lock=false){
  const access=await tenantMember(db,userId,tenantId,lock);
  const query=db.select().from(workspaces).where(and(eq(workspaces.id,workspaceId),eq(workspaces.tenantId,tenantId)));
  const [workspace]=await(lock?query.for('update'):query);
  if(!workspace)throw new AppError(404,'空间不存在','WORKSPACE_NOT_FOUND');
  if(access.member.role!=='admin'){
    const query=db.select().from(memberships).where(and(eq(memberships.workspaceId,workspaceId),eq(memberships.userId,userId)));
    const [member]=await(lock?query.for('update'):query);
    if(member?.role!=='admin')throw new AppError(403,'仅租户管理员或本空间管理员可以管理成员','WORKSPACE_ADMIN_REQUIRED');
  }
  return {workspace,...access};
}
async function enabledUser(db: Reader, userId: string) {
  const [user] = await db.select({ id: users.id }).from(users).where(and(eq(users.id, userId), eq(users.disabled, false))).limit(1);
  if (!user) throw new AppError(404, '目标账号不存在或已停用', 'ACCOUNT_NOT_FOUND');
}
const summary = (row: typeof tenants.$inferSelect): TenantSummary => ({ id: row.id, name: row.name, enabled: row.enabled, revision: row.revision, createdAt: row.createdAt.toISOString() });
const audit = (db: Reader, userId: string, tenantId: string | null, action: string, targetId: string, detail: Record<string, string | number | boolean | null> = {}) =>
  db.insert(tenantAuditEvents).values({ id: randomUUID(), userId, tenantId, action, targetId, detail });
function duplicate(error: unknown): boolean {
  if (!error || typeof error !== 'object') return false;
  const value = error as { code?: string; cause?: unknown };
  return value.code === 'ER_DUP_ENTRY' || (value.cause !== undefined && duplicate(value.cause));
}
async function revokeInWorkspaces(tx: Transaction, userId: string, workspaceIds: string[]) {
  if (workspaceIds.length) await tx.update(sessions).set({ revoked: true }).where(and(eq(sessions.userId, userId), inArray(sessions.workspaceId, workspaceIds)));
}

/** 所有生产数据来自 MySQL；调用者传入的 role / tenantId 不被当作授权证据。 */
export class DrizzleTenantRepository implements TenantRepository {
  constructor(private readonly db: Database, private readonly sessionPepper: string) {}

  async contexts(scope: TenantScope) {
    return { platformAdmin: await isPlatformAdmin(this.db, scope.userId), currentWorkspaceId: scope.workspaceId, items: await listWorkspaceContexts(this.db, scope.userId) };
  }
  async platformList(scope: TenantScope) {
    await requirePlatformAdmin(this.db, scope.userId);
    return (await this.db.select().from(tenants).orderBy(asc(tenants.createdAt))).map(summary);
  }
  async createTenant(scope: TenantScope, raw: CreateTenant, idempotencyKey: string) {
    const input = createTenantSchema.parse(raw), requestHash = sha256(JSON.stringify(['create-tenant', input]));
    await requirePlatformAdmin(this.db, scope.userId);
    const keyFilter = and(eq(tenantProvisioningKeys.userId, scope.userId), eq(tenantProvisioningKeys.idempotencyKey, idempotencyKey));
    const replay = async () => {
      const [key] = await this.db.select().from(tenantProvisioningKeys).where(keyFilter);
      if (!key) return null;
      if (key.requestHash !== requestHash) throw new AppError(409, '此幂等键已用于不同请求', 'IDEMPOTENCY_CONFLICT');
      const [tenant] = await this.db.select().from(tenants).where(eq(tenants.id, key.tenantId));
      const [workspace] = await this.db.select().from(workspaces).where(and(eq(workspaces.id, key.workspaceId), eq(workspaces.tenantId, key.tenantId)));
      if (!tenant || !workspace) throw new AppError(409, '创建记录不完整，请联系管理员', 'PROVISIONING_INCOMPLETE');
      return { tenant: summary(tenant), workspace: { id: workspace.id, name: workspace.name, tenantId: tenant.id } };
    };
    const previous = await replay(); if (previous) return previous;
    try {
      return await this.db.transaction(async tx => {
        await requirePlatformAdmin(tx, scope.userId); await enabledUser(tx, input.adminUserId);
        const tenantId = randomUUID(), workspaceId = randomUUID(), now = new Date();
        await tx.insert(tenantProvisioningKeys).values({ id: randomUUID(), userId: scope.userId, idempotencyKey, requestHash, tenantId, workspaceId });
        await tx.insert(tenants).values({ id: tenantId, name: input.name, defaultWorkspaceId:workspaceId, createdByUserId: scope.userId, createdAt: now, updatedAt: now });
        await tx.insert(tenantMemberships).values({ id: randomUUID(), tenantId, userId: input.adminUserId, role: 'admin' });
        await tx.insert(workspaces).values({ id: workspaceId, tenantId, name: input.workspaceName });
        await tx.insert(memberships).values({ id: randomUUID(), workspaceId, userId: input.adminUserId, role: 'admin' });
        await audit(tx, scope.userId, tenantId, 'tenant.created', tenantId, { adminUserId: input.adminUserId, workspaceId });
        return { tenant: { id: tenantId, name: input.name, enabled: true, revision: 1, createdAt: now.toISOString() }, workspace: { id: workspaceId, name: input.workspaceName, tenantId } };
      });
    } catch (error) { if (duplicate(error)) { const result = await replay(); if (result) return result; } throw error; }
  }
  async members(scope: TenantScope, tenantId: string) {
    await tenantAdmin(this.db, scope.userId, tenantId);
    return this.db.select({ userId: users.id, displayName: users.displayName, phone: users.phone, role: tenantMemberships.role, enabled: tenantMemberships.enabled })
      .from(tenantMemberships).innerJoin(users, eq(users.id, tenantMemberships.userId)).where(eq(tenantMemberships.tenantId, tenantId)).orderBy(asc(tenantMemberships.createdAt));
  }
  async setMember(scope: TenantScope, tenantId: string, userId: string, input: SetTenantMember) {
    await this.db.transaction(async tx => {
      // 同租户成员修改串行化，避免两名管理员同时互相撤销导致无人管理。
      const tenant=await tenantAdmin(tx, scope.userId, tenantId, true); await enabledUser(tx, userId);
      const [current] = await tx.select().from(tenantMemberships).where(and(eq(tenantMemberships.tenantId, tenantId), eq(tenantMemberships.userId, userId)));
      const admins = await tx.select({ id: tenantMemberships.id }).from(tenantMemberships)
        .innerJoin(users, and(eq(users.id, tenantMemberships.userId), eq(users.disabled, false)))
        .where(and(eq(tenantMemberships.tenantId, tenantId), eq(tenantMemberships.role, 'admin'), eq(tenantMemberships.enabled, true)));
      assertRetainsTenantAdministrator(current ?? null, input, admins.length);
      if (current) await tx.update(tenantMemberships).set({ ...input, updatedAt: new Date() }).where(eq(tenantMemberships.id, current.id));
      else await tx.insert(tenantMemberships).values({ id: randomUUID(), tenantId, userId, ...input });
      if(input.enabled&&tenant.defaultWorkspaceId){
        const [defaultSpace]=await tx.select().from(workspaces).where(and(eq(workspaces.id,tenant.defaultWorkspaceId),eq(workspaces.tenantId,tenantId)));
        if(!defaultSpace)throw new AppError(409,'默认空间配置无效','DEFAULT_WORKSPACE_INVALID');
        const [membership]=await tx.select().from(memberships).where(and(eq(memberships.workspaceId,defaultSpace.id),eq(memberships.userId,userId)));
        if(!membership)await tx.insert(memberships).values({id:randomUUID(),workspaceId:defaultSpace.id,userId,role:'member'});
      }
      if (!input.enabled) {
        const spaces = await tx.select({ id: workspaces.id }).from(workspaces).where(eq(workspaces.tenantId, tenantId));
        await revokeInWorkspaces(tx, userId, spaces.map(space => space.id));
      }
      await audit(tx, scope.userId, tenantId, 'tenant.member.updated', userId, input);
    });
  }
  async addMemberByPhone(scope:TenantScope,tenantId:string,phone:string,role:'admin'|'member'){
    await tenantAdmin(this.db,scope.userId,tenantId);
    const [user]=await this.db.select({id:users.id}).from(users).where(and(eq(users.phone,normalizePhone(phone)),eq(users.disabled,false))).limit(1);
    if(!user)throw new AppError(404,'该账号尚未开通或已停用，请先开通账号','ACCOUNT_NOT_FOUND');
    await this.setMember(scope,tenantId,user.id,{role,enabled:true});
  }
  async workspaces(scope: TenantScope, tenantId: string) {
    const access=await tenantMember(this.db,scope.userId,tenantId);
    const rows=await this.db.select({id:workspaces.id,name:workspaces.name,currentRole:memberships.role}).from(workspaces)
      .leftJoin(memberships,and(eq(memberships.workspaceId,workspaces.id),eq(memberships.userId,scope.userId)))
      .where(and(eq(workspaces.tenantId,tenantId),access.member.role==='admin'?undefined:eq(memberships.userId,scope.userId))).orderBy(asc(workspaces.createdAt));
    const counts=rows.length?await this.db.select({workspaceId:memberships.workspaceId,total:count()}).from(memberships)
      .innerJoin(tenantMemberships,and(eq(tenantMemberships.userId,memberships.userId),eq(tenantMemberships.tenantId,tenantId),eq(tenantMemberships.enabled,true)))
      .innerJoin(users,and(eq(users.id,memberships.userId),eq(users.disabled,false)))
      .where(inArray(memberships.workspaceId,rows.map(row=>row.id))).groupBy(memberships.workspaceId):[];
    return rows.map(row=>({...row,tenantId,isDefault:row.id===access.tenant.defaultWorkspaceId,memberCount:counts.find(c=>c.workspaceId===row.id)?.total??0,canManageMembers:access.member.role==='admin'||row.currentRole==='admin'}));
  }
  async createWorkspace(scope: TenantScope, tenantId: string, name: string, idempotencyKey: string) {
    await tenantMember(this.db, scope.userId, tenantId);
    const requestHash = sha256(JSON.stringify(['create-workspace', tenantId, name]));
    const replay = async () => {
      const [key] = await this.db.select().from(tenantProvisioningKeys).where(and(eq(tenantProvisioningKeys.userId, scope.userId), eq(tenantProvisioningKeys.idempotencyKey, idempotencyKey)));
      if (!key) return null;
      if (key.requestHash !== requestHash) throw new AppError(409, '此幂等键已用于不同请求', 'IDEMPOTENCY_CONFLICT');
      const [row] = await this.db.select({ id: workspaces.id, name: workspaces.name }).from(workspaces).where(and(eq(workspaces.id, key.workspaceId), eq(workspaces.tenantId, tenantId)));
      if (!row) throw new AppError(409, '空间创建记录不完整', 'PROVISIONING_INCOMPLETE');
      return { ...row, tenantId };
    };
    const previous = await replay(); if (previous) return previous;
    try {
      return await this.db.transaction(async tx => {
        await tenantMember(tx, scope.userId, tenantId, true);
        const workspaceId = randomUUID();
        await tx.insert(tenantProvisioningKeys).values({ id: randomUUID(), userId: scope.userId, idempotencyKey, requestHash, tenantId, workspaceId });
        await tx.insert(workspaces).values({ id: workspaceId, name, tenantId });
        await tx.insert(memberships).values({ id: randomUUID(), workspaceId, userId: scope.userId, role: 'admin' });
        await audit(tx, scope.userId, tenantId, 'tenant.workspace.created', workspaceId);
        return { id: workspaceId, name, tenantId };
      });
    } catch (error) { if (duplicate(error)) { const result = await replay(); if (result) return result; } throw error; }
  }
  async renameWorkspace(scope:TenantScope,tenantId:string,workspaceId:string,name:string){
    await this.db.transaction(async tx=>{await workspaceManager(tx,scope.userId,tenantId,workspaceId,true);
      await tx.update(workspaces).set({name}).where(eq(workspaces.id,workspaceId));
      await audit(tx,scope.userId,tenantId,'tenant.workspace.renamed',workspaceId,{name});
    });
  }
  async workspaceCandidates(scope:TenantScope,tenantId:string,workspaceId:string){
    await workspaceManager(this.db,scope.userId,tenantId,workspaceId);
    return this.db.select({userId:users.id,displayName:users.displayName,phone:users.phone,role:tenantMemberships.role,enabled:tenantMemberships.enabled})
      .from(tenantMemberships).innerJoin(users,and(eq(users.id,tenantMemberships.userId),eq(users.disabled,false)))
      .where(and(eq(tenantMemberships.tenantId,tenantId),eq(tenantMemberships.enabled,true))).orderBy(asc(tenantMemberships.createdAt));
  }
  async workspaceMembers(scope: TenantScope, tenantId: string, workspaceId: string) {
    await workspaceManager(this.db,scope.userId,tenantId,workspaceId);
    return this.db.select({ userId: users.id, displayName: users.displayName, phone: users.phone, role: memberships.role, enabled: tenantMemberships.enabled })
      .from(memberships).innerJoin(users, eq(users.id, memberships.userId))
      .innerJoin(tenantMemberships, and(eq(tenantMemberships.userId, memberships.userId), eq(tenantMemberships.tenantId, tenantId)))
      .where(eq(memberships.workspaceId, workspaceId));
  }
  async setWorkspaceMember(scope: TenantScope, tenantId: string, workspaceId: string, userId: string, input: SetTenantMember) {
    await this.db.transaction(async tx => {
      const {tenant}=await workspaceManager(tx,scope.userId,tenantId,workspaceId,true);
      const [member] = await tx.select().from(tenantMemberships).where(and(eq(tenantMemberships.tenantId, tenantId), eq(tenantMemberships.userId, userId), eq(tenantMemberships.enabled, true)));
      if (!member) throw new AppError(404, '目标用户不是本租户启用的成员', 'TENANT_MEMBER_NOT_FOUND');
      await enabledUser(tx, userId);
      const [current] = await tx.select().from(memberships).where(and(eq(memberships.workspaceId, workspaceId), eq(memberships.userId, userId)));
      if(!input.enabled&&tenant.defaultWorkspaceId===workspaceId)throw new AppError(409,'默认空间保留所有启用的租户成员；如需停用账号，请在租户成员中操作','DEFAULT_WORKSPACE_MEMBERSHIP_REQUIRED');
      if(current?.role==='admin'&&(!input.enabled||input.role!=='admin')){
        const admins=await tx.select({id:memberships.id}).from(memberships)
          .innerJoin(users,and(eq(users.id,memberships.userId),eq(users.disabled,false)))
          .innerJoin(tenantMemberships,and(eq(tenantMemberships.userId,memberships.userId),eq(tenantMemberships.tenantId,tenantId),eq(tenantMemberships.enabled,true)))
          .where(and(eq(memberships.workspaceId,workspaceId),eq(memberships.role,'admin')));
        if(admins.length<=1)throw new AppError(409,'空间必须保留至少一名启用的管理员','LAST_WORKSPACE_ADMIN');
      }
      if (!input.enabled) {
        if (current) await tx.delete(memberships).where(eq(memberships.id, current.id));
        await revokeInWorkspaces(tx, userId, [workspaceId]);
      } else if (current) await tx.update(memberships).set({ role: input.role }).where(eq(memberships.id, current.id));
      else await tx.insert(memberships).values({ id: randomUUID(), userId, workspaceId, role: input.role });
      await audit(tx, scope.userId, tenantId, 'tenant.workspace.member.updated', userId, { workspaceId, ...input });
    });
  }
  async switchWorkspace(scope: TenantScope, workspaceId: string) {
    return this.db.transaction(async tx => {
      const now = new Date();
      // 锁顺序与成员撤销一致：租户 → 会话，避免跨事务反向锁造成死锁。
      const [target] = await tx.select({ tenantId: workspaces.tenantId }).from(workspaces).where(eq(workspaces.id, workspaceId));
      if (target?.tenantId) await tx.select({ id: tenants.id }).from(tenants).where(eq(tenants.id, target.tenantId)).for('update');
      const [session] = await tx.select().from(sessions).where(and(eq(sessions.id, scope.sessionId), eq(sessions.userId, scope.userId), eq(sessions.workspaceId, scope.workspaceId), eq(sessions.revoked, false), gt(sessions.expiresAt, now), gt(sessions.lastSeenAt, new Date(now.getTime() - 30 * 60_000)))).for('update');
      if (!session) throw new AppError(401, '会话已失效，请重新登录', 'SESSION_EXPIRED');
      // 锁定读取防止 Repeatable Read 快照返回已经撤销的旧成员资格。
      const context = await getWorkspaceContext(tx, scope.userId, workspaceId, true);
      if (!context) throw new AppError(404, '空间不存在或无权访问', 'WORKSPACE_NOT_FOUND');
      const next = token();
      await tx.update(sessions).set({ revoked: true }).where(eq(sessions.id, session.id));
      await tx.insert(sessions).values({ id: randomUUID(), userId: scope.userId, workspaceId, tokenHash: hmac(this.sessionPepper, next), lastSeenAt: now, expiresAt: session.expiresAt });
      await audit(tx, scope.userId, context.tenantId, 'auth.context.switched', workspaceId, { fromWorkspaceId: scope.workspaceId });
      return { context, token: next, expiresAt: session.expiresAt };
    });
  }
}

/** 供受控 CLI 显式引导使用，不注册为普通用户 HTTP 接口，也不在应用启动时自动执行。 */
export async function bootstrapPlatformAdministrator(db: Database, userId: string, reason: string) {
  if (reason.trim().length < 4 || reason.length > 240) throw new AppError(400, '必须填写平台权限授予原因');
  await db.transaction(async tx => {
    await enabledUser(tx, userId);
    const [existing] = await tx.select().from(platformRoleGrants).where(and(eq(platformRoleGrants.userId, userId), eq(platformRoleGrants.role, 'platform_admin'))).for('update');
    if (existing) throw new AppError(409, '平台权限记录已存在，不自动覆盖或重新启用');
    await tx.insert(platformRoleGrants).values({ id: randomUUID(), userId, role: 'platform_admin', reason: reason.trim() });
    await audit(tx, userId, null, 'platform.admin.bootstrap', userId, { reason: reason.trim() });
  });
}
