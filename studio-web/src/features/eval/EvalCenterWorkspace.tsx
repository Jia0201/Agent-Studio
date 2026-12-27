import { useState, useSyncExternalStore } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { Bot, FlaskConical, Pencil, Search } from 'lucide-react';
import { Button, Input, PageLoading, Select, StudioQueryError } from '@/shared/ui';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { formatDate } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { currentFullPath, currentSearchParams, subscribeLocationChange } from '@/router';
import type { EvalSuiteRecord, ExperimentRecord } from '@/features/agents/eval/client';
import { SkillEvalPanel } from './SkillEvalPanel';
import { skillEvalSource } from './skillEvalSource';
import { EvalTemplatesPanel } from './EvalTemplatesPanel';
import { EvaluationActions } from './EvaluationActions';
import { AgentSuiteEditor } from './AgentSuiteEditor';
import { AgentEvaluationRun } from './AgentEvaluationRun';
import { TraceMiningPage } from './TraceMiningPage';
import { SeedWorkflow } from './SeedWorkflow';
import { AgentDatasets } from './AgentDatasets';
import { SkillDatasets } from './SkillDatasets';
import { KnowledgeDatasets } from './KnowledgeDatasets';
import { BatchReport } from './BatchReport';
import { runnerLabel } from './ExperimentReport';
import { useEvaluationDirectory, useEvaluationLocation, useRows, type Application, type Mode } from './useEvaluationDirectory';
import './eval-center.css';
import './workspace.css';

type Props = {
  applicationId?: string;
  onRun?: (id:string,sessionId?:string)=>void;
  onHref:(href:string)=>void;
};

function AgentRail({apps,active,onSelect}:{apps:Application[];active?:Application;onSelect:(id:string)=>void}) {
  const {items,term,search,paging}=useRows(apps,a=>a.name+' '+(a.goal??''),apps.findIndex(a=>a.id===active?.id));
  return <aside className="evalc-panel ev-rail" aria-label="智能体列表">
    <h2>智能体 <span className="evalc-note">{apps.length}</span></h2>
    <label className="ev-search"><Search aria-hidden="true"/><Input placeholder="搜索智能体" aria-label="搜索智能体"
      value={term} onChange={e=>search(e.target.value)}/></label>
    <div className="evalc-panel__scroll" key={paging.page}>
      {items.map(a=><button type="button" key={a.id} aria-pressed={a.id===active?.id} title={a.name}
        className={'evalc-list-row'+(a.id===active?.id?' is-selected':'')} onClick={()=>onSelect(a.id)}>
        <span className="evalc-icon"><Bot/></span>
        <span className="evalc-list-row__top"><strong>{a.name}</strong></span>
        <span className="evalc-list-row__meta">{a.publishedVersion ? '已发布 · v'+a.publishedVersion : '暂无发布版本'}</span>
      </button>)}
      {!items.length && <p className="ev-blank">{term?'未找到匹配的智能体':'暂无智能体'}</p>}
    </div>
    {apps.length>12 && <DirectoryPagination label="智能体" {...paging}/>}
  </aside>;
}

export function EvalCenterWorkspace(props:Props) {
  const scope=workbenchScope(useQueryClient());
  const location=useSyncExternalStore(subscribeLocationChange,currentFullPath,currentFullPath);
  return <EvalCenter key={JSON.stringify([...scope,props.applicationId || location])} {...props}/>;
}

