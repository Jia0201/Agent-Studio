import { settingsApi } from './settingsApi';

export type AgentOption = {id: string; name: string};
export type KeyView = {
  id: string; name: string; applicationIds: string[]; expiresAt: string | null;
  revokedAt: string | null; lastUsedAt: string | null; createdAt: string;
  requestsPerSecond?: number; revision?: number; applicationNames?: Record<string, string>;
};

const path = '/agent-api-keys';
export const expiries = [7, 30, 90, 365, 0];
export const scopeLimit = 100;
export const defaultKeyRate = 30;
export const rateError = '请输入 1 到 2147483647 之间的整数。';

function validRate(value: number) {
  return Number.isInteger(value) && value >= 1 && value <= 2_147_483_647;
}

export function parseKeyRate(value: string) {
  const rate = Number(value);
  return /^\d+$/.test(value) && validRate(rate) ? rate : undefined;
}

export function keyStatus(key: KeyView, now: number) {
  if (key.revokedAt) return '已撤销';
  return key.expiresAt !== null && Date.parse(key.expiresAt) <= now ? '已过期' : '有效';
}

export function keyAgents(item: KeyView): AgentOption[] {
  return item.applicationIds.map(id => ({id, name: item.applicationNames?.[id] ?? id}));
}

export function keyDate(value: string | null) {
  if (value === null) return '长期';
  return new Date(value).toLocaleString('zh-CN', {
    year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
  });
}

function validId(id: unknown): id is string {
  return typeof id === 'string' && /^[a-zA-Z0-9_-]{1,64}$/.test(id);
}

function validKeyId(id: unknown): id is string {
  return typeof id === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(id);
}

function validGrants(ids: string[]) {
  return Array.isArray(ids) && ids.length > 0 && ids.length <= scopeLimit
    && ids.every(validId) && new Set(ids).size === ids.length;
}

function date(value: unknown): value is string {
  return typeof value === 'string' && Number.isFinite(Date.parse(value));
}

// Project the list onto display fields before any data enters the query cache.
function keyView({id, name, applicationIds, createdAt, expiresAt, revokedAt, lastUsedAt, requestsPerSecond, revision, applicationNames}: KeyView): KeyView {
  if (!validKeyId(id) || typeof name !== 'string' || !name.trim() || name.length > 80 || !date(createdAt) || !(expiresAt === null || date(expiresAt))
    || !(revokedAt === null || date(revokedAt)) || !(lastUsedAt === null || date(lastUsedAt))
    || (requestsPerSecond !== undefined && !validRate(requestsPerSecond))
    || (revision !== undefined && (!Number.isSafeInteger(revision) || revision < 1))
    || !validGrants(applicationIds)) {
    throw new Error('密钥信息不完整。');
  }
  const labels = Object.fromEntries(applicationIds.map(app => {
    const label = applicationNames && Object.hasOwn(applicationNames, app) ? applicationNames[app] : null;
    return [app, typeof label === 'string' && label.trim() ? label.trim() : app];
  }));
  return {id, name, applicationIds, createdAt, expiresAt, revokedAt, lastUsedAt, requestsPerSecond, revision, applicationNames: labels};
}

export type KeyFilter = '' | 'active' | 'expired' | 'revoked';
export type KeyQuery = {page: number; pageSize: number; search: string; status?: KeyFilter};
type KeyPage<T> = {items: T[]; total: number; page: number; pageSize: number};

async function readPage<T>(endpoint: string, query: KeyQuery, signal: AbortSignal) {
  const params = new URLSearchParams({page: String(query.page), pageSize: String(query.pageSize)});
  if (query.search) params.set('search', query.search);
  if (query.status) params.set('status', query.status);
  const {items, page, pageSize, total} = await settingsApi<KeyPage<T>>(endpoint + '?' + params, {signal});
  if (page !== query.page || pageSize !== query.pageSize || !Number.isSafeInteger(total) || total < 0 ||
    !Array.isArray(items) || items.length !== Math.min(pageSize, Math.max(0, total - (page - 1) * pageSize))) {
    throw new Error('未能确认分页结果。');
  }
  return {items, total, page, pageSize};
}

export async function listKeys(query: KeyQuery, signal: AbortSignal) {
  const result = await readPage<KeyView>(path, query, signal);
  const items = result.items.map(keyView);
  if (new Set(items.map(row => row.id)).size !== items.length) throw new Error('密钥列表存在重复项。');
  return {...result, items};
}

export async function keyOptions(query: KeyQuery, signal: AbortSignal) {
  const result = await readPage<AgentOption>(path + '/options', query, signal);
  const {items} = result;
  const counts = new Map<string, number>();
  const choices = items.map(({id, name}) => {
    if (!validId(id) || typeof name !== 'string') throw new Error('无法确认可授权的智能体。');
    const label = name.trim() || id;
    counts.set(label, (counts.get(label) ?? 0) + 1);
    return {id, name: label};
  });
  if (new Set(choices.map(item => item.id)).size !== choices.length) throw new Error('授权列表存在重复项。');
  return {...result, items: choices.map(item => counts.get(item.name) === 1 && result.total <= result.pageSize
    ? item : {...item, name: item.name + ' · ' + item.id})};
}

