import { serviceUnavailable } from '@/shared/api/errorMessage';
import type { QueryClient } from '@tanstack/react-query';
import { clientUuid } from '@/shared/lib/uuid';
import { api, ApiError, type Actor } from './client';

// The logged-in session supplies identity on the server. This scope is only for client caches.
export function workbenchScope(client: QueryClient) {
  const actor = client.getQueryData<Actor & { tenantId?: string }>(['actor']);
  return [actor?.workspaceId, actor?.userId, actor?.role, actor?.tenantId] as const;
}

export function serviceId(value: string) {
  if (!value || !/^[A-Za-z0-9_.:@-]{1,128}$/.test(value) || value === '.' || value === '..') {
    throw new Error('记录标识无效。');
  }
  return encodeURIComponent(value);
}

type EvalWrite = {
  method: 'POST' | 'PUT' | 'PATCH';
  body: string;
  key?: string;
  revision?: number;
};

export function evalFetch<T>(path: string, write?: EvalWrite) {
  return request<T>('eval', path, write);
}

export function obsFetch<T>(path: string, signal?: AbortSignal) {
  return request<T>('observability', path, undefined, signal);
}

// A rejected service credential is independent of the member's signed-in session.
// Use only platform status and known error codes, never upstream text or response bodies.
function failureMessage(name: string, error: unknown) {
  if (!(error instanceof ApiError)) {
    return error instanceof Error && error.name === 'TimeoutError'
      ? `${name}请求超时，请稍后重试。` : `${name}读取失败，请检查网络或稍后重试。`;
  }
  switch (error.code) {
    case 'NO_WORKSPACE_ACCESS':
    case 'TENANT_FORBIDDEN':
    case 'WORKSPACE_FORBIDDEN':
      return '无法访问当前空间，请确认租户和空间的成员资格，或切换工作空间。';
    case 'CROSS_ORIGIN_DENIED':
      return '请求来源校验失败，请从工作台重新打开页面。';
    case 'OBSERVABILITY_NOT_CONFIGURED':
    case 'EVALUATION_NOT_CONFIGURED':
      return `${name}服务尚未配置。`;
    case 'OBSERVABILITY_SIGNATURE_UNAVAILABLE':
    case 'EVALUATION_SERVICE_UNAUTHORIZED':
      return `${name}服务认证失败，请检查服务配置。`;
    case 'EVALUATION_PLAN_REQUIRED':
    case 'EVALUATION_APPROVAL_REQUIRED':
      return '请先检查种子集、测试集和评分标准，确认当前版本生效。';
    case 'EVALUATION_INVALID_CASES':
      return '请核对种子与用例是否一致，同一上下文的问题不能重复，每条都要有参考答案或评分要点。';
    case 'EVALUATION_EXPANSION_REQUIRED':
      return '请在种子之外至少补充一条独立测试用例。';
    case 'EVALUATION_VERSION_CHANGED':
    case 'EVALUATION_COUNT_CHANGED':
      return '评测集版本或用例数已变化，请刷新后重新确认。';
    case 'INVALID_EVALUATION_GENERATION':
      return '请核对场景、评分标准、文档和问题数量。';
    case 'INVALID_EVALUATION_TARGET':
      return '离线实验只支持本地模拟或 Trace 回放。需要运行智能体时，请选择真实机评。';
    case 'INVALID_EVALUATION_FIELD':
      return '评测参数无效，请核对评测集、版本和运行次数。';
    case 'EVALUATION_SKILL_SIMULATION_RETIRED':
      return '旧版模拟已停用，请刷新后选择已发布的智能体运行。';
    case 'EVALUATION_SKILL_BINDING_REQUIRED':
      return '该智能体版本没有挂载所选 Skill 版本。';
    case 'EVALUATION_SKILL_BASELINE_MISMATCH':
      return '基线须来自同一智能体，除移除目标 Skill 外，其余运行配置须一致。';
    case 'EVALUATION_SKILL_UNAVAILABLE':
      return '当前空间的 Skill 服务不可用。';
    case 'EVALUATION_SKILL_VERSION_REQUIRED':
      return '请先导入已发布的 Skill 版本。';
    case 'EVALUATION_SKILL_VERSION_CHANGED':
      return 'Skill 工作区与发布快照不一致，请核对版本。';
    case 'EVALUATION_SCRIPT_INPUT_INVALID':
      return '请填写有效的 JSON 对象和至少一个预期输出关键词。';
    case 'EVALUATION_KNOWLEDGE_UNAVAILABLE':
      return '当前知识库不可用，请检查知识库和访问权限。';
    case 'EVALUATION_INPUT_LIMIT':
      return '材料或用例过长，请精简内容后再提交。';
    case 'EVALUATION_INVALID_ANSWER':
      return '助手返回的内容不符合评测要求，请核对生成数量或调整标准后再试。';
    case 'EVALUATION_SENSITIVE_CONTENT':
      return '检测到疑似凭据，请在移除敏感内容后再提交。';
    case 'EVALUATION_MODEL_UNAVAILABLE':
      return '所选模型当前不可用，请选择已授权的 AgentScope 模型。';
    case 'EVALUATION_TARGET_MODEL_UNAVAILABLE':
      return '被测版本绑定的模型已删除或不可用。请切换到可用的发布版本，或在 Agent 操场重新配置模型并发布。';
    case 'EVALUATION_RUNTIME_UNAVAILABLE':
      return 'Agent 执行网关暂不可用，请检查网关配置和事件连接。';
    case 'EVALUATION_AGENT_FAILED':
      return '内置助手未能完成本次运行，请检查模型和执行服务。';
    case 'TEST_APPLICATION_VERSION_NOT_FOUND':
      return '未找到有权使用的发布版本，请刷新后选择。';
    case 'OBSERVABILITY_SCOPE_MISMATCH':
      return '观测服务返回的访问范围与当前空间不符，已拒绝展示。';
  }
  switch (error.status) {
    case 401: return '登录已过期，请重新登录。';
    case 403: return `当前空间拒绝了本次${name}请求。`;
    case 404: return `当前空间未找到对应的${name}记录。`;
    case 409:
    case 412: return '提交内容与已有记录冲突，请刷新后核对。';
    case 413: return '提交内容过大，请减少内容后重试。';
    case 429: return '请求过于频繁，请稍后重试。';
    case 504: return `${name}请求超时，请稍后重试。`;
    default: return error.status >= 500 ? serviceUnavailable : `${name}请求未成功，请核对请求内容。`;
  }
}

