import { randomUUID } from 'node:crypto';
import { and, asc, desc, eq, gt, isNull, like, lt, or, sql, type SQL } from 'drizzle-orm';
import { z } from 'zod';
import type { Database, Transaction } from '../database/index';
import { artifacts, auditEvents, credentials, deployments, providers, workspaces } from '../database/schema';
import { writeAgentConfigurationFiles } from './agent-config-files';
import { agentApplications as applications, agentApplicationDrafts as drafts, agentApplicationCreationKeys as creationKeys, agentResourceVersions, agentResources } from '../database/agent-schema';
import { AGENT_APPLICATION_SCHEMA_VERSION, agentApplicationNameSchema, agentDraftDefinitionSchema, type AgentApplicationDetail, type AgentApplicationListQuery, type AgentDraftDefinition, type CreateAgentApplication } from '../contracts/agent/applications';
import { agentApplicationHash, AgentApplicationError, initialAgentDraft, type AgentApplicationRepository, type AgentApplicationScope } from './agent-applications';
import { loadAgentPublicationStates } from './agent-publication-state';

const scoped = (scope: AgentApplicationScope, id?: string) => and(
  eq(applications.workspaceId, scope.workspaceId), eq(applications.ownerUserId, scope.userId),
  isNull(applications.archivedAt), ...(id ? [eq(applications.id, id)] : []),
);
const draftJoin = and(eq(drafts.applicationId, applications.id), eq(drafts.workspaceId, applications.workspaceId), eq(drafts.ownerUserId, applications.ownerUserId));
const latestVersion = sql<number | null>`NULL`;
const projection = { application: applications, draft: drafts, latestVersion };
type Joined = { application: typeof applications.$inferSelect; draft: typeof drafts.$inferSelect; latestVersion: number | null };

function view(row: Joined): AgentApplicationDetail {
  if (row.draft.schemaVersion !== AGENT_APPLICATION_SCHEMA_VERSION) throw new AgentApplicationError(409, 'SCHEMA_VERSION_UNSUPPORTED', '配置格式暂不受支持');
  const parsed = agentDraftDefinitionSchema.safeParse(JSON.parse(row.draft.definition));
  if (!parsed.success) throw new AgentApplicationError(409, 'DRAFT_INVALID', '已保存配置格式需要升级，请联系管理员');
  const definition = parsed.data;
  return {
    application: {
      id: row.application.id, name: row.application.name, goal: row.application.goal, source: row.application.source,
      kind: definition.kind, templateKey: definition.templateKey, memberCount: definition.members.length,
      icon:definition.kind==='single'?definition.members[0].icon:definition.icon,
      currentDraftRevision: row.application.currentDraftRevision, latestVersion: row.latestVersion == null ? null : Number(row.latestVersion),
      createdAt: row.application.createdAt.toISOString(), updatedAt: row.application.updatedAt.toISOString(),
      status: row.application.archivedAt ? 'archived' : 'pending_publish',
    },
    draft: { applicationId: row.draft.applicationId, revision: row.draft.revision, schemaVersion: AGENT_APPLICATION_SCHEMA_VERSION, definition, definitionHash: row.draft.definitionHash, updatedAt: row.draft.updatedAt.toISOString() },
  };
}
async function read(db: Database | Transaction, scope: AgentApplicationScope, id: string): Promise<AgentApplicationDetail> {
  const [row] = await db.select(projection).from(applications).innerJoin(drafts, draftJoin).where(scoped(scope, id));
  if (!row) throw new AgentApplicationError(404, 'NOT_FOUND', 'Agent 应用不存在');
  return (await withPublication(db, scope, [view(row)]))[0];
}
async function withPublication(db: Database | Transaction, scope: AgentApplicationScope, details: AgentApplicationDetail[]) {
  if (!details.length) return details;
  const states = await loadAgentPublicationStates(db, scope);
  return details.map(detail => {
    const state = states(detail.application.id);
    return { ...detail, application: { ...detail.application, latestVersion: state.versions.at(-1)?.version ?? null, publishedVersion: state.current?.version ?? null, status: detail.application.status === 'archived' ? 'archived' as const : state.current?.configurationRevision === detail.draft.revision ? 'published' as const : 'pending_publish' as const } };
  });
}
function hasMysqlCode(error: unknown, code: string): boolean {
  if (!error || typeof error !== 'object') return false;
  const candidate = error as { code?: string; cause?: unknown };
  return candidate.code === code || (!!candidate.cause && hasMysqlCode(candidate.cause, code));
}
const cursorSchema = z.object({ id: z.uuid(), updatedAt: z.iso.datetime(), filter: z.string() }).strict();

