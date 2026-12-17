import type { SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import { needsManagedService } from '../lib/sessionRunner';
import type { AgentDraftDefinition } from '../types';
import type { ExecutionDraft } from './execution';

type Overrides = Pick<ExecutionDraft, 'harnessCompaction' | 'adkCompaction' | 'piCompaction'>;
export type ContextScope = {
  runtime?: AgentRuntimeId;
  isolation?: SessionIsolationMode;
  managed?: boolean;
  memory?: boolean;
};

export function existingContextScope(draft: AgentDraftDefinition, isolation?: SessionIsolationMode): ContextScope {
  return {
    runtime:draft.runtime, isolation, managed:needsManagedService(draft),
    memory:draft.members.some(m => !!m.memoryResourceIds?.length || (m.memoryWrite ?? 'off') !== 'off'),
  };
}

export function contextConstraint(v?: ExecutionDraft, memory = false) {
  if (v && (v.members.length || v.collaboration !== 'single')) return '多智能体协作';
  if (memory || v?.resources?.memory?.length) return '外部记忆';
  if (v && (v.mode === 'plan' || typeof v.maxTokens === 'number' || typeof v.timeoutSeconds === 'number'))
    return '当前执行设置';
  return '';
}

export function runtimeSettingError(value: ExecutionDraft, scope: ContextScope) {
  if (scope.runtime && scope.runtime !== 'agentscope') {
    const unavailable = contextConstraint(value, scope.memory);
    if (unavailable) return (scope.runtime === 'pi' ? 'Pi' : 'Google ADK') + ' 不支持' + unavailable + '，请调整配置或选择 AgentScope。';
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

export function contextUnavailable(value: ExecutionDraft, {runtime = 'agentscope', isolation, managed}: ContextScope) {
  if (!isolation) return '尚未确认运行环境，暂时无法调整压缩设置。';
  if (isolation !== 'execution') return '当前运行环境不支持自定义压缩设置。';
  if (runtime === 'agentscope' && (managed || value.mode === 'plan' || value.collaboration === 'teams'
    || typeof value.timeoutSeconds === 'number' || typeof value.maxTokens === 'number'
    || value.resources?.memory?.length)) {
    return '此配置由 AgentScope 原生服务管理上下文，无法使用 Harness 的压缩设置。';
  }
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
  if (p && (!int(p.reserveTokens, 0, 65535) || !int(p.keepRecentTokens, 0, 65535)))
    return '预留和保留 Token 数须为 0 到 65535 的整数。';
  if (p && p.reserveTokens + p.keepRecentTokens >= 65536) return '预留和保留 Token 数之和须小于 65536。';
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
