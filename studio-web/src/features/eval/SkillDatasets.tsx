import { SkillLiveTable } from './SkillLiveTable';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, Plus } from 'lucide-react';
import { Button, PageLoading, StudioQueryError } from '@/shared/ui';
import { formatDate } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { listSkillEvalSuites, type SkillEvalSuiteRecord } from '@/features/agents/eval/client';
import { EvaluationTable } from './EvaluationTable';
import { useChecks } from './ResourceChecks';
import type { Navigate } from './useEvaluationDirectory';

export function SkillDatasets({navigate,selected}:{navigate:Navigate;selected?:string}) {
  const scope=workbenchScope(useQueryClient());
  const suites=useQuery({queryKey:['studio-skill-eval-suites',...scope],queryFn:listSkillEvalSuites,retry:false});
  const list=suites.data?.items??[];
  const suite=list.find(s=>s.id===selected);
  const open=(s:SkillEvalSuiteRecord)=>navigate({mode:'skill-sets',suite:s.id});
  if(suites.isError) return <StudioQueryError error={suites.error}
    retry={()=>suites.refetch()} busy={suites.isFetching}/>;
  if(suites.isPending) return <PageLoading label="正在读取 Skill 评测集…"/>;
  if(selected) return suite ? <SkillSheet key={suite.id+':'+suite.revision} suite={suite} navigate={navigate}/> :
    <div className="ev-blank">评测集不可用。<Button onClick={()=>navigate({mode:'skill-sets'})}>返回列表</Button></div>;
  return <EvaluationTable label="Skill 评测集" rows={list} identify={s=>s.id} match={s=>s.name+' '+s.skill.name}
    tools={<><span className="evalc-spacer"/><Button variant="default" onClick={()=>navigate({mode:'skills',action:'new'})}><Plus/>新建 Skill 评测集</Button></>}
    fields={[
      ['评测集名称',s=><button className="ev-link" onClick={()=>open(s)}>{s.name}</button>],
      ['Skill',s=>s.skill.name+(s.skill.published_version?' · v'+s.skill.published_version:' · 文档快照')],
      ['触发样例',s=>s.trigger_queries.length],['功能用例',s=>s.benchmark_cases.length],
      ['更新时间',s=>formatDate(s.updated_at)],
      ['操作',s=><div className="evalc-row"><Button size="sm" onClick={()=>open(s)}>查看内容</Button>
        <Button size="sm" onClick={()=>navigate({mode:'skills',suite:s.id})}>去评测</Button></div>],
    ]}/>;
}

function SkillSheet({suite,navigate}:{suite:SkillEvalSuiteRecord;navigate:Navigate}) {
  const pin=suite.skill;
  const pinned=!!(pin.skill_id && pin.published_version && pin.content_digest);
  const hasTasks=pinned && suite.benchmark_cases.length>0;
  const canCheckScript=hasTasks && suite.benchmark_cases.every(row=>{
    if(!row.expected_assertions?.some(term=>term.trim())) return false;
    try {
      const input=JSON.parse(row.prompt);
      return input!==null && typeof input==='object' && !Array.isArray(input);
    } catch { return false; }
  });
  const script=useChecks('skill',suite,suite.benchmark_cases.length,canCheckScript);
  const live=useChecks('skill_agent',suite,0,pinned,{
    skillId:pin.skill_id??'',version:pin.published_version??'',readOnly:true,confirmation:'',
  });
  return <div className="ev-sheet">
    <div className="evalc-row"><Button variant="ghost" onClick={()=>navigate({mode:'skill-sets'})}><ArrowLeft/>Skill 评测集</Button>
      <h2>{suite.name}</h2><span>{pin.name}{pinned?' · v'+pin.published_version:' · 文档快照'}</span>
      <span className="evalc-spacer"/><Button onClick={()=>navigate({mode:'skills',suite:suite.id})}>
        {pinned?'去评测':'编辑并关联 Skill'}</Button></div>
    {live.controls}
    {hasTasks && !canCheckScript && <p className="evalc-note">此评测集可通过智能体实测。单独运行沙箱脚本需为每条功能用例填写 JSON 对象和预期输出关键词。</p>}
    {script.controls && <>
      <p className="evalc-note">脚本检查使用已批准的沙箱脚本。功能用例须填写 JSON 对象和预期输出关键词，文件与流程要求需人工复核。</p>
      {script.controls}
    </>}
    <SkillLiveTable suite={suite} report={live.liveReport} scripts={script.controls?script.results:undefined}/>
  </div>;
}