/** 生产仓库：所有用户数据均取自 MySQL，不使用内存目录或模拟列表。 */
export class DrizzleAgentApplicationRepository implements AgentApplicationRepository {
  constructor(private readonly db: Database) {}

  async list(scope: AgentApplicationScope, query: AgentApplicationListQuery) {
    const conditions: SQL[] = [scoped(scope)!];
    const filter = JSON.stringify([scope.workspaceId, scope.userId, query.search ?? '', query.source ?? '']);
    if (query.search) {
      const escaped = query.search.replace(/[\\%_]/g, '\\$&');
      conditions.push(or(like(applications.name, `%${escaped}%`), like(applications.goal, `%${escaped}%`))!);
    }
    if (query.source) conditions.push(eq(applications.source, query.source));
    if (query.cursor) {
      try {
        const cursor = cursorSchema.parse(JSON.parse(Buffer.from(query.cursor, 'base64url').toString('utf8')));
        if (cursor.filter !== filter) throw new Error('filter changed');
        const updatedAt = new Date(cursor.updatedAt);
        conditions.push(or(lt(applications.updatedAt, updatedAt), and(eq(applications.updatedAt, updatedAt), gt(applications.id, cursor.id)))!);
      } catch { throw new AgentApplicationError(400, 'INVALID_CURSOR', '分页游标无效，请重新加载'); }
    }
    const rows = await this.db.select(projection).from(applications).innerJoin(drafts, draftJoin)
      .where(and(...conditions)).orderBy(desc(applications.updatedAt), asc(applications.id)).limit(query.limit + 1);
    const selected = rows.slice(0, query.limit), last = selected.at(-1);
    return {
      items: (await withPublication(this.db, scope, selected.map(view))).map(detail => detail.application),
      nextCursor: rows.length > query.limit && last ? Buffer.from(JSON.stringify({ id: last.application.id, updatedAt: last.application.updatedAt.toISOString(), filter })).toString('base64url') : null,
    };
  }

  get(scope: AgentApplicationScope, id: string) { return read(this.db, scope, id); }

  async create(scope: AgentApplicationScope, input: CreateAgentApplication, idempotencyKey: string) {
    const requestHash = agentApplicationHash(input);
    const keyScope = and(eq(creationKeys.workspaceId, scope.workspaceId), eq(creationKeys.ownerUserId, scope.userId), eq(creationKeys.idempotencyKey, idempotencyKey));
    const replay = async () => {
      const [key] = await this.db.select().from(creationKeys).where(keyScope);
      if (!key) return null;
      if (key.requestHash !== requestHash) throw new AgentApplicationError(409, 'IDEMPOTENCY_CONFLICT', '相同幂等键已用于不同创建请求');
      return read(this.db, scope, key.applicationId);
    };
    const existing = await replay();
    if (existing) return existing;
    try {
      return await this.db.transaction(async tx => {
        const applicationId = randomUUID(), now = new Date(), definition = initialAgentDraft(input);
        // 唯一键先行；竞争请求等待事务完成后读取相同资源，失败会整体回滚。
        await tx.insert(creationKeys).values({ id: randomUUID(), workspaceId: scope.workspaceId, ownerUserId: scope.userId, idempotencyKey, requestHash, applicationId, createdAt: now });
        await tx.insert(applications).values({ id: applicationId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, name: input.name, goal: input.goal, source: 'native', currentDraftRevision: 1, createdAt: now, updatedAt: now });
        await tx.insert(drafts).values({ applicationId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, revision: 1, schemaVersion: AGENT_APPLICATION_SCHEMA_VERSION, definition: JSON.stringify(definition), definitionHash: agentApplicationHash(definition), updatedByUserId: scope.userId, createdAt: now, updatedAt: now });
        await tx.insert(auditEvents).values({ id: randomUUID(), workspaceId: scope.workspaceId, userId: scope.userId, action: 'agent.application.created', targetId: applicationId, detail: { revision: 1, templateKey: input.templateKey } });
        const [workspace]=await tx.select({tenantId:workspaces.tenantId}).from(workspaces).where(eq(workspaces.id,scope.workspaceId));
        try{await writeAgentConfigurationFiles({tenantId:workspace?.tenantId??null,workspaceId:scope.workspaceId,applicationId,versionId:'r1',stage:'draft',definition:{...definition,name:input.name}});}
        catch{throw new AgentApplicationError(503,'CONFIGURATION_FILES_FAILED','初始配置文件生成失败，本次创建未提交，请检查运行数据目录权限');}
        return read(tx, scope, applicationId);
      });
    } catch (error) {
      if (hasMysqlCode(error, 'ER_DUP_ENTRY')) {
        const result = await replay();
        if (result) return result;
      }
      throw error;
    }
  }

