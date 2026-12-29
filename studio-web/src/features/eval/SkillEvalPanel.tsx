import { useRows, type Navigate } from './useEvaluationDirectory';
import { useCasePage, PasteCases } from './CaseRows';
import { EvaluationTable } from './EvaluationTable';
import { SkillLiveEvaluation } from './SkillLiveEvaluation';
import { errorText, formatDate } from '@/shared/api/client';
import { defaultPageSize, DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowUpRight,
  Search,
  FileCode2,
  Plus,
  ShieldAlert,
  Sparkles,
} from 'lucide-react';
import { Button, Input, Select, StudioQueryError } from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { clientUuid } from '@/shared/lib/uuid';
import { listSkills } from '@/features/resources/api/skillApi';
import { isPublishedSkill, readSkillEvalSource, type SkillEvalSource } from './skillEvalSource';
import {
  auditSkillEval,
  instantiateEvalTemplate,
  listSkillEvalRuns,
  listSkillEvalSuites,
  saveSkillEvalSuite,
  type SkillAuditReport,
  type SkillBenchmarkCaseItem,
  type SkillDefinitionPayload,
  type SkillEvalSuiteRecord,
  type SkillTriggerQueryItem,
} from '@/features/agents/eval/client';

interface DraftSkillSuite {
  id?: string;
  snapshot?: SkillDefinitionPayload;
  name: string;
  description: string;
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
        name: '核心任务',
        prompt: '',
        expected_assertions: [],
        forbidden_patterns: [],
        expected_files: [],
        rubrics: [],
      },
    ],
  };
}

function hasSnapshot(skill: SkillDefinitionPayload) {
  return isPublishedSkill(skill.skill_id ?? '', skill.published_version ?? '') &&
    /^[a-f0-9]{64}$/.test(skill.content_digest ?? '');
}

function AuditSummary({report}:{report:SkillAuditReport}) {
  return <section className="evalc-detail-card" aria-label="静态体检明细">
    <div className="evalc-row"><h2>SKILL.md 静态体检</h2>
      <span className="obs-pill">{report.grade} · {Math.round(report.overall_score * 100)} 分</span>
      <span className="evalc-note">{report.line_count} 行 · 预计 {report.estimated_tokens} tokens</span>
    </div>
    {report.checks.map(item=><div key={item.id} className={'obs-alert-card ' + (
      item.status==='fail'?'obs-alert-card--critical':item.status==='pass'?'obs-alert-card--ok':''
    )}>
      <strong>{item.title}</strong>
      <span className="obs-pill">{Math.round(item.score*100)} 分</span>
      <span>{item.detail}</span>
      {item.suggestion && <span className="evalc-note">{item.suggestion}</span>}
    </div>)}
  </section>;
}

