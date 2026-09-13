import { randomUUID } from 'node:crypto';
import { and, asc, desc, eq } from 'drizzle-orm';
import * as t from '../database/index';
import { parameterSettingsSchema,type DeploymentInput,type Json,type Operation,type ParameterSettings } from '../contracts/index';
import { customSettings,publicParameterDefinitions,resolveParameterSettings } from '../domain/parameter-settings';
import { publicProviderCatalog, type CatalogModel, type CatalogProvider } from './index';

export type DatabaseCatalogModel=CatalogModel&{publicModelVersionId:string};
export type DatabaseCatalogProvider=Omit<CatalogProvider,'models'>&{models:DatabaseCatalogModel[]};
export type DatabaseCatalog={revision:string;reviewedAt:string;verification:string;liveTested:boolean;regionPreference:string;tokenPlan:string;customProviderProtocols:string[];activationPolicy:string;providers:DatabaseCatalogProvider[]};

/** Runtime catalog source. Database failures are deliberately not hidden by a static fallback. */
export async function loadPublishedProviderCatalog(db:t.Database):Promise<DatabaseCatalog>{
  const [revision]=await db.select().from(t.publicCatalogRevisions).where(eq(t.publicCatalogRevisions.status,'published')).orderBy(desc(t.publicCatalogRevisions.publishedAt),desc(t.publicCatalogRevisions.createdAt)).limit(1);
  if(!revision)throw new Error('公共模型目录尚未发布');
  const providerRows=await db.select().from(t.publicProviders).where(eq(t.publicProviders.catalogRevisionId,revision.id)).orderBy(asc(t.publicProviders.sortOrder));
  const versionRows=await db.select({version:t.publicModelVersions,model:t.publicModels}).from(t.publicModelVersions).innerJoin(t.publicModels,eq(t.publicModelVersions.publicModelId,t.publicModels.id)).where(eq(t.publicModelVersions.catalogRevisionId,revision.id));
  return {
    revision:revision.revision,reviewedAt:revision.publishedAt?.toISOString().slice(0,10)??revision.createdAt.toISOString().slice(0,10),verification:'official-docs-only',liveTested:false,regionPreference:'cn',tokenPlan:'user-managed',customProviderProtocols:['openai','anthropic'],activationPolicy:'locally-valid-implemented-models-are-enabled-unverified',
    providers:providerRows.map(row=>({
      id:row.catalogProviderId,name:row.name,region:row.region,defaultRouteId:row.defaultRouteId,
      inputs:row.inputs as CatalogProvider['inputs'],connectionFields:(row.connectionFields??[]) as unknown as CatalogProvider['connectionFields'],connectionProfiles:(row.connectionProfiles??[]) as unknown as CatalogProvider['connectionProfiles'],routes:row.routes as unknown as CatalogProvider['routes'],notes:row.notes,
      models:versionRows.filter(item=>item.model.catalogProviderId===row.catalogProviderId).map(({model,version})=>({id:model.catalogModelId,displayName:version.displayName,routeIds:version.routeIds,recommended:version.recommended,lifecycle:version.lifecycle,parameterContracts:version.parameterContracts as CatalogModel['parameterContracts'],sources:version.sources,publicModelVersionId:version.id})),
    })),
  };
}

