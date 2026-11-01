import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z, ZodError } from 'zod';
import { agentApplicationListQuerySchema, createAgentApplicationSchema, patchAgentDraftSchema } from '../../../packages/contracts/agent/applications';
import { AgentApplicationError, type AgentApplicationRepository } from '../../../packages/domain/agent-applications';
import { DrizzleAgentApplicationRepository } from '../../../packages/domain/agent-application-repository';
import { AppError } from '../../../packages/domain/security';
import type { Database } from '../../../packages/database/index';
import type { Actor } from '../auth';

const actor = (request: FastifyRequest): Actor => {
  if (!request.actor) throw new AgentApplicationError(401, 'UNAUTHENTICATED', '请登录后继续');
  return request.actor;
};
const idOf = (params: unknown) => z.object({ id: z.uuid() }).parse(params).id;
function revisionOf(value: unknown) {
  if (typeof value !== 'string') throw new AgentApplicationError(428, 'REVISION_REQUIRED', '保存配置需要 If-Match 并发校验标识');
  if (!/^(?:[1-9][0-9]*|"[1-9][0-9]*")$/.test(value)) throw new AgentApplicationError(400, 'INVALID_REVISION', 'If-Match 修订号无效');
  return z.number().int().positive().max(2_147_483_646).parse(Number(value.replaceAll('"', '')));
}

/** 独立插件保持 Agent 错误合同，不影响原模型 API。 */
export function registerAgentApplicationRoutes(app: FastifyInstance, repository: AgentApplicationRepository) {
  app.register(async routes => {
    routes.setErrorHandler((error, request, reply) => {
      const known = error instanceof AppError, invalid = error instanceof ZodError;
      const transportStatus = (error as { statusCode?: number }).statusCode;
      const malformed = transportStatus === 400 || transportStatus === 413 || transportStatus === 415;
      const statusCode = known ? error.statusCode : invalid ? 400 : malformed ? transportStatus : 503;
      const code = known ? error.code : invalid || malformed ? 'INVALID_REQUEST' : 'AGENT_STORAGE_UNAVAILABLE';
      const safeMessage = known ? error.message : invalid ? '请求字段无效：' + error.issues.map(issue => issue.path.join('.')).join('、') : malformed ? (transportStatus === 413 ? '配置或请求超出大小限制' : '请求格式无效，请使用 JSON 提交') : 'Agent 数据服务暂不可用，请检查数据库连接与迁移状态';
      const details = error instanceof AgentApplicationError ? error.details : undefined;
      // 不记录草稿、提示词、请求体或数据库连接信息。
      request.log.warn({ requestId: request.id, code, statusCode }, 'Agent 应用请求未完成');
      reply.code(statusCode).send({ requestId: request.id, code, stage: 'application', retryable: statusCode === 503, safeMessage, message: safeMessage, ...(details ? { details } : {}) });
    });
    routes.get('/api/agent-applications', async request => ({
      ...await repository.list(actor(request), agentApplicationListQuerySchema.parse(request.query)), requestId: request.id,
    }));
    routes.post('/api/agent-applications', { bodyLimit: 16_384 }, async (request, reply) => {
      const scope = actor(request), input = createAgentApplicationSchema.parse(request.body);
      const key = z.string().regex(/^[a-zA-Z0-9._:-]{1,120}$/).parse(request.headers['idempotency-key']);
      const result = await repository.create(scope, input, key);
      return reply.code(201).header('ETag', `"${result.draft.revision}"`).send({ ...result, requestId: request.id });
    });
    routes.get('/api/agent-applications/:id', async (request, reply) => {
      const result = await repository.get(actor(request), idOf(request.params));
      return reply.header('ETag', `"${result.draft.revision}"`).send({ ...result, requestId: request.id });
    });
    routes.patch('/api/agent-applications/:id/draft', { bodyLimit: 512 * 1024 }, async (request, reply) => {
      const scope = actor(request), id = idOf(request.params), revision = revisionOf(request.headers['if-match']);
      const { definition, applicationName } = patchAgentDraftSchema.parse(request.body);
      const result = await repository.saveDraft(scope, id, revision, definition, applicationName);
      return reply.header('ETag', `"${result.draft.revision}"`).send({ ...result, requestId: request.id });
    });
  });
}
export function registerAgentApplications(app: FastifyInstance, db: Database) {
  registerAgentApplicationRoutes(app, new DrizzleAgentApplicationRepository(db));
}
