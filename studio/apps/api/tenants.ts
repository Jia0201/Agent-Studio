import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z, ZodError } from 'zod';
import type { Database } from '../../packages/database/index';
import type { Env } from '../../packages/domain/env';
import { createTenantSchema, createTenantWorkspaceSchema, setTenantMemberSchema, switchWorkspaceSchema, tenantIdempotencySchema, addTenantMemberSchema, renameTenantWorkspaceSchema } from '../../packages/contracts/tenants';
import { DrizzleTenantRepository } from '../../packages/domain/tenant-repository';
import type { TenantRepository } from '../../packages/domain/tenants';
import { AppError } from '../../packages/domain/security';

function scope(request: FastifyRequest) {
  if (!request.actor) throw new AppError(401, '请登录后继续', 'UNAUTHENTICATED');
  return { userId: request.actor.userId, workspaceId: request.actor.workspaceId, sessionId: request.actor.sessionId };
}
const tenantParams = z.object({ id: z.uuid() });
const memberParams = tenantParams.extend({ userId: z.uuid() });
const workspaceParams = tenantParams.extend({ workspaceId: z.uuid() });

export function registerTenantRoutes(app: FastifyInstance, repository: TenantRepository, secureCookie: boolean) {
  app.register(async routes => {
    routes.setErrorHandler((error, request, reply) => {
      const known = error instanceof AppError, validation = error instanceof ZodError;
      const transport = (error as { statusCode?: number }).statusCode;
      const statusCode = known ? error.statusCode : validation ? 400 : [400, 413, 415].includes(transport ?? 0) ? transport! : 503;
      const code = known ? error.code : statusCode < 500 ? 'INVALID_REQUEST' : 'TENANT_STORAGE_UNAVAILABLE';
      const message = known ? error.message : statusCode < 500 ? '请求格式或字段无效' : '租户数据服务不可用，请检查迁移状态与数据库连接';
      request.log.warn({ requestId: request.id, code, statusCode }, '租户操作未完成');
      return reply.code(statusCode).send({ code, message, requestId: request.id });
    });
    routes.get('/api/me/contexts', request => repository.contexts(scope(request)));
    routes.post('/api/me/context', async (request, reply) => {
      const actor = scope(request), { workspaceId } = switchWorkspaceSchema.parse(request.body);
      const result = await repository.switchWorkspace(actor, workspaceId);
      reply.setCookie('studio_session', result.token, { path: '/', httpOnly: true, sameSite: 'strict', secure: secureCookie, expires: result.expiresAt });
      return { context: result.context, resetClientState: true };
    });
    routes.get('/api/platform/tenants', async request => ({ items: await repository.platformList(scope(request)) }));
    routes.post('/api/platform/tenants', { bodyLimit: 8192 }, async (request, reply) => {
      const actor = scope(request), input = createTenantSchema.parse(request.body);
      const result = await repository.createTenant(actor, input, tenantIdempotencySchema.parse(request.headers['idempotency-key']));
      return reply.code(201).send(result);
    });
    routes.get('/api/tenants/:id/members', async request => ({ items: await repository.members(scope(request), tenantParams.parse(request.params).id) }));
    routes.post('/api/tenants/:id/members',async request=>{const input=addTenantMemberSchema.parse(request.body);await repository.addMemberByPhone(scope(request),tenantParams.parse(request.params).id,input.phone,input.role);return {ok:true};});
    routes.put('/api/tenants/:id/members/:userId', async request => {
      const actor = scope(request), { id, userId } = memberParams.parse(request.params);
      await repository.setMember(actor, id, userId, setTenantMemberSchema.parse(request.body)); return { ok: true };
    });
    routes.get('/api/tenants/:id/workspaces', async request => ({ items: await repository.workspaces(scope(request), tenantParams.parse(request.params).id) }));
    routes.post('/api/tenants/:id/workspaces', async (request, reply) => {
      const actor = scope(request), { id } = tenantParams.parse(request.params), { name } = createTenantWorkspaceSchema.parse(request.body);
      return reply.code(201).send(await repository.createWorkspace(actor, id, name, tenantIdempotencySchema.parse(request.headers['idempotency-key'])));
    });
    routes.get('/api/tenants/:id/workspaces/:workspaceId/members', async request => {
      const actor = scope(request), { id, workspaceId } = workspaceParams.parse(request.params);
      return { items: await repository.workspaceMembers(actor, id, workspaceId) };
    });
    routes.get('/api/tenants/:id/workspaces/:workspaceId/candidates',async request=>{const {id,workspaceId}=workspaceParams.parse(request.params);return {items:await repository.workspaceCandidates(scope(request),id,workspaceId)};});
    routes.patch('/api/tenants/:id/workspaces/:workspaceId',async request=>{const {id,workspaceId}=workspaceParams.parse(request.params);await repository.renameWorkspace(scope(request),id,workspaceId,renameTenantWorkspaceSchema.parse(request.body).name);return {ok:true};});
    routes.put('/api/tenants/:id/workspaces/:workspaceId/members/:userId', async request => {
      const actor = scope(request), { id, workspaceId, userId } = workspaceParams.extend({ userId: z.uuid() }).parse(request.params);
      await repository.setWorkspaceMember(actor, id, workspaceId, userId, setTenantMemberSchema.parse(request.body)); return { ok: true };
    });
  });
}
export function registerTenants(app: FastifyInstance, db: Database, env: Env) {
  registerTenantRoutes(app, new DrizzleTenantRepository(db, env.SESSION_TOKEN_PEPPER), env.APP_ENV === 'production');
}
