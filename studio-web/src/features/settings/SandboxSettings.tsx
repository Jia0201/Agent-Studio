import { useQuery, useQueryClient } from '@tanstack/react-query';
import { readSandbox, type Sandbox } from './runtimePolicies';
import { Box, ShieldCheck } from 'lucide-react';
import { ApiError, type Actor } from '@/shared/api/client';
import { sandboxScope } from './sandboxLabels';
import { ErrorMessage, StudioQueryError } from '@/shared/ui';
import './sandbox-settings.css';

function SandboxRules({ data }: { data: Sandbox }) {
  const { configuredMode, gatewayMode, effectiveMode, scriptsEnabled, gatewayScripts, policies } = data;
  const mismatch = gatewayMode && gatewayMode !== configuredMode;
  const active = effectiveMode ? sandboxScope[effectiveMode] : mismatch ? '模式不一致'
    : gatewayMode ? '底座不可用' : '未获取';
  const scriptState = !scriptsEnabled ? '未启用' : !policies.length ? '当前工作空间未配置'
    : !effectiveMode || gatewayScripts === null ? '未获取' : gatewayScripts ? '已启用' : '网关未启用';
  return <>
    <section className="sandbox-mode" aria-label="隔离模式">
      {effectiveMode && effectiveMode !== 'off' ? <ShieldCheck aria-hidden="true"/> : <Box aria-hidden="true"/>}
      <div><span>沙箱范围</span><h3>{active}</h3></div>
      {!effectiveMode && <dl>
        <div><dt>平台配置</dt><dd>{sandboxScope[configuredMode]}</dd></div>
        <div><dt>网关模式</dt><dd>{gatewayMode ? sandboxScope[gatewayMode] : '未获取'}</dd></div>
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
    queryFn: ({ signal }) => readSandbox(signal),
    retry: false, gcTime: 0, staleTime: 0,
  });
  const denied = query.error instanceof ApiError && query.error.status === 403;
  return <section className="sandbox-settings" aria-label="Sandbox 沙箱">
    <header><h2>Sandbox 沙箱</h2>
    </header>
    {denied ? <ErrorMessage message="没有查看当前工作空间沙箱设置的权限。"/> :
      query.error ? <StudioQueryError error="未能获取沙箱配置。" retry={() => query.refetch()} busy={query.isFetching}/> :
      !query.data || !query.isFetchedAfterMount ? <p role="status">正在读取沙箱设置…</p> :
      <SandboxRules data={query.data}/>}
  </section>;
}
