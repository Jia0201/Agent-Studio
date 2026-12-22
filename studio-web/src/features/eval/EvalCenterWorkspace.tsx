import { useState, useSyncExternalStore } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Activity, Download, FlaskConical, Plus, RefreshCw, Sparkles, Upload } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Select } from '@/shared/ui';
import { api, errorText, formatDate } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { currentFullPath, currentSearchParams, subscribeLocationChange } from '@/router';
import {
  evalSuiteExportUrl, importEvalSuite, listEvalExperiments, listEvalSuites, mineEvalSuiteFromTraces,
  type EvalSuiteRecord, type ExperimentRecord,
} from '@/features/agents/eval/client';
import { fetchOtelTraces } from '@/features/records/observability/client';
import { SkillEvalPanel } from './SkillEvalPanel';
import { skillEvalSource } from './skillEvalSource';
import { EvalTemplatesPanel } from './EvalTemplatesPanel';
import { AgentSuiteEditor } from './AgentSuiteEditor';
import { ExperimentReport, runnerLabel } from './ExperimentReport';
import { AgentEvaluationRun } from './AgentEvaluationRun';
import { SeedWorkflow } from './SeedWorkflow';
import './eval-center.css';

type Props = {
  applicationId?: string;
  onRun?: (id: string, sessionId?: string) => void;
  onHref: (href: string) => void;
};
type Application = { id: string; name: string };
type Authoring = 'new' | 'generate' | 'import' | 'mine';
type Action = { mode: Authoring | 'edit' | 'approve'; app: Application; suite?: EvalSuiteRecord };
type Mode = 'agents' | 'skills' | 'templates';

async function applicationList(signal: AbortSignal) {
  const items: Application[] = [];
  const cursors = new Set<string>();
  let cursor = '';
  do {
    const response: {items: Application[]; nextCursor?: string} = await api(
      '/agent-applications' + (cursor ? '?cursor=' + encodeURIComponent(cursor) : ''), { signal },
    );
    items.push(...(Array.isArray(response) ? response : response.items));
    cursor = response.nextCursor ?? '';
    if (cursor && cursors.has(cursor)) throw new Error('智能体列表分页异常。');
    cursors.add(cursor);
  } while (cursor);
  return items;
}

export function EvalCenterWorkspace(props: Props) {
  const scope = workbenchScope(useQueryClient());
  const location = useSyncExternalStore(subscribeLocationChange, currentFullPath, currentFullPath);
  return <EvalCenter key={JSON.stringify([...scope, props.applicationId || location])} {...props}/>;
}

