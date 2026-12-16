import { Braces, Clock3, GitBranch, ShieldAlert } from 'lucide-react';
import type { AgentTraceItem, Completeness, DataState } from '@/features/agents/types';
import { completenessLabels } from '@/features/agents/lib/stateMatrix';
import { AgentDataState, AgentSkeleton } from './AgentState';

export function AgentTraceWorkspace({ state, items, selectedId, onSelect, details }: {
  state: DataState;
  items: AgentTraceItem[];
  selectedId?: string;
  onSelect: (id: string) => void;
  details?: React.ReactNode;
}) {
  if (state === 'loading') return <AgentSkeleton rows={7}/>;
  if (state === 'error') return <AgentDataState state="error" title="运行链路加载失败" description="已持久化的事件仍可按 event_sequence 重新读取。"/>;
  if (state === 'empty' || items.length === 0) return <AgentDataState state="empty" title="暂无运行事件" description="只有服务端已提交的真实事件会显示在这里。"/>;
  return <div className="as-trace">
    <section className="as-trace__list"><div className="as-pane-title"><GitBranch aria-hidden="true"/><strong>调用链</strong><span>{items.length}</span></div><div className="as-pane-scroll">{items.map(item => <button type="button" key={item.id} className={item.id === selectedId ? 'is-active' : ''} onClick={() => onSelect(item.id)}>
      <span className="as-trace__sequence">{item.eventSequence}</span><span className="as-trace__body"><strong>{item.label}</strong><small>{item.eventType} · {item.sourceId}</small></span><CompletenessBadge value={item.completeness}/>
    </button>)}</div></section>
    <section className="as-trace__timeline"><header><Clock3 aria-hidden="true"/><strong>共享时间线</strong></header><div>{items.map(item => <button type="button" key={item.id} onClick={() => onSelect(item.id)} className={item.id === selectedId ? 'is-active' : ''}><time dateTime={item.occurredAt}>{item.occurredAt}</time><span>{item.label}</span><i data-status={item.status ?? 'unknown'}/></button>)}</div></section>
    <aside className="as-trace__details">{details ?? <div className="as-data-placeholder"><Braces aria-hidden="true"/><strong>选择一条事件</strong><p>请求、响应和上下文正文按权限与完整性状态延迟读取。</p></div>}</aside>
  </div>;
}

function CompletenessBadge({ value }: { value: Completeness }) {
  return <span className={`as-completeness as-completeness--${value}`}>{value !== 'complete' && <ShieldAlert aria-hidden="true"/>}{completenessLabels[value]}</span>;
}

