import type {
  SkillBuilderReply, SkillBuilderRequest, SkillDraftSaved, SkillPublication,
  SkillSandboxReceipt, SkillSandboxRequest, SkillSandboxPreviewRequest, SkillDocument, SkillPreviewValidation,
} from '@agent-studio/contracts/skill-workspace';
import {api, apiResponse, ApiError} from '@/shared/api/client';
import {skillErrorText} from '../lib/skillExecution';
import {skillReplyStream, verifiedReply, type LiveUpdate} from './skillStream';
import {builderError} from '@/features/studio/builder/session';

const post = (key: string, body: unknown, signal: AbortSignal): RequestInit => ({
  method: 'POST', headers: {'Idempotency-Key': key}, body: JSON.stringify(body), signal,
});

export async function generate(key: string, body: SkillBuilderRequest, signal: AbortSignal,
    update: (value: LiveUpdate) => void) {
  const response = await apiResponse('/skill-builder/generate', {
    ...post(key, body, signal), headers: {'Idempotency-Key': key, Accept:'text/event-stream'},
  });
  return response.headers.get('content-type')?.split(';')[0].trim() === 'text/event-stream'
    ? skillReplyStream(response, key, update) : verifiedReply(await response.json(), key);
}
export async function generationResult(key: string, signal: AbortSignal) {
  return verifiedReply(await api<SkillBuilderReply>('/skill-builder/requests/' + key, {signal}), key);
}

const previewPath = '/skill-workspaces/sandbox-preview';
export function checkPreview(document: SkillDocument, signal: AbortSignal) {
  return api<SkillPreviewValidation>(previewPath + '/validate', {
    method:'POST', body:JSON.stringify({document}), signal,
  });
}
export function previewRun(key: string, body: SkillSandboxPreviewRequest, signal: AbortSignal) {
  return api<SkillSandboxReceipt>(previewPath, post(key, body, signal));
}
export const previewResult = (key: string, signal: AbortSignal) =>
  api<SkillSandboxReceipt>(previewPath + '/' + key, {signal});

const runPath = (id: string) => '/skill-workspaces/' + encodeURIComponent(id) + '/sandbox-run';
export function sandboxRun(id: string, key: string, body: SkillSandboxRequest, signal: AbortSignal) {
  return api<SkillSandboxReceipt>(runPath(id), post(key, body, signal));
}
export const sandboxResult = (id: string, key: string, signal: AbortSignal) =>
  api<SkillSandboxReceipt>(runPath(id) + '/' + key, {signal});
export function workspaceResult<T extends SkillDraftSaved | SkillPublication>(
  key: string, action: 'create'|'save'|'publish', id: string, signal: AbortSignal,
) {
  const query = new URLSearchParams({action});
  if (id) query.set('id', id);
  return api<T>('/skill-workspaces/requests/' + key + '?' + query, {signal});
}

const errors: Record<string, string> = {
  INVALID_SKILL_BUILDER_REQUEST: '请检查输入内容和物料格式。',
  SKILL_BUILDER_MATERIAL_LIMIT: '物料文字总数不能超过 24,000 字。',
  SKILL_BUILDER_SENSITIVE_CONTENT: '检测到可能的凭据，请移除需求、物料或 Skill 中的敏感内容。',
  BUILDER_CONTEXT_TOO_LARGE: '需求、物料和当前 Skill 超出助手的处理上限，请先精简内容。',
  BUILDER_RUNTIME_UNAVAILABLE: '创建助手的运行服务暂不可用。',
  SKILL_BUILDER_INVALID_PROPOSAL: '助手返回的文件未通过检查。已保留原内容，请补充要求后重新生成。',
  SKILL_PUBLISHED_VERSION_CHANGED: '已有更新的发布版本，请重新打开当前 Skill 核对。',
  SKILL_DRAFT_VERSION_CONFLICT: '草稿已在其他地方修改，请保留本次内容并重新读取。',
  SKILL_CONTENT_CHANGED: '当前 Skill 的内容已变更，请重新读取后再操作。',
  SKILL_VALIDATION_FAILED: '文件检查未通过，请查看检查结果并修正。',
  PYTHON_CHECK_NOT_CONFIGURED: 'Python 检查服务尚未配置。可先保存草稿，服务可用后重新校验。',
  PYTHON_CHECK_VERSION_MISMATCH: 'Python 检查工具版本不兼容。请在服务端使用 Ruff 0.14.3 后重新校验。',
  PYTHON_CHECK_FAILED: '服务端 Python 检查未完成，请重新检查。',
  SKILL_PREVIEW_SCRIPT_FAILED: '脚本运行失败。请检查入口和输入字段，修改后可再次运行。',
  SKILL_PREVIEW_TIMEOUT: '脚本执行超时。请减少输入或优化脚本后重试。',
  SKILL_EXECUTION_BUSY: '沙箱正在处理其他任务，本次未派发，请稍后再试。',
  SKILL_INPUT_TOO_LARGE: '沙箱输入超过 64 KiB，请精简后重试。',
  USE_CREDENTIAL_REFERENCE: '沙箱输入不得含有凭据，请删除后重试。',
  SKILL_SCRIPT_REQUIRED: '沙箱验证需要 Python 脚本。',
  SKILL_EXECUTION_UNKNOWN: '暂时无法确认脚本是否运行，请核对原请求。',
  SKILL_RECEIPT_MISSING: '尚未查到回执，请稍后再核对。',
  SKILL_BUILDER_REQUEST_NOT_FOUND: '尚未查到生成回执，请稍后再核对。',
};

export function messageFor(cause: unknown) {
  if (!(cause instanceof ApiError)) return skillErrorText(cause);
  const code = cause.code ?? cause.message;
  return Object.hasOwn(errors, code) ? errors[code] :
    code.startsWith('BUILDER_') ? builderError(cause) : skillErrorText(cause);
}

export function uncertain(cause: unknown) {
  if (!(cause instanceof ApiError)) return true;
  const code = cause.code ?? cause.message;
  if (/UNKNOWN|UNCERTAIN|UNCONFIRMED|IN_PROGRESS|RESULT_TIMEOUT/.test(code)) return true;
  if (Object.hasOwn(errors, code)
      || ['SKILL_SCRIPT_NOT_APPROVED','SANDBOX_RUNTIME_NOT_AVAILABLE','SKILL_DRAFT_EXECUTION_NOT_AUTHORIZED'].includes(code)
      || /^BUILDER_(MODEL_|SESSION_SANDBOX_|SANDBOX_EXECUTION_FAILED)/.test(code)) return false;
  return cause.status === 408 || cause.status >= 500;
}
