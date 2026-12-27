import { useEffect, useMemo, useRef, useState, type FormEvent } from 'react';
import { ArrowUpRight, Copy, GitBranch, Search } from 'lucide-react';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { defaultPageSize, DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { listDebugSessions, type SessionPage } from '@/features/agents/lib/debugSessions';
import { Button, Input, StudioQueryError } from '@/shared/ui';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { formatDate } from '@/shared/api/client';
import { HOME_HREF } from '@/router';
import { builderAgentId, builderRound, readBuilderDebug, type BuilderDebug } from './builderDebug';
import { debugError, readDebugData, readDebugSessionRuns, type DebugData } from './debugApi';
import { AgentStatusBadge } from '@/features/agents/components/AgentState';
import { debugDuration, debugGraph } from './debugPresentation';
import { DebugExecutionGraph } from './DebugExecutionGraph';
import { DebugExecutionDetail } from './DebugExecutionDetail';
import './official-debug.css';

const tracePattern = /^[0-9a-f]{32}$/i;
const sessionPattern = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;
type Loaded = { key: string; data?: DebugData; builder?: BuilderDebug; error?: string };

export function OfficialDebug({
  onHref, searchParams: params, embedded = false, active = true,
}: {
  onHref: (href: string) => void;
  // Read the same committed React Router location as the surrounding workspace.
  searchParams: URLSearchParams;
  embedded?: boolean;
  active?: boolean;
}) {
  const traceId = params.get('trace')?.toLowerCase() ?? '';
  const sessionId = params.get('session') ?? '';
  const runId = params.get('run') ?? '';
  const attemptId = params.get('attempt') ?? '';
  const experienceId = params.get('experience') ?? '';
  const applicationId = params.get('application') ?? '';
  const builder = !experienceId && (params.get('builder') === '1' || applicationId === builderAgentId);
  const requestedCall = params.get('call') ?? '';
  const hasLocator = Boolean(traceId || sessionId || runId || attemptId);
  const execution = useRef<HTMLElement>(null);
  const [retry, setRetry] = useState(0);
  // The builder endpoint already contains the turns. Selecting another round is local.
  const requestedTrace = builder ? '' : traceId;
  const requestedRun = builder ? '' : runId;
  const requestedAttempt = builder ? '' : attemptId;
  const loadKey = JSON.stringify([requestedTrace, sessionId, requestedRun, requestedAttempt, experienceId, builder, retry]);
  const [loaded, setLoaded]=useState<Loaded>();
  const [search, setSearch] = useState('');
  const [pageSize, setPageSize] = useState(defaultPageSize);
  const [page, setPage] = useState(1);
  const [history, setHistory] = useState<SessionPage>();
  const [historyState, setHistoryState] = useState<'loading' | 'ready' | 'error'>('loading');
  const [historyRetry, setHistoryRetry] = useState(0);
  const [roundsRetry, setRoundsRetry] = useState(0);
  const [rounds, setRounds] = useState<{ sessionId: string; items?: AgentRunView[]; error?: string }>();
  const [notice, setNotice] = useState('');

  const {data,error} = useMemo(() => {
    if (loaded?.key !== loadKey) return {};
    if (!loaded.builder) return loaded;
    try {
      return {data:builderRound(loaded.builder, {sessionId, traceId, runId, attemptId})};
    } catch (cause) {
      return {error:debugError(cause)};
    }
  }, [loaded,loadKey,sessionId,traceId,runId,attemptId]);
  const loading=Boolean(active && hasLocator && !data && !error);

  useEffect(() => {
    if (!active || !hasLocator) return;
    const abort = new AbortController();
    const accept = (data: DebugData) => {
      if (!abort.signal.aborted) setLoaded({ key: loadKey, data });
    };
    const fail = (failure: unknown) => {
      if (!abort.signal.aborted) setLoaded({key: loadKey, error: debugError(failure)});
    };
    if (builder) {
      void readBuilderDebug(sessionId,abort.signal).then(result => {
        if (!abort.signal.aborted) setLoaded({key:loadKey,builder:result});
      }).catch(fail);
    } else {
      void readDebugData({traceId:requestedTrace, sessionId, runId:requestedRun, attemptId:requestedAttempt, experienceId},
        abort.signal, accept).then(accept).catch(fail);
    }
    return () => abort.abort();
  }, [active, hasLocator, loadKey, requestedTrace, sessionId, requestedRun, requestedAttempt, experienceId, builder]);

  useEffect(() => {
    if (!active || experienceId) return;
    const abort = new AbortController();
    setHistoryState('loading');
    void listDebugSessions(undefined, page, abort.signal, undefined, pageSize).then(result => {
      if (!abort.signal.aborted) {
        const lastPage = Math.max(1, Math.ceil(result.total / pageSize));
        if (page > lastPage) {
          setPage(lastPage);
          return;
        }
        setHistory(result);
        setHistoryState('ready');
      }
    }).catch(() => {
      if (!abort.signal.aborted) {
        setHistory(undefined);
        setHistoryState('error');
      }
    });
    return () => abort.abort();
  }, [active, experienceId, page, pageSize, historyRetry]);

  const resolvedSession = data?.run.sessionId ?? '';
  const providedRounds = data?.sessionRuns;
  useEffect(() => {
    if (!active || !resolvedSession || experienceId || builder) return;
    if (providedRounds) {
      setRounds({sessionId: resolvedSession, items: providedRounds});
      return;
    }
    const abort = new AbortController();
    void readDebugSessionRuns(resolvedSession, abort.signal)
      .then(items => { if (!abort.signal.aborted) setRounds({sessionId: resolvedSession, items}); })
      .catch(failure => { if (!abort.signal.aborted) setRounds({sessionId: resolvedSession, error: debugError(failure)}); });
    return () => abort.abort();
  }, [active, experienceId, builder, resolvedSession, providedRounds, roundsRetry]);

  const graph = useMemo(() => data ? debugGraph(data.run, data.events) : undefined, [data]);
  const selected = graph?.nodes.find(node => node.id === requestedCall) ?? graph?.root;
  const duration = graph && debugDuration(graph.root);
  const currentSession = resolvedSession || sessionId;
  const currentRounds = providedRounds ?? (!experienceId && !builder && !error && rounds?.sessionId === currentSession ? rounds.items : undefined);
  const activeSessionCard = history?.items.find(item => item.sessionId === currentSession);
  const agentId = data?.evidence?.session.agentId ?? data?.run.agentId ?? activeSessionCard?.agentId;
  const searchTerm = search.trim().toLowerCase();
  const filtered = (history?.page === page && history.pageSize === pageSize ? history.items : []).filter(item =>
    [item.title, item.sessionId, item.traceId, item.agentId, item.agentId === builderAgentId ? '创建助手' : '']
      .some(value => value?.toLowerCase().includes(searchTerm)));

  function navigateTo(trace: string, session: string, legacyRun?: string, source?: string) {
    const next = new URLSearchParams();
    if (experienceId) next.set('experience', experienceId);
    else if (source === builderAgentId) next.set('builder','1');
    if (trace) next.set('trace', trace);
    if (session) next.set('session', session);
    if (legacyRun) next.set('run', legacyRun);
    if (notice) setNotice('');
    onHref('/observability/debug?' + next);
  }

  function submitSearch(event: FormEvent) {
    event.preventDefault();
    const byTrace = tracePattern.test(searchTerm);
    const entry = history?.items.find(item => (byTrace ? item.traceId : item.sessionId) === searchTerm);
    if (!experienceId && entry?.agentId === builderAgentId)
      navigateTo(byTrace ? searchTerm : '', entry.sessionId, undefined, builderAgentId);
    else if (builder && byTrace && providedRounds?.some(run => run.traceId === searchTerm))
      navigateTo(searchTerm,currentSession,undefined,builderAgentId);
    else if (byTrace) navigateTo(searchTerm, experienceId ? currentSession : '');
    else if (sessionPattern.test(searchTerm)) navigateTo('', searchTerm);
  }

  async function copyTrace(value: string | null | undefined) {
    if (!value) return;
    try {
      await navigator.clipboard.writeText(value);
      setNotice('Trace ID 已复制');
    } catch {
      setNotice(value);
    }
  }

  function selectNode(id: string, step?: string) {
    if (selected?.id !== id) execution.current?.scrollTo?.({top:0});
    const next = new URLSearchParams(params);
    next.set('call', id);
    if (step) next.set('step', step);
    else next.delete('step');
    onHref('/observability/debug?' + next);
  }

  function backToSession() {
    if (!data) return;
    if (builder) return onHref(HOME_HREF + '?' + new URLSearchParams({builder:data.run.sessionId}));
    const route = experienceId ? '/experience?' : '/agents/debug?';
    const next = new URLSearchParams({ session: data.run.sessionId, run: data.run.id });
    if (experienceId) next.set('experience', experienceId);
    else if (agentId || applicationId) next.set('application', agentId || applicationId);
    onHref(route + next);
  }

  const isIdSearch = tracePattern.test(searchTerm) || sessionPattern.test(searchTerm);
  const historyFailed = !experienceId && historyState === 'error';
  const stageError = error || (historyFailed && !hasLocator ? serviceUnavailable : undefined);
  return <section className="official-debug" aria-label="Debug 工作台">
    {!embedded && <header className="studio-content-toolbar">
      <Button onClick={() => onHref('/observability')}>返回观测中心</Button><strong>Debug</strong>
    </header>}
    <div className="od-shell">
      <aside className="od-library" aria-label="对话记录">
        <header className="od-library__head">
          <h2>对话记录</h2>
          {!experienceId && history && <span>{history.total} 个会话</span>}
        </header>
        <form className="od-search" onSubmit={submitSearch}>
          <label className="studio-search-field">
            <Search size={16} aria-hidden="true"/>
            <Input type="search" aria-label="搜索调试对话" placeholder="对话内容、Trace ID 或 Session ID"
              value={search} onChange={event => setSearch(event.target.value)}/>
          </label>
          {isIdSearch && <Button type="submit" size="sm" variant="outline">定位</Button>}
        </form>
        {searchTerm && !isIdSearch && !experienceId && <p className="od-search__hint">筛选当前页</p>}
        <div className="od-library__list" key={page + '/' + pageSize}>
          {experienceId ? <p className="od-muted">当前体验预览的对话轮次在执行图上方。</p> : <>
            {historyState === 'loading' && !history && <p className="od-muted" role="status">正在读取对话…</p>}
            {historyFailed && !stageError && <StudioQueryError error={serviceUnavailable} label="重试读取对话"
              retry={() => setHistoryRetry(n => n + 1)}/>}
            {historyState === 'ready' && !filtered.length && <p className="od-muted">{searchTerm ? '当前页没有匹配的对话' : '暂无调试对话'}</p>}
            {!historyFailed && <ul>
              {filtered.map(item => {
                const active = currentSession === item.sessionId;
                const copyValue = active && data?.run.sessionId === item.sessionId ? data.run.traceId : item.traceId;
                return <li key={item.sessionId} className="od-conversation" data-current={active}>
                  <button type="button" className="od-conversation__open" aria-current={active ? 'true' : undefined}
                    onClick={() => navigateTo('', item.sessionId, undefined, item.agentId)}>
                    <strong>{item.title}</strong>
                    <time dateTime={item.updatedAt}>{item.agentId === builderAgentId && '创建助手 · '}{formatDate(item.updatedAt)}</time>
                  </button>
                  <Button variant="ghost" size="icon" className="od-copy" aria-label={'复制 Trace ID · ' + item.title}
                    title={copyValue ?? '该轮尚无 Trace ID'} disabled={!copyValue}
                    onClick={() => void copyTrace(copyValue)}>
                    <Copy size={15} aria-hidden="true"/>
                  </Button>
                </li>;
              })}
            </ul>}
          </>}
        </div>
        {notice && <p className="od-copy-status" role="status">{notice}</p>}
        {!experienceId && history && <DirectoryPagination label="对话" page={page} total={history.total}
          pageSize={pageSize} loading={historyState === 'loading'} onPage={setPage}
          onPageSize={size => { setPageSize(size); setPage(1); }}/>}
      </aside>
      <section ref={execution} className="od-execution" aria-label="执行详情">
        <section className="od-graph-panel" data-empty={!data} aria-label="链路执行图">
          <header className="od-graph-head">
            <h2><GitBranch size={18} aria-hidden="true"/> 链路执行图</h2>
            {data && <div className="od-run-summary">
              <AgentStatusBadge status={data.run.status}/>
              {duration && <span>总耗时 {duration}</span>}
            </div>}
            {data && (experienceId || agentId || applicationId) &&
              <Button variant="outline" size="sm" onClick={backToSession}><ArrowUpRight size={15}/>原会话</Button>}
          </header>
          {data && <dl className="od-ids">
              <div><dt>Agent ID</dt><dd><code>{agentId ?? '未采集'}</code></dd></div>
              <div><dt>Session ID</dt><dd><code>{data.run.sessionId}</code></dd></div>
              <div><dt>Trace ID</dt><dd><code>{data.run.traceId ?? '未采集'}</code>
                {data.run.traceId && <Button variant="ghost" size="icon" className="od-copy" aria-label="复制当前轮 Trace ID"
                  onClick={() => void copyTrace(data.run.traceId)}><Copy size={14}/></Button>}</dd></div>
            </dl>}
          {currentRounds?.length ? <nav className="od-rounds" aria-label="会话轮次">
              {currentRounds.map((round, index) => <Button variant="outline" size="sm" key={round.id}
                aria-pressed={data ? data.run.id === round.id : traceId ? traceId === round.traceId : runId === round.id}
                title={data && round.capture?.input === 'captured' ? round.input : undefined}
                onClick={() => navigateTo(round.traceId ?? '', round.sessionId, round.traceId ? undefined : round.id, round.agentId)}>
                第 {index + 1} 轮
              </Button>)}
            </nav> : data && (rounds?.sessionId === resolvedSession && rounds.error
              ? <p className="od-muted od-round-note" role="alert">会话轮次读取失败 · {rounds.error}
                <Button size="sm" onClick={() => { setRounds(undefined); setRoundsRetry(n => n + 1); }}>重试读取轮次</Button></p>
              : <p className="od-muted od-round-note" role="status">正在读取会话轮次…</p>)}
          {graph && selected && <DebugExecutionGraph key={graph.root.id} graph={graph} selected={selected} stage={params.get('step') ?? undefined} onSelect={selectNode}/>}
          {!data && <div className="od-placeholder">
            {stageError ? <StudioQueryError error={stageError} label="重试" retry={() => {
              if (error) setRetry(n => n + 1);
              if (historyFailed) setHistoryRetry(n => n + 1);
            }}/>
              : loading ? <p role="status">正在读取执行证据…</p>
              : <p>选择对话，或搜索 Trace ID、Session ID 查看执行链路。</p>}
          </div>}
        </section>
        {data?.issues.map(issue => <p role="alert" className="as-run-error" key={issue}>{issue}</p>)}
        {data && graph && selected && <DebugExecutionDetail key={data.run.id + ':' + selected.id} data={data} graph={graph} node={selected} stageId={params.get('step') ?? undefined} onSelect={selectNode}/>}
      </section>
    </div>
  </section>;
}
