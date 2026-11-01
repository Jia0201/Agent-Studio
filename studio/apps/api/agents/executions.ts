import type { FastifyInstance, FastifyRequest } from 'fastify';
import { z } from 'zod';
import { and, eq } from 'drizzle-orm';
import type { Database } from '../../../packages/database';
import { sessions } from '../../../packages/database';
import type { Env } from '../../../packages/domain/env';
import { AppError } from '../../../packages/domain/security';
import { DrizzleAgentExecutionRepository } from '../../../packages/domain/agent-execution-repository';
import { verifyAgentExecutionGrant } from '../../../packages/domain/agent-runtime-auth';
import { compileAgentSchema, createAgentRunSchema, registerAgentExecutionSchema, agentEventBatchSchema, finishAgentExecutionSchema } from '../../../packages/contracts/agent/executions';

const idOf=(request:FastifyRequest)=>z.object({id:z.uuid()}).parse(request.params).id;
const actor=(request:FastifyRequest)=>{if(!request.actor)throw new AppError(401,'请登录后继续','UNAUTHENTICATED');return request.actor;};
const cursor=z.string().regex(/^(0|[1-9][0-9]{0,18})$/).default('0');

export function registerAgentExecutions(app:FastifyInstance,db:Database,env:Env){
  const repository=new DrizzleAgentExecutionRepository(db,env);
  app.register(async routes=>{
    routes.setErrorHandler((err,request,reply)=>{
      const known=err instanceof AppError,invalid=err instanceof z.ZodError;
      const status=known?err.statusCode:invalid?400:503;
      const code=known?err.code:invalid?'INVALID_REQUEST':'AGENT_STORAGE_UNAVAILABLE';
      const safeMessage=known?err.message:invalid?'Agent 请求字段无效':'Agent 数据服务暂不可用';
      request.log.warn({requestId:request.id,code,status},'Agent 执行请求未完成');
      reply.code(status).send({requestId:request.id,code,stage:'execution',safeMessage,message:safeMessage,retryable:status===503});
    });
    routes.post('/api/agent-applications/:id/compile',async request=>({...await repository.compile(actor(request),idOf(request),compileAgentSchema.parse(request.body).expectedRevision),requestId:request.id}));
    routes.post('/api/agent-runs',async(request,reply)=>{const key=z.string().regex(/^[a-zA-Z0-9._:-]{1,120}$/).parse(request.headers['idempotency-key']);return reply.code(202).send({run:await repository.createRun(actor(request),createAgentRunSchema.parse(request.body),key)});});
    routes.get('/api/agent-runs/:id',async request=>({run:await repository.getRun(actor(request),idOf(request))}));
    routes.get('/api/agent-applications/:id/runs',async request=>({items:await repository.listRuns(actor(request),idOf(request),z.object({sessionId:z.uuid().optional()}).strict().parse(request.query).sessionId)}));
    routes.post('/api/agent-runs/:id/cancel',async request=>({run:await repository.cancel(actor(request),idOf(request))}));
    routes.get('/api/agent-runs/:id/events',async request=>repository.events(actor(request),idOf(request),z.object({after:cursor}).strict().parse(request.query).after));
    routes.get('/api/agent-runs/:id/stream',async(request,reply)=>{
      const scope=actor(request),id=idOf(request),query=z.object({after:cursor}).strict().parse(request.query);
      let after=cursor.parse(request.headers['last-event-id']??query.after),closed=false,delay=400;
      const terminal=new Set(['succeeded','failed','cancelled','timed_out','unknown']);
      const initial=await repository.getRun(scope,id);
      if(terminal.has(initial.status)&&BigInt(after)>=BigInt(initial.lastSequence))return reply.code(204).send();
      reply.hijack();reply.raw.writeHead(200,{'Content-Type':'text/event-stream; charset=utf-8','Cache-Control':'no-cache, no-transform',Connection:'keep-alive','X-Accel-Buffering':'no'});
      reply.raw.on('close',()=>{closed=true;});
      while(!closed){
        try{
          const [session]=await db.select().from(sessions).where(and(eq(sessions.id,scope.sessionId),eq(sessions.userId,scope.userId),eq(sessions.workspaceId,scope.workspaceId)));
          if(!session||session.revoked||session.expiresAt<new Date()||session.lastSeenAt<new Date(Date.now()-1800000))break;
          const batch=await repository.events(scope,id,after);
          for(const event of batch.items){reply.raw.write(`id: ${event.eventSequence}\nevent: agent.event\ndata: ${JSON.stringify(event)}\n\n`);after=event.eventSequence;}
          if(terminal.has(batch.status)&&BigInt(after)>=BigInt(batch.lastSequence))break;
          if(!batch.items.length)reply.raw.write(': keep-alive\n\n');
          delay=batch.items.length?400:Math.min(delay*2,2000);
        }catch{break;}
        await new Promise(resolve=>setTimeout(resolve,delay));
      }
      reply.raw.end();
    });
    const authorize=async(request:FastifyRequest)=>{
      if(!env.AGENT_RUNTIME_ENABLED||!env.AGENT_CONTROL_PLANE_KEY)throw new AppError(503,'Agent 执行服务尚未启用','AGENT_RUNTIME_UNAVAILABLE');
      const id=idOf(request),epoch=cursor.parse(request.headers['x-agent-lease-epoch']);
      if(request.headers['x-agent-run-id']!==id||!Number.isSafeInteger(Number(epoch)))throw new AppError(401,'执行授权无效','EXECUTION_UNAUTHORIZED');
      const context=await repository.grantContext(id),token=request.headers.authorization?.replace(/^Bearer /,'')??'';
      if(context.leaseEpoch!==epoch||!verifyAgentExecutionGrant(token,env.AGENT_CONTROL_PLANE_KEY,id,epoch,context.runtimeExecutionKey))throw new AppError(401,'执行授权无效','EXECUTION_UNAUTHORIZED');
      return {id,epoch:Number(epoch)};
    };
    routes.post('/internal/agent-runs/:id/register',async request=>{const grant=await authorize(request),body=registerAgentExecutionSchema.parse(request.body);if(body.leaseEpoch!==grant.epoch)throw new AppError(409,'执行租约不匹配','STALE_LEASE');return repository.register(grant.id,body);});
    routes.get('/internal/agent-runs/:id/snapshot',async(request,reply)=>{const grant=await authorize(request);reply.header('Cache-Control','no-store');return repository.snapshot(grant.id,grant.epoch);});
    routes.post('/internal/agent-runs/:id/heartbeat',async request=>{const grant=await authorize(request);z.object({}).strict().parse(request.body);return repository.heartbeat(grant.id,grant.epoch);});
    routes.post('/internal/agent-runs/:id/events', {bodyLimit:1024*1024}, async request=>{const grant=await authorize(request);return repository.appendEvents(grant.id,grant.epoch,agentEventBatchSchema.parse(request.body).events);});
    routes.post('/internal/agent-runs/:id/finish',async request=>{const grant=await authorize(request);return repository.finish(grant.id,grant.epoch,finishAgentExecutionSchema.parse(request.body));});
    routes.post('/internal/agent-runs/:id/tools/application_context/invoke',async request=>{const grant=await authorize(request);const body=z.object({operationId:z.string().min(1).max(160),input:z.object({}).strict()}).strict().parse(request.body);return repository.invokeApplicationContext(grant.id,grant.epoch,body);});
  });
  return repository;
}
