import { Bot, ChevronRight, MessagesSquare } from 'lucide-react';
import type { CallRow, ObservedAgent, OtelTraceSummary } from './client';
import './trace-directory.css';

const builtins: Record<string, string> = {
  'studio-internal-builder-v2': 'Agent 创建助手',
  'studio-internal-skill-builder-v1': 'Skill 创建助手',
  'studio-internal-a2ui-builder-v1': '卡片创建助手',
  'studio-internal-eval-seed-v1': '种子问题生成助手',
  'studio-internal-eval-judge-v1': '评测助手',
};

export function agentTitle(agent: Pick<OtelTraceSummary, 'agent_id' | 'agent_name'>) {
  const id = agent.agent_id;
  if (!id) return '未关联智能体';
  return agent.agent_name || (Object.hasOwn(builtins, id) ? builtins[id] : 'Agent · ' + id.slice(0, 8));
}

function stamp(ms: number | null) {
  return ms != null && Number.isFinite(ms) ? new Date(ms).toLocaleString('zh-CN', {hour12: false}) : '—';
}

export function AgentRows({items, open}: {items: ObservedAgent[]; open: (agent: ObservedAgent) => void}) {
  const hasCounts = items.some(item => item.calls != null);
  return <div className={hasCounts ? 'ot-rows ot-agents' : 'ot-rows ot-agents ot-applications'}>
    {hasCounts && <div className="ot-row ot-head"><span>智能体</span><span>调用次数</span><span>模型调用</span><span>工具调用</span><span>异常</span><span>最近调用</span><span/></div>}
    {items.map(agent => <button className="ot-row" type="button" key={agent.agent_id ?? ''} onClick={() => open(agent)}>
      <span className="ot-primary"><span className="ot-icon"><Bot size={17}/></span>
        <span><strong>{agentTitle(agent)}</strong>{agent.agent_id && <small>{agent.agent_id}</small>}</span>
      </span>
      {hasCounts ? <>
        <b>{agent.calls}</b><span>{agent.llm_calls}</span><span>{agent.tool_calls}</span>
        <span className={agent.errors ? 'ot-error' : ''}>{agent.errors}</span>
        <time>{stamp(agent.last_seen_ms)}</time><ChevronRight size={16}/>
      </> : <span className="ot-open">调用记录 <ChevronRight size={14}/></span>}
    </button>)}
  </div>;
}

export function CallRows({items, open}: {items: CallRow[]; open: (id: string) => void}) {
  return <div className="ot-rows ot-calls">
    <div className="ot-row ot-head"><span>本轮提问</span><span>状态</span><span>Span</span><span>耗时</span><span>告警</span><span>调用时间</span><span/></div>
    {items.map(trace => <button className="ot-row obs-trace-row" type="button" key={trace.trace_id}
      title={trace.trace_id} onClick={() => open(trace.trace_id)}>
      <span className="ot-primary"><MessagesSquare size={16}/>
        <span><strong title={trace.input_preview || undefined}>{trace.input_preview || (trace.root_span_name === 'invoke_agent' ? '未记录提问' : trace.agent_name || trace.root_span_name)}</strong>
          <small>Trace ID {trace.trace_id}</small>
        </span>
      </span>
      <span className={'ot-state ot-' + trace.status}><i/>{({ok:'正常', error:'异常', running:'运行中', unset:'未知'})[trace.status] ?? '未知'}</span>
      <span>{trace.span_count ?? '—'}</span><span>{Math.round(trace.duration_ms)} ms</span>
      <span className={trace.anomaly_count ? 'ot-warning' : ''}>{trace.anomaly_count || '—'}</span>
      <time>{stamp(trace.start_time_ms)}</time><span className="ot-open">详情 <ChevronRight size={14}/></span>
    </button>)}
  </div>;
}