async function request<T>(service: 'eval' | 'observability', path: string, write?: EvalWrite, signal?: AbortSignal) {
  const headers = new Headers();
  if (write) {
    headers.set('Idempotency-Key', write.key || clientUuid());
    if (write.revision !== undefined) headers.set('If-Match', String(write.revision));
  }
  try {
    return await api<T>(`/${service}${path}`, {
      method: write?.method ?? 'GET',
      body: write?.body,
      headers,
      redirect: 'error',
      cache: 'no-store',
      signal,
    });
  } catch (error) {
    if (service === 'eval' && path === '/v1/generations' && error instanceof ApiError && error.status === 409) {
      if (error.code === 'BUILDER_OPERATION_IN_PROGRESS') {
        throw new Error('生成助手正在处理首轮请求，请等待结果。');
      }
      if (error.code === 'BUILDER_DEFINITION_MISMATCH') {
        throw new Error('所选模型与当前会话绑定的模型不一致，请选择原模型。');
      }
    }
    if (write && (!(error instanceof ApiError) || error.code === 'EVALUATION_RESULT_UNKNOWN' || error.status === 408
        || (error.status >= 500 && error.status !== 503))) {
      throw Object.assign(new Error('提交结果未知，请先刷新核对记录，避免重复提交。'), {
        code: service === 'eval' ? 'EVALUATION_RESULT_UNKNOWN' : 'OBSERVABILITY_RESULT_UNKNOWN',
      });
    }
    const message = failureMessage(service === 'eval' ? '评测' : '观测', error);
    if (service === 'observability' && error instanceof ApiError && error.status === 404 &&
        error.code === 'OBSERVABILITY_ROUTE_NOT_FOUND') {
      throw new ApiError(message, error.status, error.code);
    }
    throw new Error(message);
  }
}
