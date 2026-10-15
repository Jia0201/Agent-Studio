import { initializeMobileHomeTemplates } from './mobile-home-templates';
import { randomUUID } from 'node:crypto';
import { and, desc, eq, isNull } from 'drizzle-orm';
import type { Database, Transaction } from '../database';
import * as t from '../database/schema';
import { designDocumentSchema } from '../contracts/agent/design-documents';
import { mobileBindingSchema, mobilePresentationSchema, type MobileBinding, type MobilePresentation, type MobileRunInput } from '../contracts/agent/mobile-home';
import type { AgentRunView } from '../contracts/agent/executions';
import { agentApplicationHash as hash, type AgentApplicationScope as Scope } from './agent-applications';
import { AppError } from './security';
import { assertWorkspaceExecutionAccess } from './tenant-repository';
import { AgentDesignDocuments } from './agent-design-documents';
import { DrizzleAgentReleaseRepository } from './agent-release-repository';
import { DrizzleAgentExecutionRepository } from './agent-execution-repository';
import type { Env } from './env';

const documentVersion = 'studio-design-document/1', bindingVersion = 'mobile-home-session/1';
const fail = (code: string, message: string, status = 409) => new AppError(status, message, code);
const own = (scope: Scope) => and(eq(t.agentResources.workspaceId, scope.workspaceId), eq(t.agentResources.ownerUserId, scope.userId), isNull(t.agentResources.archivedAt));
type Db = Database | Transaction;
type Resource = { resource: typeof t.agentResources.$inferSelect; version: typeof t.agentResourceVersions.$inferSelect };

export interface MobileHomePort {
  presentation(scope: Scope, id: string, versionId?: string, deploymentId?: string): Promise<MobilePresentation>;
  prepare(scope: Scope, id: string, input: MobileRunInput, key: string): Promise<MobileBinding>;
  finish(scope: Scope, binding: MobileBinding, run: AgentRunView): Promise<void>;
  session(scope: Scope, id: string, sessionId: string): Promise<MobileBinding>;
  sessions(scope: Scope, id: string): Promise<{ items: { sessionId: string; homeVersionId: string; createdAt: string }[] }>;
}

