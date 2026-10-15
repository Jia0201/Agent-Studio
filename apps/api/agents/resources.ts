import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Database } from '../../../packages/database';
import type { Env } from '../../../packages/domain/env';
import { AppError } from '../../../packages/domain/security';
import { DrizzleAgentExecutionRepository } from '../../../packages/domain/agent-execution-repository';
import { AgentRuntimeResources, createAgentResourceSchema } from '../../../packages/domain/agent-runtime-resources';

export function registerAgentResources(app: FastifyInstance, db: Database, env: Env) {
  const executions = new DrizzleAgentExecutionRepository(db, env), resources = new AgentRuntimeResources(db, env);
  app.register(async routes => {
    routes.setErrorHandler((error, request, reply) => {
      const known = error instanceof AppError, invalid = error instanceof z.ZodError;
      const status = known ? error.statusCode : invalid ? 400 : 503;
      const code = known ? error.code : invalid ? 'INVALID_RESOURCE' : 'AGENT_RESOURCE_UNAVAILABLE';
      const message = known ? error.message : invalid ? '资源字段无效' : '资源服务暂不可用';
      request.log.warn({ requestId: request.id, code, status }, 'Agent 资源请求未完成');
      reply.code(status).send({ code, message, safeMessage: message, requestId: request.id });
    });
    const user = (request: FastifyRequest) => { if (!request.actor) throw new AppError(401, '请登录', 'UNAUTHENTICATED'); return request.actor; };
    const execution = async (request: FastifyRequest) => {
      const runId = z.uuid().parse(request.headers['x-agent-run-id']);
      const raw = z.string().regex(/^(0|[1-9][0-9]{0,15})$/).parse(request.headers['x-agent-lease-epoch']);
      const params = request.params as { id?: string };
      if (params.id && params.id !== runId) throw new AppError(401, '执行身份不符', 'EXECUTION_UNAUTHORIZED');
      return executions.authorizeExecution(runId, request.headers.authorization?.replace(/^Bearer /, '') ?? '', Number(raw));
    };
    routes.get('/api/agent-resources', async request => ({ items: await resources.list(user(request)) }));
    routes.post('/api/agent-resources', { bodyLimit: 128 * 1024 }, async (request, reply) => reply.code(201).send(await resources.create(user(request), createAgentResourceSchema.parse(request.body))));
    routes.get('/internal/agent-resources/:versionId/content', async request => resources.skill(await execution(request), z.object({ versionId: z.uuid() }).parse(request.params).versionId));
    const memoryScope = z.object({ workspaceId: z.uuid(), ownerUserId: z.uuid(), applicationVersionId: z.uuid(), memberKey: z.string().min(1).max(80) });
    const checkScope = (context: Awaited<ReturnType<typeof execution>>, scope: z.infer<typeof memoryScope>) => {
      if (context.run.workspaceId !== scope.workspaceId || context.run.ownerUserId !== scope.ownerUserId || context.run.applicationVersionId !== scope.applicationVersionId) throw new AppError(404, '资源不存在', 'RESOURCE_NOT_FOUND');
    };
    routes.post('/internal/agent-memory::query', async request => {
      const input = memoryScope.extend({ sessionId: z.uuid(), queryText: z.string().max(50_000), limit: z.number().int().min(1).max(8) }).strict().parse(request.body), context = await execution(request);
      checkScope(context, input);
      if (input.sessionId !== context.run.sessionId) throw new AppError(404, '会话不存在', 'SESSION_NOT_FOUND');
      // 此策略明确读取成员显式绑定条目，不冒充语义检索或向量召回。
      return resources.queryMemory(context, input.memberKey, input.limit);
    });
    routes.post('/internal/agent-memory::cas', async request => {
      const input = memoryScope.extend({ memoryItemId: z.uuid(), expectedRevision: z.number().int().positive(), text: z.string().max(50_000), operationId: z.string().min(1).max(160) }).strict().parse(request.body), context = await execution(request);
      checkScope(context, input); return resources.casMemory(context, input.memberKey, input);
    });
    routes.post('/internal/agent-runs/:id/mcp/:versionId/list', async request => {
      z.object({}).strict().parse(request.body);
      return resources.mcp(await execution(request), z.object({ id: z.uuid(), versionId: z.uuid() }).parse(request.params).versionId, 'list');
    });
    routes.post('/internal/agent-runs/:id/mcp/:versionId/call', async request => {
      const input = z.object({ name: z.string().min(1).max(80), arguments: z.record(z.string(), z.unknown()), operationId: z.string().min(1).max(160) }).strict().parse(request.body);
      return resources.mcp(await execution(request), z.object({ id: z.uuid(), versionId: z.uuid() }).parse(request.params).versionId, 'call', input);
    });
    routes.get('/internal/agent-runs/:id/checkpoints', async request => resources.checkpoint(await execution(request), z.object({ memberKey: z.string().min(1).max(80) }).strict().parse(request.query).memberKey));
    routes.post('/internal/agent-runs/:id/checkpoints', { bodyLimit: 384 * 1024 }, async request => {
      const input = z.object({ memberKey: z.string().min(1).max(80), frameworkVersion: z.literal('2.0.8'), stateSchemaVersion: z.literal('agentscope-state/2.0.8'), stateJson: z.string().max(256 * 1024), hash: z.string().regex(/^[a-f0-9]{64}$/), boundary: z.literal('reply_completed') }).strict().parse(request.body);
      return resources.saveCheckpoint(await execution(request), input);
    });
  });
}
