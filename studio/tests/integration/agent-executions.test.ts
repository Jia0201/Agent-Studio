import { randomUUID } from 'node:crypto';
import { beforeAll, afterAll, describe, expect, it } from 'vitest';
import { and, eq } from 'drizzle-orm';
import { loadEnvironment } from '../../scripts/cli';
import { connectDatabase } from '../../packages/database';
import * as t from '../../packages/database/schema';
import { deploymentSchema } from '../../packages/contracts';
import type { AgentEvent } from '../../packages/contracts/agent';
import { DrizzleAgentApplicationRepository } from '../../packages/domain/agent-application-repository';
import { DrizzleAgentExecutionRepository } from '../../packages/domain/agent-execution-repository';
import { encrypt } from '../../packages/domain/security';
import { createAgentExecutionGrant } from '../../packages/domain/agent-runtime-auth';
import { AgentRuntimeResources } from '../../packages/domain/agent-runtime-resources';
import { DrizzleAgentReleaseRepository } from '../../packages/domain/agent-release-repository';
import Fastify from 'fastify';
import { registerAgentExecutions } from '../../apps/api/agents/executions';
import { startAgentModelServer } from '../fixtures/agent-model-server';
import { agentApplicationHash } from '../../packages/domain/agent-applications';

const env={...loadEnvironment(true),MYSQL_CONNECTION_LIMIT:4,REDIS_KEY_PREFIX:`ai-studio:test:control-${randomUUID()}`,MOCK_PROVIDER_ENABLED:true,AGENT_RUNTIME_ENABLED:true,AGENT_RUNTIME_URL:'',AGENT_RUNTIME_AUTH_KEY:'controlled-load-receipt-only',AGENT_RUNTIME_IMAGE_DIGEST:`sha256:${'a'.repeat(64)}`,AGENT_CONTROL_PLANE_KEY:'controlled-local-test-only-key-123456789'};
const {db,pool}=connectDatabase(env),scope={workspaceId:randomUUID(),userId:randomUUID()},other={...scope,userId:randomUUID()};
const applications=new DrizzleAgentApplicationRepository(db),repo=new DrizzleAgentExecutionRepository(db,env);
const providerId=randomUUID(),credentialId=randomUUID(),deploymentId=randomUUID();
let applicationId:string,versionId:string,eventRunId:string;
// This suite exercises real MySQL control-plane fencing, not Python inference.
// The load receipt is a contract fixture; official loading is independently
// verified by agent-production-path.test.ts against create_app/ChatService.
const loadService=Fastify({logger:false});
let rejectLoads=false;
beforeAll(async()=>{
  loadService.post('/internal/runtime/applications/load',async (request,reply)=>{
    if(rejectLoads)return reply.code(503).send({detail:'CONTROLLED_LOAD_FAILURE'});
    const body=request.body as {applicationVersionId:string;contentHash:string;members:unknown[]};
    return {applicationVersionId:body.applicationVersionId,contentHash:body.contentHash,runtimeDigest:env.AGENT_RUNTIME_IMAGE_DIGEST,framework:'agentscope',frameworkVersion:'2.0.8',constructedMembers:body.members.length,modelCallPerformed:false,resourceConnectionsTested:false};
  });
  env.AGENT_RUNTIME_URL=await loadService.listen({port:0,host:'127.0.0.1'});
  await db.insert(t.users).values({id:scope.userId,phone:`fixture-${scope.userId.slice(0,15)}`,passwordHash:'not-a-login-account'});
  await db.insert(t.users).values({id:other.userId,phone:`fixture-${other.userId.slice(0,15)}`,passwordHash:'not-a-login-account'});
  await db.insert(t.workspaces).values({id:scope.workspaceId,name:'执行合同隔离空间'});
  await db.insert(t.memberships).values([scope,other].map(actor=>({id:randomUUID(),workspaceId:scope.workspaceId,userId:actor.userId,role:'member' as const})));
  await db.insert(t.providers).values({id:providerId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,name:'执行契约专用',protocol:'mock',baseUrl:'http://127.0.0.1:4319/v1'});
  await db.insert(t.credentials).values({id:credentialId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,providerId,alias:'本地测试',ciphertext:encrypt('local-controlled-fixture',env.CREDENTIAL_ENCRYPTION_KEY),mask:'fixture'});
  const config=deploymentSchema.parse({name:'受控模型',providerId,credentialId,model:'controlled-agent-test',capabilities:{operations:['chat'],parameters:['system','temperature','max_tokens','tools']},parameters:{temperature:0,max_tokens:128}});
  await db.insert(t.deployments).values({id:deploymentId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,name:config.name,providerId,credentialId,config});
  const created=await applications.create(scope,{name:'真实执行数据库测试',goal:'只验证控制面，不进行模型调用',kind:'single',templateKey:'single'},randomUUID());applicationId=created.application.id;
  await applications.saveDraft(scope,applicationId,1,{...created.draft.definition,members:created.draft.definition.members.map(m=>({...m,deploymentId,systemPrompt:'只回答受控验证',toolIds:['application_context']}))});
});
afterAll(async()=>{
  try{
    // 仅清理本轮随机独立 owner/workspace；不触及既存账号或运行。
    for(const table of [t.agentEvents,t.agentOperationLedger,t.agentOutbox,t.agentRuntimeExecutions,t.agentRuns,t.agentSessions,t.agentExecutionIdentities,t.agentModelBindings,t.agentMemberVersions,t.agentApplicationVersions,t.agentApplicationDrafts,t.agentApplicationCreationKeys,t.agentApplications,t.agentResourceVersions,t.agentResources])await db.delete(table).where(and(eq(table.workspaceId,scope.workspaceId),eq(table.ownerUserId,scope.userId)));
    await db.delete(t.auditEvents).where(and(eq(t.auditEvents.workspaceId,scope.workspaceId),eq(t.auditEvents.userId,scope.userId)));
    await db.delete(t.businessSessions).where(and(eq(t.businessSessions.workspaceId,scope.workspaceId),eq(t.businessSessions.accountId,scope.userId)));
    await db.delete(t.deployments).where(eq(t.deployments.id,deploymentId));await db.delete(t.credentials).where(eq(t.credentials.id,credentialId));await db.delete(t.providers).where(eq(t.providers.id,providerId));await db.delete(t.users).where(eq(t.users.id,scope.userId));
    await db.delete(t.memberships).where(eq(t.memberships.workspaceId,scope.workspaceId));
    await db.delete(t.workspaces).where(eq(t.workspaces.id,scope.workspaceId));
    await db.delete(t.users).where(eq(t.users.id,other.userId));
  }finally{await loadService.close();await pool.end();}
});
describe('Agent 正式执行仓库：隔离 MySQL 集成',()=>{
  it('运行底座更新后新请求自动加载同一正式配置，失败保留指针，旧幂等请求不迁移',async()=>{
    const releases=new DrizzleAgentReleaseRepository(db,env);
    const created=await applications.create(scope,{name:'底座更新回归',goal:'不调用模型',kind:'single',templateKey:'single'},randomUUID());
    const saved=await applications.saveDraft(scope,created.application.id,1,{...created.draft.definition,members:created.draft.definition.members.map(member=>({...member,deploymentId}))});
    const publication=await releases.publishDraft(scope,created.application.id,saved.draft.revision,0,randomUUID());
    const key=randomUUID(),input={input:'旧运行不应自动重跑'};
    const old=await releases.invoke(scope,publication.deployment.id,input,key);
    await repo.cancel(scope,old.id);
    const digest=env.AGENT_RUNTIME_IMAGE_DIGEST;
    try{
      env.AGENT_RUNTIME_IMAGE_DIGEST=`sha256:${'b'.repeat(64)}`;
      rejectLoads=true;
      expect((await releases.invoke(scope,publication.deployment.id,input,key)).id).toBe(old.id);
      await expect(releases.invoke(scope,publication.deployment.id,{input:'加载失败不创建运行'},randomUUID())).rejects.toMatchObject({code:'RUNTIME_LOAD_FAILED'});
      expect((await releases.list(scope,created.application.id)).deployment).toMatchObject({releaseId:publication.release.id,revision:1});
      rejectLoads=false;
      const next=await Promise.all(['新运行一','新运行二'].map(input=>releases.invoke(scope,publication.deployment.id,{input},randomUUID())));
      for(const run of next){
        expect(run.applicationVersionId).toBe(old.applicationVersionId);
        const [stored]=await db.select().from(t.agentRuns).where(eq(t.agentRuns.id,run.id));
        expect(stored.expectedRuntimeDigest).toBe(env.AGENT_RUNTIME_IMAGE_DIGEST);
        await repo.cancel(scope,run.id);
      }
      const [storedOld]=await db.select().from(t.agentRuns).where(eq(t.agentRuns.id,old.id));
      expect(storedOld.expectedRuntimeDigest).toBe(digest);
      const current=(await releases.list(scope,created.application.id)).deployment!;
      expect(current).toMatchObject({publishedVersion:1,revision:2});
      expect(current.releaseId).not.toBe(publication.release.id);
      expect((await releases.invoke(scope,publication.deployment.id,input,key)).id).toBe(old.id);
    }finally{env.AGENT_RUNTIME_IMAGE_DIGEST=digest;rejectLoads=false;}
  },45000);
  it('编译不可变且幂等，冻结真实参数和成员提示词，不保存明文密钥',async()=>{
    const result=await repo.compile(scope,applicationId,2);versionId=result.versionId;
    expect(await repo.compile(scope,applicationId,2)).toEqual(result);
    const [saved]=await db.select().from(t.agentApplicationVersions).where(eq(t.agentApplicationVersions.id,versionId));
    expect(saved.definition).not.toContain('local-controlled-fixture');
    expect(JSON.parse(saved.definition).members[0]).toMatchObject({systemPrompt:'只回答受控验证',model:{parameters:{temperature:0,max_tokens:128},deploymentVersion:1}});
    await expect(repo.compile(other,applicationId,2)).rejects.toMatchObject({statusCode:404});
    await expect(repo.compile(scope,applicationId,1)).rejects.toMatchObject({code:'REVISION_CONFLICT'});
  });
  it('并发创建同键只有一条Run/Session/Outbox，claim/register只有一方获准',async()=>{
    const key=randomUUID(),input={applicationVersionId:versionId,input:'真实持久化验证'};
    const runs=await Promise.all(Array.from({length:3},()=>repo.createRun(scope,input,key)));
    expect(new Set(runs.map(r=>r.id)).size).toBe(1);const run=runs[0];
    await expect(repo.createRun(scope,{...input,input:'不同内容'},key)).rejects.toMatchObject({code:'IDEMPOTENCY_CONFLICT'});
    expect(await db.select().from(t.agentOutbox).where(eq(t.agentOutbox.runId,run.id))).toHaveLength(1);
    await expect(repo.createRun(scope,{...input,sessionId:run.sessionId},randomUUID())).rejects.toMatchObject({code:'SESSION_BUSY'});
    await expect(repo.getRun(other,run.id)).rejects.toMatchObject({statusCode:404});
    const claims=await Promise.all([repo.claim(run.id),repo.claim(run.id)]);expect(claims.filter(Boolean)).toHaveLength(1);const claim=claims.find(Boolean)!;
    const registrations=await Promise.all([repo.register(run.id,{...claim,runtimeId:'runtime-one',runtimeImageDigest:env.AGENT_RUNTIME_IMAGE_DIGEST}),repo.register(run.id,{...claim,runtimeId:'runtime-two',runtimeImageDigest:env.AGENT_RUNTIME_IMAGE_DIGEST})]);expect(registrations.filter(r=>r.accepted)).toHaveLength(1);
    const snapshot=await repo.snapshot(run.id,claim.leaseEpoch);expect(snapshot.members[0].model.apiKey).toBe('local-controlled-fixture');
    const grant=createAgentExecutionGrant(env.AGENT_CONTROL_PLANE_KEY,run.id,claim.leaseEpoch,claim.runtimeExecutionKey);
    expect((await repo.authorizeExecution(run.id,grant,claim.leaseEpoch)).snapshot.input.text).toBe(input.input);
    await expect(repo.authorizeExecution(run.id,'0'.repeat(64),claim.leaseEpoch)).rejects.toMatchObject({code:'EXECUTION_UNAUTHORIZED'});
    const tool=await repo.invokeApplicationContext(run.id,claim.leaseEpoch,{operationId:'tool-1',input:{}});expect(JSON.parse(tool.text).goal).toBe('只验证控制面，不进行模型调用');expect(await repo.invokeApplicationContext(run.id,claim.leaseEpoch,{operationId:'tool-1',input:{}})).toEqual(tool);
    expect(await db.select().from(t.agentOperationLedger).where(eq(t.agentOperationLedger.runId,run.id))).toHaveLength(1);
    const event:AgentEvent={schemaVersion:'agent-event/0.1.0',eventId:randomUUID(),eventType:'model.delta',runId:run.id,sourceId:'runtime-one',sourceEventId:'event-1',sourceSeq:'1',occurredAt:new Date().toISOString(),completeness:'complete',payload:{text:'结果',authorization:'Bearer local-controlled-fixture'}};
    const ack=await repo.appendEvents(run.id,claim.leaseEpoch,[event]);expect(ack.ackSequence).toBe('1');expect(await repo.appendEvents(run.id,claim.leaseEpoch,[event])).toEqual(ack);
    await expect(repo.appendEvents(run.id,claim.leaseEpoch,[{...event,payload:{text:'被修改'}}])).rejects.toMatchObject({code:'EVENT_HASH_CONFLICT'});
    await expect(repo.appendEvents(run.id,0,[event])).rejects.toMatchObject({code:'STALE_LEASE'});
    expect((await repo.events(scope,run.id,'0')).items[0].payload.authorization).toBe('[已脱敏]');
    const concurrentEvents=Array.from({length:4},(_,i)=>({...event,eventId:randomUUID(),sourceId:`runtime-source-${i}`,sourceEventId:`concurrent-${i}`,sourceSeq:'1',payload:{text:`并发事件${i}`}}));
    await Promise.all(concurrentEvents.map(item=>repo.appendEvents(run.id,claim.leaseEpoch,[item])));
    expect((await repo.events(scope,run.id,'0')).items.map(item=>item.eventSequence)).toEqual(['1','2','3','4','5']);
    await Promise.all(concurrentEvents.map(item=>repo.appendEvents(run.id,claim.leaseEpoch,[item])));
    expect((await repo.events(scope,run.id,'0')).items).toHaveLength(5);
    await repo.cancel(scope,run.id);expect((await repo.heartbeat(run.id,claim.leaseEpoch)).cancelRequested).toBe(true);
    await repo.finish(run.id,claim.leaseEpoch,{status:'succeeded',result:{text:'取消前已经生成完成'}});
    expect(await repo.finish(run.id,claim.leaseEpoch,{status:'succeeded',result:{text:'取消前已经生成完成'}})).toEqual({status:'succeeded'});
    expect(await repo.getRun(scope,run.id)).toMatchObject({status:'succeeded',result:{text:'取消前已经生成完成'},lastSequence:'6'});
    expect((await repo.cancel(scope,run.id)).status).toBe('succeeded');
    expect((await repo.events(scope,run.id,'1')).items).toHaveLength(5);eventRunId=run.id;
    const [session]=await db.select().from(t.agentSessions).where(eq(t.agentSessions.id,run.sessionId));expect(session.activeRunId).toBeNull();
  });
  it('正式SSE端点从MySQL按Last-Event-ID补读，断开读取不触发取消，跨所有者不可读',async()=>{
    const sessionId=randomUUID(),api=Fastify({logger:false});
    await db.insert(t.sessions).values({id:sessionId,workspaceId:scope.workspaceId,userId:scope.userId,tokenHash:randomUUID().replaceAll('-','').padEnd(64,'0'),lastSeenAt:new Date(),expiresAt:new Date(Date.now()+60000)});
    // 仅此接口集成夹具注入认证上下文；生产Cookie验证另由全栈链路验收。
    api.decorateRequest('actor',null);api.addHook('onRequest',async request=>{request.actor={...(request.headers['x-test-owner']==='other'?other:scope),role:'member',sessionId};});
    registerAgentExecutions(api,db,env);
    const base=await api.listen({port:0,host:'127.0.0.1'});
    const read=async(after:string,count:number,runId=eventRunId)=>{
      const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),5000);
      const sequences:string[]=[];
      try{
        const response=await fetch(`${base}/api/agent-runs/${runId}/stream`,{headers:{'Last-Event-ID':after},signal:controller.signal});expect(response.status).toBe(200);
        const reader=response.body!.getReader(),decoder=new TextDecoder();let buffer='';
        while(sequences.length<count){const chunk=await reader.read();if(chunk.done)break;buffer+=decoder.decode(chunk.value,{stream:true});let boundary;while((boundary=buffer.indexOf('\n\n'))>=0){const frame=buffer.slice(0,boundary);buffer=buffer.slice(boundary+2);const matched=/^id: (\d+)$/m.exec(frame);if(matched){expect(frame).toContain('event: agent.event');sequences.push(matched[1]);if(sequences.length===count)break;}}}
        return sequences;
      }finally{clearTimeout(timer);controller.abort();}
    };
    try{
      expect(await read('0',2)).toEqual(['1','2']);
      expect(await read('2',4)).toEqual(['3','4','5','6']);
      expect((await repo.getRun(scope,eventRunId)).status).toBe('succeeded');
      // 终态事件读完后返回 204，停止 EventSource 自动重连与后台数据库轮询。
      expect((await fetch(`${base}/api/agent-runs/${eventRunId}/stream`,{headers:{'Last-Event-ID':'6'}})).status).toBe(204);
      const denied=await fetch(`${base}/api/agent-runs/${eventRunId}/stream`,{headers:{'x-test-owner':'other'}});expect(denied.status).toBe(404);
      const deniedGrant=await fetch(`${base}/internal/agent-runs/${eventRunId}/snapshot`,{headers:{'x-agent-run-id':eventRunId,'x-agent-lease-epoch':'1',authorization:`Bearer ${'0'.repeat(64)}`}});expect(deniedGrant.status).toBe(401);
      const active=await repo.createRun(scope,{applicationVersionId:versionId,input:'断开SSE仍运行'},randomUUID()),claim=(await repo.claim(active.id))!;
      await repo.register(active.id,{...claim,runtimeId:'sse-readonly-test',runtimeImageDigest:env.AGENT_RUNTIME_IMAGE_DIGEST});
      await repo.appendEvents(active.id,claim.leaseEpoch,[{schemaVersion:'agent-event/0.1.0',eventId:randomUUID(),eventType:'model.delta',runId:active.id,sourceId:'sse-test',sourceEventId:'partial',sourceSeq:'1',occurredAt:new Date().toISOString(),completeness:'partial',payload:{text:'尚未结束'}}]);
      expect(await read('0',1,active.id)).toEqual(['1']);expect((await repo.getRun(scope,active.id)).status).toBe('running');
      await repo.cancel(scope,active.id);expect((await repo.heartbeat(active.id,claim.leaseEpoch)).cancelRequested).toBe(true);await repo.finish(active.id,claim.leaseEpoch,{status:'cancelled',result:{text:'尚未结束'}});
      expect((await repo.getRun(scope,active.id)).result?.text).toBe('尚未结束');
    }finally{await api.close();await db.delete(t.sessions).where(eq(t.sessions.id,sessionId));}
  });
  it('未知投递不重派；过期租约会持久结束等待，旧回传不能覆盖',async()=>{
    const run=await repo.createRun(scope,{applicationVersionId:versionId,input:'不得重复提交'},randomUUID()),claim=(await repo.claim(run.id))!;
    await repo.markDispatchUnknown(run.id,claim.leaseEpoch);expect((await repo.getRun(scope,run.id)).status).toBe('unknown');expect(await repo.claim(run.id)).toBeNull();
    const run2=await repo.createRun(scope,{applicationVersionId:versionId,input:'过期租约'},randomUUID()),claim2=(await repo.claim(run2.id))!;
    await repo.register(run2.id,{...claim2,runtimeId:'gone-runtime',runtimeImageDigest:env.AGENT_RUNTIME_IMAGE_DIGEST});
    await db.update(t.agentRuns).set({leaseUntil:new Date(Date.now()-1000)}).where(eq(t.agentRuns.id,run2.id));
    const unrelatedWorker=new DrizzleAgentExecutionRepository(db,{...env,REDIS_KEY_PREFIX:`${env.REDIS_KEY_PREFIX}-other`});
    expect(await unrelatedWorker.reconcileExpired([run2.id])).toBe(0);
    await repo.reconcileExpired([run2.id]);expect((await repo.getRun(scope,run2.id)).errorCode).toBe('RUNTIME_LEASE_EXPIRED');
    await expect(repo.finish(run2.id,claim2.leaseEpoch,{status:'succeeded',result:{text:'迟到'}})).rejects.toMatchObject({code:'FINISH_CONFLICT'});
  });
  it('明确拒绝释放会话并允许新消息，过期回传不覆盖，未知结果不在原会话重放',async()=>{
    const input={applicationVersionId:versionId,input:'本次在执行前被拒绝'},key=randomUUID();
    const failed=await repo.createRun(scope,input,key),claim=(await repo.claim(failed.id))!;
    await repo.markDispatchRejected(failed.id,claim.leaseEpoch+1);
    expect((await repo.getRun(scope,failed.id)).status).toBe('dispatching');
    await repo.markDispatchRejected(failed.id,claim.leaseEpoch);
    expect(await repo.getRun(scope,failed.id)).toMatchObject({status:'failed',errorCode:'RUNTIME_IMAGE_MISMATCH'});
    expect((await repo.createRun(scope,input,key)).id).toBe(failed.id);
    const next=await repo.createRun(scope,{...input,input:'失败后继续',sessionId:failed.sessionId},randomUUID());
    expect(next.id).not.toBe(failed.id);expect(next.sessionId).toBe(failed.sessionId);
    const nextClaim=(await repo.claim(next.id))!;
    await repo.register(next.id,{...nextClaim,runtimeId:'registered',runtimeImageDigest:env.AGENT_RUNTIME_IMAGE_DIGEST});
    await repo.markDispatchRejected(next.id,nextClaim.leaseEpoch);
    expect((await repo.getRun(scope,next.id)).status).toBe('running');
    await repo.finish(next.id,nextClaim.leaseEpoch,{status:'unknown',errorCode:'TOOL_RESULT_UNKNOWN'});
    await expect(repo.createRun(scope,{...input,sessionId:next.sessionId},randomUUID())).rejects.toMatchObject({code:'SESSION_UNRESOLVED'});
    const independent=await repo.createRun(scope,{...input,input:'独立新问题'},randomUUID());
    expect(independent.sessionId).not.toBe(next.sessionId);await repo.cancel(scope,independent.id);
  });
  it('发布资格、固定版本调用、CAS切换及回滚保留原Run快照和幂等结果',async()=>{
    const releases=new DrizzleAgentReleaseRepository(db,env),releaseKey=randomUUID();
    const first=await releases.publish(scope,versionId,releaseKey);expect(await releases.publish(scope,versionId,releaseKey)).toEqual(first);
    await expect(releases.publish(other,versionId,randomUUID())).rejects.toMatchObject({statusCode:404});
    const draft=(await applications.get(scope,applicationId)).draft;
    const saved=await applications.saveDraft(scope,applicationId,draft.revision,{...draft.definition,members:draft.definition.members.map(m=>({...m,systemPrompt:'第二不可变版本'}))});
    const secondVersion=await repo.compile(scope,applicationId,saved.draft.revision);
    // Construction-only publication no longer requires a paid/real Run.
    expect(await releases.publish(scope,secondVersion.versionId,randomUUID())).toMatchObject({validationRunId:null,digestEvidence:'runtime-configuration-loaded'});
    await expect(releases.publish(scope,secondVersion.versionId,releaseKey)).rejects.toMatchObject({code:'IDEMPOTENCY_CONFLICT'});
    const validation=await repo.createRun(scope,{applicationVersionId:secondVersion.versionId,input:'控制面发布资格测试，不调用模型'},randomUUID()),claim=(await repo.claim(validation.id))!;
    await expect(repo.register(validation.id,{...claim,runtimeId:'wrong-build',runtimeImageDigest:`sha256:${'b'.repeat(64)}`})).rejects.toMatchObject({code:'RUNTIME_DIGEST_MISMATCH'});
    await repo.register(validation.id,{...claim,runtimeId:'reported-test-build',runtimeImageDigest:env.AGENT_RUNTIME_IMAGE_DIGEST});
    await repo.finish(validation.id,claim.leaseEpoch,{status:'succeeded',result:{text:'控制面固定版本验收'}});
    const second=await releases.publish(scope,secondVersion.versionId,randomUUID());
    const deployed=await releases.deploy(scope,first.id,0,randomUUID());
    const runOne=await releases.invoke(scope,deployed.id,{input:'第一次发布入口'},randomUUID());
    const [storedOne]=await db.select().from(t.agentRuns).where(eq(t.agentRuns.id,runOne.id));
    expect(storedOne).toMatchObject({applicationVersionId:versionId,releaseId:first.id,deploymentId:deployed.id,triggerType:'published_api',executionIdentityId:first.executionIdentityId,expectedRuntimeDigest:env.AGENT_RUNTIME_IMAGE_DIGEST});
    await expect(releases.deploy(scope,second.id,0,randomUUID())).rejects.toMatchObject({code:'REVISION_CONFLICT'});
    const updateKey=randomUUID();const update=await releases.deploy(scope,second.id,1,updateKey);expect(await releases.deploy(scope,second.id,1,updateKey)).toEqual(update);
    const runKey=randomUUID(),runTwo=await releases.invoke(scope,deployed.id,{input:'第二次发布入口'},runKey);
    expect(runTwo.applicationVersionId).toBe(secondVersion.versionId);
    await releases.deploy(scope,first.id,2,randomUUID(),deployed.id);
    expect((await releases.invoke(scope,deployed.id,{input:'第二次发布入口'},runKey)).id).toBe(runTwo.id);
    const rolled=await releases.invoke(scope,deployed.id,{input:'回滚后的新请求'},randomUUID());expect(rolled.applicationVersionId).toBe(versionId);
    expect((await repo.getRun(scope,runTwo.id)).applicationVersionId).toBe(secondVersion.versionId);
    expect((await releases.list(scope,applicationId)).deployment).toMatchObject({revision:3,releaseId:first.id,observedState:'not_checked'});
    await expect(releases.invoke(other,deployed.id,{input:'跨用户'},randomUUID())).rejects.toMatchObject({statusCode:404});
    await repo.markDispatchUnavailable(runOne.id);expect((await repo.getRun(scope,runOne.id)).errorCode).toBe('AGENT_RUNTIME_UNAVAILABLE');
    for(const run of [runTwo,rolled])await repo.cancel(scope,run.id);
    const previousDigest=env.AGENT_RUNTIME_IMAGE_DIGEST;
    try{
      env.AGENT_RUNTIME_IMAGE_DIGEST=`sha256:${'b'.repeat(64)}`;
      const cutover=await releases.deploy(scope,first.id,3,randomUUID());
      expect(cutover.releaseId).not.toBe(first.id);
      const history=await releases.list(scope,applicationId);
      expect(history.items.find(item=>item.id===cutover.releaseId)).toMatchObject({applicationVersionId:versionId,runtimeDigest:env.AGENT_RUNTIME_IMAGE_DIGEST});
      expect(history.items.find(item=>item.id===first.id)?.runtimeDigest).toBe(previousDigest);
      expect((await repo.getRun(scope,runTwo.id)).applicationVersionId).toBe(secondVersion.versionId);
    }finally{env.AGENT_RUNTIME_IMAGE_DIGEST=previousDigest;}
  });
  it('真实MCP传输执行一次，成功结果持久重放，离线时幂等与unknown仍不访问远端',async()=>{
    const server=await startAgentModelServer(),resources=new AgentRuntimeResources(db,env);let closed=false;
    try{
      const mcp=await resources.create(scope,{name:'只读MCP账本回归',type:'mcp',manifest:{url:'http://127.0.0.1:4319/mcp',transport:'streamable-http',readOnly:true,allowedTools:['inspect_context']}});
      const draft=(await applications.get(scope,applicationId)).draft;
      const saved=await applications.saveDraft(scope,applicationId,draft.revision,{...draft.definition,members:draft.definition.members.map(m=>({...m,mcpConnectionIds:[mcp.versionId]}))});
      const compiled=await repo.compile(scope,applicationId,saved.draft.revision),run=await repo.createRun(scope,{applicationVersionId:compiled.versionId,input:'MCP账本独立回归，无模型调用'},randomUUID()),claim=(await repo.claim(run.id))!;
      await repo.register(run.id,{...claim,runtimeId:'mcp-ledger-test',runtimeImageDigest:env.AGENT_RUNTIME_IMAGE_DIGEST});
      const grant=createAgentExecutionGrant(env.AGENT_CONTROL_PLANE_KEY,run.id,claim.leaseEpoch,claim.runtimeExecutionKey),context=await repo.authorizeExecution(run.id,grant,claim.leaseEpoch);
      const input={name:'inspect_context',arguments:{},operationId:'mcp-success-1'};
      const attempts=await Promise.allSettled(Array.from({length:3},()=>resources.mcp(context,mcp.versionId,'call',input)));
      const success=attempts.find((item):item is PromiseFulfilledResult<Record<string,unknown>>=>item.status==='fulfilled');expect(success).toBeDefined();
      for(const attempt of attempts)if(attempt.status==='rejected')expect(attempt.reason).toMatchObject({code:'TOOL_RESULT_UNKNOWN'});
      expect(server.mcpCalls).toHaveLength(1);
      const [ledger]=await db.select().from(t.agentOperationLedger).where(and(eq(t.agentOperationLedger.runId,run.id),eq(t.agentOperationLedger.operationId,input.operationId)));expect(ledger.status).toBe('succeeded');expect(ledger.resultRef).toBeTruthy();
      const [result]=await db.select().from(t.agentResourceVersions).where(eq(t.agentResourceVersions.id,ledger.resultRef!));expect(result.manifest).toMatchObject({kind:'mcp-result',runId:run.id,operationId:input.operationId,result:success!.value});
      const unknown={name:'inspect_context',arguments:{query:'结果未知'},operationId:'mcp-unknown-1'};
      await db.insert(t.agentOperationLedger).values({id:randomUUID(),workspaceId:scope.workspaceId,ownerUserId:scope.userId,runId:run.id,operationId:unknown.operationId,operationType:'mcp.call',requestHash:agentApplicationHash({resourceVersionId:mcp.versionId,name:unknown.name,arguments:unknown.arguments}),status:'unknown'});
      await server.close();closed=true;
      // 若重放先访问MCP discovery，此处会因服务关闭失败，不能只验证 tools/call 次数。
      expect(await resources.mcp(context,mcp.versionId,'call',input)).toEqual(success!.value);
      await expect(resources.mcp(context,mcp.versionId,'call',{...input,arguments:{different:true}})).rejects.toMatchObject({code:'IDEMPOTENCY_CONFLICT'});
      await expect(resources.mcp(context,mcp.versionId,'call',unknown)).rejects.toMatchObject({code:'TOOL_RESULT_UNKNOWN'});
      await expect(resources.mcp(context,mcp.versionId,'call',{...input,name:'forbidden_tool'})).rejects.toMatchObject({statusCode:403,code:'TOOL_NOT_ALLOWED'});
      await expect(resources.mcp(context,randomUUID(),'call',input)).rejects.toMatchObject({statusCode:404,code:'RESOURCE_NOT_FOUND'});
      expect(server.mcpCalls).toHaveLength(1);
      await repo.cancel(scope,run.id);await repo.finish(run.id,claim.leaseEpoch,{status:'cancelled'});
    }finally{if(!closed)await server.close();}
  });
  it('资源版本真实绑定、内容篡改阻止编译，身份撤销和原地密钥轮换不被忽略',async()=>{
    const resources=new AgentRuntimeResources(db,env),draft=(await applications.get(scope,applicationId)).draft;
    const memberKey=draft.definition.members[0].key;
    const skill=await resources.create(scope,{name:'校验Skill',type:'skill',manifest:{name:'test_skill',description:'限定为已声明指令型Skill',instructions:'这是本次真实版本正文',executionMode:'instruction_only',scriptsDeclared:false}});
    const memory=await resources.create(scope,{name:'校验记忆',type:'memory',manifest:{applicationId,memberKey,text:'只属于本轮独立测试scope'}});
    const saved=await applications.saveDraft(scope,applicationId,draft.revision,{...draft.definition,members:draft.definition.members.map(m=>({...m,skillVersionIds:[skill.versionId],memoryResourceIds:[memory.id],memoryWrite:'off'}))});
    const compiled=await repo.compile(scope,applicationId,saved.draft.revision),run=await repo.createRun(scope,{applicationVersionId:compiled.versionId,input:'读取资源'},randomUUID()),claim=(await repo.claim(run.id))!;
    await repo.register(run.id,{...claim,runtimeId:'resource-test',runtimeImageDigest:env.AGENT_RUNTIME_IMAGE_DIGEST});
    const grant=createAgentExecutionGrant(env.AGENT_CONTROL_PLANE_KEY,run.id,claim.leaseEpoch,claim.runtimeExecutionKey),context=await repo.authorizeExecution(run.id,grant,claim.leaseEpoch);
    expect(context.snapshot.members[0].skillVersionIds).toEqual([skill.versionId]);
    expect((await resources.skill(context,skill.versionId)).instructions).toBe('这是本次真实版本正文');
    expect((await resources.queryMemory(context,memberKey,8)).items[0].text).toBe('只属于本轮独立测试scope');
    await expect(resources.casMemory(context,memberKey,{memoryItemId:memory.id,expectedRevision:1,text:'不得写入',operationId:'forbidden-write'})).rejects.toMatchObject({statusCode:403});
    await db.update(t.agentExecutionIdentities).set({status:'revoked'}).where(eq(t.agentExecutionIdentities.id,claim.executionIdentityId));
    await expect(repo.heartbeat(run.id,claim.leaseEpoch)).rejects.toMatchObject({code:'EXECUTION_REVOKED'});
    await expect(repo.authorizeExecution(run.id,grant,claim.leaseEpoch)).rejects.toMatchObject({code:'EXECUTION_REVOKED'});
    await db.update(t.agentResourceVersions).set({contentHash:'0'.repeat(64)}).where(eq(t.agentResourceVersions.id,skill.versionId));
    await expect(repo.compile(scope,applicationId,saved.draft.revision)).rejects.toMatchObject({code:'RESOURCE_HASH_MISMATCH'});
    await db.update(t.credentials).set({ciphertext:encrypt('rotated-fixture',env.CREDENTIAL_ENCRYPTION_KEY)}).where(eq(t.credentials.id,credentialId));
    await expect(repo.createRun(scope,{applicationVersionId:versionId,input:'旧凭据版本'},randomUUID())).rejects.toMatchObject({code:'CREDENTIAL_VERSION_CHANGED'});
  });
});
