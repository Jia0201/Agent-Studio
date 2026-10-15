import { randomUUID } from 'node:crypto';
import { Readable } from 'node:stream';
import { and, asc, eq, isNull } from 'drizzle-orm';
import * as t from '../database';
import { sandboxPolicyInputSchema, sandboxFinishSchema, sandboxExecutionSpecSchema, sandboxSkillManifestSchema, type SandboxPackageInput, type SandboxPolicyInput, type SandboxInvoke, type SandboxSpec, type SandboxEvent, type SandboxFinish, type SandboxArtifact } from '../contracts/agent/sandbox';
import { agentApplicationHash, type AgentApplicationScope } from './agent-applications';
import type { DrizzleAgentExecutionRepository } from './agent-execution-repository';
import type { Env } from './env';
import { objectKey, storageDate, type StorageService } from './storage';
import { sha256, redact } from './security';
import { assertWorkspaceExecutionAccess } from './tenant-repository';
import { assertSandboxEpoch, assertSandboxFinish, assertSandboxGrant, assertSandboxPrivateScope, decodeSandboxFile, sandboxError, sandboxGrant, sandboxPackageHash, validateSandboxPackage } from './agent-sandbox';

type ExecutionContext = Awaited<ReturnType<DrizzleAgentExecutionRepository['authorizeExecution']>>;
type Execution = typeof t.agentSandboxExecutions.$inferSelect;
type Tx = t.Transaction;
type ObjectRow = typeof t.agentSandboxObjects.$inferSelect;
const terminal = new Set(['succeeded', 'failed', 'timed_out', 'unknown']);
const output = (row: Execution) => ({ executionId: row.id, status: row.status, errorCode: row.errorCode, resultAssetId: row.resultAssetId });

/** 编译/提交时使用：只读数据库事实，不下载文件，也不生成内容。 */
export async function validateSandboxResource(db: t.Database | Tx, scope: AgentApplicationScope, versionId: string) {
  const context = await assertWorkspaceExecutionAccess(db, scope.userId, scope.workspaceId);
  if (!context.tenantId) throw sandboxError(409, 'SANDBOX_TENANT_UNASSIGNED', '空间尚未确认租户归属');
  const [row] = await db.select({ package: t.agentSkillPackages, version: t.agentResourceVersions, object: t.agentSandboxObjects, policy: t.agentSandboxPolicies })
    .from(t.agentSkillPackages).innerJoin(t.agentResourceVersions, eq(t.agentResourceVersions.id, t.agentSkillPackages.resourceVersionId))
    .innerJoin(t.agentResources, eq(t.agentResources.id, t.agentSkillPackages.resourceId))
    .innerJoin(t.agentSandboxObjects, eq(t.agentSandboxObjects.id, t.agentSkillPackages.bundleAssetId))
    .innerJoin(t.agentSandboxPolicies, eq(t.agentSandboxPolicies.id, t.agentSkillPackages.policyVersionId))
    .where(and(eq(t.agentSkillPackages.resourceVersionId, versionId), eq(t.agentSkillPackages.workspaceId, scope.workspaceId), eq(t.agentSkillPackages.ownerUserId, scope.userId), eq(t.agentSkillPackages.tenantId, context.tenantId), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResources.workspaceId, scope.workspaceId), eq(t.agentResources.ownerUserId, scope.userId), isNull(t.agentResources.archivedAt)));
  if (!row || row.package.status !== 'ready' || row.object.status !== 'ready' || !row.policy.enabled || row.object.workspaceId !== scope.workspaceId || row.object.ownerUserId !== scope.userId || row.object.resourceVersionId !== versionId || row.version.contentAssetId !== row.object.id)
    throw sandboxError(409, 'SANDBOX_RESOURCE_UNAVAILABLE', '脚本包、私有文件或已审批执行策略不可用');
  const manifest = sandboxSkillManifestSchema.parse(row.version.manifest);
  if (manifest.packageHash !== row.package.packageHash || manifest.policyVersionId !== row.policy.id || manifest.entrypoint !== row.package.entrypoint || agentApplicationHash(manifest) !== row.version.contentHash)
    throw sandboxError(409, 'SANDBOX_RESOURCE_HASH_MISMATCH', '脚本版本、指令或执行绑定完整性不符');
  return { ...row, manifest };
}

/** 正式数据库/私有 MinIO 实现，无静态回退、进程去重 Map 或宿主执行。 */
export class AgentSandboxRepository {
  constructor(private readonly db: t.Database, private readonly env: Env, private readonly storage: StorageService) {}
  private key() { return this.env.AGENT_CONTROL_PLANE_KEY ?? ''; }