// Legacy evidence stays separate from gateway results and loads only on explicit expansion.
function SkillHistory({suiteId,onHref}:{suiteId:string;onHref:(url:string)=>void}) {
  const [open,setOpen]=useState(false);
  const [selected,setSelected]=useState('');
  const scope=workbenchScope(useQueryClient());
  const runs=useQuery({
    queryKey:['studio-skill-eval-runs',...scope,suiteId],
    queryFn:()=>listSkillEvalRuns(suiteId),
    enabled:open,retry:false,
  });
  const history=(runs.data?.items??[]).filter(row=>row.suite_id===suiteId &&
    (row.runner===undefined || row.runner==='legacy_simulation'));
  const report=history.find(row=>row.id===selected)??history[0];
  return <details className="ev-paste" onToggle={event=>setOpen(event.currentTarget.open)}>
    <summary>历史模拟，仅供参考</summary>
    {open && (runs.isError ? <StudioQueryError error={runs.error} busy={runs.isFetching} retry={()=>runs.refetch()}/> :
      runs.isPending ? <p role="status">正在读取历史模拟记录…</p> :
      !report ? <p className="evalc-note">暂无历史模拟记录</p> : <>
        <div className="evalc-row ev-history">
          <Select aria-label="历史模拟记录" value={report.id} onValueChange={setSelected}>
            {history.map(row=><option key={row.id} value={row.id}>
              {row.suite_revision?'v'+row.suite_revision+' · ':''}{formatDate(row.created_at)}
            </option>)}
          </Select>
          <span className="evalc-note">模拟数据不参与本次评分。</span>
          {report.trace_id && <Button variant="ghost" onClick={()=>onHref('/observability?trace='+encodeURIComponent(report.trace_id))}>
            查看 Trace <ArrowUpRight/>
          </Button>}
        </div>
        {report.audit && <AuditSummary report={report.audit}/>}
        {report.triggers && <>
          <h3>历史触发预测 · F1 {(report.triggers.f1*100).toFixed(1)}%</h3>
          <EvaluationTable key={report.id+'-triggers'} label="历史触发预测" rows={report.triggers.items}
            identify={row=>row.query_id} match={row=>row.query}
            fields={[
              ['用户输入',row=>row.query],['期望',row=>row.should_trigger?'应触发':'不应触发'],
              ['模拟预测',row=>row.predicted_trigger?'触发':'不触发'],['判定',row=>row.outcome],
              ['说明',row=>row.rationale],
            ]}/>
        </>}
        {report.benchmark && <>
          <h3>历史功能模拟</h3>
          <EvaluationTable key={report.id+'-tasks'} label="历史功能模拟" rows={report.benchmark.cases}
            identify={row=>row.case_id} match={row=>row.case_name}
            fields={[
              ['用例',row=>row.case_name],['启用时的模拟输出',row=>row.with_skill_output],
              ['停用时的模拟输出',row=>row.without_skill_output],
              ['模拟分差',row=>(row.score_delta*100).toFixed(1)+' 分'],
              ['断言',row=>row.assertion_details?.map(a=>(a.passed?'通过 · ':'未通过 · ')+a.target).join('\n')],
            ]}/>
        </>}
      </>)}
  </details>;
}

