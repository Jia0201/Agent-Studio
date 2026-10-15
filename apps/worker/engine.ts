import { randomUUID } from 'node:crypto';
import { Readable } from 'node:stream';
import { and,asc,desc,eq,gt,inArray,isNull,lt,lte,or } from 'drizzle-orm';
import { Queue,Worker } from 'bullmq';
import * as t from '../../packages/database/index';
import { redisOptions,type Env } from '../../packages/domain/env';
import { AppError,decrypt,redact,sha256,createSecretStreamFilter } from '../../packages/domain/security';
import { normalizeUsage } from '../../packages/domain/usage';
import { AssetStore } from '../../packages/domain/assets';
import { execute,pollVideo,type ExecutionContext } from '../../packages/model-executor/index';
import { safeFetch } from '../../packages/model-executor/network';
import { type Json,type Status } from '../../packages/contracts/index';
import { assertWorkspaceExecutionAccess } from '../../packages/domain/tenant-repository';
import { isExecutionScopeRevoked, modelScopeRevocation, modelTerminalStatuses } from '../../packages/domain/tenant-model-execution';
import {consoleDiagnostics as log,diagnosticContext,safeErrorDetails} from '../../packages/domain/diagnostics';
import {WakeupLoop,subscribeWorkerWakeups} from '../../packages/domain/worker-wakeup';

