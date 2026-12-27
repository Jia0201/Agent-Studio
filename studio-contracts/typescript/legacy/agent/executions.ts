import { z } from 'zod';
import { sessionFileInputShape } from './sandbox';
import { agentEventSchema } from './index';
import { agentContextPolicySchema, agentIconSchema } from './applications';

export const AGENT_EXECUTION_SCHEMA_VERSION = 'agent-execution/0.1.0' as const;
export const agentRunStatusSchema = z.enum(['queued', 'dispatching', 'running', 'waiting_input', 'waiting_tool_confirmation', 'cancel_requested', 'succeeded', 'failed', 'cancelled', 'timed_out', 'unknown']);
export const compileAgentSchema = z.object({ expectedRevision: z.number().int().positive() }).strict();
export const createAgentRunSchema = z.object({
  ...sessionFileInputShape,
  applicationVersionId: z.uuid(), sessionId: z.uuid().optional(), input: z.string().min(1).max(50_000),
}).strict();
export const registerAgentExecutionSchema = z.object({
  runtimeExecutionKey: z.string().min(1).max(180), dispatchRevision: z.number().int().positive(),
  leaseEpoch: z.number().int().nonnegative().max(Number.MAX_SAFE_INTEGER), runtimeId: z.string().min(1).max(120),
  runtimeImageDigest: z.string().regex(/^sha256:[a-f0-9]{64}$/),
}).strict();
export const agentEventBatchSchema = z.object({ events: z.array(agentEventSchema).min(1).max(64) }).strict();
export const finishAgentExecutionSchema = z.object({
  status: z.enum(['succeeded', 'failed', 'cancelled', 'unknown']),
  result: z.object({ text: z.string().max(200_000) }).strict().optional(),
  errorCode: z.string().regex(/^[A-Z][A-Z0-9_]{0,79}$/).optional(), safeMessage: z.string().max(2000).optional(),
}).strict();
export const frozenAgentModelSchema = z.object({
  bindingId: z.uuid(), adapter: z.enum(['openai_chat', 'anthropic_chat', 'openai_responses']), model: z.string().min(1),
  parameterDialect: z.enum(['standard','qwen','deepseek','mimo','kimi','anthropic','gemini']).optional(),
  requestUrl: z.url(), parameters: z.record(z.string(), z.unknown()), timeoutMs: z.number().int().min(1000).max(300_000),
  credentialId: z.uuid(), deploymentId: z.uuid(), deploymentVersion: z.number().int().positive(),
  credentialHash: z.string().regex(/^[a-f0-9]{64}$/), parameterDefinitionVersion: z.number().int().nonnegative(),
  mock: z.boolean(),
}).strict();
export const frozenAgentSnapshotSchema = z.object({
  presentation: z.object({name:z.string().min(1).max(80),icon:agentIconSchema.optional()}).strict().optional(),
  schemaVersion: z.literal(AGENT_EXECUTION_SCHEMA_VERSION), runId: z.uuid(), applicationVersionId: z.uuid(), sessionId: z.uuid(),
  input: z.object({ text: z.string().max(50_000) }).strict(),
  goal: z.string().max(500),
  templateKey: z.enum(['single', 'sequential', 'parallel', 'supervisor']),
  members: z.array(z.object({
    icon: agentIconSchema.optional(),
    key: z.string().min(1).max(80), name: z.string().min(1).max(80), systemPrompt: z.string().max(50_000),
    model: frozenAgentModelSchema, tools: z.array(z.unknown()).max(32),
    skillVersionIds: z.array(z.uuid()).max(32), mcpConnectionIds: z.array(z.uuid()).max(32),
    customToolVersionIds: z.array(z.uuid()).max(32).optional(),
    memoryResourceIds: z.array(z.uuid()).max(8).optional(),
    memoryWrite: z.enum(['off', 'append_reply']).optional(),
    allowTargets: z.array(z.string().min(1).max(80)).max(31).optional(),
    contextPolicy: agentContextPolicySchema.optional(),
    executionPolicy: z.object({ maxTurns: z.number().int().min(1).max(100), timeoutSeconds: z.number().int().min(1).max(3600) }).strict().optional(),
  }).strict()).min(1).max(32),
}).strict();
export type FrozenAgentSnapshot = z.infer<typeof frozenAgentSnapshotSchema>;
export type AgentRunStatus = z.infer<typeof agentRunStatusSchema>;
export const toolDecisionSchema = z.object({decision:z.enum(['approve','reject'])}).strict();
export type ToolDecisionReceipt = {accepted:true; confirmationId:string};
export type ToolConfirmationView = {
  id:string; toolName:string; expiresAt:string; canDecide:boolean; inputSha256?:string; targetMemberName?:string;
};
export type AgentRunView = import('./sandbox').SessionFileResult & {
  toolConfirmations?: ToolConfirmationView[];
  engine?: string;
  agentId?: string;
  /** Scoped Trace ID shared with the platform observation exporter. */
  traceId?: string;
  /** Actual official identifiers only; older events may not have collected them. */
  attemptId?: string; turnId?: string; agentTaskId?: string; dispatchGeneration?: string;
  startSequence?: string;
  /** Persisted input event, never inferred from a Run start or session watermark. */
  inputEventSeq?: string; inputEventId?: string;
  startedAt?: string; endedAt?: string; durationMs?: number;
  capture?: { attempt: 'captured' | 'not_captured'; input: 'captured' | 'not_captured'; startedAt: 'captured' | 'not_captured'; endedAt: 'captured' | 'not_captured' };
  presentation?: FrozenAgentSnapshot['presentation'];
  members?: {key:string;name:string;icon?:z.infer<typeof agentIconSchema>}[];
  id: string; sessionId: string; applicationVersionId: string; status: AgentRunStatus; input: string;
  result: { text: string } | null; errorCode: string | null; safeMessage: string | null;
  lastSequence: string; createdAt: string; hasActions?: boolean;
};
export type AgentCompileResult = { versionId: string; version: number; sourceDraftRevision: number };
/** Both /api/agent-runs/:id and /api/agent-attempts/:id return this wrapper. */
export type AgentRunDetailResponse = { run: AgentRunView };
/** Current root reply snapshot. Never use the event ID as a durable cursor. */
export type AgentReplyPreview = { runId: string; replyId: string; eventId: string; text: string };
/** Both locator event routes use items and a real scanned sequence cursor. */
export type AgentRunEventsResponse = { items: z.infer<typeof agentEventSchema>[]; nextCursor: string; run: AgentRunView; replyPreview?: AgentReplyPreview };
