import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Database } from '../../../packages/database';
import { designDocumentKindSchema, designDocumentSchema } from '../../../packages/contracts/agent/design-documents';
import { AgentDesignDocuments } from '../../../packages/domain/agent-design-documents';
import { AppError } from '../../../packages/domain/security';
export function registerDesignDocuments(app: FastifyInstance, db: Database) {
  registerDesignDocumentRoutes(app, new AgentDesignDocuments(db));
}
export function registerDesignDocumentRoutes(app: FastifyInstance, service: Pick<AgentDesignDocuments, 'list' | 'save' | 'versions' | 'publish' | 'useTemplate'>) {
  const actor = (request: FastifyRequest) => { if (!request.actor) throw new AppError(401, '请登录', 'UNAUTHENTICATED'); return request.actor; };
  const id = (request: FastifyRequest) => z.object({ id: z.uuid() }).parse(request.params).id;
  const key = (request: FastifyRequest) => z.string().regex(/^[a-zA-Z0-9._:-]{1,120}$/).parse(request.headers['idempotency-key']);
  app.get('/api/studio/design-documents', request => service.list(actor(request), z.object({ kind: designDocumentKindSchema }).parse(request.query).kind));
  app.get('/api/studio/design-documents/:id/versions', request => service.versions(actor(request), id(request)));
  app.post('/api/studio/design-documents', { bodyLimit: 512 * 1024 }, request => service.save(actor(request), designDocumentSchema.parse(request.body), key(request)));
  app.patch('/api/studio/design-documents/:id', { bodyLimit: 512 * 1024 }, request => service.save(actor(request), designDocumentSchema.parse(request.body), key(request), id(request), z.coerce.number().int().positive().parse(request.headers['if-match'])));
  app.post('/api/studio/design-documents/:id/publish', request => { const body = z.object({ versionId: z.uuid(), expectedRevision: z.number().int().positive() }).strict().parse(request.body); return service.publish(actor(request), id(request), body.versionId, body.expectedRevision, key(request)); });
  app.post('/api/studio/design-documents/:id/use-template', request => { const body = z.object({ versionId: z.uuid(), name: z.string().trim().min(1).max(60) }).strict().parse(request.body); return service.useTemplate(actor(request), id(request), body.versionId, body.name, key(request)); });
}
