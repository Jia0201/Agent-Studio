import {
  bigint,
  index,
  int,
  json,
  mediumtext,
  mysqlTable,
  text,
  timestamp,
  uniqueIndex,
  varchar,
} from 'drizzle-orm/mysql-core';
import type { Json } from '../contracts/index';

const id = () => varchar('id', { length: 36 }).primaryKey();
const workspace = () => varchar('workspace_id', { length: 36 }).notNull();
const owner = () => varchar('owner_user_id', { length: 36 }).notNull();
const created = () => timestamp('created_at', { fsp: 3 }).defaultNow().notNull();
const updated = () => timestamp('updated_at', { fsp: 3 }).defaultNow().notNull().$onUpdateFn(() => new Date());
const schemaVersion = () => varchar('schema_version', { length: 40 }).notNull();

export const agentApplications = mysqlTable('agent_applications', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  name: varchar('name', { length: 120 }).notNull(),
  source: varchar('source', { length: 24 }).$type<'native' | 'imported' | 'external'>().notNull(),
  goal: text('goal').notNull(),
  currentDraftRevision: int('current_draft_revision').notNull(),
  createdAt: created(),
  updatedAt: updated(),
  archivedAt: timestamp('archived_at', { fsp: 3 }),
}, table => [
  index('agent_app_owner_updated').on(table.workspaceId, table.ownerUserId, table.updatedAt),
]);

export const agentApplicationDrafts = mysqlTable('agent_application_drafts', {
  applicationId: varchar('application_id', { length: 36 }).primaryKey(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  revision: int('revision').notNull(),
  schemaVersion: schemaVersion(),
  definition: mediumtext('definition_json').notNull(),
  definitionHash: varchar('definition_hash', { length: 64 }).notNull(),
  updatedByUserId: varchar('updated_by_user_id', { length: 36 }).notNull(),
  createdAt: created(),
  updatedAt: updated(),
}, table => [
  uniqueIndex('agent_draft_app_revision').on(table.applicationId, table.revision),
  index('agent_draft_owner').on(table.workspaceId, table.ownerUserId),
]);

/** 创建幂等键按用户隔离，与应用、草稿在同一事务提交。 */
export const agentApplicationCreationKeys = mysqlTable('agent_application_creation_keys', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  idempotencyKey: varchar('idempotency_key', { length: 120 }).notNull(),
  requestHash: varchar('request_hash', { length: 64 }).notNull(),
  applicationId: varchar('application_id', { length: 36 }).notNull(),
  createdAt: created(),
}, table => [
  uniqueIndex('agent_app_create_owner_key').on(table.workspaceId, table.ownerUserId, table.idempotencyKey),
  index('agent_app_create_application').on(table.applicationId),
]);

