import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Gauge, ListChecks, ShieldCheck } from 'lucide-react';
import { commitStudioLocation } from '@/router';
import { settingsApi } from './settingsApi';
import { defaultKeyRate } from './agentKeys';
import { ApiError, type Actor } from '@/shared/api/client';
import { sandboxScope } from './sandboxLabels';
import { ErrorMessage, StudioQueryError } from '@/shared/ui';
import { bindLabels, checkedPolicy, runtimeLabels, type AgentGatewayPolicy } from './agentGatewayPolicy';
import './agent-gateway-settings.css';

function GatewayRules({ data }: { data: AgentGatewayPolicy }) {
  const { modelEndpointAllowlistCount: count, modelEndpointOrigins: origins } = data;
  return <>
    <section aria-label="访问策略">
      <h3><ShieldCheck aria-hidden="true"/>访问策略</h3>
      <dl>
        <div><dt>监听范围</dt><dd>{bindLabels[data.bindScope]} · 端口 {data.port}</dd></div>
        <div><dt>沙箱范围</dt><dd>{sandboxScope[data.sessionIsolation]}</dd></div>
        <div><dt>控制接口</dt><dd>Bearer 令牌</dd></div>
        <div><dt>内部数据接口</dt><dd>内部令牌和命名空间</dd></div>
        <div><dt>已启用底座</dt><dd>{data.enabledRuntimes.map(id => runtimeLabels[id]).join('、')}</dd></div>
        <div><dt>受保护接口</dt><dd>拒绝带 Origin 或 Sec-Fetch-Mode 的请求</dd></div>
        <div className="agent-gateway-wide"><dt>免认证 GET 路径</dt>
          <dd>{data.publicGetPaths.map(path => <code key={path}>{path}</code>)}</dd>
        </div>
      </dl>
    </section>
    <section aria-label="白名单">
      <h3><ListChecks aria-hidden="true"/>白名单</h3>
      <dl>
        <div><dt>来源 IP 白名单</dt><dd>未启用</dd></div>
        <div><dt>模型端点豁免</dt><dd>{count} 条 · 完整地址精确匹配</dd></div>
        {count > 0 && <div className="agent-gateway-wide">
          <dt>豁免源站{origins.length === 100 && '（最多显示 100 个）'}</dt>
          <dd>{origins.length ? origins.map(origin => <code key={origin}>{origin}</code>) : '暂无可展示的源站'}</dd>
        </div>}
      </dl>
      <p>名单外的模型端点仅允许通过校验的公网 HTTPS 地址。</p>
    </section>
    <section aria-label="限流策略">
      <h3><Gauge aria-hidden="true"/>限流策略</h3>
      <p>外部接口按 API Key 限流，默认每秒 {defaultKeyRate} 次。
        <a href="/settings?tab=api-keys" onClick={event => {
          if (event.button || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
          event.preventDefault();
          commitStudioLocation('/settings?tab=api-keys');
        }}>管理 API Key</a>
      </p>
      <dl className="agent-gateway-limits">
        <div><dt>HTTP 并发线程上限</dt><dd>{data.httpMaxThreads}</dd></div>
        <div><dt>连接等待队列容量</dt><dd>{data.httpBacklog}</dd></div>
        <div><dt>受控会话 JSON 请求体上限</dt><dd>{data.scopedJsonMaxBytes === null ? '不适用' : data.scopedJsonMaxBytes / 1048576 + ' MiB'}</dd></div>
      </dl>
    </section>
  </>;
}

function gatewayError(error: unknown) {
  if (error instanceof ApiError) {
    if (error.status === 403) return '当前请求未获授权，请刷新后重试。';
    if (error.status === 404) return '当前平台尚未提供 Agent 网关策略查询接口。';
    if (error.code === 'AGENT_GATEWAY_UNAVAILABLE' || error.status === 503) return 'Agent 网关暂时不可用。';
  }
  return '未能确认 Agent 网关策略。';
}

export function AgentGatewaySettings({ workspaceId }: { workspaceId?: string }) {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const query = useQuery({
    queryKey: ['settings', 'agent-gateway', actor?.userId, workspaceId ?? actor?.workspaceId],
    queryFn: async ({ signal }) => checkedPolicy(await settingsApi<AgentGatewayPolicy>('/settings/agent-gateway', { signal })),
    retry: false, gcTime: 0, staleTime: 0,
  });
  const denied = query.error instanceof ApiError && query.error.code === 'PLATFORM_ADMIN_REQUIRED';
  const refresh = () => query.refetch();
  return <section className="agent-gateway-settings" aria-label="Agent 网关">
    <header>
      <h2>Agent 网关 <span className="studio-status">只读</span></h2>
    </header>
    {denied ? <ErrorMessage message="只有平台管理员可以查看 Agent 网关策略。"/> :
      query.error ? <StudioQueryError error={gatewayError(query.error)} retry={refresh} busy={query.isFetching}/> :
      !query.data || !query.isFetchedAfterMount ? <p role="status">正在读取 Agent 网关策略…</p> :
      <GatewayRules data={query.data}/>}
  </section>;
}
