import { useEffect, useState } from 'react';
import { Activity, ArrowUpRight, Check, ChevronRight, Clock3, Copy } from 'lucide-react';
import { Button, Select, StudioQueryError, Tooltip } from '@/shared/ui';
import type { PreviewRun } from './types';

export function measuredDuration(run?: PreviewRun) {
  if (!run) return null;
  const start = run.startedAt ? Date.parse(run.startedAt) : NaN;
  const endTime = run.endedAt ?? run.completedAt;
  const end = endTime ? Date.parse(endTime) : NaN;
  if (Number.isFinite(start) && Number.isFinite(end) && end >= start) {
    return { ms: end - start, basis: '执行开始至结束' };
  }
  if (run.durationMs != null && Number.isFinite(run.durationMs) && run.durationMs >= 0) {
    return { ms: run.durationMs, basis: '服务记录，起止时间未采集' };
  }
  return null;
}

const states: Record<string, string> = {
  queued: '排队中', dispatching: '发送中', running: '正在回复',
  waiting_input: '等待输入', waiting_tool_confirmation: '等待确认',
  cancel_requested: '正在停止', succeeded: '已完成', failed: '执行失败',
  cancelled: '已停止', timed_out: '已超时', unknown: '结果待核对',
};

function Identifier({ label, value }: { label: string; value: string }) {
  const [feedback, setFeedback] = useState('');
  useEffect(() => {
    if (!feedback) return;
    const timer = setTimeout(() => setFeedback(''), 1800);
    return () => clearTimeout(timer);
  }, [feedback]);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(value);
      setFeedback('已复制');
    } catch {
      setFeedback('请手动复制');
    }
  };
  return (
    <div>
      <dt>{label}</dt>
      <dd>
        <code title={value}>{value}</code>
        <Tooltip content={feedback || '复制 ' + label}>
          <Button variant="ghost" size="icon" aria-label={'复制 ' + label} onClick={copy}>
            {feedback === '已复制' ? <Check /> : <Copy />}
          </Button>
        </Tooltip>
        {feedback && <span role="status">{feedback}</span>}
      </dd>
    </div>
  );
}

type Props = {
  sessionId: string;
  runs: PreviewRun[];
  runId: string;
  loading?: boolean;
  status?: string;
  error?: string;
  onRetry: () => void;
  onRun: (id: string) => void;
  onDebug: (run: PreviewRun) => void;
};

export function PreviewExecution({ sessionId, runs, runId, loading, status, error, onRetry, onRun, onDebug }: Props) {
  if (!sessionId && !error) return null;
  const run = runId ? runs.find(item => item.id === runId) : runs.at(-1);
  const phase = run?.status ?? status;
  const elapsed = measuredDuration(run);
  const showRun = run && !loading && !error;
  return (
    <section className="ex-panel-card ex-execution" aria-label="执行过程">
      <header className="ex-panel-card-head">
        <h3><Activity />执行过程</h3>
        <div className="ex-panel-card-head-actions">
          {showRun && runs.length > 1 && (
            <Select aria-label="查看对话轮次" value={run.id} onValueChange={onRun}>
              {runs.map((item, index) => <option key={item.id} value={item.id}>第 {index + 1} 轮</option>)}
            </Select>
          )}
          {showRun && run.applicationId && (
            <Tooltip content="查看完整链路">
              <Button variant="ghost" size="icon" aria-label="查看完整链路" onClick={() => onDebug(run)}>
                <ArrowUpRight />
              </Button>
            </Tooltip>
          )}
        </div>
      </header>
      {error ? <StudioQueryError error={error} retry={onRetry} busy={loading} /> :
        loading ? <span role="status">正在读取…</span> :
        phase ? (
          <div className="ex-progress" role="status">
            <span>已接收</span>
            {run?.hasActions && <><ChevronRight /><span>工具调用</span></>}
            <ChevronRight />
            <strong data-status={phase}>{states[phase] ?? '结果待核对'}</strong>
            {elapsed && (
              <span className="ex-elapsed" aria-label="耗时">
                <Clock3 />
                {elapsed.ms >= 1000 ? (elapsed.ms / 1000).toFixed(2) + ' s' : Math.round(elapsed.ms) + ' ms'}
              </span>
            )}
          </div>
        ) : <span role="status">暂无执行记录</span>}
      {!loading && !error && sessionId && (
        <dl className="ex-identifiers">
          <Identifier key={sessionId} label="Session ID" value={sessionId} />
          {run?.traceId && <Identifier key={run.traceId} label="Trace ID" value={run.traceId} />}
        </dl>
      )}
    </section>
  );
}
