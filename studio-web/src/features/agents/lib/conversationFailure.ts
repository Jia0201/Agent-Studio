import { ApiError } from '@/shared/api/client';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import type { AgentRunView } from '../types';
import { nativeServiceErrors } from '../creation/executionErrors';

export function conversationLoadError(cause: unknown) {
  if (cause instanceof ApiError) {
    if (cause.status === 401) return '登录已失效。请重新登录，再打开历史会话。';
    if (cause.status === 403) return '当前账号无法访问这段会话。请核对工作空间，或新建会话继续。';
    if (cause.status === 404 || cause.code === 'OFFICIAL_RUNTIME_HTTP_404' || cause.code === 'SESSION_NOT_FOUND')
      return '运行服务找不到这段会话。请从历史会话选择其他记录，或点击「新会话」继续。';
  }
  return serviceUnavailable;
}

type Failure = { title: string; action: string };
const failure = (title: string, action: string): Failure => ({title, action});
export const failureMessage = ({title,action}: Failure) => action ? `${title}。${action}` : title;

// PinnedEndpointTransport returns a bounded category. A provider status is not
// the user's Studio login status, and carries no proof of a particular cause.
function modelFailure(category?: string): Failure {
  switch (category) {
    case 'INPUT_TOKEN_LIMIT':
      return failure('输入超过成员的 Token 上限', '请缩短输入、新建会话，或在成员高级设置中调高最大输入 Token。');
    case 'HTTP_401':
      return failure('模型服务未通过身份验证', '请在「模型管理」中检查当前模型连接使用的凭据是否有效。');
    case 'HTTP_403':
      return failure('模型服务拒绝了本次请求', '请在「模型管理」中检查当前凭据是否有权调用所选模型，或联系管理员核对模型服务的访问限制。');
    case 'GATEWAY_RATE_LIMIT':
    case 'GATEWAY_BUSY':
      return failure('模型网关繁忙', '请稍后再试，或联系管理员检查并发和限流设置。');
    case 'OUTCOME_UNKNOWN':
      return failure('模型请求结果未确认', '请先核对本轮执行记录，避免重复操作。');
    case 'HTTP_429':
      return failure('模型服务限制了本次请求', '请检查模型的调用频率限制和可用额度，稍后再试。');
    case 'HTTP_404':
      return failure('模型服务找不到请求的资源', '请在「模型管理」中核对服务地址和模型名称。');
    case 'HTTP_400':
    case 'HTTP_422':
      return failure('模型服务未接受请求内容', '请检查当前模型支持的输入类型、参数和工具配置。');
    case 'HTTP_408':
    case 'HTTP_504':
    case 'FIRST_RESPONSE_TIMEOUT':
    case 'IDLE_TIMEOUT':
    case 'TIMEOUT':
      return failure('等待模型响应超时', '请先核对本轮执行记录，再检查模型服务的响应时间和运行超时设置。');
    case 'DNS':
      return failure('无法解析模型服务地址', '请核对模型连接的域名，并检查执行服务所在网络能否解析该域名。');
    case 'TLS':
      return failure('无法建立安全的模型连接', '请联系管理员核对模型服务的域名和证书。');
    case 'CONNECTION':
      return failure('与模型服务的连接异常', '请检查模型服务地址和网络连通性，并核对本轮执行记录。');
    case 'INTERRUPTED':
    case 'TRUNCATED':
      return failure('模型响应中断', '未收到完整回复。请核对本轮执行记录，确认已执行的操作。');
    case 'TOOL_CONTINUATION':
      return failure('模型无法接续工具调用', '请先核对工具是否已经执行，避免重复操作。请管理员检查模型连接是否支持多轮工具调用。');
    case 'JSON':
    case 'PROTOCOL':
      return failure('无法读取完整的模型响应', '请检查模型连接的接口协议，并核对模型服务返回的数据格式。');
    default:
      return failure(serviceUnavailable, '');
  }
}

