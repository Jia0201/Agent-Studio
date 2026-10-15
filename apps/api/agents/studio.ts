import type { FastifyInstance, FastifyRequest } from 'fastify';
import { and, count, desc, eq, isNull, sql } from 'drizzle-orm';
import { z } from 'zod';
import type { Database } from '../../../packages/database';
import * as t from '../../../packages/database/schema';
import { AppError } from '../../../packages/domain/security';
import type { Env } from '../../../packages/domain/env';
import { agentModelSupport } from '../../../packages/domain/agent-model-support';
import type { FrozenAgentSnapshot } from '../../../packages/contracts/agent/executions';
import { legacyParameterDefinitions,publicParameterDefinitions } from '../../../packages/domain/parameter-settings';
import { loadAgentPublicationStates } from '../../../packages/domain/agent-publication-state';

/** 首页与广场只投影当前账户的数据，不返回凭据或冻结请求里的秘密引用。 */
export function registerAgentStudio(app: FastifyInstance, db: Database, env: Env) {
  const actor = (request: FastifyRequest) => { if (!request.actor) throw new AppError(401, '请登录', 'UNAUTHENTICATED'); return request.actor; };
  const appScope = (a: ReturnType<typeof actor>) => and(eq(t.agentApplications.workspaceId, a.workspaceId), eq(t.agentApplications.ownerUserId, a.userId), isNull(t.agentApplications.archivedAt));
  const resourceScope = (a: ReturnType<typeof actor>) => and(eq(t.agentResources.workspaceId, a.workspaceId), eq(t.agentResources.ownerUserId, a.userId), isNull(t.agentResources.archivedAt));
  app.get('/api/agent-model-options',async request=>{
    const a=actor(request);
    const rows=await db.select({deployment:t.deployments,provider:t.providers,version:t.publicModelVersions}).from(t.deployments)
      .innerJoin(t.providers,eq(t.providers.id,t.deployments.providerId))
      .innerJoin(t.credentials,and(eq(t.credentials.id,t.deployments.credentialId),eq(t.credentials.providerId,t.providers.id)))
      .leftJoin(t.publicModelVersions,eq(t.publicModelVersions.id,t.deployments.publicModelVersionId))
      .where(and(eq(t.deployments.workspaceId,a.workspaceId),eq(t.deployments.ownerUserId,a.userId),eq(t.providers.workspaceId,a.workspaceId),eq(t.providers.ownerUserId,a.userId),eq(t.credentials.workspaceId,a.workspaceId),eq(t.credentials.ownerUserId,a.userId),eq(t.deployments.enabled,true),eq(t.providers.enabled,true),eq(t.credentials.enabled,true),eq(t.credentials.revoked,false)));
    return {items:rows.map(({deployment,provider,version})=>{
      const support=agentModelSupport(provider,deployment.config,env.MOCK_PROVIDER_ENABLED);
      const tools=(deployment.publicModelVersionId?publicParameterDefinitions(version?.parameterContracts,'chat'):legacyParameterDefinitions(deployment.config,'chat')).find(d=>d.key==='tools');
      return {id:deployment.id,...support,background:support.available,stream:support.available,tools:tools?.support??'unverified',verification:'not-live-verified'};
    })};
  });
  async function pointers(a: ReturnType<typeof actor>) {
    const rows = await db.select({ id: t.agentResources.id, manifest: t.agentResourceVersions.manifest }).from(t.agentResources)
      .innerJoin(t.agentResourceVersions, and(eq(t.agentResourceVersions.resourceId, t.agentResources.id), eq(t.agentResourceVersions.revision, t.agentResources.currentRevision)))
      .where(and(resourceScope(a), eq(t.agentResources.type, 'configuration')));
    return rows.filter(row => row.manifest.kind === 'agent-deployment');
  }
  app.get('/api/studio/overview', async request => {
    const a = actor(request);
    const [applications, resources, publications, recentRuns] = await Promise.all([
      db.select({ id: t.agentApplications.id, revision: t.agentApplications.currentDraftRevision }).from(t.agentApplications).where(appScope(a)),
      db.select({ type: t.agentResources.type, total: count() }).from(t.agentResources).where(resourceScope(a)).groupBy(t.agentResources.type),
      loadAgentPublicationStates(db,a),
      db.select({ id: t.agentRuns.id, applicationId: t.agentApplications.id, applicationName: t.agentApplications.name, status: t.agentRuns.status, input: sql<string>`LEFT(JSON_UNQUOTE(JSON_EXTRACT(${t.agentRuns.snapshot}, '$.input.text')), 120)`, createdAt: t.agentRuns.createdAt })
        .from(t.agentRuns).innerJoin(t.agentSessions, eq(t.agentSessions.id, t.agentRuns.sessionId)).innerJoin(t.agentApplications, eq(t.agentApplications.id, t.agentSessions.applicationId))
        .where(and(eq(t.agentRuns.workspaceId, a.workspaceId), eq(t.agentRuns.ownerUserId, a.userId), appScope(a))).orderBy(desc(t.agentRuns.createdAt)).limit(12),
    ]);
    const total = applications.length, published = applications.filter(item=>publications(item.id).current).length;
    const pending = applications.filter(item=>publications(item.id).current?.configurationRevision!==item.revision).length;
    return { applications: { total, draft: pending, published }, resources: Object.fromEntries(['skill', 'mcp', 'memory'].map(type => [type, resources.find(row => row.type === type)?.total ?? 0])), recentRuns: recentRuns.map(run => ({ ...run, createdAt: run.createdAt.toISOString() })), templates: [] };
  });
  app.get('/api/studio/gallery', async request => {
    const a = actor(request), deployments = await pointers(a);
    const applications = await db.select().from(t.agentApplications).where(appScope(a));
    const items = [];
    for (const pointer of deployments) {
      const application = applications.find(item => item.id === pointer.manifest.applicationId);
      if (!application || typeof pointer.manifest.releaseId !== 'string') continue;
      const [release] = await db.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.resourceId, pointer.manifest.releaseId), eq(t.agentResourceVersions.workspaceId, a.workspaceId), eq(t.agentResourceVersions.ownerUserId, a.userId))).limit(1);
      if (!release || typeof release.manifest.applicationVersionId !== 'string') continue;
      const [version] = await db.select().from(t.agentApplicationVersions).where(and(eq(t.agentApplicationVersions.id, release.manifest.applicationVersionId), eq(t.agentApplicationVersions.workspaceId, a.workspaceId), eq(t.agentApplicationVersions.ownerUserId, a.userId)));
      if (!version) continue;
      const definition = JSON.parse(version.definition) as FrozenAgentSnapshot;
      items.push({ id: application.id, name: definition.presentation?.name??application.name, icon:definition.presentation?.icon, goal: definition.goal, applicationVersionId: version.id, releaseId: pointer.manifest.releaseId, deploymentId: pointer.id, memberCount: definition.members.length });
    }
    return { items, nextCursor: null };
  });
  app.get('/api/agent-applications/:id/versions', async request => {
    const a = actor(request), { id } = z.object({ id: z.uuid() }).parse(request.params);
    const [application] = await db.select({ id: t.agentApplications.id }).from(t.agentApplications).where(and(appScope(a), eq(t.agentApplications.id, id)));
    if (!application) throw new AppError(404, '应用不存在', 'NOT_FOUND');
    const versions = await db.select().from(t.agentApplicationVersions).where(and(eq(t.agentApplicationVersions.applicationId, id), eq(t.agentApplicationVersions.workspaceId, a.workspaceId), eq(t.agentApplicationVersions.ownerUserId, a.userId))).orderBy(desc(t.agentApplicationVersions.version));
    const publication=(await loadAgentPublicationStates(db,a))(id);
    return { items: [...publication.versions].reverse().flatMap(published => {
      const version=versions.find(item=>item.id===published.id);
      if(!version)return [];
      const definition = JSON.parse(version.definition) as FrozenAgentSnapshot;
      return [{ id: version.id, version: published.version, releaseId:published.releaseId, sourceDraftRevision: version.sourceDraftRevision, createdAt: published.publishedAt, contentHash: version.contentHash,
        definition: { goal: definition.goal, templateKey: definition.templateKey, presentation:definition.presentation, members: definition.members.map(member => ({ key: member.key, name: member.name, icon:member.icon, systemPrompt: member.systemPrompt, model: member.model.model, parameters: member.model.parameters, skillVersionIds: member.skillVersionIds, mcpConnectionIds: member.mcpConnectionIds, allowTargets: member.allowTargets ?? [], contextPolicy:member.contextPolicy, memoryResourceIds:member.memoryResourceIds, memoryWrite:member.memoryWrite, executionPolicy:member.executionPolicy })) } }];
    }) };
  });
}
