import { useEffect, useMemo, useState, type FormEvent } from 'react';
import { ArrowUpRight, ChevronLeft, ChevronRight, Clipboard, GitBranch, Search } from 'lucide-react';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { listDebugSessions, type SessionPage } from '@/features/agents/lib/debugSessions';
import { Button, Input } from '@/shared/ui';
import { formatDate } from '@/shared/api/client';
import { currentSearchParams } from '@/router';
import { debugError, readDebugData, readDebugSessionRuns, type DebugData } from './debugApi';
import { debugGraph } from './debugPresentation';
import { DebugExecutionGraph } from './DebugExecutionGraph';
import { DebugExecutionDetail } from './DebugExecutionDetail';
import './official-debug.css';

const tracePattern = /^[0-9a-f]{32}$/i;
const sessionPattern = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i;
type Loaded = { key: string; data?: DebugData; error?: string };

export function OfficialDebug({
  onHref, embedded = false, active = true, refreshSignal = 0, onBusyChange,
}: {
  onHref: (href: string) => void;
  embedded?: boolean;
  active?: boolean;
  refreshSignal?: number;
  onBusyChange?: (busy: boolean) => void;
}) {
  const params = currentSearchParams();
  const traceId = params.get('trace')?.toLowerCase() ?? '';
  const sessionId = params.get('session') ?? '';
  const runId = params.get('run') ?? '';
  const attemptId = params.get('attempt') ?? '';
  const experienceId = params.get('experience') ?? '';
  const applicationId = params.get('application') ?? '';
  const requestedCall = params.get('call') ?? '';
  const hasLocator = Boolean(traceId || sessionId || runId || attemptId);
  const loadKey = JSON.stringify([traceId, sessionId, runId, attemptId, experienceId, refreshSignal]);
  const [loaded, setLoaded]=useState<Loaded>();
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(1);
  const [history, setHistory] = useState<SessionPage>();
  const [historyState, setHistoryState] = useState<'loading' | 'ready' | 'error'>('loading');
  const [rounds, setRounds] = useState<{ sessionId: string; items?: AgentRunView[]; error?: string }>();
  const [notice, setNotice] = useState('');

  const data=loaded?.key === loadKey ? loaded.data : undefined;
  const error=loaded?.key === loadKey ? loaded.error : undefined;
  const loading=Boolean(active && hasLocator && !data && !error);

  useEffect(() => {
    if (!active || !hasLocator) return;
    const abort = new AbortController();
    void readDebugData({ traceId, sessionId, runId, attemptId, experienceId }, abort.signal)
      .then(data => { if (!abort.signal.aborted) setLoaded({key: loadKey, data}); })
      .catch(failure => { if (!abort.signal.aborted) setLoaded({key: loadKey, error: debugError(failure)}); });
    return () => abort.abort();
  }, [active, hasLocator, loadKey, traceId, sessionId, runId, attemptId, experienceId]);

  useEffect(() => {
    if (!active || experienceId) return;
    const abort = new AbortController();
    setHistoryState('loading');
    void listDebugSessions(undefined, page, abort.signal).then(result => {
      if (!abort.signal.aborted) {
        setHistory(result);
        setHistoryState('ready');
      }
    }).catch(() => { if (!abort.signal.aborted) setHistoryState('error'); });
    return () => abort.abort();
  }, [active, experienceId, page, refreshSignal]);

  const resolvedSession = data?.run.sessionId ?? '';
  const providedRounds = data?.sessionRuns;
  useEffect(() => {
    if (!active || !resolvedSession || experienceId || providedRounds) return;
    const abort = new AbortController();
    void readDebugSessionRuns(resolvedSession, abort.signal)
      .then(items => { if (!abort.signal.aborted) setRounds({sessionId: resolvedSession, items}); })
      .catch(failure => { if (!abort.signal.aborted) setRounds({sessionId: resolvedSession, error: debugError(failure)}); });
    return () => abort.abort();
  }, [active, experienceId, resolvedSession, providedRounds, refreshSignal]);

  useEffect(() => {
    onBusyChange?.(active && (loading || (!experienceId && historyState === 'loading')));
    return () => onBusyChange?.(false);
  }, [active, experienceId, historyState, loading, onBusyChange]);

  const graph = useMemo(() => data ? debugGraph(data.run, data.events) : undefined, [data]);
  const selected = graph?.nodes.find(node => node.id === requestedCall) ?? graph?.root;
  const currentSession = resolvedSession || sessionId;
  const currentRounds = providedRounds ?? (rounds?.sessionId === resolvedSession ? rounds.items : undefined);
  const activeSessionCard = history?.items.find(item => item.sessionId === currentSession);
  const agentId = data?.evidence?.session.agentId ?? data?.run.agentId ?? activeSessionCard?.agentId;
  const searchTerm = search.trim().toLowerCase();
  const filtered = (history?.items ?? []).filter(item =>
    [item.title, item.sessionId, item.traceId, item.agentId].some(value => value?.toLowerCase().includes(searchTerm)));
  const totalPages = Math.max(1, Math.ceil((history?.total ?? 0) / (history?.pageSize ?? 10)));

  function navigateTo(trace: string, session: string, legacyRun?: string) {
    const next = new URLSearchParams();
    if (experienceId) next.set('experience', experienceId);
    if (trace) next.set('trace', trace);
    if (session) next.set('session', session);
    if (legacyRun) next.set('run', legacyRun);
    setNotice('');
    onHref('/observability/debug?' + next);
  }

  function submitSearch(event: FormEvent) {
    event.preventDefault();
    if (tracePattern.test(searchTerm)) navigateTo(searchTerm, experienceId ? currentSession : '');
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

  function selectNode(id: string) {
    const next = currentSearchParams();
    next.set('call', id);
    onHref('/observability/debug?' + next);
  }

  function backToSession() {
    if (!data) return;
    const route = experienceId ? '/experience?' : '/agents/debug?';
    const next = new URLSearchParams({ session: data.run.sessionId, run: data.run.id });
    if (experienceId) next.set('experience', experienceId);
    else if (agentId || applicationId) next.set('application', agentId || applicationId);
    onHref(route + next);
  }

  const isIdSearch = tracePattern.test(searchTerm) || sessionPattern.test(searchTerm);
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
          <label className="od-search__field">
            <Search size={16} aria-hidden="true"/>
            <Input type="search" aria-label="搜索调试对话" placeholder="对话内容、Trace ID 或 Session ID"
              value={search} onChange={event => setSearch(event.target.value)}/>
          </label>
          {isIdSearch && <Button type="submit" size="sm" variant="outline">定位</Button>}
        </form>
        {searchTerm && !isIdSearch && !experienceId && <p className="od-search__hint">筛选当前页</p>}
        <div className="od-library__list">
          {experienceId ? <p className="od-muted">当前体验预览的对话轮次在执行图上方。</p> : <>
            {historyState === 'loading' && !history && <p className="od-muted" role="status">正在读取对话…</p>}
            {historyState === 'error' && <p role="status" className="od-muted">对话列表暂不可读，请刷新重试。</p>}
            {historyState === 'ready' && !filtered.length && <p className="od-muted">{searchTerm ? '当前页没有匹配的对话' : '暂无调试对话'}</p>}
            <ul>
              {filtered.map(item => {
                const active = currentSession === item.sessionId;
                const copyValue = active && data?.run.sessionId === item.sessionId ? data.run.traceId : item.traceId;
                return <li key={item.sessionId} className="od-conversation" data-current={active}>
                  <button type="button" className="od-conversation__open" aria-current={active ? 'true' : undefined}
                    onClick={() => navigateTo('', item.sessionId)}>
                    <strong>{item.title}</strong>
                    <time dateTime={item.updatedAt}>{formatDate(item.updatedAt)}</time>
                  </button>
                  <Button variant="ghost" size="icon" className="od-copy" aria-label={'复制 Trace ID · ' + item.title}
                    title={copyValue ?? '该轮尚无 Trace ID'} disabled={!copyValue}
                    onClick={() => void copyTrace(copyValue)}>
                    <Clipboard size={15} aria-hidden="true"/>
                  </Button>
                </li>;
              })}
            </ul>
          </>}
        </div>
        {notice && <p className="od-copy-status" role="status">{notice}</p>}
        {!experienceId && totalPages > 1 && <footer className="od-library__pager" aria-label="对话分页">
          <Button variant="ghost" size="icon" className="od-copy" aria-label="上一页" disabled={page <= 1 || historyState === 'loading'}
            onClick={() => setPage(page - 1)}><ChevronLeft size={16}/></Button>
          <span>{page} / {totalPages}</span>
          <Button variant="ghost" size="icon" className="od-copy" aria-label="下一页" disabled={page >= totalPages || historyState === 'loading'}
            onClick={() => setPage(page + 1)}><ChevronRight size={16}/></Button>
        </footer>}
      </aside>
      <section className="od-execution" aria-label="执行详情">
        <section className="od-graph-panel" aria-label="链路执行图">
          <header className="od-graph-head">
            <h2><GitBranch size={18} aria-hidden="true"/> 链路执行图</h2>
            {data && (experienceId || agentId || applicationId) &&
              <Button variant="outline" size="sm" onClick={backToSession}><ArrowUpRight size={15}/>原会话</Button>}
          </header>
          {data && graph && selected && <>
            <dl className="od-ids">
              <div><dt>Agent ID</dt><dd><code>{agentId ?? '未采集'}</code></dd></div>
              <div><dt>Session ID</dt><dd><code>{data.run.sessionId}</code></dd></div>
              <div><dt>Trace ID</dt><dd><code>{data.run.traceId ?? '未采集'}</code>
                {data.run.traceId && <Button variant="ghost" size="icon" className="od-copy" aria-label="复制当前轮 Trace ID"
                  onClick={() => void copyTrace(data.run.traceId)}><Clipboard size={14}/></Button>}</dd></div>
            </dl>
            {currentRounds?.length ? <nav className="od-rounds" aria-label="会话轮次">
              {currentRounds.map((round, index) => <Button variant="outline" size="sm" key={round.id}
                aria-pressed={data.run.id === round.id} title={round.capture?.input === 'captured' ? round.input : undefined}
                onClick={() => navigateTo(round.traceId ?? '', round.sessionId, round.traceId ? undefined : round.id)}>
                第 {index + 1} 轮
              </Button>)}
            </nav> : rounds?.sessionId === resolvedSession && rounds.error
              ? <p className="od-muted od-round-note" role="status">会话轮次读取失败 · {rounds.error}</p>
              : <p className="od-muted od-round-note" role="status">正在读取会话轮次…</p>}
            <DebugExecutionGraph graph={graph} selected={selected.id} onSelect={selectNode}/>
          </>}
          {!data && <div className="od-placeholder">
            {error ? <p role="alert">{error}</p> : loading ? <p role="status">正在读取执行证据…</p>
              : <p>选择左侧对话，或搜索 Trace ID、Session ID。</p>}
          </div>}
        </section>
        {data?.issues.map(issue => <p role="alert" className="as-run-error" key={issue}>{issue}</p>)}
        {data && graph && selected && <DebugExecutionDetail key={data.run.id + ':' + selected.id} data={data} graph={graph} node={selected}/>}
      </section>
    </div>
  </section>;
}
