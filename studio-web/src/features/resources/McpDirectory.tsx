import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowRight, Globe, Grid2X2, List, PlugZap, Plus, Search, Trash2 } from 'lucide-react';
import type { McpWorkspaceSummary } from '@agent-studio/contracts/mcp/workspace';
import { ApiError, formatDate } from '@/shared/api/client';
import { ActionStatus, Button, Input, NameText, Select, StudioQueryError, Tooltip } from '@/shared/ui';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { CardCreatedTime } from '@/shared/ui/CardCreatedTime';
import { BatchTransfer } from '@/shared/ui/BatchTransfer';
import { clientUuid } from '@/shared/lib/uuid';
import { mcpQuery } from './api/directoryQueries';
import * as service from './api/mcpApi';
import { parseMcpTemplate } from './lib/mcpTransfer';
import type { useResourceLocation } from './lib/useResourceLocation';
import { McpDeleteDialog } from './McpDeleteDialog';
import { mcpConnectionLabel } from './McpWorkspaceView';

const sources = { all: '全部', remote_mcp: '已有 MCP', http: 'HTTP API 封装' };
const statuses = { draft: '草稿', published: '已发布', modified: '有未发布修改' };
const views = [
  { value: 'cards', label: '卡片', Icon: Grid2X2 },
  { value: 'list', label: '列表', Icon: List },
] as const;
type View = typeof views[number]['value'];
type DirectoryProps = { route: ReturnType<typeof useResourceLocation> };
type ItemProps = { item: McpWorkspaceSummary };

function SourceIcon({ item }: ItemProps) {
  return (
    <span className="studio-application-icon" data-source={item.sourceType} aria-hidden="true">
      {item.sourceType === 'http' ? <Globe /> : <PlugZap />}
    </span>
  );
}

function McpEmptyLink() {
  return (
    <svg viewBox="0 0 84 44" className="mcp-empty-link" aria-hidden="true" fill="none">
      <rect x="1" y="2" width="30" height="30" rx="9" fill="#f1f2f4" />
      <rect x="53" y="12" width="30" height="30" rx="9" fill="currentColor" />
      <Globe x="7" y="8" width="18" height="18" />
      <PlugZap x="59" y="18" width="18" height="18" color="white" />
      <path d="M27 17h7q8 0 8 8v1q0 8 8 8h4" pathLength="1" strokeDasharray="1"
        stroke="#969ba3" strokeWidth="1.6" strokeLinecap="round" />
    </svg>
  );
}

function Status({ item }: ItemProps) {
  const tone = { published: 'succeeded', modified: 'unknown', draft: 'default' }[item.status];
  return <span className={'studio-status studio-status--' + tone}>{statuses[item.status]}</span>;
}

function Connection({ item: { connection }, compact }: ItemProps & { compact?: boolean }) {
  const state = connection?.status ?? 'not_checked';
  return (
    <span className="mcp-check" title={compact && connection?.observedAt ? formatDate(connection.observedAt) : undefined}>
      <span data-state={connection?.outdated ? 'outdated' : state}>
        {mcpConnectionLabel[state]}{connection?.outdated && ' · 对应旧配置'}
      </span>
      {!compact && connection?.observedAt && (
        <time dateTime={connection.observedAt}>{formatDate(connection.observedAt)}</time>
      )}
    </span>
  );
}

type Actions = { open: (id: string) => void; remove?: (item: McpWorkspaceSummary) => void };

function McpActions({ item, open, remove, card }: ItemProps & Actions & { card?: boolean }) {
  return (
    <>
      {remove && (
        <button type="button" className="studio-card-icon-btn studio-card-icon-btn--danger"
          onClick={() => remove(item)} aria-label={'删除 MCP · ' + item.name} title="删除 MCP">
          <Trash2 aria-hidden="true" />
        </button>
      )}
      <Button variant="ghost" className={card ? 'studio-card-open-btn' : undefined}
        size={card ? 'default' : 'sm'} onClick={() => open(item.id)}>
        查看详情<ArrowRight aria-hidden="true" />
      </Button>
    </>
  );
}

