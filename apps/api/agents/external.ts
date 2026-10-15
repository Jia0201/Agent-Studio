import { randomUUID } from 'node:crypto';
import { Readable } from 'node:stream';
import { setTimeout as delay } from 'node:timers/promises';
import {notifyWorker} from '../../../packages/domain/worker-wakeup';
import type { FastifyInstance } from 'fastify';
import type { Redis } from 'ioredis';
import { z } from 'zod';
import type { Database } from '../../../packages/database';
import type { Env } from '../../../packages/domain/env';
import { AgentApiKeyRepository, createAgentApiKeySchema } from '../../../packages/domain/agent-api-keys';
import { DrizzleAgentReleaseRepository } from '../../../packages/domain/agent-release-repository';
import { DrizzleAgentExecutionRepository } from '../../../packages/domain/agent-execution-repository';
import { AppError, hmac, sha256 } from '../../../packages/domain/security';

export const externalAgentPath = /^\/agent\/chat_stream\/[a-f0-9-]{36}\/[a-f0-9-]{36}$/;
const externalInputSchema = z.object({ input: z.string().trim().min(1).max(50000), sessionId: z.uuid().optional(), after: z.string().regex(/^(0|[1-9][0-9]{0,18})$/).default('0') }).strict();
const terminal = new Set(['succeeded', 'failed', 'cancelled', 'timed_out', 'unknown']);
const sse = (event:string, data:unknown, id?:string) => `${id?`id: ${id}\n`:''}event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;

/** Deliberately do not forward raw model requests, tool payloads or trace events. */
export function publicAgentDelta(event:{eventType:string;payload:Record<string,unknown>}) {
  if(event.eventType!=='agent.output.delta')return null;
  const nested=event.payload.frameworkEvent;
  const delta=typeof event.payload.delta==='string'?event.payload.delta:nested&&typeof nested==='object'&&'delta' in nested? nested.delta:null;
  return typeof delta==='string'?{delta}:null;
}

export function registerAgentExternal(app:FastifyInstance,db:Database,redis:Redis,env:Env){
  const keys=new AgentApiKeyRepository(db,env),releases=new DrizzleAgentReleaseRepository(db,env),executions=new DrizzleAgentExecutionRepository(db,env);
  const rate=async(bucket:string,limit:number)=>{const n=await redis.eval("local n=redis.call('INCR',KEYS[1]);if n==1 then redis.call('EXPIRE',KEYS[1],60) end;return n",1,`${env.REDIS_KEY_PREFIX}:agent-external:${bucket}`);if(Number(n)>limit)throw new AppError(429,'调用过于频繁，请稍后重试','RATE_LIMITED');};
  app.get('/api/agent-api-keys',request=>keys.list(request.actor!));
  app.post('/api/agent-api-keys',{bodyLimit:16384},async(request,reply)=>{await rate(`create:${request.actor!.userId}`,10);return reply.code(201).send(await keys.create(request.actor!,createAgentApiKeySchema.parse(request.body)));});
  app.delete('/api/agent-api-keys/:id',request=>keys.revoke(request.actor!,z.object({id:z.uuid()}).parse(request.params).id));
  app.register(async routes=>{
    routes.setErrorHandler((error,request,reply)=>{const known=error instanceof AppError,invalid=error instanceof z.ZodError;const transport=(error as {statusCode?:number}).statusCode;const status=known?error.statusCode:invalid?400:transport&&[400,413,415].includes(transport)?transport:503;reply.code(status).send({code:known?error.code:status<500?'INVALID_REQUEST':'SERVICE_UNAVAILABLE',message:known?error.message:status<500?'调用字段或请求体无效':'服务暂不可用',requestId:request.id});});
    routes.post('/agent/chat_stream/:workspaceId/:applicationId',{bodyLimit:64*1024},async(request,reply)=>{
      await rate(`ip:${hmac(env.SESSION_TOKEN_PEPPER,request.ip)}`,120);
      if(Object.keys(request.query as object).length)throw new AppError(400,'请在 Authorization 请求头传入密钥，参数使用 JSON 请求体');
      const {workspaceId,applicationId}=z.object({workspaceId:z.uuid(),applicationId:z.uuid()}).parse(request.params);
      const scope=await keys.authorize(request.headers.authorization,workspaceId,applicationId);
      await rate(`key:${scope.tokenId}`,30);
      const {after,...input}=externalInputSchema.parse(request.body);
      const key=z.string().regex(/^[a-zA-Z0-9._:-]{1,120}$/).parse(request.headers['idempotency-key']);
      const published=await releases.list(scope,applicationId);
      if(!published.deployment)throw new AppError(409,'智能体尚未发布','AGENT_NOT_PUBLISHED');
      const leaseId=randomUUID(),leaseKey=`${env.REDIS_KEY_PREFIX}:agent-streams:${scope.tokenId}`;
      const admitted=await redis.eval("redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',ARGV[1]);if redis.call('ZCARD',KEYS[1])>=4 then return 0 end;redis.call('ZADD',KEYS[1],ARGV[2],ARGV[3]);redis.call('EXPIRE',KEYS[1],400);return 1",1,leaseKey,Date.now(),Date.now()+360000,leaseId);
      if(Number(admitted)!==1)throw new AppError(429,'当前 API Key 的流式连接已达上限','CONCURRENCY_LIMIT');
      const abort=new AbortController();
      const releaseLease=()=>{abort.abort();void redis.zrem(leaseKey,leaseId).catch(()=>undefined);};
      reply.raw.once('close',releaseLease);
      try{
        const run=await releases.invoke(scope,published.deployment.id,input,sha256(`external:${scope.tokenId}:${key}`),scope.tokenId);
        void notifyWorker(redis,env);
        reply.type('text/event-stream').header('Cache-Control','no-store').header('X-Accel-Buffering','no');
        async function* stream(){
          let cursor=after;
          try{
            yield sse('run.started',{runId:run.id,sessionId:run.sessionId,applicationVersionId:run.applicationVersionId});
            const deadline=Date.now()+300000;
            while(!abort.signal.aborted&&Date.now()<deadline){
              await keys.authorize(request.headers.authorization,workspaceId,applicationId);
              const batch=await executions.events(scope,run.id,cursor);
              for(const event of batch.items){const delta=publicAgentDelta(event);if(delta)yield sse('message.delta',delta,event.eventSequence);}
              cursor=batch.nextCursor;
              const state=await executions.getRun(scope,run.id);
              if(terminal.has(state.status)&&BigInt(cursor)>=BigInt(state.lastSequence)){
                yield sse(state.status==='succeeded'?'run.completed':'run.failed',{runId:run.id,sessionId:run.sessionId,status:state.status,...(state.status==='succeeded'?{text:state.result?.text??''}:{code:state.errorCode??'RUN_FAILED',message:'运行未成功，请在平台运行记录中查看详情'})},cursor);return;
              }
              // Cursor includes non-public events so resuming never replays a paid call.
              yield sse('run.progress',{runId:run.id,status:state.status},cursor);
              if(batch.items.length<100)await delay(1000,undefined,{signal:abort.signal});
            }
            if(!abort.signal.aborted)yield sse('run.pending',{runId:run.id,sessionId:run.sessionId,message:'使用相同幂等键、原始请求体和 after 游标重新连接；后台运行仍在继续'},cursor);
          }catch(error){if(!abort.signal.aborted)yield sse('stream.error',{code:error instanceof AppError?error.code:'STREAM_UNAVAILABLE',message:'流连接已关闭；请核对授权或使用原幂等键重连'});}
          finally{releaseLease();}
        }
        return reply.send(Readable.from(stream()));
      }catch(error){releaseLease();throw error;}
    });
  });
}
