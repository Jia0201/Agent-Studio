import { useEffect, useRef } from 'react';
import { GitBranch } from 'lucide-react';
import { pretty } from '@/shared/api/client';
import type { QuestionDraft } from '../decisionDraft';

type DecisionAnswer = {
  type?: string;
  choice?: string;
  score?: number;
  noul?: number;
  confidence?: number;
  probabilities?: Record<string, number>;
  legend?: Record<string, string>;
};

export type DecisionResponse = {
  deploymentId: string;
  requestedModel: string;
  model: string | null;
  answers: Record<string, DecisionAnswer>;
  usage: { input_tokens?: number; output_tokens?: number } | null;
  latencyMs: number;
  endpointUrl: string;
  requestPayload: unknown;
  rawResponse: unknown;
};

const percentage = (value: number) => (value * 100).toFixed(1) + '%';

function Answer({id, answer, choice}: {
  id: string;
  answer: DecisionAnswer;
  choice?: QuestionDraft;
}) {
  const kind = answer.type === 'choice' || answer.choice !== undefined ? 'choice'
    : answer.type === 'score' || answer.score !== undefined ? 'score' : 'noul';
  const label = (key: string) => {
    if (kind === 'score') return answer.legend?.[key] ? key + ' · ' + answer.legend[key] : '等级 ' + key;
    return choice?.options.find(option => option.key === key)?.description.trim() ?? key;
  };
  const value = kind === 'choice' ? label(answer.choice ?? '—')
    : kind === 'score' ? answer.score?.toFixed(2)
    : answer.noul != null ? percentage(answer.noul) : undefined;
  const entries = Object.entries(answer.probabilities ?? {})
    .filter(([, p]) => Number.isFinite(p))
    .sort((a,b) => b[1] - a[1]);

  return (
    <article className="decision-answer-card">
      {!choice && (
        <div className="decision-answer-head">
            <span className="decision-answer-key">{id}</span>
            <span className={'decision-type-pill decision-type-pill--' + kind}>
              {{choice:'单选', score:'评分', noul:'是非概率'}[kind]}
            </span>
        </div>
      )}
      <div className="decision-answer-hero">
        <strong className="decision-winner">{value ?? '—'}</strong>
        {kind === 'noul' ? <span className="hint">为真概率</span> : answer.confidence != null && (
          <span className="decision-confidence">置信度 <strong>{percentage(answer.confidence)}</strong></span>
        )}
      </div>
      {kind === 'noul' && answer.noul != null && <ProbabilityBar value={answer.noul} highlighted />}
      {kind !== 'noul' && entries.length > 0 && (
        <div className="decision-bars">
          {entries.map(([key, probability]) => (
            <div key={key} className="decision-bar-row">
              <span className="decision-bar-label" title={label(key)}>{label(key)}</span>
              <ProbabilityBar value={probability} highlighted={kind === 'score' || key === answer.choice} />
              <span className="decision-bar-pct">{percentage(probability)}</span>
            </div>
          ))}
        </div>
      )}
    </article>
  );
}

function ProbabilityBar({value, highlighted}: {value: number; highlighted: boolean}) {
  return (
    <div className="decision-bar-track">
      <div className={'decision-bar-fill' + (highlighted ? ' decision-bar-fill--winner' : '')}
        style={{width: percentage(Math.max(0, Math.min(1, value)))}} />
    </div>
  );
}

export function DecisionResults({result, busy, choice}: {
  result?: DecisionResponse;
  busy: boolean;
  choice?: QuestionDraft;
}) {
  const firstAnswer = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (result) firstAnswer.current?.scrollIntoView?.({block:'nearest'});
  }, [result]);

  return (
    <section className="decision-results" aria-label="决策结果" aria-busy={busy} aria-live="polite">
      <div className="decision-card-head">
        <h2>决策结果</h2>
        {result && <span className="hint">{result.latencyMs} ms</span>}
      </div>
      {result ? (
        <>
          {Object.entries(result.answers).map(([key, answer], index) => (
            <div key={key} ref={index === 0 ? firstAnswer : undefined}>
              <Answer id={key} answer={answer} choice={choice} />
            </div>
          ))}
          <div className="decision-summary-bar">
            <span>实际模型 <strong>{result.model ?? '未知'}</strong></span>
            <span>输入 Token <strong>{result.usage?.input_tokens ?? '未知'}</strong></span>
            <span>输出 Token <strong>{result.usage?.output_tokens ?? '未知'}</strong></span>
          </div>
          <details className="decision-json-details">
            <summary>请求与响应</summary>
            <pre>{pretty({endpointUrl:result.endpointUrl, request:result.requestPayload, response:result.rawResponse})}</pre>
          </details>
        </>
      ) : (
        <div className="decision-placeholder" role="status">
          <GitBranch aria-hidden="true" />
          {busy ? <span className="decision-pending">正在决策…</span> : <span className="sr-only">暂无结果</span>}
        </div>
      )}
    </section>
  );
}