export async function createKey(requestKey: string, name: string, applicationIds: string[], expiresInDays: number, requestsPerSecond: number) {
  if (!validId(requestKey) || !name.trim() || name.length > 80 || !validGrants(applicationIds) || !expiries.includes(expiresInDays)
    || !validRate(requestsPerSecond)) {
    throw new Error('密钥参数无效。');
  }
  const result = await settingsApi<KeyView & {secret?: string}>(path, {
    method: 'POST', headers: {'Idempotency-Key': requestKey}, body: JSON.stringify({name, applicationIds, expiresInDays, requestsPerSecond}),
  });
  const saved = keyView(result);
  if (('secret' in result && (typeof result.secret !== 'string' || !result.secret.trim())) || saved.revokedAt || saved.name !== name ||
      (expiresInDays === 0) !== (saved.expiresAt === null) ||
      !saved.revision || saved.requestsPerSecond !== requestsPerSecond || saved.applicationIds.length !== applicationIds.length ||
      !applicationIds.every(id => saved.applicationIds.includes(id))) {
    throw new Error('未能确认创建结果。');
  }
  return {secret: result.secret, saved};
}

type KeyChanges = {name: string; applicationIds: string[]; expiresInDays?: number; requestsPerSecond: number};

export function canEditKey(item: KeyView) {
  return !!item.revision && item.revision < Number.MAX_SAFE_INTEGER;
}

export async function updateKey(requestKey: string, item: KeyView, changes: KeyChanges) {
  const {id, revision} = item;
  const {name, applicationIds, requestsPerSecond, expiresInDays} = changes;
  if (!validId(requestKey) || !validKeyId(id) || !canEditKey(item) || !revision || !Number.isSafeInteger(revision) || revision < 1 ||
      !name.trim() || name.length > 80 || !validGrants(applicationIds) || !validRate(requestsPerSecond) ||
      (item.revokedAt && (applicationIds.length !== item.applicationIds.length ||
        applicationIds.some((app, index) => app !== item.applicationIds[index]))) ||
      (expiresInDays === undefined ? keyStatus(item, Date.now()) === '已过期' : !expiries.includes(expiresInDays))) {
    throw new Error('密钥参数无效。');
  }
  const result = await settingsApi<KeyView>(path + '/' + id, {
    method: 'PUT', headers: {'Idempotency-Key': requestKey},
    body: JSON.stringify({revision, name, applicationIds, requestsPerSecond, expiresInDays}),
  });
  const saved = keyView(result);
  if ('secret' in result || 'secretHash' in result || saved.id !== id || saved.revokedAt !== item.revokedAt || saved.name !== name ||
      !saved.revision || saved.revision <= revision || saved.requestsPerSecond !== requestsPerSecond ||
      saved.applicationIds.length !== applicationIds.length || !applicationIds.every(app => saved.applicationIds.includes(app)) ||
      (expiresInDays === undefined ? saved.expiresAt !== item.expiresAt : (expiresInDays === 0) !== (saved.expiresAt === null))) {
    throw new Error('未能确认修改结果。');
  }
  return saved;
}

export async function deleteKeyRecord(id: string) {
  if (!validKeyId(id)) throw new Error('密钥标识无效。');
  const result = await settingsApi<{id: string; deleted: boolean}>(path + '/' + id + '/record', {method: 'DELETE'});
  if (id !== result.id || result.deleted !== true || 'secret' in result || 'secretHash' in result) {
    throw new Error('未能确认删除结果。');
  }
}

export async function updateKeyRate(requestKey: string, item: KeyView, requestsPerSecond: number) {
  const {id, revision} = item;
  if (!validId(requestKey) || !validKeyId(id) || !revision || !Number.isSafeInteger(revision) || revision < 1 || revision >= Number.MAX_SAFE_INTEGER || !validRate(requestsPerSecond) ||
    keyStatus(item, Date.now()) !== '有效') {
    throw new Error('密钥或请求上限无效。');
  }
  const result = await settingsApi<KeyView>(path + '/' + encodeURIComponent(id) + '/rate-limit', {
    method: 'PUT', headers: {'Idempotency-Key': requestKey},
    body: JSON.stringify({requestsPerSecond, revision}),
  });
  const saved = keyView(result);
  if ('secret' in result || saved.id !== id || saved.revokedAt || saved.requestsPerSecond !== requestsPerSecond ||
    !saved.revision || saved.revision <= revision) throw new Error('未能确认修改结果。');
  return saved;
}

export async function revokeKey(id: string) {
  if (!validKeyId(id)) throw new Error('密钥标识无效。');
  const result = keyView(await settingsApi<KeyView>(path + '/' + encodeURIComponent(id), {method: 'DELETE'}));
  if (id !== result.id || !result.revokedAt) throw new Error('未能确认撤销结果。');
  return result;
}

export type KeyOperation = 'create' | 'rate-limit' | 'update';

async function readPublicKey(url: string, signal: AbortSignal, id?: string) {
  const result = await settingsApi<KeyView>(url, {signal});
  if ('secret' in result || 'secretHash' in result || (id && result.id !== id) ||
      !result.revision || !result.requestsPerSecond) throw new Error('未能确认密钥信息。');
  return keyView(result);
}

export function readCurrentKey(id: string, signal: AbortSignal) {
  if (!validKeyId(id)) throw new Error('密钥标识无效。');
  return readPublicKey(path + '/' + id, signal, id);
}

export function readKeyReceipt(operation: KeyOperation, requestKey: string, signal: AbortSignal, id?: string) {
  if (!validId(requestKey)) throw new Error('请求标识无效。');
  return readPublicKey(path + '/requests/' + requestKey + '?operation=' + operation, signal, id);
}
