import type { FastifyInstance } from 'fastify';
import { randomUUID } from 'node:crypto';
import { and,eq,isNull,or } from 'drizzle-orm';
import { z } from 'zod';
import * as t from '../../packages/database/index';
import { idSchema,operationSchema,parameterSettingsSchema,type Operation,type ParameterDefinition } from '../../packages/contracts/index';
import { legacyParameterDefinitions,publicParameterDefinitions,resolveParameterSettings } from '../../packages/domain/parameter-settings';
import { AppError } from '../../packages/domain/security';
import type { Actor } from './auth';

const scope=(actor:Actor)=>actor.role==='admin'?or(eq(t.deployments.ownerUserId,actor.userId),isNull(t.deployments.ownerUserId))!:eq(t.deployments.ownerUserId,actor.userId);
const pickSettings=(settings:Record<string,unknown>,definitions:ParameterDefinition[])=>Object.fromEntries(definitions.flatMap(item=>settings[item.key]?[ [item.key,settings[item.key]] ]:[]));

async function context(db:t.Database,actor:Actor,deploymentId:string,operation:Operation){
  const [deployment]=await db.select().from(t.deployments).where(and(eq(t.deployments.id,deploymentId),eq(t.deployments.workspaceId,actor.workspaceId),scope(actor),eq(t.deployments.enabled,true))).limit(1);
  if(!deployment)throw new AppError(404,'模型配置不存在');
  let definitions:ParameterDefinition[];
  if(deployment.publicModelVersionId){
    const [version]=await db.select().from(t.publicModelVersions).where(eq(t.publicModelVersions.id,deployment.publicModelVersionId)).limit(1);
    if(!version)throw new AppError(409,'公共模型参数定义版本不存在','PARAMETER_DEFINITION_MISSING');
    definitions=publicParameterDefinitions(version.parameterContracts,operation);
  }else definitions=legacyParameterDefinitions(deployment.config,operation).map(value=>({...value,definitionVersion:deployment.version}));
  const [personal]=await db.select().from(t.userModelParameterDefaults).where(and(eq(t.userModelParameterDefaults.workspaceId,actor.workspaceId),eq(t.userModelParameterDefaults.userId,actor.userId),eq(t.userModelParameterDefaults.deploymentId,deployment.id))).limit(1);
  return {deployment,definitions,personal};
}

export function registerParameterSettings(app:FastifyInstance,db:t.Database){
  app.get<{Params:{id:string};Querystring:{operation?:string}}>('/api/deployments/:id/parameter-settings',async request=>{
    const actor=request.actor!,deploymentId=idSchema.parse(request.params.id),operation=operationSchema.parse(request.query.operation??'chat');
    const value=await context(db,actor,deploymentId,operation),personal=pickSettings(value.personal?.settings??{},value.definitions),resolved=resolveParameterSettings(value.definitions,personal,{});
    return {deploymentId,operation,definitions:value.definitions,personalDefaults:personal,resolvedParameters:resolved.parameters,omittedParameters:resolved.omittedParameters,parameterDefinitionVersion:resolved.definitionVersion};
  });
  app.put<{Params:{id:string}}>('/api/deployments/:id/parameter-defaults',async request=>{
    const actor=request.actor!,deploymentId=idSchema.parse(request.params.id),body=z.object({operation:operationSchema,expectedDefinitionVersion:z.number().int().nonnegative(),settings:parameterSettingsSchema}).strict().parse(request.body);
    const value=await context(db,actor,deploymentId,body.operation),resolved=resolveParameterSettings(value.definitions,body.settings,{});
    if(resolved.definitionVersion!==body.expectedDefinitionVersion)throw new AppError(409,'模型参数定义已更新，请刷新后重新保存','PARAMETER_DEFINITION_CONFLICT');
    await db.transaction(async tx=>{const [existing]=await tx.select().from(t.userModelParameterDefaults).where(and(eq(t.userModelParameterDefaults.workspaceId,actor.workspaceId),eq(t.userModelParameterDefaults.userId,actor.userId),eq(t.userModelParameterDefaults.deploymentId,deploymentId))).for('update');const current=existing?.settings??{},managed=new Set(value.definitions.map(item=>item.key)),settings={...Object.fromEntries(Object.entries(current).filter(([key])=>!managed.has(key as never))),...body.settings};if(existing)await tx.update(t.userModelParameterDefaults).set({settings,parameterDefinitionVersion:resolved.definitionVersion}).where(eq(t.userModelParameterDefaults.id,existing.id));else await tx.insert(t.userModelParameterDefaults).values({id:randomUUID(),workspaceId:actor.workspaceId,userId:actor.userId,deploymentId,settings,parameterDefinitionVersion:resolved.definitionVersion});});
    return {deploymentId,settings:body.settings,parameterDefinitionVersion:resolved.definitionVersion};
  });
}
