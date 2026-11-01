import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import type { Database } from '../../../packages/database';
import type { Env } from '../../../packages/domain/env';
import { AppError } from '../../../packages/domain/security';
import { DrizzleAgentReleaseRepository } from '../../../packages/domain/agent-release-repository';

export function registerAgentReleases(app:FastifyInstance,db:Database,env:Env){
  const repository=new DrizzleAgentReleaseRepository(db,env);
  app.register(async routes=>{
    const actor=(request:FastifyRequest)=>{if(!request.actor)throw new AppError(401,'请登录','UNAUTHENTICATED');return request.actor;};
    const key=(request:FastifyRequest)=>z.string().regex(/^[a-zA-Z0-9._:-]{1,120}$/).parse(request.headers['idempotency-key']);
    const id=(request:FastifyRequest)=>z.object({id:z.uuid()}).parse(request.params).id;
    routes.setErrorHandler((error,request,reply)=>{const known=error instanceof AppError,invalid=error instanceof z.ZodError,status=known?error.statusCode:invalid?400:503,code=known?error.code:invalid?'INVALID_REQUEST':'RELEASE_STORAGE_UNAVAILABLE',message=known?error.message:invalid?'发布字段无效':'发布记录服务暂不可用';reply.code(status).send({code,message,safeMessage:message,requestId:request.id});});
    routes.post('/api/agent-applications/:id/publish',{bodyLimit:16384},async(request,reply)=>{
      const body=z.object({expectedRevision:z.number().int().positive(),expectedDeploymentRevision:z.number().int().min(0)}).strict().parse(request.body);
      return reply.code(201).send(await repository.publishDraft(actor(request),id(request),body.expectedRevision,body.expectedDeploymentRevision,key(request)));
    });
    routes.post('/api/agent-releases',async(request,reply)=>reply.code(201).send(await repository.publish(actor(request),z.object({applicationVersionId:z.uuid()}).strict().parse(request.body).applicationVersionId,key(request))));
    routes.get('/api/agent-applications/:id/releases',async request=>repository.list(actor(request),id(request)));
    const deploySchema=z.object({releaseId:z.uuid(),expectedRevision:z.number().int().min(0)}).strict();
    routes.post('/api/agent-deployments',async request=>{const body=deploySchema.parse(request.body);return repository.deploy(actor(request),body.releaseId,body.expectedRevision,key(request));});
    routes.post('/api/agent-deployments/:id/rollback',async request=>{const body=deploySchema.parse(request.body);return repository.deploy(actor(request),body.releaseId,body.expectedRevision,key(request),id(request));});
    routes.post('/api/agent-deployments/:id/runs',async(request,reply)=>reply.code(202).send({run:await repository.invoke(actor(request),id(request),z.object({input:z.string().min(1).max(50000),sessionId:z.uuid().optional()}).strict().parse(request.body),key(request))}));
  });
}
