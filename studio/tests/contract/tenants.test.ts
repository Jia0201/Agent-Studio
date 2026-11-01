import Fastify from 'fastify';
import cookie from '@fastify/cookie';
import { randomUUID } from 'node:crypto';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { registerTenantRoutes } from '../../apps/api/tenants';
import type { Actor } from '../../apps/api/auth';
import type { TenantRepository } from '../../packages/domain/tenants';
import type { WorkspaceContext } from '../../packages/contracts/tenants';
import { AppError } from '../../packages/domain/security';

const actor: Actor = { userId: randomUUID(), workspaceId: randomUUID(), sessionId: randomUUID(), role: 'member' };
const tenantId = randomUUID(), workspaceId = randomUUID(), targetUserId = randomUUID();
const context: WorkspaceContext = { workspaceId, workspaceName: '独立空间', workspaceRole: 'member', tenantId, tenantName: '测试租户', tenantRole: 'member', legacyUnassigned: false };
const apps: ReturnType<typeof Fastify>[] = [];
async function harness(user: Actor | null = actor) {
  const app = Fastify({ logger: false }); apps.push(app); await app.register(cookie);
  app.decorateRequest('actor', null); app.addHook('onRequest', async request => { request.actor = user; });
  const repository = {
    contexts: vi.fn().mockResolvedValue({ platformAdmin: false, currentWorkspaceId: actor.workspaceId, items: [context] }),
    platformList: vi.fn().mockResolvedValue([]), createTenant: vi.fn().mockResolvedValue({ tenant: { id: tenantId }, workspace: { id: workspaceId } }),
    members: vi.fn().mockResolvedValue([]), setMember: vi.fn().mockResolvedValue(undefined), workspaces: vi.fn().mockResolvedValue([]),
    createWorkspace: vi.fn().mockResolvedValue({ id: workspaceId, name: '独立空间', tenantId }), workspaceMembers: vi.fn().mockResolvedValue([]),
    setWorkspaceMember: vi.fn().mockResolvedValue(undefined),
    addMemberByPhone: vi.fn().mockResolvedValue(undefined), renameWorkspace: vi.fn().mockResolvedValue(undefined), workspaceCandidates: vi.fn().mockResolvedValue([]),
    switchWorkspace: vi.fn().mockResolvedValue({ context, token: 'private-session-token', expiresAt: new Date('2030-01-01') }),
  } satisfies TenantRepository;
  registerTenantRoutes(app, repository, true); await app.ready(); return { app, repository };
}
afterEach(async () => { await Promise.all(apps.splice(0).map(app => app.close())); });
describe('租户HTTP合同（注入仓库，不冒充MySQL与权限集成测试）', () => {
  it('手机号添加、候选列表和重命名复用真实会话身份，拒绝多余所有者字段', async()=>{
    const {app,repository}=await harness();
    expect((await app.inject({method:'POST',url:`/api/tenants/${tenantId}/members`,payload:{phone:'13800000000',role:'member'}})).statusCode).toBe(200);
    expect(repository.addMemberByPhone).toHaveBeenCalledWith(expect.objectContaining({userId:actor.userId}),tenantId,'13800000000','member');
    expect((await app.inject(`/api/tenants/${tenantId}/workspaces/${workspaceId}/candidates`)).statusCode).toBe(200);
    expect(repository.workspaceCandidates).toHaveBeenCalledWith(expect.objectContaining({userId:actor.userId}),tenantId,workspaceId);
    expect((await app.inject({method:'PATCH',url:`/api/tenants/${tenantId}/workspaces/${workspaceId}`,payload:{name:'项目 X'}})).statusCode).toBe(200);
    expect(repository.renameWorkspace).toHaveBeenCalledWith(expect.objectContaining({userId:actor.userId}),tenantId,workspaceId,'项目 X');
    expect((await app.inject({method:'POST',url:`/api/tenants/${tenantId}/members`,payload:{phone:'13800000000',userId:targetUserId}})).statusCode).toBe(400);
  });
  it('未登录一律拒绝，列表scope取登录会话不取请求参数', async () => {
    const guest = await harness(null);
    for (const url of ['/api/me/contexts', '/api/platform/tenants', `/api/tenants/${tenantId}/members`]) expect((await guest.app.inject(url)).statusCode).toBe(401);
    expect(guest.repository.contexts).not.toHaveBeenCalled();
    const { app, repository } = await harness();
    expect((await app.inject(`/api/me/contexts?userId=${targetUserId}`)).statusCode).toBe(200);
    expect(repository.contexts).toHaveBeenCalledWith({ userId: actor.userId, workspaceId: actor.workspaceId, sessionId: actor.sessionId });
  });
  it('上下文切换轮换HttpOnly SameSite Cookie，不将token写入JSON', async () => {
    const { app, repository } = await harness();
    const response = await app.inject({ method: 'POST', url: '/api/me/context', payload: { workspaceId } });
    expect(response.statusCode).toBe(200); expect(response.json()).toEqual({ context, resetClientState: true });
    expect(response.body).not.toContain('private-session-token');
    expect(response.headers['set-cookie']).toContain('HttpOnly'); expect(response.headers['set-cookie']).toContain('SameSite=Strict'); expect(response.headers['set-cookie']).toContain('Secure');
    expect(repository.switchWorkspace).toHaveBeenCalledWith({ userId: actor.userId, workspaceId: actor.workspaceId, sessionId: actor.sessionId }, workspaceId);
  });
  it('跨账号切换与未授权目标失败时不覆盖原Cookie', async () => {
    const { app, repository } = await harness();
    expect((await app.inject({ method: 'POST', url: '/api/me/context', payload: { workspaceId, userId: targetUserId } })).statusCode).toBe(400);
    expect(repository.switchWorkspace).not.toHaveBeenCalled();
    repository.switchWorkspace.mockRejectedValueOnce(new AppError(404, '空间不存在', 'WORKSPACE_NOT_FOUND'));
    const failed = await app.inject({ method: 'POST', url: '/api/me/context', payload: { workspaceId } });
    expect(failed.statusCode).toBe(404); expect(failed.headers['set-cookie']).toBeUndefined();
  });
  it('开通租户要求幂等键，只接受已有账号标识，不接收角色提升标记', async () => {
    const { app, repository } = await harness();
    const request = { method: 'POST' as const, url: '/api/platform/tenants', payload: { name: '研发', adminUserId: targetUserId } };
    expect((await app.inject(request)).statusCode).toBe(400);
    expect((await app.inject({ ...request, headers: { 'Idempotency-Key': 'tenant-first' }, payload: { ...request.payload, ownerUserId: actor.userId } })).statusCode).toBe(400);
    const response = await app.inject({ ...request, headers: { 'Idempotency-Key': 'tenant-first' } });
    expect(response.statusCode).toBe(201);
    expect(repository.createTenant).toHaveBeenCalledWith(expect.objectContaining({ userId: actor.userId }), { ...request.payload, workspaceName: '默认空间' }, 'tenant-first');
  });
  it('平台权限与普通空间admin不同，仓库拒绝403保持原错误码', async () => {
    const { app, repository } = await harness({ ...actor, role: 'admin' });
    repository.platformList.mockRejectedValueOnce(new AppError(403, '需要平台管理员', 'PLATFORM_ADMIN_REQUIRED'));
    const response = await app.inject('/api/platform/tenants');
    expect(response.statusCode).toBe(403); expect(response.json().code).toBe('PLATFORM_ADMIN_REQUIRED');
  });
  it('成员与空间管理使用路径对象ID，但操作身份始终来自会话', async () => {
    const { app, repository } = await harness(); const input = { role: 'member', enabled: false };
    expect((await app.inject({ method: 'PUT', url: `/api/tenants/${tenantId}/members/${targetUserId}`, payload: input })).statusCode).toBe(200);
    expect(repository.setMember).toHaveBeenCalledWith(expect.objectContaining({ userId: actor.userId }), tenantId, targetUserId, input);
    expect((await app.inject({ method: 'PUT', url: `/api/tenants/${tenantId}/workspaces/${workspaceId}/members/${targetUserId}`, payload: input })).statusCode).toBe(200);
    expect(repository.setWorkspaceMember).toHaveBeenCalledWith(expect.objectContaining({ userId: actor.userId }), tenantId, workspaceId, targetUserId, input);
    expect((await app.inject({ method: 'POST', url: `/api/tenants/${tenantId}/workspaces`, headers: { 'Idempotency-Key': 'workspace-first' }, payload: { name: '独立空间' } })).statusCode).toBe(201);
    expect(repository.createWorkspace).toHaveBeenCalledWith(expect.objectContaining({ userId: actor.userId }), tenantId, '独立空间', 'workspace-first');
  });
  it('异常不泄漏数据库配置，无法读取时不伪造空租户列表', async () => {
    const { app, repository } = await harness();
    repository.contexts.mockRejectedValueOnce(new Error('mysql://private-user:private-password@db.invalid'));
    const response = await app.inject('/api/me/contexts'); expect(response.statusCode).toBe(503);
    expect(response.json().code).toBe('TENANT_STORAGE_UNAVAILABLE'); expect(response.json()).not.toHaveProperty('items');
    expect(response.body).not.toContain('private-password'); expect(response.body).not.toContain('db.invalid');
  });
});