function EvalCenter({ applicationId, onHref, onRun }: Props) {
  const client = useQueryClient();
  const scope = workbenchScope(client);
  const params = applicationId ? new URLSearchParams() : currentSearchParams();
  const [skillSource, setSkillSource] = useState(() => skillEvalSource(params));
  const [mode, setMode] = useState<Mode>(params.get('mode') === 'skills' ? 'skills' :
    params.get('mode') === 'templates' ? 'templates' : 'agents');
  const [filter, setFilter] = useState(applicationId ?? '');
  const [rail, setRail] = useState<'suites' | 'experiments'>('suites');
  const [suiteId, setSuiteId] = useState(params.get('suite') ?? '');
  const [skillSuiteId, setSkillSuiteId] = useState('');
  const [experimentId, setExperimentId] = useState('');
  const [action, setAction] = useState<Action | null>(null);
  const [pendingMode, setPendingMode] = useState<Authoring | null>(null);
  const [notice, setNotice] = useState('');

  const applications = useQuery({
    queryKey: ['eval-center-applications', ...scope],
    queryFn: ({signal}) => applicationList(signal),
    enabled: !applicationId && mode !== 'skills',
    retry: false,
  });
  const apps = applicationId ? [{id:applicationId,name:'当前智能体'}] : applications.data ?? [];
  const selectedApp = apps.find(a => a.id === filter) ?? (!filter && apps.length === 1 ? apps[0] : undefined);
  const suites = useQuery({
    queryKey: ['studio-eval-suites', ...scope, filter || 'all'],
    queryFn: () => listEvalSuites(filter || undefined), enabled: mode === 'agents', retry: false,
  });
  const experiments = useQuery({
    queryKey: ['studio-eval-experiments', ...scope, filter || 'all'],
    queryFn: () => listEvalExperiments(filter || undefined), enabled: mode === 'agents', retry: false,
  });
  const suiteList = (suites.data?.items ?? []).filter(s => !filter || s.application_id === filter);
  const expList = (experiments.data?.items ?? []).filter(e => !filter || e.application_id === filter);
  const directory = rail === 'suites' ? suites : experiments;
  const loadError = suites.error ?? experiments.error;
  const selected = experimentId ? expList.find(e => e.id === experimentId) : undefined;
  const activeSuite = suiteId ? suiteList.find(s => s.id === suiteId) : suiteList[0];
  const owner = apps.find(a => a.id === activeSuite?.application_id);
  // Past versions can only be viewed through an explicit history selection.
  const activeExperiment = selected && selected.suite_id === suiteId ? selected :
    activeSuite && expList.find(e => e.suite_id === activeSuite.id && e.suite_version_id === activeSuite.version_id);
  const historical = !!activeExperiment && activeExperiment.suite_version_id !== activeSuite?.version_id;

  function selectSuite(id: string) {
    setSuiteId(id);
    setExperimentId('');
    setNotice('');
    setRail('suites');
  }

  function selectExperiment(exp: ExperimentRecord) {
    setSuiteId(exp.suite_id);
    setExperimentId(exp.id);
    setNotice('');
  }

  function refresh() {
    const keys = mode === 'skills' ? ['studio-skill-eval-suites', 'studio-skill-eval-runs', 'skill-eval-platform-skills'] :
      mode === 'templates' ? ['studio-eval-templates','studio-eval-graders','eval-center-applications'] :
        ['studio-eval-suites','studio-eval-experiments','studio-eval-reviews','studio-eval-approval','studio-eval-versions','eval-center-applications'];
    for (const key of keys) void client.invalidateQueries({queryKey: [key, ...scope]});
    if (mode === 'agents') void client.invalidateQueries({queryKey:['model-default',scope[1],scope[0]]});
  }

  function begin(kind: Authoring) {
    if (selectedApp) setAction({mode:kind, app:selectedApp});
    else setPendingMode(kind);
  }

  function saved(suite: EvalSuiteRecord) {
    setAction(null);
    selectSuite(suite.id);
    setNotice('已保存「' + suite.name + '」v' + suite.revision);
    void client.invalidateQueries({queryKey:['studio-eval-suites',...scope]});
    void client.invalidateQueries({queryKey:['studio-eval-approval',...scope,suite.version_id]});
  }

  function completed(exp: ExperimentRecord) {
    selectExperiment(exp);
    setNotice(exp.status === 'completed' ? '评测已完成。' : exp.status === 'failed' ? '评测执行失败。' : '评测正在运行。');
    client.setQueryData<{items:ExperimentRecord[]}>(['studio-eval-experiments', ...scope, filter || 'all'],
      prior => ({items:[exp, ...(prior?.items ?? []).filter(e => e.id !== exp.id)]}));
    void client.invalidateQueries({queryKey:['studio-eval-experiments',...scope]});
  }

  const canCreate = !!apps.length && (!filter || !!selectedApp);
  return <section className="evalc-shell" aria-label={applicationId ? '智能体评测工作台' : '评测中心'}>
    <header className="evalc-header">
      <div className="evalc-header__title"><FlaskConical aria-hidden="true"/><h1>{applicationId ? '测试对比' : '评测中心'}</h1></div>
      {!applicationId && <nav className="obs-segmented" role="tablist" aria-label="评测类型切换">
        {([['agents','智能体评测'],['skills','Skills 评测'],['templates','模板与评分器']] as const).map(([id,label]) =>
          <button key={id} type="button" role="tab" aria-selected={mode === id} onClick={() => {
            if (id !== 'skills') setSkillSource(null);
            setNotice('');
            setMode(id);
          }}>{label}</button>)}
      </nav>}
      <span className="evalc-spacer"/>
      {!applicationId && mode !== 'skills' &&
        <Select aria-label="按智能体筛选" value={filter} onValueChange={v => {setFilter(v); selectSuite('');}}>
          <option value="">全部智能体</option>
          {apps.map(app => <option key={app.id} value={app.id}>{app.name}</option>)}
        </Select>}
      <Button variant="ghost" className="evalc-observation" aria-label="观测中心" onClick={() => onHref('/observability')}><Activity/><span>观测中心</span></Button>
      <Button size="icon" variant="ghost" aria-label="刷新评测中心" onClick={refresh}><RefreshCw/></Button>
    </header>
    {!applicationId && mode !== 'skills' && applications.isError &&
      <p className="obs-alert-card obs-alert-card--critical" role="alert">智能体列表读取失败，请刷新后重试。</p>}
    {mode === 'skills' ?
      <SkillEvalPanel source={skillSource} selectedSuiteId={skillSuiteId} onSelectSuiteId={setSkillSuiteId} onHref={onHref}/> :
    mode === 'templates' ?
      <EvalTemplatesPanel applicationId={selectedApp?.id} onCreated={(kind,id,name) => {
        if (kind === 'skill') {
          setSkillSuiteId(id);
          setMode('skills');
          void client.invalidateQueries({queryKey:['studio-skill-eval-suites',...scope]});
        } else {
          selectSuite(id);
          setMode('agents');
          void client.invalidateQueries({queryKey:['studio-eval-suites',...scope]});
        }
        setNotice('已通过模板创建「' + name + '」');
      }}/> :
    <div className="evalc-body">
      <aside className="evalc-panel" aria-label="评测集与历史实验">
        <div className="evalc-panel__head">
          <nav className="obs-segmented" role="tablist" aria-label="评测目录切换">
            <button type="button" role="tab" aria-selected={rail === 'suites'} onClick={() => setRail('suites')}>
              评测集 ({suites.data ? suiteList.length : '—'})
            </button>
            <button type="button" role="tab" aria-selected={rail === 'experiments'} onClick={() => setRail('experiments')}>
              实验 ({experiments.data ? expList.length : '—'})
            </button>
          </nav>
        </div>
        <div className="evalc-panel__scroll">
          {!directory.data ?
            <p className="obs-empty-state" role="status">{directory.isError ? '目录读取失败，请刷新重试。' : '正在读取目录…'}</p> :
          rail === 'suites' ? suiteList.length ? suiteList.map(s =>
            <button key={s.id} type="button" className={'evalc-list-row' + (activeSuite?.id === s.id ? ' is-selected' : '')}
              onClick={() => selectSuite(s.id)}>
              <div className="evalc-list-row__top"><strong>{s.name}</strong><span className="obs-pill">v{s.revision}</span></div>
              <div className="evalc-list-row__meta"><span>{s.cases.length} 条用例</span>
                <span>{apps.find(a => a.id === s.application_id)?.name ?? '所属智能体不可用'}</span>
              </div>
            </button>) : <p className="obs-empty-state">暂无评测集</p> :
          expList.length ? expList.map(exp =>
            <button key={exp.id} type="button" className={'evalc-list-row' + (activeExperiment?.id === exp.id ? ' is-selected' : '')}
              onClick={() => selectExperiment(exp)}>
              <div className="evalc-list-row__top"><strong>{exp.name}</strong>
                <span className="obs-pill">{Math.round(exp.summary.candidate_pass_rate * 100)}%</span>
              </div>
              <div className="evalc-list-row__meta"><span>{runnerLabel(exp.runner)}</span><span>{formatDate(exp.created_at)}</span></div>
            </button>) : <p className="obs-empty-state">尚未执行评测实验</p>}
        </div>
      </aside>
      <main className="evalc-panel">
        <div className="evalc-stage">
          <div className="evalc-row evalc-author">
            <Button variant="default" disabled={!canCreate} onClick={() => begin('generate')}><Sparkles/>生成评测集</Button>
            <Button disabled={!canCreate} onClick={() => begin('new')}><Plus/>新建评测集</Button>
            <Button disabled={!canCreate} onClick={() => begin('import')}><Upload/>导入 YAML/ADK</Button>
            <Button disabled={!canCreate} onClick={() => begin('mine')}>从 Trace 挖掘</Button>
          </div>
          {!canCreate && applications.isSuccess && <p className="obs-alert-card">请先创建智能体，或选择一个可用的智能体。</p>}
          {loadError && <p className="obs-alert-card obs-alert-card--critical" role="alert">{errorText(loadError)}</p>}
          {notice && <p className="obs-alert-card obs-alert-card--ok" role="status">{notice}</p>}
          {activeSuite && !historical && <>
            <div className="evalc-row evalc-suite-title">
              <div className="evalc-row"><h2>{activeSuite.name}</h2><span className="evalc-note">v{activeSuite.revision} · {activeSuite.cases.length} 条用例</span></div>
              <span className="evalc-spacer"/>
              <a className="btn" href={evalSuiteExportUrl(activeSuite.id)} download={activeSuite.name + '.yaml'}><Download/>导出 YAML</a>
              <Button onClick={() => setAction({mode:'edit',app:owner ?? {id:activeSuite.application_id,name:'当前评测集'},suite:activeSuite})}>编辑用例</Button>
            </div>
            <AgentEvaluationRun key={activeSuite.version_id} suite={activeSuite} applicationName={owner?.name}
              onComplete={completed} onConfirm={() => owner && setAction({mode:'approve',app:owner,suite:activeSuite})}/>
          </>}
          {historical && activeSuite && <div><Button onClick={() => selectSuite(activeSuite.id)}>返回当前版本 v{activeSuite.revision}</Button></div>}
          {activeExperiment ?
            <ExperimentReport key={activeExperiment.id} experiment={activeExperiment} suite={activeSuite} onHref={onHref} onRun={onRun}/> :
          suites.isSuccess && experiments.isSuccess && !loadError ? activeSuite ?
            <section className="evalc-preview">
              <h2>用例预览</h2>
              {!activeSuite.cases.length && <p className="evalc-note">请添加用例后再运行。</p>}
              {activeSuite.cases.map(c => <details key={c.id}>
                <summary>{c.name}</summary>
                <p>用户输入　{c.input}</p><p>参考回复　{c.expected_text || '未填写'}</p>
                {!!c.rubrics.length && <p>机评标准　{c.rubrics.join('、')}</p>}
              </details>)}
            </section> :
            <div className="obs-empty-state">
              <FlaskConical aria-hidden="true"/>
              <h2>{suiteId ? '当前空间未找到此评测集' : '创建第一套评测数据'}</h2>
              <p>上传需求或接口文档生成种子集，核对扩写后的用例与评分标准，再选择已发布版本运行机评。</p>
            </div> : !loadError && <p className="obs-empty-state" role="status">正在读取评测数据…</p>}
        </div>
      </main>
    </div>}
    <Dialog open={!!pendingMode} onOpenChange={open => !open && setPendingMode(null)}>
      <DialogContent className="evalc-dialog evalc-confirm">
        <DialogTitle>选择所属智能体</DialogTitle>
        <DialogDescription>新评测集将绑定该智能体，运行时可选择它的已发布版本。</DialogDescription>
        <Select aria-label="所属智能体" value="" onValueChange={v => {
          const app = apps.find(a => a.id === v);
          if (pendingMode && app) { setAction({mode:pendingMode,app}); setPendingMode(null); }
        }}><option value="" disabled>请选择智能体</option>
          {apps.map(a => <option key={a.id} value={a.id}>{a.name}</option>)}
        </Select>
        <footer><Button onClick={() => setPendingMode(null)}>取消</Button></footer>
      </DialogContent>
    </Dialog>
    {action && (action.mode === 'approve' || action.mode === 'generate' ?
      <SeedWorkflow applicationId={action.app.id} applicationName={action.app.name} suite={action.suite}
        onClose={() => setAction(null)} onSaved={saved}/> :
      action.mode === 'edit' || action.mode === 'new' ?
      <AgentSuiteEditor applicationId={action.app.id} applicationName={action.app.name} suite={action.suite}
        onClose={() => setAction(null)} onSaved={saved}/> :
      <ImportSuite app={action.app} mine={action.mode === 'mine'} onClose={() => setAction(null)} onSaved={saved}/>)}
  </section>;
}

