import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, Plus } from 'lucide-react';
import { Button, PageLoading, Select, StudioQueryError } from '@/shared/ui';
import { formatDate } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { listSkillEvalRuns, listSkillEvalSuites, type SkillEvalSuiteRecord, type SkillEvalRunRecord } from '@/features/agents/eval/client';
import { EvaluationTable } from './EvaluationTable';
import { useChecks } from './ResourceChecks';
import type { Navigate } from './useEvaluationDirectory';

export function SkillDatasets({navigate,selected}:{navigate:Navigate;selected?:string}) {
  const scope=workbenchScope(useQueryClient());
  const suites=useQuery({queryKey:['studio-skill-eval-suites',...scope],queryFn:listSkillEvalSuites,retry:false});
  const runs=useQuery({queryKey:['studio-skill-eval-runs',...scope],queryFn:()=>listSkillEvalRuns(),retry:false});
  const list=suites.data?.items??[];
  const suite=list.find(s=>s.id===selected);
  const history=(s:SkillEvalSuiteRecord)=>(runs.data?.items??[]).filter(r=>r.suite_id===s.id && r.suite_revision===s.revision);
  const open=(s:SkillEvalSuiteRecord)=>navigate({mode:'skill-sets',suite:s.id});
  if(suites.isError||runs.isError) return <StudioQueryError error={suites.error??runs.error}
    retry={()=>Promise.all([suites.refetch(),runs.refetch()])} busy={suites.isFetching||runs.isFetching}/>;
  if(suites.isPending||runs.isPending) return <PageLoading label="正在读取 Skill 评测集…"/>;
  if(selected) return suite ? <SkillSheet key={suite.id+':'+suite.revision} suite={suite} history={history(suite)} navigate={navigate}/> :
    <div className="ev-blank">评测集不可用。<Button onClick={()=>navigate({mode:'skill-sets'})}>返回列表</Button></div>;
  return <EvaluationTable label="Skill 评测集" rows={list} identify={s=>s.id} match={s=>s.name+' '+s.skill.name}
    tools={<><span className="evalc-spacer"/><Button variant="default" onClick={()=>navigate({mode:'skills',action:'new'})}><Plus/>新建 Skill 评测集</Button></>}
    fields={[
      ['评测集名称',s=><button className="ev-link" onClick={()=>open(s)}>{s.name}</button>],
      ['Skill',s=>s.skill.name+(s.skill.published_version?' · v'+s.skill.published_version:' · 文档快照')],
      ['触发样例',s=>s.trigger_queries.length],['功能用例',s=>s.benchmark_cases.length],
      ['离线评分',s=>history(s)[0] ? Math.round(history(s)[0].overall_score*100)+' 分' : null],['更新时间',s=>formatDate(s.updated_at)],
      ['操作',s=><div className="evalc-row"><Button size="sm" onClick={()=>open(s)}>查看内容</Button>
        <Button size="sm" onClick={()=>navigate({mode:'skills',suite:s.id})}>去评测</Button></div>],
    ]}/>;
}

function SkillSheet({suite,history,navigate}:{suite:SkillEvalSuiteRecord;history:SkillEvalRunRecord[];navigate:Navigate}) {
  const [view,setView]=useState(suite.benchmark_cases.length?'tasks':'triggers');
  const [selected,setSelected]=useState('');
  const report=history.find(r=>r.id===selected)??history[0];
  const bench=new Map(report?.benchmark?.cases.map(c=>[c.case_id,c]));
  const predictions=new Map(report?.triggers?.items.map(t=>[t.query_id,t]));
  const pinned=!!(suite.skill.published_version && suite.skill.content_digest);
  const {controls,results}=useChecks('skill',suite,suite.benchmark_cases.length,pinned);
  const tools=<>
    <Select value={view} onValueChange={setView} aria-label="用例类型"><option value="tasks">功能与脚本 ({suite.benchmark_cases.length})</option>
      <option value="triggers">触发样例 ({suite.trigger_queries.length})</option></Select>
    {report && <Select value={report.id} onValueChange={setSelected} aria-label="离线记录">
      {history.map(r=><option key={r.id} value={r.id}>离线 · {formatDate(r.created_at)}</option>)}</Select>}
    {view==='tasks' && controls}
  </>;
  return <div className="ev-sheet">
    <div className="evalc-row"><Button variant="ghost" onClick={()=>navigate({mode:'skill-sets'})}><ArrowLeft/>Skill 评测集</Button>
      <h2>{suite.name}</h2><span>{suite.skill.name}{pinned?' · v'+suite.skill.published_version:' · 文档快照'}</span>
      <span className="evalc-spacer"/><Button onClick={()=>navigate({mode:'skills',suite:suite.id})}>编辑与离线评测</Button></div>
    {view==='tasks' && pinned && <p className="evalc-note">脚本评测使用已批准且内容匹配的沙箱脚本。输入须为 JSON 对象，按输出关键词判定，流程与文件要求需人工复核。</p>}
    {view==='triggers'?<EvaluationTable key="trigger" label="触发样例" tools={tools} rows={suite.trigger_queries} identify={q=>q.id} match={q=>q.query} fields={[
      ['原始 Query',q=>q.query],['触发预期',q=>q.should_trigger?'应触发':'不应触发'],
      ['离线预测',q=>predictions.has(q.id)?predictions.get(q.id)?.predicted_trigger?'触发':'未触发':null],
      ['依据',q=>predictions.get(q.id)?.rationale],['备注',q=>q.note],
    ]}/>:<EvaluationTable key="tasks" label="功能用例" tools={tools} rows={suite.benchmark_cases} identify={c=>c.id} match={c=>c.prompt+' '+c.name} fields={[
      ['任务输入',c=><><strong>{c.name}</strong><p>{c.prompt}</p></>],['流程要求',c=>c.rubrics.join('\n')],
      ['预期效果',c=>[...c.expected_assertions,...c.expected_files.map(v=>'文件 '+v),...c.forbidden_patterns.map(v=>'禁止 '+v)].join('\n')],
      ['脚本结果',c=>{const r=results.get(c.id);return r && <><b>{r.passed?'通过':r.needs_review?'待复核':'未通过'}</b><p>{r.output}</p><small>{r.operation_id}</small></>; }],
      ['离线模拟',c=>bench.get(c.id)?.with_skill_output],['离线对照',c=>bench.get(c.id)?.without_skill_output],
    ]}/>}
  </div>;
}
