import{randomUUID}from'node:crypto';
import {and, asc, desc, eq, gt, inArray, isNull, lt, sql}from 'drizzle-orm';
import type {AnyMySqlColumn}from 'drizzle-orm/mysql-core';
import type {Database, Transaction}from '../database/index';
import * as t from '../database/schema';
import { agentDraftDefinitionSchema}from '../contracts/agent/applications';
import {frozenAgentSnapshotSchema, type FrozenAgentSnapshot, type AgentRunView} from '../contracts/agent/executions';
import { authorizedAgentSnapshotSchema}from '../contracts/agent/execution-wire';
import type {AgentEvent, AgentRunStart}from '../contracts/agent';
import type {Json, ParameterSettings}from '../contracts';
import type {Env}from './env';
import {AgentApplicationError, agentApplicationHash as hash, type AgentApplicationScope as Scope}from './agent-applications';
import {legacyParameterDefinitions, publicParameterDefinitions, resolveParameterSettings} from './parameter-settings';
import {resolveEndpoint, serializeChatParameters}from '../model-executor';
import {validateUrl}from '../model-executor/network';
import {decrypt, redact, sha256 }from './security';
import { verifyAgentExecutionGrant}from './agent-runtime-auth';
import {skillManifestSchema, mcpManifestSchema, memoryManifestSchema}from './agent-runtime-resources';
import {assertWorkspaceExecutionAccess}from './tenant-repository';
import {agentModelSupport}from './agent-model-support';
import {validateSandboxResource} from './agent-sandbox-repository';

type Tx = Database | Transaction;
type Run = typeof t.agentRuns.$inferSelect;
type Compiled = { goal:string; templateKey: FrozenAgentSnapshot['templateKey']; members: FrozenAgentSnapshot['members'];presentation?:FrozenAgentSnapshot['presentation'] };
type Finish = {status: 'succeeded'|'failed'|'cancelled'|'unknown'; result?:{text:string}; errorCode?:string; safeMessage?:string};
const compilerVersion = 'agentscope-compiler/0.4.0';
const terminal = new Set(['succeeded','failed','cancelled','timed_out','unknown']);
const own = (table: {workspaceId:AnyMySqlColumn;ownerUserId:AnyMySqlColumn}, scope:Scope) => and(eq(table.workspaceId,scope.workspaceId),eq(table.ownerUserId,scope.userId));
const error = (status:number,code:string,message:string) => new AgentApplicationError(status,code,message);
const json = (value:unknown) => value as Record<string,Json>;
export const executionKey = (run:Pick<Run,'id'|'dispatchRevision'>) => `${run.id}:${run.dispatchRevision}`;

/** MySQL 是执行权限、事件顺序和幂等的唯一事实来源。这里不实现推理循环。 */
export class DrizzleAgentExecutionRepository {
constructor(private readonly db:Database, private readonly env:Env) {}

