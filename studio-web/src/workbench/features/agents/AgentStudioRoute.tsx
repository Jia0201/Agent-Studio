import {clearSubmittedDraft} from '../../SubmissionFeedback';
import { useEffect, useRef, useState } from 'react';
import { ArrowLeft, Link2, Plus, RefreshCw, Save, X, Play, History, Layers } from 'lucide-react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Button, Dialog, DialogContent, DialogTitle, DialogDescription } from '../../../workbench-ui';
import { api, errorText, type Deployment } from '../../api';
import { clientUuid } from '../../uuid';
import { agentHref, readStudioLocation, commitStudioLocation, STUDIO_LOCATION_CHANGE, type StudioPageId } from '../../routes';
import type { AgentApplicationDetail, AgentApplicationList as ApplicationListResponse } from '@agent-studio/contracts/legacy/agent/applications';
import { AgentStudioFeature } from './AgentStudioFeature';
import { AgentApplicationCreate, type AgentCreateValue } from './ApplicationCreate';
import { AgentApplicationList } from './ApplicationList';
import { AgentOrchestrationWorkspace } from './OrchestrationWorkspace';
import { AgentConversationWorkspace } from './ConversationWorkspace';
import { AgentIconPicker } from './AgentIconPicker';
import { AgentWorkspaceShell } from './AgentWorkspaceShell';
import { NameText } from '../../NameText';
import { MemberConfiguration } from './MemberConfiguration';
import { AgentSupportingWorkspace } from './SupportingWorkspace';
import { AgentDataState, AgentSkeleton } from './AgentState';
import { AgentStatusBadge } from './AgentState';
import { useAgentDebug } from './useAgentDebug';
import { ExecutionEvidence, RunPicker, eventLabels } from './ExecutionEvidence';
import { ReleaseWorkspace } from './ReleaseWorkspace';
import { TestWorkspace } from './TestWorkspace';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { patchAgentDraftSchema } from '@agent-studio/contracts/legacy/agent/applications';
import { RuntimeResources } from './RuntimeResources';
import type { AgentView, AgentDraftDefinition, FeatureAction } from './types';

const emptyCreateValue:AgentCreateValue={name:'',goal:'',deploymentId:null,systemPrompt:'',kind:'single',templateKey:'single'};
type Props={active?:boolean;sidebarOpen:boolean;openSidebar:()=>void;view?:AgentView;navigationPage?:StudioPageId;onBackToModule?:()=>void;onViewChange?:(view:AgentView,params?:URLSearchParams,owner?:StudioPageId)=>void;workspaceName?:string;environment?:string;onApplicationChange?:(name:string,id:string)=>void;registerNavigation?:(navigate:((view:AgentView)=>void)|null)=>void};
const applicationViews=['preview','orchestration','member','conversation','mobile-preview','trace','context','tests','releases'];

