import { useCasePage } from './CaseRows';
import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowUpRight } from 'lucide-react';
import { Button, StudioQueryError } from '@/shared/ui';
import { errorText, formatDate } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { displayCaseName } from './caseName';
import {
  listHumanReviews, submitHumanReview, type EvalSuiteRecord, type ExperimentRecord,
  type GraderResultItem, type TrialResultItem,
} from '@/features/agents/eval/client';

const percent = (n?: number | null) => n == null ? '—' : Math.round(n * 1000) / 10 + '%';

export function runnerLabel(runner: ExperimentRecord['runner']) {
  switch (runner) {
    case 'studio_platform': return '智能体机评';
    case 'trace_replay': return 'Trace 回放';
    case 'local_simulator': return '离线模拟';
    default: return '历史实验';
  }
}

function isAssistant(grader: GraderResultItem) {
  return grader.grader_type === 'llm_rubric' && grader.judge_mode === 'evaluation_agent';
}

const labels = {
  good_case: '优质回答', bad_case: '不合格回答', review_required: '建议人工复核', not_meaningful: '无评测意义',
};

function verdict(grader: GraderResultItem) {
  if (grader.meaningful === false || grader.label === 'not_meaningful') return 'not_meaningful';
  if (grader.label === 'review_required') return 'review_required';
  if (grader.label === 'good_case' || grader.label === 'bad_case') return grader.label;
}

function decisionText(grader: GraderResultItem, reviewed: boolean) {
  const kind = verdict(grader);
  if (kind === 'review_required' && !reviewed) return '待人工复核';
  const label = kind ? labels[kind] : '暂无判定';
  return !reviewed && grader.needs_review ? label + ' · 待复核' : label;
}

function GraderResult({ grader, reviewed = false }: { grader: GraderResultItem; reviewed?: boolean }) {
  const machine = isAssistant(grader);
  const outcome = machine ? decisionText(grader, reviewed) : grader.passed ? '通过' : '未通过';
  const warning = grader.needs_review || grader.meaningful === false;
  return <li className="evalc-grader">
    <div className="evalc-row">
      <strong>{machine ? '评测助手' : grader.grader_name}</strong>
      <span className={'obs-pill obs-pill--' + (warning ? 'warn' : grader.passed ? 'ok' : 'err')}>{outcome}</span>
      <span className="evalc-note">得分 {percent(grader.score)} · 阈值 {percent(grader.threshold)}</span>
    </div>
    {grader.explanation && <p>{grader.explanation}</p>}
  </li>;
}

function TrialEvidence({trial, side}: {trial:TrialResultItem; side:'候选'|'基线'}) {
  const {run_id, tool_calls, latency_ms} = trial.transcript;
  const tools = tool_calls.map(call => call.name).join(' → ');
  if (!trial.judge_run_id && !run_id) return <p className="evalc-note">工具轨迹　{tools || '无工具调用'}</p>;
  return <details className="evalc-meta" aria-label={side+'执行记录'}>
    <summary>{side}执行记录 · 工具调用 {tool_calls.length} 次</summary>
    {run_id && <p>智能体运行编号　{run_id}{Number.isFinite(latency_ms) && <> · {Math.round(latency_ms)} ms</>}</p>}
    {trial.transcript.context_turns?.map((turn,i)=><div key={turn.run_id}>
      <strong>前序对话 {i+1}</strong><p>{turn.input}</p><p>{turn.output_text}</p>
    </div>)}
    {tools && <p>工具轨迹　{tools}</p>}
    {trial.judge_run_id && <p>机评运行编号　{trial.judge_run_id}</p>}
  </details>;
}

