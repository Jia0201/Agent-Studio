import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Database } from '../../../packages/database';
import type { Env } from '../../../packages/domain/env';
import { AppError } from '../../../packages/domain/security';
import { mobileRunInputSchema } from '../../../packages/contracts/agent/mobile-home';
import { resolveExperienceCards } from '../../../packages/domain/experience-cards';
import { mobileHomeServices } from '../../../packages/domain/agent-mobile-home';

export function registerMobileHomes(app: FastifyInstance, db: Database, env: Env) { registerMobileHomeRoutes(app, mobileHomeServices(db, env)); app.post('/api/studio/experience/runs/:id/cards',request=>{if(!request.actor)throw new AppError(401,'请登录','UNAUTHENTICATED');return resolveExperienceCards(db,request.actor,z.object({id:z.uuid()}).parse(request.params).id);}); }
export function registerMobileHomeRoutes(app: FastifyInstance, { service, publish, initialize }: ReturnType<typeof mobileHomeServices>) {
  app.register(async routes => {
    const actor = (request: FastifyRequest) => { if (!request.actor) throw new AppError(401, '请登录', 'UNAUTHENTICATED'); return request.actor; };
    const id = (request: FastifyRequest) => z.object({ id: z.uuid() }).parse(request.params).id;
    const key = (request: FastifyRequest) => z.string().regex(/^[a-zA-Z0-9._:-]{1,100}$/).parse(request.headers['idempotency-key']);
    routes.setErrorHandler((error, request, reply) => { const known = error instanceof AppError, invalid = error instanceof z.ZodError; const status = known ? error.statusCode : invalid ? 400 : 503, code = known ? error.code : invalid ? 'INVALID_REQUEST' : 'MOBILE_HOME_UNAVAILABLE', message = known ? error.message : invalid ? '首页字段无效' : '首页服务暂不可用，请使用原提交标识重试'; reply.code(status).send({ code, message, safeMessage: message, requestId: request.id }); });
    routes.post('/api/studio/mobile-homes/initialize', request => initialize(actor(request)));
    routes.get('/api/studio/mobile-homes/:id/published', request => service.published(actor(request), id(request)));
    routes.get('/api/studio/mobile-homes/:id/sessions', request => service.sessions(actor(request), id(request)));
    routes.get('/api/studio/mobile-homes/:id/sessions/:sessionId', request => { const body = z.object({ id: z.uuid(), sessionId: z.uuid() }).parse(request.params); return service.session(actor(request), body.id, body.sessionId); });
    routes.post('/api/studio/mobile-homes/:id/runs', async (request, reply) => reply.code(202).send(await service.invoke(actor(request), id(request), mobileRunInputSchema.parse(request.body), key(request))));
    routes.post('/api/studio/mobile-homes/:id/publish', request => { const body = z.object({ versionId: z.uuid(), expectedRevision: z.number().int().positive() }).strict().parse(request.body); return publish(actor(request), id(request), body.versionId, body.expectedRevision, key(request)); });
  });
}
