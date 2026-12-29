import { useQueries, useQueryClient } from '@tanstack/react-query';
import type { SkillEvalSuiteRecord } from '@/features/agents/eval/client';
import { evalFetch, serviceId, workbenchScope } from '@/shared/api/workbenchServices';
import { StudioQueryError } from '@/shared/ui';
import { EvaluationRows } from './EvaluationTable';
import type { Evidence, SkillReport, SkillResult } from './ResourceChecks';
import { useRows } from './useEvaluationDirectory';

const activation={loaded:'已触发',absent:'未触发',failed:'调用失败',unknown:'证据不足'};
const verdict:Record<string,string>={good_case:'Good Case',bad_case:'Bad Case',review_required:'待复核',not_meaningful:'无评测意义'};

function attempts(row:SkillResult|undefined,side:'candidate'|'baseline') {
  if(!row?.attempts?.[0]?.[side]) return null;
  return row.attempts.map((a,index)=>{
    const evidence=a[side];
    if(!evidence) return null;
    const judge=evidence.judge;
    return <div key={evidence.run_id}>
      <strong>{row.attempts.length>1?'第 '+(index+1)+' 轮 · ':''}
        {evidence.needs_review?'待复核':evidence.passed?'通过':'未通过'} · {activation[evidence.activation]}</strong>
      <p>{evidence.output}</p>
      {judge && <p>{verdict[judge.label]} · {Math.round(judge.score*100)} 分 · {evidence.assertions_passed?'断言通过':'断言未通过'}</p>}
      <details><summary>{evidence.latency_ms} ms{evidence.tokens!=null?' · '+evidence.tokens+' tokens':''} · 执行依据</summary>
        {judge && <p>{judge.explanation}</p>}
        <small>执行 {evidence.run_id}</small>
        {judge && <p><small>机评 {judge.run_id}</small></p>}
      </details>
    </div>;
  });
}

function percent(value?:number) {
  return value==null?'样本不足':(value*100).toFixed(1)+'%';
}

function SkillMetrics({summary}:{summary:SkillReport['summary']}) {
  const {triggers,baseline_cases,baseline_passed_cases,paired_cases,pass_rate_delta}=summary;
  return <>
    {triggers && <details>
      <summary>触发 F1 {percent(triggers.f1)}</summary>
      <p>精确率 {percent(triggers.precision)} · 召回率 {percent(triggers.recall)}</p>
      <p>共 {triggers.attempts} 次触发测试，排除 {triggers.unknown} 次证据不足的记录。</p>
    </details>}
    {baseline_cases>0 && <details>
      <summary>功能通过率差 {pass_rate_delta==null?'样本不足':
        (pass_rate_delta>0?'+':'')+(pass_rate_delta*100).toFixed(1)+' 个百分点'}</summary>
      <p>基线功能通过 {baseline_passed_cases} / {baseline_cases}</p>
      <p>仅比较双方均有明确结论的 {paired_cases??0} 条功能用例，以挂载版本减去基线版本。</p>
    </details>}
  </>;
}

type CaseRow={id:string;type:SkillResult['type'];input:string;expected:string;index:number};
function cases(suite:SkillEvalSuiteRecord):CaseRow[] {
  const triggers=suite.trigger_queries.map((r,index):CaseRow=>({id:r.id,index,type:'trigger',
    input:r.query,expected:r.should_trigger?'应触发':'不应触发'}));
  const tasks=suite.benchmark_cases.map((r,i):CaseRow=>({id:r.id,index:i+triggers.length,type:'benchmark',input:r.prompt,
    expected:[...(r.expected_assertions??[]),...(r.rubrics??[]),...(r.expected_files??[]).map(f=>'核对文件 '+f),
      ...(r.forbidden_patterns??[]).map(f=>'禁止 '+f)].join('\n')}));
  return [...triggers,...tasks];
}

export function SkillLiveTable({suite,report,scripts}:{
  suite:SkillEvalSuiteRecord;report?:SkillReport;scripts?:Map<string,Evidence>;
}) {
  const scope=workbenchScope(useQueryClient());
  const directory=useRows(cases(suite),row=>row.input+' '+row.expected);
  const parts=useQueries({queries:(report?.parts??[]).filter(p=>
    directory.items.some(row=>row.index>=p.offset && row.index<p.offset+p.count)
  ).map(p=>({
    queryKey:['studio-eval-skill-part',...scope,report?.id,p.id],retry:false,
    queryFn:async()=>{
      const batch=await evalFetch<SkillReport>('/v1/experiments/'+serviceId(p.id));
      if(batch.id!==p.id || batch.runner!=='skill_agent' || batch.suite_id!==suite.id || batch.revision!==suite.revision ||
        batch.application_id!==report?.application_id || batch.candidate_version_id!==report?.candidate_version_id ||
        batch.baseline_version_id!==report?.baseline_version_id || batch.skill_id!==suite.skill.skill_id ||
        batch.published_version!==suite.skill.published_version || batch.results?.length!==p.count)
        throw new Error('实测记录与当前发布版本不匹配。');
      return batch;
    },
  }))});
  const failed=parts.find(p=>p.isError);
  const results=report?.parts?.length?parts.flatMap(p=>p.data?.results??[]):report?.results??[];
  const index=new Map(results.map(row=>[row.type+'/'+row.case_id,row]));
  const key=(row:CaseRow)=>row.type+'/'+row.id;
  const fields:[string,(row:CaseRow)=>React.ReactNode][]=[
    ['类型',row=>row.type==='trigger'?'触发':'功能'],
    ['原始问题',row=>row.input],['预期效果与流程',row=>row.expected],
    ['智能体实测',row=>attempts(index.get(key(row)),'candidate')],
  ];
  if(report?.baseline_version_id) fields.push(['基线实测',row=>attempts(index.get(key(row)),'baseline')]);
  if(scripts) fields.push(['沙箱脚本结果',row=>{
    const item=row.type==='benchmark'?scripts.get(row.id):undefined;
    return item && <><strong>{item.needs_review?'待复核':item.passed?'通过':'未通过'}</strong>
      <p>{item.output}</p><small>{item.operation_id}</small></>;
  }]);
  return <>
    {report && <div className="evalc-row ev-history">
      <span>实测记录</span><strong>通过 {report.summary.candidate_passed_cases} / {report.summary.total_cases}</strong>
      <span>待复核 {report.summary.review_cases}</span>
      <SkillMetrics summary={report.summary}/>
      <details><summary>运行配置</summary><p>智能体 {report.application_id} · 版本 {report.candidate_version_id}</p>
        {report.baseline_version_id && <p>基线 {report.baseline_version_id}</p>}
        {report.judge_deployment_id && <p>机评模型部署 {report.judge_deployment_id}</p>}
        <p>Skill v{report.published_version} · {report.trials} 轮{report.judge_deployment_id && ' · 机评阈值 '+report.threshold}</p>
      </details>
    </div>}
    {failed && <StudioQueryError error={failed.error} retry={()=>failed.refetch()} busy={failed.isFetching}/>}
    {parts.some(p=>p.isPending) && <p role="status">正在读取本页实测结果…</p>}
    <EvaluationRows label="Skill 用例" directory={directory} identify={key} fields={fields}/>
  </>;
}
