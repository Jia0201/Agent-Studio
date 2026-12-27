import { useState } from 'react';
import { ArrowLeft, Pencil, Play, Plus, Sparkles } from 'lucide-react';
import { Button, Select, StudioQueryError } from '@/shared/ui';
import { formatDate } from '@/shared/api/client';
import type { EvalCaseItem, EvalSuiteRecord, ExperimentRecord, TrialResultItem } from '@/features/agents/eval/client';
import { useVisibleParts } from './BatchReport';
import { EvaluationTable, EvaluationRows } from './EvaluationTable';
import { runnerLabel } from './ExperimentReport';
import { useRows, type Application, type Navigate } from './useEvaluationDirectory';

export function AgentDatasets({apps,suites,reports,suite,navigate,onHref}:{
  apps:Application[];suites:EvalSuiteRecord[];reports:ExperimentRecord[];suite?:EvalSuiteRecord;
  navigate:Navigate;onHref:(href:string)=>void;
}) {
  const [filter,setFilter] = useState('');
  const [status,setStatus] = useState('all');
  const owner = (row:EvalSuiteRecord)=>apps.find(a=>a.id===row.application_id)?.name ?? '所属智能体不可用';
  const history = (row:EvalSuiteRecord)=>reports.filter(e=>e.suite_id===row.id && e.application_id===row.application_id &&
    e.suite_version_id===row.version_id);
  const rows = suites.filter(row=>(!filter || row.application_id===filter) &&
    (status==='all'||(status==='done')===!!history(row).length));
  const open = (row:EvalSuiteRecord)=>navigate({mode:'agent-sets',suite:row.id});
  if (suite) return <CaseSheet key={suite.version_id} suite={suite} reports={history(suite)}
    owner={owner(suite)} navigate={navigate} onHref={onHref}/>;
  return <EvaluationTable label="智能体评测集" rows={rows} identify={s=>s.id} match={s=>s.name+' '+owner(s)}
    tools={<>
      <Select aria-label="所属智能体" value={filter} onValueChange={setFilter}>
        <option value="">全部智能体</option>{apps.map(a=><option key={a.id} value={a.id}>{a.name}</option>)}
      </Select>
      <Select aria-label="评测状态" value={status} onValueChange={setStatus}>
        <option value="all">全部状态</option><option value="done">有评测记录</option><option value="todo">暂无记录</option>
      </Select>
      <span className="evalc-spacer"/>
      <Button disabled={!apps.length} onClick={()=>navigate({mode:'agent-sets',agent:filter,action:'new'})}><Plus/>新建评测集</Button>
      <Button variant="default" disabled={!apps.length} onClick={()=>navigate({mode:'agent-sets',agent:filter,action:'generate'})}><Sparkles/>生成评测集</Button>
    </>}
    fields={[
      ['评测集名称',s=><button className="ev-link" onClick={()=>open(s)}>{s.name}</button>],
      ['所属智能体',owner],['版本',s=>'v'+s.revision],['种子问题',s=>String(s.evaluation_plan?.seeds.length ?? 0)],
      ['用例数',s=>String(s.cases.length)],['最近结果',s=>{const r=history(s)[0];return r ?
        runnerLabel(r.runner)+' · '+Math.round(100*r.summary.candidate_pass_rate)+'%' : '暂无记录';}],
      ['更新时间',s=>formatDate(s.updated_at)],['操作',s=><div className="evalc-row">
        <Button size="sm" onClick={()=>open(s)}>查看内容</Button>
        <Button size="sm" onClick={()=>navigate({mode:'agents',agent:s.application_id,suite:s.id})}>去评测</Button></div>],
    ]}/>;
}

function expectations(c:EvalCaseItem) {
  const items = [
    ...(c.expected_trajectory ?? []).map(t=>t.name+(t.args_subset ? ' '+JSON.stringify(t.args_subset) : '')),
    c.must_call?.length ? '必调 '+c.must_call.join('、') : '',
    c.must_not_call?.length ? '禁调 '+c.must_not_call.join('、') : '',
    Object.keys(c.expected_outcome ?? {}).length ? JSON.stringify(c.expected_outcome) : '',
  ];
  return items.filter(Boolean).join('\n') || '未指定';
}

