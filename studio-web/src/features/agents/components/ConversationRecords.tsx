import { useMemo, useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { ChevronRight, CircleAlert, CircleCheck, CircleX, LoaderCircle } from 'lucide-react';
import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { runTiming } from '@/features/records/debugPresentation';
import { isAgentRunActive, latestRunView, readRunEvents, mergeAgentEvents } from '../hooks/useAgentDebug';
import { runStatusPresentation } from '../lib/stateMatrix';
import { conversationStages, isAction } from '../lib/conversationStream';
import { conversationRecords } from '../lib/conversationRecords';
import '@/features/studio/builder/builder.css';
import '../styles/conversation-records.css';

const clock = new Intl.DateTimeFormat('zh-CN', {hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false});
const icons = {done:CircleCheck, error:CircleX, notice:CircleAlert};
const empty: AgentEvent[] = [];

type EventState = { events: AgentEvent[]; eventsLoading: boolean; eventsError?: unknown };
export type ConversationExecution = EventState & { runs: AgentRunView[] };

function Records({ run, events, eventsLoading, eventsError, onRefresh, onOpen, children }: EventState & {
  run: AgentRunView;
  children?: ReactNode;
  onRefresh?: () => void;
  onOpen?: (open: boolean) => void;
}) {
  const {records,inline} = useMemo(()=>{
    const ordered=mergeAgentEvents([],events,run.id);
    const steps=conversationRecords(run,ordered);
    const {replies}=conversationStages(ordered);
    const actions=new Set(ordered.filter(event=>isAction(event.eventType)).map(event=>event.eventSequence));
    const inline=actions.size>0 || replies.size>0;
    const visible=inline ? steps.filter(step=>actions.has(step.sequence) || step.tone!=='done') : steps;
    const records=[
      ...visible.map(step=>({kind:'step' as const, ...step})),
      ...[...replies].map(([sequence,text])=>({kind:'text' as const,sequence,text})),
    ].sort((a,b)=>BigInt(a.sequence)<BigInt(b.sequence)?-1:1);
    return {records,inline};
  },[run,events]);
  const active = isAgentRunActive(run.status);
  const {label, tone} = runStatusPresentation[run.status];
  const duration = runTiming(run).durationMs;
  const count=records.filter(row=>row.kind==='step').length;
  const disclosure=<details className="ab-records as-conversation-records" data-run-id={run.id}
    open={active} onToggle={e=>onOpen?.(e.currentTarget.open)}>
    <summary>
      <ChevronRight aria-hidden="true"/>执行记录{count > 0 && ' · ' + count}
      <span role="status" data-tone={tone}>
        {active && tone === 'active' && <LoaderCircle aria-hidden="true"/>}{label}
        {!active && duration !== undefined && ' · ' + (duration < 1000 ? duration + ' ms' : (duration / 1000).toFixed(1) + ' s')}
      </span>
    </summary>
    {records.length > 0 && <ol>
      {(active && !inline ? records.slice(-1) : records).map(record => {
        if(record.kind==='text') return <li key={'reply-'+record.sequence}
          className="as-conversation-reply">{record.text}</li>;
        const Icon = icons[record.tone];
        return <li key={record.sequence} data-tone={record.tone}>
          <Icon aria-hidden="true"/>
          <span>{record.title}{record.detail && <small>{record.detail}</small>}</span>
          {record.at && <time dateTime={record.at} title={record.recorded ? '事件记录时间' : '事件发生时间'}>
            {clock.format(new Date(record.at))}
          </time>}
        </li>;
      })}
    </ol>}
    {eventsError ? <div className="as-conversation-records__note" role="alert">
      执行记录读取失败。{onRefresh && <button type="button" onClick={onRefresh}>重新读取</button>}
    </div> : !records.length && <div className="as-conversation-records__note">
      {eventsLoading ? '正在读取执行记录…' : active ? '等待执行事件…' : '未采集到本轮执行步骤。'}
    </div>}
  </details>;
  // Lifecycle diagnostics are not actions. Keep them out of the way of a direct answer.
  return <>{!inline && children}{disclosure}{inline && children}</>;
}

// Do not request every previous run when opening a long conversation. Opening an older
// disclosure must also leave the selected run, its polling and any pending approval intact.
function HistoricalRecords({run,children}: {run: AgentRunView;children?:ReactNode}) {
  const [open, setOpen] = useState(false);
  const query = useQuery<Awaited<ReturnType<typeof readRunEvents>>>({
    queryKey: ['agent-conversation-records',run.sessionId,run.id],
    enabled: open || isAgentRunActive(run.status),
    retry: false,
    // A cached in-flight snapshot must not reopen a completed turn or hide its last events.
    staleTime: query => isAgentRunActive(query.state.data?.snapshot?.status ?? run.status) ? 0 : 60000,
    refetchInterval: query => open && isAgentRunActive(latestRunView(query.state.data?.snapshot,run).status) ? 5000 : false,
    queryFn: ({signal}) => readRunEvents(run.id,run.sessionId,signal),
  });
  return <Records run={latestRunView(query.data?.snapshot,run)} onOpen={setOpen}
    events={query.data?.events ?? empty} eventsLoading={query.isPending} eventsError={query.error}
    onRefresh={()=>void query.refetch()}>{children}</Records>;
}

export function ConversationRecords({run, current, onRefresh,children}: {
  children?: ReactNode;
  run: AgentRunView; current?: EventState; onRefresh?: () => void;
}) {
  return current
    ? <Records run={run} {...current} onRefresh={onRefresh}>{children}</Records>
    : <HistoricalRecords run={run}>{children}</HistoricalRecords>;
}
