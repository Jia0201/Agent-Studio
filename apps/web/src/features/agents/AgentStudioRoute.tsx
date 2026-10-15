import { useEffect, useRef, useState } from 'react';
import { ArrowLeft, Link2, PanelLeftOpen, Plus, RefreshCw, Save } from 'lucide-react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Dialog, DialogContent, DialogTitle, DialogDescription } from '../../../../../packages/ui';
import { api, errorText, type Deployment } from '../../api';
import { clientUuid } from '../../uuid';
import { agentHref, readStudioLocation, commitStudioLocation, STUDIO_LOCATION_CHANGE, type StudioPageId } from '../../routes';
import type { AgentApplicationDetail, AgentApplicationList as ApplicationListResponse } from '../../../../../packages/contracts/agent/applications';
import { AgentStudioFeature } from './AgentStudioFeature';
import { AgentApplicationCreate, type AgentCreateValue } from './ApplicationCreate';
import { AgentApplicationList } from './ApplicationList';
import { AgentOrchestrationWorkspace } from './OrchestrationWorkspace';
import { AgentConversationWorkspace } from './ConversationWorkspace';
import { AgentIconPicker } from './AgentIconPicker';
import { ConfigurationJson } from './ConfigurationJson';
import { MemberConfiguration } from './MemberConfiguration';
import { AgentSupportingWorkspace } from './SupportingWorkspace';
import { AgentDataState, AgentSkeleton } from './AgentState';
import { AgentStatusBadge } from './AgentState';
import { useAgentDebug } from './useAgentDebug';
import { ExecutionEvidence, RunPicker, eventLabels } from './ExecutionEvidence';
import { ReleaseWorkspace } from './ReleaseWorkspace';
import { TestWorkspace } from './TestWorkspace';
import type { AgentRunView } from '../../../../../packages/contracts/agent/executions';
import { patchAgentDraftSchema } from '../../../../../packages/contracts/agent/applications';
import { RuntimeResources } from './RuntimeResources';
import type { AgentView, AgentDraftDefinition, FeatureAction } from './types';

const emptyCreateValue:AgentCreateValue={name:'',goal:'',kind:'single',templateKey:'single'};
type Props={sidebarOpen:boolean;openSidebar:()=>void;view?:AgentView;navigationPage?:StudioPageId;onBackToModule?:()=>void;onViewChange?:(view:AgentView,params?:URLSearchParams,owner?:StudioPageId)=>void;workspaceName?:string;environment?:string;onApplicationChange?:(name:string,id:string)=>void;registerNavigation?:(navigate:((view:AgentView)=>void)|null)=>void};
const applicationViews=['orchestration','member','conversation','mobile-preview','trace','context','tests','releases'];