function McpCard({ item, open, remove }: ItemProps & Actions) {
  return (
    <article className="studio-app-card">
      <button type="button" className="mcp-card-body" onClick={() => open(item.id)} aria-label={item.name}>
        <span className="studio-card-heading">
          <span className="studio-card-identity">
            <SourceIcon item={item} />
            <span className="studio-card-title-wrap">
              <strong title={item.name}><NameText name={item.name} focusable={false} /></strong>
              <span className="studio-card-sub">
                <Status item={item} />
                {sources[item.sourceType]}
              </span>
            </span>
          </span>
          {item.publishedVersion && <span className="mcp-version">v{item.publishedVersion}</span>}
        </span>
        <span className="mcp-observation"><Connection item={item} compact /></span>
      </button>
      <footer className="directory-card-footer directory-card-footer--timed">
        <CardCreatedTime value={item.createdAt} />
        <McpActions item={item} open={open} remove={remove} card />
      </footer>
    </article>
  );
}

function McpTable({ items, open, remove }: { items: McpWorkspaceSummary[] } & Actions) {
  return (
    <div className="studio-table-scroll">
      <table className="studio-table" aria-label="MCP 列表">
        <thead><tr>
          <th>名称</th><th>来源</th><th>启用工具数</th><th>版本</th>
          <th>配置状态</th><th>最近检测</th><th>操作</th>
        </tr></thead>
        <tbody>
          {items.map(item => (
            <tr key={item.id}>
              <td>
                <button type="button" className="mcp-table-name" onClick={() => open(item.id)} title={item.name}>
                  <SourceIcon item={item} />
                  <NameText name={item.name} focusable={false} />
                </button>
              </td>
              <td>{sources[item.sourceType]}</td>
              <td>{item.toolsEnabled}</td>
              <td>{item.publishedVersion ? 'v' + item.publishedVersion : '尚未发布'}</td>
              <td><Status item={item} /></td>
              <td><Connection item={item} /></td>
              <td><div className="mcp-row-actions"><McpActions item={item} open={open} remove={remove} /></div></td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export function McpDirectory({ route }: DirectoryProps) {
  const client = useQueryClient();
  const { page, pageSize, query, change } = route;
  const source = query.get('sourceType') || 'all';
  const status = query.get('status') || 'all';
  const [search, setSearch] = useState(route.search);
  const [deleting, setDeleting] = useState<McpWorkspaceSummary>();
  const [view, setView] = useState<View>(() => {
    try { return localStorage.getItem('studio:mcp-view') === 'list' ? 'list' : 'cards'; }
    catch { return 'cards'; }
  });
  useEffect(() => setSearch(route.search), [route.search]);
  useEffect(() => {
    if (search === route.search) return;
    const timer = setTimeout(() => change({ search, page: null }, true), 300);
    return () => clearTimeout(timer);
  }, [search, route.search]);

  const list = useQuery({
    ...mcpQuery(client, route.search, source, status, page, pageSize),
    enabled: !route.id,
  });
  const items = list.data?.items ?? [];
  const filtered = !!route.search || source !== 'all' || status !== 'all';
  const open = (resource: string) => change({ resource });
  const remove = list.data?.capabilities.edit ? setDeleting : undefined;
  function refreshDirectory() {
    return client.invalidateQueries({ queryKey: ['mcp-workspaces'] });
  }
  function deleted(id: string) {
    setDeleting(undefined);
    for (const key of ['mcp-workspace', 'mcp-workspace-tests', 'mcp-workspace-versions'])
      client.removeQueries({ queryKey: [key, id] });
    void client.invalidateQueries({ queryKey: ['agent-resources'] });
    if (page > 1 && items.length === 1) change({ page: String(page - 1) }, true);
    void refreshDirectory();
  }
  function clearFilters() {
    setSearch('');
    change({ search: null, sourceType: null, status: null, page: null });
  }
  function switchView(mode: View) {
    setView(mode);
    try { localStorage.setItem('studio:mcp-view', mode); }
    catch { /* The view still works with storage disabled. */ }
  }

  return (
    <section className="studio-directory mcp-directory" aria-label="MCP管理" aria-busy={list.isFetching}>
      <div className="studio-content-toolbar">
        <label className="studio-search-field">
          <Search aria-hidden="true" />
          <Input type="search" aria-label="搜索 MCP" placeholder="搜索 MCP 名称"
            value={search} onChange={event => setSearch(event.target.value)} />
        </label>
        <Select aria-label="MCP 配置状态" value={status}
          onValueChange={value => change({ status: value === 'all' ? null : value, search, page: null })}>
          <option value="all">全部状态</option>
          {Object.entries(statuses).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </Select>
        <div className="segment mcp-sources" role="group" aria-label="MCP 来源">
          {Object.entries(sources).map(([value, label]) => (
            <button key={value} type="button" aria-pressed={source === value}
              className={source === value ? 'active' : ''}
              onClick={() => change({ sourceType: value === 'all' ? null : value, search, page: null })}>
              {label}
            </button>
          ))}
        </div>
        <ActionStatus active={list.isFetching && !list.isPending} label="正在更新…" />
        <div className="mcp-actions">
          <div className="segment mcp-views" role="group" aria-label="显示方式">
            {views.map(({ value, label, Icon }) => (
              <Tooltip key={value} content={label}>
                <button type="button" aria-label={'MCP' + label + '视图'} aria-pressed={view === value}
                  className={view === value ? 'active' : ''} onClick={() => switchView(value)}>
                  <Icon aria-hidden="true" />
                </button>
              </Tooltip>
            ))}
          </div>
          <BatchTransfer kind="mcp" label="MCP" items={items} page={page} pageSize={pageSize} total={list.data?.total}
            loadPage={(next, size, signal) => service.listMcp(route.search, source, status, next, size, signal).then(data => data.items)}
            exportItem={(item, signal) => service.exportMcp(item.id, signal)}
            parseItem={list.data?.capabilities.create ? parseMcpTemplate : undefined}
            importItem={draft => service.saveMcp('', draft, '0', clientUuid())}
            importHint="访问凭据需重新绑定。"
            onImported={refreshDirectory} />
          <Button variant="default" disabled={!list.data?.capabilities.create} onClick={() => open('new')}>
            <Plus aria-hidden="true" />新建 MCP
          </Button>
        </div>
      </div>
      <div className="studio-directory-scroll" key={JSON.stringify([page, pageSize, route.search, source, status, view])}>
        {list.isPending ? (
          <div className="studio-skeleton-grid mcp-grid" role="status" aria-label="正在读取 MCP">
            {[1, 2, 3, 4].map(n => <div key={n} />)}
          </div>
        ) : list.error instanceof ApiError && list.error.status === 403 ? (
          <div className="studio-empty-inline" role="alert">
            <h2>无权查看 MCP</h2>
            {list.error.code === 'WORKSPACE_FORBIDDEN' && <p>请切换到有访问权限的工作空间。</p>}
          </div>
        ) : list.isError ? (
          <StudioQueryError error={list.error} retry={() => list.refetch()} busy={list.isFetching} />
        ) : !items.length ? (
          <div className="studio-empty-inline">
            {!filtered && <McpEmptyLink />}
            <h2>{filtered ? '没有符合条件的 MCP' : '暂无 MCP'}</h2>
            {filtered ? <Button onClick={clearFilters}>清除筛选</Button> : list.data.capabilities.create && (
              <p>点击「新建 MCP」接入已有 MCP 服务，或将 HTTP API 封装为工具。</p>
            )}
          </div>
        ) : view === 'list' ? (
          <McpTable items={items} open={open} remove={remove} />
        ) : (
          <div className="studio-app-grid mcp-grid">
            {items.map(item => <McpCard key={item.id} item={item} open={open} remove={remove} />)}
          </div>
        )}
      </div>
      {list.isSuccess && (
        <DirectoryPagination label="MCP" total={list.data.total} page={page} pageSize={pageSize}
          onPage={n => change({ page: String(n) })}
          onPageSize={n => change({ pageSize: String(n), page: null })} />
      )}
      {deleting && <McpDeleteDialog item={deleting} close={() => setDeleting(undefined)}
        onDeleted={() => deleted(deleting.id)} />}
    </section>
  );
}
