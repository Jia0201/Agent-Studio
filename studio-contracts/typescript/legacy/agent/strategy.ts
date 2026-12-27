import { z } from 'zod';

const executionNumber = (min: number, max: number) =>
  z.union([z.number().int().min(min).max(max), z.literal('')]);
export const modelRolesSchema = z.object({
  decisionType: z.literal('llm'),
  decisionDeploymentId: z.uuid().optional(),
  orchestrationDeploymentId: z.uuid().optional(),
}).strict();
// Blank limits inherit the platform default. An explicit zero token budget stays zero.
export const agentExecutionSchema = z.object({
  mode: z.enum(['react', 'plan']),
  modelRoles: modelRolesSchema.optional(),
  collaboration: z.enum(['single', 'supervisor', 'teams']),
  leader: z.string().regex(/^[A-Za-z0-9_-]{0,57}$/),
  replan: z.boolean(), showProgress: z.boolean(), shareProgress: z.boolean(),
  discussion: z.boolean(), review: z.boolean(), reassign: z.boolean(),
  maxIterations: executionNumber(1, 32), timeoutSeconds: executionNumber(1, 300),
  maxTokens: executionNumber(0, 2147483647), steps: executionNumber(1, 100),
  harnessCompaction: z.object({
    triggerMessages: z.union([z.literal(0), z.number().int().min(21).max(4096)]),
  }).strict().optional(),
  adkCompaction: z.object({
    compactionInterval: z.number().int().min(1).max(100), overlapSize: z.number().int().min(0).max(99),
  }).strict().optional(),
  piCompaction: z.object({
    reserveTokens: z.number().int().min(0).max(2147483646), keepRecentTokens: z.number().int().min(0).max(2147483646),
  }).strict().optional(),
  replans: executionNumber(0, 20), parallelism: executionNumber(1, 8), rounds: executionNumber(1, 10),
}).strict();
export const agentCreationExecutionSchema = agentExecutionSchema.extend({
  members: z.array(z.object({
    id: z.string().regex(/^[A-Za-z0-9_-]{1,57}$/),
    name: z.string().trim().min(1).max(80), role: z.string().max(240),
    skillVersionIds: z.array(z.uuid()).max(32).optional(),
    mcpConnectionIds: z.array(z.uuid()).max(32).optional(),
    deploymentId: z.union([z.uuid(), z.literal('')]),
  }).strict()).max(15),
  resources: z.object({
    skill: z.array(z.uuid()).max(32).optional(),
    mcp: z.array(z.uuid()).max(32).optional(),
    memory: z.array(z.uuid()).max(8).optional(),
  }).strict().optional(),
}).strict();
