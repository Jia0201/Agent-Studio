import { mysqlTable, varchar, json, int, boolean, timestamp, text, uniqueIndex, index } from 'drizzle-orm/mysql-core';
import type { FrozenModelTask, ModelTaskProfile, ModelTaskState } from '../contracts/model-tasks';
import type { Json } from '../contracts';

// 厂商批处理/后台任务功能已撤下。仅保留历史表映射，避免生成破坏性 DROP 迁移；无运行时读写入口。

export const modelTaskProfiles=mysqlTable('model_task_profiles',{
  id:varchar('id',{length:36}).primaryKey(),publicModelVersionId:varchar('public_model_version_id',{length:36}).notNull(),
  revision:varchar('revision',{length:80}).notNull(),definition:json('definition').$type<ModelTaskProfile>().notNull(),
  enabled:boolean('enabled').default(true).notNull(),createdAt:timestamp('created_at',{fsp:3}).defaultNow().notNull(),
},t=>[uniqueIndex('model_task_profile_version').on(t.publicModelVersionId,t.revision)]);

export const modelTasks=mysqlTable('model_tasks',{
  id:varchar('id',{length:36}).primaryKey(),workspaceId:varchar('workspace_id',{length:36}).notNull(),ownerUserId:varchar('owner_user_id',{length:36}).notNull(),
  queueNamespace:varchar('queue_namespace',{length:100}).notNull(),deploymentId:varchar('deployment_id',{length:36}).notNull(),profileId:varchar('profile_id',{length:36}).notNull(),
  idempotencyKey:varchar('idempotency_key',{length:36}).notNull(),requestHash:varchar('request_hash',{length:64}).notNull(),
  snapshot:json('snapshot').$type<FrozenModelTask>().notNull(),state:varchar('state',{length:24}).$type<ModelTaskState>().notNull(),
  epoch:int('epoch').default(0).notNull(),leaseUntil:timestamp('lease_until',{fsp:3}),nextPollAt:timestamp('next_poll_at',{fsp:3}).notNull(),
  upstreamId:varchar('upstream_id',{length:200}),inputFileId:varchar('input_file_id',{length:200}),upstream:json('upstream').$type<Record<string,Json>>(),
  cancelRequested:boolean('cancel_requested').default(false).notNull(),error:text('error'),
  resultStatus:varchar('result_status',{length:16}).$type<'none'|'pending'|'ready'|'failed'>().default('none').notNull(),
  resultAssetId:varchar('result_asset_id',{length:36}),resultError:text('result_error'),
  createdAt:timestamp('created_at',{fsp:3}).defaultNow().notNull(),updatedAt:timestamp('updated_at',{fsp:3}).defaultNow().notNull().$onUpdateFn(()=>new Date()),
},t=>[uniqueIndex('model_task_idempotency').on(t.workspaceId,t.ownerUserId,t.idempotencyKey),index('model_task_owner').on(t.workspaceId,t.ownerUserId),index('model_task_poll').on(t.queueNamespace,t.nextPollAt)]);
