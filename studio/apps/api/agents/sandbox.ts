import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Database } from '../../../packages/database';
import type { Env } from '../../../packages/domain/env';
import { AppError } from '../../../packages/domain/security';
import { MinioStorage, type StorageService } from '../../../packages/domain/storage';
import { AgentSandboxRepository } from '../../../packages/domain/agent-sandbox-repository';
import { DrizzleAgentExecutionRepository } from '../../../packages/domain/agent-execution-repository';
import { sandboxError } from '../../../packages/domain/agent-sandbox';
import { createSandboxPackageSchema, sandboxPolicyInputSchema, sandboxInvokeSchema, sandboxEventSchema, sandboxFinishSchema, sandboxArtifactSchema } from '../../../packages/contracts/agent/sandbox';

type Repository = Pick<AgentSandboxRepository, 'listPolicies' | 'createPolicy' | 'revokePolicy' | 'createPackage' | 'getPackage' | 'describe' | 'reserve' | 'claim' | 'event' | 'artifact' | 'finish' | 'unknown' | 'result' | 'asset'>;
type Authorizer = Pick<DrizzleAgentExecutionRepository, 'authorizeExecution'>;
type Dependencies = { repository: Repository; executions: Authorizer; dispatch: (executionId: string, grantToken: string, timeoutSeconds: number) => Promise<void>; configured: () => boolean };

function brokerConfig(env: Env) {
  const endpoint = env.SKILL_SANDBOX_URL, key = env.SKILL_SANDBOX_AUTH_KEY;
  if (!endpoint || !key || key.length < 32) throw sandboxError(503, 'SANDBOX_NOT_CONFIGURED', 'Linux 沙箱服务尚未配置，不会回退到宿主执行');
  const url = new URL(endpoint);
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.search || url.hash || !['', '/'].includes(url.pathname))
    throw sandboxError(503, 'SANDBOX_URL_INVALID', '沙箱内网服务地址无效');
  return { url, key };
}
async function dispatch(env: Env, executionId: string, grantToken: string, timeoutSeconds: number) {
  const { url, key } = brokerConfig(env);
  // 目的地来自运维环境变量，不接受上传包提供的 URL，不转发浏览器 Cookie 或模型密钥。
  const response = await fetch(new URL('/internal/sandbox/execute', url), { method: 'POST', redirect: 'error', signal: AbortSignal.timeout((timeoutSeconds + 60) * 1000), headers: { authorization: `Bearer ${key}`, 'content-type': 'application/json' }, body: JSON.stringify({ executionId, grantToken }) });
  await response.body?.cancel();
  if (!response.ok) throw sandboxError(503, 'SANDBOX_DISPATCH_UNKNOWN', '沙箱返回未知，禁止自动重复执行');
}

