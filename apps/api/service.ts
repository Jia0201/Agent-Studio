import { randomUUID } from 'node:crypto';
import { and,asc,desc,eq,inArray,isNull,or } from 'drizzle-orm';
import * as t from '../../packages/database/index';
import { activeStatuses,isActive,type Submit,type Snapshot,type Message,type RunView,type Json,type Status,type ParameterSettings,type ParameterDefinition } from '../../packages/contracts/index';
import { AppError,sha256 } from '../../packages/domain/security';
import { customSettings,legacyParameterDefinitions,publicParameterDefinitions,resolveParameterSettings } from '../../packages/domain/parameter-settings';
import { resolveEndpoint,validateCapabilities } from '../../packages/model-executor/index';
import type { Actor } from './auth';
import { freezePromptTemplate } from './prompt-templates';

export class StudioService{
  constructor(public db:t.Database){}
  async runView(workspaceId:string,id:string):Promise<RunView>{
    const [r]=await this.db.select().from(t.runs).where(and(eq(t.runs.workspaceId,workspaceId),eq(t.runs.id,id))).limit(1);if(!r)throw new AppError(404,'运行不存在');
    const history=await this.db.select().from(t.attempts).where(and(eq(t.attempts.workspaceId,workspaceId),eq(t.attempts.runId,id))).orderBy(asc(t.attempts.createdAt));const a=history.find(x=>x.id===r.attemptId)!;
    const assets=await this.db.select({id:t.artifacts.id,name:t.artifacts.name,mime:t.artifacts.mime,size:t.artifacts.size,sha256:t.artifacts.sha256,status:t.artifacts.status,category:t.artifacts.category}).from(t.artifacts).where(and(eq(t.artifacts.workspaceId,workspaceId),eq(t.artifacts.attemptId,r.attemptId)));
    return {...r,status:r.status,text:a.text,result:a.result??null,error:a.error,usage:a.usage,createdAt:r.createdAt.toISOString(),attempts:history.map(a=>({...a,request:a.request??null,result:a.result??null,createdAt:a.createdAt.toISOString()})),artifacts:assets};
  }
  async snapshot(tx:t.Transaction,a:Actor,deploymentId:string,input:Submit,parameters:Snapshot['parameters'],messages:Message[],systemUse?:Submit['variants'][number]['systemPromptTemplate'],parameterSettings:ParameterSettings={}):Promise<Snapshot>{
    const legacy=a.role==='admin';
    const [deployment]=await tx.select().from(t.deployments).where(and(eq(t.deployments.id,deploymentId),eq(t.deployments.workspaceId,a.workspaceId),legacy?or(eq(t.deployments.ownerUserId,a.userId),isNull(t.deployments.ownerUserId)):eq(t.deployments.ownerUserId,a.userId))).limit(1);if(!deployment)throw new AppError(404,'模型配置不存在');
    const [provider]=await tx.select().from(t.providers).where(and(eq(t.providers.id,deployment.providerId),eq(t.providers.workspaceId,a.workspaceId),legacy?or(eq(t.providers.ownerUserId,a.userId),isNull(t.providers.ownerUserId)):eq(t.providers.ownerUserId,a.userId))).limit(1);
    const [credential]=await tx.select().from(t.credentials).where(and(eq(t.credentials.id,deployment.credentialId),eq(t.credentials.workspaceId,a.workspaceId),legacy?or(eq(t.credentials.ownerUserId,a.userId),isNull(t.credentials.ownerUserId)):eq(t.credentials.ownerUserId,a.userId))).limit(1);
    if(!deployment.enabled||!provider||!provider.enabled||!credential||credential.providerId!==provider.id||!credential.enabled||credential.revoked)throw new AppError(400,'厂商、模型配置或凭据不可用');
    let definitions:ParameterDefinition[];
    if(deployment.publicModelVersionId){const [version]=await tx.select().from(t.publicModelVersions).where(eq(t.publicModelVersions.id,deployment.publicModelVersionId)).limit(1);if(!version)throw new AppError(409,'公共模型参数定义版本不存在','PARAMETER_DEFINITION_MISSING');definitions=publicParameterDefinitions(version.parameterContracts,input.operation);}
    else definitions=legacyParameterDefinitions(deployment.config,input.operation).map(value=>({...value,definitionVersion:deployment.version}));
    const [personal]=await tx.select().from(t.userModelParameterDefaults).where(and(eq(t.userModelParameterDefaults.workspaceId,a.workspaceId),eq(t.userModelParameterDefaults.userId,a.userId),eq(t.userModelParameterDefaults.deploymentId,deploymentId))).limit(1);
    const allowed=new Set(definitions.map(item=>item.key)),personalSettings=Object.fromEntries(Object.entries(personal?.settings??{}).filter(([key])=>allowed.has(key as never))),sessionSettings={...parameterSettings,...customSettings(parameters)},resolved=resolveParameterSettings(definitions,personalSettings,sessionSettings);
    const result:Snapshot={operation:input.operation,deploymentId,deploymentVersion:deployment.version,providerId:provider.id,credentialId:credential.id,protocol:provider.protocol as Snapshot['protocol'],baseUrl:provider.baseUrl,endpoint:resolveEndpoint(provider,deployment.config,input.operation),model:deployment.config.model,capabilities:deployment.config.capabilities,parameters:resolved.parameters,parameterSettings:resolved.settings,omittedParameters:resolved.omittedParameters,parameterDefinitionVersion:resolved.definitionVersion,messages,input:input.input,attachments:input.attachments,documents:input.documents};
    Object.assign(result,await freezePromptTemplate(tx,a,input.promptTemplate,input.input,input.operation));
    const systemTemplate=await freezePromptTemplate(tx,a,systemUse,result.parameters.system??'','system');if(systemTemplate)result.systemPromptTemplate=systemTemplate;
    validateCapabilities(result);return result;
  }
  async submit(actor:Actor,input:Submit){
    let frozen:Snapshot[]|null=null;
    if(input.experimentId){const [experiment]=await this.db.select().from(t.experiments).where(and(eq(t.experiments.id,input.experimentId),eq(t.experiments.workspaceId,actor.workspaceId),eq(t.experiments.userId,actor.userId)));if(!experiment||!experiment.frozen)throw new AppError(404,'实验快照不存在');frozen=experiment.frozen;input={...experiment.snapshot,idempotencyKey:input.idempotencyKey,experimentId:experiment.id,mode:'experiment'};}
    const hash=sha256(JSON.stringify(input));
    const ids=await this.db.transaction(async tx=>{
      await tx.select().from(t.workspaces).where(eq(t.workspaces.id,actor.workspaceId)).for('update');
      const [existing]=await tx.select().from(t.turns).where(and(eq(t.turns.workspaceId,actor.workspaceId),eq(t.turns.idempotencyKey,input.idempotencyKey)));
      if(existing){const previous=await tx.select({id:t.runs.id,userId:t.runs.userId}).from(t.runs).where(eq(t.runs.turnId,existing.id));if(previous.some(r=>r.userId!==actor.userId))throw new AppError(404,'运行不存在');if(existing.payloadHash!==hash)throw new AppError(409,'幂等键已被另一份输入使用');return previous.map(x=>x.id);}
      if(input.attachments.length){const files=await tx.select().from(t.artifacts).where(and(eq(t.artifacts.workspaceId,actor.workspaceId),eq(t.artifacts.accountId,actor.userId),inArray(t.artifacts.id,input.attachments)));if(files.length!==new Set(input.attachments).size||files.some(x=>x.status!=='ready'||x.deletedAt))throw new AppError(404,'附件不存在或不可用');if(!input.assetSessionId)input={...input,assetSessionId:files[0].sessionId??undefined};if(files.some(x=>x.sessionId!==input.assetSessionId))throw new AppError(400,'附件必须属于选定业务会话');}
      const conversationId:string|null=input.mode==='conversation'?(input.conversationId??input.assetSessionId??randomUUID()):null;
      const assetSessionId=input.assetSessionId??conversationId??frozen?.[0].assetSessionId??randomUUID();
      const [assetSession]=await tx.select().from(t.businessSessions).where(eq(t.businessSessions.id,assetSessionId));
      if(assetSession){if(assetSession.accountId!==actor.userId||assetSession.workspaceId!==actor.workspaceId)throw new AppError(404,'业务会话不存在');}
      else{if(input.assetSessionId)throw new AppError(404,'业务会话不存在');await tx.insert(t.businessSessions).values({id:assetSessionId,workspaceId:actor.workspaceId,accountId:actor.userId,kind:input.mode});}
      if(conversationId&&assetSessionId!==conversationId)throw new AppError(400,'附件会话与当前对话不匹配');
      if(conversationId){if(input.conversationId){const [c]=await tx.select().from(t.conversations).where(and(eq(t.conversations.id,conversationId),eq(t.conversations.workspaceId,actor.workspaceId),eq(t.conversations.userId,actor.userId)));if(!c)throw new AppError(404,'对话不存在');const active=await tx.select().from(t.runs).where(and(eq(t.runs.conversationId,conversationId),inArray(t.runs.status,[...activeStatuses])));if(active.length)throw new AppError(409,'请等待当前轮次结束，或先停止');}else await tx.insert(t.conversations).values({id:conversationId,workspaceId:actor.workspaceId,userId:actor.userId,title:input.input.slice(0,100)});}
      const turnId=randomUUID();await tx.insert(t.turns).values({id:turnId,workspaceId:actor.workspaceId,conversationId,idempotencyKey:input.idempotencyKey,payloadHash:hash,input:input.input});
      const runIds:string[]=[];
      const allBranches=conversationId?await tx.select().from(t.branches).where(eq(t.branches.conversationId,conversationId)).orderBy(asc(t.branches.createdAt)):[];
      const history=async(branchId:string,seed:Message[])=>{const rows=await tx.select({run:t.runs,attempt:t.attempts}).from(t.runs).innerJoin(t.attempts,eq(t.runs.attemptId,t.attempts.id)).where(and(eq(t.runs.branchId,branchId),eq(t.runs.status,'succeeded'))).orderBy(asc(t.runs.createdAt));return [...seed,...rows.flatMap(r=>[{role:'user' as const,content:r.run.snapshot.input,attachments:r.run.snapshot.attachments},{role:'assistant' as const,content:r.attempt.text}])];};
      // 在创建本轮 A/B 前固定共享种子，B 不可能读到本轮尚未完成的 A。
      const latestA=allBranches.filter(b=>b.side==='A').at(-1);const sharedSeed=latestA?await history(latestA.id,latestA.seed):[];
      for(const variant of input.variants){
        const branch=allBranches.filter(b=>b.side===variant.side).at(-1);let messages:Message[]=[],branchId:string|null=null;
        const sameBranch=Boolean(branch&&branch.deploymentId===variant.deploymentId);
        if(conversationId){if(!sameBranch){const seed=branch?await history(branch.id,branch.seed):sharedSeed;branchId=randomUUID();await tx.insert(t.branches).values({id:branchId,workspaceId:actor.workspaceId,conversationId,side:variant.side,deploymentId:variant.deploymentId,seed});messages=seed;}else{branchId=branch!.id;messages=await history(branch!.id,branch!.seed);}}
        const [previousRun]=sameBranch?await tx.select({snapshot:t.runs.snapshot}).from(t.runs).where(and(eq(t.runs.branchId,branch!.id),eq(t.runs.side,variant.side))).orderBy(desc(t.runs.createdAt)).limit(1):[];
        const sessionSettings={...(previousRun?.snapshot.parameterSettings??{}),...(variant.parameterSettings??{})};
        const snapshot={...(frozen?.[input.variants.indexOf(variant)]??await this.snapshot(tx,actor,variant.deploymentId,input,variant.parameters,[...messages,{role:'user',content:input.input,attachments:input.attachments}],variant.systemPromptTemplate,sessionSettings)),assetSessionId};
        if(frozen){const [credential]=await tx.select().from(t.credentials).where(and(eq(t.credentials.id,snapshot.credentialId),eq(t.credentials.workspaceId,actor.workspaceId),actor.role==='admin'?or(eq(t.credentials.ownerUserId,actor.userId),isNull(t.credentials.ownerUserId)):eq(t.credentials.ownerUserId,actor.userId)));if(!credential?.enabled||credential.revoked)throw new AppError(400,'实验原始凭据已停用');validateCapabilities(snapshot);}
        const id=randomUUID(),attemptId=randomUUID();await tx.insert(t.runs).values({id,workspaceId:actor.workspaceId,userId:actor.userId,conversationId,branchId,turnId,side:variant.side,snapshot,attemptId});
        await tx.insert(t.attempts).values({id:attemptId,workspaceId:actor.workspaceId,runId:id,text:''});await tx.insert(t.outbox).values({id:randomUUID(),workspaceId:actor.workspaceId,attemptId,kind:'execute',availableAt:new Date()});runIds.push(id);
      }
      return runIds;
    });return Promise.all(ids.map(id=>this.runView(actor.workspaceId,id)));
  }
  async cancel(actor:Actor,id:string){return this.db.transaction(async tx=>{
    const [initial]=await tx.select().from(t.runs).where(and(eq(t.runs.id,id),eq(t.runs.workspaceId,actor.workspaceId)));if(!initial)throw new AppError(404,'运行不存在');
    // 与 Worker 保持同一锁顺序：先 Attempt 再 Run，避免取消与终态写入反向死锁。
    await tx.select().from(t.attempts).where(eq(t.attempts.id,initial.attemptId)).for('update');
    const [r]=await tx.select().from(t.runs).where(eq(t.runs.id,id)).for('update');
    if(r.attemptId!==initial.attemptId)throw new AppError(409,'运行已进入新的尝试，请刷新后操作');if(!isActive(r.status))return {status:r.status};
    if(r.snapshot.operation==='video'&&r.status!=='queued'&&(!r.snapshot.capabilities.cancel||!r.snapshot.endpoint?.cancelUrlTemplate))throw new AppError(409,'当前模型配置未声明上游取消地址，任务仍会继续查单');const status:Status=r.status==='queued'?'cancelled':'cancel_requested';
    await tx.update(t.attempts).set({status}).where(eq(t.attempts.id,r.attemptId));await tx.update(t.runs).set({status}).where(eq(t.runs.id,id));await tx.insert(t.runEvents).values({workspaceId:actor.workspaceId,runId:id,attemptId:r.attemptId,type:'run.status',data:{status}});if(r.snapshot.operation==='video'&&r.status!=='queued')await tx.insert(t.outbox).values({id:randomUUID(),workspaceId:actor.workspaceId,attemptId:r.attemptId,kind:'cancel',availableAt:new Date()});return {status};
  });}
  async retry(actor:Actor,id:string){await this.db.transaction(async tx=>{const [r]=await tx.select().from(t.runs).where(and(eq(t.runs.id,id),eq(t.runs.workspaceId,actor.workspaceId))).for('update');if(!r)throw new AppError(404,'运行不存在');if(isActive(r.status)||r.status==='submitting_unknown')throw new AppError(409,'运行仍在进行或提交结果未知，不能直接重试');const [key]=await tx.select().from(t.credentials).where(eq(t.credentials.id,r.snapshot.credentialId));if(!key?.enabled||key.revoked)throw new AppError(400,'原凭据已停用');const attemptId=randomUUID();await tx.insert(t.attempts).values({id:attemptId,workspaceId:actor.workspaceId,runId:id,text:''});await tx.update(t.runs).set({attemptId,status:'queued'}).where(eq(t.runs.id,id));await tx.insert(t.runEvents).values({workspaceId:actor.workspaceId,runId:id,attemptId,type:'run.manual_retry',data:{status:'queued'}});await tx.insert(t.outbox).values({id:randomUUID(),workspaceId:actor.workspaceId,attemptId,kind:'execute',availableAt:new Date()});});return this.runView(actor.workspaceId,id);}
  async event(tx:t.Transaction,workspaceId:string,runId:string,attemptId:string,type:string,data:Json){await tx.insert(t.runEvents).values({workspaceId,runId,attemptId,type,data});}
}