function EvalCenter({applicationId,onHref,onRun}:Props) {
  const client=useQueryClient();
  const scope=workbenchScope(client);
  const {route,navigate}=useEvaluationLocation(applicationId);
  const {mode,action}=route;
  const {applications,apps,app,suites,suiteList,selected,reports,experiments,error,retry}=useEvaluationDirectory(route,applicationId);
  const [skillId,setSkillId]=useState(route.suite ?? '');
  const [target,setTarget]=useState('');
  const [reportId,setReportId]=useState(route.report ?? '');
  const [picked,setPicked]=useState(route.suite ?? '');
  const [agentId,setAgentId]=useState('');
  const current=agentId ? apps.find(a=>a.id===agentId) : app;
  const list=suiteList.filter(s=>s.application_id===current?.id);
  const suite=picked ? list.find(s=>s.id===picked) : list[0];
  const history=reports.filter(r=>r.application_id===current?.id && r.suite_id===suite?.id);
  const report=reportId ? history.find(r=>r.id===reportId) : history.find(r=>r.suite_version_id===suite?.version_id);
  const dataset=mode.endsWith('-sets');
  const tabs:[Mode,string][] = dataset ?
    [['agent-sets','智能体评测集'],['skill-sets','Skill 评测集'],['knowledge-sets','知识库评测集']] :
    [['agents','智能体评测'],['skills','Skill 评测']];
  const appError=!applicationId && applications.isError;
  const loading=(!applicationId && applications.isPending) || suites.isPending;
  const warn=<StudioQueryError error={error} retry={retry}
    busy={suites.isFetching||experiments.isFetching||applications.isFetching}/>;
  function switchTo(page:Mode) {
    const proceed=()=>navigate({mode:page});
    if (window.dispatchEvent(new CustomEvent('studio:before-navigate',{cancelable:true,detail:{proceed}}))) proceed();
  }
  const back=()=>navigate({mode,agent:route.agent,suite:route.suite},true);
  function saved(record:EvalSuiteRecord) {
    if(record.application_id!==app?.id) throw new Error('保存回执与所选智能体不匹配，请核对记录。');
    void client.invalidateQueries({queryKey:['studio-eval-suites',...scope]});
    void client.invalidateQueries({queryKey:['studio-eval-approval',...scope,record.version_id]});
    client.setQueryData<{items:EvalSuiteRecord[]}>(['studio-eval-suites',...scope,record.application_id],
      old=>old ? {items:[record,...old.items.filter(item=>item.id!==record.id)]} : old);
    setPicked(record.id);setReportId('');
    navigate({mode:applicationId || action==='approve' || action==='generate'?'agents':'agent-sets',suite:record.id,agent:record.application_id},true);
  }
  function complete(record:ExperimentRecord) {
    setReportId(record.id);
    client.setQueryData<{items:ExperimentRecord[]}>(['studio-eval-experiments',...scope,applicationId||route.agent||'all'],
      old=>({items:[record,...(old?.items??[]).filter(item=>item.id!==record.id)]}));
    void client.invalidateQueries({queryKey:['studio-eval-experiments',...scope]});
  }
  function author() {
    const editing=action==='edit'||action==='approve';
    if (!applicationId && applications.isPending || editing && suites.isPending) return <PageLoading label="正在读取评测集…"/>;
    if (appError || editing && suites.isError) return warn;
    if (!app || (editing && (!selected || selected.application_id!==app.id)))
      return <div className="ev-blank">评测集或所属智能体不可用。<Button onClick={()=>navigate({mode})}>返回目录</Button></div>;
    if (!editing && !route.agent && apps.length>1) return <div className="ev-start">
      <h2>选择所属智能体</h2><AgentRail apps={apps} onSelect={agent=>navigate({mode,agent,action},true)}/>
      <Button onClick={back}>取消</Button></div>;
    const props={onClose:back,onSaved:saved,applicationId:app.id,applicationName:app.name,suite:editing?selected:undefined};
    if(action==='mine') return <TraceMiningPage app={app} {...props}/>;
    if(action==='new'||action==='edit') return <AgentSuiteEditor {...props}/>;
    return <SeedWorkflow {...props} goal={app.goal}/>;
  }
  const authoring=(mode==='agents'||mode==='agent-sets') && ['edit','approve','new','mine','generate'].includes(action??'');
  const missing=route.suite && !selected && suites.isSuccess;
  return <section className="evalc-shell" aria-label={applicationId?'智能体评测工作台':'评测中心'}>
    {!authoring && !(action==='new' && (mode==='knowledge-sets' || mode==='skills')) && mode!=='templates' && <header className="evalc-header">
      {applicationId ? <div className="evalc-header__title"><FlaskConical/><h1>测试对比</h1></div> :
      <nav className="obs-segmented" role="tablist" aria-label="评测类型切换">
        {tabs.map(([id,label])=><button key={id} role="tab" type="button" aria-selected={id===mode}
          onClick={()=>{if(id!==mode) switchTo(id);}}>{label}</button>)}
      </nav>}
      {!applicationId && !dataset && <Button className="ev-shortcut" variant="ghost"
        onClick={()=>switchTo(mode==='skills'?'skill-sets':'agent-sets')}>全部评测集</Button>}
    </header>}
    {authoring ? author() :
    mode==='skills' ? <SkillEvalPanel navigate={navigate} create={action==='new'} selectedSuiteId={skillId} onSelectSuiteId={setSkillId}
      source={skillEvalSource(currentSearchParams())} onHref={onHref}/> :
    mode==='skill-sets' ? <SkillDatasets navigate={navigate} selected={route.suite}/> :
    mode==='knowledge-sets' ? <KnowledgeDatasets navigate={navigate} route={route}/> :
    mode==='templates' ? <>
      {appError && warn}
      <EvalTemplatesPanel apps={apps} applicationId={target||app?.id} onApp={setTarget}
        onCreated={(kind,id)=>{
          void client.invalidateQueries({queryKey:[kind==='skill'?'studio-skill-eval-suites':'studio-eval-suites',...scope]});
          navigate({mode:kind==='skill'?'skill-sets':'agent-sets',suite:id});
        }}/>
    </> :
    mode==='agent-sets' ? <>
      {error && warn}
      {loading ? <PageLoading label="正在读取目录…"/> : missing ? <p className="ev-blank">当前空间未找到此评测集</p> :
        !suites.isError && <AgentDatasets apps={apps} suites={suiteList} reports={reports} suite={selected}
          navigate={navigate} onHref={onHref}/>}
    </> :
    <div className={'evalc-body evalc-body--agents'+(applicationId?' ev-fixed':'')}>
      <EvaluationActions disabled={!current} onBegin={kind=>navigate({mode:'agents',agent:current?.id,action:kind})}/>
      {!applicationId && <AgentRail apps={apps} active={current} onSelect={id=>{
        if (route.agent || route.suite) navigate({mode:'agents',agent:id},true);
        setAgentId(id);setPicked('');setReportId('');
      }}/>}
      <main className="evalc-panel"><div className="evalc-stage" key={current?.id}>
        {error && warn}
        {loading ? <PageLoading label="正在读取目录…"/> : !current ?
          !error && <div className="ev-blank">请先创建智能体，或选择可用的智能体。</div> :
        <>
          <div className="ev-agent-head"><h1>{current.name}</h1>
            {current.goal && <p>{current.goal}</p>}
          </div>
          {suite ? <>
            <AgentEvaluationRun key={suite.version_id} suite={suite} suites={list} applicationName={current.name}
              onPick={id=>{setPicked(id);setReportId('');}} onComplete={complete}
              onConfirm={()=>navigate({mode:'agents',action:'approve',agent:current.id,suite:suite.id})}/>
            <div className="evalc-row ev-history">
              <h2>评测记录</h2>
              {!!history.length && <Select aria-label="评测记录" value={report?.id??''} onValueChange={setReportId}>
                {!report && <option value="">当前版本暂无记录</option>}
                {history.map(r=><option key={r.id} value={r.id}>{r.suite_version_id===suite.version_id?'':'历史版本 · '}
                  {formatDate(r.created_at)} · {runnerLabel(r.runner)} · {r.name}</option>)}
              </Select>}
              <span className="evalc-spacer"/>
              <Button size="sm" variant="ghost" onClick={()=>navigate({mode:'agent-sets',suite:suite.id})}>查看评测集</Button>
              <Button size="sm" variant="ghost" onClick={()=>navigate({mode:'agents',agent:current.id,suite:suite.id,action:'edit'})}><Pencil/>编辑用例</Button>
            </div>
            {report ? <BatchReport key={report.id} report={report} suite={suite} onHref={onHref} onRun={onRun}/> :
              experiments.isSuccess && <p className="ev-blank">当前版本暂无评测记录</p>}
          </> : !suites.isError && <div className="ev-blank">
            <h2>{missing?'当前空间未找到此评测集':'这个智能体还没有评测集'}</h2>
            <p>从上方生成种子问题、手动新建，或选择已有 Trace。</p>
          </div>}
        </>}
      </div></main>
    </div>}
  </section>;
}
