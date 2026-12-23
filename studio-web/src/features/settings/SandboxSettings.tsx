import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import { Box, ShieldCheck } from 'lucide-react';
import { api, ApiError, type Actor } from '@/shared/api/client';
import { isolationDescriptions, isolationLabels } from '@/shared/api/runtimeApi';
import { ErrorMessage, RefreshButton, StudioQueryError } from '@/shared/ui';
import './sandbox-settings.css';

type Policy = { name: string; network: 'deny'; timeoutSeconds: number; maxOutputBytes: number };
type Sandbox = {
  configuredMode: SessionIsolationMode;
  gatewayMode: SessionIsolationMode | null;
  effectiveMode: SessionIsolationMode | null;
  scriptsEnabled: boolean;
  gatewayScripts: boolean | null;
  policies: Policy[];
};

function mode(value: unknown): value is SessionIsolationMode {
  return typeof value === 'string' && Object.hasOwn(isolationLabels, value);
}

function validRule(rule: Policy) {
  return rule && typeof rule.name === 'string' && rule.name.trim() && rule.name.length <= 120
    && rule.network === 'deny' && Number.isInteger(rule.timeoutSeconds) && rule.timeoutSeconds > 0
    && rule.timeoutSeconds <= 300 && Number.isInteger(rule.maxOutputBytes)
    && rule.maxOutputBytes >= 1024 && rule.maxOutputBytes <= 1048576;
}

function checked(value: Sandbox) {
  if (!value || !mode(value.configuredMode) || (value.gatewayMode !== null && !mode(value.gatewayMode))
      || (value.effectiveMode !== null && (value.effectiveMode !== value.configuredMode ||
          (value.effectiveMode !== 'off' && value.effectiveMode !== value.gatewayMode)))
      || typeof value.scriptsEnabled !== 'boolean'
      || (value.gatewayScripts !== null && typeof value.gatewayScripts !== 'boolean')
      || !Array.isArray(value.policies) || !value.policies.every(validRule)) {
    throw new Error('未能确认沙箱配置。');
  }
  return value;
}

function SandboxRules({ data }: { data: Sandbox }) {
  const { configuredMode, gatewayMode, effectiveMode, scriptsEnabled, gatewayScripts, policies } = data;
  const mismatch = gatewayMode && gatewayMode !== configuredMode;
  const active = effectiveMode ? isolationLabels[effectiveMode] : mismatch ? '模式不一致'
    : gatewayMode ? '底座不可用' : '未获取';
  const description = effectiveMode && isolationDescriptions[effectiveMode];
  const scriptState = !scriptsEnabled ? '未启用' : !policies.length ? '当前工作空间未配置'
    : !effectiveMode || gatewayScripts === null ? '未获取' : gatewayScripts ? '已启用' : '网关未启用';
  return <>
    <section className="sandbox-mode" aria-label="隔离模式">
      {effectiveMode && effectiveMode !== 'off' ? <ShieldCheck aria-hidden="true"/> : <Box aria-hidden="true"/>}
      <div><span>生效模式</span><h3>{active}</h3>{description && <p>{description}</p>}</div>
      {!effectiveMode && <dl>
        <div><dt>平台配置</dt><dd>{isolationLabels[configuredMode]}</dd></div>
        <div><dt>网关模式</dt><dd>{gatewayMode ? isolationLabels[gatewayMode] : '未获取'}</dd></div>
      </dl>}
    </section>
    <section className="sandbox-rules" aria-label="脚本执行规则">
      <header><h3>脚本执行规则</h3><span>{scriptState}</span></header>
      {policies.map((rule, index) => <article key={index}>
        <h4>{rule.name}</h4>
        <dl>
          <div><dt>网络访问</dt><dd>禁止联网</dd></div>
          <div><dt>执行超时</dt><dd>{rule.timeoutSeconds} 秒</dd></div>
          <div><dt>输出上限</dt><dd>{rule.maxOutputBytes % 1024 === 0
            ? rule.maxOutputBytes / 1024 + ' KiB' : rule.maxOutputBytes + ' 字节'}</dd></div>
        </dl>
      </article>)}
    </section>
  </>;
}

export function SandboxSettings({ workspaceId }: { workspaceId?: string }) {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const query = useQuery({
    queryKey: ['settings', 'sandbox', actor?.userId, workspaceId ?? actor?.workspaceId],
    queryFn: async ({ signal }) => checked(await api<Sandbox>('/settings/sandbox', { signal, cache: 'no-store' })),
    retry: false, gcTime: 0, staleTime: 0,
  });
  const denied = query.error instanceof ApiError && query.error.status === 403;
  return <section className="sandbox-settings" aria-label="Sandbox 沙箱">
    <header><h2>Sandbox 沙箱</h2>
      {!query.error && <RefreshButton busy={query.isFetching} onRefresh={() => query.refetch()}/>}
    </header>
    {denied ? <ErrorMessage message="没有查看当前工作空间沙箱设置的权限。"/> :
      query.error ? <StudioQueryError error="未能获取沙箱配置。" retry={() => query.refetch()} busy={query.isFetching}/> :
      !query.data || !query.isFetchedAfterMount ? <p role="status">正在读取沙箱设置…</p> :
      <SandboxRules data={query.data}/>}
  </section>;
}