function ImportSuite({ app, mine, onSaved, onClose }: {
  app: Application; mine: boolean; onSaved: (suite:EvalSuiteRecord) => void; onClose: () => void;
}) {
  type Format = 'promptfoo_yaml' | 'adk_evalset' | 'studio_json';
  const [format, setFormat] = useState<Format>('promptfoo_yaml');
  const [content, setContent] = useState('');
  const [name, setName] = useState('Trace 回归评测集');
  const [picked, setPicked] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const traces = useQuery({
    queryKey: ['eval-center-mine-traces', ...workbenchScope(useQueryClient())],
    queryFn: () => fetchOtelTraces({}), enabled: mine, retry: false,
  });
  async function submit() {
    if (busy) return;
    if (mine ? !picked.length || !name.trim() : !content.trim()) return setError('请填写完整的导入内容。');
    setBusy(true);
    setError('');
    try {
      onSaved(mine ? await mineEvalSuiteFromTraces({ application_id:app.id, suite_name:name.trim(), trace_ids:picked }) :
        await importEvalSuite({ application_id:app.id, format, content }));
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }
  return <Dialog open onOpenChange={open => !open && !busy && onClose()}>
    <DialogContent className="evalc-dialog">
      <DialogTitle>{mine ? '从 Trace 挖掘回归评测集' : '导入评测集'}</DialogTitle>
      <DialogDescription>将为「{app.name}」创建一套待确认的评测数据。</DialogDescription>
      {mine ? <>
        <label>评测集名称<input value={name} maxLength={120} onChange={e => setName(e.target.value)}/></label>
        <div className="evalc-trace-pick-list">
          {traces.isPending ? '正在读取链路…' : traces.isError ? errorText(traces.error) :
            !traces.data.items.length ? '当前空间暂无可用链路。' : traces.data.items.map(t =>
              <label key={t.trace_id} className="evalc-trace-pick-row">
                <input type="checkbox" checked={picked.includes(t.trace_id)} onChange={e => setPicked(e.target.checked ?
                  [...picked,t.trace_id] : picked.filter(id => id !== t.trace_id))}/>
                <span>{t.agent_name || t.root_span_name} · {t.input_preview || t.trace_id}</span>
              </label>)}
        </div>
      </> : <>
        <Select aria-label="导入格式" value={format} onValueChange={v => setFormat(v as Format)}>
          <option value="promptfoo_yaml">Promptfoo YAML</option><option value="adk_evalset">Google ADK Evalset JSON</option>
          <option value="studio_json">Agent Studio JSON</option>
        </Select>
        <label>文件内容<textarea rows={8} value={content} onChange={e => setContent(e.target.value)}/></label>
      </>}
      {error && <p role="alert">{error}</p>}
      <footer><Button disabled={busy} onClick={onClose}>取消</Button>
        <Button variant="default" disabled={busy || (mine && !picked.length)} onClick={() => void submit()}>
          {mine ? '生成回归集 (' + picked.length + ')' : '确认导入'}
        </Button></footer>
    </DialogContent>
  </Dialog>;
}
