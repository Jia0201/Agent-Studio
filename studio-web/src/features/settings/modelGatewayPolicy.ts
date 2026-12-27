import { settingsApi } from './settingsApi';

const path = '/settings/model-gateway';
export const fields = [
  { key: 'rps', label: '每秒请求上限', min: 1, max: 100, hint: '每自然秒 1–100 次' },
  { key: 'rpm', label: '每分钟请求上限', min: 1, max: 1000, hint: '每自然分钟 1–1000 次' },
  { key: 'concurrency', label: '最大并发数', min: 1, max: 100, hint: '同时处理 1–100 个请求' },
  { key: 'timeoutSeconds', label: '超时时间（秒）', min: 1, max: 600, hint: '1–600 秒，含流式输出' },
] as const;
type Key = typeof fields[number]['key'];
export type Policy = Record<Exclude<Key, 'rps'> | 'revision', number> & { rps?: number };
const counters = ['calls', 'failures', 'limited', 'tokens', 'reported', 'active', 'minuteCalls'] as const;
export type Gateway = { policy: Policy; metrics: Record<typeof counters[number], number> };

export function validField(value: string, field: typeof fields[number]) {
  return /^\d+$/.test(value) && Number(value) >= field.min && Number(value) <= field.max;
}

function counts(input: unknown, keys: readonly string[]) {
  if (!input || typeof input !== 'object' || Array.isArray(input)) return false;
  const data = input as Record<string, unknown>;
  return Object.keys(data).length === keys.length && keys.every(key => {
    const value = data[key];
    return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
  });
}

export function validateGateway(data: Gateway, expected?: Policy) {
  const policy = data?.policy;
  const metrics = data?.metrics;
  // A pre-upgrade platform can still manage its original fields. A missing limit is never a zero limit.
  const supported = policy?.rps === undefined ? fields.filter(f => f.key !== 'rps') : fields;
  const legacyRead = !expected && policy?.rps === undefined;
  if (!data || Object.keys(data).length !== 2 || !counts(policy, ['revision', ...supported.map(f => f.key)])
    || !supported.every(f => validField(String(policy[f.key]), f)
      || (legacyRead && f.key === 'rpm' && policy.rpm <= 1000000)
      || (legacyRead && f.key === 'concurrency' && policy.concurrency >= 1 && policy.concurrency <= 128))
    || !counts(metrics, counters)
    || metrics.failures > metrics.calls || metrics.reported > metrics.calls
    || (expected && (policy.revision !== expected.revision + 1
      || fields.some(f => expected[f.key] !== undefined && policy[f.key] !== expected[f.key])))) {
    throw new Error('无法确认模型网关返回的策略。');
  }
  return data;
}

export async function readGateway(signal: AbortSignal) {
  return validateGateway(await settingsApi<Gateway>(path, { signal }));
}

export async function saveGateway({ policy, key }: { policy: Policy; key: string }) {
  const result = await settingsApi<Gateway>(path, {
    method: 'PUT', headers: { 'Idempotency-Key': key, 'Content-Type': 'application/json' },
    body: JSON.stringify(policy),
  });
  return validateGateway(result, policy);
}