export function AgentStudioRoute({sidebarOpen,openSidebar,view:controlledView,navigationPage,onBackToModule,onViewChange,workspaceName,environment,onApplicationChange,registerNavigation}:Props) {
  const [localView,setLocalView]=useState<AgentView>('applications');const view=controlledView??localView;
  const [pendingNavigation,setPendingNavigation]=useState<AgentView|null>(null);
  const [pendingApplication,setPendingApplication]=useState<string|null>(null);
  const navigate=(next:AgentView)=>{if(dirty&&['applications','create','external'].includes(next)){setPendingNavigation(next);return;}performNavigation(next);};
  const performNavigation=(next:AgentView,options?:{applicationId?:string;params?:URLSearchParams;owner?:StudioPageId})=>{
    const current=readStudioLocation(window.location.hash);
    const id=options?.applicationId??applicationId;
    const params=options?.params??new URLSearchParams(applicationViews.includes(next)&&current.route==='agent'?window.location.hash.split('?')[1]??'':'');
    if(applicationViews.includes(next)&&id)params.set('application',id);
    if(['orchestration','member','tests','releases'].includes(next))for(const key of ['deployment','session','run'])params.delete(key);
    const owner=options?.owner??current.navigationPage;
    setLocalView(next);setActionError('');
    if(onViewChange)onViewChange(next,params,owner);else commitStudioLocation(agentHref(next,params,owner));
  };
  useEffect(()=>{registerNavigation?.(navigate);return()=>registerNavigation?.(null);});
  const client=useQueryClient();
  const [query,setQuery]=useState(''),[applicationId,setApplicationId]=useState<string|null>(()=>typeof window==='undefined'?null:new URLSearchParams(window.location.hash.split('?')[1]??'').get('application')),[selectedKey,setSelectedKey]=useState<string>();
  const [createValue,setCreateValue]=useState<AgentCreateValue>(emptyCreateValue),[errors,setErrors]=useState<Partial<Record<keyof AgentCreateValue,string>>>({});
  const [actionError,setActionError]=useState(''),[saving,setSaving]=useState(false),[draft,setDraft]=useState<AgentDraftDefinition|null>(null),[savedDraft,setSavedDraft]=useState<AgentDraftDefinition|null>(null),[revision,setRevision]=useState(0),[conversationDraft,setConversationDraft]=useState('');
  const [applicationName,setApplicationName]=useState('');
  const createKey=useRef(clientUuid());const createRequest=useRef('');
  const applications=useQuery({queryKey:['agent-applications'],queryFn:async()=>{const items:ApplicationListResponse['items']=[];let cursor:string|null=null;do {const result:ApplicationListResponse=await api(`/agent-applications?limit=100${cursor?`&cursor=${encodeURIComponent(cursor)}`:''}`);items.push(...result.items);cursor=result.nextCursor;} while(cursor);return items;},retry:false});
  const detail=useQuery({queryKey:['agent-application',applicationId],queryFn:()=>api<AgentApplicationDetail>(`/agent-applications/${applicationId}`),enabled:!!applicationId,retry:false,refetchOnWindowFocus:false});
  const deployments=useQuery({queryKey:['deployments'],queryFn:()=>api<Deployment[]>('/deployments'),enabled:!!applicationId});
  const dirty=JSON.stringify(draft)!==JSON.stringify(savedDraft)||(draft?.kind==='multi'&&applicationName!==(detail.data?.application.name??''));
  const deploymentId=new URLSearchParams(typeof window==='undefined'?'':window.location.hash.split('?')[1]??'').get('deployment');
  const debug=useAgentDebug(applicationId,revision,deploymentId);
  const debugDisabledReason=deploymentId?undefined:dirty?'请先保存当前配置，再发送新的运行。':!savedDraft?.members.every(member=>member.deploymentId)?'请先为每个成员选择模型并保存配置。':undefined;
  const dirtyRef=useRef(dirty);dirtyRef.current=dirty;
  useEffect(()=>{
    const synchronizeApplication=()=>{
      if(readStudioLocation(window.location.hash).route!=='agent')return;
      const params=new URLSearchParams(window.location.hash.split('?')[1]??'');
      const incoming=params.get('application');
      if(!incoming||incoming===applicationId)return;
      if(dirty){setPendingApplication(incoming);setPendingNavigation(readStudioLocation(window.location.hash).agentView as AgentView);const previous=new URLSearchParams();if(applicationId)previous.set('application',applicationId);commitStudioLocation(agentHref(view,previous,navigationPage),true);return;}
      const cached=client.getQueryData<AgentApplicationDetail>(['agent-application',incoming]);
      setApplicationId(incoming);setApplicationName(cached?.application.name??'');setDraft(cached?.draft.definition??null);setSavedDraft(cached?.draft.definition??null);setRevision(cached?.draft.revision??0);setSelectedKey(cached?.draft.definition.members[0]?.key);if(cached)onApplicationChange?.(cached.application.name,cached.application.id);
    };
    window.addEventListener('hashchange',synchronizeApplication);
    window.addEventListener(STUDIO_LOCATION_CHANGE,synchronizeApplication);
    synchronizeApplication();
    return()=>{window.removeEventListener('hashchange',synchronizeApplication);window.removeEventListener(STUDIO_LOCATION_CHANGE,synchronizeApplication);};
  },[applicationId,client,dirty,onApplicationChange,view,navigationPage]);
  useEffect(()=>{if(detail.data){if(!dirtyRef.current){setApplicationName(detail.data.application.name);setDraft(detail.data.draft.definition);setSavedDraft(detail.data.draft.definition);setRevision(detail.data.draft.revision);}setSelectedKey(current=>current??detail.data.draft.definition.members[0]?.key);onApplicationChange?.(detail.data.application.name,detail.data.application.id);}},[detail.data,onApplicationChange]);
  useEffect(()=>{if(!dirty)return;const prevent=(event:BeforeUnloadEvent)=>{event.preventDefault();};window.addEventListener('beforeunload',prevent);return()=>window.removeEventListener('beforeunload',prevent);},[dirty]);
  const openApplication=(id:string,discard=false)=>{if(dirty&&!discard){setPendingApplication(id);return;}const cached=client.getQueryData<AgentApplicationDetail>(['agent-application',id]);setApplicationId(id);setApplicationName(cached?.application.name??'');setDraft(cached?.draft.definition??null);setSavedDraft(cached?.draft.definition??null);setRevision(cached?.draft.revision??0);setSelectedKey(cached?.draft.definition.members[0]?.key);if(cached)onApplicationChange?.(cached.application.name,cached.application.id);performNavigation('orchestration',{applicationId:id,params:new URLSearchParams(),owner:'P04'});};
  const submitCreate=async()=>{const nextErrors:Partial<Record<keyof AgentCreateValue,string>>={};if(!createValue.name.trim())nextErrors.name='请填写应用名称';if(!createValue.goal.trim())nextErrors.goal='请填写业务目标';setErrors(nextErrors);if(Object.keys(nextErrors).length||saving)return;const body=JSON.stringify({...createValue,templateKey:createValue.kind==='single'?'single':createValue.templateKey==='single'?'supervisor':createValue.templateKey??'supervisor'});if(createRequest.current&&createRequest.current!==body)createKey.current=clientUuid();createRequest.current=body;setSaving(true);setActionError('');try{const result=await api<AgentApplicationDetail>('/agent-applications',{method:'POST',headers:{'Idempotency-Key':createKey.current},body});client.setQueryData(['agent-application',result.application.id],result);await client.invalidateQueries({queryKey:['agent-applications']});setCreateValue(emptyCreateValue);createKey.current=clientUuid();createRequest.current='';openApplication(result.application.id);}catch(error){setActionError(errorText(error));}finally{setSaving(false);}};
  const saveDraft=async(continueToRelease=true):Promise<number|null>=>{
    if(!draft||!applicationId||saving)return null;
    const validation=patchAgentDraftSchema.safeParse({definition:draft,...(draft.kind==='multi'?{applicationName}:{})});
    if(!validation.success){
      const issue=validation.error.issues[0];
      setActionError(`配置无效：${issue.path.join('.')} · ${issue.message}`);
      if(issue.path[0]==='definition'&&issue.path[1]==='members'&&typeof issue.path[2]==='number')setSelectedKey(draft.members[issue.path[2]]?.key);
      return null;
    }
    setSaving(true);setActionError('');
    try{
      const result=await api<AgentApplicationDetail>(`/agent-applications/${applicationId}/draft`,{method:'PATCH',headers:{'If-Match':String(revision)},body:JSON.stringify(validation.data)});
      setApplicationName(result.application.name);setDraft(result.draft.definition);setSavedDraft(result.draft.definition);setRevision(result.draft.revision);dirtyRef.current=false;
      client.setQueryData(['agent-application',applicationId],result);
      onApplicationChange?.(result.application.name,result.application.id);
      await client.invalidateQueries({queryKey:['agent-applications']});
      if(continueToRelease)performNavigation('releases');
      return result.draft.revision;
    }catch(error){setActionError(errorText(error));return null;}finally{setSaving(false);}
  };
  const changeDraft=(next:AgentDraftDefinition)=>{
    if(draft?.kind==='single'&&next.kind==='multi')setApplicationName('');
    setDraft(next);
  };
  const members=draft?.members.map(member=>({...member,modelLabel:deployments.data?.find(model=>model.id===member.deploymentId)?.name,skillCount:member.skillVersionIds.length,mcpCount:member.mcpConnectionIds.length,validation:member.deploymentId?'unknown' as const:'invalid' as const}))??[];
  const actions:FeatureAction[]=[];
  if(!sidebarOpen)actions.push({label:'打开侧边栏',onClick:openSidebar,icon:<PanelLeftOpen/>});
  if(view==='applications')actions.push({label:'接入外部 Agent',onClick:()=>navigate('external'),icon:<Link2/>},{label:'创建应用',onClick:()=>navigate('create'),kind:'primary',icon:<Plus/>});
  else if(view==='create'||view==='external')actions.push({label:'返回应用',onClick:()=>navigate('applications'),icon:<ArrowLeft/>});
  else if(draft&&['orchestration','member'].includes(view))actions.push({label:saving?'保存中…':'保存并继续',onClick:()=>void saveDraft(),disabled:saving,kind:'primary',icon:<Save/>});
  const inside=['orchestration','member','conversation','mobile-preview','trace','context','tests','releases'].includes(view);
  const nameField=draft?.kind==='multi'?<div className="as-application-name"><AgentIconPicker label="应用图标" value={draft.icon} onChange={icon=>changeDraft({...draft,icon})}/><div className="as-field"><label htmlFor="agent-application-name">应用名称</label><input id="agent-application-name" value={applicationName} required maxLength={80} placeholder="为多智能体应用取一个名称" aria-describedby="application-name-hint" onChange={event=>setApplicationName(event.target.value)}/><small id="application-name-hint" className="as-muted">多智能体应用独立命名，不随成员名称改变。</small></div></div>:null;
  let content:React.ReactNode;
  if(view==='applications')content=<AgentApplicationList state={applications.isPending?'loading':applications.isError?'error':'ready'} applications={applications.data??[]} query={query} onQueryChange={setQuery} onCreate={()=>navigate('create')} onOpen={openApplication} onRetry={()=>void applications.refetch()} error={applications.error?errorText(applications.error):undefined}/>;
  else if(view==='create')content=<AgentApplicationCreate value={createValue} errors={errors} submitting={saving} workspaceName={workspaceName} onChange={setCreateValue} onSubmit={()=>void submitCreate()} onCancel={()=>navigate('applications')} onExternal={()=>navigate('external')}/>;
  else if(inside&&!applicationId)content=<AgentDataState state="empty" title="先选择一个应用" description="编排、调试与运行记录都属于具体应用。" action={{label:'选择应用',onClick:()=>navigate('applications')}}/>;
  else if(inside&&detail.isPending)content=<AgentSkeleton rows={4}/>;
  else if(inside&&detail.isError)content=<AgentDataState state="error" title="应用加载失败" description={errorText(detail.error)} action={{label:'重新加载',onClick:()=>void detail.refetch(),icon:<RefreshCw/>}}/>;
  else if(view==='orchestration'&&draft)content=<div className="as-editor-page">{nameField}<AgentOrchestrationWorkspace templateKey={draft.templateKey} state="ready" members={members} selectedMemberKey={selectedKey} onSelectMember={setSelectedKey} draftStatus={dirty?'未保存 · 等待发布':detail.data?.application.status==='published'?'已发布':'已保存 · 等待发布'} onConfigureMember={()=>navigate('member')} onTrace={()=>navigate('trace')}/></div>;
  else if(view==='member'&&draft)content=<MemberConfiguration definition={draft} publicationStatus={detail.data?.application.status} applicationNameField={nameField} selectedKey={selectedKey} deployments={deployments.data??[]} deploymentsError={deployments.error?errorText(deployments.error):undefined} deploymentsLoading={deployments.isPending} reloadDeployments={()=>void deployments.refetch()} onSelect={setSelectedKey} onChange={changeDraft} onSave={()=>void saveDraft()} saving={saving} dirty={dirty} onResources={navigate}/>;
  else if(view==='conversation'||view==='mobile-preview')content=<div className="as-debug-layout"><AgentConversationWorkspace state={debug.loading?'loading':debug.loadError?'error':debug.messages.length?'ready':'empty'} messages={debug.messages} run={debug.run} sessionId={debug.sessionId??'发送后创建'} mode={view==='mobile-preview'?'mobile':'web'} draft={conversationDraft} disabled={Boolean(debugDisabledReason)||debug.submissionUnknown||debug.sessionBusy||debug.loading||Boolean(debug.loadError)} disabledReason={debugDisabledReason??debug.continuationNotice} submitting={debug.submitting} cancelPending={debug.cancelPending} connectionNotice={debug.reconnecting?'事件连接已断开，正在重新读取持久状态；运行不会因此停止。':undefined} error={debug.loadError?errorText(debug.loadError):debug.error} onModeChange={mode=>navigate(mode==='mobile'?'mobile-preview':'conversation')} onDraftChange={setConversationDraft} onSend={()=>{void debug.send(conversationDraft).then(accepted=>{if(accepted)setConversationDraft('');});}} onCancel={()=>void debug.cancel()} onRefresh={debug.refresh} onNewSession={()=>{debug.newSession();setConversationDraft('');}} onReconcile={debug.submissionUnknown?()=>void debug.reconcileSubmission().then(accepted=>{if(accepted)setConversationDraft('');}):undefined}/><aside className="as-debug-summary"><div className="as-pane-title"><strong>执行摘要</strong>{debug.run?<AgentStatusBadge status={debug.run.status}/>:<span className="as-status">未运行</span>}</div><div className="as-inspector-card"><RunPicker runs={debug.runs} run={debug.run} onSelect={debug.selectRun}/><dl className="as-execution-facts"><div><dt>当前配置</dt><dd>{dirty?'未保存':'已保存'}</dd></div><div><dt>运行配置标识</dt><dd><code>{debug.run?.applicationVersionId??'运行时记录'}</code></dd></div><div><dt>Run</dt><dd><code>{debug.run?.id??'未创建'}</code></dd></div><div><dt>Session</dt><dd><code>{debug.sessionId??'未创建'}</code></dd></div><div><dt>持久事件</dt><dd>{debug.events.length}</dd></div></dl>{debug.submissionUnknown&&<div className="as-run-error" role="alert"><strong>提交结果未知</strong><p>保留原幂等键核对本次提交，不创建另一项生成任务。</p><button type="button" className="as-button" disabled={debug.submitting} onClick={()=>void debug.reconcileSubmission().then(accepted=>{if(accepted)setConversationDraft('');})}>核对本次提交</button></div>}<div className="as-inline-actions"><button type="button" className="as-button" onClick={debug.refresh}>刷新状态</button><button type="button" className="as-button" disabled={debug.submitting||debug.submissionUnknown} onClick={()=>{debug.newSession();setConversationDraft('');}}>新会话</button></div><hr/><h4>本次真实事件</h4><div className="as-execution-events">{debug.events.slice(-20).map(event=><button type="button" key={event.eventId} onClick={()=>navigate(event.eventType.startsWith('context.')?'context':'trace')}><span>{event.eventSequence}</span><strong>{eventLabels[event.eventType]??event.eventType}</strong></button>)}</div><button type="button" className="as-button" onClick={()=>navigate('trace')}>查看完整链路</button></div></aside></div>;
  else if(view==='trace'||view==='context')content=<ExecutionEvidence mode={view} run={debug.run} runs={debug.runs} events={debug.events} loading={debug.loading||debug.eventsLoading} error={debug.eventsError?errorText(debug.eventsError):debug.loadError?errorText(debug.loadError):undefined} onSelectRun={debug.selectRun} onRefresh={debug.refresh} onContext={()=>navigate('context')}/>;
  else if(view==='releases'&&applicationId)content=<ReleaseWorkspace key={applicationId} applicationId={applicationId} revision={revision} dirty={dirty} savedDraft={draft} applicationName={draft?.kind==='single'?draft.members[0]?.name??applicationName:applicationName} savedAt={detail.data?.draft.updatedAt} onEdit={()=>navigate(draft?.kind==='single'?'member':'orchestration')} onSave={()=>saveDraft(false)} onExperience={id=>performNavigation('mobile-preview',{params:new URLSearchParams({application:applicationId,deployment:id}),owner:'P04'})}/>;
  else if(view==='tests'&&applicationId)content=<TestWorkspace applicationId={applicationId} onRun={id=>{void api<{items:AgentRunView[]}>(`/agent-applications/${applicationId}/runs`).then(result=>{client.setQueryData(['agent-runs',applicationId],result.items);const run=result.items.find(item=>item.id===id);if(run){debug.selectRun(run);navigate('trace');}else setActionError('未在当前应用最近运行中找到该记录。');}).catch(error=>setActionError(errorText(error)));}}/>;
  else if(view==='skills'||view==='mcp'||view==='memory')content=<RuntimeResources key={view} type={view==='skills'?'skill':view} applicationId={applicationId} definition={draft}/>;
  else content=<AgentSupportingWorkspace view={view} workspaceName={workspaceName} environment={environment} onNavigate={navigate}/>;
  return <AgentStudioFeature view={view} applicationName={inside?detail.data?.application.name:undefined} actions={actions} inspection={navigationPage==='P20'} experience={navigationPage==='P01'} onBack={()=>navigationPage==='P20'||navigationPage==='P01'?onBackToModule?.():navigate('applications')} onNavigate={navigate}><div className="as-route-body">{actionError&&<div className="as-route-warning" role="alert">{actionError}</div>}{draft&&['orchestration','member'].includes(view)&&<div className="as-toolbar"><ConfigurationJson definition={draft} name={applicationName} onNameChange={setApplicationName} onChange={changeDraft}/><span className="as-muted">表单和 JSON 共用配置 · 保存后等待发布</span></div>}<div className="as-route-content" inert={saving||undefined}>{content}</div></div><Dialog open={pendingNavigation!==null||pendingApplication!==null} onOpenChange={open=>{if(!open){setPendingNavigation(null);setPendingApplication(null);}}}><DialogContent className="as-confirm-dialog"><DialogTitle>保留当前配置修改？</DialogTitle><DialogDescription>离开当前应用前请先保存，或明确放弃当前未保存的修改。服务端已保存版本不会改变。</DialogDescription><div className="as-inline-actions"><button type="button" className="as-button" onClick={()=>{setPendingNavigation(null);setPendingApplication(null);}}>继续编辑</button><button type="button" className="as-button as-button--danger" onClick={()=>{const next=pendingNavigation,nextApplication=pendingApplication;setDraft(savedDraft);setApplicationName(detail.data?.application.name??'');setPendingNavigation(null);setPendingApplication(null);if(nextApplication)openApplication(nextApplication,true);if(next)performNavigation(next);}}>放弃修改并离开</button></div></DialogContent></Dialog></AgentStudioFeature>;
}