export class Engine{
  queue:Queue;worker?:Worker;private loop?:WakeupLoop;private stopNotifications?:()=>void;private busy=false;private controllers=new Map<string,AbortController>();
  private store:AssetStore;
  constructor(private db:t.Database,private env:Env){this.queue=new Queue('runs',{connection:redisOptions(env),prefix:env.REDIS_KEY_PREFIX});this.queue.on('error',error=>log.error({event:'model.queue.error',error:safeErrorDetails(error)},'模型队列错误'));this.store=new AssetStore(db,env);}
  private async revokeScope(tx:t.Transaction,a:typeof t.attempts.$inferSelect){
    const [current]=await tx.select().from(t.attempts).where(and(eq(t.attempts.id,a.id),eq(t.attempts.workspaceId,a.workspaceId))).for('update');
    if(!current||modelTerminalStatuses.includes(current.status))return;
    const revoked=modelScopeRevocation(current);
    await tx.update(t.attempts).set({...revoked,completedAt:new Date(),leaseUntil:null}).where(eq(t.attempts.id,a.id));
    await tx.update(t.runs).set({status:revoked.status}).where(and(eq(t.runs.id,a.runId),eq(t.runs.workspaceId,a.workspaceId),eq(t.runs.attemptId,a.id)));
    await tx.insert(t.runEvents).values({workspaceId:a.workspaceId,runId:a.runId,attemptId:a.id,type:'run.status',data:{...revoked,code:'EXECUTION_SCOPE_REVOKED',upstreamCancelled:false}});
  }
  private async scopeAllowed(a:typeof t.attempts.$inferSelect,tx?:t.Transaction){
    const db=tx??this.db;
    const [run]=await db.select().from(t.runs).where(and(eq(t.runs.id,a.runId),eq(t.runs.workspaceId,a.workspaceId),eq(t.runs.attemptId,a.id)));
    if(!run)return false;
    try{await assertWorkspaceExecutionAccess(db,run.userId,run.workspaceId);return true;}
    catch(error){if(!isExecutionScopeRevoked(error))throw error;if(tx)await this.revokeScope(tx,a);else await this.db.transaction(write=>this.revokeScope(write,a));this.controllers.get(a.id)?.abort('authorization');return false;}
  }
  private async requireScope(a:typeof t.attempts.$inferSelect){if(!await this.scopeAllowed(a))throw new AppError(403,'执行所属账号已失去租户或空间访问资格','EXECUTION_SCOPE_REVOKED');}
  async event(a:typeof t.attempts.$inferSelect,type:string,data:Json){await this.db.insert(t.runEvents).values({workspaceId:a.workspaceId,runId:a.runId,attemptId:a.id,type,data});}
  async finish(a:typeof t.attempts.$inferSelect,status:Status,error:string|null=null){await this.db.transaction(async tx=>{const [row]=await tx.select().from(t.attempts).where(eq(t.attempts.id,a.id)).for('update');if(!row||['succeeded','failed','cancelled','interrupted','submitting_unknown'].includes(row.status))return;await tx.update(t.attempts).set({status,error,completedAt:new Date(),leaseUntil:null}).where(eq(t.attempts.id,a.id));await tx.update(t.runs).set({status}).where(and(eq(t.runs.id,a.runId),eq(t.runs.attemptId,a.id)));await tx.insert(t.runEvents).values({workspaceId:a.workspaceId,runId:a.runId,attemptId:a.id,type:'run.status',data:{status,error}});if(status==='succeeded'||(status==='failed'&&error?.startsWith('PROVIDER_'))){const [run]=await tx.select().from(t.runs).where(eq(t.runs.id,a.runId));if(run){const endpoint=run.snapshot.endpoint,adapter=endpoint?.adapter??run.snapshot.protocol;await tx.insert(t.modelValidations).values({id:randomUUID(),workspaceId:a.workspaceId,ownerUserId:run.userId,deploymentId:run.snapshot.deploymentId,deploymentVersion:run.snapshot.deploymentVersion,credentialId:run.snapshot.credentialId,operation:run.snapshot.operation,adapter,routeFingerprint:sha256(JSON.stringify({adapter,url:endpoint?.requestUrl??run.snapshot.baseUrl})),status:status==='succeeded'?'succeeded':'failed',errorCode:error?.split('：')[0]});}}});}
  async usage(a:typeof t.attempts.$inferSelect,raw:Json,source:string,eventId:string,revision:number,originalRaw?:Json,unitSources?:Record<string,string>){const usage=normalizeUsage(raw,source);if(originalRaw!==undefined)usage.raw=originalRaw;if(unitSources)usage.unitSources=unitSources;await this.db.transaction(async tx=>{
    await tx.select().from(t.attempts).where(eq(t.attempts.id,a.id)).for('update');
    const history=await tx.select().from(t.usageEvents).where(and(eq(t.usageEvents.attemptId,a.id),eq(t.usageEvents.source,source))).orderBy(t.usageEvents.revision);
    const original=history.find(x=>x.eventId===eventId),same=original?history.filter(x=>x.id===original.id||x.correctionOf===original.id).at(-1):undefined;
    if(same&&(revision<=same.revision||JSON.stringify(same.usage)===JSON.stringify(usage)))return;
    const sameRevision=history.find(x=>x.revision===revision);if(sameRevision){if(JSON.stringify(sameRevision.usage)===JSON.stringify(usage))return;throw new AppError(502,'厂商用量修订序号冲突');}
    const latest=history.at(-1),storedId=original?sha256(eventId)+':r'+revision:eventId;
    await tx.insert(t.usageEvents).values({id:randomUUID(),workspaceId:a.workspaceId,attemptId:a.id,source,eventId:storedId,correctionOf:original?.id??null,revision,usage});
    if(!latest||revision>latest.revision){await tx.update(t.attempts).set({usage}).where(eq(t.attempts.id,a.id));await tx.insert(t.runEvents).values({workspaceId:a.workspaceId,runId:a.runId,attemptId:a.id,type:'usage.updated',data:usage as unknown as Json});}
  });}
  async rateLimitRetry(a:typeof t.attempts.$inferSelect,error:AppError){return this.db.transaction(async tx=>{
    const [current]=await tx.select().from(t.attempts).where(eq(t.attempts.id,a.id)).for('update');const [run]=await tx.select().from(t.runs).where(eq(t.runs.id,a.runId)).for('update');
    if(!current||!run||run.attemptId!==a.id)return 'changed' as const;
    if(!await this.scopeAllowed(current,tx))return 'revoked' as const;
    if(current.status==='cancel_requested'){await tx.update(t.attempts).set({status:'cancelled',error:'已停止厂商限流重试',completedAt:new Date(),leaseUntil:null}).where(eq(t.attempts.id,a.id));await tx.update(t.runs).set({status:'cancelled'}).where(eq(t.runs.id,a.runId));await tx.insert(t.runEvents).values({workspaceId:a.workspaceId,runId:a.runId,attemptId:a.id,type:'run.status',data:{status:'cancelled'}});return 'cancelled' as const;}
    if(!['submitting','running'].includes(current.status))return 'changed' as const;
    const events=await tx.select({id:t.runEvents.id,type:t.runEvents.type}).from(t.runEvents).where(eq(t.runEvents.runId,a.runId)).orderBy(asc(t.runEvents.id));const manualIndex=events.findLastIndex(event=>event.type==='run.manual_retry'),retries=events.slice(manualIndex+1).filter(event=>event.type==='provider.rate_limited').length;
    if(retries>=2)return 'exhausted' as const;
    const retryNumber=retries+1,delayMs=error.retryAfterMs??Math.min(500*2**retries,5000),nextAttemptAt=new Date(Date.now()+delayMs),attemptId=randomUUID();
    await tx.update(t.attempts).set({status:'failed',error:`厂商限流，已安排第 ${retryNumber} 次自动重试`,completedAt:new Date(),leaseUntil:null}).where(eq(t.attempts.id,a.id));
    await tx.insert(t.attempts).values({id:attemptId,workspaceId:a.workspaceId,runId:a.runId,text:''});await tx.update(t.runs).set({attemptId,status:'queued'}).where(eq(t.runs.id,a.runId));
    await tx.insert(t.runEvents).values({workspaceId:a.workspaceId,runId:a.runId,attemptId:a.id,type:'provider.rate_limited',data:{retryNumber,maxRetries:2,delayMs,nextAttemptAt:nextAttemptAt.toISOString()}});await tx.insert(t.outbox).values({id:randomUUID(),workspaceId:a.workspaceId,attemptId,kind:'execute',availableAt:nextAttemptAt});return 'scheduled' as const;
  });}
  private async claim(attemptId:string){return this.db.transaction(async tx=>{const [a]=await tx.select().from(t.attempts).where(eq(t.attempts.id,attemptId)).for('update');if(!a)return null;const [r]=await tx.select().from(t.runs).where(eq(t.runs.id,a.runId));if(!r||r.attemptId!==a.id)return null;
      if(modelTerminalStatuses.includes(a.status))return null;if(!await this.scopeAllowed(a,tx))return null;
      if(a.status==='cancel_requested'&&!a.startedAt){await tx.update(t.attempts).set({status:'cancelled'}).where(eq(t.attempts.id,a.id));await tx.update(t.runs).set({status:'cancelled'}).where(eq(t.runs.id,r.id));return null;}
      const poll=!!a.providerJobId&&['submitted','running'].includes(a.status);
      if(a.status!=='queued'&&!poll)return null;if(a.leaseUntil&&a.leaseUntil>new Date())return null;
      await tx.update(t.attempts).set({status:poll?'running':'submitting',leaseUntil:new Date(Date.now()+45000),startedAt:a.startedAt??new Date()}).where(eq(t.attempts.id,a.id));await tx.update(t.runs).set({status:poll?'running':'submitting'}).where(eq(t.runs.id,r.id));return {a,r,poll};});
  }
  async process(attemptId:string){
    // 只在厂商请求尚未开始前重试数据库连接；进入 submitting 后仍由租约恢复，绝不盲目重放收费请求。
    let claimed:Awaited<ReturnType<Engine['claim']>>=null;
    for(let retry=0;retry<3;retry++){try{claimed=await this.claim(attemptId);break;}catch(error){if(retry===2)throw error;await new Promise(resolve=>setTimeout(resolve,250*2**retry));}}
    if(!claimed)return;const {a,r,poll}=claimed,controller=new AbortController();this.controllers.set(a.id,controller);
    const timeout=setTimeout(()=>controller.abort('timeout'),poll?30000:r.snapshot.operation==='chat'?120000:180000);
    let heartbeatBusy=false;
    const heartbeat=setInterval(()=>{if(heartbeatBusy)return;heartbeatBusy=true;void (async()=>{if(!await this.scopeAllowed(a))return;await this.db.update(t.attempts).set({leaseUntil:new Date(Date.now()+45000)}).where(and(eq(t.attempts.id,a.id),inArray(t.attempts.status,['submitting','running','submitted'])));})().catch(()=>controller.abort('database')).finally(()=>{heartbeatBusy=false;});},10000);
    let received=false,videoSubmitted=false;
    try{
      await this.requireScope(a);
      const [credential]=await this.db.select().from(t.credentials).where(and(eq(t.credentials.id,r.snapshot.credentialId),eq(t.credentials.workspaceId,r.workspaceId)));
      if(!credential||(!poll&&(!credential.enabled||credential.revoked)))throw new AppError(400,'凭据已停用或撤销');const secret=decrypt(credential.ciphertext,this.env.CREDENTIAL_ENCRYPTION_KEY);
      const ctx:ExecutionContext={snapshot:r.snapshot,secret,signal:controller.signal,mockEnabled:this.env.MOCK_PROVIDER_ENABLED,loadAsset:async id=>{await this.requireScope(a);return this.store.get({accountId:r.userId,workspaceId:a.workspaceId},id);}};
      if(poll){await this.poll(ctx,a);return;}
      const mayStart=await this.db.transaction(async tx=>{const [latest]=await tx.select().from(t.attempts).where(eq(t.attempts.id,a.id)).for('update');if(latest.status!=='submitting'||!await this.scopeAllowed(latest,tx))return false;await tx.update(t.attempts).set({status:'running'}).where(eq(t.attempts.id,a.id));await tx.update(t.runs).set({status:'running'}).where(and(eq(t.runs.id,r.id),eq(t.runs.attemptId,a.id)));return true;});
      if(!mayStart){await this.finish(a,'cancelled','提交前已停止');return;}
      await this.event(a,'run.status',{status:'running'});
      let text='',pending='',lastFlush=Date.now(),submitted=false,archiveFailed=false;const textFilter=createSecretStreamFilter([secret]);
      const flush=async()=>{if(!pending)return;text+=pending;const delta=pending;pending='';await this.db.transaction(async tx=>{await tx.update(t.attempts).set({text}).where(eq(t.attempts.id,a.id));await tx.insert(t.runEvents).values({workspaceId:a.workspaceId,runId:a.runId,attemptId:a.id,type:'text.delta',data:{text:delta}});});lastFlush=Date.now();};
      try{for await(const ev of execute(ctx)){
        // 已到达的任务 ID 仍需落库供核对，但不得因此恢复终态或安排下一次查单。
        if(controller.signal.reason==='authorization'&&ev.type!=='submitted')throw new AppError(403,'执行资格已撤销','EXECUTION_SCOPE_REVOKED');
        if(ev.type==='request'){await this.db.update(t.attempts).set({request:ev.data}).where(eq(t.attempts.id,a.id));}
        else if(ev.type==='request-id'){received=true;await this.db.update(t.attempts).set({providerRequestId:redact(ev.requestId,[secret]) as string}).where(eq(t.attempts.id,a.id));}
        else if(ev.type==='delta'){received=true;pending+=textFilter.write(ev.text);if(Date.now()-lastFlush>55)await flush();}
        else if(ev.type==='usage'){received=true;await this.usage(a,redact(ev.raw,[secret]),r.snapshot.protocol,ev.eventId,ev.revision,ev.originalRaw===undefined?undefined:redact(ev.originalRaw,[secret]),ev.unitSources);}
        else if(ev.type==='result'){received=true;await this.db.update(t.attempts).set({result:redact(ev.data,[secret])}).where(eq(t.attempts.id,a.id));await this.event(a,'result.updated',redact(ev.data,[secret]));}
        else if(ev.type==='submitted'){if(!/^[a-zA-Z0-9_-]{1,200}$/.test(ev.jobId)||ev.jobId.includes(secret))throw new AppError(502,'上游任务标识无效','SUBMIT_UNKNOWN');received=true;submitted=true;const accepted=await this.db.transaction(async tx=>{const [current]=await tx.select().from(t.attempts).where(eq(t.attempts.id,a.id)).for('update');if(!current)return false;if(modelTerminalStatuses.includes(current.status)){if(current.error?.startsWith('EXECUTION_SCOPE_REVOKED'))await tx.update(t.attempts).set({providerJobId:ev.jobId}).where(eq(t.attempts.id,a.id));return false;}if(!await this.scopeAllowed(current,tx)){await tx.update(t.attempts).set({providerJobId:ev.jobId}).where(eq(t.attempts.id,a.id));return false;}await tx.update(t.attempts).set({providerJobId:ev.jobId,status:'submitted',leaseUntil:null}).where(eq(t.attempts.id,a.id));await tx.update(t.runs).set({status:'submitted'}).where(and(eq(t.runs.id,r.id),eq(t.runs.attemptId,a.id)));await tx.insert(t.outbox).values({id:randomUUID(),workspaceId:a.workspaceId,attemptId:a.id,kind:'poll',availableAt:new Date(Date.now()+2000)});return true;});if(!accepted)throw new AppError(403,'执行资格已变化，已保留上游任务ID','EXECUTION_SCOPE_REVOKED');videoSubmitted=true;await this.event(a,'run.status',{status:'submitted'});}
        else if(ev.type==='asset'){
          await this.requireScope(a);
          received=true;const owner={accountId:r.userId,workspaceId:a.workspaceId,sessionId:r.snapshot.assetSessionId!,runId:r.id,attemptId:a.id,source:'generated' as const};
          try{if(ev.url){const category=ctx.snapshot.operation==='video'?'videos':'images',reserved=await this.store.reserveRemote(owner,ev.name,ev.url,category);try{const fetched=await safeFetch(ev.url,{signal:controller.signal},ctx.snapshot.protocol==='mock');try{if(!fetched.response.ok||!fetched.response.body)throw new AppError(502,'资产地址不可用');const asset=await this.store.put(owner,Readable.from(fetched.response.body as AsyncIterable<Uint8Array>),'application/octet-stream',ev.name,reserved.id,ev.url);await this.event(a,'artifact.created',asset);}finally{await fetched.close();}}catch{await this.store.archiveFailed(owner,reserved.id);throw new AppError(503,'模型结果地址归档失败，已保存独立重试记录','STORAGE_UNAVAILABLE');}}
            else{const input=ev.bytes??('stream' in ev?ev.stream as Readable:undefined);if(!input)throw new AppError(502,'资产返回为空');const asset=await this.store.put(owner,input,ev.mime,ev.name);await this.event(a,'artifact.created',asset);}}
          catch(error){if(error instanceof AppError&&['STORAGE_UNAVAILABLE','ASSET_QUOTA_EXCEEDED'].includes(error.code)){archiveFailed=true;await this.event(a,'artifact.failed',{message:'模型已返回结果，资产归档失败；重试归档不会重新调用模型'});}else throw error;}
        }
      }}finally{pending+=textFilter.end();await flush();}
      if(!submitted){if(archiveFailed)await this.db.update(t.attempts).set({result:{generationStatus:'succeeded',assetStatus:'archive_failed'}}).where(eq(t.attempts.id,a.id));await this.finish(a,'succeeded',archiveFailed?'模型生成成功，资产归档失败，请单独重试归档':null);}
    }catch(error){if(isExecutionScopeRevoked(error)||controller.signal.reason==='authorization')return;
      const requested=controller.signal.reason==='cancel';if(!requested&&error instanceof AppError&&error.code==='PROVIDER_429'){const retried=await this.rateLimitRetry(a,error);if(retried==='scheduled'||retried==='cancelled'||retried==='changed'||retried==='revoked')return;await this.event(a,'provider.retry_exhausted',{maxRetries:2});}
      const uncertain=(!received||(r.snapshot.operation==='video'&&!videoSubmitted))&&!(error instanceof AppError&&error.code.startsWith('PROVIDER_'));
      const status:Status=requested?'cancelled':uncertain&&!(error instanceof AppError&&error.statusCode===400)?'submitting_unknown':error instanceof AppError&&error.code==='STREAM_INTERRUPTED'?'interrupted':'failed';
      await this.finish(a,status,requested?'已停止本地等待，上游是否继续消耗请核对':status==='submitting_unknown'?'SUBMIT_UNKNOWN：提交结果未知，禁止自动重发，请到厂商侧核对':error instanceof AppError?`${error.code}：${error.message}`:'REQUEST_FAILED：上游调用失败或连接中断');
    }finally{clearTimeout(timeout);clearInterval(heartbeat);this.controllers.delete(a.id);}
  }
  async poll(ctx:ExecutionContext,a:typeof t.attempts.$inferSelect){
    try{await this.requireScope(a);const r=await pollVideo(ctx,a.providerJobId!);
      await this.requireScope(a);
      // 计量与归档分开；failed/cancelled 或对象存储失败也不能抹去上游实际报告的 usage。
      const completed=r.status==='completed'||r.status==='succeeded';
      if(r.usage||(completed&&r.seconds)){
        const [last]=await this.db.select().from(t.usageEvents).where(and(eq(t.usageEvents.attemptId,a.id),eq(t.usageEvents.source,ctx.snapshot.protocol))).orderBy(desc(t.usageEvents.revision)).limit(1);
        const rawUsage=r.usage as Record<string,Json>??{},imageCount=ctx.snapshot.operation!=='video'?rawUsage.output_image_count:undefined;
        await this.usage(a,redact({...rawUsage,...(imageCount!==undefined?{images:imageCount}:{}),...(completed&&ctx.snapshot.operation==='video'&&r.seconds?{video_seconds:r.seconds}:{})},[ctx.secret]),ctx.snapshot.protocol,'async-poll-usage',(last?.revision??0)+1,redact(r.usage??null,[ctx.secret]),imageCount!==undefined?{images:'response.output_image_count'}:completed&&r.seconds?{videoSeconds:'response.seconds'}:undefined);
      }
      if(r.status==='completed'||r.status==='succeeded'){
        await this.db.update(t.attempts).set({result:{generationStatus:'succeeded',assetStatus:'archiving'}}).where(eq(t.attempts.id,a.id));
        const [run]=await this.db.select().from(t.runs).where(eq(t.runs.id,a.runId));const owner={accountId:run.userId,workspaceId:a.workspaceId,sessionId:ctx.snapshot.assetSessionId!,runId:run.id,attemptId:a.id,source:'generated' as const};
        const urls='assetUrls' in r?r.assetUrls:[];
        const adapter=ctx.snapshot.endpoint?.adapter??ctx.snapshot.protocol;
        if(!urls.length&&!(ctx.snapshot.operation==='video'&&!adapter.startsWith('dashscope-'))){await this.db.update(t.attempts).set({result:{generationStatus:'succeeded',assetStatus:'missing_result'}}).where(eq(t.attempts.id,a.id));await this.finish(a,'failed','PROVIDER_RESULT_INVALID：厂商任务已成功，但未返回当前操作可用的资产地址');return;}
        let archiveFailed=false;
        if(urls.length){for(const [index,url] of urls.entries()){const category=ctx.snapshot.operation==='video'?'videos':'images',name=category==='videos'?`video-${index+1}.mp4`:`image-${index+1}.png`,reserved=await this.store.reserveRemote(owner,name,url,category);try{const f=await safeFetch(url,{signal:ctx.signal},ctx.mockEnabled);try{if(!f.response.ok||!f.response.body)throw new AppError(502,'生成资产地址不可用');const asset=await this.store.put(owner,Readable.from(f.response.body as AsyncIterable<Uint8Array>),'application/octet-stream',name,reserved.id,url);await this.event(a,'artifact.created',asset);}finally{await f.close();}}catch{archiveFailed=true;await this.store.archiveFailed(owner,reserved.id).catch(()=>{});await this.event(a,'artifact.failed',{assetId:reserved.id,message:'模型已生成资产，归档失败；可单独重试归档，不会重新调用模型'});}}}
        else{const url=ctx.snapshot.baseUrl.replace(/\/$/,'')+'/videos/'+encodeURIComponent(a.providerJobId!)+'/content';const f=await safeFetch(url,{headers:{Authorization:`Bearer ${ctx.secret}`},signal:ctx.signal},ctx.mockEnabled);try{if(!f.response.ok||!f.response.body)throw new AppError(502,'视频归档失败');const asset=await this.store.put(owner,Readable.from(f.response.body as AsyncIterable<Uint8Array>),'video/mp4','video.mp4');await this.event(a,'artifact.created',asset);}finally{await f.close();}}
        await this.db.update(t.attempts).set({result:{generationStatus:'succeeded',assetStatus:archiveFailed?'archive_failed':'ready'}}).where(eq(t.attempts.id,a.id));await this.finish(a,'succeeded',archiveFailed?'模型生成成功，资产归档失败，请单独重试归档':null);
      }else if(r.status==='failed'||r.status==='cancelled')await this.finish(a,r.status==='failed'?'failed':'cancelled','厂商任务未完成');
      else{if(!['queued','in_progress','running','pending'].includes(r.status)){await this.finish(a,'failed',`PROVIDER_STATUS_UNKNOWN：未知厂商任务状态 ${r.status}`);return;}if(Date.now()-a.createdAt.getTime()>24*3600_000){await this.finish(a,'interrupted','任务超过查单时限，保留上游 ID 供核对');return;}await this.schedulePoll(a,5000);}
    }catch(error){if(isExecutionScopeRevoked(error))return;if(error instanceof AppError&&['STORAGE_UNAVAILABLE','ASSET_QUOTA_EXCEEDED'].includes(error.code)){await this.db.update(t.attempts).set({result:{generationStatus:'succeeded',assetStatus:'archive_failed'}}).where(eq(t.attempts.id,a.id));await this.event(a,'artifact.failed',{message:'视频已生成，归档失败；请单独重试归档，不再次生成'});await this.finish(a,'succeeded','视频生成成功，资产归档失败，请单独重试归档');return;}if(Date.now()-a.createdAt.getTime()>24*3600_000)await this.finish(a,'interrupted','查单超过时限，请核对上游任务');else await this.schedulePoll(a,15000);}
  }
  async schedulePoll(a:typeof t.attempts.$inferSelect,delay:number){await this.db.transaction(async tx=>{const [current]=await tx.select().from(t.attempts).where(eq(t.attempts.id,a.id)).for('update');if(!current||modelTerminalStatuses.includes(current.status)||!await this.scopeAllowed(current,tx))return;await tx.update(t.attempts).set({leaseUntil:null,status:'submitted'}).where(eq(t.attempts.id,a.id));await tx.update(t.runs).set({status:'submitted'}).where(and(eq(t.runs.id,a.runId),eq(t.runs.attemptId,a.id)));await tx.insert(t.outbox).values({id:randomUUID(),workspaceId:a.workspaceId,attemptId:a.id,kind:'poll',availableAt:new Date(Date.now()+delay)});});}
  async cancelSubmitted(attemptId:string){const [a]=await this.db.select().from(t.attempts).where(eq(t.attempts.id,attemptId));if(!a||a.status!=='cancel_requested'||!a.providerJobId)return;if(!await this.scopeAllowed(a))return;const [run]=await this.db.select().from(t.runs).where(and(eq(t.runs.id,a.runId),eq(t.runs.attemptId,a.id)));if(!run?.snapshot.endpoint?.cancelUrlTemplate)return;const [credential]=await this.db.select().from(t.credentials).where(and(eq(t.credentials.id,run.snapshot.credentialId),eq(t.credentials.workspaceId,a.workspaceId)));if(!credential)return;const secret=decrypt(credential.ciphertext,this.env.CREDENTIAL_ENCRYPTION_KEY),adapter=run.snapshot.endpoint.adapter,url=run.snapshot.endpoint.cancelUrlTemplate.replace('{taskId}',encodeURIComponent(a.providerJobId));try{const f=await safeFetch(url,{method:adapter.startsWith('dashscope-')?'POST':'DELETE',headers:{Authorization:`Bearer ${secret}`},signal:AbortSignal.timeout(30000)},adapter==='mock'&&this.env.MOCK_PROVIDER_ENABLED);try{if(!f.response.ok)throw new AppError(502,`厂商取消返回 HTTP ${f.response.status}`);await f.response.body?.cancel();}finally{await f.close();}await this.finish(a,'cancelled','用户已取消上游任务');}catch(error){await this.event(a,'provider.cancel_failed',{message:error instanceof AppError?`${error.code}：${error.message}`:'上游取消失败，继续查询任务状态'});await this.schedulePoll(a,1000);}}
  async tick(){if(this.busy)return;this.busy=true;try{
    const cancelled=await this.db.select().from(t.attempts).where(eq(t.attempts.status,'cancel_requested'));for(const a of cancelled)if(await this.scopeAllowed(a))this.controllers.get(a.id)?.abort('cancel');
    const stale=await this.db.select().from(t.attempts).where(and(inArray(t.attempts.status,['submitting','running','cancel_requested']),lt(t.attempts.leaseUntil,new Date())));for(const a of stale){if(!await this.scopeAllowed(a)||this.controllers.has(a.id))continue;if(a.providerJobId)await this.schedulePoll(a,1000);else await this.finish(a,a.status==='cancel_requested'?'cancelled':'submitting_unknown','执行进程中断，未自动重发厂商请求');}
    const rows=await this.db.select().from(t.outbox).where(and(isNull(t.outbox.deliveredAt),lte(t.outbox.availableAt,new Date(Date.now()+30000)))).orderBy(asc(t.outbox.createdAt)).limit(100);
    for(const row of rows){const [attempt]=await this.db.select().from(t.attempts).where(and(eq(t.attempts.id,row.attemptId),eq(t.attempts.workspaceId,row.workspaceId)));if(attempt&&!modelTerminalStatuses.includes(attempt.status)&&await this.scopeAllowed(attempt))await this.queue.add(row.kind,{attemptId:row.attemptId},{jobId:row.id,delay:Math.max(0,row.availableAt.getTime()-Date.now()),attempts:1,removeOnComplete:{age:86400,count:10000},removeOnFail:{age:86400,count:10000}});await this.db.update(t.outbox).set({deliveredAt:new Date()}).where(eq(t.outbox.id,row.id));}
    if(rows.length===100)this.loop?.wake();
    // Redis 丢失时仅重新安排未开始的运行或已知上游 ID 的查单，不重发未知提交。
    const candidates=await this.db.select().from(t.attempts).where(and(inArray(t.attempts.status,['queued','submitted']),lt(t.attempts.createdAt,new Date(Date.now()-15000)),or(isNull(t.attempts.leaseUntil),lt(t.attempts.leaseUntil,new Date())))).limit(100);
    for(const a of candidates){if(!await this.scopeAllowed(a))continue;const [pending]=await this.db.select().from(t.outbox).where(and(eq(t.outbox.attemptId,a.id),or(isNull(t.outbox.deliveredAt),gt(t.outbox.deliveredAt,new Date(Date.now()-15000))))).limit(1);if(!pending)await this.db.insert(t.outbox).values({id:randomUUID(),workspaceId:a.workspaceId,attemptId:a.id,kind:a.providerJobId?'poll':'execute',availableAt:new Date()});}
  }finally{this.busy=false;}}
  async start(){
    this.loop=new WakeupLoop(()=>this.tick(),error=>log.error({event:'model.tick.failed',error:safeErrorDetails(error)},'模型队列补偿失败'));
    this.stopNotifications=await subscribeWorkerWakeups(this.env,this.loop);
    this.worker=new Worker('runs',job=>diagnosticContext.run({log},()=>job.name==='cancel'?this.cancelSubmitted(job.data.attemptId):this.process(job.data.attemptId)),{connection:{...redisOptions(this.env),maxRetriesPerRequest:null,enableOfflineQueue:true},prefix:this.env.REDIS_KEY_PREFIX,concurrency:8});
    this.worker.on('error',error=>log.error({event:'model.worker.error',error:safeErrorDetails(error)},'模型 Worker 错误'));
    this.worker.on('active',job=>log.info({event:'model.job.active',jobId:job.id,attemptId:job.data.attemptId},'模型任务开始'));
    this.worker.on('completed',job=>{log.info({event:'model.job.completed',jobId:job.id,attemptId:job.data.attemptId},'模型任务处理完成');this.loop?.wake();});
    this.worker.on('failed',(job,error)=>{log.error({event:'model.job.failed',jobId:job?.id,attemptId:job?.data.attemptId,error:safeErrorDetails(error)},'模型任务失败');this.loop?.wake();});
    await this.worker.waitUntilReady();await this.loop.start();
  }
  async close(){this.stopNotifications?.();await this.loop?.close();for(const c of this.controllers.values())c.abort('shutdown');await this.worker?.close();await this.queue.close();this.store.storage.close();}
}