/** One-way bootstrap from reviewed source data. Existing revisions are never overwritten. */
export async function seedPublicProviderCatalog(db:t.Database){
  const catalog=publicProviderCatalog;
  const [existing]=await db.select({id:t.publicCatalogRevisions.id}).from(t.publicCatalogRevisions).where(eq(t.publicCatalogRevisions.revision,catalog.revision));
  if(existing)return {revision:catalog.revision,created:false};
  await db.transaction(async tx=>{
    const revisionId=randomUUID();
    await tx.insert(t.publicCatalogRevisions).values({id:revisionId,revision:catalog.revision,status:'published',publishedAt:new Date()});
    for(const [sortOrder,provider] of catalog.providers.entries()){
      await tx.insert(t.publicProviders).values({id:randomUUID(),catalogRevisionId:revisionId,catalogProviderId:provider.id,name:provider.name,region:provider.region,sortOrder,defaultRouteId:provider.defaultRouteId,inputs:[...provider.inputs],connectionFields:provider.connectionFields as unknown as Json[],connectionProfiles:provider.connectionProfiles as unknown as Json[],routes:provider.routes as unknown as Json[],notes:[...provider.notes]});
      for(const model of provider.models){
        const [known]=await tx.select({id:t.publicModels.id}).from(t.publicModels).where(and(eq(t.publicModels.catalogProviderId,provider.id),eq(t.publicModels.catalogModelId,model.id)));
        const publicModelId=known?.id??randomUUID();
        if(!known)await tx.insert(t.publicModels).values({id:publicModelId,catalogProviderId:provider.id,catalogModelId:model.id});
        const [previous]=await tx.select({version:t.publicModelVersions.version}).from(t.publicModelVersions).where(eq(t.publicModelVersions.publicModelId,publicModelId)).orderBy(desc(t.publicModelVersions.version)).limit(1);
        await tx.insert(t.publicModelVersions).values({id:randomUUID(),publicModelId,catalogRevisionId:revisionId,version:(previous?.version??0)+1,displayName:model.displayName,recommended:model.recommended,lifecycle:model.lifecycle,routeIds:[...model.routeIds],parameterContracts:model.parameterContracts as Record<string,Json>,sources:[...model.sources]});
      }
    }
  });
  return {revision:catalog.revision,created:true};
}

type DefaultSnapshot={id:string;userId:string;settings:ParameterSettings;parameterDefinitionVersion:number};
export type PublicParameterUpgradeItem={deploymentId:string;catalogModelId:string;fromPublicModelVersionId:string;toPublicModelVersionId:string;fromDeploymentVersion:number;toDeploymentVersion:number;afterConfig:DeploymentInput;defaultsAfter:DefaultSnapshot[];droppedParameters:string[]};

function definitionsFor(config:DeploymentInput,contracts:Record<string,Json>){
  const seen=new Set<string>();
  return config.capabilities.operations.flatMap(operation=>publicParameterDefinitions(contracts,operation as Operation)).filter(definition=>!seen.has(definition.key)&&(seen.add(definition.key),true));
}
function parameterDialect(providerId:string){return ({qwen:'qwen',deepseek:'deepseek',xiaomi:'mimo',kimi:'kimi',anthropic:'anthropic',google:'gemini'} as const)[providerId as 'qwen'|'deepseek'|'xiaomi'|'kimi'|'anthropic'|'google']??'standard';}
function compatibleSettings(definitions:ReturnType<typeof definitionsFor>,raw:unknown){
  const parsed=parameterSettingsSchema.safeParse(raw),settings:ParameterSettings={},dropped:string[]=[];
  if(!parsed.success)return {settings,dropped:['invalid-settings-shape']};
  const byKey=new Map(definitions.map(definition=>[definition.key,definition]));
  for(const [key,setting] of Object.entries(parsed.data)){
    const definition=byKey.get(key as never);
    if(!definition||definition.support!=='supported'){dropped.push(key);continue;}
    try{resolveParameterSettings([definition],{}, {[key]:setting} as ParameterSettings);settings[key as keyof ParameterSettings]=setting;}catch{dropped.push(key);}
  }
  const thinking=settings.thinking_mode;
  if(thinking?.mode==='custom'&&thinking.value==='enabled')for(const key of ['temperature','top_p'] as const){const definition=byKey.get(key);if(definition?.disabledWhen?.some(condition=>condition.key==='thinking_mode'&&condition.equals==='enabled')&&settings[key]){delete settings[key];dropped.push(key);}}
  return {settings,dropped:[...new Set(dropped)]};
}

