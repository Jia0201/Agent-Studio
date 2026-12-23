import type { ReactNode } from 'react';
import type { OtelOverviewMetrics } from './observability/client';
import './observation-metrics.css';

export function Metric({ label, value, unit, children, danger }: {
  label: string;
  value: ReactNode;
  unit?: ReactNode;
  children: ReactNode;
  danger?: boolean;
}) {
  return (
    <div className="obs-metric">
      <h3>{label}</h3>
      <div className="obs-metric__value">
        <strong className={danger ? 'is-danger' : undefined}>{value}</strong>
        {unit && <span>{unit}</span>}
      </div>
      <div className="obs-metric__foot">{children}</div>
    </div>
  );
}

export function ObservationMetrics({ overview }: { overview?: OtelOverviewMetrics }) {
  if (!overview?.latency_ms || !overview.tokens) return null;
  const { tokens, latency_ms: latency, anomalies, evaluations } = overview;
  const parts = [
    ['输入', tokens.input], ['输出', tokens.output], ['缓存', tokens.cache_read], ['推理', tokens.reasoning],
  ] as const;
  const total = parts.reduce((sum, [, value]) => sum + value, 0);
  return (
    <section className="obs-metrics" aria-label="可观测遥测概览">
      <Metric label="链路与延迟" value={overview.total_traces.toLocaleString()}
        unit={`Traces · ${overview.total_spans.toLocaleString()} Spans`}>
        {(['p50', 'p95', 'p99'] as const).map(key =>
          <span key={key}>{key.toUpperCase()} <b>{latency[key].toFixed(0)} ms</b></span>
        )}
      </Metric>
      <Metric label="Token 与估算成本" value={tokens.total.toLocaleString()}
        unit={`$${overview.total_cost_usd.toFixed(4)}`}>
        <div className="obs-token-bar" role="img" aria-label={`Token 构成比例，${parts.map(([key, n]) => key + ' ' + n).join('，')}`}>
          {parts.map(([key, n]) => <span key={key} style={{ width: `${total ? n / total * 100 : 0}%` }} />)}
        </div>
        {parts.slice(0, 3).map(([key, n]) => <span key={key}>{key} <b>{n.toLocaleString()}</b></span>)}
      </Metric>
      <Metric label="异常告警" value={anomalies.total.toLocaleString()}
        danger={anomalies.critical > 0} unit={`错误率 ${(overview.error_rate * 100).toFixed(1)}%`}>
        <span>严重 <b>{anomalies.critical}</b></span>
        <span>警告 <b>{anomalies.warning}</b></span>
        <span>脱敏 <b>{anomalies.info}</b></span>
      </Metric>
      <Metric label="在线评测均分"
        value={evaluations.avg_score == null ? '—' : `${(evaluations.avg_score * 100).toFixed(1)}%`}
        unit={`${evaluations.total.toLocaleString()} 条评分`}>
        <span>模型调用 <b>{overview.total_llm_calls.toLocaleString()}</b></span>
        <span>工具调用 <b>{overview.total_tool_calls.toLocaleString()}</b></span>
      </Metric>
    </section>
  );
}
