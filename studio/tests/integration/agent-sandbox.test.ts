/** 真实 MySQL + MinIO；只允许显式本机隔离测试配置，绝不使用项目旧 .env.test。 */
import { randomUUID } from 'node:crypto';
import { beforeAll, afterAll, describe, expect, it } from 'vitest';
import { and, eq, inArray } from 'drizzle-orm';
import { loadEnvironment } from '../../scripts/cli';
import * as t from '../../packages/database';
import { AgentSandboxRepository, validateSandboxResource } from '../../packages/domain/agent-sandbox-repository';
import { DrizzleAgentApplicationRepository } from '../../packages/domain/agent-application-repository';
import { DrizzleAgentExecutionRepository } from '../../packages/domain/agent-execution-repository';
import { MinioStorage } from '../../packages/domain/storage';
import { deploymentSchema } from '../../packages/contracts';
import { createAgentExecutionGrant } from '../../packages/domain/agent-runtime-auth';
import { sandboxPackageHash } from '../../packages/domain/agent-sandbox';
import { encrypt, sha256 } from '../../packages/domain/security';

if (!process.env.AI_STUDIO_ENV_FILE) throw new Error('BLOCKED：沙箱集成必须显式指定本机隔离测试环境文件');
const base = loadEnvironment(true);
if (!['127.0.0.1', 'localhost', '::1'].includes(base.MYSQL_HOST) || !base.MINIO_ENDPOINT || !['127.0.0.1', 'localhost', '[::1]'].includes(new URL(base.MINIO_ENDPOINT).hostname) || !base.MINIO_TEST_WRITE_ENABLED)
  throw new Error('BLOCKED：沙箱集成仅允许获授权的本机 MySQL 和本机 MinIO test 前缀');
const env = { ...base, MYSQL_CONNECTION_LIMIT: 4, MOCK_PROVIDER_ENABLED: true, AGENT_RUNTIME_ENABLED: true, AGENT_RUNTIME_IMAGE_DIGEST: `sha256:${'a'.repeat(64)}`, AGENT_CONTROL_PLANE_KEY: 'sandbox-local-controlled-test-key'.repeat(2), SKILL_SANDBOX_URL: 'http://127.0.0.1:49999', SKILL_SANDBOX_AUTH_KEY: 'sandbox-local-broker-key'.repeat(2) };
const { db, pool } = t.connectDatabase(env), storage = new MinioStorage(env);
const sandbox = new AgentSandboxRepository(db, env, storage), applications = new DrizzleAgentApplicationRepository(db), runtime = new DrizzleAgentExecutionRepository(db, env);
const scope = { workspaceId: randomUUID(), userId: randomUUID() }, other = { ...scope, userId: randomUUID() }, tenantId = randomUUID();
const providerId = randomUUID(), credentialId = randomUUID(), deploymentId = randomUUID();
let policyId: string, skillId: string, applicationId: string, applicationVersionId: string;
const executionIds: string[] = [];

beforeAll(async () => {
  await storage.ready();
  await db.insert(t.users).values([scope, other].map(actor => ({ id: actor.userId, phone: `sandbox-${actor.userId.slice(0, 15)}`, passwordHash: 'not-a-login-account' })));
  await db.insert(t.tenants).values({ id: tenantId, name: '独立沙箱集成租户', createdByUserId: scope.userId });
  await db.insert(t.workspaces).values({ id: scope.workspaceId, tenantId, name: '沙箱集成工作空间' });
  await db.insert(t.tenantMemberships).values([scope, other].map(actor => ({ id: randomUUID(), tenantId, userId: actor.userId, role: 'member' as const })));
  await db.insert(t.memberships).values([scope, other].map(actor => ({ id: randomUUID(), ...actor, role: 'member' as const })));
  await db.insert(t.platformRoleGrants).values({ id: randomUUID(), userId: scope.userId, role: 'platform_admin', reason: '本机隔离测试夹具' });
  await db.insert(t.providers).values({ id: providerId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, name: '无外网模型夹具', protocol: 'mock', baseUrl: 'http://127.0.0.1:4319/v1' });
  await db.insert(t.credentials).values({ id: credentialId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, providerId, alias: '非真实密钥', ciphertext: encrypt('sandbox-fixture-not-live', env.CREDENTIAL_ENCRYPTION_KEY), mask: 'fixture' });
  const config = deploymentSchema.parse({ name: '沙箱控制面模型', providerId, credentialId, model: 'controlled', capabilities: { operations: ['chat'], parameters: ['system', 'temperature', 'tools'] } });
  await db.insert(t.deployments).values({ id: deploymentId, workspaceId: scope.workspaceId, ownerUserId: scope.userId, providerId, credentialId, name: config.name, config });
});

