import { randomUUID } from 'node:crypto';
import { and, asc, desc, eq, isNull } from 'drizzle-orm';
import { z } from 'zod';
import type { Database, Transaction } from '../database';
import * as t from '../database/schema';
import { agentApplicationHash as hash, AgentApplicationError, type AgentApplicationScope as Scope } from './agent-applications';
import type { Env } from './env';
import { DrizzleAgentExecutionRepository } from './agent-execution-repository';
import { writeAgentConfigurationFiles } from './agent-config-files';
import { loadAgentPublicationStates } from './agent-publication-state';

export const runtimeLoadEvidenceSchema=z.object({applicationVersionId:z.uuid(),contentHash:z.string().regex(/^[a-f0-9]{64}$/),runtimeDigest:z.string().regex(/^sha256:[a-f0-9]{64}$/),framework:z.literal('agentscope'),frameworkVersion:z.literal('2.0.8'),serviceEntry:z.literal('agentscope.app.create_app').optional(),constructedMembers:z.number().int().min(1).max(32),modelCallPerformed:z.literal(false),resourceConnectionsTested:z.literal(false)}).strict();
type LoadEvidence=z.infer<typeof runtimeLoadEvidenceSchema>;
const releaseSchema=z.object({kind:z.literal('agent-release'),applicationId:z.uuid(),applicationVersionId:z.uuid(),runtimeDigest:z.string().regex(/^sha256:[a-f0-9]{64}$/),executionIdentityId:z.uuid(),validationRunId:z.uuid().nullable(),requestHash:z.string(),digestEvidence:z.enum(['runtime-reported-build','runtime-configuration-loaded']),loadEvidence:runtimeLoadEvidenceSchema.optional()}).strict();
const deploymentSchema=z.object({kind:z.literal('agent-deployment'),applicationId:z.uuid(),releaseId:z.uuid(),idempotencyKey:z.string(),requestHash:z.string(),previousReleaseId:z.uuid().nullable(),action:z.enum(['deploy','rollback']),publishedVersion:z.number().int().positive().optional(),configurationRevision:z.number().int().positive().optional()}).strict();
const fail=(status:number,code:string,message:string)=>new AgentApplicationError(status,code,message);
function stableId(value:unknown){const h=hash(value);return `${h.slice(0,8)}-${h.slice(8,12)}-5${h.slice(13,16)}-a${h.slice(17,20)}-${h.slice(20,32)}`;}