function ReviewForm({ experimentId, trial }: { experimentId: string; trial: TrialResultItem }) {
  const client = useQueryClient();
  const scope = workbenchScope(client);
  const [comment, setComment] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  async function review(passed: boolean) {
    if (busy) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await submitHumanReview({
        experiment_id: experimentId, case_id: trial.case_id, trial_index: trial.trial_index,
        passed, score: passed ? 1 : 0, comment: comment.trim() || (passed ? '人工复核通过' : '人工复核不通过'),
      });
      setComment('');
      setNotice('已保存本轮复核结果。');
      await client.invalidateQueries({queryKey: ['studio-eval-reviews', ...scope, experimentId]});
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }
  return <>
    <div className="evalc-row">
      <input className="input" aria-label="人工校准评语" value={comment} disabled={busy}
        placeholder="填写本轮复核评语" onChange={e => setComment(e.target.value)}/>
      <Button disabled={busy} onClick={() => void review(true)}>人工通过</Button>
      <Button disabled={busy} onClick={() => void review(false)}>人工不通过</Button>
    </div>
    {error && <p className="obs-alert-card obs-alert-card--critical" role="alert">{error}</p>}
    {notice && <p role="status">{notice}</p>}
  </>;
}

export function ExperimentReport({ experiment, suite, onHref, onRun }: {
  experiment: ExperimentRecord;
  suite?: EvalSuiteRecord;
  onHref: (href: string) => void;
  onRun?: (id: string, sessionId?: string) => void;
}) {
  const scope = workbenchScope(useQueryClient());
  const [caseId, setCaseId] = useState('');
  const [trialIndex, setTrialIndex] = useState(0);
  const { summary, comparison, trials, id } = experiment;
  const reviews = useQuery({
    queryKey: ['studio-eval-reviews', ...scope, id],
    queryFn: () => listHumanReviews(id),
    retry: false,
  });

  const stats = experiment.case_stats.filter(s => s.version_label === 'candidate');
  const decisions = new Map<string, Map<number, GraderResultItem>>();
  const counts = {good_case:0, bad_case:0, review_required:0, not_meaningful:0};
  for (const result of experiment.trial_results) {
    if (result.version_label !== 'candidate') continue;
    const grader = result.grader_results.find(isAssistant);
    if (!grader) continue;
    const kind = verdict(grader);
    if (kind) counts[kind]++;
    const rounds = decisions.get(result.case_id) ?? new Map<number, GraderResultItem>();
    rounds.set(result.trial_index, grader);
    decisions.set(result.case_id, rounds);
  }
  const showAssistant = decisions.size > 0 || experiment.runner === 'studio_platform';
  const showLink = stats.some(stat => (onRun && stat.latest_run_id) || stat.latest_trace_id);
  const page=useCasePage(stats.length,'评测结果');
  const visible=stats.slice(page.start,page.end);
  const chosenId = visible.some(stat=>stat.case_id===caseId) ? caseId : visible[0]?.case_id;
  const results = experiment.trial_results.filter(t => t.case_id === chosenId);
  const candidates = results.filter(t => t.version_label === 'candidate');
  const trial = candidates.find(t => t.trial_index === trialIndex) ?? candidates[0];
  const baseline = results.find(t => t.version_label === 'baseline' && t.trial_index === trial?.trial_index);
  const current = suite?.version_id === experiment.suite_version_id;
  const cases = new Map(current ? suite?.cases.map(c => [c.id, c] as const) : []);
  const item = cases.get(chosenId);
  const reviewData = reviews.isSuccess ? reviews.data : undefined;
  const calibration = reviewData?.calibration;
  const trialReviews = reviewData?.items.filter(r => r.case_id === chosenId && r.trial_index === trial?.trial_index) ?? [];
  return <>
    <header className="evalc-row">
      <h2>{experiment.name}</h2>
      <span className="obs-pill">{runnerLabel(experiment.runner)}</span>
      {!current && <span className="obs-pill obs-pill--warn">历史版本 · 当前用例已变更</span>}
      <span className="evalc-note">{formatDate(experiment.created_at)} · {summary.total_trials} 次执行</span>
    </header>
    <section className="evalc-metrics-band" aria-label="评测实验质量门禁指标">
      <div className="evalc-metric-card">
        <span className="evalc-metric-card__label">通过率与稳定性</span>
        <span>pass@{trials} · 至少一次通过　<b>{percent(summary.candidate_pass_at_k)}</b></span>
        <span>pass^{trials} · 连续通过估计　<b>{percent(summary.candidate_pass_power_k)}</b></span>
      </div>
      <div className="evalc-metric-card">
        <span className="evalc-metric-card__label">平均通过率</span>
        <strong className="evalc-metric-card__value">{percent(summary.candidate_pass_rate)}</strong>
        <span>通过 {summary.candidate_passed_cases} · 波动 {summary.candidate_flaky_cases} · 失败 {summary.candidate_failed_cases}</span>
      </div>
      <div className="evalc-metric-card">
        <span className="evalc-metric-card__label">{comparison ? '基线对比门禁' : '综合加权分'}</span>
        <strong className="evalc-metric-card__value">
          {comparison ? comparison.release_gate === 'pass' ? '通过' : '需复核' : percent(summary.candidate_avg_score)}
        </strong>
        <span>{comparison ? '提升 ' + comparison.improved + ' · 回退 ' + comparison.regressed
          : '平均耗时 ' + Math.round(summary.avg_latency_ms) + ' ms'}</span>
      </div>
      <div className="evalc-metric-card">
        <span className="evalc-metric-card__label">人机一致率</span>
        <strong className="evalc-metric-card__value">{percent(calibration?.exact_agreement)}</strong>
        <span>Cohen’s κ {calibration?.cohens_kappa ?? '—'} · {calibration?.count ?? '—'} 条</span>
        {calibration && calibration.count > 0 && calibration.cohens_kappa === null &&
          <span>判定只有一类，无法计算 κ</span>}
      </div>
    </section>
    <details className="evalc-meta">
      <summary>版本与成本明细</summary>
      <p>评测集版本　{experiment.suite_version_id}</p>
      <p>候选版本　{experiment.candidate_version_id} · 综合分 {percent(summary.candidate_avg_score)}</p>
      {comparison && <p>基线版本　{experiment.baseline_version_id} · 综合分 {percent(comparison.baseline_avg_score)}</p>}
      {experiment.judge_deployment_id && <p>评测助手模型部署　{experiment.judge_deployment_id}</p>}
      <p>平均耗时 {Math.round(summary.avg_latency_ms)} ms · 估算成本 {experiment.trial_results.some(t => t.transcript.cost_usd == null)
        ? '未采集' : '$' + summary.total_cost_usd.toFixed(5)}</p>
    </details>
    {decisions.size > 0 && <section className="evalc-row evalc-note" aria-label="候选机评判定分布">
      <strong>机评判定（按轮次）</strong>
      {(Object.keys(labels) as Array<keyof typeof labels>).map(kind =>
        <span key={kind} className="obs-pill">{labels[kind]} {counts[kind]}</span>)}
      {(counts.review_required > 0 || counts.not_meaningful > 0) &&
        <span>建议复核和无评测意义的轮次均未计为通过。复核记录单独保存。</span>}
    </section>}
    <div className="evalc-scroll-table">
      <table className="evalc-table evalc-cases">
        <thead><tr>
          <th>用例</th>{showAssistant && <th>评测助手判定</th>}<th>综合状态</th>
          <th>通过率 / pass^{trials}</th><th>综合分</th><th>失败原因</th>{showLink && <th>运行记录</th>}
        </tr></thead>
        <tbody>{visible.map(stat => {
          const consistency = stat.pass_power_k[String(stat.trials)] ?? stat.pass_power_k['pass^' + stat.trials];
          const rounds = decisions.get(stat.case_id);
          const title = displayCaseName(stat.case_name, cases.get(stat.case_id)?.input);
          const select = () => { setCaseId(stat.case_id); setTrialIndex(0); };
          return <tr key={stat.case_id} className={stat.case_id === chosenId ? 'is-selected' : ''} onClick={select}>
            <td><button type="button" className="evalc-case-title" title={title} onClick={select}>{title}</button></td>
            {showAssistant && <td className="evalc-verdicts" data-label="评测助手判定">
              <div>{Array.from({length: stat.trials}, (_, index) => {
                const grader = rounds?.get(index);
                const prefix = stat.trials > 1 ? '第 ' + (index + 1) + ' 轮 · ' : '';
                if (!grader) return <span key={index} className="evalc-note">{prefix}暂无判定</span>;
                const review = grader.needs_review || grader.label === 'review_required';
                const invalid = grader.meaningful === false || grader.label === 'not_meaningful';
                const tone = review || invalid ? 'warn' : grader.passed ? 'ok' : 'err';
                const reviewed = reviewData?.items.some(r => r.case_id === stat.case_id && r.trial_index === index) ?? false;
                const text = prefix + decisionText(grader, reviewed);
                return <button key={index} type="button" className={'obs-pill obs-pill--' + tone}
                  aria-label={title + ' · ' + text + (reviewed ? ' · 已复核' : '')} aria-pressed={stat.case_id === chosenId && trial?.trial_index === index}
                  title={grader.explanation} onClick={e => {
                    e.stopPropagation();
                    setCaseId(stat.case_id);
                    setTrialIndex(index);
                  }}>{text}{reviewed && <small>已复核</small>}</button>;
              })}</div>
            </td>}
            <td data-label="综合状态"><span className={'obs-pill obs-pill--' + (stat.status === 'passed' ? 'ok' : stat.status === 'flaky' ? 'warn' : 'err')}>
              {stat.status === 'passed' ? '通过' : stat.status === 'flaky' ? '波动' : '失败'}
            </span></td>
            <td data-label={'通过率 / pass^' + trials}>{percent(stat.pass_rate)} / {percent(consistency)}</td>
            <td data-label="综合分">{percent(stat.avg_score)}</td>
            <td data-label="失败原因" className="evalc-failures">{stat.failures.join('；') || '—'}</td>
            {showLink && <td data-label="运行记录" onClick={e => e.stopPropagation()}>
              {onRun && stat.latest_run_id && <Button variant="ghost" size="sm"
                onClick={() => onRun(stat.latest_run_id!,stat.latest_session_id ?? undefined)}>查看运行链路</Button>}
              {stat.latest_trace_id && <Button variant="ghost" size="sm"
                onClick={() => onHref('/observability?trace=' + encodeURIComponent(stat.latest_trace_id!))}>查看 Trace <ArrowUpRight/></Button>}
            </td>}
          </tr>;
        })}</tbody>
      </table>
    </div>
    {page.controls}
    {trial && <section className="evalc-detail-card" aria-label="评分器明细与人工校准">
      <div className="evalc-row"><h2 className="evalc-case-title">{displayCaseName(trial.case_name, item?.input)}</h2>
        {candidates.map(t => <Button key={t.trial_index} size="sm" aria-pressed={trial === t}
          variant={trial === t ? 'default' : 'outline'} onClick={() => setTrialIndex(t.trial_index)}>
          第 {t.trial_index + 1} 轮 · {t.passed ? '通过' : '失败'}
        </Button>)}
      </div>
      {item && <div className="evalc-diff-grid">
        <div><strong>用户输入</strong><pre className="obs-code-block">{item.input}</pre></div>
        <div><strong>参考回复</strong><pre className="obs-code-block">{item.expected_text || '未填写'}</pre></div>
      </div>}
      <div className={baseline ? 'evalc-diff-grid' : ''}>
        <div><strong>候选输出</strong><pre className="obs-code-block">{trial.transcript.output_text || '（空输出）'}</pre></div>
        {baseline && <div><strong>基线输出</strong><pre className="obs-code-block">{baseline.transcript.output_text || '（空输出）'}</pre></div>}
      </div>
      <TrialEvidence trial={trial} side="候选"/>
      {baseline && <TrialEvidence trial={baseline} side="基线"/>}
      <ul>{trial.grader_results.map((g,index) => <GraderResult key={index} grader={g} reviewed={trialReviews.length > 0}/>)}</ul>
      {baseline && <details><summary>基线评分明细</summary>
        <ul>{baseline.grader_results.map((g,index) => <GraderResult key={index} grader={g}/>)}</ul>
      </details>}
      {reviews.isError && <StudioQueryError error={reviews.error} label="重试读取复核记录"
        busy={reviews.isFetching} retry={() => reviews.refetch()}/>}
      {trialReviews.map(r => <p key={r.id}>人工复核 · {r.passed ? '通过' : '未通过'}　{r.comment}</p>)}
      <ReviewForm key={JSON.stringify([id,chosenId,trial.trial_index])} experimentId={id} trial={trial}/>
    </section>}
  </>;
}