afterAll(async () => {
  try {
    // 只清理本测试随机 scope 创建的明确对象键，不按全局前缀删除任何数据。
    const objects = await db.select().from(t.agentSandboxObjects).where(and(eq(t.agentSandboxObjects.workspaceId, scope.workspaceId), eq(t.agentSandboxObjects.ownerUserId, scope.userId)));
    for (const object of objects) await storage.delete(object.objectKey);
    if (executionIds.length) await db.delete(t.agentSandboxEvents).where(inArray(t.agentSandboxEvents.executionId, executionIds));
    for (const table of [t.agentSandboxObjects, t.agentSandboxExecutions, t.agentSkillPackages, t.agentEvents, t.agentOperationLedger, t.agentOutbox, t.agentRuntimeExecutions, t.agentRuns, t.agentSessions, t.agentExecutionIdentities, t.agentModelBindings, t.agentMemberVersions, t.agentApplicationVersions, t.agentApplicationDrafts, t.agentApplicationCreationKeys, t.agentApplications, t.agentResourceVersions, t.agentResources])
      await db.delete(table).where(and(eq(table.workspaceId, scope.workspaceId), eq(table.ownerUserId, scope.userId)));
    await db.delete(t.agentSandboxPolicies).where(eq(t.agentSandboxPolicies.createdByUserId, scope.userId));
    await db.delete(t.auditEvents).where(and(eq(t.auditEvents.workspaceId, scope.workspaceId), eq(t.auditEvents.userId, scope.userId)));
    await db.delete(t.businessSessions).where(and(eq(t.businessSessions.workspaceId, scope.workspaceId), eq(t.businessSessions.accountId, scope.userId)));
    await db.delete(t.deployments).where(eq(t.deployments.id, deploymentId)); await db.delete(t.credentials).where(eq(t.credentials.id, credentialId)); await db.delete(t.providers).where(eq(t.providers.id, providerId));
    await db.delete(t.platformRoleGrants).where(eq(t.platformRoleGrants.userId, scope.userId));
    await db.delete(t.memberships).where(eq(t.memberships.workspaceId, scope.workspaceId)); await db.delete(t.tenantMemberships).where(eq(t.tenantMemberships.tenantId, tenantId));
    await db.delete(t.workspaces).where(eq(t.workspaces.id, scope.workspaceId)); await db.delete(t.tenants).where(eq(t.tenants.id, tenantId));
    await db.delete(t.users).where(inArray(t.users.id, [scope.userId, other.userId]));
  } finally { storage.close(); await pool.end(); }
});