/** 只预览公共模型版本升级；不修改连接、凭据、自定义模型或历史运行。 */
export async function planPublicParameterUpgrade(db:t.Database){
  const [revision]=await db.select().from(t.publicCatalogRevisions).where(eq(t.publicCatalogRevisions.status,'published')).orderBy(desc(t.publicCatalogRevisions.publishedAt),desc(t.publicCatalogRevisions.createdAt)).limit(1);
  if(!revision)throw new Error('公共模型目录尚未发布');
  const targets=await db.select({version:t.publicModelVersions,model:t.publicModels}).from(t.publicModelVersions).innerJoin(t.publicModels,eq(t.publicModelVersions.publicModelId,t.publicModels.id)).where(eq(t.publicModelVersions.catalogRevisionId,revision.id));
  const targetByModel=new Map(targets.map(item=>[item.model.id,item]));
  const rows=await db.select({deployment:t.deployments,oldVersion:t.publicModelVersions,model:t.publicModels}).from(t.deployments).innerJoin(t.publicModelVersions,eq(t.deployments.publicModelVersionId,t.publicModelVersions.id)).innerJoin(t.publicModels,eq(t.publicModelVersions.publicModelId,t.publicModels.id)).where(eq(t.deployments.importSource,'catalog'));
  const items:PublicParameterUpgradeItem[]=[];
  for(const row of rows){
    const target=targetByModel.get(row.model.id);if(!target||target.version.id===row.oldVersion.id)continue;
    const definitions=definitionsFor(row.deployment.config,target.version.parameterContracts),allowed=definitions.filter(item=>item.support==='supported').map(item=>item.key);
    const configResult=compatibleSettings(definitions,customSettings(row.deployment.config.parameters));
    const resolved=resolveParameterSettings(definitions,{},configResult.settings);
    const endpointConfig=Object.fromEntries(Object.entries(row.deployment.config.endpointConfig).map(([operation,endpoint])=>[operation,endpoint?{...endpoint,parameterDialect:parameterDialect(row.model.catalogProviderId)}:endpoint])) as DeploymentInput['endpointConfig'];
    const afterConfig:DeploymentInput={...row.deployment.config,parameters:resolved.parameters,endpointConfig,capabilities:{...row.deployment.config.capabilities,parameters:allowed}};
    const defaults=await db.select().from(t.userModelParameterDefaults).where(eq(t.userModelParameterDefaults.deploymentId,row.deployment.id));
    const defaultsAfter=defaults.map(value=>{const result=compatibleSettings(definitions,value.settings);return {id:value.id,userId:value.userId,settings:result.settings,parameterDefinitionVersion:Math.max(0,...definitions.map(item=>item.definitionVersion))};});
    items.push({deploymentId:row.deployment.id,catalogModelId:row.model.catalogModelId,fromPublicModelVersionId:row.oldVersion.id,toPublicModelVersionId:target.version.id,fromDeploymentVersion:row.deployment.version,toDeploymentVersion:row.deployment.version+1,afterConfig,defaultsAfter,droppedParameters:[...new Set([...configResult.dropped,...defaults.flatMap((value,index)=>compatibleSettings(definitions,value.settings).dropped.map(key=>`${index}:${key}`))])]});
  }
  return {revision:revision.revision,items};
}

