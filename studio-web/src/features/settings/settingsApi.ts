import { api, ApiError } from '@/shared/api/client';

// 只保留页面需要处理的错误码。原始错误正文不能进入查询缓存或出现在 UI 上。
const codes = new Set([
  'MODEL_GATEWAY_INVALID', 'MODEL_GATEWAY_CONFLICT', 'MODEL_GATEWAY_UNAVAILABLE',
  'AGENT_NOT_FOUND', 'INVALID_NAME', 'INVALID_KEY_EXPIRY', 'APPLICATION_REQUIRED', 'INVALID_APPLICATION_IDS',
  'INVALID_KEY_RATE_LIMIT', 'KEY_REVISION_CONFLICT', 'API_KEY_INACTIVE', 'API_KEY_SCOPE_LOCKED', 'KEY_REQUEST_NOT_FOUND',
  'IDEMPOTENCY_CONFLICT', 'IDEMPOTENCY_KEY_REQUIRED', 'RESOURCE_NOT_FOUND', 'INVALID_QUERY',
  'PLATFORM_ADMIN_REQUIRED', 'API_NOT_MIGRATED', 'MCP_GATEWAY_UNAVAILABLE', 'AGENT_GATEWAY_UNAVAILABLE',
  'HOOK_REVISION_CONFLICT', 'HOOK_CONFIG_INVALID', 'HOOK_STORAGE_UNAVAILABLE', 'HOOK_RUNTIME_UNAVAILABLE',
]);

export async function settingsApi<T>(path: string, init: RequestInit): Promise<T> {
  try {
    return await api<T>(path, {...init, cache: 'no-store'});
  } catch (error) {
    if (error instanceof ApiError) {
      const code = error.code && codes.has(error.code) ? error.code : undefined;
      throw new ApiError('无法完成设置请求。', error.status, code);
    }
    // 网络异常和 JSON 解析异常也可能包含响应片段。
    throw new Error('未能确认请求结果。');
  }
}

export function isForbidden(error: unknown) {
  return error instanceof ApiError && error.status === 403;
}