describe('本机独立沙箱 MySQL/MinIO 集成（不启动脚本、不调用模型）', () => {
  it('平台审批、完整私有包导入幂等，普通成员不能维护审批策略', async () => {
    const policy = { idempotencyKey: randomUUID(), name: '独立测试镜像', image: `studio/python@sha256:${'b'.repeat(64)}`, network: { mode: 'deny' as const, allowedHosts: [], maxRequests: 0, maxResponseBytes: 1024 }, timeoutSeconds: 5, maxOutputBytes: 4096 };
    await expect(sandbox.createPolicy(other, policy)).rejects.toMatchObject({ code: 'PLATFORM_ADMIN_REQUIRED' });
    policyId = (await sandbox.createPolicy(scope, policy)).id;
    expect((await sandbox.createPolicy(scope, policy)).id).toBe(policyId);
    const files = [{ path: 'SKILL.md', text: '脚本测试' }, { path: 'scripts/main.py', text: 'print(STUDIO_INPUT)' }].map(({ path, text }) => ({ path, contentBase64: Buffer.from(text).toString('base64'), sha256: sha256(text) }));
    const input = { idempotencyKey: randomUUID(), name: 'real_package', description: '不执行脚本', instructions: '脚本测试', policyVersionId: policyId, entrypoint: 'scripts/main.py', files, packageHash: sandboxPackageHash(files) };
    const created = await sandbox.createPackage(scope, input); skillId = created.versionId;
    expect(await sandbox.createPackage(scope, input)).toEqual(created);
    await expect(sandbox.createPackage(scope, { ...input, instructions: '相同幂等键不同内容' })).rejects.toMatchObject({ code: 'IDEMPOTENCY_CONFLICT' });
    await expect(validateSandboxResource(db, other, skillId)).rejects.toMatchObject({ code: 'SANDBOX_RESOURCE_UNAVAILABLE' });
    const bound = await validateSandboxResource(db, scope, skillId); expect(bound.object.status).toBe('ready');
    expect(bound.object.objectKey).toContain(`/accounts/${scope.userId}/sessions/`);
    expect((await sandbox.asset(scope, bound.object.id)).bytes.toString()).toContain('scripts/main.py');
    await expect(sandbox.asset(other, bound.object.id)).rejects.toMatchObject({ statusCode: 404 });
    const app = await applications.create(scope, { name: '脚本集成应用', goal: '控制面持久化', kind: 'single', templateKey: 'single' }, randomUUID()); applicationId = app.application.id;
    await applications.saveDraft(scope, applicationId, 1, { ...app.draft.definition, members: app.draft.definition.members.map(member => ({ ...member, deploymentId, skillVersionIds: [skillId] })) });
    applicationVersionId = (await runtime.compile(scope, applicationId, 2)).versionId;
  });
  it('同一工具只创建一个执行、一次claim，事件重放/epoch/MinIO结果都真实落库', async () => {
    const run = await runtime.createRun(scope, { applicationVersionId, input: '控制面测试' }, randomUUID()), claim = (await runtime.claim(run.id))!;
    await runtime.register(run.id, { ...claim, runtimeId: 'sandbox-integration-runtime', runtimeImageDigest: env.AGENT_RUNTIME_IMAGE_DIGEST });
    const grant = createAgentExecutionGrant(env.AGENT_CONTROL_PLANE_KEY, run.id, claim.leaseEpoch, claim.runtimeExecutionKey);
    const context = await runtime.authorizeExecution(run.id, grant, claim.leaseEpoch), operationId = randomUUID();
    const attempts = await Promise.all([sandbox.reserve(context, skillId, { memberKey: 'agent', operationId, input: { count: 0 } }), sandbox.reserve(context, skillId, { memberKey: 'agent', operationId, input: { count: 0 } })]);
    expect(attempts.filter(item => item.created)).toHaveLength(1);
    const { execution, grantToken } = attempts[0]; executionIds.push(execution.id);
    const claims = await Promise.all([sandbox.claim(execution.id, grantToken), sandbox.claim(execution.id, grantToken)]);
    expect(claims.filter(item => item.accepted)).toHaveLength(1);
    const accepted = claims.find(item => item.accepted)!; expect('spec' in accepted && accepted.spec?.input.count).toBe(0);
    const event = { leaseEpoch: claim.leaseEpoch, operationId, sourceEventId: randomUUID(), sequence: 1, event: { type: 'script.started' as const, runtime: 'runsc' as const, network: 'none' as const } };
    expect((await sandbox.event(execution.id, grantToken, event)).duplicate).toBe(false);
    expect((await sandbox.event(execution.id, grantToken, event)).duplicate).toBe(true);
    await expect(sandbox.event(execution.id, grantToken, { ...event, sequence: 2 })).rejects.toMatchObject({ code: 'SANDBOX_EVENT_CONFLICT' });
    const bytes = Buffer.from('private artifact'), asset = await sandbox.artifact(execution.id, grantToken, { leaseEpoch: claim.leaseEpoch, outputKey: 'result.txt', contentBase64: bytes.toString('base64'), sha256: sha256(bytes) });
    expect((await sandbox.asset(scope, asset.assetId)).bytes).toEqual(bytes);
    const finish = { leaseEpoch: claim.leaseEpoch, status: 'succeeded' as const, exitCode: 0, stdout: 'persisted', stderr: '' };
    await expect(sandbox.finish(execution.id, grantToken, { ...finish, leaseEpoch: claim.leaseEpoch + 1 })).rejects.toMatchObject({ code: 'STALE_LEASE' });
    await sandbox.finish(execution.id, grantToken, finish);
    expect((await sandbox.finish(execution.id, grantToken, finish)).duplicate).toBe(true);
    expect((await sandbox.result(scope, execution.id)).result.stdout).toBe('persisted');
    await expect(sandbox.result(other, execution.id)).rejects.toMatchObject({ statusCode: 404 });
    const [ledger] = await db.select().from(t.agentOperationLedger).where(and(eq(t.agentOperationLedger.runId, run.id), eq(t.agentOperationLedger.operationId, operationId)));
    expect(ledger.status).toBe('succeeded');
    await sandbox.revokePolicy(scope, policyId);
    await expect(validateSandboxResource(db, scope, skillId)).rejects.toMatchObject({ code: 'SANDBOX_RESOURCE_UNAVAILABLE' });
  });
});