  async compile(scope:Scope, applicationId:string, expectedRevision:number) {
    return this.db.transaction(async tx => {
      await assertWorkspaceExecutionAccess(tx,scope.userId,scope.workspaceId);
      const [app] = await tx.select().from(t.agentApplications).where(and(eq(t.agentApplications.id,applicationId),own(t.agentApplications,scope),isNull(t.agentApplications.archivedAt))).for('update');
      if(!app)throw error(404,'NOT_FOUND','Agent 应用不存在');
      const [draft] = await tx.select().from(t.agentApplicationDrafts).where(and(eq(t.agentApplicationDrafts.applicationId,applicationId),own(t.agentApplicationDrafts,scope))).for('update');
      if(!draft||draft.revision!==expectedRevision)throw error(409,'REVISION_CONFLICT','配置已更新，请保存后重试');
      const definition=agentDraftDefinitionSchema.parse(JSON.parse(draft.definition));
      if(definition.templateKey!=='single'&&definition.members.length<2)throw error(400,'MEMBERS_REQUIRED','多 Agent 模板至少需要两个成员');
      const members:Compiled['members']=[];
      const bindingProjections:{settings:ParameterSettings;resolved:Record<string,Json>;definitionVersion:number;endpointHash:string}[]=[];
      for(const member of definition.members){
        await this.validateResources(tx,scope,applicationId,member);
        if(!member.deploymentId)throw error(400,'MODEL_REQUIRED',`请为成员 ${member.name} 选择模型`);
        const {deployment,provider,credential}=await this.model(tx,scope,member.deploymentId);
        if(!deployment.config.capabilities.operations.includes('chat'))throw error(400,'MODEL_OPERATION_UNSUPPORTED','成员模型不支持语言调用');
        const supported=agentModelSupport(provider,deployment.config,this.env.MOCK_PROVIDER_ENABLED);
        if(!supported.available)throw error(409,'ADAPTER_UNAVAILABLE',supported.reason??'当前模型不可用');
        const endpoint=resolveEndpoint(provider,deployment.config,'chat');
        if(!['openai','openai-responses','anthropic','mock'].includes(endpoint.adapter))throw error(409,'ADAPTER_UNAVAILABLE','AgentScope 尚未接通当前协议');
        const mock=endpoint.adapter==='mock';
        if(mock&&!this.env.MOCK_PROVIDER_ENABLED)throw error(403,'MOCK_DISABLED','当前环境未启用本地可控模型');
        await validateUrl(endpoint.requestUrl,mock&&this.env.APP_ENV!=='production');
        const url=new URL(endpoint.requestUrl);if(url.search||url.hash)throw error(400,'MODEL_URL_INVALID','成员模型地址不得包含查询凭据或片段');
        let definitions=legacyParameterDefinitions(deployment.config,'chat');
        if(deployment.publicModelVersionId){const [version]=await tx.select().from(t.publicModelVersions).where(eq(t.publicModelVersions.id,deployment.publicModelVersionId));if(!version)throw error(409,'PARAMETER_DEFINITION_MISSING','模型参数定义版本不存在');definitions=publicParameterDefinitions(version.parameterContracts,'chat');}
        const [personal]=await tx.select().from(t.userModelParameterDefaults).where(and(eq(t.userModelParameterDefaults.workspaceId,scope.workspaceId),eq(t.userModelParameterDefaults.userId,scope.userId),eq(t.userModelParameterDefaults.deploymentId,deployment.id)));
        // 成员提示词是显式覆盖；空串表示不发送，不继承另一份系统提示词。
        const overrides:ParameterSettings={...member.parameterSettings,...(definitions.some(d=>d.key==='system')?{system:member.systemPrompt?{mode:'custom' as const,value:member.systemPrompt}:{mode:'provider-default' as const}}:{})};
        if(member.systemPrompt&&!definitions.some(d=>d.key==='system'))throw error(400,'PARAMETER_UNSUPPORTED','当前成员模型没有已核实的系统提示词定义');
        const resolved=resolveParameterSettings(definitions,personal?.settings??{},overrides);
        if((member.toolIds?.length??0)+member.skillVersionIds.length+member.mcpConnectionIds.length+(member.allowTargets?.length??0)>0){
          const toolsDefinition=definitions.find(d=>d.key==='tools');
          // Tools are constructed from the Agent's authorized resources/delegation, not model
          // parameter forms. Older catalog versions may omit tools; absence is not incompatibility.
          if(toolsDefinition?.support==='unsupported'||toolsDefinition?.disabledReason)throw error(400,'MODEL_TOOLS_UNSUPPORTED',`成员「${member.name}」的模型 ${deployment.config.model} 明确不支持当前工具调用模式`);
          const restriction=toolsDefinition?.disabledWhen?.find(condition=>{const setting=resolved.settings[condition.key];return setting?.mode==='custom'&&setting.value===condition.equals;});
          if(restriction)throw error(400,'MODEL_TOOLS_DISABLED',restriction.reason);
        }
        if(resolved.parameters.tools!==undefined)throw error(409,'RESOURCE_BINDING_UNAVAILABLE','模型个人默认中的工具定义尚未接入受控 Toolkit');
        const parameters=serializeChatParameters(resolved.parameters,deployment.config.endpointConfig?.chat?.parameterDialect);
        if(endpoint.adapter==='anthropic'&&parameters.max_tokens===undefined)throw error(400,'MAX_TOKENS_REQUIRED','Anthropic Messages 要求最大输出长度，请在成员模型参数中设置 max_tokens 后编译');
        const tools=(member.toolIds??[]).map(id=>({id,name:id,description:'读取当前应用冻结的目标与成员配置',parameters:{type:'object',properties:{},additionalProperties:false}}));
        members.push({key:member.key,name:member.name,systemPrompt:resolved.parameters.system??'',model:{bindingId:'00000000-0000-4000-8000-000000000000',adapter:endpoint.adapter==='anthropic'?'anthropic_chat':endpoint.adapter==='openai-responses'?'openai_responses':'openai_chat',model:deployment.config.model,...(deployment.config.endpointConfig?.chat?.parameterDialect?{parameterDialect:deployment.config.endpointConfig.chat.parameterDialect}:{}),requestUrl:endpoint.requestUrl,parameters,timeoutMs:endpoint.timeoutMs,credentialId:credential.id,credentialHash:hash(credential.ciphertext),deploymentId:deployment.id,deploymentVersion:deployment.version,parameterDefinitionVersion:resolved.definitionVersion,mock},tools,skillVersionIds:member.skillVersionIds,mcpConnectionIds:member.mcpConnectionIds,memoryResourceIds:member.memoryResourceIds??[],memoryWrite:member.memoryWrite??'off',...(member.contextPolicy?{contextPolicy:member.contextPolicy}:{}),allowTargets:member.allowTargets??[],executionPolicy:member.executionPolicy??{maxTurns:20,timeoutSeconds:300}});
        bindingProjections.push({settings:resolved.settings,resolved:json(resolved.parameters),definitionVersion:resolved.definitionVersion,endpointHash:hash(endpoint)});
      }
      for(const [index,member] of members.entries())if(definition.members[index].icon)member.icon=definition.members[index].icon;
      const presentation={name:app.name,icon:definition.kind==='single'?definition.members[0].icon:definition.icon};
      const contentHash=hash({definition,compiled:{goal:app.goal,templateKey:definition.templateKey,members,presentation},bindingProjections,compilerVersion});
      const [previous]=await tx.select().from(t.agentApplicationVersions).where(and(eq(t.agentApplicationVersions.applicationId,applicationId),eq(t.agentApplicationVersions.contentHash,contentHash),eq(t.agentApplicationVersions.compilerVersion,compilerVersion)));
      if(previous)return {versionId:previous.id,version:previous.version,sourceDraftRevision:previous.sourceDraftRevision};
      const [latest]=await tx.select().from(t.agentApplicationVersions).where(eq(t.agentApplicationVersions.applicationId,applicationId)).orderBy(desc(t.agentApplicationVersions.version)).limit(1);
      const versionId=randomUUID(),version=(latest?.version??0)+1;
      for(const member of members)member.model.bindingId=randomUUID();
      await tx.insert(t.agentApplicationVersions).values({id:versionId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,applicationId,version,sourceDraftRevision:draft.revision,schemaVersion:'agent-execution/0.1.0',definition:JSON.stringify({goal:app.goal,templateKey:definition.templateKey,members,presentation}),contentHash,compilerVersion,createdByUserId:scope.userId});
      for(const [index,member] of members.entries()){
        const memberVersionId=randomUUID(),projection=bindingProjections[index];
        await tx.insert(t.agentMemberVersions).values({id:memberVersionId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,applicationVersionId:versionId,memberKey:member.key,role:definition.members[index].role,systemPrompt:member.systemPrompt,contextPolicy:member.contextPolicy??{},memoryPolicy:{resourceIds:member.memoryResourceIds??[],write:member.memoryWrite??'off'},executionPolicy:{...member.executionPolicy,allowTargets:member.allowTargets??[],toolIds:definition.members[index].toolIds??[],skillVersionIds:member.skillVersionIds,mcpConnectionIds:member.mcpConnectionIds}});
        await tx.insert(t.agentModelBindings).values({id:member.model.bindingId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,applicationVersionId:versionId,memberVersionId,role:'primary',modelDeploymentId:member.model.deploymentId,modelDeploymentVersion:member.model.deploymentVersion,parameterDefinitionVersion:projection.definitionVersion,settings:json(projection.settings),resolvedParameters:projection.resolved,endpointContractHash:projection.endpointHash});
      }
      await tx.insert(t.auditEvents).values({id:randomUUID(),workspaceId:scope.workspaceId,userId:scope.userId,action:'agent.application.compiled',targetId:applicationId,detail:{versionId,version,sourceDraftRevision:draft.revision}});
      return {versionId,version,sourceDraftRevision:draft.revision};
    });
  }

