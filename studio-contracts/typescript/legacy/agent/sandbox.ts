import { z } from 'zod';

const hash = z.string().regex(/^[a-f0-9]{64}$/);
const uuid = z.uuid();
export const sandboxPathSchema = z.string().min(1).max(240).refine(value =>
  !['\\', String.fromCharCode(0), '\r', '\n'].some(char => value.includes(char)) && value.split('/').every(part => Boolean(part) && !part.startsWith('.') && !part.includes(':')),
'必须是无隐藏目录、无路径穿越的包内相对路径');
export const sandboxFileSchema = z.object({ path: sandboxPathSchema, sha256: hash, contentBase64: z.string().max(1_400_000) }).strict();
const sandboxNetworkBase = z.object({
  versionId: uuid, mode: z.enum(['deny', 'approved_https']).default('deny'),
  allowedHosts: z.array(z.string().max(253).regex(/^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,63}$/)).max(32).default([]),
  maxRequests: z.number().int().min(0).max(32).default(8), maxResponseBytes: z.number().int().min(1).max(1_048_576).default(262_144),
}).strict();
const uniqueHosts = (value: { allowedHosts: string[] }) => new Set(value.allowedHosts).size === value.allowedHosts.length;
export const sandboxNetworkSchema = sandboxNetworkBase.refine(uniqueHosts, '域名不得重复');
export const sandboxPolicyInputSchema = z.object({
  idempotencyKey: uuid, name: z.string().min(1).max(120),
  image: z.string().max(300).regex(/^[a-zA-Z0-9./:_-]+@sha256:[a-f0-9]{64}$/),
  network: sandboxNetworkBase.omit({ versionId: true }).refine(uniqueHosts, '域名不得重复'),
  timeoutSeconds: z.number().int().min(1).max(300).default(60),
  maxOutputBytes: z.number().int().min(1024).max(1_048_576).default(262_144),
}).strict();
export const sandboxSkillManifestSchema = z.object({
  name: z.string().regex(/^[a-zA-Z][a-zA-Z0-9_-]{0,79}$/), description: z.string().max(500), instructions: z.string().min(1).max(50_000),
  executionMode: z.literal('sandbox'), scriptsDeclared: z.literal(true), policyVersionId: uuid,
  packageHash: hash, entrypoint: sandboxPathSchema.refine(value => value.endsWith('.py')),
}).strict();
export const createSandboxPackageSchema = z.object({
  idempotencyKey: uuid, name: z.string().regex(/^[a-zA-Z][a-zA-Z0-9_-]{0,79}$/),
  description: z.string().max(500), instructions: z.string().min(1).max(50_000),
  policyVersionId: uuid, entrypoint: sandboxPathSchema.refine(value => value.endsWith('.py')),
  files: z.array(sandboxFileSchema).min(1).max(128), packageHash: hash,
}).strict();
export const sandboxInvokeSchema = z.object({
  memberKey: z.string().min(1).max(80), operationId: uuid,
  input: z.record(z.string(), z.unknown()).default({}),
}).strict();
export const sandboxExecutionSpecSchema = z.object({
  schemaVersion: z.literal('skill-sandbox/0.1.0'), executionId: uuid, operationId: uuid,
  tenantId: uuid, workspaceId: uuid, ownerUserId: uuid, runId: uuid,
  resourceVersionId: uuid, environmentVersionId: uuid, leaseEpoch: z.number().int().positive().max(Number.MAX_SAFE_INTEGER),
  memberKey: z.string().min(1).max(80), packageHash: hash,
  image: sandboxPolicyInputSchema.shape.image, entrypoint: sandboxPathSchema,
  files: z.array(sandboxFileSchema).min(1).max(128), input: z.record(z.string(), z.unknown()),
  timeoutSeconds: z.number().int().min(1).max(300), maxOutputBytes: z.number().int().min(1024).max(1_048_576), network: sandboxNetworkSchema,
}).strict();
export const sandboxEventSchema = z.object({
  leaseEpoch: z.number().int().positive(), operationId: uuid, sourceEventId: uuid,
  sequence: z.number().int().min(1).max(1000),
  event: z.object({ type: z.enum(['script.started', 'script.completed', 'egress.started', 'egress.completed', 'artifact.saved']),
    policyVersionId: uuid.optional(), host: z.string().max(253).optional(), method: z.enum(['GET', 'HEAD']).optional(),
    ordinal: z.number().int().nonnegative().max(32).optional(), status: z.union([z.number().int(), z.enum(['succeeded', 'failed'])]).optional(),
    bytes: z.number().int().nonnegative().optional(), exitCode: z.number().int().nullable().optional(),
    assetId: uuid.optional(), outputKey: sandboxPathSchema.optional(),
    runtime: z.literal('runsc').optional(), network: z.literal('none').optional(),
    resourceVersionId: uuid.optional(), packageHash: hash.optional(), environmentVersionId: uuid.optional(),
  }).strict(),
}).strict();
export const sandboxFinishSchema = z.object({
  leaseEpoch: z.number().int().positive(), status: z.enum(['succeeded', 'failed', 'timed_out', 'unknown']),
  exitCode: z.number().int().nullable().optional(), stdout: z.string().max(1_048_576).default(''), stderr: z.string().max(1_048_576).default(''),
  errorCode: z.string().regex(/^[A-Z0-9_]{1,80}$/).optional(),
}).strict().refine(value => value.status !== 'succeeded' || value.exitCode === 0, '成功必须来自退出码 0');
export const sandboxArtifactSchema = z.object({
  leaseEpoch: z.number().int().positive(), outputKey: sandboxPathSchema,
  contentBase64: z.string().max(1_400_000), sha256: hash,
}).strict();
export type SandboxFile = z.infer<typeof sandboxFileSchema>;
export type SandboxPolicyInput = z.infer<typeof sandboxPolicyInputSchema>;
export type SandboxPackageInput = z.infer<typeof createSandboxPackageSchema>;
export type SandboxInvoke = z.infer<typeof sandboxInvokeSchema>;
export type SandboxSpec = z.infer<typeof sandboxExecutionSpecSchema>;
export type SandboxEvent = z.infer<typeof sandboxEventSchema>;
export type SandboxFinish = z.infer<typeof sandboxFinishSchema>;
export type SandboxArtifact = z.infer<typeof sandboxArtifactSchema>;