/** 可注入受控测试端点；正式注册始终使用 Drizzle 与 MinIO，不提供静态回退。 */
export function registerAgentSandbox(app: FastifyInstance, db: Database, env: Env, storage?: StorageService, testDependencies?: Dependencies) {
  const ownedStorage = !storage && !testDependencies ? new MinioStorage(env) : null;
  const dependencies: Dependencies = testDependencies ?? {
    repository: new AgentSandboxRepository(db, env, storage ?? ownedStorage!),
    executions: new DrizzleAgentExecutionRepository(db, env), dispatch: (...args) => dispatch(env, ...args),
    configured: () => { brokerConfig(env); return true; },
  };
  if (ownedStorage) app.addHook('onClose', async () => ownedStorage.close());
  app.register(async routes => {
    routes.addHook('onSend', async (_request, reply, payload) => { reply.header('Cache-Control', 'private, no-store'); return payload; });
    routes.setErrorHandler((error, request, reply) => {
      const invalid = error instanceof z.ZodError, known = error instanceof AppError;
      const status = invalid ? 400 : known ? error.statusCode : 503;
      const code = invalid ? 'SANDBOX_INVALID_REQUEST' : known ? error.code : 'SANDBOX_UNAVAILABLE';
      const message = invalid ? '沙箱请求字段无效' : known ? error.message : '沙箱服务暂不可用';
      request.log.warn({ requestId: request.id, status, code }, '沙箱操作未完成');
      reply.code(status).send({ code, message, safeMessage: message, requestId: request.id });
    });
    const user = (request: FastifyRequest) => { if (!request.actor) throw sandboxError(401, 'UNAUTHENTICATED', '请登录'); return request.actor; };
    const token = (request: FastifyRequest) => /^Bearer (\S+)$/.exec(request.headers.authorization ?? '')?.[1] ?? '';
    const execution = async (request: FastifyRequest) => {
      const runId = z.uuid().parse(request.headers['x-agent-run-id']);
      const epoch = z.string().regex(/^[1-9][0-9]{0,15}$/).parse(request.headers['x-agent-lease-epoch']);
      const route = request.params as { id?: string };
      if (route.id && route.id !== runId) throw sandboxError(401, 'EXECUTION_UNAUTHORIZED', '执行身份不符');
      return dependencies.executions.authorizeExecution(runId, token(request), Number(epoch));
    };
    const executionId = (request: FastifyRequest) => z.object({ executionId: z.uuid() }).parse(request.params).executionId;
    const repo = dependencies.repository;
    routes.get('/api/agent-sandbox/policies', async request => ({ items: await repo.listPolicies(user(request)) }));
    routes.post('/api/agent-sandbox/policies', async (request, reply) => reply.code(201).send(await repo.createPolicy(user(request), sandboxPolicyInputSchema.parse(request.body))));
    routes.delete('/api/agent-sandbox/policies/:id', async request => repo.revokePolicy(user(request), z.object({ id: z.uuid() }).parse(request.params).id));
    routes.post('/api/agent-skill-packages', { bodyLimit: 3_200_000 }, async (request, reply) => reply.code(201).send(await repo.createPackage(user(request), createSandboxPackageSchema.parse(request.body))));
    routes.get('/api/agent-skill-packages/:versionId', async (request, reply) => reply.header('Cache-Control', 'private, no-store').send(await repo.getPackage(user(request), z.object({ versionId: z.uuid() }).parse(request.params).versionId)));
    routes.get('/api/agent-sandbox/executions/:executionId', async request => repo.result(user(request), executionId(request)));
    routes.get('/api/agent-sandbox/assets/:id/content', async (request, reply) => {
      const result = await repo.asset(user(request), z.object({ id: z.uuid() }).parse(request.params).id);
      return reply.header('Cache-Control', 'private, no-store').header('X-Content-Type-Options', 'nosniff').header('Content-Disposition', `attachment; filename="sandbox-output.bin"; filename*=UTF-8''${encodeURIComponent(result.name)}`).type('application/octet-stream').send(result.bytes);
    });
    routes.get('/internal/agent-skill-packages/:versionId/content', async request => repo.describe(await execution(request), z.object({ versionId: z.uuid() }).parse(request.params).versionId));
    routes.post('/internal/agent-runs/:id/skills/:versionId/invoke', { bodyLimit: 80_000 }, async request => {
      const context = await execution(request), { versionId } = z.object({ id: z.uuid(), versionId: z.uuid() }).parse(request.params);
      const input = sandboxInvokeSchema.parse(request.body);
      if (!dependencies.configured()) throw sandboxError(503, 'SANDBOX_NOT_CONFIGURED', 'Linux 沙箱服务尚未配置');
      const reserved = await repo.reserve(context, versionId, input);
      if (reserved.created) {
        try { await dependencies.dispatch(reserved.execution.id, reserved.grantToken, reserved.execution.spec.timeoutSeconds); }
        catch { await repo.unknown(reserved.execution.id); }
      }
      return repo.result({ userId: context.run.ownerUserId, workspaceId: context.run.workspaceId }, reserved.execution.id);
    });
    routes.post('/internal/skill-executions/:executionId/claim', async request => {
      z.object({}).strict().parse(request.body); return repo.claim(executionId(request), token(request));
    });
    routes.post('/internal/skill-executions/:executionId/events', async request => repo.event(executionId(request), token(request), sandboxEventSchema.parse(request.body)));
    routes.post('/internal/skill-executions/:executionId/artifacts', { bodyLimit: 1_500_000 }, async request => repo.artifact(executionId(request), token(request), sandboxArtifactSchema.parse(request.body)));
    routes.post('/internal/skill-executions/:executionId/finish', { bodyLimit: 6_500_000 }, async request => repo.finish(executionId(request), token(request), sandboxFinishSchema.parse(request.body)));
  });
}
