import { randomUUID } from 'node:crypto';
import { and, asc, desc, eq } from 'drizzle-orm';
import * as t from '../database/index';
import type { Json } from '../contracts/index';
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
        await tx.insert(t.publicModelVersions).values({id:randomUUID(),publicModelId,catalogRevisionId:revisionId,version:1,displayName:model.displayName,recommended:model.recommended,lifecycle:model.lifecycle,routeIds:[...model.routeIds],parameterContracts:model.parameterContracts as Record<string,Json>,sources:[...model.sources]});
      }
    }
  });
  return {revision:catalog.revision,created:true};
}
