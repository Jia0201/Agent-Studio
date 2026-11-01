import { mysqlTable, varchar, text, json, int, boolean, timestamp, uniqueIndex, index, bigint } from 'drizzle-orm/mysql-core';
import type { SandboxSpec, SandboxEvent } from '../contracts/agent/sandbox';

const id = () => varchar('id', { length: 36 }).primaryKey();
const owner = () => varchar('owner_user_id', { length: 36 }).notNull();
const workspace = () => varchar('workspace_id', { length: 36 }).notNull();
const created = () => timestamp('created_at', { fsp: 3 }).defaultNow().notNull();
const hash = (name: string) => varchar(name, { length: 64 }).notNull();

/** 策略只由平台管理员创建不可变版本；撤销单独记录，不能在原版本改域名或镜像。 */
export const agentSandboxPolicies = mysqlTable('agent_sandbox_policies', {
  id: id(), name: varchar('name', { length: 120 }).notNull(), createdByUserId: owner(),
  idempotencyKey: varchar('idempotency_key', { length: 36 }).notNull(), requestHash: hash('request_hash'),
  image: varchar('image', { length: 300 }).notNull(), network: json('network').$type<SandboxSpec['network']>().notNull(),
  timeoutSeconds: int('timeout_seconds').notNull(), maxOutputBytes: int('max_output_bytes').notNull(),
  enabled: boolean('enabled').notNull().default(true), createdAt: created(), revokedAt: timestamp('revoked_at', { fsp: 3 }),
}, t => [uniqueIndex('sandbox_policy_create_key').on(t.createdByUserId, t.idempotencyKey)]);

export const agentSkillPackages = mysqlTable('agent_skill_packages', {
  id: id(), tenantId: varchar('tenant_id', { length: 36 }).notNull(), workspaceId: workspace(), ownerUserId: owner(),
  resourceId: varchar('resource_id', { length: 36 }).notNull(), resourceVersionId: varchar('resource_version_id', { length: 36 }).notNull(),
  policyVersionId: varchar('policy_version_id', { length: 36 }).notNull(),
  idempotencyKey: varchar('idempotency_key', { length: 36 }).notNull(), requestHash: hash('request_hash'), packageHash: hash('package_hash'),
  entrypoint: varchar('entrypoint', { length: 240 }).notNull(), bundleAssetId: varchar('bundle_asset_id', { length: 36 }).notNull(),
  fileManifest: json('file_manifest').$type<Array<{ path: string; sha256: string; bytes: number }>>().notNull(),
  status: varchar('status', { length: 16 }).$type<'uploading' | 'ready'>().notNull(), createdAt: created(),
}, t => [uniqueIndex('skill_package_create_key').on(t.workspaceId, t.ownerUserId, t.idempotencyKey), uniqueIndex('skill_package_resource_version').on(t.resourceVersionId)]);

export const agentSandboxExecutions = mysqlTable('agent_sandbox_executions', {
  id: id(), tenantId: varchar('tenant_id', { length: 36 }).notNull(), workspaceId: workspace(), ownerUserId: owner(),
  runId: varchar('run_id', { length: 36 }).notNull(), operationId: varchar('operation_id', { length: 36 }).notNull(),
  resourceVersionId: varchar('resource_version_id', { length: 36 }).notNull(), policyVersionId: varchar('policy_version_id', { length: 36 }).notNull(),
  memberKey: varchar('member_key', { length: 80 }).notNull(), runEpoch: bigint('run_epoch', { mode: 'number', unsigned: true }).notNull(),
  requestHash: hash('request_hash'), spec: json('spec_json').$type<Omit<SandboxSpec, 'files'>>().notNull(),
  status: varchar('status', { length: 20 }).$type<'pending' | 'running' | 'succeeded' | 'failed' | 'timed_out' | 'unknown'>().notNull(),
  grantExpiresAt: timestamp('grant_expires_at', { fsp: 3 }).notNull(), leaseUntil: timestamp('lease_until', { fsp: 3 }),
  lastSequence: int('last_sequence').notNull().default(0), resultHash: varchar('result_hash', { length: 64 }),
  resultAssetId: varchar('result_asset_id', { length: 36 }), errorCode: varchar('error_code', { length: 80 }),
  createdAt: created(), completedAt: timestamp('completed_at', { fsp: 3 }),
}, t => [uniqueIndex('sandbox_run_operation').on(t.runId, t.operationId), index('sandbox_execution_owner').on(t.workspaceId, t.ownerUserId, t.createdAt)]);

export const agentSandboxEvents = mysqlTable('agent_sandbox_events', {
  id: id(), executionId: varchar('execution_id', { length: 36 }).notNull(), sourceEventId: varchar('source_event_id', { length: 36 }).notNull(),
  sequence: int('sequence').notNull(), payloadHash: hash('payload_hash'), event: json('event_json').$type<SandboxEvent['event']>().notNull(), createdAt: created(),
}, t => [uniqueIndex('sandbox_event_source').on(t.executionId, t.sourceEventId), uniqueIndex('sandbox_event_sequence').on(t.executionId, t.sequence)]);

/** 私有 MinIO 对象写入独立于 SQL 事务；明确上传中状态，重试只复用同一内容摘要。 */
export const agentSandboxObjects = mysqlTable('agent_sandbox_objects', {
  id: id(), workspaceId: workspace(), ownerUserId: owner(), executionId: varchar('execution_id', { length: 36 }),
  resourceVersionId: varchar('resource_version_id', { length: 36 }), purpose: varchar('purpose', { length: 20 }).$type<'package' | 'result' | 'output'>().notNull(),
  outputKey: varchar('output_key', { length: 240 }).notNull(), objectKey: text('object_key').notNull(),
  sha256: hash('sha256'), bytes: int('bytes').notNull(), status: varchar('status', { length: 16 }).$type<'uploading' | 'ready'>().notNull(), createdAt: created(),
}, t => [uniqueIndex('sandbox_output_key').on(t.executionId, t.outputKey), uniqueIndex('sandbox_package_object').on(t.resourceVersionId, t.purpose), index('sandbox_object_owner').on(t.workspaceId, t.ownerUserId)]);
