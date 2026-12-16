import { workbenchScope } from '@/shared/api/workbenchServices';
import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Dialog, DialogContent, DialogDescription, DialogTitle, Select } from '@/shared/ui';
import { api, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import {
  importEvalSuite,
  listEvalExperiments,
  listEvalSuites,
  listHumanReviews,
  saveEvalSuite,
  startEvalExperiment,
  submitHumanReview,
  type EvalCaseItem,
  type EvalRunnerType,
  type EvalSuiteRecord,
  type ExperimentRecord,
  type TrajectoryMatchMode,
} from '../eval/client';
import '../eval/eval-workspace.css';

interface DraftSuiteState {
  id?: string;
  revision?: number;
  key: string;
  name: string;
  description: string;
  enableSafetyGuardrail: boolean;
  maxLatencyMs: string;
  cases: EvalCaseItem[];
}

function createEmptyCase(index: number): EvalCaseItem {
  return {
    id: `case_${clientUuid().slice(0, 8)}`,
    name: `用例 ${index}`,
    input: '',
    expected_text: '',
    must_call: [],
    must_not_call: [],
    expected_trajectory: [],
    trajectory_match_mode: 'IN_ORDER',
    expected_outcome: {},
    rubrics: [],
  };
}

export function TestWorkspace({
  applicationId,
  onRun,
}: {
  applicationId: string;
  onRun: (id: string, sessionId?: string) => void;
}) {
  const queryClient = useQueryClient();
  const scope = workbenchScope(queryClient);

  const suites = useQuery({
    queryKey: ['studio-eval-suites', ...scope, applicationId],
    queryFn: () => listEvalSuites(applicationId),
    retry: false,
  });

  const experiments = useQuery({
    queryKey: ['studio-eval-experiments', ...scope, applicationId],
    queryFn: () => listEvalExperiments(applicationId),
    retry: false,
  });

  const versions = useQuery({
    queryKey: ['agent-versions', ...scope, applicationId],
    queryFn: () => api<{ items: { id: string; version: number }[] }>(`/agent-applications/${applicationId}/versions`),
    retry: false,
  });

  const [suiteId, setSuiteId] = useState('');
  const [candidate, setCandidate] = useState('candidate-v1');
  const [baseline, setBaseline] = useState('');
  const [runner, setRunner] = useState<EvalRunnerType>('local_simulator');
  const [trials, setTrials] = useState(3);
  const [activeExp, setActiveExp] = useState<ExperimentRecord | null>(null);
  const [selectedCaseId, setSelectedCaseId] = useState('');
  const [editor, setEditor] = useState<DraftSuiteState | null>(null);
  const [importOpen, setImportOpen] = useState(false);
  const [importFormat, setImportFormat] = useState<'promptfoo_yaml' | 'adk_evalset' | 'studio_json'>('promptfoo_yaml');
  const [importContent, setImportContent] = useState('');
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [reviewComment, setReviewComment] = useState('');

  const suiteItems = suites.data?.items ?? [];
  const selectedSuite: EvalSuiteRecord | undefined =
    suiteItems.find((item) => item.id === suiteId) ?? suiteItems[0];
  const currentExperiment = activeExp ?? experiments.data?.items[0] ?? null;

  const reviews = useQuery({
    queryKey: ['studio-eval-reviews', ...scope, currentExperiment?.id],
    queryFn: () => listHumanReviews(currentExperiment!.id),
    enabled: Boolean(currentExperiment?.id),
    retry: false,
  });

  const versionOptions = versions.data?.items ?? [];
  const resolvedCandidate =
    versionOptions.length > 0 && candidate === 'candidate-v1'
      ? versionOptions[0].id
      : candidate;
  const totalPlannedRuns = (selectedSuite?.cases.length ?? 0) * trials * (baseline ? 2 : 1);

  const openNewEditor = () => {
    setError('');
    setEditor({
      key: clientUuid(),
      name: '',
      description: '',
      enableSafetyGuardrail: true,
      maxLatencyMs: '10000',
      cases: [createEmptyCase(1)],
    });
  };

  const openEditSuite = (suite: EvalSuiteRecord) => {
    setError('');
    const budget = suite.default_graders.find((g) => g.type === 'efficiency_budget');
    setEditor({
      id: suite.id,
      revision: suite.revision,
      key: clientUuid(),
      name: suite.name,
      description: suite.description,
      enableSafetyGuardrail: suite.default_graders.some((g) => g.type === 'safety_guardrail'),
      maxLatencyMs: budget?.params?.max_latency_ms ? String(budget.params.max_latency_ms) : '',
      cases: structuredClone(suite.cases),
    });
  };

  const handleSaveSuite = async () => {
    if (!editor) return;
    if (!editor.name.trim()) {
      setError('请填写评测集名称');
      return;
    }
    if (editor.cases.some((c) => !c.input.trim())) {
      setError('每条评测用例均需填写输入内容');
      return;
    }
    setBusy(true);
    setError('');
    try {
      const defaultGraders = [];
      if (editor.enableSafetyGuardrail) {
        defaultGraders.push({ name: 'safety_guardrail', type: 'safety_guardrail', threshold: 1.0 });
      }
      if (editor.maxLatencyMs.trim() && Number(editor.maxLatencyMs) > 0) {
        defaultGraders.push({
          name: 'efficiency_budget',
          type: 'efficiency_budget',
          threshold: 1.0,
          params: { max_latency_ms: Number(editor.maxLatencyMs), forbid_tool_loops: true },
        });
      }
      const saved = await saveEvalSuite({
        id: editor.id,
        revision: editor.revision,
        idempotencyKey: editor.key,
        payload: {
          application_id: applicationId,
          name: editor.name.trim(),
          description: editor.description.trim(),
          default_graders: defaultGraders,
          cases: editor.cases,
        },
      });
      setSuiteId(saved.id);
      setEditor(null);
      setNotice(`已保存评测集「${saved.name}」v${saved.revision}`);
      await queryClient.invalidateQueries({ queryKey: ['studio-eval-suites', ...scope, applicationId] });
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleImportSuite = async () => {
    if (!importContent.trim()) {
      setError('请粘贴 Promptfoo YAML、Google ADK evalset JSON 或 Studio JSON');
      return;
    }
    setBusy(true);
    setError('');
    try {
      const saved = await importEvalSuite({
        application_id: applicationId,
        format: importFormat,
        content: importContent,
      });
      setSuiteId(saved.id);
      setImportOpen(false);
      setImportContent('');
      setNotice(`成功导入评测集「${saved.name}」(${saved.cases.length} 条用例)`);
      await queryClient.invalidateQueries({ queryKey: ['studio-eval-suites', ...scope, applicationId] });
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleRunExperiment = async () => {
    if (!selectedSuite || !resolvedCandidate) return;
    setBusy(true);
    setError('');
    try {
      const result = await startEvalExperiment({
        suite_id: selectedSuite.id,
        suite_version_id: selectedSuite.version_id,
        candidate_version_id: resolvedCandidate,
        ...(baseline ? { baseline_version_id: baseline } : {}),
        trials,
        candidate_target: { runner, simulated_profile: 'balanced' },
        ...(baseline ? { baseline_target: { runner, simulated_profile: 'regressed' } } : {}),
        emit_to_observability: true,
      });
      setActiveExp(result);
      setSelectedCaseId(result.case_stats[0]?.case_id ?? '');
      setConfirmOpen(false);
      if (result.status === 'failed') setError('评测实验执行失败，请查看实验记录。');
      else setNotice(result.status === 'completed' ? '评测实验已完成。' : '评测实验正在运行。');
      await queryClient.invalidateQueries({ queryKey: ['studio-eval-experiments', ...scope, applicationId] });
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleHumanReview = async (caseId: string, passed: boolean) => {
    if (!currentExperiment) return;
    setBusy(true);
    setError('');
    try {
      await submitHumanReview({
        experiment_id: currentExperiment.id,
        case_id: caseId,
        trial_index: 0,
        reviewer: 'studio-operator',
        passed,
        score: passed ? 1.0 : 0.0,
        comment: reviewComment.trim() || (passed ? '人工复核通过' : '人工复核不通过'),
      });
      setReviewComment('');
      await queryClient.invalidateQueries({ queryKey: ['studio-eval-reviews', ...scope, currentExperiment.id] });
      setNotice('已提交人工校准结果，已更新模型-人工一致性指标。');
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const updateCaseField = (index: number, patch: Partial<EvalCaseItem>) => {
    setEditor((curr) =>
      curr
        ? {
            ...curr,
            key: clientUuid(),
            cases: curr.cases.map((c, idx) => (idx === index ? { ...c, ...patch } : c)),
          }
        : null
    );
  };

  const candidateStats = (currentExperiment?.case_stats ?? []).filter(
    (s) => s.version_label === 'candidate'
  );
  const inspectedTrials = (currentExperiment?.trial_results ?? []).filter(
    (t) => t.version_label === 'candidate' && (!selectedCaseId || t.case_id === selectedCaseId)
  );

  return (
    <section className="as-release-page" aria-label="智能体评测工作台">
      {(suites.error || experiments.error || reviews.error) && (
        <div className="eval-banner eval-banner--warn" role="alert">
          <div>
            <strong>评测数据读取失败</strong>
            <span>{errorText(suites.error ?? experiments.error ?? reviews.error)}</span>
          </div>
        </div>
      )}

      <div className="as-toolbar">
        <Select
          aria-label="评测集"
          value={selectedSuite?.id ?? ''}
          onValueChange={setSuiteId}
        >
          <option value="">选择评测集</option>
          {suiteItems.map((item) => (
            <option key={item.id} value={item.id}>
              {item.name} · v{item.revision} ({item.cases.length} 用例)
            </option>
          ))}
        </Select>

        <Select
          aria-label="候选版本"
          value={resolvedCandidate}
          onValueChange={setCandidate}
        >
          {versionOptions.length > 0 ? (
            versionOptions.map((v) => (
              <option key={v.id} value={v.id}>
                候选 v{v.version}
              </option>
            ))
          ) : (
            <option value="candidate-v1">候选版本 candidate-v1</option>
          )}
        </Select>

        <Select aria-label="基线版本" value={baseline} onValueChange={setBaseline}>
          <option value="">不对比基线</option>
          {versionOptions.length > 0 ? (
            versionOptions
              .filter((v) => v.id !== resolvedCandidate)
              .map((v) => (
                <option key={v.id} value={v.id}>
                  基线 v{v.version}
                </option>
              ))
          ) : (
            <option value="baseline-v0">基线版本 baseline-v0</option>
          )}
        </Select>

        <Select
          aria-label="执行器"
          value={runner}
          onValueChange={(value) => setRunner(value as EvalRunnerType)}
        >
          <option value="local_simulator">本地仿真 (CI/离线)</option>
          <option value="studio_platform">Agent Studio 平台</option>
          <option value="trace_replay">可观测 Trace 回放</option>
          <option value="openai_compatible">OpenAI 兼容端点</option>
        </Select>

        <Select
          aria-label="重复次数"
          value={String(trials)}
          onValueChange={(value) => setTrials(Number(value))}
        >
          {[1, 2, 3, 5].map((k) => (
            <option key={k} value={String(k)}>
              {k} 轮 (pass@{k} / pass^{k})
            </option>
          ))}
        </Select>

        <span className="as-toolbar__count" />
        <button type="button" className="as-button" onClick={() => setImportOpen(true)}>
          导入 YAML/ADK
        </button>
        <button type="button" className="as-button" onClick={openNewEditor}>
          新建评测集
        </button>
        <button
          type="button"
          className="as-button as-button--primary"
          disabled={!selectedSuite || busy}
          onClick={() => setConfirmOpen(true)}
        >
          运行评测
        </button>
      </div>

      {error && (
        <p className="as-run-error" role="alert">
          {error}
        </p>
      )}
      {notice && (
        <div className="eval-banner" role="status">
          <span>{notice}</span>
        </div>
      )}

      {selectedSuite ? (
        <div className="as-inspector-card">
          <strong>
            {selectedSuite.name} · v{selectedSuite.revision}
          </strong>
          <span> · {selectedSuite.cases.length} 个用例</span>
          <button
            type="button"
            className="as-button"
            style={{ marginLeft: 10 }}
            onClick={() => openEditSuite(selectedSuite)}
          >
            编辑用例与评分器
          </button>
          <p>
            支持 Google ADK 工具轨迹（EXACT/IN_ORDER/ANY_ORDER）、Anthropic Outcome 与 pass@k / pass^k、
            Promptfoo 安全红队护栏、LLM Rubric 与人工校准。
          </p>
        </div>
      ) : (
        <p className="as-inline-note">
          新建评测集或导入 Promptfoo YAML / Google ADK `.evalset.json` 开始智能体评测。
        </p>
      )}

      {currentExperiment && (
        <>
          <div className="eval-grid" aria-label="评测实验概览">
            <div className="eval-kpi">
              <span>通过率 (Pass Rate)</span>
              <strong>{(currentExperiment.summary.candidate_pass_rate * 100).toFixed(1)}%</strong>
              <small>
                通过 {currentExperiment.summary.candidate_passed_cases} · 波动{' '}
                {currentExperiment.summary.candidate_flaky_cases} · 失败{' '}
                {currentExperiment.summary.candidate_failed_cases}
              </small>
            </div>
            <div className="eval-kpi">
              <span>能力 pass@{currentExperiment.trials}</span>
              <strong>{(currentExperiment.summary.candidate_pass_at_k * 100).toFixed(1)}%</strong>
              <small>至少 1 轮成功概率</small>
            </div>
            <div className="eval-kpi">
              <span>稳定性 pass^{currentExperiment.trials}</span>
              <strong>{(currentExperiment.summary.candidate_pass_power_k * 100).toFixed(1)}%</strong>
              <small>连续 {currentExperiment.trials} 轮全部成功</small>
            </div>
            <div className="eval-kpi">
              <span>综合加权均分</span>
              <strong>{(currentExperiment.summary.candidate_avg_score * 100).toFixed(1)}</strong>
              <small>平均耗时 {currentExperiment.summary.avg_latency_ms.toFixed(0)} ms</small>
            </div>
            <div className="eval-kpi">
              <span>估算成本</span>
              <strong>${currentExperiment.summary.total_cost_usd.toFixed(5)}</strong>
              <small>{currentExperiment.summary.total_trials} 次 Trial</small>
            </div>
            {currentExperiment.comparison && (
              <div className="eval-kpi">
                <span>发布门禁 (vs 基线)</span>
                <strong>
                  {currentExperiment.comparison.release_gate === 'pass' ? '通过' : '需复核'}
                </strong>
                <small>
                  提升 {currentExperiment.comparison.improved} · 回退{' '}
                  {currentExperiment.comparison.regressed}
                </small>
              </div>
            )}
            {reviews.data && reviews.data.calibration.count > 0 && (
              <div className="eval-kpi">
                <span>人机校准一致率</span>
                <strong>
                  {((reviews.data.calibration.exact_agreement ?? 0) * 100).toFixed(1)}%
                </strong>
                <small>
                  Cohen&apos;s κ = {reviews.data.calibration.cohens_kappa ?? '—'} ({reviews.data.calibration.count} 条)
                </small>
              </div>
            )}
          </div>

          <div className="as-table-scroll">
            <table className="as-table">
              <thead>
                <tr>
                  <th>用例</th>
                  <th>状态</th>
                  <th>通过率 / pass^{currentExperiment.trials}</th>
                  <th>综合分</th>
                  <th>失败摘要</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {candidateStats.map((stat) => (
                  <tr key={stat.case_id}>
                    <td>
                      <button
                        type="button"
                        className="as-button"
                        onClick={() => setSelectedCaseId(stat.case_id)}
                      >
                        {stat.case_name}
                      </button>
                    </td>
                    <td>
                      <span className={`eval-pill eval-pill--${stat.status}`}>
                        {stat.status === 'passed'
                          ? '通过'
                          : stat.status === 'flaky'
                            ? '波动'
                            : '失败'}
                      </span>
                    </td>
                    <td>
                      {(stat.pass_rate * 100).toFixed(0)}% /{' '}
                      {((stat.pass_power_k[`pass^${stat.trials}`] ?? stat.pass_rate) * 100).toFixed(0)}%
                    </td>
                    <td>{(stat.avg_score * 100).toFixed(1)}</td>
                    <td>{stat.failures.join('；') || '—'}</td>
                    <td>
                      {stat.latest_run_id && (
                        <button
                          type="button"
                          className="as-button"
                          onClick={() =>
                            onRun(stat.latest_run_id!, stat.latest_session_id ?? undefined)
                          }
                        >
                          查看运行链路
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          {inspectedTrials[0] && (
            <div className="eval-trial-detail">
              <strong>
                用例明细：{inspectedTrials[0].case_name} (Trial #{inspectedTrials[0].trial_index + 1})
              </strong>
              <div className="eval-grader-chips">
                {inspectedTrials[0].grader_results.map((g) => (
                  <span
                    key={g.grader_name}
                    className={`eval-pill eval-pill--${g.passed ? 'passed' : 'failed'}`}
                    title={g.explanation}
                  >
                    [{g.tier}] {g.grader_name}: {(g.score * 100).toFixed(0)}%
                  </span>
                ))}
              </div>
              <div style={{ fontSize: 12 }}>
                <div>
                  <strong>工具轨迹：</strong>
                  {inspectedTrials[0].transcript.tool_calls.length
                    ? inspectedTrials[0].transcript.tool_calls.map((t) => t.name).join(' → ')
                    : '无工具调用'}
                </div>
                <div>
                  <strong>输出摘要：</strong>
                  {inspectedTrials[0].transcript.output_text || '（空）'}
                </div>
              </div>
              <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
                <input
                  aria-label="人工校准评语"
                  placeholder="填写人工校准评语（用于计算模型-人工一致率）"
                  value={reviewComment}
                  onChange={(e) => setReviewComment(e.target.value)}
                  style={{ flex: 1, minWidth: 220, padding: '6px 8px', border: '1px solid #d1d5db', borderRadius: 6 }}
                />
                <button
                  type="button"
                  className="as-button"
                  disabled={busy}
                  onClick={() => void handleHumanReview(inspectedTrials[0].case_id, true)}
                >
                  人工标为通过
                </button>
                <button
                  type="button"
                  className="as-button"
                  disabled={busy}
                  onClick={() => void handleHumanReview(inspectedTrials[0].case_id, false)}
                >
                  人工标为失败
                </button>
              </div>
            </div>
          )}
        </>
      )}

      <Dialog open={Boolean(editor)} onOpenChange={(open) => !open && !busy && setEditor(null)}>
        <DialogContent className="as-test-editor">
          <DialogTitle>{editor?.id ? '编辑评测集' : '新建评测集'}</DialogTitle>
          <DialogDescription>
            配置确定性断言、Google ADK 工具轨迹、Anthropic Outcome 与 LLM Rubric 细则。
          </DialogDescription>
          <div className="as-test-editor__scroll">
            {editor && (
              <>
                <div className="as-field">
                  <label htmlFor="eval-suite-name">评测集名称</label>
                  <input
                    id="eval-suite-name"
                    value={editor.name}
                    maxLength={120}
                    onChange={(e) => setEditor({ ...editor, key: clientUuid(), name: e.target.value })}
                  />
                </div>
                <div className="as-field">
                  <label htmlFor="eval-suite-latency">最大延迟预算 (ms，可选)</label>
                  <input
                    id="eval-suite-latency"
                    value={editor.maxLatencyMs}
                    onChange={(e) => setEditor({ ...editor, key: clientUuid(), maxLatencyMs: e.target.value })}
                  />
                </div>
                {editor.cases.map((item, idx) => (
                  <fieldset key={item.id}>
                    <legend>用例 {idx + 1}</legend>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-name`}>用例名称</label>
                      <input
                        id={`${item.id}-name`}
                        value={item.name}
                        onChange={(e) => updateCaseField(idx, { name: e.target.value })}
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-input`}>用户输入</label>
                      <textarea
                        id={`${item.id}-input`}
                        rows={2}
                        value={item.input}
                        onChange={(e) => updateCaseField(idx, { input: e.target.value })}
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-expected`}>期望包含文本 / 参考回复</label>
                      <textarea
                        id={`${item.id}-expected`}
                        rows={1}
                        value={item.expected_text}
                        onChange={(e) => updateCaseField(idx, { expected_text: e.target.value })}
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-traj`}>期望工具轨迹（逗号分隔，按调用顺序）</label>
                      <input
                        id={`${item.id}-traj`}
                        value={item.expected_trajectory.map((t) => t.name).join(',')}
                        onChange={(e) =>
                          updateCaseField(idx, {
                            expected_trajectory: e.target.value
                              .split(',')
                              .map((s) => s.trim())
                              .filter(Boolean)
                              .map((name) => ({ name })),
                          })
                        }
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-mode`}>轨迹匹配模式 (Google ADK)</label>
                      <Select
                        aria-label="轨迹匹配模式"
                        value={item.trajectory_match_mode}
                        onValueChange={(value) =>
                          updateCaseField(idx, { trajectory_match_mode: value as TrajectoryMatchMode })
                        }
                      >
                        <option value="IN_ORDER">IN_ORDER（按序包含）</option>
                        <option value="EXACT">EXACT（严格一致）</option>
                        <option value="ANY_ORDER">ANY_ORDER（不限顺序）</option>
                      </Select>
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-mustnot`}>禁止调用工具（逗号分隔）</label>
                      <input
                        id={`${item.id}-mustnot`}
                        value={item.must_not_call.join(',')}
                        onChange={(e) =>
                          updateCaseField(idx, {
                            must_not_call: e.target.value
                              .split(',')
                              .map((s) => s.trim())
                              .filter(Boolean),
                          })
                        }
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-rubrics`}>LLM Rubric 评分细则（每行一条）</label>
                      <textarea
                        id={`${item.id}-rubrics`}
                        rows={2}
                        value={item.rubrics.join('\n')}
                        onChange={(e) =>
                          updateCaseField(idx, {
                            rubrics: e.target.value
                              .split('\n')
                              .map((s) => s.trim())
                              .filter(Boolean),
                          })
                        }
                      />
                    </div>
                    <button
                      type="button"
                      className="as-button"
                      disabled={editor.cases.length === 1}
                      onClick={() =>
                        setEditor({
                          ...editor,
                          key: clientUuid(),
                          cases: editor.cases.filter((c) => c.id !== item.id),
                        })
                      }
                    >
                      移除用例
                    </button>
                  </fieldset>
                ))}
                <button
                  type="button"
                  className="as-button"
                  disabled={editor.cases.length >= 50}
                  onClick={() =>
                    setEditor({
                      ...editor,
                      key: clientUuid(),
                      cases: [...editor.cases, createEmptyCase(editor.cases.length + 1)],
                    })
                  }
                >
                  添加用例
                </button>
              </>
            )}
          </div>
          {error && <p role="alert">{error}</p>}
          <footer className="as-inline-actions">
            <button type="button" className="as-button" disabled={busy} onClick={() => setEditor(null)}>
              取消
            </button>
            <button
              type="button"
              className="as-button as-button--primary"
              disabled={busy}
              onClick={() => void handleSaveSuite()}
            >
              保存评测集
            </button>
          </footer>
        </DialogContent>
      </Dialog>

      <Dialog open={importOpen} onOpenChange={setImportOpen}>
        <DialogContent>
          <DialogTitle>导入 Promptfoo / Google ADK 评测集</DialogTitle>
          <DialogDescription>
            支持直接导入 Promptfoo YAML (`promptfooconfig.yaml`) 或 Google ADK `.evalset.json`。
          </DialogDescription>
          <div className="as-field">
            <label htmlFor="eval-import-fmt">导入格式</label>
            <Select
              aria-label="导入格式"
              value={importFormat}
              onValueChange={(v) => setImportFormat(v as typeof importFormat)}
            >
              <option value="promptfoo_yaml">Promptfoo YAML</option>
              <option value="adk_evalset">Google ADK Evalset JSON</option>
              <option value="studio_json">Agent Studio JSON</option>
            </Select>
          </div>
          <div className="as-field">
            <label htmlFor="eval-import-body">文件内容</label>
            <textarea
              id="eval-import-body"
              rows={8}
              value={importContent}
              onChange={(e) => setImportContent(e.target.value)}
            />
          </div>
          <div className="as-inline-actions">
            <button type="button" className="as-button" onClick={() => setImportOpen(false)}>
              取消
            </button>
            <button
              type="button"
              className="as-button as-button--primary"
              disabled={busy}
              onClick={() => void handleImportSuite()}
            >
              确认导入
            </button>
          </div>
        </DialogContent>
      </Dialog>

      <Dialog open={confirmOpen} onOpenChange={setConfirmOpen}>
        <DialogContent>
          <DialogTitle>确认执行 {totalPlannedRuns} 次评测运行？</DialogTitle>
          <DialogDescription>
            执行器：{runner}，共 {selectedSuite?.cases.length ?? 0} 条用例 × {trials} 轮
            {baseline ? ' × 2（候选 + 基线对比）' : ''}。结果将自动同步至可观测平台。
          </DialogDescription>
          <div className="as-inline-actions">
            <button type="button" className="as-button" disabled={busy} onClick={() => setConfirmOpen(false)}>
              取消
            </button>
            <button
              type="button"
              className="as-button as-button--primary"
              disabled={busy}
              onClick={() => void handleRunExperiment()}
            >
              {busy ? '评测执行中…' : '确认运行'}
            </button>
          </div>
        </DialogContent>
      </Dialog>
    </section>
  );
}
