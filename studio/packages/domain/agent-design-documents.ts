import { randomUUID } from 'node:crypto';
import { and, desc, eq, isNull } from 'drizzle-orm';
import type { Database, Transaction } from '../database';
import * as t from '../database/schema';
import { designDocumentSchema, detachedTemplateDraft, type DesignDocument } from '../contracts/agent/design-documents';
import { AGENT_APPLICATION_SCHEMA_VERSION } from '../contracts/agent/applications';
import { agentApplicationHash as hash, type AgentApplicationScope as Scope } from './agent-applications';
import { AppError } from './security';
import { assertWorkspaceExecutionAccess } from './tenant-repository';

const schemaVersion = 'studio-design-document/1';
const scoped = (scope: Scope) => and(eq(t.agentResources.workspaceId, scope.workspaceId), eq(t.agentResources.ownerUserId, scope.userId), isNull(t.agentResources.archivedAt));
const fail = (code: string, message: string, status = 409) => new AppError(status, message, code);
type Row = { resource: typeof t.agentResources.$inferSelect; version: typeof t.agentResourceVersions.$inferSelect };
function project({ resource, version }: Row) {
  if (hash(version.manifest) !== version.contentHash) throw fail('CONTENT_HASH_MISMATCH', '配置版本内容校验失败');
  return { id: resource.id, revision: version.revision, versionId: version.id, publishedVersionId: typeof version.manifest.publishedVersionId === 'string' ? version.manifest.publishedVersionId : null, builtinTemplateKey: typeof version.manifest.builtinTemplateKey === 'string' ? version.manifest.builtinTemplateKey : null, document: designDocumentSchema.parse(version.manifest.document), createdAt: version.createdAt.toISOString() };
}
export class AgentDesignDocuments {
  constructor(private readonly db: Database) {}
  private async current(db: Database | Transaction, scope: Scope, id: string) {
    const [row] = await db.select({ resource: t.agentResources, version: t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions, and(eq(t.agentResourceVersions.resourceId, t.agentResources.id), eq(t.agentResourceVersions.revision, t.agentResources.currentRevision), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId))).where(and(scoped(scope), eq(t.agentResources.id, id), eq(t.agentResourceVersions.schemaVersion, schemaVersion)));
    if (!row) throw fail('NOT_FOUND', '配置不存在', 404); return row;
  }
  async list(scope: Scope, kind: DesignDocument['kind']) {
    const rows = await this.db.select({ resource: t.agentResources, version: t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions, and(eq(t.agentResourceVersions.resourceId, t.agentResources.id), eq(t.agentResourceVersions.revision, t.agentResources.currentRevision), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId))).where(and(scoped(scope), eq(t.agentResourceVersions.schemaVersion, schemaVersion))).orderBy(desc(t.agentResources.updatedAt));
    return { items: rows.map(project).filter(row => row.document.kind === kind) };
  }
  async versions(scope: Scope, id: string) {
    const current = await this.current(this.db, scope, id);
    const versions = await this.db.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.resourceId, id), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, schemaVersion))).orderBy(desc(t.agentResourceVersions.revision));
    return { items: versions.map(version => ({ ...project({ resource: current.resource, version }), id: version.id, resourceId: id })) };
  }
  private async references(tx: Transaction, scope: Scope, document: DesignDocument, resourceId?:string) {
    if (document.kind === 'mobile_home' && document.applicationId) {
      const [app] = await tx.select({ id: t.agentApplications.id }).from(t.agentApplications).where(and(eq(t.agentApplications.id, document.applicationId), eq(t.agentApplications.ownerUserId, scope.userId), eq(t.agentApplications.workspaceId, scope.workspaceId), isNull(t.agentApplications.archivedAt)));
      if (!app) throw fail('NOT_FOUND', '应用不存在', 404);

    }
    if(document.kind==='result_card'&&document.cardId){
      const rows=await tx.select({resource:t.agentResources,version:t.agentResourceVersions}).from(t.agentResources).innerJoin(t.agentResourceVersions,and(eq(t.agentResourceVersions.resourceId,t.agentResources.id),eq(t.agentResourceVersions.revision,t.agentResources.currentRevision))).where(and(scoped(scope),eq(t.agentResourceVersions.workspaceId,scope.workspaceId),eq(t.agentResourceVersions.ownerUserId,scope.userId),eq(t.agentResourceVersions.schemaVersion,schemaVersion)));
      for(const row of rows){
        if(row.resource.id===resourceId)continue;
        const previous=project(row);
        if(previous.document.kind!=='result_card')continue;
        if((previous.document.cardId??row.resource.id)===document.cardId)throw fail('CARD_ID_CONFLICT','当前账户和空间已存在相同 cardId 的卡片',409);
        if(previous.publishedVersionId){
          const [version]=await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.id,previous.publishedVersionId),eq(t.agentResourceVersions.resourceId,row.resource.id),eq(t.agentResourceVersions.workspaceId,scope.workspaceId),eq(t.agentResourceVersions.ownerUserId,scope.userId)));
          if(version){const published=project({resource:row.resource,version}).document;if(published.kind==='result_card'&&(published.cardId??row.resource.id)===document.cardId)throw fail('CARD_ID_CONFLICT','已有发布卡片正在使用此 cardId',409);}
        }
      }
    }
    if (document.kind === 'application_template' && document.definition.members.some(member => member.deploymentId || member.skillVersionIds.length || member.mcpConnectionIds.length || member.memoryResourceIds?.length || member.toolIds?.length)) throw fail('TEMPLATE_PRIVATE_BINDING', '保存为模板前必须解除私人模型、工具及记忆引用', 400);
  }
  async save(scope: Scope, document: DesignDocument, key: string, id?: string, expectedRevision = 0) {
    const requestHash = hash({ action: 'save', id, document, expectedRevision });
    return this.db.transaction(async tx => {
      await assertWorkspaceExecutionAccess(tx, scope.userId, scope.workspaceId);
      await tx.select({ id: t.users.id }).from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      const replay = await this.replay(tx, scope, key, requestHash); if (replay) return replay;
      const previous = id ? await this.current(tx, scope, id) : undefined;
      if (previous?.version.manifest.builtinTemplateKey) throw fail('TEMPLATE_READ_ONLY', '内置首页模板只读，请复制后编辑');
      if (previous && (previous.resource.currentRevision !== expectedRevision || project(previous).document.kind !== document.kind)) throw fail('REVISION_CONFLICT', '配置类型或修订号已改变，请刷新');
      await this.references(tx, scope, document, id);
      const resourceId = id ?? randomUUID(), revision = expectedRevision + 1;
      if (!id) await tx.insert(t.agentResources).values({ id: resourceId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, type: 'configuration', name: document.name, currentRevision: revision });
      else await tx.update(t.agentResources).set({ name: document.name, currentRevision: revision }).where(and(scoped(scope), eq(t.agentResources.id, id)));
      await this.write(tx, scope, resourceId, revision, document, previous?.version.manifest.publishedVersionId ?? null, key, requestHash, 'save');
      return project(await this.current(tx, scope, resourceId));
    });
  }
  async publish(scope: Scope, id: string, versionId: string, expectedRevision: number, key: string) {
    return this.db.transaction(async tx => {
      await assertWorkspaceExecutionAccess(tx, scope.userId, scope.workspaceId);
      await tx.select({ id: t.users.id }).from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      const requestHash = hash({ action: 'publish', id, versionId, expectedRevision }), replay = await this.replay(tx, scope, key, requestHash); if (replay) return replay;
      const previous = await this.current(tx, scope, id);
      if (previous.version.manifest.builtinTemplateKey) throw fail('TEMPLATE_READ_ONLY', '内置首页模板只读，请复制后编辑');
      if (previous.resource.currentRevision !== expectedRevision) throw fail('REVISION_CONFLICT', '配置已更新，请刷新后发布');
      const [target] = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.id, versionId), eq(t.agentResourceVersions.resourceId, id), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, schemaVersion)));
      if (!target) throw fail('NOT_FOUND', '配置版本不存在', 404);
      const selected = project({ resource: previous.resource, version: target }); await this.references(tx, scope, selected.document, id);
      const revision = expectedRevision + 1;
      await tx.update(t.agentResources).set({ currentRevision: revision }).where(and(scoped(scope), eq(t.agentResources.id, id)));
      // 发布只移动固定版本引用；不会将旧版本覆写，也不会改写仍在编辑的草稿。
      await this.write(tx, scope, id, revision, project(previous).document, versionId, key, requestHash, 'publish');
      return project(await this.current(tx, scope, id));
    });
  }
  private async replay(tx: Transaction, scope: Scope, key: string, requestHash: string) {
    const rows = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, schemaVersion)));
    const previous = rows.find(row => row.manifest.idempotencyKey === key);
    if (!previous) return null;
    if (previous.manifest.requestHash !== requestHash) throw fail('IDEMPOTENCY_CONFLICT', '幂等键与请求内容冲突');
    const current = await this.current(tx, scope, previous.resourceId); return project({ resource: current.resource, version: previous });
  }
  private async write(tx: Transaction, scope: Scope, resourceId: string, revision: number, document: DesignDocument, publishedVersionId: unknown, key: string, requestHash: string, action: string) {
    const manifest = JSON.parse(JSON.stringify({ document, publishedVersionId: typeof publishedVersionId === 'string' ? publishedVersionId : null, idempotencyKey: key, requestHash, action })) as typeof t.agentResourceVersions.$inferInsert['manifest'];
    await tx.insert(t.agentResourceVersions).values({ id: randomUUID(), resourceId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, revision, schemaVersion, manifest, contentHash: hash(manifest), createdByUserId: scope.userId });
    await tx.insert(t.auditEvents).values({ id: randomUUID(), workspaceId: scope.workspaceId, userId: scope.userId, action: `studio.design.${action}`, targetId: resourceId, detail: { revision, kind: document.kind } });
  }
  async useTemplate(scope: Scope, id: string, versionId: string, name: string, key: string) {
    return this.db.transaction(async tx => {
      await assertWorkspaceExecutionAccess(tx, scope.userId, scope.workspaceId);
      await tx.select({ id: t.users.id }).from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      const requestHash = hash({ templateId: id, versionId, name });
      const [prior] = await tx.select().from(t.agentApplicationCreationKeys).where(and(eq(t.agentApplicationCreationKeys.workspaceId, scope.workspaceId), eq(t.agentApplicationCreationKeys.ownerUserId, scope.userId), eq(t.agentApplicationCreationKeys.idempotencyKey, key)));
      if (prior) { if (prior.requestHash !== requestHash) throw fail('IDEMPOTENCY_CONFLICT', '创建幂等键冲突'); return { applicationId: prior.applicationId }; }
      await this.current(tx, scope, id);
      const [version] = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.id, versionId), eq(t.agentResourceVersions.resourceId, id), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, schemaVersion)));
      if (!version || hash(version.manifest) !== version.contentHash) throw fail('NOT_FOUND', '模板版本不存在', 404);
      const document = designDocumentSchema.parse(version.manifest.document); if (document.kind !== 'application_template') throw fail('NOT_FOUND', '模板不存在', 404);
      const definition = detachedTemplateDraft(document), applicationId = randomUUID();
      await tx.insert(t.agentApplicationCreationKeys).values({ id: randomUUID(), workspaceId: scope.workspaceId, ownerUserId: scope.userId, idempotencyKey: key, requestHash, applicationId });
      await tx.insert(t.agentApplications).values({ id: applicationId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, name, goal: document.goal, source: 'native', currentDraftRevision: 1 });
      await tx.insert(t.agentApplicationDrafts).values({ applicationId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, revision: 1, schemaVersion: AGENT_APPLICATION_SCHEMA_VERSION, definition: JSON.stringify(definition), definitionHash: hash(definition), updatedByUserId: scope.userId });
      await tx.insert(t.auditEvents).values({ id: randomUUID(), workspaceId: scope.workspaceId, userId: scope.userId, action: 'studio.template.used', targetId: applicationId, detail: { templateId: id, versionId } });
      return { applicationId };
    });
  }
}