  private async model(tx:Tx,scope:Scope,id:string){
    const [row]=await tx.select({deployment:t.deployments,provider:t.providers,credential:t.credentials}).from(t.deployments)
      .innerJoin(t.providers,eq(t.providers.id,t.deployments.providerId)).innerJoin(t.credentials,and(eq(t.credentials.id,t.deployments.credentialId),eq(t.credentials.providerId,t.providers.id)))
      .where(and(eq(t.deployments.id,id),own(t.deployments,scope),own(t.providers,scope),own(t.credentials,scope),eq(t.deployments.enabled,true),eq(t.providers.enabled,true),eq(t.credentials.enabled,true),eq(t.credentials.revoked,false)));
    if(!row)throw error(404,'MODEL_NOT_FOUND','成员模型或凭据不存在、已停用或不属于当前用户');return row;
  }
  private async validateResources(tx:Tx,scope:Scope,applicationId:string,member:{key:string;skillVersionIds:string[];mcpConnectionIds:string[];memoryResourceIds?:string[]}){
    for(const [type,ids] of [['skill',member.skillVersionIds],['mcp',member.mcpConnectionIds]] as const){
      for(const id of ids){
        const [row]=await tx.select({version:t.agentResourceVersions,resource:t.agentResources}).from(t.agentResourceVersions).innerJoin(t.agentResources,eq(t.agentResources.id,t.agentResourceVersions.resourceId)).where(and(eq(t.agentResourceVersions.id,id),own(t.agentResourceVersions,scope),own(t.agentResources,scope),eq(t.agentResources.type,type),isNull(t.agentResources.archivedAt)));
        if(!row)throw error(404,'RESOURCE_NOT_FOUND','绑定资源版本不存在或不可用');
        if(type==='skill'&&row.version.manifest.executionMode==='sandbox'){
          if(!this.env.SKILL_SANDBOX_URL||!this.env.SKILL_SANDBOX_AUTH_KEY)throw error(503,'SANDBOX_UNAVAILABLE','独立脚本执行服务未配置；不会降级到宿主机执行');
          await validateSandboxResource(tx,scope,id);
          continue;
        }
        if(row.version.contentAssetId)throw error(409,'RESOURCE_CONTENT_UNAVAILABLE','此资源类型尚未接通文件资产执行');
        const manifest=type==='skill'?skillManifestSchema.parse(row.version.manifest):mcpManifestSchema.parse(row.version.manifest);
        const expected=type==='skill'?sha256((manifest as {instructions:string}).instructions):hash(manifest);
        if(expected!==row.version.contentHash)throw error(409,'RESOURCE_HASH_MISMATCH','资源版本内容校验失败');
        if(type==='mcp')await validateUrl((manifest as {url:string}).url,this.env.MOCK_PROVIDER_ENABLED);
      }
    }
    for(const id of member.memoryResourceIds??[]){
      const [row]=await tx.select({version:t.agentResourceVersions}).from(t.agentResources).innerJoin(t.agentResourceVersions,and(eq(t.agentResourceVersions.resourceId,t.agentResources.id),eq(t.agentResourceVersions.revision,t.agentResources.currentRevision))).where(and(eq(t.agentResources.id,id),own(t.agentResources,scope),own(t.agentResourceVersions,scope),eq(t.agentResources.type,'memory'),isNull(t.agentResources.archivedAt)));
      if(!row)throw error(404,'MEMORY_NOT_FOUND','绑定记忆不存在');
      const manifest=memoryManifestSchema.parse(row.version.manifest);
      if(manifest.applicationId!==applicationId||manifest.memberKey!==member.key)throw error(403,'MEMORY_SCOPE_MISMATCH','记忆不属于当前应用与成员');
      if(hash({revision:row.version.revision,manifest})!==row.version.contentHash)throw error(409,'RESOURCE_HASH_MISMATCH','记忆版本内容校验失败');
    }
  }
  private async validateCompiled(tx:Tx,scope:Scope,definition:Compiled){
    for(const member of definition.members){
      const model=await this.model(tx,scope,member.model.deploymentId);
      if(model.credential.id!==member.model.credentialId||hash(model.credential.ciphertext)!==member.model.credentialHash)throw error(409,'CREDENTIAL_VERSION_CHANGED','模型凭据已变更，请重新编译；历史版本不会自动使用新密钥');
      if(member.model.mock&&!this.env.MOCK_PROVIDER_ENABLED)throw error(403,'MOCK_DISABLED','当前环境未启用本地可控模型');
    }
  }

