import type {FastifyInstance} from 'fastify';
import {diagnosticContext} from '../../packages/domain/diagnostics';

export function requestLogSerializer(request:{id?:string;method?:string;url?:string;headers?:unknown}){
  return {id:request.id,method:request.method,path:request.url?.split('?')[0]};
}
export function installRequestDiagnostics(app:FastifyInstance){
  app.addHook('onRequest',(request,reply,done)=>{
    reply.header('X-Request-ID',request.id);
    const start=performance.now(),path=request.url.split('?')[0];
    const timer=setTimeout(()=>{if(!reply.raw.headersSent)request.log.warn({event:'request.waiting',requestId:request.id,path,durationMs:Math.round(performance.now()-start)},'请求仍未返回响应头');},10000);timer.unref();
    reply.raw.once('finish',()=>clearTimeout(timer));
    reply.raw.once('close',()=>{clearTimeout(timer);if(!reply.raw.writableFinished)request.log.warn({event:'request.disconnected',requestId:request.id,path,durationMs:Math.round(performance.now()-start)},'客户端断开，后台操作可能仍在等待');});
    diagnosticContext.run({requestId:request.id,log:request.log},done);
  });
}
