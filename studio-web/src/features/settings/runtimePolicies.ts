import type { SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import { sandboxScope } from './sandboxLabels';
import { settingsApi } from './settingsApi';

const endpoint = '/settings/hooks/context-compaction';
export const runtimes = { agentscope: 'AgentScope', pi: 'Pi', 'google-adk': 'Google ADK' } satisfies Record<AgentRuntimeId, string>;
export const statuses = { running: '进行中', succeeded: '成功', failed: '失败', cancelled: '已取消' };

export type Trigger = {
  id: string;
  sessionId: string;
  runId: string;
  runtime: AgentRuntimeId;
  status: keyof typeof statuses;
  triggeredAt: string;
  finishedAt: string | null;
};
type Update = { enabled: boolean; revision: number };
type Settings = Update & { records: Trigger[] };

function timestamp(value: unknown) {
  return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value)
    && Number.isFinite(Date.parse(value));
}

function validTrigger(record: Trigger) {
  return record && Object.keys(record).length === 7 &&
    [record.id, record.sessionId, record.runId].every(id => typeof id === 'string' && /^[a-zA-Z0-9_-]{1,128}$/.test(id)) &&
    typeof record.runtime === 'string' && Object.hasOwn(runtimes, record.runtime) &&
    typeof record.status === 'string' && Object.hasOwn(statuses, record.status) &&
    timestamp(record.triggeredAt) && (record.status === 'running' ? record.finishedAt === null : timestamp(record.finishedAt));
}

function checkedCompaction(data: Settings) {
  if (!data || Object.keys(data).length !== 3 || typeof data.enabled !== 'boolean' ||
      !Number.isSafeInteger(data.revision) || data.revision < 0 ||
      !Array.isArray(data.records) || data.records.length > 50 || !data.records.every(validTrigger)) {
    throw new Error('无法确认对话压缩设置和触发记录，请重新加载。');
  }
  return data;
}

export async function readCompaction(signal: AbortSignal) {
  return checkedCompaction(await settingsApi<Settings>(endpoint, {signal}));
}

export async function saveCompaction(body: Update) {
  const result = checkedCompaction(await settingsApi<Settings>(endpoint, {method: 'PUT', body: JSON.stringify(body)}));
  if (result.enabled !== body.enabled || result.revision !== body.revision + 1) {
    throw new Error('无法确认对话压缩的修改结果。');
  }
  return result;
}

type Policy = { name: string; network: 'deny'; timeoutSeconds: number; maxOutputBytes: number };
export type Sandbox = {
  configuredMode: SessionIsolationMode;
  gatewayMode: SessionIsolationMode | null;
  effectiveMode: SessionIsolationMode | null;
  scriptsEnabled: boolean;
  gatewayScripts: boolean | null;
  policies: Policy[];
};

function mode(value: unknown): value is SessionIsolationMode {
  return typeof value === 'string' && Object.hasOwn(sandboxScope, value);
}

function validRule(rule: Policy) {
  return rule && typeof rule.name === 'string' && rule.name.trim() && rule.name.length <= 120
    && rule.network === 'deny' && Number.isInteger(rule.timeoutSeconds) && rule.timeoutSeconds > 0
    && rule.timeoutSeconds <= 300 && Number.isInteger(rule.maxOutputBytes)
    && rule.maxOutputBytes >= 1024 && rule.maxOutputBytes <= 1048576;
}

function checkedSandbox(value: Sandbox) {
  if (!value || !mode(value.configuredMode) || (value.gatewayMode !== null && !mode(value.gatewayMode))
      || (value.effectiveMode !== null && (value.effectiveMode !== value.configuredMode ||
          (value.effectiveMode !== 'off' && value.effectiveMode !== value.gatewayMode)))
      || typeof value.scriptsEnabled !== 'boolean'
      || (value.gatewayScripts !== null && typeof value.gatewayScripts !== 'boolean')
      || !Array.isArray(value.policies) || !value.policies.every(validRule)) {
    throw new Error('未能确认沙箱配置。');
  }
  const {configuredMode, gatewayMode, effectiveMode, scriptsEnabled, gatewayScripts, policies} = value;
  return {configuredMode, gatewayMode, effectiveMode, scriptsEnabled, gatewayScripts,
    policies: policies.map(({name, network, timeoutSeconds, maxOutputBytes}) =>
      ({name, network, timeoutSeconds, maxOutputBytes}))};
}

export async function readSandbox(signal: AbortSignal) {
  return checkedSandbox(await settingsApi<Sandbox>('/settings/sandbox', {signal}));
}