  async createRun(scope:Scope,input:{applicationVersionId:string;sessionId?:string;input:string},idempotencyKey:string,release?:{releaseId:string;deploymentId:string;executionIdentityId:string;runtimeDigest:string;pointerRevision:number;callerTokenId?:string}){
    if(!this.env.AGENT_RUNTIME_ENABLED||!this.env.AGENT_RUNTIME_IMAGE_DIGEST)throw error(503,'AGENT_RUNTIME_UNAVAILABLE','Agent 执行服务尚未启用');
    const id=await this.db.transaction(async tx=>{
      await assertWorkspaceExecutionAccess(tx,scope.userId,scope.workspaceId);
      // 以所有者行序列化创建：省略 sessionId 的网络重试仍返回原会话/运行。
      const [user]=await tx.select({id:t.users.id,disabled:t.users.disabled}).from(t.users).where(eq(t.users.id,scope.userId)).for('update');
      if(!user||user.disabled)throw error(403,'ACCOUNT_DISABLED','当前账号不可运行 Agent');
      const requestHash=hash(release?{deploymentId:release.deploymentId,sessionId:input.sessionId,input:input.input}:input);
      // 成员权限检查可能已经建立 RR 快照；等待所有者锁后必须使用当前读。
      const [existing]=await tx.select().from(t.agentRuns).where(and(own(t.agentRuns,scope),eq(t.agentRuns.idempotencyKey,idempotencyKey))).limit(1).for('update');
      if(existing){if(existing.requestHash!==requestHash)throw error(409,'IDEMPOTENCY_CONFLICT','幂等键已用于不同运行请求');return existing.id;}
      if(release){const [pointer]=await tx.select().from(t.agentResources).where(and(eq(t.agentResources.id,release.deploymentId),own(t.agentResources,scope),eq(t.agentResources.currentRevision,release.pointerRevision),isNull(t.agentResources.archivedAt)));if(!pointer)throw error(409,'DEPLOYMENT_CHANGED','部署版本已切换，请重新提交新运行');}
      const [version]=await tx.select().from(t.agentApplicationVersions).where(and(eq(t.agentApplicationVersions.id,input.applicationVersionId),own(t.agentApplicationVersions,scope)));
      if(!version)throw error(404,'NOT_FOUND','编译版本不存在');
      const [application]=await tx.select({id:t.agentApplications.id}).from(t.agentApplications).where(and(eq(t.agentApplications.id,version.applicationId),own(t.agentApplications,scope),isNull(t.agentApplications.archivedAt)));
      if(!application)throw error(404,'NOT_FOUND','Agent 应用不存在或已经归档');
      if(release?.callerTokenId){
        const [apiKey]=await tx.select().from(t.agentApiKeys).where(and(eq(t.agentApiKeys.id,release.callerTokenId),own(t.agentApiKeys,scope))).for('update');
        if(!apiKey||apiKey.revokedAt||apiKey.expiresAt<=new Date()||!apiKey.applicationIds.includes(version.applicationId))throw error(403,'API_KEY_REVOKED','API Key 已失效或未授权当前智能体');
      }
      const definition=JSON.parse(version.definition) as Compiled;await this.validateCompiled(tx,scope,definition);
      for(const member of definition.members)await this.validateResources(tx,scope,version.applicationId,member);
      let sessionId=input.sessionId;
      if(sessionId){
        const [operation]=await tx.select({id:t.agentOperationLedger.id}).from(t.agentOperationLedger).innerJoin(t.agentRuns,eq(t.agentRuns.id,t.agentOperationLedger.runId)).where(and(own(t.agentRuns,scope),eq(t.agentRuns.sessionId,sessionId),inArray(t.agentOperationLedger.status,['submitted','unknown']))).limit(1);
        if(operation)throw error(409,'SESSION_UNRESOLVED','此会话存在尚未确认结果的工具操作，请先核对原操作');
        const [unresolved]=await tx.select({id:t.agentRuns.id}).from(t.agentRuns).where(and(own(t.agentRuns,scope),eq(t.agentRuns.sessionId,sessionId),inArray(t.agentRuns.status,['unknown','waiting_tool_confirmation','waiting_input']))).limit(1);
        if(unresolved)throw error(409,'SESSION_UNRESOLVED','此会话有结果未知或待确认的运行，请先处理原运行，不能跨版本重放');
      }
      if(sessionId){const [session]=await tx.select().from(t.agentSessions).where(and(eq(t.agentSessions.id,sessionId),own(t.agentSessions,scope),eq(t.agentSessions.applicationId,version.applicationId),eq(t.agentSessions.status,'active'))).for('update');if(!session)throw error(404,'NOT_FOUND','Agent 会话不存在');if(session.activeRunId)throw error(409,'SESSION_BUSY','当前会话仍有未结束运行');}
      else {sessionId=randomUUID();const businessSessionId=randomUUID();await tx.insert(t.businessSessions).values({id:businessSessionId,workspaceId:scope.workspaceId,accountId:scope.userId,kind:'experiment'});await tx.insert(t.agentSessions).values({id:sessionId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,applicationId:version.applicationId,businessSessionId,revision:1,status:'active'});}
      const runId=randomUUID(),executionIdentityId=release?.executionIdentityId??randomUUID();
      const snapshot=frozenAgentSnapshotSchema.parse({schemaVersion:'agent-execution/0.1.0',runId,applicationVersionId:version.id,sessionId,input:{text:input.input},...definition});
      if(release){const [identity]=await tx.select().from(t.agentExecutionIdentities).where(and(eq(t.agentExecutionIdentities.id,executionIdentityId),own(t.agentExecutionIdentities,scope),eq(t.agentExecutionIdentities.applicationVersionId,version.id),eq(t.agentExecutionIdentities.kind,'release'),eq(t.agentExecutionIdentities.status,'active')));if(!identity)throw error(409,'EXECUTION_REVOKED','发布执行身份不存在或已经撤销');}
      else await tx.insert(t.agentExecutionIdentities).values({id:executionIdentityId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,applicationVersionId:version.id,kind:'draft_debug',status:'active',grantRevision:1});
      await tx.insert(t.agentRuns).values({id:runId,workspaceId:scope.workspaceId,ownerUserId:scope.userId,sessionId,applicationVersionId:version.id,sourceDraftRevision:version.sourceDraftRevision,releaseId:release?.releaseId,deploymentId:release?.deploymentId,executionIdentityId,triggerType:release?'published_api':'draft_debug',callerUserId:scope.userId,callerTokenId:release?.callerTokenId??null,snapshot:JSON.stringify(snapshot),snapshotHash:hash(snapshot),schemaVersion:snapshot.schemaVersion,idempotencyKey,requestHash,status:'queued',nextEventSequence:1n,dispatchRevision:1,leaseEpoch:0n,expectedRuntimeDigest:release?.runtimeDigest??this.env.AGENT_RUNTIME_IMAGE_DIGEST!});
      await tx.update(t.agentSessions).set({activeRunId:runId}).where(eq(t.agentSessions.id,sessionId));
      await tx.insert(t.agentOutbox).values({id:randomUUID(),workspaceId:scope.workspaceId,ownerUserId:scope.userId,runId,kind:'dispatch',payload:{runId,queueNamespace:this.env.REDIS_KEY_PREFIX,environment:this.env.APP_ENV},availableAt:new Date(),retryCount:0});
      return runId;
    });
    return this.getRun(scope,id);
  }

