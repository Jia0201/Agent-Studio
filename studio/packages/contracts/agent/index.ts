import { z } from 'zod';

export const AGENT_CONTRACT_VERSION='0.1.0' as const;
const uuid=z.string().uuid();
const decimal=z.string().regex(/^(0|[1-9][0-9]*)$/);

export const agentEventSchema=z.object({
  schemaVersion:z.literal('agent-event/0.1.0'),eventId:uuid,eventType:z.string().regex(/^[a-z][a-z0-9_.-]{2,80}$/),
  runId:uuid,sourceId:z.string().min(1).max(120),sourceEventId:z.string().min(1).max(160),sourceSeq:decimal,
  eventSequence:decimal.optional(),instanceId:uuid.optional(),spanId:uuid.optional(),parentSpanId:uuid.optional(),
  causalLinks:z.array(uuid).max(32).optional(),occurredAt:z.string().datetime({offset:true}),receivedAt:z.string().datetime({offset:true}).optional(),
  completeness:z.enum(['complete','partial','redacted','not_captured']),payload:z.record(z.string(),z.unknown()),payloadAssetId:uuid.optional(),
}).strict();

export const runStartSchema=z.object({
  schemaVersion:z.literal('agent-run-start/0.1.0'),runId:uuid,workspaceId:uuid,ownerUserId:uuid,sessionId:uuid,
  applicationVersionId:uuid,sourceDraftRevision:z.number().int().nonnegative().nullable(),releaseId:uuid.nullable(),deploymentId:uuid.nullable(),
  executionIdentityId:uuid,triggerType:z.enum(['draft_debug','published_api','test_suite','external']),
  caller:z.discriminatedUnion('type',[z.object({type:z.literal('user'),id:uuid}),z.object({type:z.literal('invocation_token'),id:uuid})]),
  snapshotHash:z.string().regex(/^[a-f0-9]{64}$/),dispatchRevision:z.number().int().positive(),leaseEpoch:z.number().int().nonnegative(),
  runtimeExecutionKey:z.string().min(1).max(180),expectedRuntimeImageDigest:z.string().regex(/^sha256:[a-f0-9]{64}$/),
  framework:z.object({name:z.literal('agentscope'),version:z.literal('2.0.8'),contractVersion:z.literal(AGENT_CONTRACT_VERSION)}).strict(),
}).strict();

const operationSchema=z.object({operationId:z.string().min(1),requestHash:z.string().regex(/^[a-f0-9]{64}$/),status:z.enum(['prepared','submitted','succeeded','failed','unknown'])}).strict();
const assetIntentSchema=z.object({producerOperationId:z.string().min(1),outputKey:z.string().min(1),requestHash:z.string().regex(/^[a-f0-9]{64}$/),status:z.enum(['pending','uploading','ready','archive_failed'])}).strict();

export const g0FixtureSchema=z.object({
  contractVersion:z.literal(AGENT_CONTRACT_VERSION),
  draftRun:runStartSchema.extend({triggerType:z.literal('draft_debug'),releaseId:z.null(),deploymentId:z.null()}),
  publishedRun:runStartSchema.extend({triggerType:z.literal('published_api'),releaseId:uuid,deploymentId:uuid}),
  parallelEvents:z.array(agentEventSchema).min(4),
  takeover:z.object({runId:uuid,dispatchRevision:z.number().int().positive(),oldEpoch:z.number().int().nonnegative(),newEpoch:z.number().int().positive(),oldRuntimeExecutionKey:z.string(),newRuntimeExecutionKey:z.string(),lateOldEpochWrite:z.literal('rejected')}).strict(),
  assetRetry:z.object({runId:uuid,operation:operationSchema,intent:assetIntentSchema,retryResult:z.literal('same_asset_identity'),modelReinvoked:z.literal(false)}).strict(),
}).strict().superRefine((value,ctx)=>{
  const seq=value.parallelEvents.map(event=>BigInt(event.eventSequence??'-1'));
  if(seq.some((item,index)=>item!==BigInt(index+1)))ctx.addIssue({code:'custom',path:['parallelEvents'],message:'fixture eventSequence 必须从 1 连续递增'});
  if(value.takeover.newEpoch<=value.takeover.oldEpoch)ctx.addIssue({code:'custom',path:['takeover','newEpoch'],message:'接管 epoch 必须递增'});
  if(value.assetRetry.operation.operationId!==value.assetRetry.intent.producerOperationId)ctx.addIssue({code:'custom',path:['assetRetry'],message:'资产意图必须引用生产操作'});
});

export type AgentEvent=z.infer<typeof agentEventSchema>;
export type AgentRunStart=z.infer<typeof runStartSchema>;
export type G0Fixture=z.infer<typeof g0FixtureSchema>;