  async saveDraft(scope: AgentApplicationScope, id: string, revision: number, definition: AgentDraftDefinition, applicationName?: string) {
    definition = agentDraftDefinitionSchema.parse(definition);
    if (applicationName !== undefined) applicationName = agentApplicationNameSchema.parse(applicationName);
    return this.db.transaction(async tx => {
      const [application] = await tx.select().from(applications).where(scoped(scope, id)).for('update');
      if (!application) throw new AgentApplicationError(404, 'NOT_FOUND', 'Agent 应用不存在');
      const [draft] = await tx.select().from(drafts).where(and(eq(drafts.applicationId, id), eq(drafts.workspaceId, scope.workspaceId), eq(drafts.ownerUserId, scope.userId))).for('update');
      if (!draft) throw new AgentApplicationError(404, 'NOT_FOUND', 'Agent 配置不存在');
      if (draft.revision !== revision || application.currentDraftRevision !== revision) throw new AgentApplicationError(409, 'REVISION_CONFLICT', '配置已被其他页面修改，请重新加载', { currentRevision: draft.revision });
      if (draft.schemaVersion !== AGENT_APPLICATION_SCHEMA_VERSION) throw new AgentApplicationError(409, 'SCHEMA_VERSION_UNSUPPORTED', '配置格式暂不受支持');
      await validateReferences(tx, scope, definition,id);
      const name = definition.kind === 'single' ? definition.members[0].name : applicationName ?? application.name;
      const nextRevision = revision + 1, now = new Date();
      await tx.update(drafts).set({ revision: nextRevision, definition: JSON.stringify(definition), definitionHash: agentApplicationHash(definition), updatedByUserId: scope.userId, updatedAt: now }).where(and(eq(drafts.applicationId, id), eq(drafts.revision, revision)));
      await tx.update(applications).set({ name, currentDraftRevision: nextRevision, updatedAt: now }).where(scoped(scope, id));
      await tx.insert(auditEvents).values({ id: randomUUID(), workspaceId: scope.workspaceId, userId: scope.userId, action: 'agent.draft.saved', targetId: id, detail: { previousRevision: revision, revision: nextRevision, nameChanged: name !== application.name } });
      const [workspace]=await tx.select({tenantId:workspaces.tenantId}).from(workspaces).where(eq(workspaces.id,scope.workspaceId));
      try{await writeAgentConfigurationFiles({tenantId:workspace?.tenantId??null,workspaceId:scope.workspaceId,applicationId:id,versionId:`r${nextRevision}`,stage:'draft',definition:{...definition,name}});}
      catch{throw new AgentApplicationError(503,'CONFIGURATION_FILES_FAILED','配置文件生成失败，本次保存未提交，请检查运行数据目录权限');}
      return read(tx, scope, id);
    });
  }
}