export const agentApplicationVersions = mysqlTable('agent_application_versions', {
  id: id(),
  applicationId: varchar('application_id', { length: 36 }).notNull(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  version: int('version').notNull(),
  sourceDraftRevision: int('source_draft_revision').notNull(),
  schemaVersion: schemaVersion(),
  definition: mediumtext('definition_json').notNull(),
  contentHash: varchar('content_hash', { length: 64 }).notNull(),
  compilerVersion: varchar('compiler_version', { length: 40 }).notNull(),
  createdByUserId: varchar('created_by_user_id', { length: 36 }).notNull(),
  createdAt: created(),
}, table => [
  uniqueIndex('agent_app_version_number').on(table.applicationId, table.version),
  uniqueIndex('agent_app_version_hash').on(table.applicationId, table.contentHash, table.compilerVersion),
  index('agent_app_version_owner').on(table.workspaceId, table.ownerUserId, table.createdAt),
]);

export const agentMemberVersions = mysqlTable('agent_member_versions', {
  id: id(),
  applicationVersionId: varchar('application_version_id', { length: 36 }).notNull(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  memberKey: varchar('member_key', { length: 80 }).notNull(),
  role: varchar('role', { length: 80 }).notNull(),
  systemPrompt: mediumtext('system_prompt'),
  contextPolicy: json('context_policy_json').$type<Record<string, Json>>().notNull(),
  memoryPolicy: json('memory_policy_json').$type<Record<string, Json>>().notNull(),
  executionPolicy: json('execution_policy_json').$type<Record<string, Json>>().notNull(),
  createdAt: created(),
}, table => [
  uniqueIndex('agent_member_version_key').on(table.applicationVersionId, table.memberKey),
  index('agent_member_owner').on(table.workspaceId, table.ownerUserId),
]);

export const agentModelBindings = mysqlTable('agent_model_bindings', {
  id: id(),
  applicationVersionId: varchar('application_version_id', { length: 36 }).notNull(),
  memberVersionId: varchar('member_version_id', { length: 36 }).notNull(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  role: varchar('role', { length: 48 }).notNull(),
  modelDeploymentId: varchar('model_deployment_id', { length: 36 }).notNull(),
  modelDeploymentVersion: int('model_deployment_version').notNull(),
  parameterDefinitionVersion: int('parameter_definition_version').notNull(),
  settings: json('settings_json').$type<Record<string, Json>>().notNull(),
  resolvedParameters: json('resolved_parameters_json').$type<Record<string, Json>>().notNull(),
  endpointContractHash: varchar('endpoint_contract_hash', { length: 64 }).notNull(),
  createdAt: created(),
}, table => [
  uniqueIndex('agent_binding_member_role').on(table.memberVersionId, table.role),
  index('agent_binding_version_member').on(table.applicationVersionId, table.memberVersionId),
  index('agent_binding_owner').on(table.workspaceId, table.ownerUserId),
]);

export const agentResources = mysqlTable('agent_resources', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  type: varchar('type', { length: 32 }).$type<'skill' | 'mcp' | 'context' | 'memory' | 'configuration' | 'report'>().notNull(),
  name: varchar('name', { length: 120 }).notNull(),
  currentRevision: int('current_revision').notNull(),
  createdAt: created(),
  updatedAt: updated(),
  archivedAt: timestamp('archived_at', { fsp: 3 }),
}, table => [
  index('agent_resource_owner_type').on(table.workspaceId, table.ownerUserId, table.type, table.updatedAt),
]);

export const agentResourceVersions = mysqlTable('agent_resource_versions', {
  id: id(),
  resourceId: varchar('resource_id', { length: 36 }).notNull(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  revision: int('revision').notNull(),
  schemaVersion: schemaVersion(),
  contentHash: varchar('content_hash', { length: 64 }).notNull(),
  manifest: json('manifest_json').$type<Record<string, Json>>().notNull(),
  contentAssetId: varchar('content_asset_id', { length: 36 }),
  createdByUserId: varchar('created_by_user_id', { length: 36 }).notNull(),
  createdAt: created(),
}, table => [
  uniqueIndex('agent_resource_revision').on(table.resourceId, table.revision),
  uniqueIndex('agent_resource_hash').on(table.resourceId, table.contentHash),
  index('agent_resource_version_owner').on(table.workspaceId, table.ownerUserId),
]);

export const agentSessions = mysqlTable('agent_sessions', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  applicationId: varchar('application_id', { length: 36 }).notNull(),
  businessSessionId: varchar('business_session_id', { length: 36 }).notNull(),
  activeRunId: varchar('active_run_id', { length: 36 }),
  revision: int('revision').notNull(),
  status: varchar('status', { length: 20 }).$type<'active' | 'archived'>().notNull(),
  createdAt: created(),
  updatedAt: updated(),
}, table => [
  uniqueIndex('agent_session_business').on(table.workspaceId, table.ownerUserId, table.businessSessionId),
  index('agent_session_application').on(table.applicationId, table.updatedAt),
]);

export const agentExecutionIdentities = mysqlTable('agent_execution_identities', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  applicationVersionId: varchar('application_version_id', { length: 36 }).notNull(),
  kind: varchar('kind', { length: 24 }).$type<'draft_debug' | 'release' | 'test_suite' | 'external'>().notNull(),
  status: varchar('status', { length: 20 }).$type<'active' | 'revoked'>().notNull(),
  grantRevision: int('grant_revision').notNull(),
  createdAt: created(),
  revokedAt: timestamp('revoked_at', { fsp: 3 }),
}, table => [
  index('agent_exec_identity_owner').on(table.workspaceId, table.ownerUserId, table.status),
]);

export const agentRuns = mysqlTable('agent_runs', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  sessionId: varchar('session_id', { length: 36 }).notNull(),
  applicationVersionId: varchar('application_version_id', { length: 36 }),
  sourceDraftRevision: int('source_draft_revision'),
  releaseId: varchar('release_id', { length: 36 }),
  deploymentId: varchar('deployment_id', { length: 36 }),
  executionIdentityId: varchar('execution_identity_id', { length: 36 }).notNull(),
  triggerType: varchar('trigger_type', { length: 24 }).$type<'draft_debug' | 'published_api' | 'test_suite' | 'external'>().notNull(),
  callerUserId: varchar('caller_user_id', { length: 36 }),
  callerTokenId: varchar('caller_token_id', { length: 36 }),
  snapshot: mediumtext('snapshot_json').notNull(),
  snapshotHash: varchar('snapshot_hash', { length: 64 }).notNull(),
  schemaVersion: schemaVersion(),
  idempotencyKey: varchar('idempotency_key', { length: 120 }).notNull(),
  requestHash: varchar('request_hash', { length: 64 }).notNull(),
  status: varchar('status', { length: 32 }).$type<'queued' | 'dispatching' | 'running' | 'waiting_input' | 'waiting_tool_confirmation' | 'cancel_requested' | 'succeeded' | 'failed' | 'cancelled' | 'timed_out' | 'unknown'>().notNull(),
  nextEventSequence: bigint('next_event_sequence', { mode: 'bigint', unsigned: true }).notNull(),
  dispatchRevision: int('dispatch_revision').notNull(),
  leaseEpoch: bigint('lease_epoch', { mode: 'bigint', unsigned: true }).notNull(),
  leaseHolder: varchar('lease_holder', { length: 120 }),
  leaseUntil: timestamp('lease_until', { fsp: 3 }),
  expectedRuntimeDigest: varchar('expected_runtime_digest', { length: 80 }).notNull(),
  actualRuntimeDigest: varchar('actual_runtime_digest', { length: 80 }),
  errorCode: varchar('error_code', { length: 80 }),
  errorStage: varchar('error_stage', { length: 64 }),
  errorDetail: text('error_detail'),
  createdAt: created(),
  updatedAt: updated(),
  startedAt: timestamp('started_at', { fsp: 3 }),
  completedAt: timestamp('completed_at', { fsp: 3 }),
}, table => [
  uniqueIndex('agent_run_idempotency').on(table.workspaceId, table.ownerUserId, table.sessionId, table.idempotencyKey),
  index('agent_run_session_created').on(table.sessionId, table.createdAt),
  index('agent_run_dispatch').on(table.status, table.leaseUntil, table.updatedAt),
  index('agent_run_owner_status').on(table.workspaceId, table.ownerUserId, table.status, table.createdAt),
]);

