import {ApiError, errorText} from '@/shared/api/client';
import type {ScriptPolicy} from '../api/skillApi';

/** Never infer preview access from a policy name or from a published version. */
export function soleDraftPolicy(items: readonly ScriptPolicy[]) {
  return items.length === 1 && items[0].draftExecution === true ? items[0].id : undefined;
}

// Older API versions may return approval instructions in the message. The code still
// represents a denial; show the action available in the current workspace instead.
const environmentProblems: Record<string, [string, string]> = {
  SANDBOX_RUNTIME_NOT_AVAILABLE: ['脚本沙箱暂不可用', '可以先保存草稿。沙箱可用后，请选择当前空间的执行环境并重新校验。'],
  SANDBOX_POLICY_NOT_APPROVED: ['原执行环境已不可用', '请选择当前空间的有效执行环境，保存后重新校验。'],
  SKILL_SCRIPT_NOT_APPROVED: ['脚本与执行环境不匹配', '请核对 Python 入口，选择当前空间的有效执行环境，保存草稿后重新校验。'],
  SKILL_DRAFT_EXECUTION_NOT_AUTHORIZED: ['当前环境不支持草稿调试', '请刷新环境列表，选择支持草稿调试的环境并重新校验。'],
  SKILL_EXECUTION_MODE_NOT_AUTHORIZED: ['当前脚本无法执行', '请检查当前空间的沙箱是否可用，选择有效执行环境并重新校验。'],
  SKILL_RESOURCE_HASH_MISMATCH: ['脚本内容或执行环境已变更', '请核对当前版本和原请求结果，重新读取后再校验。'],
  SKILL_DRAFT_HASH_MISMATCH: ['草稿内容已变更', '请重新读取当前草稿，核对脚本和执行环境后再校验。'],
};

export function environmentProblem(code: string) {
  return Object.hasOwn(environmentProblems, code) ? environmentProblems[code] : undefined;
}

export function skillErrorText(cause: unknown) {
  if (cause instanceof ApiError) {
    const code = cause.code ?? cause.message;
    const problem = environmentProblem(code);
    if (problem) return problem.join('。');
    if (code === 'SKILL_VALIDATION_FAILED') return '文件校验未通过。请先点击「校验」，按检查结果修改并保存草稿后重新校验。';
    if (code === 'SKILL_DRAFT_VERSION_CONFLICT') return '草稿已被其他人修改或在其他页面保存。请保留本次修改，重新读取最新草稿并核对后再保存。';
    if (code === 'SKILL_CONTENT_CHANGED' || code === 'SKILL_PUBLISHED_VERSION_CHANGED')
      return '当前 Skill 已变更。请保留本次修改，重新读取最新版本并核对后再校验。';
  }
  return errorText(cause);
}
