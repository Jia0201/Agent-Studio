import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Gauge, ListChecks, Search, ShieldCheck } from 'lucide-react';
import { api, ApiError, type Actor } from '@/shared/api/client';
import { Button, ErrorMessage, Input, RefreshButton, StudioQueryError } from '@/shared/ui';
import './mcp-gateway-settings.css';

type Endpoint = { endpoint: string; tools: string[] };
const bindScopes = { loopback: '仅本机', any: '所有网络接口', specific: '指定地址' };
type GatewayPolicy = {
  listener: {
    bindScope: keyof typeof bindScopes; port: number; maxThreads: number;
    maxConnections: number; connectionTimeoutMs: number;
  };
  rateLimit: { enabled: false };
  limits: { timeoutMs: number; maxResponseBytes: number; maxCatalogTools: number };
  access: {
    exactEndpointMatch: true; httpsOnlyWithLoopbackException: true; followRedirects: false;
    platformAuthentication: true; readOnlyApprovalRequired: true; scopedBindings: true;
  };
  endpoints: Endpoint[];
  approvedHttpToolCount: number;
};

// Only the public, redacted forms in mcp-gateway-policy.v1 may reach the directory.
const publicEndpoint = /^(?:https:\/\/(?:[a-zA-Z0-9.-]+|\[[0-9a-fA-F:]+\])|http:\/\/127\.0\.0\.1)(?::[0-9]{1,5})?(?:\/|\/mcp\/?|\/\*\*\*)?$/;
function validEndpoint(row: Endpoint) {
  return row && Object.keys(row).length === 2 && typeof row.endpoint === 'string' &&
    row.endpoint.length <= 2048 && publicEndpoint.test(row.endpoint) && URL.canParse(row.endpoint) &&
    Array.isArray(row.tools) && new Set(row.tools).size === row.tools.length &&
    row.tools.every(name => typeof name === 'string' && /^[A-Za-z_][A-Za-z0-9_.-]{0,79}$/.test(name));
}

const positive = (value: number, max = 2147483647) => Number.isInteger(value) && value > 0 && value <= max;
const duration = (ms: number) => ms % 1000 ? ms + ' 毫秒' : ms / 1000 + ' 秒';

function checked(data: GatewayPolicy) {
  const listener = data?.listener;
  const access = data?.access;
  const limits = data?.limits;
  if (!data || Object.keys(data).length !== 6 || data.rateLimit?.enabled !== false ||
      !listener || Object.keys(listener).length !== 5 || typeof listener.bindScope !== 'string' ||
      !Object.hasOwn(bindScopes, listener.bindScope) || !positive(listener.port, 65535) ||
      !positive(listener.maxThreads) || !positive(listener.maxConnections) || !positive(listener.connectionTimeoutMs) ||
      Object.keys(data.rateLimit).length !== 1 || !limits || Object.keys(limits).length !== 3 ||
      !Number.isInteger(limits.timeoutMs) || limits.timeoutMs < 1 || limits.timeoutMs > 30000 ||
      limits.maxResponseBytes !== 1048576 || limits.maxCatalogTools !== 128 ||
      !access || Object.keys(access).length !== 6 || access.exactEndpointMatch !== true ||
      access.httpsOnlyWithLoopbackException !== true || access.followRedirects !== false ||
      access.platformAuthentication !== true || access.readOnlyApprovalRequired !== true ||
      access.scopedBindings !== true || !Number.isInteger(data.approvedHttpToolCount) ||
      data.approvedHttpToolCount < 0 || data.approvedHttpToolCount > 2147483647 ||
      !Array.isArray(data.endpoints) || !data.endpoints.every(validEndpoint)) {
    throw new Error('未能确认 MCP 网关规则。');
  }
  return data;
}