  private async scope(db: t.Database | Tx, scope: AgentApplicationScope) {
    const context = await assertWorkspaceExecutionAccess(db, scope.userId, scope.workspaceId);
    if (!context.tenantId) throw sandboxError(409, 'SANDBOX_TENANT_UNASSIGNED', '旧空间尚未确认租户归属，不能执行脚本');
    return context.tenantId;
  }
  private async platform(scope: AgentApplicationScope) {
    await this.scope(this.db, scope);
    const [row] = await this.db.select({ id: t.platformRoleGrants.id }).from(t.platformRoleGrants)
      .where(and(eq(t.platformRoleGrants.userId, scope.userId), eq(t.platformRoleGrants.role, 'platform_admin'), eq(t.platformRoleGrants.enabled, true)));
    if (!row) throw sandboxError(403, 'PLATFORM_ADMIN_REQUIRED', '只有平台管理员可以审批执行镜像和联网策略');
  }
  async listPolicies(scope: AgentApplicationScope) {
    await this.scope(this.db, scope);
    return this.db.select({ id: t.agentSandboxPolicies.id, name: t.agentSandboxPolicies.name, image: t.agentSandboxPolicies.image, network: t.agentSandboxPolicies.network, timeoutSeconds: t.agentSandboxPolicies.timeoutSeconds, maxOutputBytes: t.agentSandboxPolicies.maxOutputBytes })
      .from(t.agentSandboxPolicies).where(eq(t.agentSandboxPolicies.enabled, true)).orderBy(asc(t.agentSandboxPolicies.createdAt));
  }
  async createPolicy(scope: AgentApplicationScope, raw: SandboxPolicyInput) {
    await this.platform(scope); const input = sandboxPolicyInputSchema.parse(raw), requestHash = sha256(JSON.stringify(input));
    return this.db.transaction(async tx => {
      await tx.select({ id: t.users.id }).from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      const [previous] = await tx.select().from(t.agentSandboxPolicies).where(and(eq(t.agentSandboxPolicies.createdByUserId, scope.userId), eq(t.agentSandboxPolicies.idempotencyKey, input.idempotencyKey)));
      if (previous) {
        if (previous.requestHash !== requestHash) throw sandboxError(409, 'IDEMPOTENCY_CONFLICT', '相同幂等键不能提交不同策略');
        return { id: previous.id };
      }
      const id = randomUUID();
      await tx.insert(t.agentSandboxPolicies).values({ id, name: input.name, createdByUserId: scope.userId, idempotencyKey: input.idempotencyKey, requestHash, image: input.image, network: { ...input.network, versionId: id }, timeoutSeconds: input.timeoutSeconds, maxOutputBytes: input.maxOutputBytes });
      await tx.insert(t.auditEvents).values({ id: randomUUID(), workspaceId: scope.workspaceId, userId: scope.userId, action: 'sandbox.policy.approved', targetId: id, detail: { requestHash } });
      return { id };
    });
  }
  async revokePolicy(scope: AgentApplicationScope, id: string) {
    await this.platform(scope);
    await this.db.transaction(async tx => {
      await tx.update(t.agentSandboxPolicies).set({ enabled: false, revokedAt: new Date() }).where(eq(t.agentSandboxPolicies.id, id));
      await tx.insert(t.auditEvents).values({ id: randomUUID(), workspaceId: scope.workspaceId, userId: scope.userId, action: 'sandbox.policy.revoked', targetId: id, detail: {} });
    });
    return { revoked: true };
  }
  private async policy(db: t.Database | Tx, id: string) {
    const [policy] = await db.select().from(t.agentSandboxPolicies).where(and(eq(t.agentSandboxPolicies.id, id), eq(t.agentSandboxPolicies.enabled, true)));
    if (!policy) throw sandboxError(409, 'SANDBOX_POLICY_UNAVAILABLE', '执行环境尚未审批或已撤销');
    return policy;
  }
  private objectPath(scope: AgentApplicationScope, businessSessionId: string, id: string) {
    return objectKey({ environment: ({ development: 'dev', test: 'test', production: 'prod' } as const)[this.env.APP_ENV], accountId: scope.userId, sessionId: businessSessionId, date: storageDate(), category: 'attachments', assetId: id, ext: 'bin' });
  }
  async createPackage(scope: AgentApplicationScope, raw: SandboxPackageInput) {
    const { input, manifest } = validateSandboxPackage(raw), requestHash = sha256(JSON.stringify(input));
    const bundle = Buffer.from(JSON.stringify(input.files)), digest = sha256(bundle);
    const reserved = await this.db.transaction(async tx => {
      const tenantId = await this.scope(tx, scope);
      await tx.select({ id: t.users.id }).from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      const [prior] = await tx.select().from(t.agentSkillPackages).where(and(eq(t.agentSkillPackages.workspaceId, scope.workspaceId), eq(t.agentSkillPackages.ownerUserId, scope.userId), eq(t.agentSkillPackages.idempotencyKey, input.idempotencyKey)));
      if (prior) {
        assertSandboxPrivateScope({ tenantId, workspaceId: scope.workspaceId, ownerUserId: scope.userId }, prior);
        if (prior.requestHash !== requestHash) throw sandboxError(409, 'IDEMPOTENCY_CONFLICT', '相同幂等键不能导入另一份包');
        return prior;
      }
      await this.policy(tx, input.policyVersionId);
      const id = randomUUID(), resourceId = randomUUID(), resourceVersionId = randomUUID(), bundleAssetId = randomUUID();
      await tx.insert(t.businessSessions).values({ id, workspaceId: scope.workspaceId, accountId: scope.userId, kind: 'experiment' });
      const row = { id, tenantId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, resourceId, resourceVersionId, policyVersionId: input.policyVersionId, idempotencyKey: input.idempotencyKey, requestHash, packageHash: input.packageHash, entrypoint: input.entrypoint, bundleAssetId, fileManifest: manifest, status: 'uploading' as const };
      await tx.insert(t.agentSkillPackages).values(row);
      await tx.insert(t.agentSandboxObjects).values({ id: bundleAssetId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, resourceVersionId, purpose: 'package', outputKey: 'package', objectKey: this.objectPath(scope, id, bundleAssetId), sha256: digest, bytes: bundle.length, status: 'uploading' });
      return row;
    });
    if (reserved.status !== 'ready') {
      await this.writeObject(reserved.bundleAssetId, bundle);
      await this.db.transaction(async tx => {
        const tenantId = await this.scope(tx, scope); await this.policy(tx, input.policyVersionId);
        const [row] = await tx.select().from(t.agentSkillPackages).where(eq(t.agentSkillPackages.id, reserved.id)).for('update');
        assertSandboxPrivateScope({ tenantId, workspaceId: scope.workspaceId, ownerUserId: scope.userId }, row);
        if (row.status === 'ready') return;
        // 上传成功以后才发布可供编译器绑定的正式资源版本。
        await tx.insert(t.agentResources).values({ id: row.resourceId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, type: 'skill', name: input.name, currentRevision: 1 });
        const manifest = sandboxSkillManifestSchema.parse({ name: input.name, description: input.description, instructions: input.instructions, executionMode: 'sandbox', scriptsDeclared: true, policyVersionId: row.policyVersionId, packageHash: row.packageHash, entrypoint: row.entrypoint });
        await tx.insert(t.agentResourceVersions).values({ id: row.resourceVersionId, resourceId: row.resourceId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, revision: 1, schemaVersion: 'agent-skill-package/0.1.0', contentHash: agentApplicationHash(manifest), contentAssetId: row.bundleAssetId, manifest, createdByUserId: scope.userId });
        await tx.update(t.agentSkillPackages).set({ status: 'ready' }).where(eq(t.agentSkillPackages.id, row.id));
        await tx.insert(t.auditEvents).values({ id: randomUUID(), workspaceId: scope.workspaceId, userId: scope.userId, action: 'sandbox.package.imported', targetId: row.resourceVersionId, detail: { packageHash: row.packageHash, fileCount: row.fileManifest.length } });
      });
    }
    return { id: reserved.resourceId, versionId: reserved.resourceVersionId, packageHash: reserved.packageHash, status: 'ready' };
  }
  private async writeObject(id: string, bytes: Buffer) {
    const [row] = await this.db.select().from(t.agentSandboxObjects).where(eq(t.agentSandboxObjects.id, id));
    if (!row || row.bytes !== bytes.length || row.sha256 !== sha256(bytes)) throw sandboxError(409, 'SANDBOX_ASSET_CONFLICT', '资产内容与预留意图不符');
    if (row.status === 'ready') return;
    const info = await this.storage.put(row.objectKey, Readable.from(bytes), 'application/octet-stream');
    if (info.size !== row.bytes) throw sandboxError(503, 'SANDBOX_ASSET_SIZE_MISMATCH', '私有资产写入大小不符');
    await this.db.update(t.agentSandboxObjects).set({ status: 'ready' }).where(eq(t.agentSandboxObjects.id, id));
  }
  private async readObject(row: ObjectRow, maxBytes: number) {
    if (row.status !== 'ready' || row.bytes > maxBytes) throw sandboxError(409, 'SANDBOX_ASSET_NOT_READY', '私有资产尚未归档完成');
    const source = await this.storage.read(row.objectKey); const chunks: Buffer[] = []; let size = 0;
    try {
      for await (const chunk of source.body) {
        const buffer = Buffer.from(chunk); size += buffer.length;
        if (size > maxBytes || size > row.bytes) throw sandboxError(413, 'SANDBOX_ASSET_TOO_LARGE', '私有资产超出冻结大小');
        chunks.push(buffer);
      }
    } finally { source.body.destroy(); }
    const bytes = Buffer.concat(chunks);
    if (size !== row.bytes || sha256(bytes) !== row.sha256) throw sandboxError(409, 'SANDBOX_ASSET_HASH_MISMATCH', '私有资产完整性不符');
    return bytes;
  }
  private async package(db: t.Database | Tx, context: ExecutionContext, versionId: string, memberKey?: string) {
    const members = memberKey ? context.snapshot.members.filter(member => member.key === memberKey) : context.snapshot.members;
    if (!members.some(member => member.skillVersionIds.includes(versionId))) throw sandboxError(404, 'RESOURCE_NOT_FOUND', '资源未绑定到当前成员');
    const [row] = await db.select({ package: t.agentSkillPackages, version: t.agentResourceVersions }).from(t.agentSkillPackages)
      .innerJoin(t.agentResourceVersions, eq(t.agentResourceVersions.id, t.agentSkillPackages.resourceVersionId))
      .innerJoin(t.agentResources, eq(t.agentResources.id, t.agentSkillPackages.resourceId))
      .where(and(eq(t.agentSkillPackages.resourceVersionId, versionId), eq(t.agentSkillPackages.workspaceId, context.run.workspaceId), eq(t.agentSkillPackages.ownerUserId, context.run.ownerUserId), eq(t.agentSkillPackages.status, 'ready'), isNull(t.agentResources.archivedAt)));
    if (!row) throw sandboxError(404, 'RESOURCE_NOT_FOUND', '脚本包不存在或尚未完成私有归档');
    return row;
  }
  async describe(context: ExecutionContext, versionId: string) {
    await this.package(this.db, context, versionId);
    const row = await validateSandboxResource(this.db, { workspaceId: context.run.workspaceId, userId: context.run.ownerUserId }, versionId);
    return { resourceVersionId: versionId, contentHash: row.version.contentHash, ...row.manifest };
  }
  async getPackage(scope: AgentApplicationScope, versionId: string) {
    const tenantId = await this.scope(this.db, scope);
    const [row] = await this.db.select({ package: t.agentSkillPackages, version: t.agentResourceVersions, object: t.agentSandboxObjects }).from(t.agentSkillPackages)
      .innerJoin(t.agentResourceVersions, eq(t.agentResourceVersions.id, t.agentSkillPackages.resourceVersionId))
      .innerJoin(t.agentSandboxObjects, eq(t.agentSandboxObjects.id, t.agentSkillPackages.bundleAssetId))
      .where(and(eq(t.agentSkillPackages.resourceVersionId, versionId), eq(t.agentSkillPackages.workspaceId, scope.workspaceId), eq(t.agentSkillPackages.ownerUserId, scope.userId), eq(t.agentSkillPackages.tenantId, tenantId), eq(t.agentSkillPackages.status, 'ready')));
    if (!row || row.object.workspaceId !== scope.workspaceId || row.object.ownerUserId !== scope.userId || row.version.workspaceId !== scope.workspaceId || row.version.ownerUserId !== scope.userId)
      throw sandboxError(404, 'RESOURCE_NOT_FOUND', '脚本包不存在');
    const manifest = sandboxSkillManifestSchema.parse(row.version.manifest);
    if (agentApplicationHash(manifest) !== row.version.contentHash || manifest.packageHash !== row.package.packageHash)
      throw sandboxError(409, 'SANDBOX_RESOURCE_HASH_MISMATCH', '脚本包元数据完整性不符');
    const files = JSON.parse((await this.readObject(row.object, 3_000_000)).toString('utf8')) as SandboxSpec['files'];
    for (const file of files) decodeSandboxFile(file);
    if (sandboxPackageHash(files) !== row.package.packageHash) throw sandboxError(409, 'SKILL_PACKAGE_HASH_MISMATCH', '包文件清单摘要不符');
    return { id: row.package.resourceId, versionId, revision: row.version.revision, contentHash: row.version.contentHash, ...manifest, files };
  }
  private async activeRun(tx: Tx, runId: string, epoch: number) {
    const [run] = await tx.select().from(t.agentRuns).where(eq(t.agentRuns.id, runId)).for('update');
    if (!run || Number(run.leaseEpoch) !== epoch || run.status !== 'running' || !run.leaseUntil || run.leaseUntil <= new Date())
      throw sandboxError(409, 'STALE_LEASE', '运行已停止、撤权或执行租约到期');
    const tenantId = await this.scope(tx, { workspaceId: run.workspaceId, userId: run.ownerUserId });
    const [identity] = await tx.select({ id: t.agentExecutionIdentities.id }).from(t.agentExecutionIdentities).where(and(eq(t.agentExecutionIdentities.id, run.executionIdentityId), eq(t.agentExecutionIdentities.workspaceId, run.workspaceId), eq(t.agentExecutionIdentities.ownerUserId, run.ownerUserId), eq(t.agentExecutionIdentities.status, 'active')));
    if (!identity) throw sandboxError(409, 'EXECUTION_REVOKED', '执行身份已撤销');
    return { run, tenantId };
  }
  async reserve(context: ExecutionContext, versionId: string, input: SandboxInvoke) {
    if (Buffer.byteLength(JSON.stringify(input.input)) > 65_536) throw sandboxError(413, 'SANDBOX_INPUT_TOO_LARGE', '脚本输入超过限制');
    const requestHash = sha256(JSON.stringify({ resourceVersionId: versionId, ...input }));
    const result = await this.db.transaction(async tx => {
      const { run, tenantId } = await this.activeRun(tx, context.run.id, Number(context.run.leaseEpoch));
      const [prior] = await tx.select().from(t.agentSandboxExecutions).where(and(eq(t.agentSandboxExecutions.runId, run.id), eq(t.agentSandboxExecutions.operationId, input.operationId)));
      if (prior) {
        assertSandboxPrivateScope({ tenantId, workspaceId: run.workspaceId, ownerUserId: run.ownerUserId }, prior);
        if (prior.requestHash !== requestHash) throw sandboxError(409, 'IDEMPOTENCY_CONFLICT', '同一工具操作不能改换脚本或参数');
        return { execution: prior, created: false };
      }
      await this.package(tx, context, versionId, input.memberKey);
      const bound = await validateSandboxResource(tx, { workspaceId: run.workspaceId, userId: run.ownerUserId }, versionId), policy = bound.policy;
      if (bound.package.tenantId !== tenantId) throw sandboxError(404, 'RESOURCE_NOT_FOUND', '脚本不属于当前租户');
      const [collision] = await tx.select({ id: t.agentOperationLedger.id }).from(t.agentOperationLedger).where(and(eq(t.agentOperationLedger.runId, run.id), eq(t.agentOperationLedger.operationId, input.operationId)));
      if (collision) throw sandboxError(409, 'OPERATION_CONFLICT', '操作标识已经用于其他工具');
      const id = randomUUID(), spec: Omit<SandboxSpec, 'files'> = { schemaVersion: 'skill-sandbox/0.1.0', executionId: id, operationId: input.operationId, tenantId, workspaceId: run.workspaceId, ownerUserId: run.ownerUserId, runId: run.id, resourceVersionId: versionId, environmentVersionId: policy.id, leaseEpoch: Number(run.leaseEpoch), memberKey: input.memberKey, packageHash: bound.package.packageHash, image: policy.image, entrypoint: bound.package.entrypoint, input: input.input, timeoutSeconds: policy.timeoutSeconds, maxOutputBytes: policy.maxOutputBytes, network: policy.network };
      const row = { id, tenantId, workspaceId: run.workspaceId, ownerUserId: run.ownerUserId, runId: run.id, operationId: input.operationId, resourceVersionId: versionId, policyVersionId: policy.id, memberKey: input.memberKey, runEpoch: Number(run.leaseEpoch), requestHash, spec, status: 'pending' as const, grantExpiresAt: new Date(Date.now() + (policy.timeoutSeconds + 120) * 1000) };
      // 沙箱操作与通用有副作用账本同事务提交，未知结果绝不重派。
      await tx.insert(t.agentSandboxExecutions).values(row);
      await tx.insert(t.agentOperationLedger).values({ id: randomUUID(), workspaceId: run.workspaceId, ownerUserId: run.ownerUserId, runId: run.id, operationId: input.operationId, operationType: 'skill.sandbox', requestHash, status: 'submitted', upstreamRequestId: id });
      const [execution] = await tx.select().from(t.agentSandboxExecutions).where(eq(t.agentSandboxExecutions.id, id));
      return { execution, created: true };
    });
    return { ...result, grantToken: sandboxGrant(this.key(), result.execution) };
  }
  private async authorized<T>(id: string, token: string, action: (tx: Tx, row: Execution) => Promise<T>) {
    const [peek] = await this.db.select().from(t.agentSandboxExecutions).where(eq(t.agentSandboxExecutions.id, id));
    if (!peek) throw sandboxError(401, 'SANDBOX_GRANT_INVALID', '沙箱执行授权无效');
    assertSandboxGrant(this.key(), token, peek);
    return this.db.transaction(async tx => {
      const { run, tenantId } = await this.activeRun(tx, peek.runId, peek.runEpoch);
      const [row] = await tx.select().from(t.agentSandboxExecutions).where(eq(t.agentSandboxExecutions.id, id)).for('update');
      assertSandboxGrant(this.key(), token, row);
      if (row.tenantId !== tenantId || row.ownerUserId !== run.ownerUserId || row.workspaceId !== run.workspaceId) throw sandboxError(404, 'RESOURCE_NOT_FOUND', '执行范围不符');
      await validateSandboxResource(tx, { workspaceId: row.workspaceId, userId: row.ownerUserId }, row.resourceVersionId);
      return action(tx, row);
    });
  }
  async claim(id: string, token: string) {
    // 私有读取在 claim 之前完成；事务只负责一次性接受，读取失败不会消耗执行机会。
    const ready = await this.authorized(id, token, async (tx, row) => {
      if (row.status !== 'pending') return { execution: row, asset: null };
      const [pack] = await tx.select().from(t.agentSkillPackages).where(eq(t.agentSkillPackages.resourceVersionId, row.resourceVersionId));
      const [asset] = await tx.select().from(t.agentSandboxObjects).where(eq(t.agentSandboxObjects.id, pack.bundleAssetId));
      return { execution: row, asset };
    });
    if (!ready.asset) return { accepted: false, ...output(ready.execution) };
    const files = JSON.parse((await this.readObject(ready.asset, 3_000_000)).toString('utf8'));
    const spec = sandboxExecutionSpecSchema.parse({ ...ready.execution.spec, files });
    // 再次复核文件摘要，不信任 MinIO 中 JSON 中的嵌套声明。
    for (const file of spec.files) decodeSandboxFile(file);
    if (sandboxPackageHash(spec.files) !== spec.packageHash) throw sandboxError(409, 'SKILL_PACKAGE_HASH_MISMATCH', '冻结包清单摘要不符');
    return this.authorized(id, token, async (tx, row) => {
      if (row.status !== 'pending') return { accepted: false, ...output(row) };
      await tx.update(t.agentSandboxExecutions).set({ status: 'running', leaseUntil: new Date(Date.now() + (row.spec.timeoutSeconds + 30) * 1000) }).where(eq(t.agentSandboxExecutions.id, id));
      return { accepted: true, spec };
    });
  }
  async event(id: string, token: string, input: SandboxEvent) {
    return this.authorized(id, token, async (tx, row) => {
      assertSandboxEpoch(row.runEpoch, input.leaseEpoch);
      if (input.operationId !== row.operationId) throw sandboxError(409, 'SANDBOX_OPERATION_MISMATCH', '事件操作标识不符');
      const payloadHash = sha256(JSON.stringify(input));
      const [prior] = await tx.select().from(t.agentSandboxEvents).where(and(eq(t.agentSandboxEvents.executionId, id), eq(t.agentSandboxEvents.sourceEventId, input.sourceEventId)));
      if (prior) {
        if (prior.payloadHash !== payloadHash) throw sandboxError(409, 'SANDBOX_EVENT_CONFLICT', '事件重放内容不符');
        return { accepted: true, duplicate: true };
      }
      if (row.status !== 'running' || !row.leaseUntil || row.leaseUntil <= new Date() || input.sequence !== row.lastSequence + 1) throw sandboxError(409, 'SANDBOX_EVENT_ORDER', '执行已结束、超时或事件顺序不连续');
      await tx.insert(t.agentSandboxEvents).values({ id: randomUUID(), executionId: id, sourceEventId: input.sourceEventId, sequence: input.sequence, payloadHash, event: input.event });
      await tx.update(t.agentSandboxExecutions).set({ lastSequence: input.sequence }).where(eq(t.agentSandboxExecutions.id, id));
      return { accepted: true, duplicate: false };
    });
  }
  private async reserveOutput(id: string, token: string, epoch: number, key: string, bytes: Buffer, purpose: 'output' | 'result') {
    return this.authorized(id, token, async (tx, row) => {
      assertSandboxEpoch(row.runEpoch, epoch);
      if (row.status !== 'running') {
        if (!(purpose === 'result' && row.resultHash)) throw sandboxError(409, 'SANDBOX_NOT_RUNNING', '执行结果不能继续追加');
      }
      const [existing] = await tx.select().from(t.agentSandboxObjects).where(and(eq(t.agentSandboxObjects.executionId, id), eq(t.agentSandboxObjects.outputKey, key)));
      if (existing) {
        if (existing.sha256 !== sha256(bytes) || existing.bytes !== bytes.length || existing.purpose !== purpose) throw sandboxError(409, 'SANDBOX_OUTPUT_CONFLICT', '同一产物名不能覆盖为不同内容');
        return existing;
      }
      const assets = await tx.select({ bytes: t.agentSandboxObjects.bytes }).from(t.agentSandboxObjects).where(and(eq(t.agentSandboxObjects.executionId, id), eq(t.agentSandboxObjects.purpose, 'output')));
      if (purpose === 'output' && (assets.length >= 8 || assets.reduce((sum, asset) => sum + asset.bytes, bytes.length) > 2_097_152)) throw sandboxError(413, 'SANDBOX_ARTIFACT_QUOTA', '脚本产物超过数量或总大小限制');
      const [run] = await tx.select().from(t.agentRuns).where(eq(t.agentRuns.id, row.runId));
      const [session] = await tx.select().from(t.agentSessions).where(eq(t.agentSessions.id, run.sessionId));
      const assetId = randomUUID();
      const object = { id: assetId, workspaceId: row.workspaceId, ownerUserId: row.ownerUserId, executionId: id, purpose, outputKey: key, objectKey: this.objectPath({ workspaceId: row.workspaceId, userId: row.ownerUserId }, session.businessSessionId, assetId), sha256: sha256(bytes), bytes: bytes.length, status: 'uploading' as const };
      await tx.insert(t.agentSandboxObjects).values(object); return object;
    });
  }
  async artifact(id: string, token: string, input: SandboxArtifact) {
    const bytes = decodeSandboxFile({ path: input.outputKey, contentBase64: input.contentBase64, sha256: input.sha256 });
    if (input.outputKey === '_result') throw sandboxError(400, 'SANDBOX_OUTPUT_KEY_RESERVED', '结果保留名称不可写入');
    const asset = await this.reserveOutput(id, token, input.leaseEpoch, input.outputKey, bytes, 'output');
    await this.writeObject(asset.id, bytes);
    return { assetId: asset.id, bytes: bytes.length, sha256: asset.sha256 };
  }
  async finish(id: string, token: string, raw: SandboxFinish) {
    const input = sandboxFinishSchema.parse(raw);
    const resultHash = await this.authorized(id, token, async (_tx, row) => {
      assertSandboxEpoch(row.runEpoch, input.leaseEpoch);
      return assertSandboxFinish(row.status, row.resultHash, input, row.spec.maxOutputBytes);
    });
    const safe = { ...input, stdout: String(redact(input.stdout)), stderr: String(redact(input.stderr)) };
    const bytes = Buffer.from(JSON.stringify(safe)), asset = await this.reserveOutput(id, token, input.leaseEpoch, '_result', bytes, 'result');
    await this.writeObject(asset.id, bytes);
    return this.authorized(id, token, async (tx, row) => {
      assertSandboxFinish(row.status, row.resultHash, input, row.spec.maxOutputBytes);
      if (row.resultHash) return { accepted: true, duplicate: true, ...output(row) };
      await tx.update(t.agentSandboxExecutions).set({ status: input.status, resultHash, resultAssetId: asset.id, errorCode: input.errorCode ?? null, completedAt: new Date() }).where(eq(t.agentSandboxExecutions.id, id));
      await tx.update(t.agentOperationLedger).set({ status: input.status === 'succeeded' ? 'succeeded' : input.status === 'unknown' ? 'unknown' : 'failed', resultRef: asset.id, lastErrorCode: input.errorCode ?? null }).where(and(eq(t.agentOperationLedger.runId, row.runId), eq(t.agentOperationLedger.operationId, row.operationId)));
      return { accepted: true, duplicate: false, executionId: id, status: input.status, resultAssetId: asset.id };
    });
  }
  async unknown(id: string) {
    // 网络返回丢失不重派；只允许将非终态标为未知，不覆盖 broker 已落库的成功。
    await this.db.transaction(async tx => {
      const [row] = await tx.select().from(t.agentSandboxExecutions).where(eq(t.agentSandboxExecutions.id, id)).for('update');
      if (!row || terminal.has(row.status)) return;
      await tx.update(t.agentSandboxExecutions).set({ status: 'unknown', errorCode: 'SANDBOX_RESULT_UNKNOWN', completedAt: new Date() }).where(eq(t.agentSandboxExecutions.id, id));
      await tx.update(t.agentOperationLedger).set({ status: 'unknown', lastErrorCode: 'SANDBOX_RESULT_UNKNOWN' }).where(and(eq(t.agentOperationLedger.runId, row.runId), eq(t.agentOperationLedger.operationId, row.operationId)));
    });
  }
  async result(scope: AgentApplicationScope, id: string) {
    const tenantId = await this.scope(this.db, scope);
    let [row] = await this.db.select().from(t.agentSandboxExecutions).where(and(eq(t.agentSandboxExecutions.id, id), eq(t.agentSandboxExecutions.workspaceId, scope.workspaceId), eq(t.agentSandboxExecutions.ownerUserId, scope.userId)));
    if (!row) throw sandboxError(404, 'SANDBOX_NOT_FOUND', '执行不存在');
    assertSandboxPrivateScope({ tenantId, workspaceId: scope.workspaceId, ownerUserId: scope.userId }, row);
    // 服务重启后不依赖内存定时器；读取时把过期未决操作收敛为未知，绝不重派脚本。
    if (!terminal.has(row.status) && (row.grantExpiresAt <= new Date() || (row.status === 'running' && row.leaseUntil && row.leaseUntil <= new Date()))) {
      await this.unknown(id);
      [row] = await this.db.select().from(t.agentSandboxExecutions).where(eq(t.agentSandboxExecutions.id, id));
    }
    let result = null;
    if (row.resultAssetId) {
      const [asset] = await this.db.select().from(t.agentSandboxObjects).where(eq(t.agentSandboxObjects.id, row.resultAssetId));
      if (!asset || asset.executionId !== row.id || asset.purpose !== 'result') throw sandboxError(404, 'SANDBOX_ASSET_NOT_FOUND', '结果资产不存在');
      assertSandboxPrivateScope({ tenantId, workspaceId: scope.workspaceId, ownerUserId: scope.userId }, row, asset);
      result = JSON.parse((await this.readObject(asset, 6_500_000)).toString('utf8'));
    }
    const artifacts = await this.db.select({ id: t.agentSandboxObjects.id, name: t.agentSandboxObjects.outputKey, bytes: t.agentSandboxObjects.bytes, sha256: t.agentSandboxObjects.sha256 }).from(t.agentSandboxObjects)
      .where(and(eq(t.agentSandboxObjects.executionId, id), eq(t.agentSandboxObjects.workspaceId, scope.workspaceId), eq(t.agentSandboxObjects.ownerUserId, scope.userId), eq(t.agentSandboxObjects.purpose, 'output'), eq(t.agentSandboxObjects.status, 'ready')));
    const events = await this.db.select({ sequence: t.agentSandboxEvents.sequence, event: t.agentSandboxEvents.event }).from(t.agentSandboxEvents).where(eq(t.agentSandboxEvents.executionId, id)).orderBy(asc(t.agentSandboxEvents.sequence));
    return { ...output(row), result, artifacts, events };
  }
  async asset(scope: AgentApplicationScope, id: string) {
    const tenantId = await this.scope(this.db, scope);
    const [asset] = await this.db.select().from(t.agentSandboxObjects).where(and(eq(t.agentSandboxObjects.id, id), eq(t.agentSandboxObjects.workspaceId, scope.workspaceId), eq(t.agentSandboxObjects.ownerUserId, scope.userId)));
    if (!asset) throw sandboxError(404, 'SANDBOX_ASSET_NOT_FOUND', '资产不存在');
    let parent: { tenantId: string; workspaceId: string; ownerUserId: string } | undefined;
    if (asset.executionId) [parent] = await this.db.select().from(t.agentSandboxExecutions).where(eq(t.agentSandboxExecutions.id, asset.executionId));
    else if (asset.resourceVersionId) [parent] = await this.db.select().from(t.agentSkillPackages).where(eq(t.agentSkillPackages.resourceVersionId, asset.resourceVersionId));
    assertSandboxPrivateScope({ tenantId, workspaceId: scope.workspaceId, ownerUserId: scope.userId }, parent, asset);
    return { bytes: await this.readObject(asset, 6_500_000), name: asset.outputKey };
  }
}
