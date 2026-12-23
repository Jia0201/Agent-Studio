import { defaultPageSize, DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowUpRight,
  CheckCircle2,
  ChartNoAxesColumn,
  FileCode2,
  Play,
  Plus,
  ShieldAlert,
  Sparkles,
} from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Select, StudioQueryError } from '@/shared/ui';
import { errorText } from '@/shared/api/client';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { clientUuid } from '@/shared/lib/uuid';
import { listSkills } from '@/features/resources/api/skillApi';
import { isPublishedSkill, readSkillEvalSource, type SkillEvalSource } from './skillEvalSource';
import {
  auditSkillEval,
  instantiateEvalTemplate,
  listSkillEvalRuns,
  listSkillEvalSuites,
  runSkillEval,
  saveSkillEvalSuite,
  type SkillAuditReport,
  type SkillBenchmarkCaseItem,
  type SkillEvalRunRecord,
  type SkillEvalSuiteRecord,
  type SkillTriggerQueryItem,
} from '@/features/agents/eval/client';

interface DraftSkillSuite {
  id?: string;
  sourceLabel?: string;
  name: string;
  description: string;
  skill_id?: string | null;
  skill_name: string;
  skill_description: string;
  skill_markdown: string;
  files?: SkillEvalSuiteRecord['skill']['files'];
  trigger_queries: SkillTriggerQueryItem[];
  benchmark_cases: SkillBenchmarkCaseItem[];
}

function defaultDraft(): DraftSkillSuite {
  return {
    name: '',
    description: '',
    skill_name: '',
    skill_description: '',
    skill_markdown:
      '---\nname: my-skill\ndescription: Use when user asks to ... Do not use for ...\n---\n\n# My Skill\n\n## 执行步骤\n1. ...\n',
    trigger_queries: [
      { id: 'pos_1', query: '', should_trigger: true, note: '正向应触发' },
      { id: 'neg_1', query: '', should_trigger: false, note: '负向不应触发' },
    ],
    benchmark_cases: [
      {
        id: 'bench_1',
        name: '核心任务对比用例',
        prompt: '',
        expected_assertions: [],
        forbidden_patterns: [],
        expected_files: [],
        rubrics: [],
      },
    ],
  };
}

