import { useMemo, useState, type ReactNode } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ChevronRight, CircleAlert, Check, CircleX, Dot, LoaderCircle } from 'lucide-react';
import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { isAgentRunActive, latestRunView, readRunEvents, mergeAgentEvents } from '../hooks/useAgentDebug';
import { conversationStages } from '../lib/conversationStream';
import { conversationRecords } from '../lib/conversationRecords';
import { MarkdownMessage } from '@/shared/ui/MarkdownMessage';
import '../styles/conversation-records.css';

const icons = {done:Check, error:CircleX, notice:CircleAlert, pending:Dot};
const empty: AgentEvent[] = [];

type EventState = { events: AgentEvent[]; eventsLoading: boolean; eventsError?: unknown };
export type ConversationExecution = EventState & { runs: AgentRunView[] };

function Records({run,events,eventsLoading,eventsError,onRefresh,onOpen,children}: EventState & {
  run: AgentRunView;
  children?: ReactNode;
  onRefresh?: () => void;
  onOpen?: (open: boolean) => void;
}) {
  const {records,count} = useMemo(()=>{
    const ordered=mergeAgentEvents([],events,run.id);
    const steps=conversationRecords(run,ordered);
    const {replies}=conversationStages(ordered);
    const records=[
      ...steps.map(step=>({kind:'step' as const, ...step})),
      ...[...replies].map(([sequence,text])=>({kind:'text' as const,sequence,text})),
    ].sort((a,b)=>BigInt(a.sequence)<BigInt(b.sequence)?-1:1);
    return {records,count:steps.length};
  },[run,events]);
  const active = isAgentRunActive(run.status);
  const disclosure = records.length > 0 || (run.hasActions && (eventsLoading || !!eventsError));
  return <>
    {disclosure && <details className="as-conversation-records" data-run-id={run.id}
      open={active} onToggle={e=>onOpen?.(e.currentTarget.open)}>
      <summary><ChevronRight aria-hidden="true"/>操作步骤{count > 0 && ' · ' + count}</summary>
      {records.length ? <ol>
        {records.map(record => {
          if(record.kind==='text') return <li key={'reply-'+record.sequence} className="as-conversation-reply">
            <MarkdownMessage text={record.text}/>
          </li>;
          const running = active && record.tone === 'pending';
          const Icon = running ? LoaderCircle : icons[record.tone];
          return <li key={record.sequence} data-tone={record.tone} data-busy={running || undefined}>
            <Icon aria-hidden="true"/>
            <span>{record.title}{record.detail && <strong>{record.detail}</strong>}</span>
          </li>;
        })}
      </ol> : eventsLoading && <span role="status">正在读取操作步骤…</span>}
    </details>}
    {eventsError && <div className="as-conversation-records__note" role="alert">
      运行事件读取失败。{onRefresh && <button type="button" onClick={onRefresh}>重新读取</button>}
    </div>}
    {children}
  </>;
}

// Only fetch a previous turn on expansion. Reuse known actions while a new turn is sent.
function HistoricalRecords({run,children}: {run: AgentRunView;children?:ReactNode}) {
  const [open, setOpen] = useState(false);
  const client=useQueryClient();
  const cached=client.getQueryData<AgentRunView>(['agent-run',run.id])?.sessionId === run.sessionId
    ? client.getQueryData<AgentEvent[]>(['agent-events',run.id]) : undefined;
  const query = useQuery<Awaited<ReturnType<typeof readRunEvents>>>({
    queryKey: ['agent-conversation-records',run.sessionId,run.id],
    enabled: open || isAgentRunActive(run.status),
    retry: false,
    staleTime: query => isAgentRunActive(query.state.data?.snapshot?.status ?? run.status) ? 0 : 60000,
    refetchInterval: query => open && isAgentRunActive(latestRunView(query.state.data?.snapshot,run).status) ? 5000 : false,
    queryFn: ({signal}) => readRunEvents(run.id,run.sessionId,signal),
  });
  return <Records run={latestRunView(query.data?.snapshot,run)} onOpen={setOpen}
    events={query.data?.events ?? cached ?? empty} eventsLoading={query.isPending} eventsError={query.error}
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