export function conversationFailure(run?: AgentRunView | null): Failure | undefined {
  if (!run) return;
  // The official service often wraps the real category as turn_failed + message.
  // Never render an upstream message, exception, stage or identifier verbatim.
  const values = [run.error?.code, run.errorCode, run.error?.safeMessage, run.safeMessage]
    .filter((value): value is string => typeof value === 'string');
  const codes = values.join(' ').toUpperCase();
  if (/\b(?:NATIVE_)?TOOL_RESULT_UNKNOWN\b/.test(codes))
    return failure('工具执行结果未知', '工具可能已经执行。请先核对工具调用记录和实际业务结果，确认前不要重复提交。');
  if (run.status === 'unknown' || /\b(?:SUBMIT_UNKNOWN|DELIVERY_RESULT_UNKNOWN)\b/.test(codes)) {
    const title = values.includes('连接中断，结果尚未确认') ? '连接中断，结果尚未确认' : '执行结果未知，请先核对运行记录';
    return failure(title, '确认操作结果前请勿重复提交。');
  }
  const model = /\bMODEL_RESPONSE_UNAVAILABLE(?:_([A-Z0-9_]+))?\b/.exec(codes);
  if (model) return modelFailure(model[1]);
  if (run.status === 'timed_out')
    return failure('本轮执行超时', '请先核对已经执行的步骤，再检查运行超时设置。');
  if (run.status !== 'failed' && !run.error && !run.errorCode) return;
  if (/\bNATIVE_TOOL_(?:GRANT_UNAVAILABLE|SCOPE_INVALID|ROOT_REQUIRED)\b/.test(codes))
    return failure('本轮工具授权未通过', '请在编排中检查入口成员和工具权限，并核对当前会话的授权范围。');
  if (values.includes('SANDBOX_CLEANUP_UNCONFIRMED'))
    return failure('无法确认沙箱已关闭', '请联系管理员核对沙箱状态和本轮执行记录。');
  if (values.includes('ROUTE_DECISION_FAILED'))
    return failure('成员或工具选择失败', '请查看本轮执行记录，核对可用成员和工具权限。');
  if (values.includes('ORCHESTRATION_FAILED'))
    return failure('任务编排失败', '请查看主智能体生成计划或汇总结果时的执行记录。');
  if (values.includes('RUNTIME_APPROVAL_TIMEOUT'))
    return failure('等待脚本审批超时', '本次脚本未执行。请重新发起请求并及时确认。');
  if (values.includes('RUNTIME_LOOP_STALLED'))
    return failure('任务没有进展', '已停止重复调用，请核对已有结果或补充任务条件。');
  if (values.some(code => ['RUNTIME_TOOL_TIMEOUT', 'RUNTIME_TOOL_UNKNOWN', 'RUNTIME_RUN_INTERRUPTED'].includes(code)))
    return failure('执行结果尚未确认', '请先核对执行记录和实际业务结果，避免重复操作。');
  if (values.some(code => ['RUNTIME_BUDGET_EXHAUSTED', 'RUNTIME_MEMBER_LIMIT'].includes(code)))
    return failure('达到本轮执行上限', '请核对本轮已完成的步骤，再调整执行计划或调用上限。');
  if (values.includes('RUNTIME_ACCEPTANCE_FAILED'))
    return failure('交付条件尚未满足', '请核对本轮的文件、成员结果和工具回执。');
  if (values.includes('TEAM_EXECUTION_TIMEOUT'))
    return failure('团队执行超时', '请先核对已执行的步骤，再检查团队的超时设置。');
  if (values.includes('RUNTIME_CONTEXT_LIMIT'))
    return failure('当前会话已超出上下文限制', '请新建会话，补充必要的背景信息后继续。');
  for (const [code, action] of Object.entries(nativeServiceErrors)) {
    if (values.includes(code) || values.includes(action)) return failure('本轮运行未完成', action);
  }
  // SANDBOX_EXECUTION_FAILED also wraps failures outside the sandbox.
  return failure(serviceUnavailable, '');
}
