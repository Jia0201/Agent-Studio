import { useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  AlertTriangle,
  ArrowUpRight,
  FlaskConical,
  Play,
  Search,
  ShieldCheck,
  Terminal,
} from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle } from '@/shared/ui';
import {
  fetchOtelOverview,
  fetchOtelTraceDetail,
  fetchOtelTraces,
  fetchOtlpSnippets,
  promoteTraceToEvalSuite,
  sendDemoOtlpTrace,
  type OtelSpanRecord,
} from './client';
import './telemetry.css';

function spanDepth(span: OtelSpanRecord, spans: OtelSpanRecord[], seen = new Set<string>()): number {
  if (!span.parent_span_id || seen.has(span.span_id)) return 0;
  seen.add(span.span_id);
  const parent = spans.find((item) => item.span_id === span.parent_span_id);
  return parent ? 1 + spanDepth(parent, spans, seen) : 0;
}

type InspectorTab = 'payload' | 'attributes' | 'signals';

export function TelemetryObservabilityPanel({
  active,
  refreshSignal,
  initialTraceId,
  onHref,
}: {
  active: boolean;
  refreshSignal: number;
  initialTraceId?: string;
  onHref?: (href: string) => void;
}) {
  const queryClient = useQueryClient();
  const [search, setSearch] = useState('');
  const [status, setStatus] = useState<'all' | 'ok' | 'error'>('all');
  const [anomaliesOnly, setAnomaliesOnly] = useState(false);
  const [selectedTraceId, setSelectedTraceId] = useState(initialTraceId ?? '');
  const [selectedSpanId, setSelectedSpanId] = useState('');
  const [inspectorTab, setInspectorTab] = useState<InspectorTab>('payload');
  const [snippetsOpen, setSnippetsOpen] = useState(false);
  const [notice, setNotice] = useState('');
  const [promotedSuiteId, setPromotedSuiteId] = useState('');
  const [busy, setBusy] = useState(false);

  const overview = useQuery({
    queryKey: ['otel-overview', refreshSignal],
    queryFn: fetchOtelOverview,
    enabled: active,
    retry: false,
  });

  const traces = useQuery({
    queryKey: ['otel-traces', search, status, anomaliesOnly, refreshSignal],
    queryFn: () => fetchOtelTraces({ q: search, status, hasAnomalies: anomaliesOnly }),
    enabled: active,
    retry: false,
  });

  const activeTraceId = selectedTraceId || initialTraceId || traces.data?.items[0]?.trace_id || '';
  const detail = useQuery({
    queryKey: ['otel-trace-detail', activeTraceId, refreshSignal],
    queryFn: () => fetchOtelTraceDetail(activeTraceId),
    enabled: active && Boolean(activeTraceId),
    retry: false,
  });

  const snippets = useQuery({
    queryKey: ['otel-snippets'],
    queryFn: fetchOtlpSnippets,
    enabled: snippetsOpen,
    retry: false,
  });

  const spans = detail.data?.spans ?? [];
  const activeSpan = useMemo(
    () => spans.find((s) => s.span_id === selectedSpanId) ?? spans[0],
    [spans, selectedSpanId]
  );

  const traceRange = useMemo(() => {
    if (!spans.length) return { start: 0, total: 1 };
    const start = Math.min(...spans.map((s) => s.start_time_ms));
    const end = Math.max(...spans.map((s) => s.end_time_ms));
    return { start, total: Math.max(1, end - start) };
  }, [spans]);

  const tokenShares = useMemo(() => {
    const t = overview.data?.tokens;
    if (!t || t.total <= 0) return { inPct: 0, outPct: 0, cachePct: 0, reasonPct: 0 };
    const denom = Math.max(1, t.input + t.output + t.cache_read + t.reasoning);
    return {
      inPct: (t.input / denom) * 100,
      outPct: (t.output / denom) * 100,
      cachePct: (t.cache_read / denom) * 100,
      reasonPct: (t.reasoning / denom) * 100,
    };
  }, [overview.data]);

  const handleSendDemo = async () => {
    setBusy(true);
    setNotice('');
    setPromotedSuiteId('');
    try {
      await sendDemoOtlpTrace();
      await queryClient.invalidateQueries({ queryKey: ['otel-overview'] });
      await queryClient.invalidateQueries({ queryKey: ['otel-traces'] });
      setNotice('已通过标准 OTLP/HTTP 写入一条示例 Trace（含 Agent、LLM 与 Tool Span）。');
    } catch (err) {
      setNotice(err instanceof Error ? err.message : '写入示例 Trace 失败');
    } finally {
      setBusy(false);
    }
  };

  const handlePromoteToEval = async () => {
    if (!detail.data) return;
    setBusy(true);
    setNotice('');
    setPromotedSuiteId('');
    try {
      const created = await promoteTraceToEvalSuite({
        traceId: detail.data.trace.trace_id,
        applicationId: detail.data.trace.agent_id || '00000000-0000-0000-0000-000000000000',
        suiteName: `Trace 回归 · ${detail.data.trace.agent_name || detail.data.trace.root_span_name}`,
      });
      setPromotedSuiteId(created.id);
      setNotice(`已挖掘为评测集「${created.name}」`);
    } catch (err) {
      setNotice(
        err instanceof Error
          ? err.message
          : '转为评测集失败，请确认 studio-eval (18117) 已启动'
      );
    } finally {
      setBusy(false);
    }
  };

  const serviceOffline = overview.isError && traces.isError;
  const signalCount = (detail.data?.evaluations.length ?? 0) + (detail.data?.anomalies.length ?? 0);

  return (
    <div className="obs-stage">
      {/* Compact service offline notice */}
      {serviceOffline && (
        <div className="obs-banner obs-banner--err" role="alert">
          <div className="obs-banner__text">
            <strong>可观测服务（18116）未连接</strong>
            <span>
              请先在 <code>project/</code> 下启动 Java 服务：
              <code>java -jar studio-observability/target/studio-observability-0.1.0.jar</code>
            </span>
          </div>
          <Button variant="outline" onClick={() => setSnippetsOpen(true)}>
            接入指引
          </Button>
        </div>
      )}

      {/* Compact single-strip KPI ribbon (hairline divided, no heavy card soup) */}
      {overview.data?.latency_ms && overview.data?.tokens && (
        <section className="obs-kpi-ribbon" aria-label="可观测遥测概览">
          <div className="obs-kpi-cell">
            <span className="obs-kpi-cell__label">链路与延迟</span>
            <div className="obs-kpi-cell__main">
              <strong>{overview.data.total_traces}</strong>
              <span className="obs-kpi-cell__unit">Traces · {overview.data.total_spans} Spans</span>
            </div>
            <div className="obs-kpi-cell__meta">
              <span>P50 <b>{overview.data.latency_ms.p50.toFixed(0)}ms</b></span>
              <span>P95 <b>{overview.data.latency_ms.p95.toFixed(0)}ms</b></span>
              <span>P99 <b>{overview.data.latency_ms.p99.toFixed(0)}ms</b></span>
            </div>
          </div>

          <div className="obs-kpi-cell">
            <span className="obs-kpi-cell__label">Token 与估算成本</span>
            <div className="obs-kpi-cell__main">
              <strong>{overview.data.tokens.total.toLocaleString()}</strong>
              <span className="obs-kpi-cell__unit">${overview.data.total_cost_usd.toFixed(4)}</span>
            </div>
            <div className="obs-token-bar" aria-label="Token 构成比例">
              <span className="obs-token-seg--in" style={{ width: `${tokenShares.inPct}%` }} />
              <span className="obs-token-seg--out" style={{ width: `${tokenShares.outPct}%` }} />
              <span className="obs-token-seg--cache" style={{ width: `${tokenShares.cachePct}%` }} />
              <span className="obs-token-seg--reason" style={{ width: `${tokenShares.reasonPct}%` }} />
            </div>
            <div className="obs-kpi-cell__meta">
              <span>入 {overview.data.tokens.input.toLocaleString()}</span>
              <span>出 {overview.data.tokens.output.toLocaleString()}</span>
              <span>缓存 {overview.data.tokens.cache_read.toLocaleString()}</span>
            </div>
          </div>

          <div className="obs-kpi-cell">
            <span className="obs-kpi-cell__label">异常告警</span>
            <div className="obs-kpi-cell__main">
              <strong className={overview.data.anomalies.critical > 0 ? 'is-danger' : ''}>
                {overview.data.anomalies.total}
              </strong>
              <span className="obs-kpi-cell__unit">
                错误率 {(overview.data.error_rate * 100).toFixed(1)}%
              </span>
            </div>
            <div className="obs-kpi-cell__meta">
              <span>严重 <b>{overview.data.anomalies.critical}</b></span>
              <span>警告 <b>{overview.data.anomalies.warning}</b></span>
              <span>脱敏 <b>{overview.data.anomalies.info}</b></span>
            </div>
          </div>

          <div className="obs-kpi-cell">
            <span className="obs-kpi-cell__label">在线评测均分</span>
            <div className="obs-kpi-cell__main">
              <strong>
                {overview.data.evaluations.avg_score == null
                  ? '—'
                  : `${(overview.data.evaluations.avg_score * 100).toFixed(1)}%`}
              </strong>
              <span className="obs-kpi-cell__unit">{overview.data.evaluations.total} 条评分</span>
            </div>
            <div className="obs-kpi-cell__meta">
              <span>{overview.data.total_llm_calls} LLM · {overview.data.total_tool_calls} Tools</span>
            </div>
          </div>
        </section>
      )}

      {/* Action notice (when demo trace sent or promoted to eval) */}
      {notice && (
        <div className="obs-banner obs-banner--ok" role="status">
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

      {/* Unified Workbench Container: integrated filter bar + clean hairline-split layout */}
      <div className="obs-workbench">
        <div className="obs-workbench__toolbar">
          <label className="obs-search-field">
            <Search aria-hidden="true" />
            <input
              aria-label="搜索 OTel Trace"
              placeholder="搜索 Trace ID、Agent、工具或模型…"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
          </label>

          <div className="obs-status-pills" role="group" aria-label="按状态筛选 Trace">
            {([
              ['all', '全部'],
              ['ok', '正常'],
              ['error', '异常'],
            ] as const).map(([val, label]) => (
              <button
                key={val}
                type="button"
                className={status === val ? 'is-active' : ''}
                onClick={() => setStatus(val)}
              >
                {label}
              </button>
            ))}
          </div>

          <button
            type="button"
            className={`obs-filter-chip ${anomaliesOnly ? 'is-active' : ''}`}
            aria-pressed={anomaliesOnly}
            onClick={() => setAnomaliesOnly((v) => !v)}
          >
            <AlertTriangle aria-hidden="true" /> 仅看告警
          </button>

          <span className="obs-spacer" />

          <span className={`obs-status-indicator ${serviceOffline ? 'is-offline' : ''}`}>
            <i />
            {serviceOffline ? '18116 离线' : 'OTel 18116 在线'}
          </span>

          <Button variant="outline" onClick={() => setSnippetsOpen(true)}>
            <Terminal /> 接入配置
          </Button>
          <Button disabled={busy} onClick={() => void handleSendDemo()}>
            <Play /> 写入示例 Trace
          </Button>
        </div>

        <div className="obs-workbench__split">
          {/* Left Column: Clean 2-line Trace Stream */}
          <aside className="obs-trace-col" aria-label="OTel Trace 列表">
            <div className="obs-col-head">
              <h3>Trace 列表</h3>
              <span className="obs-count-badge">{traces.data?.total ?? 0}</span>
            </div>
            <div className="obs-col-scroll">
              {(traces.data?.items ?? []).map((item) => (
                <button
                  key={item.trace_id}
                  type="button"
                  className={`obs-trace-row ${item.trace_id === activeTraceId ? 'is-selected' : ''}`}
                  onClick={() => {
                    setSelectedTraceId(item.trace_id);
                    setSelectedSpanId('');
                  }}
                >
                  <div className="obs-trace-row__line1">
                    <span className={`obs-dot obs-dot--${item.status}`} />
                    <strong className="obs-trace-row__name">
                      {item.agent_name || item.root_span_name}
                    </strong>
                    <span className="obs-trace-row__dur">{item.duration_ms.toFixed(0)}ms</span>
                  </div>
                  <div className="obs-trace-row__line2">
                    <span className="obs-trace-row__sub">
                      {item.primary_model || item.service_name} · {item.total_tokens.toLocaleString()} tok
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
              {!traces.isPending && !(traces.data?.items?.length) && (
                <div className="obs-empty">
                  <Activity aria-hidden="true" />
                  <strong>暂无链路记录</strong>
                  <span>点击右上角「写入示例 Trace」或通过 OTLP 上报数据。</span>
                </div>
              )}
            </div>
          </aside>

          {/* Right Workspace: Waterfall + Span Inspector */}
          <div className="obs-detail-area">
            {/* Waterfall Pane */}
            <section className="obs-waterfall-pane" aria-label="Span 瀑布时间轴">
              <div className="obs-col-head">
                <div className="obs-col-head__title">
                  <h3>
                    {detail.data
                      ? detail.data.trace.agent_name || detail.data.trace.root_span_name
                      : '执行瀑布时间轴'}
                  </h3>
                  {detail.data && (
                    <span className="obs-trace-meta-inline">
                      <code>{detail.data.trace.trace_id.slice(0, 14)}</code>
                      <span>{detail.data.trace.duration_ms.toFixed(0)} ms</span>
                      <span>{detail.data.trace.total_tokens.toLocaleString()} tok</span>
                      <span>${detail.data.trace.cost_usd.toFixed(5)}</span>
                    </span>
                  )}
                </div>
                {detail.data && (
                  <Button variant="outline" disabled={busy} onClick={() => void handlePromoteToEval()}>
                    <FlaskConical /> 挖掘为评测用例
                  </Button>
                )}
              </div>

              {detail.data ? (
                <div className="obs-col-scroll">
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
                        type="button"
                        className={`obs-span-row ${activeSpan?.span_id === span.span_id ? 'is-selected' : ''}`}
                        onClick={() => setSelectedSpanId(span.span_id)}
                      >
                        <span className="obs-span-name" style={{ paddingLeft: depth * 16 }}>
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
                  <span>选择左侧 Trace 查看 Agent / LLM / Tool 执行瀑布流</span>
                </div>
              )}
            </section>

            {/* Inspector Pane */}
            <section className="obs-inspector-pane" aria-label="Span 与评测检查器">
              <div className="obs-inspector-bar">
                <div className="obs-inspector-tabs" role="tablist" aria-label="检查器视图">
                  {([
                    ['payload', '正文与推理'],
                    ['attributes', 'OTel / OpenInference'],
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
                            <span className="obs-io-box__label">输入内容（已脱敏）</span>
                            <pre className="obs-pre">{activeSpan.input_preview || '未采集或为空'}</pre>
                          </div>
                          <div className="obs-io-box">
                            <span className="obs-io-box__label">输出内容（已脱敏）</span>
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

                    {inspectorTab === 'attributes' && (
                      <div className="obs-io-grid">
                        <div className="obs-io-box">
                          <span className="obs-io-box__label">OpenInference 归一化属性</span>
                          <pre className="obs-pre">
                            {JSON.stringify(activeSpan.openinference_attributes, null, 2)}
                          </pre>
                        </div>
                        <div className="obs-io-box">
                          <span className="obs-io-box__label">OpenTelemetry GenAI 属性</span>
                          <pre className="obs-pre">
                            {JSON.stringify(activeSpan.attributes, null, 2)}
                          </pre>
                        </div>
                      </div>
                    )}

                    {inspectorTab === 'signals' && (
                      <div className="obs-signal-list">
                        {detail.data?.anomalies.map((anom) => (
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
                        {detail.data?.evaluations.map((ev) => (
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
                        {!detail.data?.anomalies.length && !detail.data?.evaluations.length && (
                          <div className="obs-empty">
                            <span>该 Trace 暂无异常告警或关联评测评分。</span>
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                ) : (
                  <div className="obs-empty">
                    <span>点击上方任意 Span 查看输入输出、语义属性与评测信号</span>
                  </div>
                )}
              </div>
            </section>
          </div>
        </div>
      </div>

      <Dialog open={snippetsOpen} onOpenChange={setSnippetsOpen}>
        <DialogContent>
          <DialogTitle>OTLP / 结构化 Span 接入配置</DialogTitle>
          <DialogDescription>
            通过 OpenTelemetry OTLP/HTTP 或结构化 Span 直推接入，不依赖脆弱文本日志解析，兼容 Java 后端、Claude Code、Google ADK 与 OpenAI Agents SDK。
          </DialogDescription>
          {snippets.data ? (
            <div className="obs-snippet-stack">
              {snippets.data.java_otel_agent && (
                <div className="obs-io-box">
                  <span className="obs-io-box__label">Java 后端（studio-agent-java / studio-platform-java）</span>
                  <pre className="obs-pre">{snippets.data.java_otel_agent}</pre>
                </div>
              )}
              <div className="obs-io-box">
                <span className="obs-io-box__label">Claude Code</span>
                <pre className="obs-pre">{snippets.data.claude_code}</pre>
              </div>
              <div className="obs-io-box">
                <span className="obs-io-box__label">Google ADK</span>
                <pre className="obs-pre">{snippets.data.google_adk}</pre>
              </div>
              <div className="obs-io-box">
                <span className="obs-io-box__label">OpenAI Agents SDK / 直接推送</span>
                <pre className="obs-pre">
                  {snippets.data.openai_agents_sdk}
                  {snippets.data.direct_structured_push ? `\n${snippets.data.direct_structured_push}` : ''}
                </pre>
              </div>
            </div>
          ) : (
            <div className="obs-io-box">
              <span className="obs-io-box__label">默认 OTLP HTTP 接收地址</span>
              <pre className="obs-pre">
                {'export OTEL_EXPORTER_OTLP_PROTOCOL=http/json\nexport OTEL_EXPORTER_OTLP_ENDPOINT=http://127.0.0.1:18116'}
              </pre>
            </div>
          )}
        </DialogContent>
      </Dialog>
    </div>
  );
}
