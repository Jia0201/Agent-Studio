import { Database, Plug, ScrollText, Search } from 'lucide-react';
import type { AgentResourceItem, DataState } from '@/features/agents/types';
import { AgentDataState, AgentSkeleton } from './AgentState';

const resourceLabels = { context: '上下文', memory: '记忆', skill: 'Skills', mcp: 'MCP' } as const;

export function AgentResourceWorkspace({ kind, state, items, query, selectedId, onQueryChange, onSelect, inspector, actions, errorState }: {
  kind: AgentResourceItem['kind'];
  state: DataState;
  items: AgentResourceItem[];
  query: string;
  selectedId?: string;
  onQueryChange: (value: string) => void;
  onSelect: (id: string) => void;
  inspector?: React.ReactNode;
  actions?: React.ReactNode;
  errorState?: React.ReactNode;
}) {
  const Icon = kind === 'memory' ? Database : kind === 'mcp' ? Plug : ScrollText;
  return <div className="as-resource">
    <div className="as-resource__toolbar">
      <label className="as-search">
        <Search aria-hidden="true" />
        <span className="sr-only">搜索{resourceLabels[kind]}</span>
        <input type="search" value={query} placeholder={`搜索${resourceLabels[kind]}`}
          onChange={event => onQueryChange(event.target.value)} />
      </label>
      {state === 'ready' && <span className="as-muted">{items.length} 项</span>}
      {actions && <div className="as-resource__actions">{actions}</div>}
    </div>
    {state === 'error' ? errorState ?? <AgentDataState state="error" title={`${resourceLabels[kind]}加载失败`} /> :
    <div className="as-resource__body">
      <section className="as-resource__list">
        {state === 'loading' && <AgentSkeleton rows={6}/>} 
        {(state === 'empty' || state === 'ready' && items.length === 0) && <AgentDataState state="empty" title={`暂无${resourceLabels[kind]}`} description="绑定关系与实际加载、注入或调用会分别记录。"/>}
        {state === 'ready' && items.map(item => <button type="button" key={item.id} className={item.id === selectedId ? 'is-active' : ''} onClick={() => onSelect(item.id)}><Icon aria-hidden="true"/><span><strong>{item.name}</strong><small>{item.detail || item.version || '未提供详情'}</small></span><em data-status={item.status}>{item.status === 'ready' ? '可用' : item.status === 'disabled' ? '已停用' : item.status === 'invalid' ? '无效' : '未知'}</em></button>)}
      </section>
      <aside className="as-resource__inspector">{inspector ?? <div className="as-data-placeholder"><Icon aria-hidden="true"/><strong>选择{resourceLabels[kind]}</strong><p>查看版本、引用与实际使用证据。</p></div>}</aside>
    </div>}
  </div>;
}