export const agentRuntimeExecutions = mysqlTable('agent_runtime_executions', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  runId: varchar('run_id', { length: 36 }).notNull(),
  dispatchRevision: int('dispatch_revision').notNull(),
  runtimeExecutionKey: varchar('runtime_execution_key', { length: 180 }).notNull(),
  leaseEpoch: bigint('lease_epoch', { mode: 'bigint', unsigned: true }).notNull(),
  runtimeId: varchar('runtime_id', { length: 120 }).notNull(),
  status: varchar('status', { length: 24 }).$type<'registered' | 'running' | 'finished' | 'lost' | 'reconciled'>().notNull(),
  startedAt: timestamp('started_at', { fsp: 3 }),
  heartbeatAt: timestamp('heartbeat_at', { fsp: 3 }),
  endedAt: timestamp('ended_at', { fsp: 3 }),
  createdAt: created(),
}, table => [
  uniqueIndex('agent_runtime_run_dispatch').on(table.runId, table.dispatchRevision),
  uniqueIndex('agent_runtime_execution_key').on(table.runtimeExecutionKey),
  index('agent_runtime_owner_status').on(table.workspaceId, table.ownerUserId, table.status),
]);

export const agentOperationLedger = mysqlTable('agent_operation_ledger', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  runId: varchar('run_id', { length: 36 }).notNull(),
  spanId: varchar('span_id', { length: 36 }),
  operationId: varchar('operation_id', { length: 160 }).notNull(),
  operationType: varchar('operation_type', { length: 48 }).notNull(),
  requestHash: varchar('request_hash', { length: 64 }).notNull(),
  upstreamIdempotencyKey: varchar('upstream_idempotency_key', { length: 200 }),
  upstreamRequestId: varchar('upstream_request_id', { length: 200 }),
  status: varchar('status', { length: 20 }).$type<'prepared' | 'submitted' | 'succeeded' | 'failed' | 'unknown'>().notNull(),
  resultRef: varchar('result_ref', { length: 512 }),
  lastErrorCode: varchar('last_error_code', { length: 80 }),
  lastError: text('last_error'),
  createdAt: created(),
  updatedAt: updated(),
}, table => [
  uniqueIndex('agent_operation_identity').on(table.runId, table.operationId),
  index('agent_operation_reconcile').on(table.status, table.updatedAt),
  index('agent_operation_owner').on(table.workspaceId, table.ownerUserId, table.createdAt),
]);