async function validateReferences(tx: Transaction, scope: AgentApplicationScope, definition: AgentDraftDefinition,applicationId:string) {
  for (const member of [...definition.members, {icon:definition.icon}]) {
    if (member.icon?.kind !== 'upload') continue;
    const [asset] = await tx.select({ id: artifacts.id }).from(artifacts).where(and(eq(artifacts.id, member.icon.assetId), eq(artifacts.workspaceId, scope.workspaceId), eq(artifacts.accountId, scope.userId), eq(artifacts.status, 'ready'), eq(artifacts.mime, 'image/webp'), isNull(artifacts.deletedAt)));
    if (!asset) throw new AgentApplicationError(404, 'ICON_NOT_FOUND', '图标不存在、未归档或不属于当前账户和空间');
  }
  const modelIds = new Set(definition.members.flatMap(member => member.deploymentId ? [member.deploymentId] : []));
  for (const id of modelIds) {
    const [model] = await tx.select({ id: deployments.id }).from(deployments)
      .innerJoin(providers, eq(deployments.providerId, providers.id)).innerJoin(credentials, and(eq(deployments.credentialId, credentials.id), eq(credentials.providerId, providers.id)))
      .where(and(eq(deployments.id, id), eq(deployments.workspaceId, scope.workspaceId), eq(deployments.ownerUserId, scope.userId), eq(deployments.enabled, true), eq(providers.workspaceId, scope.workspaceId), eq(providers.ownerUserId, scope.userId), eq(providers.enabled, true), eq(credentials.workspaceId, scope.workspaceId), eq(credentials.ownerUserId, scope.userId), eq(credentials.enabled, true), eq(credentials.revoked, false))).for('update');
    if (!model) throw new AgentApplicationError(404, 'MODEL_NOT_FOUND', '选择的模型不存在或不可用');
  }
  for (const id of new Set(definition.members.flatMap(member => member.skillVersionIds))) {
    const [resource] = await tx.select({ id: agentResourceVersions.id }).from(agentResourceVersions).innerJoin(agentResources, eq(agentResourceVersions.resourceId, agentResources.id))
      .where(and(eq(agentResourceVersions.id, id), eq(agentResourceVersions.workspaceId, scope.workspaceId), eq(agentResourceVersions.ownerUserId, scope.userId), eq(agentResources.workspaceId, scope.workspaceId), eq(agentResources.ownerUserId, scope.userId), eq(agentResources.type, 'skill'), isNull(agentResources.archivedAt))).for('update');
    if (!resource) throw new AgentApplicationError(404, 'RESOURCE_NOT_FOUND', '选择的 Skill 版本不存在或不可用');
  }
  for(const member of definition.members){
    for(const id of member.mcpConnectionIds){
      const [resource]=await tx.select({id:agentResourceVersions.id}).from(agentResourceVersions).innerJoin(agentResources,eq(agentResourceVersions.resourceId,agentResources.id)).where(and(eq(agentResourceVersions.id,id),eq(agentResourceVersions.workspaceId,scope.workspaceId),eq(agentResourceVersions.ownerUserId,scope.userId),eq(agentResources.workspaceId,scope.workspaceId),eq(agentResources.ownerUserId,scope.userId),eq(agentResources.type,'mcp'),isNull(agentResources.archivedAt)));
      if(!resource)throw new AgentApplicationError(404,'RESOURCE_NOT_FOUND','MCP 连接版本不存在或不可用');
    }
    for(const id of member.memoryResourceIds??[]){
      const [resource]=await tx.select({manifest:agentResourceVersions.manifest}).from(agentResources).innerJoin(agentResourceVersions,and(eq(agentResourceVersions.resourceId,agentResources.id),eq(agentResourceVersions.revision,agentResources.currentRevision))).where(and(eq(agentResources.id,id),eq(agentResources.workspaceId,scope.workspaceId),eq(agentResources.ownerUserId,scope.userId),eq(agentResourceVersions.workspaceId,scope.workspaceId),eq(agentResourceVersions.ownerUserId,scope.userId),eq(agentResources.type,'memory'),isNull(agentResources.archivedAt)));
      if(!resource||resource.manifest.applicationId!==applicationId||resource.manifest.memberKey!==member.key)throw new AgentApplicationError(404,'MEMORY_NOT_FOUND','记忆不存在或不属于当前应用成员');
    }
  }
}