  private async readRun(tx:Tx,id:string,scope?:Scope,lock=false){
    const q=tx.select().from(t.agentRuns).where(and(eq(t.agentRuns.id,id),scope?own(t.agentRuns,scope):undefined));
    const [run]=await (lock?q.for('update'):q);if(!run)throw error(404,'NOT_FOUND','Agent 运行不存在');return run;
  }
  async getRun(scope:Scope,id:string):Promise<AgentRunView>{
    const run=await this.readRun(this.db,id,scope),snapshot=frozenAgentSnapshotSchema.parse(JSON.parse(run.snapshot));
    const [end]=await this.db.select().from(t.agentEvents).where(and(eq(t.agentEvents.runId,id),eq(t.agentEvents.sourceId,'control-plane'),eq(t.agentEvents.sourceEventId,'finish'))).limit(1);
    const result=end?.payload.result as {text:string}|undefined;
    return {presentation:snapshot.presentation,members:snapshot.members.map(({key,name,icon})=>({key,name,icon})),id:run.id,sessionId:run.sessionId,applicationVersionId:run.applicationVersionId!,status:run.status,input:snapshot.input.text,result:result??null,errorCode:run.errorCode,safeMessage:run.errorDetail,lastSequence:String(run.nextEventSequence-1n),createdAt:run.createdAt.toISOString()};
  }
  async listRuns(scope:Scope,applicationId:string,sessionId?:string){
    const [application]=await this.db.select({id:t.agentApplications.id}).from(t.agentApplications).where(and(eq(t.agentApplications.id,applicationId),own(t.agentApplications,scope)));if(!application)throw error(404,'NOT_FOUND','Agent 应用不存在');
    const rows=await this.db.select({id:t.agentRuns.id}).from(t.agentRuns).innerJoin(t.agentSessions,eq(t.agentSessions.id,t.agentRuns.sessionId)).where(and(own(t.agentRuns,scope),eq(t.agentSessions.applicationId,applicationId),sessionId?eq(t.agentRuns.sessionId,sessionId):undefined)).orderBy(desc(t.agentRuns.createdAt)).limit(100);
    return Promise.all(rows.map(r=>this.getRun(scope,r.id)));
  }
  async events(scope:Scope,id:string,after:string){
    const run=await this.readRun(this.db,id,scope);
    const rows=await this.db.select().from(t.agentEvents).where(and(eq(t.agentEvents.runId,id),own(t.agentEvents,scope),gt(t.agentEvents.eventSequence,BigInt(after)))).orderBy(asc(t.agentEvents.eventSequence)).limit(100);
    const items=rows.map(r=>{const {__agentEnvelope,...payload}=r.payload;const envelope=__agentEnvelope&&typeof __agentEnvelope==='object'&&!Array.isArray(__agentEnvelope)?__agentEnvelope:{};return {schemaVersion:r.schemaVersion,eventId:r.id,eventType:r.eventType,runId:r.runId,sourceId:r.sourceId,sourceEventId:r.sourceEventId,sourceSeq:String(r.sourceSequence),eventSequence:String(r.eventSequence),occurredAt:r.occurredAt.toISOString(),receivedAt:r.receivedAt.toISOString(),completeness:r.completeness,payload,...envelope,...(r.instanceId?{instanceId:r.instanceId}:{}),...(r.spanId?{spanId:r.spanId}:{})};});
    return {items,nextCursor:items.at(-1)?.eventSequence??after,status:run.status,lastSequence:String(run.nextEventSequence-1n)};
  }
  async claim(id:string):Promise<AgentRunStart|null>{
    return this.db.transaction(async tx=>{
      const run=await this.readRun(tx,id,undefined,true);if(run.status!=='queued')return null;
      const [dispatch]=await tx.select({payload:t.agentOutbox.payload}).from(t.agentOutbox).where(and(eq(t.agentOutbox.runId,id),eq(t.agentOutbox.kind,'dispatch'))).limit(1);
      if(dispatch?.payload.queueNamespace!==this.env.REDIS_KEY_PREFIX||dispatch.payload.environment!==this.env.APP_ENV)return null;
      try { await assertWorkspaceExecutionAccess(tx,run.ownerUserId,run.workspaceId); }
      catch (cause) { if(cause instanceof AgentApplicationError)throw cause; if((cause as {code?:string}).code!=='EXECUTION_SCOPE_REVOKED')throw cause; await this.complete(tx,run,{status:'failed',errorCode:'EXECUTION_SCOPE_REVOKED',safeMessage:'运行所属账号、租户或空间授权已撤销，未提交模型调用'});return null; }
      const epoch=run.leaseEpoch+1n,now=new Date();
      await tx.update(t.agentRuns).set({status:'dispatching',leaseEpoch:epoch,leaseHolder:'dispatcher',leaseUntil:new Date(now.getTime()+60000)}).where(eq(t.agentRuns.id,id));
      return {schemaVersion:'agent-run-start/0.1.0',runId:id,workspaceId:run.workspaceId,ownerUserId:run.ownerUserId,sessionId:run.sessionId,applicationVersionId:run.applicationVersionId!,sourceDraftRevision:run.sourceDraftRevision,releaseId:run.releaseId,deploymentId:run.deploymentId,executionIdentityId:run.executionIdentityId,triggerType:run.triggerType,caller:run.callerTokenId?{type:'invocation_token',id:run.callerTokenId}:{type:'user',id:run.ownerUserId},snapshotHash:run.snapshotHash,dispatchRevision:run.dispatchRevision,leaseEpoch:Number(epoch),runtimeExecutionKey:executionKey(run),expectedRuntimeImageDigest:run.expectedRuntimeDigest,framework:{name:'agentscope',version:'2.0.8',contractVersion:'0.1.0'}};
    });
  }
  async grantContext(id:string){const run=await this.readRun(this.db,id);return {runId:id,leaseEpoch:String(run.leaseEpoch),runtimeExecutionKey:executionKey(run)};}
  async authorizeExecution(id:string,token:string,epoch:number){
    const run=await this.readRun(this.db,id);this.fence(run,epoch);
    if(!this.env.AGENT_CONTROL_PLANE_KEY||!verifyAgentExecutionGrant(token,this.env.AGENT_CONTROL_PLANE_KEY,id,epoch,executionKey(run)))throw error(401,'EXECUTION_UNAUTHORIZED','执行授权无效');
    await this.checkIdentity(this.db,run);
    const [execution]=await this.db.select().from(t.agentRuntimeExecutions).where(and(eq(t.agentRuntimeExecutions.runId,id),eq(t.agentRuntimeExecutions.leaseEpoch,run.leaseEpoch),eq(t.agentRuntimeExecutions.status,'running')));
    if(!execution||!['running','cancel_requested'].includes(run.status))throw error(409,'EXECUTION_NOT_RUNNING','执行身份不存在、已撤销或已经结束');
    return {run,snapshot:frozenAgentSnapshotSchema.parse(JSON.parse(run.snapshot))};
  }
  private async checkIdentity(tx:Tx,run:Run){
    await assertWorkspaceExecutionAccess(tx,run.ownerUserId,run.workspaceId);
    const [identity]=await tx.select({id:t.agentExecutionIdentities.id}).from(t.agentExecutionIdentities).where(and(eq(t.agentExecutionIdentities.id,run.executionIdentityId),eq(t.agentExecutionIdentities.workspaceId,run.workspaceId),eq(t.agentExecutionIdentities.ownerUserId,run.ownerUserId),eq(t.agentExecutionIdentities.status,'active')));
    if(!identity)throw error(409,'EXECUTION_REVOKED','执行身份已撤销');
    const [user]=await tx.select({id:t.users.id}).from(t.users).where(and(eq(t.users.id,run.ownerUserId),eq(t.users.disabled,false)));
    if(!user)throw error(403,'ACCOUNT_DISABLED','运行所属账号已经停用');
  }
  private fence(run:Run,epoch:number){if(run.leaseEpoch!==BigInt(epoch))throw error(409,'STALE_LEASE','执行租约已失效');if(!run.leaseUntil||run.leaseUntil<=new Date())throw error(409,'LEASE_EXPIRED','执行租约已到期，禁止继续产生副作用');}
  async register(id:string,input:{runtimeExecutionKey:string;dispatchRevision:number;leaseEpoch:number;runtimeId:string;runtimeImageDigest:string}){
    return this.db.transaction(async tx=>{const run=await this.readRun(tx,id,undefined,true);this.fence(run,input.leaseEpoch);
      await this.checkIdentity(tx,run);
      if(input.runtimeExecutionKey!==executionKey(run)||input.dispatchRevision!==run.dispatchRevision)throw error(409,'EXECUTION_IDENTITY_CONFLICT','执行身份不匹配');
      if(input.runtimeImageDigest!==run.expectedRuntimeDigest)throw error(409,'RUNTIME_DIGEST_MISMATCH','运行服务实际构建标识与冻结版本不一致');
      const [prior]=await tx.select().from(t.agentRuntimeExecutions).where(and(eq(t.agentRuntimeExecutions.runId,id),eq(t.agentRuntimeExecutions.dispatchRevision,run.dispatchRevision)));
      if(prior||run.status!=='dispatching')return {accepted:false,status:run.status};
      await tx.insert(t.agentRuntimeExecutions).values({id:randomUUID(),workspaceId:run.workspaceId,ownerUserId:run.ownerUserId,runId:id,dispatchRevision:run.dispatchRevision,runtimeExecutionKey:input.runtimeExecutionKey,leaseEpoch:run.leaseEpoch,runtimeId:input.runtimeId,status:'running',startedAt:new Date(),heartbeatAt:new Date()});
      await tx.update(t.agentRuns).set({status:'running',startedAt:new Date(),actualRuntimeDigest:input.runtimeImageDigest,leaseHolder:input.runtimeId,leaseUntil:new Date(Date.now()+60000)}).where(eq(t.agentRuns.id,id));return {accepted:true,status:'running'};
    });
  }
  async snapshot(id:string,epoch:number){
    const run=await this.readRun(this.db,id);this.fence(run,epoch);if(!['running','cancel_requested'].includes(run.status))throw error(409,'EXECUTION_NOT_RUNNING','执行尚未登记或已经结束');
    await this.checkIdentity(this.db,run);
    const snapshot=frozenAgentSnapshotSchema.parse(JSON.parse(run.snapshot)),scope={workspaceId:run.workspaceId,userId:run.ownerUserId};await this.validateCompiled(this.db,scope,snapshot);
    const members=[];
    for(const member of snapshot.members){const {credential}=await this.model(this.db,scope,member.model.deploymentId);await validateUrl(member.model.requestUrl,member.model.mock&&this.env.APP_ENV!=='production');members.push({...member,model:{...member.model,apiKey:decrypt(credential.ciphertext,this.env.CREDENTIAL_ENCRYPTION_KEY)}});}
    return authorizedAgentSnapshotSchema.parse({...snapshot,snapshotHash:run.snapshotHash,members});
  }
  async heartbeat(id:string,epoch:number){return this.db.transaction(async tx=>{const run=await this.readRun(tx,id,undefined,true);this.fence(run,epoch);await this.checkIdentity(tx,run);if(!['running','cancel_requested'].includes(run.status))throw error(409,'RUN_NOT_ACTIVE','执行尚未登记或已结束');await tx.update(t.agentRuns).set({leaseUntil:new Date(Date.now()+60000)}).where(eq(t.agentRuns.id,id));await tx.update(t.agentRuntimeExecutions).set({heartbeatAt:new Date()}).where(and(eq(t.agentRuntimeExecutions.runId,id),eq(t.agentRuntimeExecutions.leaseEpoch,run.leaseEpoch)));return {cancelRequested:run.status==='cancel_requested'};});}

