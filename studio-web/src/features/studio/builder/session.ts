import type { AgentApplicationDetail } from '@agent-studio/contracts/legacy/agent/applications';
import { executionErrorText } from '@/features/agents/creation/executionErrors';
import { api, ApiError } from '@/shared/api/client';
import { chatModelErrors } from '@/shared/api/modelDefault';
import type { RuntimeResource } from '@/features/agents/components/ResourceBinding';
import { hashKey } from '@tanstack/react-query';
import type { ExecutionDraft } from '@/features/agents/creation/execution';

export const modes = {
  auto: { label: '自动修改', help: '直接更新草稿，最后由你保存' },
  smart: { label: '智能确认', help: '自动修改普通配置，关联工具等操作先确认' },
  step: { label: '逐步确认', help: '每次更改草稿前都先征求你的确认' },
};
export type Mode = keyof typeof modes;
export const resourceFields = {
  skill: 'skillVersionIds', mcp: 'mcpConnectionIds', memory: 'memoryResourceIds',
} as const;
export const resourceId = (r: RuntimeResource) => r.type === 'memory' ? r.id : r.versionId;
export type Draft = {
  name: string; deploymentId: string | null; systemPrompt: string;
  skillVersionIds: string[]; mcpConnectionIds: string[]; memoryResourceIds: string[];
  execution?: ExecutionDraft;
};
export const emptyDraft = (): Draft => ({
  name: '', deploymentId: null, systemPrompt: '', skillVersionIds: [], mcpConnectionIds: [], memoryResourceIds: [],
});
export type Turn = {
  input: string; goal?: string; reply?: string; summary: string[];
  state: 'pending' | 'applied' | 'rejected' | 'undone' | 'answered';
};
export type Session = {
  id: string; revision: number; mode: Mode; builderDeploymentId: string; lastRequestKey?: string;
  draft: Draft; turns: Turn[]; pending?: Partial<Draft>; undo?: Draft; application?: AgentApplicationDetail; saved?: Draft;
};
export type ModelOptions = {
  models: { id: string; name: string; model: string }[];
  defaultDeploymentId: string | null;
};
export type SessionIndex = ModelOptions & {
  items: (Pick<Session, 'id'|'mode'|'revision'> & { name: string; updatedAt: string })[];
  preference: Mode;
};
export type Command =
  | { action: 'start'; input: string; mode: Mode; builderDeploymentId: string }
  | { action: 'message'; input: string; draft?: Draft }
  | { action: 'edit'; draft: Draft }
  | { action: 'mode'; mode: Mode }
  | { action: 'approve' | 'reject' | 'undo' }
  | { action: 'save'; draft?: Draft };

export const sessionsPath = '/agent-builder/sessions';
export const sessionPath = (id: string) => sessionsPath + '/' + encodeURIComponent(id);
export function submitCommand(id: string, revision: number, key: string, command: Command, signal: AbortSignal) {
  return api<Session>(sessionPath(id), {
    method: 'POST', headers: { 'Idempotency-Key': key }, signal,
    body: JSON.stringify({ revision, ...command }),
  });
}

// Compare fields explicitly because JSON object keys can change order on a database round trip.
const fields = [...Object.keys(emptyDraft()), 'execution'] as (keyof Draft)[];
export function changedFields(base: Draft, draft: Draft) {
  return fields.filter(key => hashKey([base[key]]) !== hashKey([draft[key]]));
}
export const draftChanged = ({ draft, saved }: Session) => !saved || changedFields(saved, draft).length > 0;

const errors: Record<string, string> = {
  ...chatModelErrors,
  BUILDER_CONTEXT_TOO_LARGE: '当前需求和草稿较长，请精简消息或系统提示词后再发送。',
  BUILDER_NO_CHANGES: '此配置已保存，没有新的修改。',
  BUILDER_NOTHING_TO_UNDO: '当前没有可以撤销的修改，请核对最新会话。',
  BUILDER_NOT_PENDING: '当前没有待确认的修改，请核对最新会话。',
  BUILDER_INVALID_PROPOSAL: '创建助手返回的修改建议无法应用，请换一种说法或补充具体要求。',
  BUILDER_MODEL_UNAVAILABLE: '所选对话模型不可用，请检查当前空间的模型连接。',
  BUILDER_MODEL_FAILED: '创建助手的模型调用失败，请检查模型连接。',
  BUILDER_MODEL_EMPTY: '创建助手没有返回内容，请检查模型连接或补充需求。',
  BUILDER_RESOURCE_UNAVAILABLE: '引用的资源已不可用，请刷新资源列表并重新选择。',
  BUILDER_PREVIEW_ONLY: '当前服务还不支持保存此执行策略。修改已保留，请确认平台版本。',
  BUILDER_SCHEMA_REQUIRED: '创建助手所需的数据库表尚未就绪，请联系平台管理员。',
  BUILDER_RUNTIME_REQUIRES_ISOLATED_SCOPE: '创建助手需要独立的运行环境，请联系平台管理员检查配置。',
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
  if (['BUILDER_DELIVERY_RESULT_UNKNOWN', 'BUILDER_OPERATION_IN_PROGRESS', 'BUILDER_RESULT_TIMEOUT',
    'REVISION_CONFLICT', 'BUILDER_PENDING_CONFIRMATION', 'BUILDER_NOT_PENDING', 'BUILDER_NOTHING_TO_UNDO'].includes(code)) return true;
  return !errors[code] && (error.status >= 500 || [408, 409].includes(error.status));
}
