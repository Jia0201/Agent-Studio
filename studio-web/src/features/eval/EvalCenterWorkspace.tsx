import { workbenchScope } from '@/shared/api/workbenchServices';
import { useState, useSyncExternalStore } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Activity,
  ArrowUpRight,
  Download,
  FlaskConical,
  Play,
  Plus,
  RefreshCw,
  Sparkles,
  Upload,
} from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Select } from '@/shared/ui';
import { api, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { currentFullPath, currentSearchParams, subscribeLocationChange } from '@/router';
import {
  evalSuiteExportUrl,
  importEvalSuite,
  listEvalExperiments,
  listEvalSuites,
  listHumanReviews,
  mineEvalSuiteFromTraces,
  saveEvalSuite,
  startEvalExperiment,
  submitHumanReview,
  type EvalCaseItem,
  type EvalRunnerType,
  type EvalSuiteRecord,
  type ExperimentRecord,
  type TrajectoryMatchMode,
} from '@/features/agents/eval/client';
import { fetchOtelTraces } from '@/features/records/observability/client';
import { SkillEvalPanel } from './SkillEvalPanel';
import { skillEvalSource } from './skillEvalSource';
import { EvalTemplatesPanel } from './EvalTemplatesPanel';
import './eval-center.css';

const DEFAULT_APP_ID = '00000000-0000-0000-0000-000000000000';

interface DraftSuiteState {
  id?: string;
  revision?: number;
  key: string;
  application_id: string;
  name: string;
  description: string;
  maxLatencyMs: string;
  cases: EvalCaseItem[];
}

function emptyCase(index: number): EvalCaseItem {
  return {
    id: `case_${clientUuid().slice(0, 8)}`,
    name: `评测用例 ${index}`,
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

export function EvalCenterWorkspace({ onHref }: { onHref: (href: string) => void }) {
  const scope = workbenchScope(useQueryClient());
  const location = useSyncExternalStore(subscribeLocationChange, currentFullPath, currentFullPath);
  return <EvalCenter key={JSON.stringify([...scope, location])} onHref={onHref} />;
}

function EvalCenter({ onHref }: { onHref: (href: string) => void }) {
  const queryClient = useQueryClient();
  const scope = workbenchScope(queryClient);
  const initialParams = currentSearchParams();
  const initialSuiteParam = initialParams.get('suite') ?? '';
  const initialModeParam = initialParams.get('mode');
  const [skillSource, setSkillSource] = useState(() => skillEvalSource(initialParams));

  const [evalMode, setEvalMode] = useState<'agents' | 'skills' | 'templates'>(
    initialModeParam === 'skills'
      ? 'skills'
      : initialModeParam === 'templates'
        ? 'templates'
        : 'agents'
  );
  const [scopeAppId, setScopeAppId] = useState('');
  const [railTab, setRailTab] = useState<'suites' | 'experiments'>('suites');
  const [selectedSuiteId, setSelectedSuiteId] = useState(initialSuiteParam);
  const [selectedSkillSuiteId, setSelectedSkillSuiteId] = useState('');
  const [selectedExpId, setSelectedExpId] = useState('');
  const [selectedCaseId, setSelectedCaseId] = useState('');

  const [candidate, setCandidate] = useState('candidate-v2');
  const [baseline, setBaseline] = useState('baseline-v1');
  const [runner, setRunner] = useState<EvalRunnerType>('local_simulator');
  const [trials, setTrials] = useState(3);

  const [editor, setEditor] = useState<DraftSuiteState | null>(null);
  const [importOpen, setImportOpen] = useState(false);
  const [importFormat, setImportFormat] = useState<'promptfoo_yaml' | 'adk_evalset' | 'studio_json'>('promptfoo_yaml');
  const [importContent, setImportContent] = useState('');
  const [mineOpen, setMineOpen] = useState(false);
  const [mineSuiteName, setMineSuiteName] = useState('生产 Trace 回归评测集');
  const [pickedTraceIds, setPickedTraceIds] = useState<string[]>([]);
  const [reviewComment, setReviewComment] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');

  const applications = useQuery({
    queryKey: ['eval-center-applications', ...scope],
    queryFn: () =>
      api<{ items?: Array<{ id: string; name: string }> } | Array<{ id: string; name: string }>>(
        '/agent-applications'
      ).then((res) => (Array.isArray(res) ? res : res.items ?? [])),
    retry: false,
  });

  const suites = useQuery({
    queryKey: ['studio-eval-suites', ...scope, scopeAppId || 'all'],
    queryFn: () => listEvalSuites(scopeAppId || undefined),
    retry: false,
  });

  const experiments = useQuery({
    queryKey: ['studio-eval-experiments', ...scope, scopeAppId || 'all'],
    queryFn: () => listEvalExperiments(scopeAppId || undefined),
    retry: false,
  });

  const obsTraces = useQuery({
    queryKey: ['eval-center-mine-traces', ...scope],
    queryFn: () => fetchOtelTraces({}),
    enabled: mineOpen,
    retry: false,
  });

  const suiteList = suites.data?.items ?? [];
  const expList = experiments.data?.items ?? [];
  const directory = railTab === 'suites' ? suites : experiments;

  const activeSuite: EvalSuiteRecord | undefined =
    suiteList.find((s) => s.id === selectedSuiteId) ?? suiteList[0];
  const activeExperiment: ExperimentRecord | undefined =
    expList.find((e) => e.id === selectedExpId) ??
    expList.find((e) => activeSuite && e.suite_id === activeSuite.id) ??
    expList[0];

  const reviews = useQuery({
    queryKey: ['studio-eval-reviews', ...scope, activeExperiment?.id],
    queryFn: () => listHumanReviews(activeExperiment!.id),
    enabled: Boolean(activeExperiment?.id),
    retry: false,
  });

  const loadError = suites.error ?? experiments.error ?? reviews.error;

  const refreshAll = async () => {
    if (evalMode === 'skills') {
      await Promise.all(['studio-skill-eval-suites', 'studio-skill-eval-runs', 'skill-eval-platform-skills']
        .map(key => queryClient.invalidateQueries({ queryKey: [key, ...scope] })));
      return;
    }
    await queryClient.invalidateQueries({ queryKey: ['studio-eval-suites', ...scope] });
    await queryClient.invalidateQueries({ queryKey: ['studio-eval-experiments', ...scope] });
    if (activeExperiment?.id) {
      await queryClient.invalidateQueries({ queryKey: ['studio-eval-reviews', ...scope, activeExperiment.id] });
    }
  };

  const openNewSuite = () => {
    setError('');
    setEditor({
      key: clientUuid(),
      application_id: scopeAppId || applications.data?.[0]?.id || DEFAULT_APP_ID,
      name: '',
      description: '',
      maxLatencyMs: '10000',
      cases: [emptyCase(1)],
    });
  };

  const openEditSuite = (suite: EvalSuiteRecord) => {
    setError('');
    const budget = suite.default_graders.find((g) => g.type === 'efficiency_budget');
    setEditor({
      id: suite.id,
      revision: suite.revision,
      key: clientUuid(),
      application_id: suite.application_id,
      name: suite.name,
      description: suite.description,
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
      setError('每条用例均需填写用户输入');
      return;
    }
    setBusy(true);
    setError('');
    try {
      const defaultGraders: Array<{
        name: string;
        type: string;
        threshold: number;
        params?: Record<string, unknown>;
      }> = [{ name: 'safety_guardrail', type: 'safety_guardrail', threshold: 1.0 }];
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
          application_id: editor.application_id,
          name: editor.name.trim(),
          description: editor.description.trim(),
          default_graders: defaultGraders,
          cases: editor.cases,
        },
      });
      setSelectedSuiteId(saved.id);
      setEditor(null);
      setNotice(`已保存评测集「${saved.name}」v${saved.revision}`);
      await refreshAll();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleRun = async () => {
    if (!activeSuite) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const result = await startEvalExperiment({
        suite_id: activeSuite.id,
        suite_version_id: activeSuite.version_id,
        candidate_version_id: candidate.trim() || 'candidate-v2',
        ...(baseline.trim() && baseline.trim() !== candidate.trim()
          ? { baseline_version_id: baseline.trim() }
          : {}),
        trials,
        candidate_target: { runner, simulated_profile: 'balanced' },
        ...(baseline.trim()
          ? { baseline_target: { runner, simulated_profile: 'regressed' } }
          : {}),
        emit_to_observability: true,
      });
      setSelectedExpId(result.id);
      setSelectedCaseId(result.case_stats[0]?.case_id ?? '');
      if (result.status === 'failed') setError('评测实验执行失败，请查看实验记录。');
      else setNotice(result.status === 'completed' ? '评测实验已完成。' : '评测实验正在运行。');
      await refreshAll();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleImport = async () => {
    if (!importContent.trim()) {
      setError('请粘贴 Promptfoo YAML、Google ADK evalset JSON 或 Studio JSON');
      return;
    }
    setBusy(true);
    setError('');
    try {
      const saved = await importEvalSuite({
        application_id: scopeAppId || applications.data?.[0]?.id || DEFAULT_APP_ID,
        format: importFormat,
        content: importContent,
      });
      setSelectedSuiteId(saved.id);
      setImportOpen(false);
      setImportContent('');
      setNotice(`已导入评测集「${saved.name}」(${saved.cases.length} 条用例)`);
      await refreshAll();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleMineFromTraces = async () => {
    if (!pickedTraceIds.length) {
      setError('请至少选择一条可观测 Trace');
      return;
    }
    setBusy(true);
    setError('');
    try {
      const saved = await mineEvalSuiteFromTraces({
        application_id: scopeAppId || applications.data?.[0]?.id || DEFAULT_APP_ID,
        suite_name: mineSuiteName.trim() || '生产 Trace 回归评测集',
        trace_ids: pickedTraceIds,
      });
      setSelectedSuiteId(saved.id);
      setMineOpen(false);
      setPickedTraceIds([]);
      setNotice(`已从 ${pickedTraceIds.length} 条 Trace 挖掘生成回归评测集「${saved.name}」`);
      await refreshAll();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleReview = async (caseId: string, passed: boolean) => {
    if (!activeExperiment) return;
    setBusy(true);
    setError('');
    try {
      await submitHumanReview({
        experiment_id: activeExperiment.id,
        case_id: caseId,
        trial_index: 0,
        reviewer: 'studio-operator',
        passed,
        score: passed ? 1.0 : 0.0,
        comment: reviewComment.trim() || (passed ? '人工复核通过' : '人工复核失败'),
      });
      setReviewComment('');
      setNotice('已提交人工校准记录并刷新一致率指标。');
      await queryClient.invalidateQueries({ queryKey: ['studio-eval-reviews', ...scope, activeExperiment.id] });
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const candidateStats = (activeExperiment?.case_stats ?? []).filter(
    (s) => s.version_label === 'candidate'
  );
  const inspectedTrial = (activeExperiment?.trial_results ?? []).find(
    (t) => t.version_label === 'candidate' && (!selectedCaseId || t.case_id === selectedCaseId)
  );

  return (
    <section className="evalc-shell" aria-label="评测中心">
      <header className="evalc-header">
        <div className="evalc-header__title">
          <FlaskConical aria-hidden="true" />
          <h1>评测中心</h1>
        </div>

        <span className={`obs-heartbeat ${loadError ? 'obs-heartbeat--offline' : ''}`}>
          <span className="obs-heartbeat__dot" />
          {loadError ? '读取失败' : suites.isPending || experiments.isPending ? '读取中' : '评测已连接'}
        </span>

        <nav className="obs-segmented" role="tablist" aria-label="评测类型切换">
          {([
            ['agents', '智能体评测'],
            ['skills', 'Skills 评测'],
            ['templates', '模板与评分器'],
          ] as const).map(([id, label]) => (
            <button
              key={id}
              type="button"
              role="tab"
              aria-selected={evalMode === id}
              className={evalMode === id ? 'is-active' : ''}
              onClick={() => {
                if (id !== 'skills') setSkillSource(null);
                setEvalMode(id);
              }}
            >
              {label}
            </button>
          ))}
        </nav>

        {evalMode === 'agents' && (
          <Select aria-label="按智能体筛选" value={scopeAppId} onValueChange={setScopeAppId}>
            <option value="">全部智能体</option>
            {(applications.data ?? []).map((app) => (
              <option key={app.id} value={app.id}>
                {app.name}
              </option>
            ))}
          </Select>
        )}

        <span className="evalc-spacer" />

        {evalMode === 'agents' && (
          <>
            <Button variant="outline" onClick={() => setMineOpen(true)}>
              <Sparkles /> 从 Trace 挖掘
            </Button>
            <Button variant="outline" onClick={() => setImportOpen(true)}>
              <Upload /> 导入 YAML/ADK
            </Button>
            <Button onClick={openNewSuite}>
              <Plus /> 新建评测集
            </Button>
          </>
        )}
        <Button variant="outline" onClick={() => onHref('/observability')}>
          <Activity /> 观测中心
        </Button>
        <Button variant="ghost" aria-label="刷新评测中心" onClick={() => void refreshAll()}>
          <RefreshCw />
        </Button>
      </header>

      {evalMode === 'skills' ? (
        <SkillEvalPanel
          source={skillSource}
          selectedSuiteId={selectedSkillSuiteId}
          onSelectSuiteId={setSelectedSkillSuiteId}
          onHref={onHref}
        />
      ) : evalMode === 'templates' ? (
        <EvalTemplatesPanel
          applicationId={scopeAppId || applications.data?.[0]?.id || DEFAULT_APP_ID}
          onCreated={(kind, suiteId, name) => {
            setNotice(`已通过模板创建「${name}」`);
            if (kind === 'skill') {
              setSelectedSkillSuiteId(suiteId);
              setEvalMode('skills');
              void queryClient.invalidateQueries({ queryKey: ['studio-skill-eval-suites', ...scope] });
            } else {
              setSelectedSuiteId(suiteId);
              setEvalMode('agents');
              void queryClient.invalidateQueries({ queryKey: ['studio-eval-suites', ...scope] });
            }
          }}
        />
      ) : (
      <div className="evalc-body">
        {/* Left Rail: Suites & Experiment History */}
        <aside className="evalc-panel" aria-label="评测集与历史实验">
          <div className="evalc-panel__head">
            <div className="obs-segmented" role="tablist" aria-label="评测目录切换">
              <button
                type="button"
                role="tab"
                aria-selected={railTab === 'suites'}
                className={railTab === 'suites' ? 'is-active' : ''}
                onClick={() => setRailTab('suites')}
              >
                评测集 ({suites.data ? suiteList.length : '—'})
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={railTab === 'experiments'}
                className={railTab === 'experiments' ? 'is-active' : ''}
                onClick={() => setRailTab('experiments')}
              >
                实验 ({experiments.data ? expList.length : '—'})
              </button>
            </div>
          </div>

          <div className="evalc-panel__scroll">
            {!directory.data ? (
              <div className="obs-empty-state" role="status">
                {directory.isError ? '目录读取失败，请刷新重试。' : '正在读取目录…'}
              </div>
            ) : railTab === 'suites' ? (
              suiteList.length > 0 ? (
                suiteList.map((suite) => (
                  <button
                    key={suite.id}
                    type="button"
                    className={`evalc-list-row ${activeSuite?.id === suite.id ? 'is-selected' : ''}`}
                    onClick={() => setSelectedSuiteId(suite.id)}
                  >
                    <div className="evalc-list-row__top">
                      <strong>{suite.name}</strong>
                      <span className="obs-pill">v{suite.revision}</span>
                    </div>
                    <div className="evalc-list-row__meta">
                      <span>{suite.cases.length} 用例</span>
                      <span>{suite.default_graders.length} 默认评分器</span>
                    </div>
                  </button>
                ))
              ) : (
                <div className="obs-empty-state">
                  <FlaskConical aria-hidden="true" />
                  <strong>暂无评测集</strong>
                  <span>点击「新建评测集」「导入 YAML/ADK」或「从 Trace 挖掘」开始。</span>
                </div>
              )
            ) : expList.length > 0 ? (
              expList.map((exp) => (
                <button
                  key={exp.id}
                  type="button"
                  className={`evalc-list-row ${activeExperiment?.id === exp.id ? 'is-selected' : ''}`}
                  onClick={() => {
                    setSelectedExpId(exp.id);
                    setSelectedCaseId(exp.case_stats[0]?.case_id ?? '');
                  }}
                >
                  <div className="evalc-list-row__top">
                    <strong>{exp.name}</strong>
                    <span
                      className={`obs-pill ${
                        exp.summary.candidate_pass_rate >= 0.8 ? 'obs-pill--ok' : 'obs-pill--warn'
                      }`}
                    >
                      {(exp.summary.candidate_pass_rate * 100).toFixed(0)}%
                    </span>
                  </div>
                  <div className="evalc-list-row__meta">
                    <span>pass^{exp.trials}: {(exp.summary.candidate_pass_power_k * 100).toFixed(0)}%</span>
                    <span>{exp.summary.total_trials} trials</span>
                    {exp.comparison && (
                      <span>{exp.comparison.release_gate === 'pass' ? '门禁通过' : '需复核'}</span>
                    )}
                  </div>
                </button>
              ))
            ) : (
              <div className="obs-empty-state">
                <span>尚未执行评测实验</span>
              </div>
            )}
          </div>
        </aside>

        {/* Main Stage: Runner + Release Gate Report */}
        <main className="evalc-panel">
          <div className="evalc-stage">
            {loadError && (
              <div className="obs-alert-card obs-alert-card--critical" role="alert">
                <strong>评测数据读取失败</strong>
                <span>{errorText(loadError)}</span>
              </div>
            )}

            {error && (
              <div className="obs-alert-card obs-alert-card--critical" role="alert">
                {error}
              </div>
            )}
            {notice && (
              <div className="obs-alert-card obs-alert-card--ok" role="status">
                {notice}
              </div>
            )}

            {activeSuite && (
              <div className="evalc-runbar">
                <div style={{ minWidth: 160 }}>
                  <strong style={{ fontSize: 14 }}>{activeSuite.name}</strong>
                  <div style={{ fontSize: 11, color: '#6b7280' }}>
                    v{activeSuite.revision} · {activeSuite.cases.length} 用例
                  </div>
                </div>

                <Select
                  aria-label="评测执行器"
                  value={runner}
                  onValueChange={(v) => setRunner(v as EvalRunnerType)}
                >
                  <option value="local_simulator">本地仿真 (离线 CI)</option>
                  <option value="studio_platform">Agent Studio 平台</option>
                  <option value="trace_replay">可观测 Trace 回放</option>
                  <option value="openai_compatible">OpenAI 兼容端点</option>
                </Select>

                <Select
                  aria-label="重复次数"
                  value={String(trials)}
                  onValueChange={(v) => setTrials(Number(v))}
                >
                  {[1, 2, 3, 5].map((k) => (
                    <option key={k} value={String(k)}>
                      {k} 轮 (pass@{k} / pass^{k})
                    </option>
                  ))}
                </Select>

                <input
                  aria-label="候选版本标识"
                  value={candidate}
                  onChange={(e) => setCandidate(e.target.value)}
                  placeholder="候选版本"
                  style={{ width: 116, height: 34, padding: '0 8px', borderRadius: 6, border: '1px solid rgba(15,23,42,0.12)', background: '#fff', fontSize: 12 }}
                />
                <input
                  aria-label="基线版本标识"
                  value={baseline}
                  onChange={(e) => setBaseline(e.target.value)}
                  placeholder="基线版本(可选)"
                  style={{ width: 116, height: 34, padding: '0 8px', borderRadius: 6, border: '1px solid rgba(15,23,42,0.12)', background: '#fff', fontSize: 12 }}
                />

                <span className="evalc-spacer" />

                <a
                  className="btn"
                  href={evalSuiteExportUrl(activeSuite.id)}
                  download={`${activeSuite.name}.yaml`}
                >
                  <Download /> 导出 YAML
                </a>
                <Button variant="outline" onClick={() => openEditSuite(activeSuite)}>
                  编辑用例
                </Button>
                <Button disabled={busy} onClick={() => void handleRun()}>
                  <Play /> {busy ? '执行中…' : '运行评测'}
                </Button>
              </div>
            )}

            {activeExperiment ? (
              <>
                <section className="evalc-metrics-band" aria-label="评测实验质量门禁指标">
                  <div className="evalc-metric-card">
                    <span className="evalc-metric-card__label">能力 vs 稳定性 (Anthropic)</span>
                    <div className="evalc-bar-row">
                      <div style={{ display: 'flex', justifyContent: 'space-between' }}>
                        <span>pass@{activeExperiment.trials} (至少 1 轮成功)</span>
                        <b>{(activeExperiment.summary.candidate_pass_at_k * 100).toFixed(1)}%</b>
                      </div>
                      <div className="evalc-bar-track">
                        <div
                          className="evalc-bar-fill"
                          style={{ width: `${activeExperiment.summary.candidate_pass_at_k * 100}%` }}
                        />
                      </div>
                    </div>
                    <div className="evalc-bar-row">
                      <div style={{ display: 'flex', justifyContent: 'space-between' }}>
                        <span>pass^{activeExperiment.trials} (连续全部成功)</span>
                        <b>{(activeExperiment.summary.candidate_pass_power_k * 100).toFixed(1)}%</b>
                      </div>
                      <div className="evalc-bar-track">
                        <div
                          className={`evalc-bar-fill ${
                            activeExperiment.summary.candidate_pass_power_k >= 0.8
                              ? 'evalc-bar-fill--ok'
                              : 'evalc-bar-fill--warn'
                          }`}
                          style={{ width: `${activeExperiment.summary.candidate_pass_power_k * 100}%` }}
                        />
                      </div>
                    </div>
                  </div>

                  <div className="evalc-metric-card">
                    <span className="evalc-metric-card__label">综合加权分 / 通过率</span>
                    <strong className="evalc-metric-card__value">
                      {(activeExperiment.summary.candidate_avg_score * 100).toFixed(1)}
                    </strong>
                    <span style={{ fontSize: 12, color: '#6b7280' }}>
                      通过 {activeExperiment.summary.candidate_passed_cases} · 波动{' '}
                      {activeExperiment.summary.candidate_flaky_cases} · 失败{' '}
                      {activeExperiment.summary.candidate_failed_cases}
                    </span>
                  </div>

                  <div className="evalc-metric-card">
                    <span className="evalc-metric-card__label">基线对比门禁</span>
                    <strong className="evalc-metric-card__value">
                      {activeExperiment.comparison
                        ? activeExperiment.comparison.release_gate === 'pass'
                          ? '通过'
                          : '需复核'
                        : '单版本'}
                    </strong>
                    <span style={{ fontSize: 12, color: '#6b7280' }}>
                      {activeExperiment.comparison
                        ? `提升 ${activeExperiment.comparison.improved} · 回退 ${activeExperiment.comparison.regressed}`
                        : `平均耗时 ${activeExperiment.summary.avg_latency_ms.toFixed(0)}ms`}
                    </span>
                  </div>

                  <div className="evalc-metric-card">
                    <span className="evalc-metric-card__label">人机校准一致性</span>
                    <strong className="evalc-metric-card__value">
                      {reviews.data && reviews.data.calibration.exact_agreement != null
                        ? `${(reviews.data.calibration.exact_agreement * 100).toFixed(0)}%`
                        : '—'}
                    </strong>
                    <span style={{ fontSize: 12, color: '#6b7280' }}>
                      Cohen&apos;s κ = {reviews.data?.calibration.cohens_kappa ?? '待标注'} · $
                      {activeExperiment.summary.total_cost_usd.toFixed(5)}
                    </span>
                  </div>
                </section>

                <div style={{ border: '1px solid rgba(15,23,42,0.08)', borderRadius: 10, overflow: 'hidden' }}>
                  <table className="evalc-table">
                    <thead>
                      <tr>
                        <th>用例</th>
                        <th>状态</th>
                        <th>通过率 / pass^{activeExperiment.trials}</th>
                        <th>综合分</th>
                        <th>失败原因</th>
                        <th>观测追踪</th>
                      </tr>
                    </thead>
                    <tbody>
                      {candidateStats.map((stat) => (
                        <tr key={stat.case_id} onClick={() => setSelectedCaseId(stat.case_id)}>
                          <td>
                            <button
                              type="button"
                              style={{ fontWeight: 600, textDecoration: 'underline' }}
                              onClick={() => setSelectedCaseId(stat.case_id)}
                            >
                              {stat.case_name}
                            </button>
                          </td>
                          <td>
                            <span
                              className={`obs-pill ${
                                stat.status === 'passed'
                                  ? 'obs-pill--ok'
                                  : stat.status === 'flaky'
                                    ? 'obs-pill--warn'
                                    : 'obs-pill--err'
                              }`}
                            >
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
                          <td style={{ maxWidth: 280, fontSize: 12, color: '#6b7280' }}>
                            {stat.failures.join('；') || '—'}
                          </td>
                          <td>
                            {stat.latest_trace_id && (
                              <Button
                                variant="ghost"
                                onClick={(e) => {
                                  e.stopPropagation();
                                  onHref(`/observability?trace=${encodeURIComponent(stat.latest_trace_id!)}`);
                                }}
                              >
                                查看 Trace <ArrowUpRight />
                              </Button>
                            )}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>

                {inspectedTrial && (
                  <section className="evalc-detail-card" aria-label="评分器明细与人工校准">
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                      <strong>
                        用例剖析：{inspectedTrial.case_name} (Trial #{inspectedTrial.trial_index + 1})
                      </strong>
                      <span style={{ fontSize: 12, color: '#6b7280' }}>
                        工具轨迹：
                        {inspectedTrial.transcript.tool_calls.length
                          ? inspectedTrial.transcript.tool_calls.map((t) => t.name).join(' → ')
                          : '无工具调用'}
                      </span>
                    </div>

                    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                      {inspectedTrial.grader_results.map((g) => (
                        <span
                          key={g.grader_name}
                          className={`obs-pill ${g.passed ? 'obs-pill--ok' : 'obs-pill--err'}`}
                          title={g.explanation}
                        >
                          [{g.tier}] {g.grader_name}: {(g.score * 100).toFixed(0)}%
                        </span>
                      ))}
                    </div>

                    <pre className="obs-code-block">{inspectedTrial.transcript.output_text || '（空输出）'}</pre>

                    <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'center' }}>
                      <input
                        aria-label="人工校准评语"
                        value={reviewComment}
                        onChange={(e) => setReviewComment(e.target.value)}
                        placeholder="填写人工复核评语以校准自动评分器…"
                        style={{
                          flex: 1,
                          minWidth: 220,
                          height: 34,
                          padding: '0 10px',
                          borderRadius: 6,
                          border: '1px solid rgba(15,23,42,0.12)',
                          background: '#fff',
                          fontSize: 12,
                        }}
                      />
                      <Button variant="outline" disabled={busy} onClick={() => void handleReview(inspectedTrial.case_id, true)}>
                        人工通过
                      </Button>
                      <Button variant="outline" disabled={busy} onClick={() => void handleReview(inspectedTrial.case_id, false)}>
                        人工不通过
                      </Button>
                    </div>
                  </section>
                )}
              </>
            ) : suites.isSuccess && experiments.isSuccess && (
              <div className="obs-empty-state">
                <FlaskConical aria-hidden="true" />
                <strong>选择评测集并运行首次实验</strong>
                <span>
                  支持 Google ADK 工具轨迹、Anthropic pass@k / pass^k 与 Outcome、Promptfoo 安全护栏及观测闭环。
                </span>
              </div>
            )}
          </div>
        </main>
      </div>
      )}

      {/* Create / Edit Suite Dialog */}
      <Dialog open={Boolean(editor)} onOpenChange={(open) => !open && !busy && setEditor(null)}>
        <DialogContent className="as-test-editor">
          <DialogTitle>{editor?.id ? '编辑评测集' : '新建评测集'}</DialogTitle>
          <DialogDescription>
            配置确定性断言、Google ADK 工具轨迹（EXACT / IN_ORDER / ANY_ORDER）与 LLM Rubric。
          </DialogDescription>
          <div className="as-test-editor__scroll">
            {editor && (
              <>
                <div className="as-field">
                  <label htmlFor="evalc-name">评测集名称</label>
                  <input
                    id="evalc-name"
                    value={editor.name}
                    onChange={(e) => setEditor({ ...editor, key: clientUuid(), name: e.target.value })}
                  />
                </div>
                <div className="as-field">
                  <label htmlFor="evalc-latency">最大延迟预算 (ms)</label>
                  <input
                    id="evalc-latency"
                    value={editor.maxLatencyMs}
                    onChange={(e) => setEditor({ ...editor, key: clientUuid(), maxLatencyMs: e.target.value })}
                  />
                </div>
                {editor.cases.map((item, idx) => (
                  <fieldset key={item.id}>
                    <legend>用例 {idx + 1}</legend>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-n`}>用例名称</label>
                      <input
                        id={`${item.id}-n`}
                        value={item.name}
                        onChange={(e) =>
                          setEditor({
                            ...editor,
                            key: clientUuid(),
                            cases: editor.cases.map((c, i) => (i === idx ? { ...c, name: e.target.value } : c)),
                          })
                        }
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-in`}>用户输入</label>
                      <textarea
                        id={`${item.id}-in`}
                        rows={2}
                        value={item.input}
                        onChange={(e) =>
                          setEditor({
                            ...editor,
                            key: clientUuid(),
                            cases: editor.cases.map((c, i) => (i === idx ? { ...c, input: e.target.value } : c)),
                          })
                        }
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-exp`}>期望包含文本</label>
                      <input
                        id={`${item.id}-exp`}
                        value={item.expected_text}
                        onChange={(e) =>
                          setEditor({
                            ...editor,
                            key: clientUuid(),
                            cases: editor.cases.map((c, i) =>
                              i === idx ? { ...c, expected_text: e.target.value } : c
                            ),
                          })
                        }
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-tr`}>期望工具轨迹（逗号分隔）</label>
                      <input
                        id={`${item.id}-tr`}
                        value={item.expected_trajectory.map((t) => t.name).join(',')}
                        onChange={(e) =>
                          setEditor({
                            ...editor,
                            key: clientUuid(),
                            cases: editor.cases.map((c, i) =>
                              i === idx
                                ? {
                                    ...c,
                                    expected_trajectory: e.target.value
                                      .split(',')
                                      .map((s) => s.trim())
                                      .filter(Boolean)
                                      .map((name) => ({ name })),
                                  }
                                : c
                            ),
                          })
                        }
                      />
                    </div>
                    <div className="as-field">
                      <label htmlFor={`${item.id}-tm`}>轨迹匹配模式</label>
                      <Select
                        aria-label="轨迹匹配模式"
                        value={item.trajectory_match_mode}
                        onValueChange={(value) =>
                          setEditor({
                            ...editor,
                            key: clientUuid(),
                            cases: editor.cases.map((c, i) =>
                              i === idx ? { ...c, trajectory_match_mode: value as TrajectoryMatchMode } : c
                            ),
                          })
                        }
                      >
                        <option value="IN_ORDER">IN_ORDER</option>
                        <option value="EXACT">EXACT</option>
                        <option value="ANY_ORDER">ANY_ORDER</option>
                      </Select>
                    </div>
                  </fieldset>
                ))}
                <Button
                  variant="outline"
                  onClick={() =>
                    setEditor({
                      ...editor,
                      key: clientUuid(),
                      cases: [...editor.cases, emptyCase(editor.cases.length + 1)],
                    })
                  }
                >
                  <Plus /> 添加用例
                </Button>
              </>
            )}
          </div>
          <footer className="as-inline-actions">
            <Button variant="outline" onClick={() => setEditor(null)}>取消</Button>
            <Button disabled={busy} onClick={() => void handleSaveSuite()}>保存评测集</Button>
          </footer>
        </DialogContent>
      </Dialog>

      {/* Import Dialog */}
      <Dialog open={importOpen} onOpenChange={setImportOpen}>
        <DialogContent>
          <DialogTitle>导入 Promptfoo / Google ADK 评测集</DialogTitle>
          <DialogDescription>支持 Promptfoo YAML、Google ADK `.evalset.json` 与 Studio JSON。</DialogDescription>
          <div className="as-field">
            <label htmlFor="evalc-import-fmt">格式</label>
            <Select aria-label="导入格式" value={importFormat} onValueChange={(v) => setImportFormat(v as typeof importFormat)}>
              <option value="promptfoo_yaml">Promptfoo YAML</option>
              <option value="adk_evalset">Google ADK Evalset JSON</option>
              <option value="studio_json">Agent Studio JSON</option>
            </Select>
          </div>
          <div className="as-field">
            <label htmlFor="evalc-import-text">内容</label>
            <textarea id="evalc-import-text" rows={8} value={importContent} onChange={(e) => setImportContent(e.target.value)} />
          </div>
          <div className="as-inline-actions">
            <Button variant="outline" onClick={() => setImportOpen(false)}>取消</Button>
            <Button disabled={busy} onClick={() => void handleImport()}>导入</Button>
          </div>
        </DialogContent>
      </Dialog>

      {/* Mine from Observability Traces Dialog */}
      <Dialog open={mineOpen} onOpenChange={setMineOpen}>
        <DialogContent>
          <DialogTitle>从可观测 Trace 挖掘回归评测集</DialogTitle>
          <DialogDescription>
            直接从 `studio-observability` 选取生产 Trace，自动提取输入、期望输出与工具调用轨迹。
          </DialogDescription>
          <div className="as-field">
            <label htmlFor="evalc-mine-name">生成评测集名称</label>
            <input id="evalc-mine-name" value={mineSuiteName} onChange={(e) => setMineSuiteName(e.target.value)} />
          </div>
          <div className="evalc-trace-pick-list">
            {(obsTraces.data?.items ?? []).map((t) => {
              const checked = pickedTraceIds.includes(t.trace_id);
              return (
                <label key={t.trace_id} className="evalc-trace-pick-row">
                  <input
                    type="checkbox"
                    checked={checked}
                    onChange={() =>
                      setPickedTraceIds((curr) =>
                        checked ? curr.filter((id) => id !== t.trace_id) : [...curr, t.trace_id]
                      )
                    }
                  />
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <strong>{t.agent_name || t.root_span_name}</strong>
                    <div style={{ color: '#6b7280', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                      {t.input_preview || t.trace_id}
                    </div>
                  </div>
                  <span className="obs-pill">{t.tool_call_count} Tools</span>
                </label>
              );
            })}
            {!obsTraces.isPending && !(obsTraces.data?.items?.length) && (
              <p style={{ fontSize: 12, color: '#6b7280' }}>
                {obsTraces.isError ? errorText(obsTraces.error) : '当前空间暂无可用于评测的链路。'}
              </p>
            )}
          </div>
          <div className="as-inline-actions">
            <Button variant="outline" onClick={() => setMineOpen(false)}>取消</Button>
            <Button disabled={busy || !pickedTraceIds.length} onClick={() => void handleMineFromTraces()}>
              生成回归集 ({pickedTraceIds.length})
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </section>
  );
}