  async invokeApplicationContext(id:string,epoch:number,input:{operationId:string;input:Record<string,never>}){
    return this.db.transaction(async tx=>{
      const run=await this.readRun(tx,id,undefined,true);this.fence(run,epoch);if(run.status!=='running')throw error(409,'RUN_NOT_ACTIVE','运行已停止或正在取消，不允许新工具操作');
      await this.checkIdentity(tx,run);
      const snapshot=frozenAgentSnapshotSchema.parse(JSON.parse(run.snapshot));
      if(!snapshot.members.some(m=>m.tools.some(tool=>(tool as {id?:string}).id==='application_context')))throw error(403,'TOOL_NOT_BOUND','当前版本未绑定此工具');
      const requestHash=hash({tool:'application_context',input:input.input});
      const [prior]=await tx.select().from(t.agentOperationLedger).where(and(eq(t.agentOperationLedger.runId,id),eq(t.agentOperationLedger.operationId,input.operationId)));
      if(prior&&prior.requestHash!==requestHash)throw error(409,'OPERATION_CONFLICT','操作标识已对应不同输入');
      const text=JSON.stringify({goal:snapshot.goal,members:snapshot.members.map(m=>({key:m.key,name:m.name}))});
      if(!prior){await tx.insert(t.agentOperationLedger).values({id:randomUUID(),workspaceId:run.workspaceId,ownerUserId:run.ownerUserId,runId:id,operationId:input.operationId,operationType:'tool.read',requestHash,status:'succeeded',resultRef:`snapshot:${run.snapshotHash}`});}
      return {text};
    });
  }

