import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Database } from '../../../packages/database';
import type { Env } from '../../../packages/domain/env';
import { AppError } from '../../../packages/domain/security';
import { AgentTesting } from '../../../packages/domain/agent-testing';
import { agentTestSuiteSchema, startAgentTestBatchSchema } from '../../../packages/contracts/agent/testing';
export function registerAgentTesting(app: FastifyInstance, db: Database, env: Env) {
  registerAgentTestingRoutes(app, new AgentTesting(db, env));
}
export function registerAgentTestingRoutes(app: FastifyInstance, service: Pick<AgentTesting, 'list' | 'save' | 'start' | 'batch'>) {
  const actor = (request: FastifyRequest) => { if (!request.actor) throw new AppError(401, '请登录', 'UNAUTHENTICATED'); return request.actor; };
  const id = (request: FastifyRequest) => z.object({ id: z.uuid() }).parse(request.params).id;
  const key = (request: FastifyRequest) => z.string().regex(/^[a-zA-Z0-9._:-]{1,120}$/).parse(request.headers['idempotency-key']);
  app.get('/api/agent-applications/:id/test-suites', request => service.list(actor(request), id(request)));
  app.post('/api/agent-test-suites', request => service.save(actor(request), agentTestSuiteSchema.parse(request.body), key(request)));
  app.patch('/api/agent-test-suites/:id', request => service.save(actor(request), agentTestSuiteSchema.parse(request.body), key(request), id(request), z.coerce.number().int().positive().parse(request.headers['if-match'])));
  app.post('/api/agent-test-batches', async (request, reply) => reply.code(202).send(await service.start(actor(request), startAgentTestBatchSchema.parse(request.body), key(request))));
  app.get('/api/agent-test-batches/:id', request => service.batch(actor(request), id(request)));
}