function SkillFields({editor,setEditor,busy}:{
  editor:DraftSkillSuite;
  setEditor:(draft:DraftSkillSuite)=>void;
  busy:boolean;
}) {
  const benchmarks=useCasePage(editor.benchmark_cases.length,'功能用例');
  const triggers=useCasePage(editor.trigger_queries.length,'触发样例');
  return <div className="as-test-editor__scroll evalc-dialog__scroll" inert={busy || undefined}>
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
      <p className="evalc-note">预期关键词和流程要求至少填写一项。关键词逐字匹配，流程由评测助手判定。</p>
      <PasteCases disabled={busy} columns="任务输入、预期关键词、流程要求（选填）" append={rows=>{
        const old=editor.benchmark_cases.filter(c=>c.prompt||c.expected_assertions.length);
        benchmarks.show(old.length);
        setEditor({...editor,benchmark_cases:[...old,...rows.map(([prompt,term,flow],i)=>({
          ...defaultDraft().benchmark_cases[0],id:'bench_'+clientUuid(),name:'功能用例 '+(old.length+i+1),
          prompt,expected_assertions:[term],rubrics:flow?[flow]:[],
        }))]});
      }}/>
      {editor.benchmark_cases.slice(benchmarks.start,benchmarks.end).map((c, offset) => {
        const idx=benchmarks.start+offset;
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
          {([['rubrics','流程要求'],['expected_files','预期文件'],['forbidden_patterns','禁止出现的内容']] as const).map(([field,label])=>
            <label key={field}>{label}（每行一条）<textarea rows={2} aria-label={`功能用例 ${idx + 1} ${label}`} value={c[field].join('\n')}
              onChange={e=>update({[field]:e.target.value.split('\n')})}/></label>)}
          <Button size="sm" variant="ghost"
            onClick={() => {
              setEditor({...editor,benchmark_cases:editor.benchmark_cases.filter((_,i) => i !== idx)});
            }}>移除用例</Button>
        </div>;
      })}
      {benchmarks.controls}
      <Button variant="outline" size="sm" onClick={() => {
        benchmarks.show(editor.benchmark_cases.length);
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
        readOnly={!!editor.snapshot}
        value={editor.snapshot?.name ?? editor.skill_name}
        onChange={editor.snapshot ? undefined : (e) => setEditor({ ...editor, skill_name: e.target.value })}
      />
    </div>
    <div className="as-field">
      <label htmlFor="sk-desc">Skill 描述</label>
      <textarea
        id="sk-desc"
        readOnly={!!editor.snapshot}
        rows={2}
        value={editor.snapshot?.description ?? editor.skill_description}
        onChange={editor.snapshot ? undefined : (e) => setEditor({ ...editor, skill_description: e.target.value })}
      />
    </div>
    <div className="as-field">
      <label htmlFor="sk-md">SKILL.md 正文</label>
      <textarea
        id="sk-md"
        readOnly={!!editor.snapshot}
        rows={6}
        value={editor.snapshot?.skill_markdown ?? editor.skill_markdown}
        onChange={editor.snapshot ? undefined : (e) => setEditor({ ...editor, skill_markdown: e.target.value })}
      />
    </div>

    <fieldset>
      <legend>触发样例</legend>
      {editor.trigger_queries.slice(triggers.start,triggers.end).map((q, j) => {const idx=triggers.start+j;return (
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
      );})}{triggers.controls}
      <Button
        variant="outline"
        onClick={() => {
          triggers.show(editor.trigger_queries.length);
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
  </div>;
}

export function SkillEvalPanel({
  source, create, navigate,
  selectedSuiteId,
  onSelectSuiteId,
  onHref,
}: {
  create?:boolean;
  navigate?:Navigate;
  source?: SkillEvalSource | 'invalid' | null;
  selectedSuiteId: string;
  onSelectSuiteId: (id: string) => void;
  onHref: (href: string) => void;
}) {
  const queryClient = useQueryClient();
  const scope = workbenchScope(queryClient);
  const [editor, setEditor] = useState<DraftSkillSuite | null>(()=>create ? defaultDraft() : null);
  const [quickAudit, setQuickAudit] = useState<{id:string;revision:number;report:SkillAuditReport} | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [pendingSource, setPendingSource] = useState<(SkillEvalSource & {attach?:boolean}) | 'invalid' | null | undefined>(source);
  const [platformPageSize, setPlatformPageSize] = useState(defaultPageSize);
  const [platformPage, setPlatformPage] = useState(1);
  const [dirty, setDirty] = useState(false);
  const { requestLeave, guard } = useEditorGuard(!!editor && dirty);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => {mounted.current=false;};
  }, []);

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
      if (signal.aborted) return;
      // A released Skill replaces all mutable document fields. Never inherit template attachments.
      setEditor(current=>({
        ...(current??defaultDraft()),
        name: current?.name.trim() ? current.name : snapshot.name,
        description: current?.description || snapshot.description,
        snapshot: {
          skill_id:snapshot.skill_id, published_version:snapshot.published_version,
          content_digest:snapshot.content_digest, name:snapshot.skill_name,
          description:snapshot.skill_description, skill_markdown:snapshot.skill_markdown, files:[],
        },
      }));
      if (pendingSource.attach) setDirty(true);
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
      if(create) navigate?.({mode:'skill-sets'},true);
      else if (source) navigate?.({mode:'skills'},true);
    });
  }

  const suites = useQuery({
    queryKey: ['studio-skill-eval-suites', ...scope],
    queryFn: listSkillEvalSuites,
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
  const suiteList = suites.isSuccess ? suites.data.items : [];
  const activeSuite: SkillEvalSuiteRecord | undefined =
    selectedSuiteId ? suiteList.find((s) => s.id === selectedSuiteId) : suiteList[0];
  const group=(s:SkillEvalSuiteRecord)=>hasSnapshot(s.skill) ? 'published:'+s.skill.skill_id : 'doc:'+s.skill.name;
  const groups=new Map<string,SkillEvalSuiteRecord[]>();
  for(const suite of suiteList){
    const key=group(suite);
    const members=groups.get(key)??[];
    members.push(suite); groups.set(key,members);
  }
  const choices=[...groups.values()];
  const rail=useRows(choices,items=>items.map(s=>s.name+' '+s.skill.name).join(' '),
    choices.findIndex(items=>items.some(s=>s.id===activeSuite?.id)));

  function selectSuite(id: string) {
    setNotice('');
    setError('');
    onSelectSuiteId(id);
    setQuickAudit(null);
  }

  const refresh = async () => {
    await queryClient.invalidateQueries({ queryKey: ['studio-skill-eval-suites', ...scope] });
  };

  const handleLoadTemplate = async () => {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      const res = await instantiateEvalTemplate('skill_trigger_and_uplift');
      if (!mounted.current) return;
      if (res.kind!=='skill' || !res.suite.id) throw new Error('模板回执异常，请核对评测集。');
      const created = res.suite;
      selectSuite(created.id);
      setNotice(`已加载内置 Skill 评测模板「${created.name}」`);
      await refresh();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const openEdit = (suite?: SkillEvalSuiteRecord) => {
    setDirty(false);
    setError('');
    if (!suite) return setEditor(defaultDraft());
    setEditor({
      id: suite.id,
      name: suite.name,
      description: suite.description,
      snapshot: hasSnapshot(suite.skill) ? suite.skill : undefined,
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
    if (!editor.name.trim() || (!editor.snapshot && !editor.skill_name.trim())) {
      setError('请填写评测集名称和 Skill 名称');
      return;
    }
    const cases = editor.benchmark_cases.map(c => ({
      ...c,
      rubrics:c.rubrics.map(v=>v.trim()).filter(Boolean),
      forbidden_patterns:c.forbidden_patterns.map(v=>v.trim()).filter(Boolean),
      expected_files:c.expected_files.map(v=>v.trim()).filter(Boolean),
      expected_assertions: c.expected_assertions.map(value => value.trim()).filter(Boolean),
    }));
    const queries = editor.trigger_queries.filter(q=>q.query.trim());
    if (editor.snapshot && !cases.length && !queries.length) {
      setError('请至少填写一条触发样例或功能用例。');
      return;
    }
    const invalid = cases.findIndex(c=>!c.prompt.trim() || (!c.expected_assertions.length && !c.rubrics.length));
    if (editor.snapshot && invalid>=0) {
      setError('请填写功能用例 '+(invalid+1)+' 的输入和预期结果或流程要求。只测触发时可移除功能用例。');
      return;
    }
    setBusy(true);
    setError('');
    try {
      const saved = await saveSkillEvalSuite(
        {
          name: editor.name.trim(),
          description: editor.description.trim(),
          skill: editor.snapshot ?? {
            skill_id: null,
            name: editor.skill_name.trim(),
            description: editor.skill_description.trim(),
            skill_markdown: editor.skill_markdown,
            files: editor.files ?? [],
          },
          trigger_queries: queries,
          benchmark_cases: cases.filter((c) => c.prompt.trim()),
        },
        editor.id
      );
      if (!mounted.current) return;
      if (!saved.id || (editor.id && editor.id!==saved.id) || !Number.isInteger(saved.revision) ||
          (editor.snapshot && (saved.skill?.skill_id!==editor.snapshot.skill_id ||
            saved.skill.published_version!==editor.snapshot.published_version ||
            saved.skill.content_digest!==editor.snapshot.content_digest))) {
        setError('保存回执与所选版本不匹配，请先核对评测集。');
        return;
      }
      selectSuite(saved.id);
      setDirty(false);
      setEditor(null);
      setNotice(`已保存 Skill 评测集「${saved.name}」v${saved.revision}`);
      await refresh();
      if(mounted.current && (create || source)) navigate?.({mode:'skills',suite:saved.id},true);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleAuditOnly = async () => {
    if (!activeSuite || busy) return;
    setQuickAudit(null);
    setNotice('');
    setBusy(true);
    setError('');
    try {
      const report = await auditSkillEval(activeSuite.skill);
      if (!mounted.current) return;
      setQuickAudit({id:activeSuite.id,revision:activeSuite.revision,report});
      setNotice(`静态体检完成 · 等级 ${report.grade} (${(report.overall_score * 100).toFixed(0)}分)`);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  if (pendingSource) {
    return <><p className="evalc-stage" role="status">正在读取指定的 Skill 快照…</p>{guard}</>;
  }

  const picker = <div className="evalc-published-picker">
    <strong>{editor?'关联已发布 Skill':'从平台导入'}</strong>
    {platformSkills.isError ? (
      <StudioQueryError error={platformSkills.error} busy={platformSkills.isFetching} retry={()=>platformSkills.refetch()}/>
    ) : (
      <Select
        aria-label={editor?'关联已发布 Skill':'从平台 Skills 导入评测'}
        value=""
        disabled={busy || !published.length}
        onValueChange={id=>{
          const item=published.find(skill=>skill.id===id);
          if (!item || editor?.snapshot) return;
          setPendingSource({id,version:item.publishedRevision,attach:!!editor});
        }}
      >
        <option value="">{platformSkills.isPending?'正在读取 Skills…':
          published.length?(editor?'选择发布版本…':'导入已发布 Skill…'):'本页暂无已发布 Skill'}</option>
        {published.map(sk=><option key={sk.id} value={sk.id}>
          {sk.name} · v{sk.publishedRevision}{sk.status==='modified' && '（忽略草稿）'}
        </option>)}
      </Select>
    )}
    {platformSkills.isSuccess && platformSkills.data.total>defaultPageSize &&
      <DirectoryPagination label="导入平台 Skills" page={platformPage}
        total={platformSkills.data.total} pageSize={platformPageSize}
        loading={busy || platformSkills.isFetching} onPage={setPlatformPage}
        onPageSize={size=>{setPlatformPageSize(size);setPlatformPage(1);}}/>}
  </div>;

  if (editor) return <><main className="evalc-workpage evalc-dialog evalc-skill-editor">
          <header><h1>{editor.id ? '编辑 Skill 评测集' : editor.snapshot ? '新建 Skill 功能评测' : '新建 Skill 评测集'}</h1></header>
          {editor.snapshot ? <div className="evalc-note">
            <strong>已发布版本　{editor.snapshot.name} · v{editor.snapshot.published_version}</strong>
            　文档只读。智能体实测可以输入自然语言，单独做脚本评测时请输入 JSON 对象。
          </div> : <>
            {picker}
            <p className="evalc-note">关联后将使用发布版文档替换当前文档和附件，保留触发样例与功能用例。</p>
          </>}
          <SkillFields editor={editor} busy={busy} setEditor={draft=>{setDirty(true);setEditor(draft);}}/>
          {error && <div role="alert" className="evalc-import-error">{error}</div>}
          <footer className="as-inline-actions">
            <Button variant="outline" disabled={busy} onClick={closeEditor}>取消</Button>
            <Button disabled={busy} onClick={() => void handleSave()}>保存 Skill 评测集</Button>
          </footer>
  </main>{guard}</>;
  return (
    <div className="evalc-body">
      <aside className="evalc-panel ev-rail" aria-label="Skill 列表">
        <div className="evalc-row"><h2>Skill <span className="evalc-note">{groups.size}</span></h2><span className="evalc-spacer"/>
          <Button variant="ghost" disabled={busy} onClick={()=>openEdit()}><Plus/>新建</Button></div>
        <label className="ev-search"><Search/><Input aria-label="搜索 Skill" placeholder="搜索 Skill 或评测集"
          value={rail.term} onChange={e=>rail.search(e.target.value)}/></label>
        <div className="evalc-panel__scroll">
          {suites.isPending && <span role="status">读取中…</span>}
          {suites.isSuccess && !rail.items.length && <p className="ev-blank">暂无匹配的 Skill</p>}
          {rail.items.map(items=>{
            const first=items[0];
            const active=!!activeSuite && group(first)===group(activeSuite);
            return <button key={group(first)} className={'evalc-list-row'+(active?' is-selected':'')}
              disabled={busy} onClick={()=>selectSuite(first.id)} aria-pressed={active}>
              <span className="evalc-icon evalc-icon--teal"><FileCode2/></span>
              <span className="evalc-list-row__top"><strong>{first.skill.name}</strong></span>
              <span className="evalc-list-row__meta">{items.length} 个评测集</span>
            </button>;
          })}
        </div>
        {groups.size>defaultPageSize && <DirectoryPagination {...rail.paging} label="Skill"/>}
      </aside>

      <main className="evalc-panel">
        <div className="evalc-stage">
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

          <div className="evalc-runbar">
            <div className="evalc-runbar__title">
              <h2>{activeSuite?.skill.name || 'Skill 评测'}</h2>
              {activeSuite && <span className="evalc-note">
                {hasSnapshot(activeSuite.skill) ? '已发布 · v'+activeSuite.skill.published_version : '文档快照'}
                {' · '+activeSuite.trigger_queries.length+' 条触发样例 · '+activeSuite.benchmark_cases.length+' 个功能用例'}
              </span>}
            </div>
            {activeSuite && <Select aria-label="Skill 评测集" value={activeSuite.id} onValueChange={selectSuite} disabled={busy}>
              {groups.get(group(activeSuite))?.map(s=><option value={s.id} key={s.id}>{s.name} · v{s.revision}</option>)}
            </Select>}
            {activeSuite && <>
              {!hasSnapshot(activeSuite.skill) && <Button variant="default" disabled={busy} onClick={()=>openEdit(activeSuite)}>
                关联已发布 Skill
              </Button>}
              <Button disabled={busy} onClick={()=>openEdit(activeSuite)}>编辑 Skill 与样例</Button>
              <Button disabled={busy} onClick={()=>void handleAuditOnly()}><ShieldAlert/>静态体检</Button>
              {navigate && <Button variant="ghost" onClick={()=>navigate({mode:'skill-sets',suite:activeSuite.id})}>
                {hasSnapshot(activeSuite.skill)?'用例与脚本评测':'查看用例'}</Button>}
            </>}
            <span className="evalc-spacer"/>
            <Button variant="outline" disabled={busy} onClick={()=>void handleLoadTemplate()}><Sparkles/>使用内置模板</Button>
          </div>
          {picker}
          {suites.isError && <StudioQueryError error={suites.error} busy={suites.isFetching} retry={()=>suites.refetch()}/>}
          {suites.isSuccess && !activeSuite && <div className="ev-blank">
            {selectedSuiteId?'当前空间未找到该 Skill 评测集。':'导入已发布 Skill，或从内置模板开始。'}
          </div>}
          {activeSuite && <>
            {quickAudit && quickAudit.id===activeSuite.id && quickAudit.revision===activeSuite.revision &&
              <AuditSummary report={quickAudit.report}/>}
            <SkillLiveEvaluation key={activeSuite.id+':'+activeSuite.revision} suite={activeSuite}/>
            <SkillHistory key={activeSuite.id} suiteId={activeSuite.id} onHref={onHref}/>
          </>}
        </div>
      </main>
    </div>
  );
}