export function SkillEvalPanel({
  source,
  selectedSuiteId,
  onSelectSuiteId,
  onHref,
}: {
  source?: SkillEvalSource | 'invalid' | null;
  selectedSuiteId: string;
  onSelectSuiteId: (id: string) => void;
  onHref: (href: string) => void;
}) {
  const queryClient = useQueryClient();
  const scope = workbenchScope(queryClient);
  const [railTab, setRailTab] = useState<'suites' | 'runs'>('suites');
  const [selectedRunId, setSelectedRunId] = useState('');
  const [preferredTab, setReportTab] = useState<'triggers' | 'benchmark' | 'audit'>('triggers');
  const [trials, setTrials] = useState(3);
  const [editor, setEditor] = useState<DraftSkillSuite | null>(null);
  const [quickAudit, setQuickAudit] = useState<SkillAuditReport | null>(null);
  const [selectedBenchCaseId, setSelectedBenchCaseId] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [pendingSource, setPendingSource] = useState(source);
  const [platformPageSize, setPlatformPageSize] = useState(defaultPageSize);
  const [platformPage, setPlatformPage] = useState(1);
  const [dirty, setDirty] = useState(false);
  const { requestLeave, guard } = useEditorGuard(!!editor && dirty);

  useEffect(() => {
    if (!pendingSource) return;
    if (pendingSource === 'invalid') {
      setError('Skill 来源参数无效，请从 Skills 重新进入评测。');
      setPendingSource(null);
      return;
    }
    const controller = new AbortController();
    const { signal } = controller;
    setError('');
    void readSkillEvalSource(pendingSource, signal).then(snapshot => {
      if (!signal.aborted) setEditor({ ...defaultDraft(), ...snapshot });
    }).catch(() => {
      if (!signal.aborted) setError('无法导入指定的 Skill 快照。请核对版本、内容和当前工作空间权限后重新进入。');
    }).finally(() => {
      if (!signal.aborted) setPendingSource(null);
    });
    return () => controller.abort();
  }, [pendingSource]);

  function closeEditor() {
    if (busy) return;
    requestLeave(() => {
      setDirty(false);
      setError('');
      setEditor(null);
    });
  }

  const suites = useQuery({
    queryKey: ['studio-skill-eval-suites', ...scope],
    queryFn: listSkillEvalSuites,
    retry: false,
  });

  const runs = useQuery({
    queryKey: ['studio-skill-eval-runs', ...scope],
    queryFn: () => listSkillEvalRuns(),
    retry: false,
  });

  const platformSkills = useQuery({
    queryKey: ['skill-eval-platform-skills', ...scope, platformPage, platformPageSize],
    queryFn: ({signal}) => listSkills('', platformPage, platformPageSize, signal),
    retry: false,
  });

  const published = (platformSkills.data?.items ?? []).filter(item =>
    isPublishedSkill(item.id, item.publishedRevision)
  );
  useEffect(() => {
    if (platformSkills.data) {
      const lastPage = Math.max(1, Math.ceil(platformSkills.data.total / platformPageSize));
      if (platformPage > lastPage) setPlatformPage(lastPage);
    }
  }, [platformSkills.data, platformPage, platformPageSize]);
  const suiteList = suites.data?.items ?? [];
  const runList = runs.data?.items ?? [];
  const activeSuite: SkillEvalSuiteRecord | undefined =
    selectedSuiteId ? suiteList.find((s) => s.id === selectedSuiteId) : suiteList[0];
  const activeRun: SkillEvalRunRecord | undefined = selectedRunId
    ? runList.find((r) => r.id === selectedRunId)
    : activeSuite && runList.find((r) => r.suite_id === activeSuite.id);

  function selectSuite(id: string) {
    setNotice('');
    setError('');
    onSelectSuiteId(id);
    setSelectedRunId('');
    setQuickAudit(null);
    setSelectedBenchCaseId('');
    setRailTab('suites');
  }

  const refresh = async () => {
    await queryClient.invalidateQueries({ queryKey: ['studio-skill-eval-suites', ...scope] });
    await queryClient.invalidateQueries({ queryKey: ['studio-skill-eval-runs', ...scope] });
  };

  const handleLoadTemplate = async () => {
    setBusy(true);
    setError('');
    try {
      const res = await instantiateEvalTemplate('skill_trigger_and_uplift');
      const created = res.suite as SkillEvalSuiteRecord;
      selectSuite(created.id);
      setNotice(`已加载官方 Skills 评测模板「${created.name}」`);
      await refresh();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const openEdit = (suite: SkillEvalSuiteRecord) => {
    setError('');
    setEditor({
      id: suite.id,
      name: suite.name,
      description: suite.description,
      skill_id: suite.skill.skill_id,
      skill_name: suite.skill.name,
      skill_description: suite.skill.description,
      skill_markdown: suite.skill.skill_markdown,
      files: suite.skill.files,
      trigger_queries: structuredClone(suite.trigger_queries),
      benchmark_cases: structuredClone(suite.benchmark_cases),
    });
  };

  const handleSave = async () => {
    if (!editor || busy) return;
    if (!editor.name.trim() || !editor.skill_name.trim()) {
      setError('请填写评测集名称和 Skill 名称');
      return;
    }
    const cases = editor.benchmark_cases.map(c => ({
      ...c,
      expected_assertions: c.expected_assertions.map(value => value.trim()).filter(Boolean),
    }));
    if (editor.sourceLabel && cases.some(c => !c.prompt.trim() || !c.expected_assertions.length)) {
      setError('请为每个功能用例填写输入和预期结果。');
      return;
    }
    setBusy(true);
    setError('');
    try {
      const saved = await saveSkillEvalSuite(
        {
          name: editor.name.trim(),
          description: editor.description.trim(),
          skill: {
            skill_id: editor.skill_id ?? null,
            name: editor.skill_name.trim(),
            description: editor.skill_description.trim(),
            skill_markdown: editor.skill_markdown,
            files: editor.files ?? [],
          },
          trigger_queries: editor.trigger_queries.filter((q) => q.query.trim()),
          benchmark_cases: cases.filter((c) => c.prompt.trim()),
        },
        editor.id
      );
      selectSuite(saved.id);
      if (editor.sourceLabel) setReportTab('benchmark');
      setDirty(false);
      setEditor(null);
      setNotice(`已保存 Skills 评测集「${saved.name}」v${saved.revision}`);
      await refresh();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleAuditOnly = async () => {
    if (!activeSuite) return;
    setBusy(true);
    setError('');
    try {
      const report = await auditSkillEval(activeSuite.skill);
      setQuickAudit(report);
      setReportTab('audit');
      setNotice(`SKILL.md 规范与安全体检完成：等级 ${report.grade} (${(report.overall_score * 100).toFixed(0)}分)`);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleRunFull = async () => {
    if (!activeSuite) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const result = await runSkillEval({
        suite_id: activeSuite.id,
        trials,
        run_audit: true,
        run_triggers: true,
        run_benchmark: true,
        emit_to_observability: true,
      });
      setReportTab(result.benchmark ? 'benchmark' : result.triggers ? 'triggers' : 'audit');
      setSelectedRunId(result.id);
      setQuickAudit(null);
      setSelectedBenchCaseId(result.benchmark?.cases[0]?.case_id ?? '');
      setNotice('Skills 离线评测已完成。');
      await refresh();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const directory = railTab === 'suites' ? suites : runs;
  const shownAudit = quickAudit ?? activeRun?.audit ?? null;
  const available = { triggers: activeRun?.triggers, benchmark: activeRun?.benchmark, audit: shownAudit };
  const reportTab = available[preferredTab] ? preferredTab :
    available.triggers ? 'triggers' : available.benchmark ? 'benchmark' : 'audit';
  const benchCases = activeRun?.benchmark?.cases ?? [];
  const inspectedBench =
    benchCases.find((c) => c.case_id === selectedBenchCaseId) ?? benchCases[0];

  if (pendingSource) {
    return <p className="evalc-stage" role="status">正在读取指定的 Skill 快照…</p>;
  }

  return (
    <div className="evalc-body">
      {/* Left Rail */}
      <aside className="evalc-panel" aria-label="Skills 评测目录">
        <div className="evalc-panel__head">
          <div className="obs-segmented" role="tablist" aria-label="Skills 评测目录切换">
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
              aria-selected={railTab === 'runs'}
              className={railTab === 'runs' ? 'is-active' : ''}
              onClick={() => setRailTab('runs')}
            >
              记录 ({runs.data ? runList.length : '—'})
            </button>
          </div>
          <Button variant="ghost" disabled={busy} onClick={() => {setError(''); setEditor(defaultDraft());}}>
            <Plus /> 新建
          </Button>
        </div>

        <div className="evalc-panel__scroll">
          {!directory.data ? (
            <p className="obs-empty-state" role="status">{directory.isError ? '目录读取失败，请刷新重试。' : '正在读取目录…'}</p>
          ) : railTab === 'suites' ? (
            suiteList.length > 0 ? (
              suiteList.map((suite) => (
                <button
                  key={suite.id}
                  type="button"
                  className={`evalc-list-row ${activeSuite?.id === suite.id ? 'is-selected' : ''}`}
                  aria-pressed={activeSuite?.id === suite.id}
                  title={suite.name}
                  onClick={() => selectSuite(suite.id)}
                >
                  <span className="evalc-icon evalc-icon--teal"><FileCode2 aria-hidden="true" /></span>
                  <div className="evalc-list-row__top">
                    <strong>{suite.name}</strong>
                  </div>
                  <div className="evalc-list-row__meta">
                    <span>{suite.skill.name}</span>
                    <span>{suite.trigger_queries.length} 触发样例</span>
                    <span>{suite.benchmark_cases.length} 对比用例</span>
                  </div>
                </button>
              ))
            ) : (
              <p className="obs-empty-state">暂无 Skills 评测集</p>
            )
          ) : runList.length > 0 ? (
            runList.map((run) => (
              <button
                key={run.id}
                title={run.skill_name}
                aria-pressed={activeRun?.id === run.id}
                type="button"
                className={`evalc-list-row ${activeRun?.id === run.id ? 'is-selected' : ''}`}
                onClick={() => {
                  if (run.suite_id) onSelectSuiteId(run.suite_id);
                  setSelectedRunId(run.id);
                  setQuickAudit(null);
                  setSelectedBenchCaseId('');
                }}
              >
                <span className="evalc-icon"><ChartNoAxesColumn aria-hidden="true" /></span>
                <div className="evalc-list-row__top">
                  <strong>{run.skill_name}</strong>
                  <span className={`obs-pill ${run.release_gate === 'pass' ? 'obs-pill--ok' : 'obs-pill--warn'}`}>
                    {run.release_gate === 'pass' ? '通过' : '需复核'}
                  </span>
                </div>
                <div className="evalc-list-row__meta">
                  <span>综合 {(run.overall_score * 100).toFixed(0)}分</span>
                  {run.triggers && <span>F1 {(run.triggers.f1 * 100).toFixed(0)}%</span>}
                  {run.benchmark && (
                    <span>
                      增益 {run.benchmark.score_delta >= 0 ? '+' : ''}
                      {(run.benchmark.score_delta * 100).toFixed(0)}%
                    </span>
                  )}
                </div>
              </button>
            ))
          ) : (
            <div className="obs-empty-state">
              <span>尚未运行 Skills 评测</span>
            </div>
          )}
        </div>
      </aside>

      {/* Right Stage */}
      <main className="evalc-panel">
        <div className="evalc-stage">
          {error && !editor && (
            <div className="obs-alert-card obs-alert-card--critical" role="alert">
              {error}
            </div>
          )}
          {notice && (
            <div className="obs-alert-card obs-alert-card--ok" role="status">
              {notice}
            </div>
          )}

          {/* Top Skills Action Bar */}
          <div className="evalc-runbar">
            <div className="evalc-runbar__title">
              <h2>
                {activeSuite ? `${activeSuite.name} · ${activeSuite.skill.name}` : 'Skills 评测工作台'}
              </h2>
              <div className="evalc-note">
                文档规范与安全体检 · 触发准确率 · 功能对比（离线模拟）
              </div>
            </div>

            <Select
              aria-label="Skills 对比轮数"
              value={String(trials)}
              onValueChange={(v) => setTrials(Number(v))}
            >
              {[1, 3, 5].map((k) => (
                <option key={k} value={String(k)}>
                  {k} 轮 A/B 对比
                </option>
              ))}
            </Select>

            <span className="evalc-spacer" />

            <Button variant="outline" disabled={busy} onClick={() => void handleLoadTemplate()}>
              <Sparkles /> 官方模板
            </Button>
            {activeSuite && (
              <>
                <Button variant="outline" disabled={busy} onClick={() => openEdit(activeSuite)}>
                  编辑 Skill 与样例
                </Button>
                <Button variant="outline" disabled={busy} onClick={() => void handleAuditOnly()}>
                  <ShieldAlert /> 规范体检
                </Button>
                <Button variant="default" disabled={busy} onClick={() => void handleRunFull()}>
                  <Play /> {busy ? '评测中…' : '运行 Skills 评测'}
                </Button>
              </>
            )}
          </div>

          {(suites.error || runs.error) && (
            <StudioQueryError error={suites.error ?? runs.error} busy={suites.isFetching || runs.isFetching}
              retry={() => Promise.all([suites.refetch(), runs.refetch()])} />
          )}

          {/* Summary KPI Band */}
          {(activeRun || shownAudit) && (
            <section className="evalc-metrics-band" aria-label="Skills 评测核心指标">
              <div className="evalc-metric-card">
                <span className="evalc-metric-card__label">With-Skill vs Without-Skill 增益</span>
                {activeRun?.benchmark ? (
                  <>
                    <div className="evalc-bar-row">
                      <div style={{ display: 'flex', justifyContent: 'space-between' }}>
                        <span>With-Skill（加载 Skill）</span>
                        <b>{(activeRun.benchmark.with_skill_avg_score * 100).toFixed(1)}%</b>
                      </div>
                      <div className="evalc-bar-track">
                        <div
                          className="evalc-bar-fill evalc-bar-fill--ok"
                          style={{ width: `${activeRun.benchmark.with_skill_avg_score * 100}%` }}
                        />
                      </div>
                    </div>
                    <div className="evalc-bar-row">
                      <div style={{ display: 'flex', justifyContent: 'space-between' }}>
                        <span>Without-Skill（无 Skill 基线）</span>
                        <b>{(activeRun.benchmark.without_skill_avg_score * 100).toFixed(1)}%</b>
                      </div>
                      <div className="evalc-bar-track">
                        <div
                          className="evalc-bar-fill"
                          style={{ width: `${activeRun.benchmark.without_skill_avg_score * 100}%` }}
                        />
                      </div>
                    </div>
                    <span style={{ fontSize: 11, color: '#15803d', fontWeight: 600 }}>
                      净增益 {activeRun.benchmark.score_delta >= 0 ? '+' : ''}
                      {(activeRun.benchmark.score_delta * 100).toFixed(1)}% · Token 开销 +
                      {activeRun.benchmark.avg_token_overhead}
                    </span>
                  </>
                ) : (
                  <span style={{ fontSize: 12, color: '#6b7280' }}>运行完整评测查看增益对比</span>
                )}
              </div>

              <div className="evalc-metric-card">
                <span className="evalc-metric-card__label">触发准确率 (F1)</span>
                <strong className="evalc-metric-card__value">
                  {activeRun?.triggers ? `${(activeRun.triggers.f1 * 100).toFixed(1)}%` : '—'}
                </strong>
                <span style={{ fontSize: 11, color: '#6b7280' }}>
                  {activeRun?.triggers
                    ? `P ${(activeRun.triggers.precision * 100).toFixed(0)}% · R ${(activeRun.triggers.recall * 100).toFixed(0)}% · 误触发 ${(activeRun.triggers.false_positive_rate * 100).toFixed(0)}%`
                    : '待运行触发评测'}
                </span>
              </div>

              <div className="evalc-metric-card">
                <span className="evalc-metric-card__label">SKILL.md 规范体检</span>
                <strong className="evalc-metric-card__value">
                  {shownAudit ? `${shownAudit.grade} · ${(shownAudit.overall_score * 100).toFixed(0)}` : '—'}
                </strong>
                <span style={{ fontSize: 11, color: '#6b7280' }}>
                  {shownAudit
                    ? `${shownAudit.line_count} 行 · ~${shownAudit.estimated_tokens} tokens`
                    : '待运行规范体检'}
                </span>
              </div>

              <div className="evalc-metric-card">
                <span className="evalc-metric-card__label">Skill 发布门禁</span>
                <strong className="evalc-metric-card__value">
                  {activeRun
                    ? activeRun.release_gate === 'pass'
                      ? '通过'
                      : '需优化'
                    : shownAudit?.passed
                      ? '体检通过'
                      : '待评测'}
                </strong>
                {activeRun?.trace_id && (
                  <Button
                    variant="ghost"
                    onClick={() => onHref(`/observability?trace=${encodeURIComponent(activeRun.trace_id)}`)}
                  >
                    查看 Trace <ArrowUpRight />
                  </Button>
                )}
              </div>
            </section>
          )}

          {/* Detailed Report Sub-Tabs */}
          {(activeRun || shownAudit) ? (
            <>
              <div className="obs-segmented" role="tablist" aria-label="Skills 评测明细切换" style={{ alignSelf: 'flex-start' }}>
                <button
                  type="button"
                  role="tab"
                  disabled={!available.triggers}
                  aria-selected={reportTab === 'triggers'}
                  className={reportTab === 'triggers' ? 'is-active' : ''}
                  onClick={() => setReportTab('triggers')}
                >
                  触发矩阵 ({activeRun?.triggers?.total ?? 0})
                </button>
                <button
                  type="button"
                  role="tab"
                  disabled={!available.benchmark}
                  aria-selected={reportTab === 'benchmark'}
                  className={reportTab === 'benchmark' ? 'is-active' : ''}
                  onClick={() => setReportTab('benchmark')}
                >
                  With / Without Skill 对比 ({benchCases.length})
                </button>
                <button
                  type="button"
                  role="tab"
                  disabled={!available.audit}
                  aria-selected={reportTab === 'audit'}
                  className={reportTab === 'audit' ? 'is-active' : ''}
                  onClick={() => setReportTab('audit')}
                >
                  规范与安全体检 ({shownAudit?.checks.length ?? 0})
                </button>
              </div>

              {reportTab === 'triggers' && activeRun?.triggers && (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                  <div className="evalc-confusion-strip">
                    <span className="obs-pill obs-pill--ok">TP 正确触发: {activeRun.triggers.tp}</span>
                    <span className="obs-pill obs-pill--ok">TN 正确忽略: {activeRun.triggers.tn}</span>
                    <span className="obs-pill obs-pill--err">FP 误触发: {activeRun.triggers.fp}</span>
                    <span className="obs-pill obs-pill--warn">FN 漏触发: {activeRun.triggers.fn}</span>
                    <span className="obs-pill">模式: {activeRun.triggers.eval_mode}</span>
                  </div>

                  {activeRun.triggers.suggestions.map((tip, i) => (
                    <div key={i} className="obs-alert-card obs-alert-card--ok">
                      <strong>描述优化建议</strong>
                      <span>{tip}</span>
                    </div>
                  ))}

                  <div className="evalc-scroll-table">
                    <table className="evalc-table evalc-cases">
                      <thead>
                        <tr>
                          <th>测试查询</th>
                          <th>期望</th>
                          <th>实际</th>
                          <th>判定</th>
                          <th>置信度</th>
                          <th>说明</th>
                        </tr>
                      </thead>
                      <tbody>
                        {activeRun.triggers.items.map((item) => (
                          <tr key={item.query_id}>
                            <td>{item.query}</td>
                            <td data-label="期望">{item.should_trigger ? '应触发' : '不触发'}</td>
                            <td data-label="实际">{item.predicted_trigger ? '已触发' : '未触发'}</td>
                            <td data-label="判定">
                              <span
                                className={`obs-pill ${
                                  item.outcome === 'TP' || item.outcome === 'TN'
                                    ? 'obs-pill--ok'
                                    : item.outcome === 'FP'
                                      ? 'obs-pill--err'
                                      : 'obs-pill--warn'
                                }`}
                              >
                                {item.outcome}
                              </span>
                            </td>
                            <td data-label="置信度">{(item.confidence * 100).toFixed(0)}%</td>
                            <td className="evalc-note" data-label="说明">{item.rationale}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </div>
              )}

              {reportTab === 'benchmark' && activeRun?.benchmark && (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                  <div className="evalc-scroll-table">
                    <table className="evalc-table evalc-cases">
                      <thead>
                        <tr>
                          <th>任务用例</th>
                          <th>With-Skill</th>
                          <th>Without-Skill</th>
                          <th>增益 Delta</th>
                          <th>Token 开销</th>
                          <th>结论</th>
                        </tr>
                      </thead>
                      <tbody>
                        {benchCases.map((c) => (
                          <tr key={c.case_id} onClick={() => setSelectedBenchCaseId(c.case_id)}>
                            <td>
                              <button
                                type="button"
                                style={{ fontWeight: 600, textDecoration: 'underline' }}
                                onClick={() => setSelectedBenchCaseId(c.case_id)}
                              >
                                {c.case_name}
                              </button>
                            </td>
                            <td data-label="With-Skill">{(c.with_skill_score * 100).toFixed(0)}%</td>
                            <td data-label="Without-Skill">{(c.without_skill_score * 100).toFixed(0)}%</td>
                            <td data-label="增益 Delta" style={{ fontWeight: 600, color: c.score_delta >= 0 ? '#15803d' : '#b91c1c' }}>
                              {c.score_delta >= 0 ? '+' : ''}
                              {(c.score_delta * 100).toFixed(1)}%
                            </td>
                            <td data-label="Token 开销">+{c.token_overhead} tok</td>
                            <td data-label="结论">
                              <span
                                className={`obs-pill ${
                                  c.verdict === 'improved'
                                    ? 'obs-pill--ok'
                                    : c.verdict === 'regressed'
                                      ? 'obs-pill--err'
                                      : ''
                                }`}
                              >
                                {c.verdict === 'improved'
                                  ? '显著提升'
                                  : c.verdict === 'regressed'
                                    ? '回退'
                                    : '持平'}
                              </span>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>

                  {inspectedBench && (
                    <div className="evalc-diff-grid">
                      <div className="evalc-detail-card">
                        <strong>With-Skill 输出（加载 {activeRun.skill_name}）</strong>
                        <pre className="obs-code-block">{inspectedBench.with_skill_output}</pre>
                        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                          {inspectedBench.assertion_details.map((a, idx) => (
                            <span
                              key={idx}
                              className={`obs-pill ${a.passed ? 'obs-pill--ok' : 'obs-pill--err'}`}
                            >
                              {a.passed ? '✓' : '✗'} {a.target}
                            </span>
                          ))}
                        </div>
                      </div>
                      <div className="evalc-detail-card">
                        <strong>Without-Skill 基线输出（未加载 Skill）</strong>
                        <pre className="obs-code-block">{inspectedBench.without_skill_output}</pre>
                      </div>
                    </div>
                  )}
                </div>
              )}

              {reportTab === 'audit' && shownAudit && (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                  {shownAudit.checks.map((chk) => (
                    <div
                      key={chk.id}
                      className={`obs-alert-card ${
                        chk.status === 'fail'
                          ? 'obs-alert-card--critical'
                          : chk.status === 'pass'
                            ? 'obs-alert-card--ok'
                            : ''
                      }`}
                    >
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                        <strong>
                          <CheckCircle2 style={{ width: 13, height: 13, display: 'inline', marginRight: 6 }} />
                          {chk.title}
                        </strong>
                        <span className="obs-pill">{(chk.score * 100).toFixed(0)}分</span>
                      </div>
                      <span>{chk.detail}</span>
                      {chk.suggestion && (
                        <span style={{ fontSize: 11, color: '#4b5563' }}>建议：{chk.suggestion}</span>
                      )}
                    </div>
                  ))}
                </div>
              )}
            </>
          ) : suites.isSuccess && runs.isSuccess && (
            <div className="obs-empty-state">
              <FileCode2 aria-hidden="true" />
              <strong>{activeSuite ? `当前评测集有 ${activeSuite.benchmark_cases.length} 个功能用例` : '开始 Skills 评测'}</strong>
              <span>
                {activeSuite ? '点击「运行 Skills 评测」查看离线模拟结果。' :
                  '可从平台导入已发布的 Skill，或用「官方模板」试评 SQL 巡检 Skill。'}
              </span>
            </div>
          )}
        </div>
        <div className="evalc-published-picker">
          {platformSkills.isError ? (
            <Button variant="outline" onClick={() => void platformSkills.refetch()}>重试读取平台 Skills</Button>
          ) : (
            <Select
              aria-label="从平台 Skills 导入评测"
              value=""
              disabled={busy || !published.length}
              onValueChange={id => {
                const item = published.find(skill => skill.id === id);
                if (item) setPendingSource({ id, version: item.publishedRevision });
              }}
            >
              <option value="">{platformSkills.isPending ? '正在读取 Skills…' :
                published.length ? '导入已发布 Skill…' : '本页暂无已发布 Skill'}</option>
              {published.map(sk => (
                <option key={sk.id} value={sk.id}>
                  {sk.name} · v{sk.publishedRevision}{sk.status === 'modified' && '（忽略草稿）'}
                </option>
              ))}
            </Select>
          )}
          <DirectoryPagination label="导入平台 Skills" page={platformPage}
            total={platformSkills.data?.total ?? 0} pageSize={platformPageSize}
            loading={busy || platformSkills.isFetching} onPage={setPlatformPage}
            onPageSize={size => { setPlatformPageSize(size); setPlatformPage(1); }}/>
        </div>
      </main>

      {/* Edit / Create Skill Eval Suite Dialog */}
      <Dialog open={Boolean(editor)} onOpenChange={open => !open && closeEditor()}>
        <DialogContent className="as-test-editor evalc-skill-editor">
          <DialogTitle>{editor?.sourceLabel ? '新建 Skill 功能评测' : editor?.id ? '编辑 Skills 评测集' : '新建 Skills 评测集'}</DialogTitle>
          <DialogDescription>
            {editor?.sourceLabel && <strong>已发布版本　{editor.sourceLabel}</strong>}
            功能对比采用离线模拟，只使用文档和用例，不会运行实际脚本。保存评测集后可手动运行评测。
          </DialogDescription>
          <div className="as-test-editor__scroll" onChangeCapture={() => setDirty(true)}>
            {editor && (
              <>
                <div className="as-field">
                  <label htmlFor="sk-suite-name">评测集名称</label>
                  <input
                    id="sk-suite-name"
                    value={editor.name}
                    onChange={(e) => setEditor({ ...editor, name: e.target.value })}
                  />
                </div>
                <fieldset className="evalc-benchmarks">
                  <legend>功能用例</legend>
                  {editor.benchmark_cases.map((c, idx) => {
                    const update = (change: Partial<SkillBenchmarkCaseItem>) => setEditor({
                      ...editor,
                      benchmark_cases: editor.benchmark_cases.map((item, i) =>
                        i === idx ? { ...item, ...change } : item
                      ),
                    });
                    return <div className="evalc-benchmark" key={c.id}>
                      <label>
                        用例名称
                        <input value={c.name} aria-label={`功能用例 ${idx + 1} 名称`}
                          onChange={e => update({name: e.target.value})} />
                      </label>
                      <label>
                        输入
                        <textarea rows={3} value={c.prompt} aria-label={`功能用例 ${idx + 1} 输入`}
                          placeholder="输入要验证的具体任务或样例数据"
                          onChange={e => update({prompt: e.target.value})} />
                      </label>
                      <label>
                        预期结果（每行一个应包含的要点）
                        <textarea rows={3} value={c.expected_assertions.join('\n')}
                          aria-label={`功能用例 ${idx + 1} 预期结果`}
                          placeholder="填写预期输出中的关键词、字段或提示"
                          onChange={e => update({expected_assertions: e.target.value.split('\n')})} />
                      </label>
                      {editor.benchmark_cases.length > 1 && <Button size="sm" variant="ghost"
                        onClick={() => {
                          setDirty(true);
                          setEditor({...editor,benchmark_cases:editor.benchmark_cases.filter((_,i) => i !== idx)});
                        }}>移除用例</Button>}
                    </div>;
                  })}
                  <Button variant="outline" size="sm" onClick={() => {
                    setDirty(true);
                    setEditor({...editor,benchmark_cases:[...editor.benchmark_cases,{
                      ...defaultDraft().benchmark_cases[0], id:'bench_' + clientUuid().slice(0,8),
                      name:'功能用例 ' + (editor.benchmark_cases.length + 1),
                    }]});
                  }}><Plus/>添加功能用例</Button>
                </fieldset>
                <div className="as-field">
                  <label htmlFor="sk-name">Skill 名称</label>
                  <input
                    id="sk-name"
                    readOnly={!!editor.sourceLabel}
                    value={editor.skill_name}
                    onChange={(e) => setEditor({ ...editor, skill_name: e.target.value })}
                  />
                </div>
                <div className="as-field">
                  <label htmlFor="sk-desc">Skill 描述（触发判定依据）</label>
                  <textarea
                    id="sk-desc"
                    readOnly={!!editor.sourceLabel}
                    rows={2}
                    value={editor.skill_description}
                    onChange={(e) => setEditor({ ...editor, skill_description: e.target.value })}
                  />
                </div>
                <div className="as-field">
                  <label htmlFor="sk-md">SKILL.md 正文</label>
                  <textarea
                    id="sk-md"
                    readOnly={!!editor.sourceLabel}
                    rows={6}
                    value={editor.skill_markdown}
                    onChange={(e) => setEditor({ ...editor, skill_markdown: e.target.value })}
                  />
                </div>

                <fieldset>
                  <legend>触发准确率测试样例（Should-Trigger / Should-Not-Trigger）</legend>
                  {editor.trigger_queries.map((q, idx) => (
                    <div key={q.id} className="evalc-trigger-case">
                      <input
                        aria-label={`触发测试查询 ${idx + 1}`}
                        value={q.query}
                        placeholder="输入用户提问…"
                        onChange={(e) =>
                          setEditor({
                            ...editor,
                            trigger_queries: editor.trigger_queries.map((item, i) =>
                              i === idx ? { ...item, query: e.target.value } : item
                            ),
                          })
                        }
                      />
                      <Select
                        aria-label="是否期望触发"
                        value={q.should_trigger ? 'true' : 'false'}
                        onValueChange={(v) => {
                          setDirty(true);
                          setEditor({
                            ...editor,
                            trigger_queries: editor.trigger_queries.map((item, i) =>
                              i === idx ? { ...item, should_trigger: v === 'true' } : item
                            ),
                          });
                        }}
                      >
                        <option value="true">应触发</option>
                        <option value="false">不应触发</option>
                      </Select>
                    </div>
                  ))}
                  <Button
                    variant="outline"
                    onClick={() => {
                      setDirty(true);
                      setEditor({
                        ...editor,
                        trigger_queries: [
                          ...editor.trigger_queries,
                          {
                            id: `tq_${clientUuid().slice(0, 6)}`,
                            query: '',
                            should_trigger: true,
                            note: '',
                          },
                        ],
                      });
                    }}
                  >
                    <Plus /> 添加触发样例
                  </Button>
                </fieldset>

              </>
            )}
          </div>
          {error && <div role="alert" className="evalc-import-error">{error}</div>}
          <footer className="as-inline-actions">
            <Button variant="outline" disabled={busy} onClick={closeEditor}>取消</Button>
            <Button disabled={busy} onClick={() => void handleSave()}>保存 Skills 评测集</Button>
          </footer>
        </DialogContent>
      </Dialog>
      {guard}
    </div>
  );
}
