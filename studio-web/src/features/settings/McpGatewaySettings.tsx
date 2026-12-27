import { useRef, useState, type ReactNode } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Gauge, ListChecks, Search, ShieldCheck } from 'lucide-react';
import { settingsApi } from './settingsApi';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import { ApiError, type Actor } from '@/shared/api/client';
import { Button, ErrorMessage, Input, StudioQueryError } from '@/shared/ui';
import './mcp-gateway-settings.css';

type Endpoint = { endpoint: string; tools: string[] };
const bindScopes = { loopback: '仅本机', any: '所有网络接口', specific: '指定地址' };
type RateLimit = { enabled: boolean; revision: number; requestsPerSecond: number };
type GatewayPolicy = {
  listener: {
    bindScope: keyof typeof bindScopes; port: number; maxThreads: number;
    maxConnections: number; connectionTimeoutMs: number;
  };
  rateLimit: RateLimit | { enabled: false };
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

function validLimit(value: GatewayPolicy['rateLimit']): value is RateLimit {
  return !!value && 'revision' in value && Object.keys(value).length === 3 &&
    Number.isInteger(value.revision) && value.revision >= 0 && value.revision <= 2147483647 &&
    Number.isInteger(value.requestsPerSecond) && value.requestsPerSecond >= 0 && value.requestsPerSecond <= 1000000 &&
    value.enabled === (value.requestsPerSecond > 0);
}

function checked(data: GatewayPolicy) {
  const listener = data?.listener;
  const access = data?.access;
  const limits = data?.limits;
  const legacy = data?.rateLimit?.enabled === false && Object.keys(data.rateLimit).length === 1;
  if (!data || Object.keys(data).length !== 6 || (!legacy && !validLimit(data.rateLimit)) ||
      !listener || Object.keys(listener).length !== 5 || typeof listener.bindScope !== 'string' ||
      !Object.hasOwn(bindScopes, listener.bindScope) || !positive(listener.port, 65535) ||
      !positive(listener.maxThreads) || !positive(listener.maxConnections) || !positive(listener.connectionTimeoutMs) ||
      !limits || Object.keys(limits).length !== 3 ||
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

function GatewayRules({ data, children }: { data: GatewayPolicy; children: ReactNode }) {
  const { port, bindScope, maxThreads, maxConnections, connectionTimeoutMs } = data.listener;
  const { timeoutMs, maxCatalogTools, maxResponseBytes } = data.limits;
  return <>
    <section className="gateway-rule" aria-label="限流规则">
      <h3><Gauge aria-hidden="true"/>限流规则</h3>
      {children}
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
        <div><dt>管理权限</dt><dd>平台管理员 · 平台服务认证</dd></div>
        <div><dt>调用范围</dt><dd>按租户、空间、应用和版本授权，调试单独授权。</dd></div>
        <div><dt>传输安全</dt><dd>HTTPS，指定本机地址可用 HTTP。禁止跟随重定向。</dd></div>
        <div><dt>端点匹配</dt><dd>MCP 精确匹配地址，HTTP 工具可按源匹配。</dd></div>
        <div><dt>工具授权</dt><dd>仅限网关已批准的只读工具</dd></div>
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

async function saveLimit(change: Pick<RateLimit, 'revision' | 'requestsPerSecond'>) {
  const result = await settingsApi<RateLimit>('/studio/mcp-gateway/rate-limit', {
    method: 'PUT', body: JSON.stringify(change),
  });
  if (!validLimit(result) || result.revision !== change.revision + 1 ||
      result.requestsPerSecond !== change.requestsPerSecond) throw new Error('未能确认保存结果。');
  return result;
}

export function McpGatewaySettings({ workspaceId }: { workspaceId?: string }) {
  const client = useQueryClient();
  const actor = client.getQueryData<Actor>(['actor']);
  const queryKey = ['settings', 'mcp-gateway', actor?.userId, workspaceId ?? actor?.workspaceId];
  const [draft, setDraft] = useState<{ revision: number; value: string }>();
  const inFlight = useRef(false);
  const save = useMutation({ mutationFn: saveLimit, retry: false, gcTime: 0 });
  const revoked = save.error instanceof ApiError && [401, 403].includes(save.error.status);
  const query = useQuery({
    queryKey, enabled: !revoked,
    queryFn: async ({ signal }) => checked(await settingsApi<GatewayPolicy>('/studio/mcp-gateway/policy', { signal })),
    retry: false, gcTime: 0, staleTime: 0,
    // Recheck an old read-only policy when returning after a gateway upgrade.
    refetchOnWindowFocus: ({state}) => !!state.data && !validLimit(state.data.rateLimit),
    refetchOnReconnect: ({state}) => !!state.data && !validLimit(state.data.rateLimit),
  });
  const denied = revoked || (query.error instanceof ApiError && query.error.code === 'PLATFORM_ADMIN_REQUIRED');
  const rate = query.data && validLimit(query.data.rateLimit) ? query.data.rateLimit : undefined;
  const value = draft?.value ?? String(rate?.requestsPerSecond ?? 0);
  const valid = /^\d+$/.test(value) && Number(value) <= 1000000;
  const dirty = !!rate && (!valid || Number(value) !== rate.requestsPerSecond);
  const conflict = save.error instanceof ApiError && save.error.status === 409;
  const busy = query.isFetching || save.isPending;
  const guard = useNavigationGuard(dirty && !denied);
  const refresh = async () => {
    const latest = await query.refetch();
    if (latest.isSuccess) {
      setDraft(undefined);
      save.reset();
    }
  };

  function submit() {
    if (!rate || !valid || !dirty || busy || inFlight.current || save.isError) return;
    inFlight.current = true;
    save.mutate({ revision: draft?.revision ?? rate.revision, requestsPerSecond: Number(value) }, {
      onSuccess(result) {
        client.setQueryData<GatewayPolicy>(queryKey, old => old && { ...old, rateLimit: result });
        setDraft(undefined);
      },
      onSettled() { inFlight.current = false; },
    });
  }
  return <section className="mcp-gateway-settings" aria-label="MCP 网关">
    <header>
      <h2>MCP 网关{query.data && !denied && !rate && <span className="studio-status">只读</span>}</h2>
    </header>
    {denied ? <ErrorMessage message="只有平台管理员可以查看 MCP 网关规则。"/> :
      query.error ? <StudioQueryError error={gatewayError(query.error)} retry={refresh} busy={query.isFetching}/> :
      !query.data || !query.isFetchedAfterMount ? <p role="status">正在读取 MCP 网关规则…</p> :
      <GatewayRules data={query.data}>
        {rate ? <form className="mcp-limit-form" aria-label="MCP 限流策略" onSubmit={event => {
          event.preventDefault();
          submit();
        }}>
          <label htmlFor="mcp-rps">每秒请求上限</label>
          <div>
            <Input id="mcp-rps" inputMode="numeric" value={value} disabled={busy || save.isError}
              aria-invalid={!valid} aria-describedby="mcp-rps-hint" onChange={event => {
                save.reset();
                setDraft({ revision: rate.revision, value: event.target.value });
              }}/>
            <span>次 / 秒</span>
            <Button type="submit" variant="default" disabled={busy || !valid || !dirty || save.isError}>
              {save.isPending ? '保存中…' : '保存策略'}
            </Button>
            {save.isError ? <Button type="button" disabled={busy} onClick={refresh}>核对策略</Button> :
              dirty ? <Button type="button" disabled={busy} onClick={() => setDraft(undefined)}>撤销修改</Button> :
              save.isSuccess && <span role="status">策略已保存</span>}
          </div>
          <small id="mcp-rps-hint" role={valid ? undefined : 'alert'}>
            {valid ? '所有空间的 MCP 工具调用和调试共用上限，按自然秒计数。填 0 不限流。' : '请输入 0 至 1000000 的整数。'}
          </small>
          {save.isError && <ErrorMessage message={conflict ? '策略已被更新，请核对最新值。' : '未能确认保存结果，请核对当前策略。'}/>}
        </form> : <p>请求频率限制未启用。升级网关和平台后可设置每秒请求上限。</p>}
      </GatewayRules>}
    {guard}
  </section>;
}
