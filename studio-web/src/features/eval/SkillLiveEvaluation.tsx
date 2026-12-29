import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { SkillEvalSuiteRecord } from '@/features/agents/eval/client';
import { type Actor } from '@/shared/api/client';
import { chatModelLabel, modelDefaultQuery } from '@/shared/api/modelDefault';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { Input, Select, StudioQueryError } from '@/shared/ui';
import { getVersions } from './AgentEvaluationRun';
import { applicationList } from './useEvaluationDirectory';
import { useChecks } from './ResourceChecks';
import { SkillLiveTable } from './SkillLiveTable';

type Props = {suite:SkillEvalSuiteRecord};
export function SkillLiveEvaluation({suite}:Props) {
  const pin=suite.skill;
  if(!pin.skill_id || !pin.published_version || !pin.content_digest) {
    return <p className="evalc-note">此评测集只有文档快照。编辑用例并关联已发布的 Skill 后即可实测。</p>;
  }
  if(!suite.trigger_queries.length && !suite.benchmark_cases.length) {
    return <p className="evalc-note">请先添加触发样例或功能用例。</p>;
  }
  return <SkillRun suite={suite}/>;
}

function SkillRun({suite}:Props) {
  const client=useQueryClient();
  const scope=workbenchScope(client);
  const [appId,setAppId]=useState('');
  const [chosen,setChosen]=useState('');
  const [baseline,setBaseline]=useState('');
  const [judgeId,setJudgeId]=useState('');
  const [trials,setTrials]=useState(1);
  const [threshold,setThreshold]=useState('0.7');
  const pin=suite.skill;
  const tasks=suite.benchmark_cases.length;
  const triggers=suite.trigger_queries.length;
  const agents=useQuery({queryKey:['eval-center-applications',...scope],
    queryFn:({signal})=>applicationList(signal),retry:false});
  const apps=agents.data?.filter(a=>a.publishedVersion)??[];
  const app=apps.find(a=>a.id===appId)??(!appId && apps.length===1 ? apps[0] : undefined);
  const versions=useQuery({queryKey:['studio-eval-versions',...scope,app?.id],
    queryFn:({signal})=>getVersions(app!.id,signal),enabled:!!app,retry:false});
  const releases=versions.data??[];
  const candidates=releases.filter(v=>v.definition?.members?.some(m=>m.skills?.some(s=>
    s.id===pin.skill_id && String(s.revision)===pin.published_version)));
  const baselines=releases.filter(v=>v.definition?.members?.length &&
    !v.definition.members.some(m=>m.skills?.some(s=>s.id===pin.skill_id)));
  const candidate=chosen?candidates.find(v=>v.id===chosen):candidates[0];
  const comparison=baselines.find(v=>v.id===baseline);
  const preference=modelDefaultQuery(client.getQueryData<Actor>(['actor']));
  const models=useQuery({...preference,enabled:tasks>0 && preference.enabled!==false});
  const judges=(models.data?.models??[]).filter((m:{id:string;runtimes?:string[]})=>/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(m.id) && (!m.runtimes||m.runtimes.includes('agentscope')));
  const defaultJudge=judges.find(m=>m.id===models.data?.deploymentId)??judges[0];
  const judge=judgeId?judges.find(m=>m.id===judgeId):defaultJudge;
  const score=Number(threshold);
  const valid=!!threshold.trim() && Number.isFinite(score) && score>=0 && score<=1;
  const failure=[agents,versions,...(tasks?[models]:[])].find(q=>q.isError);
  const grades=tasks*trials*(comparison?2:1);
  const count=triggers*trials+grades;
  const settings=app && candidate && !failure && (!baseline || comparison) && (!tasks || (judge && valid)) ? {
    application_id:app.id,candidate_version_id:candidate.id,trials,threshold:score,
    ...(comparison && {baseline_version_id:comparison.id}),...(tasks ? {judge_deployment_id:judge!.id}:{}),
  } : undefined;
  const {locked,controls,liveReport}=useChecks('skill_agent',suite,count,true,{
    settings,skillId:pin.skill_id!,version:pin.published_version!,
    confirmation:(app?.name??'')+' · v'+candidate?.version+(comparison?' 对照 v'+comparison.version:'')+
      ' · 智能体 '+count+' 次 · 机评 '+grades+' 次',
  });
  const missing=app && versions.isSuccess && !candidates.length;
  return <>
    <section className="evalc-config" aria-label="Skill 实测配置">
      <div className="evalc-config__fields">
        <div className="evalc-field">被测智能体
          <Select aria-label="被测智能体" value={app?.id??''} disabled={locked||!apps.length}
            onValueChange={id=>{setAppId(id);setChosen('');setBaseline('');}}>
            <option value="">{agents.isPending?'正在读取…':apps.length?'选择已发布的智能体':'暂无已发布智能体'}</option>
            {apps.map(a=><option key={a.id} value={a.id}>{a.name}</option>)}
          </Select>
        </div>
        <div className="evalc-field">挂载版本
          <Select aria-label="挂载版本" value={candidate?.id??''} disabled={locked||!candidates.length} onValueChange={setChosen}>
            {!candidate && <option value="">{missing?'没有匹配版本':'选择发布版本'}</option>}
            {candidates.map(v=><option key={v.id} value={v.id}>v{v.version} · 含 Skill v{pin.published_version}</option>)}
          </Select>
        </div>
        {tasks>0 && <div className="evalc-field">基线版本
          <Select aria-label="基线版本" value={comparison?.id??''} disabled={locked||!baselines.length} onValueChange={setBaseline}>
            <option value="">不对比基线</option>
            {baselines.map(v=><option key={v.id} value={v.id}>v{v.version} · 无此 Skill</option>)}
          </Select>
        </div>}
        <div className="evalc-field">独立重复次数
          <Select aria-label="独立重复次数" disabled={locked} value={String(trials)} onValueChange={v=>setTrials(Number(v))}>
            {[1,2,3,4,5].map(n=><option key={n} value={String(n)}>{n} 轮</option>)}
          </Select>
        </div>
        {tasks>0 && <>
          <div className="evalc-field">评测助手模型
            <Select aria-label="评测助手模型" value={judge?.id??''} disabled={locked||!judges.length} onValueChange={setJudgeId}>
              {!judge && <option value="">{models.isPending?'正在读取…':'暂无可用模型'}</option>}
              {judges.map(m=><option key={m.id} value={m.id}>{chatModelLabel(m.name,m.model)}</option>)}
            </Select>
          </div>
          <label className="evalc-field">机评通过阈值
            <Input type="number" aria-label="机评通过阈值" min={0} max={1} step={0.05} disabled={locked}
              value={threshold} onChange={e=>setThreshold(e.target.value)}/>
          </label>
        </>}
      </div>
      {failure && <StudioQueryError error={failure.error} busy={failure.isFetching} retry={()=>failure.refetch()}/>}
      {missing && <p role="alert">所选智能体尚未挂载 {pin.name} v{pin.published_version}，请选择其他智能体或先发布对应版本。</p>}
      {!valid && <p role="alert">阈值应在 0 到 1 之间。</p>}
      {baseline && <p className="evalc-note">基线只运行功能用例。移除目标 Skill 后，两版的运行配置须一致。</p>}
      <div className="evalc-row"><span className="evalc-note">{triggers} 条触发样例 · {tasks} 条功能用例</span>
        <span className="evalc-spacer"/>{controls}</div>
    </section>
    {locked && liveReport && <p className="evalc-note">本次评测尚未完成，下方显示上次选择的实测记录。</p>}
    <SkillLiveTable suite={suite} report={liveReport}/>
  </>;
}