function GatewayAllowlist({ endpoints, approvedHttpToolCount }: GatewayPolicy) {
  const [search, setSearch] = useState('');
  const keyword = search.trim().toLowerCase();
  const matches = (value: string) => value.toLowerCase().includes(keyword);
  const rows = endpoints.filter(row => matches(row.endpoint) || row.tools.some(matches));

  return <section className="gateway-allowlist" aria-label="白名单规则">
    <header>
      <h3><ListChecks aria-hidden="true"/>白名单规则
        <small aria-live="polite">{keyword ? rows.length + ' / ' : ''}{endpoints.length} 个端点</small>
      </h3>
      {endpoints.length > 0 && <label className="studio-search-field">
        <Search aria-hidden="true"/>
        <Input type="search" aria-label="搜索端点或工具" placeholder="搜索端点或工具…"
          value={search} onChange={event => setSearch(event.target.value)}/>
      </label>}
    </header>
    <div className="gateway-list">
      {!endpoints.length ? <p role="status">白名单中暂无端点</p> :
        !rows.length ? <p role="status">没有匹配的端点或工具
          <Button size="sm" onClick={() => setSearch('')}>清除搜索</Button>
        </p> :
        <table className="studio-table" aria-label="端点与只读工具">
          <thead><tr><th scope="col">允许访问的端点</th><th scope="col">已批准的只读工具</th></tr></thead>
          <tbody>{rows.map(({ endpoint, tools }, index) => <tr key={index}>
            <td><code>{endpoint}</code></td>
            <td>{tools.length ? <div className="gateway-tools">{tools.map(tool =>
              <code key={tool} className={keyword && matches(tool) ? 'is-match' : undefined}>{tool}</code>
            )}</div> : '暂无已批准的只读工具'}</td>
          </tr>)}</tbody>
        </table>}
      <footer>
        <span>HTTP 工具按配置摘要单独审批，已批准 <strong>{approvedHttpToolCount}</strong> 项。</span>
        {endpoints.some(row => row.endpoint.endsWith('/***')) && <span>/*** 表示路径已隐藏。</span>}
      </footer>
    </div>
  </section>;
}

function GatewayRules({ data }: { data: GatewayPolicy }) {
  const { port, bindScope, maxThreads, maxConnections, connectionTimeoutMs } = data.listener;
  const { timeoutMs, maxCatalogTools, maxResponseBytes } = data.limits;
  return <>
    <section className="gateway-rule" aria-label="限流规则">
      <h3><Gauge aria-hidden="true"/>限流规则</h3>
      <p>当前未启用按时间窗口的请求频率限制。HTTP 工具的超时时间由各工具单独设置。</p>
      <dl className="gateway-limits">
        <div><dt>HTTP 工作线程上限</dt><dd>{maxThreads} 个</dd></div>
        <div><dt>同时连接上限</dt><dd>{maxConnections} 个</dd></div>
        <div><dt>入站连接超时</dt><dd>{duration(connectionTimeoutMs)}</dd></div>
        <div><dt>远程 MCP 请求超时</dt><dd>{duration(timeoutMs)}</dd></div>
        <div><dt>单次响应上限</dt><dd>{maxResponseBytes / 1024 / 1024} MiB</dd></div>
        <div><dt>远程 MCP 目录工具上限</dt><dd>{maxCatalogTools} 个</dd></div>
      </dl>
    </section>
    <section className="gateway-rule" aria-label="访问规则">
      <h3><ShieldCheck aria-hidden="true"/>访问规则</h3>
      <dl className="gateway-access">
        <div><dt>监听范围</dt><dd>{bindScopes[bindScope]} · 端口 {port}</dd></div>
        <div><dt>管理权限</dt><dd>仅平台管理员可查看规则。内部管理请求须通过平台服务认证。</dd></div>
        <div><dt>调用范围</dt><dd>Agent 调用匹配租户、工作空间、应用与固定版本。调试调用使用独立授权。</dd></div>
        <div><dt>传输安全</dt><dd>仅允许 HTTPS，指定回环地址可使用 HTTP。禁止跟随重定向。</dd></div>
        <div><dt>端点匹配</dt><dd>远程 MCP 须精确匹配白名单。HTTP 工具也可按源匹配协议、主机和端口。</dd></div>
        <div><dt>工具授权</dt><dd>只允许调用经网关独立批准的只读工具。</dd></div>
      </dl>
    </section>
    <GatewayAllowlist {...data}/>
  </>;
}

function gatewayError(error: unknown) {
  if (error instanceof ApiError) {
    if (error.status === 403) return '当前请求未获授权，请刷新后重试。';
    if ([404, 405, 501].includes(error.status) || error.code === 'API_NOT_MIGRATED')
      return '当前平台尚未提供 MCP 网关规则查询接口。平台和 MCP 网关更新后，可在此查看生效的规则。';
    if (error.code === 'MCP_GATEWAY_UNAVAILABLE' || error.status === 503)
      return 'MCP 网关暂时不可用，请稍后重新加载。';
  }
  return '未能确认 MCP 网关规则。请检查平台和 MCP 网关是否都已提供规则查询接口。';
}

export function McpGatewaySettings({ workspaceId }: { workspaceId?: string }) {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const query = useQuery({
    queryKey: ['settings', 'mcp-gateway', actor?.userId, workspaceId ?? actor?.workspaceId],
    queryFn: async ({ signal }) => checked(await api<GatewayPolicy>('/studio/mcp-gateway/policy', { signal, cache: 'no-store' })),
    retry: false, gcTime: 0, staleTime: 0,
  });
  const denied = query.error instanceof ApiError && query.error.code === 'PLATFORM_ADMIN_REQUIRED';
  const refresh = () => query.refetch();
  return <section className="mcp-gateway-settings" aria-label="MCP 网关">
    <header>
      <h2>MCP 网关 <span className="studio-status">只读</span></h2>
      {!query.error && <RefreshButton busy={query.isFetching} onRefresh={refresh}/>}
    </header>
    {denied ? <ErrorMessage message="只有平台管理员可以查看 MCP 网关规则。"/> :
      query.error ? <StudioQueryError error={gatewayError(query.error)} retry={refresh} busy={query.isFetching}/> :
      !query.data || !query.isFetchedAfterMount ? <p role="status">正在读取 MCP 网关规则…</p> :
      <GatewayRules data={query.data}/>}
  </section>;
}
