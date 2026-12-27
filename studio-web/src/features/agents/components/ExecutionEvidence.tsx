import { useState } from 'react';
import { Braces } from 'lucide-react';
import { Select, StudioQueryError } from '@/shared/ui';
import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { formatDate } from '@/shared/api/client';
import { AgentDataState, AgentSkeleton, AgentStatusBadge } from './AgentState';
import { commitStudioLocation } from '@/router';
import { CallTrace } from './CallTrace';
import { completenessLabels } from '@/features/agents/lib/stateMatrix';

export const eventLabels:Record<string,string>={
  'run.started':'运行开始','run.succeeded':'运行完成','run.failed':'运行失败','run.cancelled':'运行取消',
  'agent.instance.started':'成员开始','agent.instance.completed':'成员输出','model.call.started':'模型请求','model.call.completed':'模型响应',
  'session.requires_action':'工具请求确认','session.status_requires_action':'等待工具确认','user.tool_confirmation':'已收到确认决定',
  'tool.operation.arguments_ready':'工具参数已就绪','tool.operation.started':'工具调用','tool.operation.succeeded':'工具结果','tool.operation.completed':'工具结果','context.snapshot.created':'实际请求快照','context.snapshot.archive_failed':'请求快照归档失败',
  'skill.loaded':'Skill 已加载','memory.queried':'记忆查询','memory.injected':'记忆注入','memory.written':'记忆写入','memory.rejected':'记忆写入被拒绝',
};

export function RunPicker({runs,run,onSelect}:{runs:AgentRunView[];run?:AgentRunView;onSelect:(run:AgentRunView)=>void}) {
  return <Select aria-label="选择 Agent 运行" value={run?.id??''} onValueChange={id=>{const next=runs.find(item=>item.id===id);if(next)onSelect(next);}} disabled={!runs.length}><option value="" disabled>选择运行记录</option>{runs.map(item=><option key={item.id} value={item.id}>{formatDate(item.createdAt)} · {item.input.slice(0,32)} · {item.id.slice(0,8)}</option>)}</Select>;
}

export function ExecutionEvidence({mode,run,runs,events,loading,error,onSelectRun,onRefresh,onContext}:{mode:'trace'|'context';run?:AgentRunView;runs:AgentRunView[];events:AgentEvent[];loading:boolean;error?:string;onSelectRun:(run:AgentRunView)=>void;onRefresh:()=>void;onContext:()=>void}) {
  const [selectedId,setSelectedId]=useState<string>(),[tab,setTab]=useState<'request'|'event'>('request');
  const requestEvents=events.filter(event=>event.eventType==='context.snapshot.created'||event.eventType==='context.snapshot.archive_failed');
  const visible=mode==='context'?requestEvents:events;
  const selected=visible.find(event=>event.eventId===selectedId)??visible[0];
  const missingRequest=selected?.eventType==='context.snapshot.archive_failed'||!selected?.payload.finalRequest;
  const payload=mode==='context'&&tab==='request'&&!missingRequest?selected?.payload.finalRequest:selected?.payload;
  const details=<div className="as-evidence-detail"><div className="as-pane-title"><Braces/><strong>{mode==='context'?'最终上游请求':'持久事件'}</strong></div>{selected?<div className="as-inspector-card"><span className="as-status">{completenessLabels[selected.completeness]}</span><dl className="as-execution-facts"><div><dt>Run</dt><dd><code>{selected.runId}</code></dd></div><div><dt>事件序列</dt><dd>{selected.eventSequence}</dd></div><div><dt>来源</dt><dd>{selected.sourceId}</dd></div>{selected.instanceId&&<div><dt>成员实例</dt><dd><code>{selected.instanceId}</code></dd></div>}{selected.spanId&&<div><dt>Span</dt><dd><code>{selected.spanId}</code></dd></div>}</dl>{mode==='context'&&missingRequest&&tab==='request'?<AgentDataState state="unavailable" title="没有可读取的请求正文" description="该事件未包含最终请求，不能从摘要或当前配置重新拼装历史内容。"/>:<pre className="as-code">{JSON.stringify(payload,null,2)}</pre>}</div>:<AgentDataState state="empty" title="选择持久事件" description="内容只来自当前 Run 的服务端证据。"/>}</div>;
  const debugHref = run && '/observability/debug?' + new URLSearchParams({
    session: run.sessionId, ...(run.traceId ? { trace: run.traceId } : { run: run.id }),
  });
  return <div className="as-page">
    <div className="as-toolbar as-evidence-toolbar">
      <RunPicker runs={runs} run={run} onSelect={onSelectRun} />
      {mode === 'context' && (
        <div className="as-segment" role="group" aria-label="上下文视图">
          <button type="button" className={tab === 'request' ? 'is-active' : ''}
            aria-pressed={tab === 'request'} onClick={() => setTab('request')}>最终请求</button>
          <button type="button" className={tab === 'event' ? 'is-active' : ''}
            aria-pressed={tab === 'event'} onClick={() => setTab('event')}>来源事件</button>
        </div>
      )}
      {run && <AgentStatusBadge status={run.status} />}
      <span className="as-toolbar__count">{events.length} 个已持久事件</span>
      {debugHref && <a className="as-button" href={debugHref} onClick={event => {
        if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
        event.preventDefault();
        commitStudioLocation(debugHref);
      }}>独立 Debug</a>}
      {mode === 'trace' && <button type="button" className="as-button" onClick={onContext}>上下文检查</button>}
    </div>
    {error?<StudioQueryError error={error} label="重新读取" retry={onRefresh} busy={loading} />:loading?<AgentSkeleton rows={5}/>:!run?<AgentDataState state="empty" title="还没有 Agent 运行" description="在对话调试发送消息后，才能读取真实执行证据。"/>:mode==='trace'?<CallTrace key={run.id} run={run} events={events} onContext={eventId=>{setSelectedId(eventId);setTab('request');onContext();}}/>:<div className="as-context-records"><aside><div className="as-pane-title"><strong>模型请求快照</strong><span>{requestEvents.length}</span></div><div className="as-pane-scroll">{requestEvents.map(event=><button type="button" className={selected?.eventId===event.eventId?'is-active':''} key={event.eventId} onClick={()=>setSelectedId(event.eventId)}><strong>{eventLabels[event.eventType]}</strong><small>序列 {event.eventSequence} · {typeof event.payload.memberKey==='string'?event.payload.memberKey:event.sourceId}</small></button>)}</div>{!requestEvents.length&&<p className="as-panel-body as-muted">当前运行尚未提供请求快照。</p>}</aside>{details}</div>}</div>;
}
