import type {
  ExternalAgentConnectionConfiguration as Configuration,
  ExternalAgentConnectionPage,
  ExternalAgentConnectionRecord as Connection,
} from '@agent-studio/contracts/external-agent-connections';
import { api, type Actor } from '@/shared/api/client';

const path = '/studio/external-agent-connections';
const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/;

export const connectionKey = (actor?: Actor) =>
  ['external-agent-connections', actor?.userId, actor?.workspaceId] as const;

export function invalidDraft({name, url, goal}: Configuration) {
  if (!name.trim() || name.length > 120) return '请填写连接名称，最多 120 个字符。';
  if (url.length > 2048 || !/^https?:\/\/[^\s/?#@\\]+(?:\/[^\s?#\\]*)?$/.test(url) ||
      !URL.canParse(url)) {
    return '请填写有效的服务地址，不能包含账号、密码、查询参数或片段。';
  }
  if (!goal.trim() || goal.length > 500) return '请填写业务目标，最多 500 个字符。';
}

// Never reinterpret an application, capability probe, or partial receipt as an editable draft.
function checked(item: Connection) {
  const config = item?.configuration;
  if (
    !item || !uuid.test(item.id) || !Number.isSafeInteger(item.revision) || item.revision < 1 ||
    item.configurationStatus !== 'draft' || item.executionEnabled !== false ||
    item.connectionStatus !== 'not_tested' || item.authenticationStatus !== 'not_tested' ||
    item.capabilitiesStatus !== 'not_tested' || typeof item.updatedAt !== 'string' ||
    typeof config?.name !== 'string' || typeof config.url !== 'string' || typeof config.goal !== 'string' ||
    !['basic','enhanced'].includes(config.observationMode) ||
    typeof config.credentialAlias !== 'string' || !/^[a-zA-Z0-9_.:-]{0,80}$/.test(config.credentialAlias) ||
    !Number.isInteger(config.timeoutSeconds) || config.timeoutSeconds < 1 || config.timeoutSeconds > 3600 ||
    invalidDraft(config)
  ) throw new Error('连接草稿数据不完整。');
  return item;
}

export async function listConnections(params: URLSearchParams, signal: AbortSignal) {
  const response = await api<ExternalAgentConnectionPage>(path + '?' + params, {signal});
  return {...response, items:response.items.map(connection => ({connection:checked(connection)}))};
}

export async function saveConnection(
  draft: Connection | undefined, configuration: Configuration, key: string, signal: AbortSignal
) {
  const result = checked(await api<Connection>(draft ? path + '/' + draft.id : path, {
    method: draft ? 'PATCH' : 'POST',
    headers: {
      'Idempotency-Key': key,
      ...(draft && { 'If-Match': String(draft.revision) }),
    },
    body: JSON.stringify(configuration),
    signal,
  }));
  if (draft && (draft.id !== result.id || result.revision < draft.revision)) {
    throw new Error('保存回执与目标草稿不匹配。');
  }
  return result;
}
