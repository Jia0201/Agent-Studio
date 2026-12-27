import type { SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import type { AgentDraftDefinition } from '../types';
import type { ExecutionDraft } from './execution';

type Overrides = Pick<ExecutionDraft, 'harnessCompaction' | 'adkCompaction' | 'piCompaction'>;
export type ContextScope = {
  runtime?: AgentRuntimeId;
  isolation?: SessionIsolationMode;
  memory?: boolean;
  contextWindow?: number;
  piWindow?: number;
  hasUnknownWindow?: boolean;
  multipleModels?: boolean;
};

export type ModelWindow = {id: string; contextWindow?: number; config?: {contextWindow?: number}};
export function modelWindows(ids: (string | null | undefined)[], models?: readonly ModelWindow[],
  defaultId?: string | null, leader = 0) {
  const windows = ids.map(id => {
    const model = models?.find(m => m.id === (id || defaultId));
    return model?.contextWindow ?? model?.config?.contextWindow;
  });
  // Shared overrides must fit every member. Each SDK session computes its own defaults.
  return {
    contextWindow: windows[Math.max(0, leader)],
    hasUnknownWindow: windows.some(n => n === undefined),
    multipleModels: windows.length > 1,
    piWindow: windows.length ? Math.min(...windows.map(n => n ?? 65536)) : undefined,
  };
}

export function existingContextScope(draft: AgentDraftDefinition, isolation?: SessionIsolationMode,
  models?: readonly ModelWindow[], defaultId?: string | null): ContextScope {
  return {
    runtime:draft.runtime, isolation,
    ...modelWindows(draft.members.map(m => m.deploymentId), models, defaultId,
      draft.members.findIndex(m => m.key === 'member_' + draft.execution?.leader)),
    memory:draft.members.some(m => !!m.memoryResourceIds?.length || (m.memoryWrite ?? 'off') !== 'off'),
  };
}

export function runtimeSettingError(value: ExecutionDraft, scope: ContextScope) {
  const independent = scope.runtime === 'pi' || scope.runtime === 'google-adk';
  const team = value.members.length > 0 || value.collaboration !== 'single';
  if (scope.isolation !== 'execution') {
    if (team && (independent || scope.isolation === 'required')) return '当前运行环境不支持多智能体协作，请切换到「仅执行时隔离」。';
    if (independent && (value.mode === 'plan' || value.maxTokens !== '' || value.timeoutSeconds !== ''))
      return '当前运行环境不支持此执行设置，请切换到「仅执行时隔离」。';
  }
  if (independent || scope.isolation === 'execution') {
    if (scope.memory || value.resources?.memory?.length) return '当前执行方式不支持外部记忆，请移除记忆绑定。';
    if (value.leader) return '当前执行方式仅支持主智能体作为团队负责人。';
    if (value.maxTokens !== '' && value.maxTokens > 0) return '当前执行方式不支持单独设置 Token 上限，请清空后保存。';
  }
  return nativeContextError(value, scope);
}

export function clearCompaction<T extends Overrides>(value: T) {
  const {harnessCompaction, adkCompaction, piCompaction, ...rest} = value;
  return rest;
}

export function hasCompaction(value?: Overrides) {
  return !!(value?.harnessCompaction || value?.adkCompaction || value?.piCompaction);
}

export function contextUnavailable(value: ExecutionDraft, {isolation, memory}: ContextScope) {
  if (!isolation) return '尚未确认运行环境，暂时无法调整压缩设置。';
  if (isolation !== 'execution') return '当前运行环境不支持自定义压缩设置。';
  if (memory || value.resources?.memory?.length) return '当前执行方式不支持外部记忆，请移除记忆绑定。';
  return '';
}

export function nativeContextError(value: ExecutionDraft, scope: ContextScope) {
  if (!hasCompaction(value)) return '';
  const {harnessCompaction: h, adkCompaction: a, piCompaction: p} = value;
  const runtime = scope.runtime ?? 'agentscope';
  if ((h && runtime !== 'agentscope') || (a && runtime !== 'google-adk') || (p && runtime !== 'pi'))
    return '压缩设置与执行底座不匹配，请清除旧设置。';
  const unavailable = contextUnavailable(value, scope);
  if (unavailable) return unavailable + '请恢复默认设置或调整执行配置。';
  const int = (n: number, min: number, max: number) => Number.isSafeInteger(n) && n >= min && n <= max;
  if (h && h.triggerMessages !== 0 && !int(h.triggerMessages, 21, 4096))
    return '触发消息数须为 21 到 4096 的整数，或填 0 关闭按消息数触发。';
  if (a && !int(a.compactionInterval, 1, 100)) return '压缩间隔须为 1 到 100 的整数。';
  if (a && !int(a.overlapSize, 0, a.compactionInterval - 1)) return '重叠轮数须为小于压缩间隔的非负整数。';
  const window = scope.piWindow ?? scope.contextWindow ?? 65536;
  if (p && (!int(p.reserveTokens, 0, window - 1) || !int(p.keepRecentTokens, 0, window - 1)
      || p.reserveTokens + p.keepRecentTokens >= window))
    return '预留和保留 Token 数须为非负整数，之和须小于 ' + window + '。';
  return '';
}

export function contextSummary(value: Overrides) {
  const {harnessCompaction: h, adkCompaction: a, piCompaction: p} = value;
  if ([h,a,p].some(settings => settings && Object.values(settings).some(n => !Number.isFinite(n)))) return '参数待补全';
  if (h) return h.triggerMessages === 0 ? '关闭按消息数触发' : '达到 ' + h.triggerMessages + ' 条消息时压缩';
  if (a) return '每 ' + a.compactionInterval + ' 轮压缩，重叠 ' + a.overlapSize + ' 轮';
  if (p) return '预留 ' + p.reserveTokens + ' Token，保留最近 ' + p.keepRecentTokens + ' Token';
  return '';
}