export function AgentStudioRoute({active=true,sidebarOpen,openSidebar,view:controlledView,navigationPage,onBackToModule,onViewChange,workspaceName,environment,onApplicationChange,registerNavigation}:Props) {
  const [localView,setLocalView]=useState<AgentView>('applications');const view=controlledView??localView;
  const [pendingNavigation,setPendingNavigation]=useState<AgentView|null>(null);
  const [pendingApplication,setPendingApplication]=useState<string|null>(null);
  const navigate=(next:AgentView)=>{if(next==='conversation'){requestDebug();return;}if(next==='releases'){setVersionsOpen(true);return;}if(next==='member'||next==='orchestration'){performNavigation('member');return;}if(dirtyRef.current){setPendingNavigation(next);return;}performNavigation(next);};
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
  const [versionsOpen,setVersionsOpen]=useState(false),[runsOpen,setRunsOpen]=useState(false),[debugConfirm,setDebugConfirm]=useState(false),[notice,setNotice]=useState(''),[canvasMode,setCanvasMode]=useState<'graph'|'list'>('graph');
  const [externalLeave,setExternalLeave]=useState<(()=>void)|null>(null);const debugRevision=useRef<number|null>(null);
  const createKey=useRef(clientUuid());const createRequest=useRef('');
  const applications=useQuery({queryKey:['agent-applications'],queryFn:async()=>{const items:ApplicationListResponse['items']=[];let cursor:string|null=null;do {const result:ApplicationListResponse=await api(`/agent-applications?limit=100${cursor?`&cursor=${encodeURIComponent(cursor)}`:''}`);items.push(...result.items);cursor=result.nextCursor;} while(cursor);return items;},retry:false,enabled:active&&view==='applications'});
  const resourceQuery=useQuery({queryKey:['agent-resources'],queryFn:async()=>(await api<{items:{id:string;versionId:string;name:string}[]}>('/agent-resources')).items,enabled:active&&!!applicationId&&(view==='preview'||view==='releases')});
  const detail=useQuery({queryKey:['agent-application',applicationId],queryFn:()=>api<AgentApplicationDetail>(`/agent-applications/${applicationId}`),enabled:active&&!!applicationId,retry:false,refetchOnWindowFocus:false});
  const deployments=useQuery({queryKey:['deployments'],queryFn:()=>api<Deployment[]>('/deployments'),enabled:active&&(!!applicationId||view==='create')});
  const dirty=(view==='create'&&JSON.stringify(createValue)!==JSON.stringify(emptyCreateValue))||JSON.stringify(draft)!==JSON.stringify(savedDraft)||(draft?.kind==='multi'&&applicationName!==(detail.data?.application.name??''));
  const deploymentId=new URLSearchParams(typeof window==='undefined'?'':window.location.hash.split('?')[1]??'').get('deployment');
  const debug=useAgentDebug(applicationId,revision,deploymentId,{enabled:active&&(view==='conversation'||view==='trace'||view==='context'||runsOpen)});
  const debugDisabledReason=deploymentId?undefined:dirty?'请先保存当前配置，再发送新的运行。':!savedDraft?.members.every(member=>member.deploymentId)?'请先为每个成员选择模型并保存配置。':undefined;
  const dirtyRef=useRef(dirty);dirtyRef.current=dirty;
  useEffect(()=>{
    const synchronizeApplication=()=>{
      if(readStudioLocation(window.location.hash).route!=='agent')return;
      const params=new URLSearchParams(window.location.hash.split('?')[1]??'');
      const incoming=params.get('application');
      if(!incoming||incoming===applicationId)return;
      if(dirtyRef.current){setPendingApplication(incoming);setPendingNavigation(readStudioLocation(window.location.hash).agentView as AgentView);const previous=new URLSearchParams();if(applicationId)previous.set('application',applicationId);commitStudioLocation(agentHref(view,previous,navigationPage),true);return;}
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
  const openApplication=(id:string,discard=false)=>{if(dirty&&!discard){setPendingApplication(id);return;}if(discard){dirtyRef.current=false;setPendingApplication(null);setPendingNavigation(null);}const cached=client.getQueryData<AgentApplicationDetail>(['agent-application',id]);setApplicationId(id);setApplicationName(cached?.application.name??'');setDraft(cached?.draft.definition??null);setSavedDraft(cached?.draft.definition??null);setRevision(cached?.draft.revision??0);setSelectedKey(cached?.draft.definition.members[0]?.key);if(cached)onApplicationChange?.(cached.application.name,cached.application.id);performNavigation('preview',{applicationId:id,params:new URLSearchParams(),owner:'P04'});};
  const submitCreate=async()=>{const nextErrors:Partial<Record<keyof AgentCreateValue,string>>={};if(!createValue.name.trim())nextErrors.name='请填写应用名称';setErrors(nextErrors);if(Object.keys(nextErrors).length||saving)return;const body=JSON.stringify({...createValue,templateKey:createValue.kind==='single'?'single':createValue.templateKey==='single'?'supervisor':createValue.templateKey??'supervisor'});if(createRequest.current&&createRequest.current!==body)createKey.current=clientUuid();createRequest.current=body;setSaving(true);setActionError('');try{const result=await api<AgentApplicationDetail>('/agent-applications',{method:'POST',headers:{'Idempotency-Key':createKey.current},body});client.setQueryData(['agent-application',result.application.id],result);await client.invalidateQueries({queryKey:['agent-applications']});setCreateValue(emptyCreateValue);createKey.current=clientUuid();createRequest.current='';openApplication(result.application.id,true);}catch(error){setActionError(errorText(error));}finally{setSaving(false);}};
  const saveDraft=async(_continueToRelease=false):Promise<number|null>=>{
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
      setNotice('已保存');
      return result.draft.revision;
    }catch(error){setActionError(errorText(error));return null;}finally{setSaving(false);}
  };
  const changeDraft=(next:AgentDraftDefinition)=>{
    if(draft?.kind==='single'&&next.kind==='multi')setApplicationName('');
    setDraft(next);
  };
  const enterDebug=()=>{if(debugRevision.current!==revision){debug.newSession();debugRevision.current=revision;}performNavigation('conversation');};
  const requestDebug=()=>{if(dirtyRef.current)setDebugConfirm(true);else enterDebug();};
  useEffect(()=>{if(!notice)return;const timer=setTimeout(()=>setNotice(''),2500);return()=>clearTimeout(timer);},[notice]);
  useEffect(()=>{
    const guard=(event:Event)=>{const e=event as CustomEvent<{href:string;proceed:()=>void}>;if(!dirtyRef.current)return;const next=readStudioLocation(e.detail.href);const id=new URLSearchParams(e.detail.href.split('?')[1]??'').get('application');if(next.route==='agent'&&id===applicationId&&['orchestration','member'].includes(next.agentView))return;e.preventDefault();setExternalLeave(()=>e.detail.proceed);};
    window.addEventListener('studio:before-navigate',guard);return()=>window.removeEventListener('studio:before-navigate',guard);
  },[applicationId]);
  const actions:FeatureAction[]=[];
  if(view==='applications')actions.push({label:'接入外部 Agent',onClick:()=>navigate('external'),icon:<Link2/>},{label:'创建应用',onClick:()=>navigate('create'),kind:'primary',icon:<Plus/>});
  else if(view==='create'||view==='external')actions.push({label:'返回应用',onClick:()=>navigate('applications'),icon:<ArrowLeft/>});
  const inside=applicationViews.includes(view);
  const editing=view==='orchestration'||view==='member';
  const preview=view==='preview'||view==='releases';
  const displayName=editing&&draft?.kind==='single'?draft.members[0]?.name??applicationName:applicationName||detail.data?.application.name||'智能体';
  const nameField=draft?.kind==='multi'?<div className="as-application-name"><div className="as-field"><label htmlFor="agent-application-name">应用名称</label><input id="agent-application-name" value={applicationName} required maxLength={80} placeholder="为多智能体应用取一个名称" aria-describedby="application-name-hint" onChange={event=>setApplicationName(event.target.value)}/><small id="application-name-hint" className="as-muted">多智能体应用独立命名，不随成员名称改变。</small></div><details className="as-application-icon-disclosure"><summary>应用图标</summary><AgentIconPicker label="应用图标" value={draft.icon} onChange={icon=>changeDraft({...draft,icon})}/></details></div>:null;
  let content:React.ReactNode;
  if(view==='applications')content=<AgentApplicationList state={applications.isPending?'loading':applications.isError?'error':'ready'} applications={applications.data??[]} query={query} onQueryChange={setQuery} onCreate={()=>navigate('create')} actions={actions.map(action=><Button key={action.label} variant={action.kind==='primary'?'default':'outline'} onClick={action.onClick}>{action.icon}{action.label}</Button>)} onOpen={openApplication} onRetry={()=>void applications.refetch()} error={applications.error?errorText(applications.error):undefined}/>;
  else if(view==='create')content=<AgentApplicationCreate deployments={deployments.data??[]} deploymentsLoading={deployments.isPending} deploymentsError={deployments.error?errorText(deployments.error):undefined} value={createValue} errors={errors} submitting={saving} workspaceName={workspaceName} onChange={setCreateValue} onSubmit={()=>void submitCreate()} onCancel={()=>navigate('applications')} onExternal={()=>navigate('external')}/>;
  else if(inside&&!applicationId)content=<AgentDataState state="empty" title="先选择一个应用" description="编排、调试与运行记录都属于具体应用。" action={{label:'选择应用',onClick:()=>navigate('applications')}}/>;
  else if(inside&&detail.isPending)content=<AgentSkeleton rows={4}/>;
  else if(inside&&detail.isError)content=<AgentDataState state="error" title="应用加载失败" description={errorText(detail.error)} action={{label:'重新加载',onClick:()=>void detail.refetch(),icon:<RefreshCw/>}}/>;
  else if((preview||editing)&&draft)content=null;
  else if(view==='conversation'||view==='mobile-preview')content=<div className="as-debug-layout"><AgentConversationWorkspace hideModeSwitch state={debug.loading?'loading':debug.loadError?'error':debug.messages.length?'ready':'empty'} messages={debug.messages} run={debug.run} sessionId={debug.sessionId??'发送后创建'} mode={view==='mobile-preview'?'mobile':'web'} draft={conversationDraft} disabled={Boolean(debugDisabledReason)||debug.submissionUnknown||debug.sessionBusy||debug.loading||Boolean(debug.loadError)} disabledReason={debugDisabledReason??debug.continuationNotice} submitting={debug.submitting} cancelPending={debug.cancelPending} connectionNotice={debug.reconnecting?'事件连接已断开，正在重新读取持久状态；运行不会因此停止。':undefined} error={debug.loadError?errorText(debug.loadError):debug.error} onModeChange={()=>undefined} onDraftChange={setConversationDraft} onSend={()=>{const sent=conversationDraft;void debug.send(sent).then(accepted=>{if(accepted)setConversationDraft(current=>clearSubmittedDraft(current,sent));});}} onCancel={()=>void debug.cancel()} onRefresh={debug.refresh} onNewSession={()=>{debug.newSession();setConversationDraft('');}} onReconcile={debug.submissionUnknown?()=>void debug.reconcileSubmission():undefined}/><aside className="as-debug-summary"><div className="as-pane-title"><strong>执行摘要</strong>{debug.run?<AgentStatusBadge status={debug.run.status}/>:<span className="as-status">未运行</span>}</div><div className="as-inspector-card"><RunPicker runs={debug.runs} run={debug.run} onSelect={debug.selectRun}/><dl className="as-execution-facts"><div><dt>当前配置</dt><dd>{dirty?'未保存':'已保存'}</dd></div><div><dt>运行配置标识</dt><dd><code>{debug.run?.applicationVersionId??'运行时记录'}</code></dd></div><div><dt>Run</dt><dd><code>{debug.run?.id??'未创建'}</code></dd></div><div><dt>Session</dt><dd><code>{debug.sessionId??'未创建'}</code></dd></div><div><dt>持久事件</dt><dd>{debug.events.length}</dd></div></dl>{debug.submissionUnknown&&<div className="as-run-error" role="alert"><strong>提交结果未知</strong><p>保留原幂等键核对本次提交，不创建另一项生成任务。</p><button type="button" className="as-button" disabled={debug.submitting} onClick={()=>void debug.reconcileSubmission()}>核对本次提交</button></div>}<div className="as-inline-actions"><button type="button" className="as-button" onClick={debug.refresh}>刷新状态</button><button type="button" className="as-button" disabled={debug.submitting||debug.submissionUnknown} onClick={()=>{debug.newSession();setConversationDraft('');}}>新会话</button></div><hr/><h4>本次真实事件</h4><div className="as-execution-events">{debug.events.slice(-20).map(event=><button type="button" key={event.eventId} onClick={()=>navigate(event.eventType.startsWith('context.')?'context':'trace')}><span>{event.eventSequence}</span><strong>{eventLabels[event.eventType]??event.eventType}</strong></button>)}</div><button type="button" className="as-button" onClick={()=>navigate('trace')}>查看完整链路</button></div></aside></div>;
  else if(view==='trace'||view==='context')content=<ExecutionEvidence mode={view} run={debug.run} runs={debug.runs} events={debug.events} loading={debug.loading||debug.eventsLoading} error={debug.eventsError?errorText(debug.eventsError):debug.loadError?errorText(debug.loadError):undefined} onSelectRun={debug.selectRun} onRefresh={debug.refresh} onContext={()=>navigate('context')}/>;
  else if(view==='releases'&&applicationId)content=null;

  else if(view==='tests'&&applicationId)content=<TestWorkspace applicationId={applicationId} onRun={(id,sessionId)=>{if(sessionId){commitStudioLocation('#/observability/debug?'+new URLSearchParams({application:applicationId,run:id,session:sessionId}));return;}void api<{items:AgentRunView[]}>(`/agent-applications/${applicationId}/runs`).then(result=>{client.setQueryData(['agent-runs',applicationId],result.items);const run=result.items.find(item=>item.id===id);if(run){debug.selectRun(run);navigate('trace');}else setActionError('未在当前应用最近运行中找到该记录。');}).catch(error=>setActionError(errorText(error)));}}/>;
  else if(view==='skills'||view==='mcp'||view==='memory')content=<RuntimeResources key={view} type={view==='skills'?'skill':view} applicationId={applicationId} definition={draft}/>;
  else content=<AgentSupportingWorkspace view={view} workspaceName={workspaceName} environment={environment} onNavigate={navigate}/>;
  if(!active)return null;
  const memberEditor=draft?<MemberConfiguration saveInHeader definition={draft} publicationStatus={detail.data?.application.status} applicationNameField={nameField} selectedKey={selectedKey} deployments={deployments.data??[]} deploymentsError={deployments.error?errorText(deployments.error):undefined} deploymentsLoading={deployments.isPending} reloadDeployments={()=>void deployments.refetch()} onSelect={setSelectedKey} onChange={changeDraft} onSave={()=>void saveDraft()} saving={saving} dirty={dirty} onResources={navigate}/>:null;
  const headerActions=<>
    {preview&&<Button onClick={()=>setRunsOpen(true)}><History/>运行记录</Button>}
    <Button onClick={()=>setVersionsOpen(true)}><Layers/>版本</Button>
    {!editing&&<Button onClick={()=>performNavigation('member')}>编排</Button>}
    <Button aria-pressed={view==='conversation'} onClick={requestDebug}><Play/>调试</Button>
    {editing&&<Button variant="default" disabled={saving} onClick={()=>void saveDraft()}><Save/>{saving?'保存中…':'保存'}</Button>}
    {view==='conversation'&&debug.run&&<Button onClick={()=>setRunsOpen(true)}>查看链路</Button>}
  </>;
  const body=<><div className="as-route-body">{actionError&&<div className="as-route-warning" role="alert">{actionError}</div>}
    {inside&&draft&&<div className="as-editing-layout" hidden={!preview}>
      <div className="as-canvas-preserved"><AgentOrchestrationWorkspace resourceLabels={Object.fromEntries((resourceQuery.data??[]).flatMap(item=>[[item.id,item.name],[item.versionId,item.name]]))} compactToolbar mode={canvasMode} onModeChange={setCanvasMode} definition={savedDraft??undefined} templateKey={(savedDraft??draft).templateKey} state="ready" members={(savedDraft??draft).members.map(member=>({...member,modelLabel:deployments.data?.find(model=>model.id===member.deploymentId)?.name,skillCount:member.skillVersionIds.length,mcpCount:member.mcpConnectionIds.length}))} selectedMemberKey={selectedKey} onSelectMember={setSelectedKey}/></div>
    </div>}
    {editing&&draft&&<div className="as-member-page" inert={saving||undefined}>{memberEditor}</div>}
    <div className="as-route-content" hidden={!!draft&&(preview||editing)} inert={saving||undefined}>{content}</div>
  </div>{notice&&<div className="as-save-notice" role="status">{notice}</div>}</>;
  const discard=()=>{dirtyRef.current=false;setDraft(savedDraft);setApplicationName(detail.data?.application.name??'');setCreateValue(emptyCreateValue);};
  return <>{inside?<AgentWorkspaceShell title={displayName} leading={<Button onClick={()=>navigate(preview?'applications':'preview')}><ArrowLeft/>返回</Button>} status={editing&&dirty?<span className="as-unsaved">未保存</span>:view==='conversation'?<span className="as-status">配置 {revision}{debug.run?' · '+debug.run.status:''}</span>:undefined} toolbar={headerActions}>{body}</AgentWorkspaceShell>:view==='applications'?<section className="agent-studio-feature agent-applications-page"><div className="as-workspace"><main className="as-workspace__main">{body}</main></div></section>:['skills','mcp'].includes(view)?<section className="agent-studio-feature as-resources-page"><div className="as-workspace"><main className="as-workspace__main">{body}</main></div></section>:<AgentStudioFeature view={view} actions={actions} onNavigate={navigate}>{body}</AgentStudioFeature>}
    <Dialog open={versionsOpen||view==='releases'} onOpenChange={open=>{if(!open){setVersionsOpen(false);if(view==='releases')performNavigation('preview');}}}><DialogContent className="agent-studio-feature as-version-modal"><header><DialogTitle>版本 · <NameText name={displayName}/></DialogTitle><Button size="icon" variant="ghost" aria-label="关闭版本" onClick={()=>{setVersionsOpen(false);if(view==='releases')performNavigation('preview');}}><X/></Button></header><DialogDescription className="sr-only">查看正式版本、发布状态、发布与回退操作</DialogDescription>{applicationId&&<ReleaseWorkspace applicationId={applicationId} revision={revision} dirty={dirty} savedDraft={savedDraft} applicationName={detail.data?.application.name??displayName} savedAt={detail.data?.draft.updatedAt} onEdit={()=>{setVersionsOpen(false);performNavigation('member');}} onSave={()=>saveDraft()} onExperience={()=>{setVersionsOpen(false);performNavigation('mobile-preview');}}/>}</DialogContent></Dialog>
    <Dialog open={runsOpen} onOpenChange={setRunsOpen}><DialogContent className="agent-studio-feature as-wide-drawer"><header><DialogTitle>运行记录 · <NameText name={displayName}/></DialogTitle><Button size="icon" variant="ghost" aria-label="关闭运行记录" onClick={()=>setRunsOpen(false)}><X/></Button></header><DialogDescription className="sr-only">当前智能体的真实运行和链路证据</DialogDescription><ExecutionEvidence mode="trace" run={debug.run} runs={debug.runs} events={debug.events} loading={debug.loading||debug.eventsLoading} error={debug.eventsError?errorText(debug.eventsError):debug.loadError?errorText(debug.loadError):undefined} onSelectRun={debug.selectRun} onRefresh={debug.refresh} onContext={()=>undefined}/></DialogContent></Dialog>
    <Dialog open={debugConfirm} onOpenChange={setDebugConfirm}><DialogContent><DialogTitle>保存修改后调试？</DialogTitle><DialogDescription>调试使用已保存的配置快照。保存成功后打开新调试会话，已有运行继续使用原配置。</DialogDescription>{actionError&&<p role="alert">{actionError}</p>}<div className="dialog-actions"><Button disabled={saving} onClick={()=>setDebugConfirm(false)}>取消</Button><Button variant="default" disabled={saving} onClick={()=>void saveDraft().then(value=>{if(value!==null){setDebugConfirm(false);debug.newSession();debugRevision.current=value;performNavigation('conversation');}})}>{saving?'保存中…':'保存并调试'}</Button></div></DialogContent></Dialog>
    <Dialog open={pendingNavigation!==null||pendingApplication!==null||externalLeave!==null} onOpenChange={open=>{if(!open){setPendingNavigation(null);setPendingApplication(null);setExternalLeave(null);}}}><DialogContent><DialogTitle>放弃未保存的修改？</DialogTitle><DialogDescription>已保存配置和历史运行不会受到影响。</DialogDescription><div className="dialog-actions"><Button onClick={()=>{setPendingNavigation(null);setPendingApplication(null);setExternalLeave(null);}}>继续编辑</Button><Button variant="default" onClick={()=>{const next=pendingNavigation,id=pendingApplication,leave=externalLeave;discard();setPendingNavigation(null);setPendingApplication(null);setExternalLeave(null);if(id)openApplication(id,true);else if(next)performNavigation(next);leave?.();}}>放弃修改并离开</Button></div></DialogContent></Dialog>
  </>;
}
