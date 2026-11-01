import { randomUUID } from 'node:crypto';
import { and, desc, eq, isNull } from 'drizzle-orm';
import type { Database } from '../database';
import * as t from '../database/schema';
import { agentTestSuiteSchema, evaluateAgentCase, type AgentTestSuite, startAgentTestBatchSchema } from '../contracts/agent/testing';
import type { z } from 'zod';
import { AppError } from './security';
import { agentApplicationHash as hash, type AgentApplicationScope as Scope } from './agent-applications';
import { DrizzleAgentExecutionRepository } from './agent-execution-repository';
import type { Env } from './env';

// 用已有版本资源保存测试定义和批次意图；结果始终读取真实 Run 和事件。
export class AgentTesting {
  constructor(private readonly db: Database, private readonly env: Env) {}
  private async application(scope: Scope, id: string) {
    const [app] = await this.db.select({ id: t.agentApplications.id }).from(t.agentApplications).where(and(eq(t.agentApplications.id, id), eq(t.agentApplications.workspaceId, scope.workspaceId), eq(t.agentApplications.ownerUserId, scope.userId), isNull(t.agentApplications.archivedAt)));
    if (!app) throw new AppError(404, '应用不存在', 'NOT_FOUND');
  }
  async list(scope: Scope, applicationId: string) {
    await this.application(scope, applicationId);
    const rows = await this.db.select({ resource: t.agentResources, version: t.agentResourceVersions }).from(t.agentResources).innerJoin(t.agentResourceVersions, and(eq(t.agentResourceVersions.resourceId, t.agentResources.id), eq(t.agentResourceVersions.revision, t.agentResources.currentRevision))).where(and(eq(t.agentResources.workspaceId, scope.workspaceId), eq(t.agentResources.ownerUserId, scope.userId), eq(t.agentResources.type, 'configuration'), isNull(t.agentResources.archivedAt))).orderBy(desc(t.agentResources.updatedAt));
    return { items: rows.filter(row => row.version.manifest.kind === 'agent-test-suite' && row.version.manifest.applicationId === applicationId).map(row => ({ id: row.resource.id, versionId: row.version.id, revision: row.version.revision, ...agentTestSuiteSchema.parse(row.version.manifest.suite) })) };
  }
  async save(scope: Scope, suite: AgentTestSuite, key: string, id?: string, expectedRevision = 0) {
    await this.application(scope, suite.applicationId);
    const requestHash = hash({ suite, id, expectedRevision });
    return this.db.transaction(async tx => {
      await tx.select().from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      const prior = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, 'agent-test-suite/1')));
      const replay = prior.find(row => row.manifest.idempotencyKey === key);
      if (replay) { if (replay.manifest.requestHash !== requestHash) throw new AppError(409, '幂等键与请求内容冲突', 'IDEMPOTENCY_CONFLICT'); return { id: replay.resourceId, versionId: replay.id, revision: replay.revision }; }
      const resourceId = id ?? randomUUID();
      if (id) {
        const [resource] = await tx.select().from(t.agentResources).where(and(eq(t.agentResources.id, id), eq(t.agentResources.workspaceId, scope.workspaceId), eq(t.agentResources.ownerUserId, scope.userId), isNull(t.agentResources.archivedAt))).for('update');
        const current = prior.find(row => row.resourceId === id && row.revision === resource?.currentRevision);
        if (!current || current.manifest.applicationId !== suite.applicationId) throw new AppError(404, '测试集不存在', 'NOT_FOUND');
        if (resource?.currentRevision !== expectedRevision) throw new AppError(409, '测试集已被其他页面更新', 'REVISION_CONFLICT');
        await tx.update(t.agentResources).set({ name: suite.name, currentRevision: expectedRevision + 1 }).where(eq(t.agentResources.id, id));
      } else await tx.insert(t.agentResources).values({ id: resourceId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, type: 'configuration', name: suite.name, currentRevision: 1 });
      const versionId = randomUUID(), manifest = { kind: 'agent-test-suite', applicationId: suite.applicationId, suite, idempotencyKey: key, requestHash };
      await tx.insert(t.agentResourceVersions).values({ id: versionId, resourceId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, revision: expectedRevision + 1, schemaVersion: 'agent-test-suite/1', contentHash: hash(manifest), manifest, createdByUserId: scope.userId });
      return { id: resourceId, versionId, revision: expectedRevision + 1 };
    });
  }
  async start(scope: Scope, input: z.infer<typeof startAgentTestBatchSchema>, key: string) {
    const [version] = await this.db.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.id, input.suiteVersionId), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, 'agent-test-suite/1')));
    if (!version || hash(version.manifest) !== version.contentHash) throw new AppError(404, '测试集版本不存在', 'NOT_FOUND');
    const suite = agentTestSuiteSchema.parse(version.manifest.suite); await this.application(scope, suite.applicationId);
    const versionIds = [input.candidateVersionId, ...(input.baselineVersionId ? [input.baselineVersionId] : [])];
    if (input.confirmedRunCount !== suite.cases.length * versionIds.length) throw new AppError(400, '请确认实际测试调用次数', 'TEST_COUNT_MISMATCH');
    for (const id of versionIds) { const [appVersion] = await this.db.select({ id: t.agentApplicationVersions.id }).from(t.agentApplicationVersions).where(and(eq(t.agentApplicationVersions.id, id), eq(t.agentApplicationVersions.applicationId, suite.applicationId), eq(t.agentApplicationVersions.workspaceId, scope.workspaceId), eq(t.agentApplicationVersions.ownerUserId, scope.userId))); if (!appVersion) throw new AppError(404, '候选或基线版本不存在', 'NOT_FOUND'); }
    const batchId = await this.db.transaction(async tx => {
      await tx.select().from(t.users).where(eq(t.users.id, scope.userId)).for('update');
      const rows = await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, 'agent-test-batch/1')));
      const requestHash = hash(input), replay = rows.find(row => row.manifest.idempotencyKey === key);
      if (replay) { if (replay.manifest.requestHash !== requestHash) throw new AppError(409, '批次幂等键冲突', 'IDEMPOTENCY_CONFLICT'); return replay.resourceId; }
      const id = randomUUID(), manifest = { kind: 'agent-test-batch', applicationId: suite.applicationId, suiteVersionId: version.id, versionIds, suite, requestHash, idempotencyKey: key };
      await tx.insert(t.agentResources).values({ id, workspaceId: scope.workspaceId, ownerUserId: scope.userId, type: 'report', name: `测试：${suite.name}`, currentRevision: 1 });
      await tx.insert(t.agentResourceVersions).values({ id: randomUUID(), resourceId: id, workspaceId: scope.workspaceId, ownerUserId: scope.userId, revision: 1, schemaVersion: 'agent-test-batch/1', contentHash: hash(manifest), manifest, createdByUserId: scope.userId }); return id;
    });
    // 批次意图先持久化；中断后使用同一key恢复未创建项，不重复已受理运行。
    const executions = new DrizzleAgentExecutionRepository(this.db, this.env);
    for (const [index, applicationVersionId] of versionIds.entries()) for (const test of suite.cases) await executions.createRun(scope, { applicationVersionId, input: test.input }, `test:${batchId}:${index}:${test.id}`);
    return this.batch(scope, batchId);
  }
  async batch(scope: Scope, id: string) {
    const [version] = await this.db.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.resourceId, id), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), eq(t.agentResourceVersions.schemaVersion, 'agent-test-batch/1')));
    if (!version) throw new AppError(404, '测试批次不存在', 'NOT_FOUND');
    const suite = agentTestSuiteSchema.parse(version.manifest.suite), versions = version.manifest.versionIds as string[], items = [];
    const executions = new DrizzleAgentExecutionRepository(this.db, this.env);
    for (const [index, applicationVersionId] of versions.entries()) for (const test of suite.cases) {
      const [row] = await this.db.select({ id: t.agentRuns.id }).from(t.agentRuns).where(and(eq(t.agentRuns.workspaceId, scope.workspaceId), eq(t.agentRuns.ownerUserId, scope.userId), eq(t.agentRuns.idempotencyKey, `test:${id}:${index}:${test.id}`)));
      if (!row) { items.push({ caseId: test.id, name: test.name, applicationVersionId, status: 'not_submitted', failures: [] }); continue; }
      const run = await executions.getRun(scope, row.id);
      const events = await this.db.select({ payload: t.agentEvents.payload }).from(t.agentEvents).where(and(eq(t.agentEvents.runId, row.id), eq(t.agentEvents.workspaceId, scope.workspaceId), eq(t.agentEvents.ownerUserId, scope.userId), eq(t.agentEvents.eventType, 'tool.operation.started')));
      const names = events.map(event => String(event.payload.tool_call_name ?? ''));
      items.push({ caseId: test.id, name: test.name, applicationVersionId, runId: run.id, ...evaluateAgentCase(test, { status: run.status, output: run.result?.text }, names) });
    }
    return { id, suiteVersionId: version.manifest.suiteVersionId, name: suite.name, items };
  }
}