/** 将已导入公共模型绑定到最新已发布版本；逐部署事务化且可重复执行。 */
export async function applyPublicParameterUpgrade(db:t.Database){
  const plan=await planPublicParameterUpgrade(db);let applied=0,skipped=0;
  for(const item of plan.items)await db.transaction(async tx=>{
    const [current]=await tx.select().from(t.deployments).where(eq(t.deployments.id,item.deploymentId)).limit(1);
    if(!current||current.publicModelVersionId===item.toPublicModelVersionId){skipped++;return;}
    if(current.publicModelVersionId!==item.fromPublicModelVersionId||current.version!==item.fromDeploymentVersion)throw new Error(`模型配置 ${item.deploymentId} 已被并发修改，请重新预览`);
    const beforeDefaults=await tx.select().from(t.userModelParameterDefaults).where(eq(t.userModelParameterDefaults.deploymentId,item.deploymentId));
    await tx.update(t.deployments).set({config:item.afterConfig,version:item.toDeploymentVersion,publicModelVersionId:item.toPublicModelVersionId,catalogRevision:plan.revision}).where(and(eq(t.deployments.id,item.deploymentId),eq(t.deployments.version,item.fromDeploymentVersion)));
    await tx.insert(t.deploymentVersions).values({id:randomUUID(),workspaceId:current.workspaceId,deploymentId:item.deploymentId,version:item.toDeploymentVersion,config:item.afterConfig});
    for(const value of item.defaultsAfter)await tx.update(t.userModelParameterDefaults).set({settings:value.settings,parameterDefinitionVersion:value.parameterDefinitionVersion}).where(eq(t.userModelParameterDefaults.id,value.id));
    await tx.insert(t.publicModelUpgradeRecords).values({id:randomUUID(),workspaceId:current.workspaceId,deploymentId:item.deploymentId,fromPublicModelVersionId:item.fromPublicModelVersionId,toPublicModelVersionId:item.toPublicModelVersionId,fromDeploymentVersion:item.fromDeploymentVersion,toDeploymentVersion:item.toDeploymentVersion,beforeConfig:current.config,afterConfig:item.afterConfig,personalDefaultsBefore:beforeDefaults.map(value=>({id:value.id,userId:value.userId,settings:value.settings,parameterDefinitionVersion:value.parameterDefinitionVersion})) as unknown as Json,personalDefaultsAfter:item.defaultsAfter as unknown as Json,status:'applied'});
    applied++;
  });
  return {revision:plan.revision,planned:plan.items.length,applied,skipped};
}

/** 回退单次公共模型升级；若模型配置此后又被修改则拒绝覆盖。 */
export async function rollbackPublicParameterUpgrade(db:t.Database,recordId:string){
  return db.transaction(async tx=>{
    const [record]=await tx.select().from(t.publicModelUpgradeRecords).where(eq(t.publicModelUpgradeRecords.id,recordId)).limit(1);if(!record||record.status!=='applied')throw new Error('升级记录不存在或已经回退');
    const [deployment]=await tx.select().from(t.deployments).where(eq(t.deployments.id,record.deploymentId)).limit(1);if(!deployment||deployment.publicModelVersionId!==record.toPublicModelVersionId||deployment.version!==record.toDeploymentVersion)throw new Error('模型配置已发生后续修改，不能自动回退');
    const [oldRevision]=await tx.select({revision:t.publicCatalogRevisions.revision}).from(t.publicModelVersions).innerJoin(t.publicCatalogRevisions,eq(t.publicModelVersions.catalogRevisionId,t.publicCatalogRevisions.id)).where(eq(t.publicModelVersions.id,record.fromPublicModelVersionId)).limit(1);if(!oldRevision)throw new Error('旧公共模型版本不存在');
    const nextVersion=deployment.version+1;await tx.update(t.deployments).set({config:record.beforeConfig,version:nextVersion,publicModelVersionId:record.fromPublicModelVersionId,catalogRevision:oldRevision.revision}).where(eq(t.deployments.id,deployment.id));
    await tx.insert(t.deploymentVersions).values({id:randomUUID(),workspaceId:deployment.workspaceId,deploymentId:deployment.id,version:nextVersion,config:record.beforeConfig});
    for(const value of record.personalDefaultsBefore as unknown as DefaultSnapshot[])await tx.update(t.userModelParameterDefaults).set({settings:value.settings,parameterDefinitionVersion:value.parameterDefinitionVersion}).where(eq(t.userModelParameterDefaults.id,value.id));
    await tx.update(t.publicModelUpgradeRecords).set({status:'rolled_back',rolledBackAt:new Date()}).where(eq(t.publicModelUpgradeRecords.id,record.id));return {recordId,deploymentId:deployment.id,version:nextVersion};
  });
}