/** 个人受保护发布入口。复用 configuration 版本资源，不等于公网部署或健康检查成功。 */
export class DrizzleAgentReleaseRepository {
  constructor(private readonly db:Database,private readonly env:Env){}
  private async resource(tx:Database|Transaction,scope:Scope,id:string){
    const [row]=await tx.select({resource:t.agentResources,version:t.agentResourceVersions}).from(t.agentResources).innerJoin(t.agentResourceVersions,and(eq(t.agentResourceVersions.resourceId,t.agentResources.id),eq(t.agentResourceVersions.revision,t.agentResources.currentRevision))).where(and(eq(t.agentResources.id,id),eq(t.agentResources.workspaceId,scope.workspaceId),eq(t.agentResources.ownerUserId,scope.userId),eq(t.agentResourceVersions.workspaceId,scope.workspaceId),eq(t.agentResourceVersions.ownerUserId,scope.userId),eq(t.agentResources.type,'configuration'),isNull(t.agentResources.archivedAt)));
    if(!row)throw fail(404,'NOT_FOUND','发布记录不存在');if(hash(row.version.manifest)!==row.version.contentHash)throw fail(409,'RELEASE_HASH_MISMATCH','发布记录内容校验失败');return row;
  }
  private async prepareVersion(scope:Scope,versionId:string):Promise<LoadEvidence>{
    if(!this.env.AGENT_RUNTIME_ENABLED||!this.env.AGENT_RUNTIME_URL||!this.env.AGENT_RUNTIME_AUTH_KEY||!this.env.AGENT_RUNTIME_IMAGE_DIGEST)throw fail(503,'AGENT_RUNTIME_UNAVAILABLE','AgentScope 服务尚未启用，请启动服务后发布');
    const [version]=await this.db.select().from(t.agentApplicationVersions).where(and(eq(t.agentApplicationVersions.id,versionId),eq(t.agentApplicationVersions.workspaceId,scope.workspaceId),eq(t.agentApplicationVersions.ownerUserId,scope.userId)));
    if(!version)throw fail(404,'NOT_FOUND','应用版本不存在');
    const applicationId=version.applicationId;
    const definition=JSON.parse(version.definition) as {templateKey:string;members:{key:string;model:Record<string,unknown>}[]};
    const [workspace]=await this.db.select({tenantId:t.workspaces.tenantId}).from(t.workspaces).where(eq(t.workspaces.id,scope.workspaceId));
    try{await writeAgentConfigurationFiles({tenantId:workspace?.tenantId??null,workspaceId:scope.workspaceId,applicationId,versionId:version.id,stage:'versions',definition});}
    catch{throw fail(503,'CONFIGURATION_FILES_FAILED','发布阶段：生成配置文件失败；原发布版本保持不变');}
    let receipt:LoadEvidence;
    try {
      const response=await fetch(new URL('/internal/runtime/applications/load',this.env.AGENT_RUNTIME_URL),{method:'POST',redirect:'error',signal:AbortSignal.timeout(30000),headers:{'Content-Type':'application/json',Authorization:`Bearer ${this.env.AGENT_RUNTIME_AUTH_KEY}`},body:JSON.stringify({applicationVersionId:version.id,contentHash:version.contentHash,expectedRuntimeDigest:this.env.AGENT_RUNTIME_IMAGE_DIGEST,templateKey:definition.templateKey,members:definition.members.map(member=>({...member,model:{...member.model,apiKey:'publication-no-model-call'}}))})});
      if(!response.ok)throw fail(503,'RUNTIME_LOAD_FAILED','AgentScope 配置加载失败，请检查运行服务及成员模型配置');
      receipt=runtimeLoadEvidenceSchema.parse(await response.json());
      if(receipt.applicationVersionId!==version.id||receipt.contentHash!==version.contentHash||receipt.runtimeDigest!==this.env.AGENT_RUNTIME_IMAGE_DIGEST||receipt.constructedMembers!==definition.members.length)throw new Error('receipt mismatch');
    }catch(cause){if(cause instanceof AgentApplicationError)throw cause;throw fail(503,'RUNTIME_LOAD_FAILED','AgentScope 服务不可用或配置校验失败，原发布入口未改变');}
    return receipt;
  }
  async publishDraft(scope:Scope,applicationId:string,expectedRevision:number,expectedDeploymentRevision:number,key:string){
    const compiled=await new DrizzleAgentExecutionRepository(this.db,this.env).compile(scope,applicationId,expectedRevision);
    const receipt=await this.prepareVersion(scope,compiled.versionId);
    const release=await this.publish(scope,compiled.versionId,key,receipt,expectedRevision);
    const deployment=await this.deploy(scope,release.id,expectedDeploymentRevision,key,undefined,expectedRevision);
    return {release:{...release,version:deployment.publishedVersion},deployment,streamPath:`/agent/chat_stream/${scope.workspaceId}/${applicationId}`};
  }
  async publish(scope:Scope,applicationVersionId:string,key:string,loadEvidence?:LoadEvidence,expectedRevision?:number){
    if(!this.env.AGENT_RUNTIME_IMAGE_DIGEST)throw fail(503,'AGENT_RUNTIME_UNAVAILABLE','尚未配置运行构建标识');
    loadEvidence??=await this.prepareVersion(scope,applicationVersionId);
    const id=stableId(['agent-release',scope.workspaceId,scope.userId,key]),requestHash=hash({applicationVersionId});
    return this.db.transaction(async tx=>{
      await tx.select().from(t.users).where(eq(t.users.id,scope.userId)).for('update');
      const [prior]=await tx.select().from(t.agentResourceVersions).where(eq(t.agentResourceVersions.resourceId,id));
      if(prior){const manifest=releaseSchema.parse(prior.manifest);if(manifest.requestHash!==requestHash)throw fail(409,'IDEMPOTENCY_CONFLICT','发布幂等键已用于另一版本');return {id,...manifest};}
      const [version]=await tx.select().from(t.agentApplicationVersions).where(and(eq(t.agentApplicationVersions.id,applicationVersionId),eq(t.agentApplicationVersions.workspaceId,scope.workspaceId),eq(t.agentApplicationVersions.ownerUserId,scope.userId)));
      if(!version)throw fail(404,'NOT_FOUND','应用版本不存在');
      const [app]=await tx.select().from(t.agentApplications).where(and(eq(t.agentApplications.id,version.applicationId),isNull(t.agentApplications.archivedAt)));if(!app)throw fail(404,'NOT_FOUND','应用已归档');
      const [validated]=await tx.select().from(t.agentRuns).where(and(eq(t.agentRuns.applicationVersionId,applicationVersionId),eq(t.agentRuns.workspaceId,scope.workspaceId),eq(t.agentRuns.ownerUserId,scope.userId),eq(t.agentRuns.status,'succeeded'),eq(t.agentRuns.actualRuntimeDigest,this.env.AGENT_RUNTIME_IMAGE_DIGEST!),eq(t.agentRuns.expectedRuntimeDigest,this.env.AGENT_RUNTIME_IMAGE_DIGEST!))).orderBy(desc(t.agentRuns.completedAt)).limit(1);
      if(!validated&&!loadEvidence)throw fail(409,'RELEASE_NOT_VALIDATED','此版本尚无当前运行构建上的成功执行记录，不能发布');
      if(expectedRevision!==undefined&&app.currentDraftRevision!==expectedRevision)throw fail(409,'REVISION_CONFLICT','配置已被修改，请保存后重新发布');
      if(loadEvidence&&(loadEvidence.applicationVersionId!==version.id||loadEvidence.contentHash!==version.contentHash||loadEvidence.runtimeDigest!==this.env.AGENT_RUNTIME_IMAGE_DIGEST))throw fail(409,'RUNTIME_LOAD_MISMATCH','运行服务加载的配置与发布版本不匹配');
      const executionIdentityId=randomUUID();
      const manifest=releaseSchema.parse({kind:'agent-release',applicationId:version.applicationId,applicationVersionId,runtimeDigest:loadEvidence?.runtimeDigest??validated.actualRuntimeDigest,executionIdentityId,validationRunId:validated?.id??null,requestHash,digestEvidence:loadEvidence?'runtime-configuration-loaded':'runtime-reported-build',...(loadEvidence?{loadEvidence}:{})});
      await tx.insert(t.agentExecutionIdentities).values({id:executionIdentityId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,applicationVersionId,kind:'release',status:'active',grantRevision:1});
      await tx.insert(t.agentResources).values({id,workspaceId:scope.workspaceId,ownerUserId:scope.userId,type:'configuration',name:'发布配置',currentRevision:1});
      await tx.insert(t.agentResourceVersions).values({id:randomUUID(),resourceId:id,workspaceId:scope.workspaceId,ownerUserId:scope.userId,revision:1,schemaVersion:'agent-release/0.1.0',contentHash:hash(manifest),manifest,createdByUserId:scope.userId});
      await tx.insert(t.auditEvents).values({id:randomUUID(),workspaceId:scope.workspaceId,userId:scope.userId,action:'agent.release.created',targetId:id,detail:{applicationVersionId,validationRunId:validated?.id??null,runtimeDigest:manifest.runtimeDigest}});
      return {id,...manifest};
    });
  }
  async list(scope:Scope,applicationId:string){
    const [app]=await this.db.select({id:t.agentApplications.id}).from(t.agentApplications).where(and(eq(t.agentApplications.id,applicationId),eq(t.agentApplications.workspaceId,scope.workspaceId),eq(t.agentApplications.ownerUserId,scope.userId)));if(!app)throw fail(404,'NOT_FOUND','应用不存在');
    const rows=await this.db.select({resource:t.agentResources,version:t.agentResourceVersions}).from(t.agentResources).innerJoin(t.agentResourceVersions,and(eq(t.agentResourceVersions.resourceId,t.agentResources.id),eq(t.agentResourceVersions.revision,t.agentResources.currentRevision))).where(and(eq(t.agentResources.workspaceId,scope.workspaceId),eq(t.agentResources.ownerUserId,scope.userId),eq(t.agentResources.type,'configuration'),isNull(t.agentResources.archivedAt))).orderBy(desc(t.agentResources.createdAt));
    const releases=rows.flatMap(row=>{const parsed=releaseSchema.safeParse(row.version.manifest);return parsed.success&&parsed.data.applicationId===applicationId?[{id:row.resource.id,...parsed.data}]:[];});
    const pointer=rows.find(row=>row.version.manifest.kind==='agent-deployment'&&row.version.manifest.applicationId===applicationId);
    const publication=(await loadAgentPublicationStates(this.db,scope))(applicationId);
    return {streamPath:`/agent/chat_stream/${scope.workspaceId}/${applicationId}`,items:releases.filter(item=>publication.activatedReleases.has(item.id)).map(item=>({...item,version:publication.activatedReleases.get(item.id)!,publishedAt:publication.versions.find(version=>version.id===item.applicationVersionId)!.publishedAt})),deployment:pointer?{id:pointer.resource.id,revision:pointer.resource.currentRevision,...deploymentSchema.parse(pointer.version.manifest),publishedVersion:publication.current?.version,configurationRevision:publication.current?.configurationRevision,desiredState:'active',observedState:'not_checked'}:null};
  }
  async deploy(scope:Scope,releaseId:string,expectedRevision:number,key:string,rollbackId?:string,expectedConfigurationRevision?:number){
    const requestedReleaseId=releaseId;
    const candidate=releaseSchema.parse((await this.resource(this.db,scope,releaseId)).version.manifest);
    if(candidate.runtimeDigest!==this.env.AGENT_RUNTIME_IMAGE_DIGEST){
      // New release identity, same immutable configuration. Never rewrite the
      // old release or attach old Run retries to a different runtime build.
      const replacement=await this.publish(scope,candidate.applicationVersionId,`runtime:${hash([releaseId,this.env.AGENT_RUNTIME_IMAGE_DIGEST])}`);
      releaseId=replacement.id;
    }
    await this.prepareVersion(scope,candidate.applicationVersionId);
    return this.db.transaction(async tx=>{
      await tx.select().from(t.users).where(eq(t.users.id,scope.userId)).for('update');
      const release=releaseSchema.parse((await this.resource(tx,scope,releaseId)).version.manifest);
      const [identity]=await tx.select().from(t.agentExecutionIdentities).where(and(eq(t.agentExecutionIdentities.id,release.executionIdentityId),eq(t.agentExecutionIdentities.status,'active')));if(!identity)throw fail(409,'EXECUTION_REVOKED','发布执行身份已撤销');
      const id=stableId(['agent-deployment',scope.workspaceId,scope.userId,release.applicationId]);
      if(rollbackId&&rollbackId!==id)throw fail(404,'NOT_FOUND','部署指针不存在');
      const requestHash=hash({releaseId:requestedReleaseId,expectedRevision,action:rollbackId?'rollback':'deploy'});
      const history=await tx.select().from(t.agentResourceVersions).where(eq(t.agentResourceVersions.resourceId,id));
      const replay=history.find(v=>v.manifest.idempotencyKey===key);
      if(replay){if(replay.manifest.requestHash!==requestHash)throw fail(409,'IDEMPOTENCY_CONFLICT','部署幂等键已用于不同请求');return {id,revision:replay.revision,...deploymentSchema.parse(replay.manifest),desiredState:'active',observedState:'not_checked'};}
      const [pointer]=await tx.select().from(t.agentResources).where(eq(t.agentResources.id,id));
      if((pointer?.currentRevision??0)!==expectedRevision)throw fail(409,'REVISION_CONFLICT','部署指针已更新，请刷新后重试');
      if(rollbackId&&!history.some(v=>v.manifest.releaseId===requestedReleaseId))throw fail(400,'ROLLBACK_TARGET_INVALID','回滚目标必须是此部署曾使用的发布版本');
      const previous=pointer?history.find(v=>v.revision===pointer.currentRevision):undefined;
      const [app]=await tx.select().from(t.agentApplications).where(and(eq(t.agentApplications.id,release.applicationId),eq(t.agentApplications.workspaceId,scope.workspaceId),eq(t.agentApplications.ownerUserId,scope.userId),isNull(t.agentApplications.archivedAt))).for('update');
      if(!app)throw fail(404,'NOT_FOUND','智能体不存在');
      if(expectedConfigurationRevision!==undefined&&app.currentDraftRevision!==expectedConfigurationRevision)throw fail(409,'REVISION_CONFLICT','配置已被修改，请保存后重新发布；当前正式版保持不变');
      const publication=(await loadAgentPublicationStates(tx,scope))(release.applicationId);
      const existing=publication.versions.find(item=>item.id===release.applicationVersionId);
      const [snapshot]=await tx.select({revision:t.agentApplicationVersions.sourceDraftRevision}).from(t.agentApplicationVersions).where(eq(t.agentApplicationVersions.id,release.applicationVersionId));
      const publishedVersion=existing?.version??publication.versions.length+1;
      const configurationRevision=expectedConfigurationRevision??existing?.configurationRevision??snapshot.revision;
      const previousReleaseId=publication.current?.id===release.applicationVersionId?previous?.manifest.previousReleaseId??null:previous?.manifest.releaseId??null;
      const manifest=deploymentSchema.parse({kind:'agent-deployment',applicationId:release.applicationId,releaseId,idempotencyKey:key,requestHash,previousReleaseId,action:rollbackId?'rollback':'deploy',publishedVersion,configurationRevision}),revision=expectedRevision+1;
      if(pointer)await tx.update(t.agentResources).set({currentRevision:revision}).where(eq(t.agentResources.id,id));else await tx.insert(t.agentResources).values({id,workspaceId:scope.workspaceId,ownerUserId:scope.userId,type:'configuration',name:'个人受保护调用',currentRevision:revision});
      await tx.insert(t.agentResourceVersions).values({id:randomUUID(),workspaceId:scope.workspaceId,ownerUserId:scope.userId,resourceId:id,revision,schemaVersion:'agent-deployment/0.1.0',contentHash:hash(manifest),manifest,createdByUserId:scope.userId});
      await tx.insert(t.auditEvents).values({id:randomUUID(),workspaceId:scope.workspaceId,userId:scope.userId,action:rollbackId?'agent.deployment.rolled_back':'agent.deployment.updated',targetId:id,detail:{releaseId,revision,previousReleaseId:manifest.previousReleaseId}});
      await tx.insert(t.agentOutbox).values({id:randomUUID(),workspaceId:scope.workspaceId,ownerUserId:scope.userId,runId:null,kind:'configuration.published',payload:{applicationId:release.applicationId,applicationVersionId:release.applicationVersionId,revision,queueNamespace:this.env.REDIS_KEY_PREFIX,environment:this.env.APP_ENV},availableAt:new Date(),retryCount:0});
      return {id,revision,...manifest,desiredState:'active',observedState:'not_checked'};
    });
  }
  async invoke(scope:Scope,id:string,input:{input:string;sessionId?:string},key:string,callerTokenId?:string){
    let pointer=await this.resource(this.db,scope,id);
    deploymentSchema.parse(pointer.version.manifest);
    const execution=new DrizzleAgentExecutionRepository(this.db,this.env);
    // Replays return the original Run before any loading or runtime migration.
    const [replay]=await this.db.select().from(t.agentRuns).where(and(eq(t.agentRuns.workspaceId,scope.workspaceId),eq(t.agentRuns.ownerUserId,scope.userId),eq(t.agentRuns.idempotencyKey,key))).limit(1);
    if(replay){
      if(replay.requestHash!==hash({deploymentId:id,sessionId:input.sessionId,input:input.input})||replay.callerTokenId!==(callerTokenId??null))throw fail(409,'IDEMPOTENCY_CONFLICT','幂等键已用于不同运行请求');
      return execution.getRun(scope,replay.id);
    }
    if(input.sessionId){
      // Session identity stays stable; each new Run resolves the current pointer.
      // createRun handles idempotent replay before comparing pointer revisions.
      const [first]=await this.db.select().from(t.agentRuns).where(and(eq(t.agentRuns.sessionId,input.sessionId),eq(t.agentRuns.workspaceId,scope.workspaceId),eq(t.agentRuns.ownerUserId,scope.userId))).orderBy(asc(t.agentRuns.createdAt),asc(t.agentRuns.id)).limit(1);
      if(!first||first.deploymentId!==id||!first.releaseId||first.callerTokenId!==(callerTokenId??null))throw fail(404,'SESSION_NOT_FOUND','当前发布入口下的体验会话不存在');
    }
    // A service update changes the execution build, not the user's official
    // configuration/version. Reuse the existing load -> immutable release ->
    // CAS activation path; never overwrite a historical release or Run digest.
    for(let attempt=0;attempt<3;attempt++){
      const deployment=deploymentSchema.parse(pointer.version.manifest),releaseId=deployment.releaseId;
      const release=releaseSchema.parse((await this.resource(this.db,scope,releaseId)).version.manifest);
      try{
        if(release.runtimeDigest!==this.env.AGENT_RUNTIME_IMAGE_DIGEST){
          await this.deploy(scope,releaseId,pointer.resource.currentRevision,`runtime-cutover:${hash([id,releaseId,pointer.resource.currentRevision,this.env.AGENT_RUNTIME_IMAGE_DIGEST])}`);
          pointer=await this.resource(this.db,scope,id);
          continue;
        }
        return await execution.createRun(scope,{...input,applicationVersionId:release.applicationVersionId},key,{releaseId,deploymentId:id,executionIdentityId:release.executionIdentityId,runtimeDigest:release.runtimeDigest,pointerRevision:pointer.resource.currentRevision,callerTokenId});
      }catch(cause){
        if(!(cause instanceof AgentApplicationError)||!['REVISION_CONFLICT','DEPLOYMENT_CHANGED'].includes(cause.code))throw cause;
        // Another caller/publication won CAS: re-read, never restore our stale pointer.
        pointer=await this.resource(this.db,scope,id);
      }
    }
    throw fail(409,'DEPLOYMENT_CHANGED','发布入口正在切换，请刷新后发送新消息');
  }
}