export const agentOutbox = mysqlTable('agent_outbox', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  runId: varchar('run_id', { length: 36 }),
  kind: varchar('kind', { length: 40 }).notNull(),
  payload: json('payload_json').$type<Record<string, Json>>().notNull(),
  availableAt: timestamp('available_at', { fsp: 3 }).notNull(),
  deliveredAt: timestamp('delivered_at', { fsp: 3 }),
  retryCount: int('retry_count').notNull(),
  lastError: text('last_error'),
  createdAt: created(),
}, table => [
  index('agent_outbox_pending').on(table.deliveredAt, table.availableAt),
  index('agent_outbox_run').on(table.runId, table.createdAt),
]);

export const agentEvents = mysqlTable('agent_events', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  runId: varchar('run_id', { length: 36 }).notNull(),
  schemaVersion: schemaVersion(),
  eventType: varchar('event_type', { length: 80 }).notNull(),
  eventSequence: bigint('event_sequence', { mode: 'bigint', unsigned: true }).notNull(),
  sourceId: varchar('source_id', { length: 120 }).notNull(),
  sourceEventId: varchar('source_event_id', { length: 160 }).notNull(),
  sourceSequence: bigint('source_sequence', { mode: 'bigint', unsigned: true }).notNull(),
  instanceId: varchar('instance_id', { length: 36 }),
  spanId: varchar('span_id', { length: 36 }),
  payload: json('payload_json').$type<Record<string, Json>>().notNull(),
  payloadHash: varchar('payload_hash', { length: 64 }).notNull(),
  payloadAssetId: varchar('payload_asset_id', { length: 36 }),
  completeness: varchar('completeness', { length: 20 }).$type<'complete' | 'partial' | 'redacted' | 'not_captured'>().notNull(),
  occurredAt: timestamp('occurred_at', { fsp: 3 }).notNull(),
  receivedAt: created(),
}, table => [
  uniqueIndex('agent_event_sequence').on(table.runId, table.eventSequence),
  uniqueIndex('agent_event_source').on(table.sourceId, table.runId, table.sourceEventId),
  index('agent_event_owner_received').on(table.workspaceId, table.ownerUserId, table.receivedAt),
]);

export const agentArtifactIntents = mysqlTable('agent_artifact_intents', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  scopeType: varchar('scope_type', { length: 24 }).$type<'run' | 'resource_version'>().notNull(),
  scopeKey: varchar('scope_key', { length: 48 }).notNull(),
  runId: varchar('run_id', { length: 36 }),
  resourceVersionId: varchar('resource_version_id', { length: 36 }),
  producerOperationId: varchar('producer_operation_id', { length: 160 }).notNull(),
  outputKey: varchar('output_key', { length: 160 }).notNull(),
  purpose: varchar('purpose', { length: 48 }).notNull(),
  requestHash: varchar('request_hash', { length: 64 }).notNull(),
  contentHash: varchar('content_hash', { length: 64 }),
  assetId: varchar('asset_id', { length: 36 }),
  status: varchar('status', { length: 24 }).$type<'pending' | 'uploading' | 'ready' | 'archive_failed' | 'conflict'>().notNull(),
  lastError: text('last_error'),
  createdAt: created(),
  updatedAt: updated(),
}, table => [
  uniqueIndex('agent_artifact_identity').on(table.workspaceId, table.ownerUserId, table.scopeType, table.scopeKey, table.producerOperationId, table.outputKey),
  index('agent_artifact_recovery').on(table.status, table.updatedAt),
  index('agent_artifact_asset').on(table.assetId),
]);

export const agentAssetLinks = mysqlTable('agent_asset_links', {
  id: id(),
  workspaceId: workspace(),
  ownerUserId: owner(),
  assetId: varchar('asset_id', { length: 36 }).notNull(),
  ownerType: varchar('owner_type', { length: 32 }).$type<'run' | 'resource_version' | 'context_snapshot' | 'memory_version' | 'checkpoint' | 'report'>().notNull(),
  ownerId: varchar('owner_id', { length: 36 }).notNull(),
  purpose: varchar('purpose', { length: 48 }).notNull(),
  retentionUntil: timestamp('retention_until', { fsp: 3 }),
  releasedAt: timestamp('released_at', { fsp: 3 }),
  createdAt: created(),
}, table => [
  uniqueIndex('agent_asset_link_identity').on(table.assetId, table.ownerType, table.ownerId, table.purpose),
  index('agent_asset_link_owner').on(table.workspaceId, table.ownerUserId, table.ownerType, table.ownerId),
  index('agent_asset_link_active').on(table.assetId, table.releasedAt, table.retentionUntil),
]);
