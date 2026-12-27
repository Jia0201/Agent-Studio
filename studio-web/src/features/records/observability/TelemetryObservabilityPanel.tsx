import { useCallback, useEffect, useState } from 'react';
import { createPortal } from 'react-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  Clock3,
  Coins,
  ArrowLeft,
  AlertTriangle,
  ArrowUpRight,
  FlaskConical,
  Search,
  ShieldCheck,
} from 'lucide-react';
import { Button, Input, PageLoading, Select, StudioQueryError } from '@/shared/ui';
import { defaultPageSize, DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import {
  fetchOtelOverview,
  fetchOtelTraceDetail,
  fetchObservationCalls,
  promoteTraceToEvalSuite,
  observationAgents,
  type ObservedAgent,
} from './client';
import { errorText } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { ObservationMetrics } from '../ObservationMetrics';
import './telemetry.css';
import { agentTitle, AgentRows, CallRows } from './TraceDirectory';
import { historicalCalls, historicalRoot, type TimelineRow } from './historicalCalls';
import { TraceTree } from './TraceTree';
import { builderAgentId } from '../builderDebug';

type InspectorTab = 'payload' | 'signals';

export function TelemetryObservabilityPanel({
  active,
  initialTraceId,
  toolbarHost,
  onHref,
}: {
  active: boolean;
  initialTraceId?: string;
  toolbarHost?: HTMLElement | null;
  onHref?: (href: string) => void;
}) {
  const scope = workbenchScope(useQueryClient());
  const [directory, setDirectory] = useState(true);
  const [agent, setAgent] = useState<ObservedAgent>();
  const [agentPage, setAgentPage] = useState(1);
  const [agentSize, setAgentSize] = useState(defaultPageSize);
  const [agentFilter, setAgentFilter] = useState('');
  const [agentSearch, setAgentSearch] = useState('');
  const [metricsOpen, setMetricsOpen] = useState(false);
  const [draft, setDraft] = useState('');
  const [search, setSearch] = useState('');
  const [status, setStatus] = useState('all');
  const [anomaliesOnly, setAnomaliesOnly] = useState(false);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(defaultPageSize);
  const [selectedTraceId, setSelectedTraceId] = useState('');
  const [selectedSpanId, setSelectedSpanId] = useState('');
  const [inspectorTab, setInspectorTab] = useState<InspectorTab>('payload');
  const [notice, setNotice] = useState('');
  const [promotedSuiteId, setPromotedSuiteId] = useState('');
  const [busy, setBusy] = useState(false);

  const resetSelection = useCallback((nextPage = 1) => {
    setPage(nextPage);
    setSelectedTraceId('');
    setSelectedSpanId('');
    setNotice('');
    setPromotedSuiteId('');
    setInspectorTab('payload');
  }, []);

  // The workbench keeps visited panels mounted. Re-entering the menu must not
  // restart requests for an old agent, trace or overview.
  useEffect(() => {
    if (active) return;
    setDirectory(true);
    setAgent(undefined);
    setMetricsOpen(false);
    resetSelection();
  }, [active, resetSelection]);

  const activeTraceId = initialTraceId || selectedTraceId;
  const showAgents = directory && !activeTraceId;
  const showCalls = !showAgents && !activeTraceId;
  const browsing = active && showAgents;
  const readingCalls = active && showCalls;

  useEffect(() => {
    if (!browsing || agentFilter.trim() === agentSearch) return;
    const timer = window.setTimeout(() => {
      setAgentSearch(agentFilter.trim());
      setAgentPage(1);
    }, 250);
    return () => window.clearTimeout(timer);
  }, [browsing, agentFilter, agentSearch]);

  // Text search reads the authorized trace shards. Avoid one scan per keystroke.
  useEffect(() => {
    if (!readingCalls || draft.trim() === search) return;
    const timer = window.setTimeout(() => {
      setSearch(draft.trim());
      resetSelection();
    }, 250);
    return () => window.clearTimeout(timer);
  }, [readingCalls, draft, search, resetSelection]);

  const groups = useQuery({
    queryKey: browsing ? ['otel-agents', ...scope, agentPage, agentSize, agentSearch] : ['otel-agents', 'inactive'],
    queryFn: ({signal}) => observationAgents(agentPage, agentSize, agentSearch, signal),
    enabled: browsing, retry: false, gcTime: 0,
  });
  const totalAgents = groups.isSuccess ? groups.data.total : 0;
  const lastAgentPage = Math.max(1, Math.ceil(totalAgents / agentSize));
  useEffect(() => {
    if (browsing && groups.isSuccess && agentPage > lastAgentPage) setAgentPage(lastAgentPage);
  }, [browsing, groups.isSuccess, agentPage, lastAgentPage]);
  const overview = useQuery({
    queryKey: browsing && metricsOpen ? ['otel-overview', ...scope] : ['otel-overview', 'inactive'],
    queryFn: ({signal}) => fetchOtelOverview(signal),
    enabled: browsing && metricsOpen, retry: false, gcTime: 0,
  });
  const traces = useQuery({
    queryKey: readingCalls
      ? ['otel-traces', ...scope, agent?.agent_id ?? (agent ? null : 'all-agents'), search, status, anomaliesOnly, page, pageSize]
      : ['otel-traces', 'inactive'],
    gcTime: 0,
    queryFn: ({signal}) => fetchObservationCalls({
      q: search, agentId:agent?.agent_id, status, hasAnomalies: anomaliesOnly, limit: pageSize, offset: (page - 1) * pageSize,
    }, signal),
    enabled: readingCalls, retry: false,
  });
  const currentList = active && traces.isSuccess ? traces.data : undefined;
  const lastPage = currentList && Math.max(1, Math.ceil(currentList.total / pageSize));
  useEffect(() => {
    if (lastPage && page > lastPage) resetSelection(lastPage);
  }, [lastPage, page, resetSelection]);
  const filtered = Boolean(search || status !== 'all' || anomaliesOnly);
  const detail = useQuery({
    queryKey: active && activeTraceId ? ['otel-trace-detail', ...scope, activeTraceId] : ['otel-trace-detail', 'inactive'],
    gcTime: 0,
    queryFn: ({signal}) => fetchOtelTraceDetail(activeTraceId, signal),
    enabled: active && Boolean(activeTraceId),
    retry: false,
  });
  const currentDetail = active && detail.isSuccess && detail.data.trace.trace_id === activeTraceId ? detail.data : undefined;
  const legacy = historicalRoot(currentDetail);
  const history = useQuery({
    queryKey: legacy ? ['otel-history', ...scope, legacy.trace_id, legacy.session_id, legacy.run_id] : ['otel-history','inactive'],
    queryFn: ({signal}) => historicalCalls(legacy!, signal),
    enabled: !!legacy, gcTime: 0, retry: false,
  });
  const spans: TimelineRow[] = legacy && history.isSuccess ? [legacy,...history.data] : currentDetail?.spans ?? [];
  const activeSpan = spans.find(s => s.span_id === selectedSpanId) ?? spans.find(s => !s.parent_span_id) ?? spans[0];

  function openCalls(item?: ObservedAgent) {
    setDirectory(false);
    setMetricsOpen(false);
    setAgent(item);
    setDraft('');
    setSearch('');
    setStatus('all');
    setAnomaliesOnly(false);
    resetSelection();
  }

  function back() {
    if (showCalls) { setDirectory(true); setAgent(undefined); }
    else if (initialTraceId) onHref?.('/observability');
    resetSelection(page);
  }

  function openTrace(id: string) {
    if (onHref) onHref('/observability?' + new URLSearchParams({trace:id}));
    else setSelectedTraceId(id);
    setSelectedSpanId('');
    setInspectorTab('payload');
  }

  function openDebug() {
    const trace = currentDetail?.trace;
    if (!trace) return;
    const query = new URLSearchParams({trace:trace.trace_id});
    if (trace.session_id) query.set('session', trace.session_id);
    if (trace.agent_id === builderAgentId) query.set('builder','1');
    onHref?.('/observability/debug?' + query);
  }

  const isPlatformTurn = activeSpan?.origin !== 'history' && activeSpan?.kind === 'agent' && !activeSpan.parent_span_id &&
    activeSpan.service_name === 'studio-agent-java' && activeSpan.name === 'invoke_agent';
  const handlePromoteToEval = async () => {
    if (!currentDetail) return;
    setBusy(true);
    setNotice('');
    setPromotedSuiteId('');
    try {
      const created = await promoteTraceToEvalSuite({
        traceId: currentDetail.trace.trace_id,
        applicationId: currentDetail.trace.agent_id || '00000000-0000-0000-0000-000000000000',
        suiteName: `Trace 回归 · ${currentDetail.trace.input_preview || currentDetail.trace.agent_name || currentDetail.trace.root_span_name}`,
      });
      setPromotedSuiteId(created.id);
      setNotice(`已挖掘为评测集「${created.name}」`);
    } catch (err) {
      setNotice(errorText(err));
    } finally {
      setBusy(false);
    }
  };

  const filters = (
    <>
      <label className="studio-search-field">
        <Search aria-hidden="true" />
        <Input type="search" aria-label="搜索链路" placeholder="搜索提问、回复或链路 ID"
          title="支持提问、回复、Trace ID、Session ID、Agent、工具和模型" autoComplete="off"
          value={draft}
          onChange={event => {
            setDraft(event.target.value);
            if (!event.target.value) { setSearch(''); resetSelection(); }
          }}
          onKeyDown={event => {
            if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
              setSearch(draft.trim());
              resetSelection();
            }
          }} />
      </label>
      <Select aria-label="按状态筛选 Trace" value={status}
        onValueChange={value => { setStatus(value); resetSelection(); }}>
        <option value="all">全部状态</option>
        <option value="ok">正常</option>
        <option value="error">异常</option>
      </Select>
      <Button className="obs-filter-chip" aria-pressed={anomaliesOnly}
        onClick={() => { setAnomaliesOnly(value => !value); resetSelection(); }}>
        <AlertTriangle aria-hidden="true" /> 仅看告警
      </Button>
    </>
  );
  const signalCount = (currentDetail?.evaluations.length ?? 0) + (currentDetail?.anomalies.length ?? 0);
  const controls = showAgents ? <label className="studio-search-field">
    <Search aria-hidden="true" />
    <Input type="search" aria-label="搜索智能体" placeholder="搜索智能体名称或 ID" value={agentFilter}
      onChange={event => setAgentFilter(event.target.value)}
      onKeyDown={event => {
        if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
          setAgentSearch(agentFilter.trim());
          setAgentPage(1);
        }
      }} />
  </label> : showCalls ? filters : null;
  return (
    <div className="obs-stage">
      {active && controls && (toolbarHost ? createPortal(controls,toolbarHost)
        : <div className="studio-content-toolbar">{controls}</div>)}
      {browsing && metricsOpen && (overview.isSuccess ? <ObservationMetrics overview={overview.data}/>
        : overview.isError ? <StudioQueryError error={overview.error} retry={() => overview.refetch()}/>
        : <PageLoading label="正在读取概览…"/>)}
      {activeTraceId && <div className="ot-context ot-back">
        <Button variant="ghost" size="sm" onClick={back}><ArrowLeft size={15}/>{directory ? '智能体' : '调用记录'}</Button>
        <span>/</span><h3>调用详情</h3>
        {currentDetail && <span>{agentTitle(agent?.agent_id && agent.agent_id === currentDetail.trace.agent_id ? agent : currentDetail.trace)}</span>}
        {currentDetail?.trace.session_id && onHref && currentDetail.trace.service_name === 'studio-agent-java' &&
          <Button variant="outline" size="sm" onClick={openDebug}>打开 Debug <ArrowUpRight size={14}/></Button>}
      </div>}
      {notice && (
        <div className={`obs-banner ${promotedSuiteId ? 'obs-banner--ok' : 'obs-banner--err'}`} role={promotedSuiteId ? 'status' : 'alert'}>
          <span>{notice}</span>
          {promotedSuiteId && onHref && (
            <Button
              variant="outline"
              onClick={() => onHref(`/evaluations?suite=${encodeURIComponent(promotedSuiteId)}`)}
            >
              前往评测中心运行 <ArrowUpRight />
            </Button>
          )}
        </div>
      )}

      {showAgents ? <section className="ot-directory" aria-label="智能体列表">
        <header className="ot-context">
          <h3>智能体 {groups.isSuccess && <span className="obs-count-badge">{totalAgents}</span>}</h3>
          <Button variant="ghost" size="sm" onClick={() => openCalls()}>全部调用 <ArrowUpRight size={14}/></Button>
          <Button variant="ghost" size="sm" aria-expanded={metricsOpen} onClick={() => setMetricsOpen(open => !open)}>
            <Activity size={14}/>{metricsOpen ? '收起概览' : '查看概览'}
          </Button>
        </header>
        {groups.isError ? <StudioQueryError error={groups.error} retry={() => groups.refetch()}/>
          : !groups.isSuccess ? <PageLoading label="正在读取智能体…"/>
          : groups.data.items.length ? <AgentRows key={agentPage + '/' + agentSize} open={openCalls} items={groups.data.items}/>
          : <div className="obs-empty">{agentSearch ? '没有符合条件的智能体' : '暂无链路记录'}</div>}
        {groups.isSuccess && <DirectoryPagination label="智能体" total={totalAgents} page={agentPage} pageSize={agentSize}
          loading={groups.isFetching} onPage={setAgentPage} onPageSize={size => { setAgentSize(size); setAgentPage(1); }}/>}
      </section> : showCalls ? <section className="ot-directory" aria-label="调用记录">
        <header className="ot-context">
          <Button variant="ghost" size="sm" onClick={back}><ArrowLeft size={15}/>智能体</Button>
          <span>/</span><h3>{agent ? agentTitle(agent) : '全部调用'}</h3>
          {agent?.agent_id && <span>{agent.agent_id}</span>}
        </header>
        {traces.isError ? <StudioQueryError error={traces.error} busy={traces.isFetching} retry={() => traces.refetch()}/>
          : !currentList ? <PageLoading label="正在读取调用记录…" />
          : !currentList.items.length ? <div className="studio-empty-inline obs-no-traces" role="status">
            <Activity aria-hidden="true" />
            <h2>{filtered ? '没有符合条件的链路' : '暂无链路记录'}</h2>
            {filtered && <Button onClick={() => openCalls(agent)}>清除筛选</Button>}
          </div> : <CallRows key={page + '/' + pageSize} items={currentList.items} open={openTrace}/>}
        {currentList && <DirectoryPagination label="Trace" total={currentList.total}
          page={page} pageSize={pageSize} loading={traces.isFetching}
          onPage={resetSelection} onPageSize={size => { setPageSize(size); resetSelection(); }} />}
      </section> : <>
          {detail.isError ? (
            <StudioQueryError error={detail.error} busy={detail.isFetching} label="重试读取链路详情"
              retry={() => detail.refetch()}/>
          ) : <div className="obs-detail-area">
            <section className="obs-waterfall-pane" aria-label="Span 瀑布时间轴">
              <div className="obs-col-head">
                <div className="obs-col-head__title">
                  <h3>
                    {currentDetail
                      ? currentDetail.trace.input_preview || currentDetail.trace.agent_name || currentDetail.trace.root_span_name
                      : '执行瀑布时间轴'}
                  </h3>
                  {currentDetail && (
                    <span className="obs-trace-meta-inline">
                      <code title={currentDetail.trace.trace_id}>Trace ID {currentDetail.trace.trace_id}</code>
                      {currentDetail.trace.session_id && (
                        <code title={currentDetail.trace.session_id}>Session ID {currentDetail.trace.session_id}</code>
                      )}
                      <span><Clock3 />{currentDetail.trace.duration_ms.toFixed(0)} ms</span>
                      <span>{currentDetail.trace.total_tokens.toLocaleString()} Token</span>
                      {legacy ? <span>{history.isFetching ? '正在匹配历史执行记录…' : history.data?.length
                        ? '历史记录 · 模型 ' + history.data.filter(c=>c.kind === 'llm').length + ' 次 · 工具 ' + history.data.filter(c=>c.kind === 'tool').length + ' 次'
                        : '仅记录入口 Span'}</span>
                        : <span>模型 {currentDetail.trace.llm_call_count} 次 · 工具 {currentDetail.trace.tool_call_count} 次 · 委派 {currentDetail.trace.handoff_count} 次</span>}
                      <span><Coins />${currentDetail.trace.cost_usd.toFixed(5)}</span>
                    </span>
                  )}
                </div>
                {currentDetail && (
                  <Button variant="outline" disabled={busy} onClick={() => void handlePromoteToEval()}>
                    <FlaskConical /> 挖掘为评测用例
                  </Button>
                )}
              </div>

              {currentDetail
                ? <TraceTree key={activeTraceId} spans={spans} selected={activeSpan?.span_id}
                    select={id => {setSelectedSpanId(id); setInspectorTab('payload');}}/>
                : <PageLoading label="正在读取链路详情…"/>}
            </section>

            <section className="obs-inspector-pane" aria-label="Span 与评测检查器">
              <div className="obs-inspector-bar">
                <div className="obs-inspector-tabs" role="tablist" aria-label="检查器视图">
                  {([
                    ['payload', '正文与推理'],
                    ['signals', `评测与告警 (${signalCount})`],
                  ] as const).map(([id, label]) => (
                    <button
                      key={id}
                      type="button"
                      role="tab"
                      aria-selected={inspectorTab === id}
                      className={inspectorTab === id ? 'is-active' : ''}
                      onClick={() => setInspectorTab(id)}
                    >
                      {label}
                    </button>
                  ))}
                </div>
                {activeSpan && !activeSpan.origin && activeSpan.redacted_fields > 0 && (
                  <span className="obs-tag obs-tag--warn">
                    <ShieldCheck aria-hidden="true" /> 脱敏 {activeSpan.redacted_fields}
                  </span>
                )}
              </div>

              <div className="obs-col-scroll" key={activeSpan?.span_id}>
                {activeSpan ? (
                  <div className="obs-inspector-content">
                    {inspectorTab === 'payload' && (
                      <>
                        <dl className="obs-fact-strip">
                          <div>
                            <dt>{activeSpan.origin ? '历史执行记录' : 'Span'}</dt>
                            <dd>{activeSpan.name}</dd>
                          </div>
                          <div>
                            <dt>类型 / 规范</dt>
                            <dd>{activeSpan.kind} · {activeSpan.origin ? 'Debug' : activeSpan.source_standard}</dd>
                          </div>
                          <div>
                            <dt>模型 / 工具</dt>
                            <dd>{activeSpan.model || activeSpan.tool_name || '—'}</dd>
                          </div>
                          <div>
                            <dt>Token / 耗时</dt>
                            <dd>
                              {activeSpan.origin ? '—' : activeSpan.input_tokens + '/' + activeSpan.output_tokens} · {activeSpan.duration_ms.toFixed(0)}ms
                            </dd>
                          </div>
                        </dl>

                        {activeSpan.origin || (!isPlatformTurn && activeSpan.service_name === 'studio-agent-java' &&
                          !activeSpan.input_preview && !activeSpan.output_preview) ? <div className="ot-detail-label">
                            {activeSpan.status === 'error' ? '失败' : activeSpan.status === 'ok' ? '已返回' : '状态未知'}
                          </div> : <div className="obs-io-grid">
                          <div className="obs-io-box">
                            <span className="obs-io-box__label">{isPlatformTurn ? '本轮提问（已脱敏）' : '输入内容（已脱敏）'}</span>
                            <pre className="obs-pre">{activeSpan.input_preview || '未采集或为空'}</pre>
                          </div>
                          <div className="obs-io-box">
                            <span className="obs-io-box__label">{isPlatformTurn ? '最终回复（已脱敏）' : '输出内容（已脱敏）'}</span>
                            <pre className="obs-pre">{activeSpan.output_preview || '未采集或为空'}</pre>
                          </div>
                        </div>}

                        {!activeSpan.origin && activeSpan.reasoning_preview && (
                          <div className="obs-io-box">
                            <span className="obs-io-box__label">推理 / Thinking</span>
                            <pre className="obs-pre">{activeSpan.reasoning_preview}</pre>
                          </div>
                        )}
                      </>
                    )}

                    {inspectorTab === 'signals' && (
                      <div className="obs-signal-list">
                        {currentDetail?.anomalies.map((anom) => (
                          <div
                            key={anom.id}
                            className={`obs-signal-item ${
                              anom.severity === 'critical' ? 'obs-signal-item--err' : 'obs-signal-item--warn'
                            }`}
                          >
                            <strong>[{anom.severity.toUpperCase()}] {anom.title}</strong>
                            <span>{anom.description}</span>
                          </div>
                        ))}
                        {currentDetail?.evaluations.map((ev) => (
                          <div
                            key={ev.id}
                            className={`obs-signal-item ${
                              ev.passed === false ? 'obs-signal-item--err' : 'obs-signal-item--ok'
                            }`}
                          >
                            <strong>
                              {ev.name} ·{' '}
                              {ev.score_value != null
                                ? `${(ev.score_value * 100).toFixed(1)}%`
                                : ev.score_label ?? '—'}
                            </strong>
                            {ev.explanation && <span>{ev.explanation}</span>}
                          </div>
                        ))}
                        {!currentDetail?.anomalies.length && !currentDetail?.evaluations.length && (
                          <div className="obs-empty">
                            <span>该 Trace 暂无异常告警或关联评测评分。</span>
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                ) : (
                  <div className="obs-empty">
                    <span>暂无 Span 详情</span>
                  </div>
                )}
              </div>
            </section>
          </div>}
      </>}
    </div>
  );
}