  private async append(tx:Transaction,run:Run,events:AgentEvent[]){
    let next=run.nextEventSequence;const snapshot=frozenAgentSnapshotSchema.parse(JSON.parse(run.snapshot));
    for(const event of events){
      if(event.runId!==run.id||event.eventSequence!==undefined||event.receivedAt!==undefined||event.payloadAssetId)throw error(400,'EVENT_INVALID','事件归属、服务端序列或资产引用无效');
      if('__agentEnvelope' in event.payload)throw error(400,'EVENT_INVALID','事件不能覆盖服务端信封元数据');
      const memberKey=event.payload.memberKey;
      const member=typeof memberKey==='string'?snapshot.members.find(m=>m.key===memberKey):snapshot.members.length===1?snapshot.members[0]:undefined;
      if(typeof memberKey==='string'&&!member)throw error(400,'EVENT_MEMBER_INVALID','事件成员不属于此冻结版本');
      const modelObservation=event.eventType.startsWith('model.')||event.eventType.startsWith('context.snapshot.');
      if(modelObservation&&!member)throw error(400,'EVENT_MEMBER_REQUIRED','模型观测必须关联冻结成员');
      if(event.payload.modelBindingId!==undefined&&event.payload.modelBindingId!==member?.model.bindingId)throw error(400,'EVENT_BINDING_INVALID','模型调用绑定不属于当前成员');
      const payloadHash=hash(event),[existing]=await tx.select().from(t.agentEvents).where(and(eq(t.agentEvents.runId,run.id),eq(t.agentEvents.sourceId,event.sourceId),eq(t.agentEvents.sourceEventId,event.sourceEventId)));
      if(existing){if(existing.payloadHash!==payloadHash)throw error(409,'EVENT_HASH_CONFLICT','相同来源事件对应不同内容');continue;}
      const envelope={...(event.parentSpanId?{parentSpanId:event.parentSpanId}:{}),...(event.causalLinks?{causalLinks:event.causalLinks}:{})};
      const payload={...json(redact(event.payload)),...(modelObservation&&member?{modelBindingId:member.model.bindingId}:{}),...(Object.keys(envelope).length?{__agentEnvelope:envelope}:{})};
      await tx.insert(t.agentEvents).values({id:event.eventId,workspaceId:run.workspaceId,ownerUserId:run.ownerUserId,runId:run.id,schemaVersion:event.schemaVersion,eventType:event.eventType,eventSequence:next++,sourceId:event.sourceId,sourceEventId:event.sourceEventId,sourceSequence:BigInt(event.sourceSeq),instanceId:event.instanceId,spanId:event.spanId,payload,payloadHash,completeness:event.completeness,occurredAt:new Date(event.occurredAt)});
    }
    await tx.update(t.agentRuns).set({nextEventSequence:next}).where(eq(t.agentRuns.id,run.id));return {ackSequence:String(next-1n)};
  }
  async appendEvents(id:string,epoch:number,events:AgentEvent[]){return this.db.transaction(async tx=>{const run=await this.readRun(tx,id,undefined,true);this.fence(run,epoch);await this.checkIdentity(tx,run);if(!['running','cancel_requested'].includes(run.status))throw error(409,'RUN_TERMINAL','当前运行不可追加事件');if(events.some(e=>e.sourceId==='control-plane'||e.eventType.startsWith('run.')))throw error(400,'EVENT_SOURCE_INVALID','运行终态只能通过 finish 提交');return this.append(tx,run,events);});}
  async finish(id:string,epoch:number,input:Finish){return this.db.transaction(async tx=>{const run=await this.readRun(tx,id,undefined,true);if(run.leaseEpoch!==BigInt(epoch))throw error(409,'STALE_LEASE','执行租约已失效');
    await this.checkIdentity(tx,run);
    const [prior]=await tx.select().from(t.agentEvents).where(and(eq(t.agentEvents.runId,id),eq(t.agentEvents.sourceId,'control-plane'),eq(t.agentEvents.sourceEventId,'finish')));
    if(prior){if(hash(prior.payload)!==hash(json(redact(input))))throw error(409,'FINISH_CONFLICT','终态已提交且内容不同');return {status:run.status};}
    this.fence(run,epoch);if(!['running','cancel_requested'].includes(run.status))throw error(409,'RUN_TERMINAL','当前运行不可提交终态');
    if(input.status==='cancelled'&&run.status!=='cancel_requested')throw error(409,'CANCEL_NOT_REQUESTED','没有用户取消请求，不能记录为已停止');
    await this.complete(tx,run,input);return {status:input.status};
  });}
  private async complete(tx:Transaction,run:Run,input:Finish){
    await this.append(tx,run,[{schemaVersion:'agent-event/0.1.0',eventId:randomUUID(),eventType:`run.${input.status}`,runId:run.id,sourceId:'control-plane',sourceEventId:'finish',sourceSeq:'0',occurredAt:new Date().toISOString(),completeness:'complete',payload:json(redact(input))}]);
    await tx.update(t.agentRuns).set({status:input.status,errorCode:input.errorCode??null,errorDetail:input.safeMessage?String(redact(input.safeMessage)):null,errorStage:input.errorCode?'runtime':null,completedAt:new Date(),leaseUntil:null}).where(eq(t.agentRuns.id,run.id));
    await tx.update(t.agentRuntimeExecutions).set({status:'finished',endedAt:new Date()}).where(and(eq(t.agentRuntimeExecutions.runId,run.id),eq(t.agentRuntimeExecutions.leaseEpoch,run.leaseEpoch)));
    await tx.update(t.agentSessions).set({activeRunId:null}).where(and(eq(t.agentSessions.id,run.sessionId),eq(t.agentSessions.activeRunId,run.id)));
  }
  async cancel(scope:Scope,id:string){await this.db.transaction(async tx=>{const run=await this.readRun(tx,id,scope,true);if(terminal.has(run.status)||run.status==='cancel_requested')return;if(run.status==='queued')await this.complete(tx,run,{status:'cancelled'});else await tx.update(t.agentRuns).set({status:'cancel_requested'}).where(eq(t.agentRuns.id,id));});return this.getRun(scope,id);}
  async markDispatchUnknown(id:string,epoch:number){await this.db.transaction(async tx=>{const run=await this.readRun(tx,id,undefined,true);if(run.leaseEpoch===BigInt(epoch)&&run.status==='dispatching')await this.complete(tx,run,{status:'unknown',errorCode:'DISPATCH_UNKNOWN',safeMessage:'运行提交结果未知，未自动重复执行，请检查执行服务'});});}
  async markDispatchRejected(id:string,epoch:number){await this.db.transaction(async tx=>{
    const run=await this.readRun(tx,id,undefined,true);
    // Only an explicit pre-registration refusal may release the session as failed.
    // A late response must not overwrite another lease or a registered execution.
    if(run.leaseEpoch===BigInt(epoch)&&run.status==='dispatching'&&!run.actualRuntimeDigest)
      await this.complete(tx,run,{status:'failed',errorCode:'RUNTIME_IMAGE_MISMATCH',safeMessage:'执行服务版本与本次运行不匹配，请求已在执行前拒绝，未调用模型或工具。可以发送新消息，旧请求不会自动重试。'});
  });}
  async markDispatchUnavailable(id:string){await this.db.transaction(async tx=>{const run=await this.readRun(tx,id,undefined,true);if(run.status==='queued')await this.complete(tx,run,{status:'failed',errorCode:'AGENT_RUNTIME_UNAVAILABLE',safeMessage:'执行服务不可用，尚未提交模型调用，请检查运行服务配置后新建运行'});});}
  async reconcileExpired(runIds?:string[]){
    if(runIds?.length===0)return 0;
    const namespace=sql`EXISTS (SELECT 1 FROM agent_outbox AS dispatch_scope WHERE dispatch_scope.run_id = ${t.agentRuns.id} AND JSON_UNQUOTE(JSON_EXTRACT(dispatch_scope.payload_json, '$.queueNamespace')) = ${this.env.REDIS_KEY_PREFIX} AND JSON_UNQUOTE(JSON_EXTRACT(dispatch_scope.payload_json, '$.environment')) = ${this.env.APP_ENV})`;
    const rows=await this.db.select({id:t.agentRuns.id}).from(t.agentRuns).where(and(inArray(t.agentRuns.status,['dispatching','running','cancel_requested']),lt(t.agentRuns.leaseUntil,new Date()),namespace,runIds?inArray(t.agentRuns.id,runIds):undefined)).limit(100);
    for(const row of rows)await this.db.transaction(async tx=>{const run=await this.readRun(tx,row.id,undefined,true);if(!terminal.has(run.status)&&run.leaseUntil&&run.leaseUntil<new Date())await this.complete(tx,run,{status:'unknown',errorCode:'RUNTIME_LEASE_EXPIRED',safeMessage:'执行服务心跳超时，结果未知；不会自动重复执行可能产生费用的调用'});});
    return rows.length;
  }
}