/** configuration 资源保存首页会话绑定；不复制运行框架，不创建另一套会话表。 */
export class DrizzleMobileHomePort implements MobileHomePort {
  constructor(private readonly db: Database) {}
  private async access(db: Db, scope: Scope) { await assertWorkspaceExecutionAccess(db, scope.userId, scope.workspaceId); }
  private async current(db: Db, scope: Scope, id: string): Promise<Resource> {
    const [row] = await db.select({ resource: t.agentResources, version: t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions, and(eq(t.agentResourceVersions.resourceId, t.agentResources.id), eq(t.agentResourceVersions.revision, t.agentResources.currentRevision), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId))).where(and(own(scope), eq(t.agentResources.id, id)));
    if (!row) throw fail('NOT_FOUND', '首页或会话不存在', 404);
    this.valid(row.version); return row;
  }
  private valid(version: typeof t.agentResourceVersions.$inferSelect) {
    if (hash(version.manifest) !== version.contentHash) throw fail('CONTENT_HASH_MISMATCH', '首页关联版本内容校验失败');
  }
  private async version(db: Db, scope: Scope, id: string, resourceId?: string) {
    const [version] = await db.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.id, id), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, documentVersion), resourceId ? eq(t.agentResourceVersions.resourceId, resourceId) : undefined));
    if (!version) throw fail('NOT_FOUND', '首页或卡片版本不存在', 404);
    this.valid(version); await this.current(db, scope, version.resourceId); return version;
  }
  private async wasPublished(db: Db, scope: Scope, resourceId: string, versionId: string) {
    const history = await db.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.resourceId, resourceId), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, documentVersion)));
    return history.some(version => { this.valid(version); return version.manifest.action === 'publish' && version.manifest.publishedVersionId === versionId; });
  }
  private async readPresentation(db: Db, scope: Scope, id: string, versionId?: string, deploymentId?: string, publishing = false): Promise<MobilePresentation> {
    const current = await this.current(db, scope, id);
    if (current.version.schemaVersion !== documentVersion || designDocumentSchema.parse(current.version.manifest.document).kind !== 'mobile_home') throw fail('NOT_FOUND', '首页不存在', 404);
    const target = versionId ?? current.version.manifest.publishedVersionId;
    if (typeof target !== 'string') throw fail('HOME_NOT_PUBLISHED', '此首页尚未发布，请先保存并发布首页');
    const version = await this.version(db, scope, target, id), document = designDocumentSchema.parse(version.manifest.document);
    if (document.kind !== 'mobile_home') throw fail('NOT_FOUND', '首页版本不存在', 404);
    if (!publishing && !await this.wasPublished(db, scope, id, target)) throw fail('HOME_NOT_PUBLISHED', '此首页版本尚未发布');
    let resolvedDeployment: string | null = null;
    let resolvedApplication: string | null = document.applicationId;
    if (document.applicationId || deploymentId) {
      const resources = await db.select({ resource: t.agentResources, version: t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions, and(eq(t.agentResourceVersions.resourceId,t.agentResources.id),eq(t.agentResourceVersions.revision,t.agentResources.currentRevision),eq(t.agentResourceVersions.workspaceId,scope.workspaceId),eq(t.agentResourceVersions.ownerUserId,scope.userId))).where(and(own(scope),eq(t.agentResourceVersions.schemaVersion,'agent-deployment/0.1.0')));
      const pointer = resources.find(row=>row.version.manifest.kind==='agent-deployment' && (deploymentId ? row.resource.id===deploymentId : row.version.manifest.applicationId===document.applicationId));
      if (pointer) { this.valid(pointer.version); resolvedDeployment=pointer.resource.id; resolvedApplication=String(pointer.version.manifest.applicationId); }
      else if (deploymentId) throw fail('APPLICATION_NOT_DEPLOYED','智能体发布入口不存在或不可访问');
    }
    // 首页只定义外观；智能体验根据实际回复的 cardId 解析已发布卡片。
    return mobilePresentationSchema.parse({ homeId:id,versionId:version.id,revision:version.revision,applicationId:resolvedApplication,deploymentId:resolvedDeployment,document,cards:[] });
  }
  async presentation(scope: Scope, id: string, versionId?: string, deploymentId?: string) {
    await this.access(this.db, scope); return this.readPresentation(this.db, scope, id, versionId, deploymentId);
  }
  async validatePublish(scope: Scope, id: string, versionId: string) {
    await this.access(this.db, scope); return this.readPresentation(this.db, scope, id, versionId, undefined, true);
  }
  private project(row: Resource): MobileBinding {
    if (row.version.schemaVersion !== bindingVersion) throw fail('NOT_FOUND', '首页会话不存在', 404);
    return { id: row.resource.id, ...mobileBindingSchema.parse(row.version.manifest) };
  }
  private async sessionFrom(db: Db, scope: Scope, id: string, sessionId: string) {
    const rows = await this.bindings(db, scope);
    const row = rows.find(item => item.version.manifest.homeId === id && item.version.manifest.sessionId === sessionId);
    if (!row) throw fail('SESSION_NOT_FOUND', '当前首页下的会话不存在', 404); this.valid(row.version); return this.project(row);
  }
  private async bindings(db: Db, scope: Scope) {
    return db.select({ resource: t.agentResources, version: t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions, and(eq(t.agentResourceVersions.resourceId, t.agentResources.id), eq(t.agentResourceVersions.revision, t.agentResources.currentRevision), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId))).where(and(own(scope), eq(t.agentResourceVersions.schemaVersion, bindingVersion))).orderBy(desc(t.agentResources.createdAt));
  }
  async session(scope: Scope, id: string, sessionId: string) { await this.access(this.db, scope); return this.sessionFrom(this.db, scope, id, sessionId); }
  async sessions(scope: Scope, id: string) {
    await this.access(this.db, scope); await this.current(this.db, scope, id);
    return { items: (await this.bindings(this.db, scope)).flatMap(row => { this.valid(row.version); const value = this.project(row); return value.homeId === id && value.sessionId ? [{ sessionId: value.sessionId, homeVersionId: value.homeVersionId, createdAt: row.resource.createdAt.toISOString() }] : []; }) };
  }
  async prepare(scope: Scope, id: string, input: MobileRunInput, key: string) {
    return this.db.transaction(async tx => {
      await this.access(tx, scope);
      await tx.select({ id: t.users.id }).from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      if (input.sessionId) return this.sessionFrom(tx, scope, id, input.sessionId);
      const fingerprint = hash(['mobile-home-session', scope.workspaceId, scope.userId, key]);
      const resourceId = `${fingerprint.slice(0, 8)}-${fingerprint.slice(8, 12)}-5${fingerprint.slice(13, 16)}-a${fingerprint.slice(17, 20)}-${fingerprint.slice(20, 32)}`;
      const requestHash = hash({ homeId: id, input });
      const [existing] = await tx.select({ id: t.agentResources.id }).from(t.agentResources).where(and(own(scope), eq(t.agentResources.id, resourceId)));
      if (existing) { const previous = this.project(await this.current(tx, scope, resourceId)); if (previous.requestHash !== requestHash) throw fail('IDEMPOTENCY_CONFLICT', '同一提交标识已用于其他首页或消息'); return previous; }
      const presentation = await this.readPresentation(tx, scope, id);
      let selectedDeployment = presentation.deploymentId;
      if (input.applicationId) {
        const rows = await tx.select({ resource:t.agentResources,version:t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions,and(eq(t.agentResourceVersions.resourceId,t.agentResources.id),eq(t.agentResourceVersions.revision,t.agentResources.currentRevision),eq(t.agentResourceVersions.workspaceId,scope.workspaceId),eq(t.agentResourceVersions.ownerUserId,scope.userId))).where(and(own(scope),eq(t.agentResourceVersions.schemaVersion,'agent-deployment/0.1.0')));
        const pointer=rows.find(row=>row.version.manifest.kind==='agent-deployment'&&row.version.manifest.applicationId===input.applicationId);
        if(!pointer)throw fail('APPLICATION_NOT_DEPLOYED','请选择自己已发布的智能体');
        this.valid(pointer.version);selectedDeployment=pointer.resource.id;
      }
      if(!selectedDeployment)throw fail('APPLICATION_REQUIRED','发送前请选择已发布智能体；首页外观可独立使用');
      const manifest = mobileBindingSchema.parse({ kind: 'mobile-home-session', homeId: id, homeVersionId: presentation.versionId, deploymentId: selectedDeployment, requestHash, idempotencyKey: key, sessionId: null, firstRunId: null });
      await tx.insert(t.agentResources).values({ id: resourceId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, type: 'configuration', name: '手机体验会话绑定', currentRevision: 1 });
      await this.write(tx, scope, resourceId, 1, manifest);
      return { id: resourceId, ...manifest };
    });
  }
  private async write(tx: Transaction, scope: Scope, id: string, revision: number, manifest: Omit<MobileBinding, 'id'>) {
    await tx.insert(t.agentResourceVersions).values({ id: randomUUID(), resourceId: id, workspaceId: scope.workspaceId, ownerUserId: scope.userId, revision, schemaVersion: bindingVersion, contentHash: hash(manifest), manifest, createdByUserId: scope.userId });
  }
  async finish(scope: Scope, binding: MobileBinding, run: AgentRunView) {
    await this.db.transaction(async tx => {
      await this.access(tx, scope);
      await tx.select({ id: t.users.id }).from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      const row = await this.current(tx, scope, binding.id), current = this.project(row);
      if (current.sessionId) { if (current.sessionId !== run.sessionId) throw fail('SESSION_CONFLICT', '首页会话绑定冲突'); return; }
      const [saved] = await tx.select({ id: t.agentRuns.id }).from(t.agentRuns).where(and(eq(t.agentRuns.id, run.id), eq(t.agentRuns.workspaceId, scope.workspaceId), eq(t.agentRuns.ownerUserId, scope.userId), eq(t.agentRuns.sessionId, run.sessionId), eq(t.agentRuns.deploymentId, binding.deploymentId)));
      if (!saved) throw fail('NOT_FOUND', '发布运行不存在', 404);
      const manifest = mobileBindingSchema.parse({ ...row.version.manifest, sessionId: run.sessionId, firstRunId: run.id });
      await tx.update(t.agentResources).set({ currentRevision: row.resource.currentRevision + 1 }).where(and(own(scope), eq(t.agentResources.id, binding.id)));
      await this.write(tx, scope, binding.id, row.resource.currentRevision + 1, manifest);
    });
  }
}

export class MobileHomeService {
  constructor(private readonly port: MobileHomePort, private readonly release: Pick<DrizzleAgentReleaseRepository, 'invoke'>, private readonly execution: Pick<DrizzleAgentExecutionRepository, 'listRuns'>) {}
  async published(scope: Scope, id: string) { return this.port.presentation(scope, id); }
  async invoke(scope: Scope, id: string, input: MobileRunInput, key: string) {
    // 先持久化首页版本，再提交。中途断网沿用同一幂等键恢复，绝不创建替代收费任务。
    const binding = await this.port.prepare(scope, id, input, key);
    const presentation = await this.port.presentation(scope, id, binding.homeVersionId, binding.deploymentId);
    const run = await this.release.invoke(scope, binding.deploymentId, {input:input.input,...(input.sessionId?{sessionId:input.sessionId}:{})}, `mobile:${key}`);
    await this.port.finish(scope, binding, run);
    return { run, presentation };
  }
  async session(scope: Scope, id: string, sessionId: string) {
    const binding = await this.port.session(scope, id, sessionId);
    const presentation = await this.port.presentation(scope, id, binding.homeVersionId, binding.deploymentId);
    const applicationId=presentation.applicationId??presentation.document.applicationId;
    if(!applicationId)throw fail('APPLICATION_REQUIRED','会话缺少固定的智能体绑定');
    return { presentation, runs: await this.execution.listRuns(scope, applicationId, sessionId) };
  }
  sessions(scope: Scope, id: string) { return this.port.sessions(scope, id); }
}

export function mobileHomeServices(db: Database, env: Env) {
  const port = new DrizzleMobileHomePort(db), documents = new AgentDesignDocuments(db);
  const service = new MobileHomeService(port, new DrizzleAgentReleaseRepository(db, env), new DrizzleAgentExecutionRepository(db, env));
  return { service, initialize: (scope:Scope)=>initializeMobileHomeTemplates(db,scope), publish: async (scope: Scope, id: string, versionId: string, expectedRevision: number, key: string) => { await port.validatePublish(scope, id, versionId); return documents.publish(scope, id, versionId, expectedRevision, key); } };
}
