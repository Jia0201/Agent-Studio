import { useEffect, useMemo, useState } from 'react';
import { createPortal } from 'react-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  Clock3,
  Coins,
  LockKeyhole,
  AlertTriangle,
  ArrowUpRight,
  FlaskConical,
  Search,
  ShieldCheck,
} from 'lucide-react';
import { Button, Input, Select, StudioQueryError } from '@/shared/ui';
import {
  fetchOtelOverview,
  fetchOtelTraceDetail,
  fetchOtelTraces,
  promoteTraceToEvalSuite,
  type OtelSpanRecord,
} from './client';
import { errorText } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { ObservationMetrics } from '../ObservationMetrics';
import './telemetry.css';

function spanDepth(span: OtelSpanRecord, spans: OtelSpanRecord[], seen = new Set<string>()): number {
  if (!span.parent_span_id || seen.has(span.span_id)) return 0;
  seen.add(span.span_id);
  const parent = spans.find((item) => item.span_id === span.parent_span_id);
  return parent ? 1 + spanDepth(parent, spans, seen) : 0;
}

type InspectorTab = 'payload' | 'signals';

export function TelemetryObservabilityPanel({
  active,
  refreshSignal,
  initialTraceId,
  toolbarHost,
  onHref,
}: {
  active: boolean;
  refreshSignal: number;
  initialTraceId?: string;
  toolbarHost?: HTMLElement | null;
  onHref?: (href: string) => void;
}) {
  const scope = workbenchScope(useQueryClient());
  const [draft, setDraft] = useState('');
  const [search, setSearch] = useState('');
  const [status, setStatus] = useState('all');
  const [anomaliesOnly, setAnomaliesOnly] = useState(false);
  const [selectedTraceId, setSelectedTraceId] = useState('');
  const [selectedSpanId, setSelectedSpanId] = useState('');
  const [inspectorTab, setInspectorTab] = useState<InspectorTab>('payload');
  const [notice, setNotice] = useState('');
  const [promotedSuiteId, setPromotedSuiteId] = useState('');
  const [busy, setBusy] = useState(false);

  // Text search reads the authorized trace shards. Avoid one scan per keystroke.
  useEffect(() => {
    if (!active || draft.trim() === search) return;
    const timer = window.setTimeout(() => {
      setSearch(draft.trim());
      setSelectedTraceId('');
      setSelectedSpanId('');
    }, 250);
    return () => window.clearTimeout(timer);
  }, [active, draft, search]);

  const overview = useQuery({
    queryKey: ['otel-overview', ...scope, refreshSignal],
    queryFn: fetchOtelOverview,
    enabled: active,
    retry: false,
  });

  // The parent keeps hidden tabs mounted. Detach observers so gcTime can discard their previews.
  const traces = useQuery({
    queryKey: active ? ['otel-traces', ...scope, search, status, anomaliesOnly, refreshSignal] : ['otel-traces', 'inactive'],
    gcTime: 0,
    queryFn: () => fetchOtelTraces({ q: search, status, hasAnomalies: anomaliesOnly }),
    enabled: active,
    retry: false,
  });

  // Never render a previous successful response after access is revoked.
  const currentList = active && traces.isSuccess ? traces.data : undefined;
  const filtered = Boolean(search || status !== 'all' || anomaliesOnly);
  const activeTraceId = selectedTraceId || (!filtered && initialTraceId) || currentList?.items[0]?.trace_id || '';
  const detail = useQuery({
    queryKey: active ? ['otel-trace-detail', ...scope, activeTraceId, refreshSignal] : ['otel-trace-detail', 'inactive'],
    gcTime: 0,
    queryFn: () => fetchOtelTraceDetail(activeTraceId),
    enabled: active && Boolean(activeTraceId),
    retry: false,
  });

  const currentDetail = active && !traces.isError && detail.isSuccess ? detail.data : undefined;
  const spans = currentDetail?.spans ?? [];
  const activeSpan = useMemo(
    () => spans.find((s) => s.span_id === selectedSpanId) ?? spans[0],
    [spans, selectedSpanId]
  );

  const isPlatformTurn = activeSpan?.kind === 'agent' && !activeSpan.parent_span_id &&
    activeSpan.service_name === 'studio-agent-java' && activeSpan.name === 'invoke_agent';
  const traceRange = useMemo(() => {
    if (!spans.length) return { start: 0, total: 1 };
    const start = Math.min(...spans.map((s) => s.start_time_ms));
    const end = Math.max(...spans.map((s) => s.end_time_ms));
    return { start, total: Math.max(1, end - start) };
  }, [spans]);

  const handlePromoteToEval = async () => {
    if (!currentDetail) return;
    setBusy(true);
    setNotice('');
    setPromotedSuiteId('');
    try {
      const created = await promoteTraceToEvalSuite({
        traceId: currentDetail.trace.trace_id,
        applicationId: currentDetail.trace.agent_id || '00000000-0000-0000-0000-000000000000',
        suiteName: `Trace 回归 · ${currentDetail.trace.agent_name || currentDetail.trace.root_span_name}`,
      });
      setPromotedSuiteId(created.id);
      setNotice(`已挖掘为评测集「${created.name}」`);
    } catch (err) {
      setNotice(errorText(err));
    } finally {
      setBusy(false);
    }
  };

  function resetSelection() {
    setSelectedTraceId('');
    setSelectedSpanId('');
  }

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

  return (
    <div className="obs-stage">
      {active && (toolbarHost
        ? createPortal(filters, toolbarHost)
        : <div className="studio-content-toolbar">{filters}</div>)}
      {overview.error && !traces.error && (
        <div className="obs-banner obs-banner--query" role="alert">{errorText(overview.error)}</div>
      )}
      <ObservationMetrics overview={overview.data} />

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

      {traces.isError ? (
        <StudioQueryError error={traces.error} retry={() => Promise.all([overview.refetch(), traces.refetch()])} />
      ) : !activeTraceId && !currentList?.items.length ? (
        <div className="studio-empty-inline obs-no-traces" role="status">
          <Activity aria-hidden="true" />
          {traces.isPending ? <p>正在读取链路…</p> : filtered ? <>
            <h2>没有符合条件的链路</h2>
            <p>调整关键词、状态或告警筛选后重试。</p>
            <Button onClick={() => { setDraft(''); setSearch(''); setStatus('all'); setAnomaliesOnly(false); resetSelection(); }}>
              清除筛选
            </Button>
          </> : <>
            <h2>暂无链路记录</h2>
            <p>当前工作空间采集到的运行链路会显示在这里。</p>
          </>}
        </div>
      ) : (
        <div className="obs-workbench__split">
          <aside className="obs-trace-col" aria-label="Trace 列表">
            <div className="obs-col-head">
              <h3>Trace 列表 <span className="obs-count-badge">{currentList?.total ?? '—'}</span></h3>
              <span className="obs-readonly"><LockKeyhole aria-hidden="true" /> 观测只读</span>
            </div>
            <div className="obs-col-scroll">
              {traces.isPending && <div className="obs-empty" role="status">正在读取链路…</div>}
              {(currentList?.items ?? []).map((item) => (
                <button
                  key={item.trace_id}
                  aria-pressed={item.trace_id === activeTraceId}
                  title={item.trace_id}
                  type="button"
                  className={`obs-trace-row ${item.trace_id === activeTraceId ? 'is-selected' : ''}`}
                  onClick={() => {
                    setSelectedTraceId(item.trace_id);
                    setSelectedSpanId('');
                  }}
                >
                  <div className="obs-trace-row__line1">
                    <span className={`obs-dot obs-dot--${item.status}`}>
                      <span className="sr-only">{{ ok: '正常', error: '异常', running: '运行中', unset: '状态未知' }[item.status]}</span>
                    </span>
                    <strong className="obs-trace-row__name">
                      {(!detail.isError && item.input_preview) || item.agent_name || item.root_span_name}
                    </strong>
                    <span className="obs-trace-row__dur">{item.duration_ms.toFixed(0)}ms</span>
                  </div>
                  <div className="obs-trace-row__line2">
                    <span className="obs-trace-row__sub">
                      {!detail.isError && item.input_preview && (item.agent_name || item.root_span_name) + ' · '}
                      {item.primary_model || item.service_name} · {item.total_tokens.toLocaleString()} Token
                    </span>
                    {item.anomaly_count > 0 ? (
                      <span className="obs-tag obs-tag--warn">{item.anomaly_count} 告警</span>
                    ) : item.avg_evaluation_score != null ? (
                      <span className="obs-tag obs-tag--ok">
                        {(item.avg_evaluation_score * 100).toFixed(0)}%
                      </span>
                    ) : null}
                  </div>
                </button>
              ))}
              {traces.isSuccess && !currentList?.items?.length && (
                <div className="obs-empty">
                  <Activity aria-hidden="true" />
                  <strong>暂无链路记录</strong>
                  <span>当前工作空间采集到的运行链路会显示在这里。</span>
                </div>
              )}
            </div>
          </aside>

          <div className="obs-detail-area">
            <section className="obs-waterfall-pane" aria-label="Span 瀑布时间轴">
              <div className="obs-col-head">
                <div className="obs-col-head__title">
                  <h3>
                    {currentDetail
                      ? currentDetail.trace.agent_name || currentDetail.trace.root_span_name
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

              {currentDetail ? (
                <div className="obs-col-scroll obs-timeline">
                  <div className="obs-ruler">
                    <span>Span 调用树</span>
                    <div className="obs-ruler__ticks">
                      <span>0ms</span>
                      <span>{Math.round(traceRange.total * 0.5)}ms</span>
                      <span>{Math.round(traceRange.total)}ms</span>
                    </div>
                    <span className="obs-align-right">耗时</span>
                  </div>

                  {spans.map((span) => {
                    const offsetPct = ((span.start_time_ms - traceRange.start) / traceRange.total) * 100;
                    const widthPct = Math.max(2, (span.duration_ms / traceRange.total) * 100);
                    const depth = spanDepth(span, spans);
                    return (
                      <button
                        key={span.span_id}
                        aria-pressed={activeSpan?.span_id === span.span_id}
                        title={span.name}
                        type="button"
                        className={`obs-span-row ${activeSpan?.span_id === span.span_id ? 'is-selected' : ''}`}
                        onClick={() => setSelectedSpanId(span.span_id)}
                      >
                        <span className="obs-span-name" style={{ paddingLeft: `min(${depth * 16}px, 30%)` }}>
                          <span className={`obs-kind obs-kind--${span.kind}`}>{span.kind}</span>
                          <strong>{span.name}</strong>
                        </span>
                        <span className="obs-bar-track">
                          <span
                            className={`obs-bar ${
                              span.status === 'error' ? 'obs-bar--error' : `obs-bar--${span.kind}`
                            }`}
                            style={{
                              left: `${Math.min(97, offsetPct)}%`,
                              width: `${Math.min(100 - offsetPct, widthPct)}%`,
                            }}
                          />
                        </span>
                        <span className="obs-span-dur">{span.duration_ms.toFixed(0)}ms</span>
                      </button>
                    );
                  })}
                </div>
              ) : (
                <div className="obs-empty">
                  <span role={detail.isError ? 'alert' : 'status'}>{detail.isError ? errorText(detail.error) : '正在读取链路详情…'}</span>
                </div>
              )}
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
                {activeSpan && activeSpan.redacted_fields > 0 && (
                  <span className="obs-tag obs-tag--warn">
                    <ShieldCheck aria-hidden="true" /> 脱敏 {activeSpan.redacted_fields}
                  </span>
                )}
              </div>

              <div className="obs-col-scroll">
                {activeSpan ? (
                  <div className="obs-inspector-content">
                    {inspectorTab === 'payload' && (
                      <>
                        <dl className="obs-fact-strip">
                          <div>
                            <dt>Span</dt>
                            <dd>{activeSpan.name}</dd>
                          </div>
                          <div>
                            <dt>类型 / 规范</dt>
                            <dd>{activeSpan.kind} · {activeSpan.source_standard}</dd>
                          </div>
                          <div>
                            <dt>模型 / 工具</dt>
                            <dd>{activeSpan.model || activeSpan.tool_name || '—'}</dd>
                          </div>
                          <div>
                            <dt>Token / 耗时</dt>
                            <dd>
                              {activeSpan.input_tokens}/{activeSpan.output_tokens} · {activeSpan.duration_ms.toFixed(0)}ms
                            </dd>
                          </div>
                        </dl>

                        <div className="obs-io-grid">
                          <div className="obs-io-box">
                            <span className="obs-io-box__label">{isPlatformTurn ? '本轮提问（已脱敏）' : '输入内容（已脱敏）'}</span>
                            <pre className="obs-pre">{activeSpan.input_preview || '未采集或为空'}</pre>
                          </div>
                          <div className="obs-io-box">
                            <span className="obs-io-box__label">{isPlatformTurn ? '最终回复（已脱敏）' : '输出内容（已脱敏）'}</span>
                            <pre className="obs-pre">{activeSpan.output_preview || '未采集或为空'}</pre>
                          </div>
                        </div>

                        {activeSpan.reasoning_preview && (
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
                    <span>点击上方任意 Span 查看输入输出、评测与告警</span>
                  </div>
                )}
              </div>
            </section>
          </div>
        </div>
      )}
    </div>
  );
}
