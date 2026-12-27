import type { AgentApplicationDetail } from '@agent-studio/contracts/legacy/agent/applications';
import { executionErrorText } from '@/features/agents/creation/executionErrors';
import { api, apiResponse, ApiError } from '@/shared/api/client';
import { builderEvents } from '@/shared/api/builderEvents';
import { chatModelErrors } from '@/shared/api/modelDefault';
import type { RuntimeResource } from '@/features/agents/components/ResourceBinding';
import { checkedReceipt, deliveryUnknown, readBuilderReply, type AgentStep, type BuilderRecord, type ControlRecord, type DraftProgress } from './replyStream';
import { hashKey } from '@tanstack/react-query';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import { executionError, initialExecution, type ExecutionDraft } from '@/features/agents/creation/execution';
import { modelWindows, runtimeSettingError, type ModelWindow } from '@/features/agents/creation/nativeContext';
import type { SessionFileInput, SessionFileResult, SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';

export const modes = {
  auto: { label: '自动修改', help: '直接更新草稿，最后由你保存' },
  smart: { label: '智能确认', help: '自动修改普通配置，关联工具等操作先确认' },
  step: { label: '逐步确认', help: '每次更改草稿前都先征求你的确认' },
};
export type Mode = keyof typeof modes;
export const resourceFields = {
  skill: 'skillVersionIds', mcp: 'mcpConnectionIds',
} as const;
export const resourceId = (r: RuntimeResource) => r.type === 'memory' ? r.id : r.versionId;
export type Draft = {
  runtime?: AgentRuntimeId;
  knowledgeBindings?: import('@/features/knowledge/api').Pin[];
  a2uiEnabled?: boolean;
  a2uiCardIds?: string[];
  name: string; deploymentId: string | null; systemPrompt: string;
  skillVersionIds: string[]; mcpConnectionIds: string[]; memoryResourceIds?: string[];
  execution?: ExecutionDraft;
};
export const emptyDraft = (): Draft => ({
  name: '', deploymentId: null, systemPrompt: '', skillVersionIds: [], mcpConnectionIds: [],
  a2uiEnabled: false, a2uiCardIds: [],
});
export function builderContextScope(draft: Draft, isolation?: SessionIsolationMode,
  models?: readonly ModelWindow[], defaultId?: string | null) {
  const members = draft.execution?.members ?? [];
  return {
    runtime:draft.runtime, isolation,
    ...modelWindows([draft.deploymentId, ...members.map(m => m.deploymentId)], models, defaultId,
      members.findIndex(m => m.id === draft.execution?.leader) + 1),
    memory:false,
    managed:!!(draft.execution?.members.length),
  };
}
export function builderExecutionError(draft: Draft, isolation?: SessionIsolationMode,
  models?: ModelOptions['models'], defaultId?: string | null) {
  const runtime = draft.runtime ?? 'agentscope';
  const available = models?.filter(m => !m.runtimes || m.runtimes.includes(runtime));
  return executionError(draft.execution)
    || runtimeSettingError(draft.execution ?? initialExecution(), builderContextScope(draft, isolation, models, defaultId))
    || (available && draft.execution?.members.some(m => m.deploymentId && !available.some(a=>a.id===m.deploymentId))
      ? '请重新选择成员的执行模型。' : '');
}
export type { BuilderRecord };
export type Turn = SessionFileResult & {
  runId?: string;
  records?: ControlRecord[]; agentSteps?: AgentStep[];
  environment?: 'sandbox' | 'execution'; runner?: 'harness';
  tools?: string[]; scripts?: string[];
  input: string; goal?: string; reply?: string; summary: string[];
  state: 'pending' | 'applied' | 'rejected' | 'undone' | 'answered';
};
export type Session = {
  queue?: {runningKey?:string; items:QueueEntry[]};
  id: string; revision: number; mode: Mode; builderDeploymentId: string; lastRequestKey?: string;
  draft: Draft; turns: Turn[]; pending?: Partial<Draft>; undo?: Draft; application?: AgentApplicationDetail; saved?: Draft;
};
export type ModelOptions = {
  models: { id: string; name: string; model: string; contextWindow?: number; runtimes?: AgentRuntimeId[] }[];
  sandboxMode?: SessionIsolationMode;
  defaultDeploymentId: string | null;
};
export type SessionIndex = ModelOptions & {
  persistentQueue?: boolean;
  queuedSessions?: { id: string; name: string; count: number }[];
  queueHasNext?: boolean;
  items: (Pick<Session, 'id'|'mode'|'revision'> & { name: string; updatedAt: string })[];
  preference: Mode;
};
export type Command =
  | (SessionFileInput & { action: 'start'; input: string; mode: Mode; builderDeploymentId: string })
  | (SessionFileInput & { action: 'message'; input: string; draft?: Draft })
  | { action: 'edit'; draft: Draft }
  | { action: 'mode'; mode: Mode }
  | { action: 'approve' | 'reject' | 'undo' }
  | { action: 'save'; draft?: Draft };

export const sessionsPath = '/agent-builder/sessions';

// The assistant connection is fixed at creation, independently of the editable Agent models.
export function checkSessionIdentity(result: Session, id: string, deploymentId?: string) {
  if (result?.id !== id || typeof result.builderDeploymentId !== 'string' || !result.builderDeploymentId.trim()
      || (deploymentId !== undefined && result.builderDeploymentId !== deploymentId))
    deliveryUnknown();
}
export const sessionPath = (id: string) => sessionsPath + '/' + encodeURIComponent(id);

// A restored tab only follows the existing operation. It never submits the original input again.
export async function followBuilder(id: string, runningKey: string, signal: AbortSignal): Promise<Session> {
  const response = await apiResponse(sessionPath(id), {
    method: 'POST', signal, headers: { Accept: 'text/event-stream' },
    body: JSON.stringify({action:'follow', runningKey, waitMs:100000}),
  });
  if (response.headers.get('content-type')?.split(';')[0].trim() !== 'text/event-stream') deliveryUnknown();
  for await (const frame of builderEvents(response)) {
    if (frame.type !== 'done' || !frame.session?.queue || frame.session.queue.runningKey === runningKey)
      deliveryUnknown();
    return frame.session;
  }
  return deliveryUnknown();
}

export type QueueEntry = {
  id: string;
  action: 'start' | 'message';
  input: string;
  attachmentNames: string[];
  state: 'queued' | 'running' | 'failed';
  error?: string;
};
export type QueueMutation =
  | Extract<Command, { action: 'start' }>
  | Omit<Extract<Command, { action: 'message' }>, 'draft'>
  | { action: 'remove' }
  | { action: 'retry'; previous: string };

const dispatchPrefix = 'qb-';
export const dispatchKey = (messageId: string) => dispatchPrefix + messageId;

export async function writeQueue(id: string, key: string, change: QueueMutation) {
  const body = JSON.stringify(change);
  const result = await api<{ id: string }>(sessionPath(id) + '/queue', {
    method: 'POST', headers: { 'Idempotency-Key': key }, body,
    keepalive: new TextEncoder().encode(body).length < 48 * 1024,
  });
  if (result?.id !== key) deliveryUnknown();
}
export async function submitCommand(id: string, revision: number, key: string, command: Command,
  signal: AbortSignal, onText: (text: string) => void, onRecord: (record: BuilderRecord) => void,
  enqueue?: Extract<QueueMutation, {action:'start'|'message'}>, onDraft?: (progress: DraftProgress) => void) {
  const streaming = command.action === 'start' || command.action === 'message';
  const response = await apiResponse(sessionPath(id), {
    method: 'POST', signal, headers: {
      ...(streaming && onDraft ? {Prefer: 'draft-progress'} : {}),
      'Idempotency-Key': key, Accept: streaming ? 'text/event-stream' : 'application/json',
    },
    body: JSON.stringify(key.startsWith(dispatchPrefix)
      ? { action: 'dispatch', revision, draft: 'draft' in command ? command.draft : undefined, enqueue }
      : { revision, ...command }),
  });
  if (streaming && response.headers.get('content-type')?.split(';')[0].trim() === 'text/event-stream') {
    return readBuilderReply(response, key, onText, onRecord, onDraft);
  }
  const result: Session = await response.json();
  if (streaming && result?.lastRequestKey !== key) deliveryUnknown();
  return streaming ? checkedReceipt(result) : result;
}

// Compare fields explicitly because JSON object keys can change order on a database round trip.
const fields = [...Object.keys(emptyDraft()), 'execution', 'runtime', 'knowledgeBindings'] as (keyof Draft)[];
export function changedFields(base: Draft, draft: Draft) {
  return fields.filter(key => hashKey([base[key]]) !== hashKey([draft[key]]));
}
export const draftChanged = ({ draft, saved }: Session) => !saved || changedFields(saved, draft).length > 0;

const errors: Record<string, string> = {
  BUILDER_QUEUE_FULL: '当前会话已有 20 条消息，请先等待处理或移除排队消息。',
  BUILDER_QUEUE_CHANGED: '会话队列已更新，请重新读取。',
  BUILDER_QUEUE_START_REQUIRED: '请先移除后续排队消息。',
  ...chatModelErrors,
  BUILDER_CONTEXT_TOO_LARGE: '当前需求和草稿较长，请精简消息或主智能体描述后再发送。',
  BUILDER_NO_CHANGES: '此配置已保存，没有新的修改。',
  BUILDER_NOTHING_TO_UNDO: '当前没有可以撤销的修改，请核对最新会话。',
  BUILDER_NOT_PENDING: '当前没有待确认的修改，请核对最新会话。',
  BUILDER_INVALID_PROPOSAL: '创建助手返回的修改建议无法应用，请换一种说法或补充具体要求。',
  BUILDER_MODEL_UNAVAILABLE: '所选对话模型不可用，请检查当前空间的模型连接。',
  BUILDER_MODEL_FAILED: '创建助手的模型调用失败，请检查模型连接。',
  BUILDER_MODEL_EMPTY: '创建助手没有返回内容，请检查模型连接或补充需求。',
  BUILDER_PREVIEW_ONLY: '当前服务还不支持保存此执行策略。修改已保留，请确认平台版本。',
  BUILDER_SCHEMA_REQUIRED: '创建助手所需的数据库表尚未就绪，请联系平台管理员。',
  BUILDER_RUNTIME_REQUIRES_ISOLATED_SCOPE: '创建助手需要独立的运行环境，请联系平台管理员检查配置。',
  BUILDER_RUNTIME_UNAVAILABLE: '创建助手的运行服务暂不可用，本次消息尚未发送。请稍后重试。',
  BUILDER_SKILLS_UNAVAILABLE: '创建助手的内置技能不完整，请联系管理员。',
  BUILDER_SESSION_SANDBOX_UNAVAILABLE: '创建助手无法建立隔离会话，请联系管理员检查运行服务和沙箱配置。',
  BUILDER_SANDBOX_CLEANUP_UNCONFIRMED: '尚未确认隔离会话已关闭，请勿重复发送。',
  BUILDER_SANDBOX_EXECUTION_FAILED: '创建助手在隔离会话中执行失败，本轮未应用修改。',
  BUILDER_UNEXPECTED_TOOL_ACTIVITY: '检测到创建助手授权范围外的工具活动，本轮未应用修改。请联系平台管理员。',
  BUILDER_PENDING_CONFIRMATION: '本会话有待确认的变更，请先确认或拒绝。',
  BUILDER_SESSION_NOT_FOUND: '当前空间中未找到此创建会话。',
  BUILDER_DELIVERY_RESULT_UNKNOWN: '尚未收到创建助手的处理结果。',
  BUILDER_OPERATION_IN_PROGRESS: '此会话还有操作正在处理，请稍后核对结果。',
  BUILDER_RESULT_TIMEOUT: '等待创建助手返回结果超时。',
  REVISION_CONFLICT: '草稿版本已变化。',
};
function codeOf(error: ApiError) {
  return error.code ?? error.message;
}
export function builderError(error: unknown) {
  return error instanceof ApiError && Object.hasOwn(errors, codeOf(error)) ? errors[codeOf(error)] : executionErrorText(error);
}
export function needsVerification(error: unknown) {
  if (!(error instanceof ApiError)) return true;
  const code = codeOf(error);
  if (['BUILDER_DELIVERY_RESULT_UNKNOWN', 'BUILDER_SANDBOX_CLEANUP_UNCONFIRMED',
    'BUILDER_OPERATION_IN_PROGRESS', 'BUILDER_RESULT_TIMEOUT',
    'REVISION_CONFLICT', 'BUILDER_PENDING_CONFIRMATION', 'BUILDER_NOT_PENDING', 'BUILDER_NOTHING_TO_UNDO'].includes(code)) return true;
  return !errors[code] && (error.status >= 500 || [408, 409].includes(error.status));
}