function CaseSheet({suite,reports,owner,navigate,onHref}:{suite:EvalSuiteRecord;reports:ExperimentRecord[];
  owner:string;navigate:Navigate;onHref:(href:string)=>void}) {
  const [seeds,setSeeds] = useState(false);
  const [selected,setSelected] = useState('');
  const report = reports.find(r=>r.id===selected) ?? reports[0];
  const seedIds = new Set(suite.evaluation_plan?.seeds.map(s=>s.id));
  const directory = useRows(seeds?suite.cases.filter(c=>seedIds.has(c.id)):suite.cases,
    c=>[c.input,c.name,c.expected_text,...(c.context_queries ?? [])].join(' '));
  const visible = new Set(directory.items.map(c=>c.id));
  const parts = useVisibleParts(report,suite,visible);
  const failure = parts.find(part=>part.isError);
  const trials = report?.parts?.length ? parts.flatMap(part=>part.data?.trial_results ?? []) : report?.trial_results ?? [];
  const results = new Map<string,TrialResultItem[]>();
  for(const row of trials) {
    if(!visible.has(row.case_id)) continue;
    const list = results.get(row.case_id) ?? [];
    list.push(row); results.set(row.case_id,list);
  }
  function actual(c:EvalCaseItem,side:string) {
    const items=results.get(c.id)?.filter(t=>t.version_label===side);
    return items?.length ? items.map(t=>
      <div key={t.trial_index}><strong>第 {t.trial_index+1} 轮 · {t.passed?'通过':'未通过'}</strong>
        <p>{t.transcript.output_text}</p>
        {t.transcript.tool_calls?.map((call,i)=><small key={i}>{call.name} · {call.status} </small>)}</div>) : null;
  }
  const destination = {suite:suite.id,agent:suite.application_id};
  return <div className="ev-sheet">
    <div className="evalc-row">
      <Button variant="ghost" onClick={()=>navigate({mode:'agent-sets'})}><ArrowLeft/>全部评测集</Button>
      <h2>{suite.name}</h2><span className="obs-pill">v{suite.revision}</span><span className="evalc-note">{owner}</span>
      <span className="evalc-spacer"/>
      <Button onClick={()=>navigate({...destination,mode:'agent-sets',action:'edit'})}><Pencil/>编辑用例</Button>
      <Button onClick={()=>navigate({...destination,mode:'agent-sets',action:'approve'})}>检查并确认</Button>
      <Button variant="default" onClick={()=>navigate({...destination,mode:'agents',report:report?.id})}>
        <Play/>{report?'运行与复核':'去评测'}</Button>
    </div>
    {suite.evaluation_plan && <details><summary>场景与机评标准 · 通过阈值 {Math.round(suite.evaluation_plan.threshold*100)}%</summary>
      <p>{suite.evaluation_plan.scenario}</p><p>{suite.evaluation_plan.criteria}</p></details>}
    {failure && <StudioQueryError error={failure.error} busy={failure.isFetching} retry={()=>failure.refetch()}/>}
    {parts.some(part=>part.isPending) && <p role="status">正在读取本页评测结果…</p>}
    <EvaluationRows label="用例" directory={directory} identify={c=>c.id}
      tools={<>
        <Select value={seeds?'seed':'all'} aria-label="用例类型" onValueChange={v=>{setSeeds(v==='seed');directory.paging.onPage(1);}}>
          <option value="all">全部用例 ({suite.cases.length})</option><option value="seed">种子问题 ({seedIds.size})</option>
        </Select>
        {report && <Select value={report.id} aria-label="评测记录" onValueChange={setSelected}>
          {reports.map(r=><option key={r.id} value={r.id}>{formatDate(r.created_at)} · {runnerLabel(r.runner)}</option>)}
        </Select>}
      </>}
      fields={[
        ['原始 Query',c=><>{seedIds.has(c.id) && <span className="obs-pill">种子</span>}
          {c.context_queries?.map((q,i)=><p key={i}>第 {i+1} 轮 · {q}</p>)}<strong>{c.input}</strong></>],
        ['预期结果',c=>[c.expected_text,...(c.rubrics??[])].filter(Boolean).join('\n')],
        ['预期工具调用与结果',expectations],
        ['最终结果',c=>actual(c,'candidate')],['基线对照',c=>actual(c,'baseline')],
        ['用例来源',c=>c.source_trace_id ? <button className="ev-link" onClick={()=>onHref('/observability?trace='+encodeURIComponent(c.source_trace_id!))}>Trace · {c.source_trace_id}</button> :
          c.tags?.includes('manual')?'手动录入':c.tags?.find(t=>t.startsWith('generation:')) ?
          <details><summary>{c.tags.includes('generated-seed')?'种子生成':'扩写'}</summary>{c.tags.find(t=>t.startsWith('generation:'))?.slice(11)}</details> : '未记录'],
        ['执行来源',c=>results.get(c.id)?.map(t=><p key={t.version_label+t.trial_index}>{runnerLabel(report?.runner)} · {t.transcript.run_id || t.transcript.trace_id || t.version_label}</p>)],
      ]}/>
  </div>;
}
