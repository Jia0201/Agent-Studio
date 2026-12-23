import { HistoryButton, NewSessionButton, SessionBadge } from './components/SessionControls';
import { executionErrorText, parameterIssue } from '@/features/agents/creation/executionErrors';
import { conversationLoadError } from './lib/conversationFailure';
import { DebugSessionHistory } from './components/DebugSessionHistory';
import { useEffect, useRef, useState } from 'react';
import { ArrowLeft, GitBranch, Layers, Link2, PanelRightClose, PanelRightOpen, Play, Plus, Save, SlidersHorizontal, X } from 'lucide-react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Button, Dialog, DialogContent, DialogTitle, DialogDescription, StudioQueryError } from '@/shared/ui';
import { api, errorText, type Actor, type Deployment } from '@/shared/api/client';
import { modelDefaultQuery, selectedModel } from '@/shared/api/modelDefault';
import { FALLBACK_RUNTIMES, fetchAgentRuntimes, isolationPolicy } from '@/shared/api/runtimeApi';
import { clientUuid } from '@/shared/lib/uuid';
import { agentHref, commitStudioLocation, currentPathname, currentSearchParams, readStudioLocation, subscribeLocationChange, type StudioPageId } from '@/router';
import type { AgentApplicationDetail } from '@agent-studio/contracts/legacy/agent/applications';
import { AgentStudioFeature } from './AgentStudioFeature';
import { AgentApplicationCreate, ApplicationNameFields, blankApplication, createRequestBody, type AgentCreateValue } from './components/ApplicationCreate';
import {executionError, executionFromDefinition} from './creation/execution';
import {existingContextScope, runtimeSettingError} from './creation/nativeContext';
import { applicationDirectoryParams } from './hooks/useApplicationDirectory';
import { AgentApplicationList } from './components/ApplicationList';
import { chatDeployments, modelRoleError, roleChoices } from './creation/modelRoles';
import { AgentOrchestrationWorkspace } from './components/OrchestrationWorkspace';
import { useAgentPython } from './hooks/useAgentPython';
import { useSessionFiles } from '@/shared/ui/SessionFiles';
import { AgentConversationWorkspace } from './components/ConversationWorkspace';
import { DebugInspectorPanel } from './components/DebugInspectorPanel';
import { AgentAvatar } from './components/AgentIconPicker';
import type { ExternalAgentConnectionRecord as Connection } from '@agent-studio/contracts/external-agent-connections';
import { connectionKey } from './lib/externalConnections';
import { ExternalAgentDialog } from './components/ExternalAgentDialog';
import { AgentWorkspaceShell } from '@/shared/ui/AgentWorkspaceShell';
import { NameText } from '@/shared/ui/NameText';
import { MemberConfiguration, type ConfigTab } from './components/MemberConfiguration';
import { AgentSupportingWorkspace } from './components/SupportingWorkspace';
import { AgentDataState, AgentSkeleton } from './components/AgentState';
import { runStatusPresentation } from './lib/stateMatrix';
import { useAgentDebug } from './hooks/useAgentDebug';
import { canRequestSessionTools, readExecutionRunner, type SessionRunner } from './lib/sessionRunner';
import { ExecutionEvidence } from './components/ExecutionEvidence';
import { ReleaseWorkspace, type ReleaseTab } from './components/ReleaseWorkspace';
import { TestWorkspace } from './components/TestWorkspace';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { AGENT_SYSTEM_PROMPT_LIMIT, patchAgentDraftSchema } from '@agent-studio/contracts/legacy/agent/applications';
import { RuntimeResources } from './components/RuntimeResources';
import type { AgentView, AgentDraftDefinition, FeatureAction } from './types';

const emptyCreateValue = blankApplication();
type Props={active?:boolean;sidebarOpen:boolean;openSidebar:()=>void;view?:AgentView;navigationPage?:StudioPageId;onBackToModule?:()=>void;onViewChange?:(view:AgentView,params?:URLSearchParams,owner?:StudioPageId)=>void;workspaceName?:string;environment?:string;onApplicationChange?:(name:string,id:string)=>void;registerNavigation?:(navigate:((view:AgentView)=>void)|null)=>void};
const releaseTabs = [['publish','发布'],['api','开放接口'],['history','版本记录'],['compare','版本对比']] as const;
const applicationViews=['preview','orchestration','member','conversation','mobile-preview','trace','context','tests','releases'];

export function AgentStudioRoute({active=true,sidebarOpen,openSidebar,view:controlledView,navigationPage,onBackToModule,onViewChange,workspaceName,environment,onApplicationChange,registerNavigation}:Props) {
  const [localView,setLocalView]=useState<AgentView>('applications');const view=controlledView??localView;
  const [pendingNavigation,setPendingNavigation]=useState<AgentView|null>(null);
  const [pendingApplication,setPendingApplication]=useState<string|null>(null);
  const navigate=(next:AgentView)=>{if(next==='external'){setExternalOpen(true);return;}if(next==='conversation'){requestDebug();return;}if(next==='releases'){setVersionsOpen(true);return;}if(next==='member'||next==='orchestration'){performNavigation('member');return;}if(dirtyRef.current){setPendingNavigation(next);return;}performNavigation(next);};
  const performNavigation=(next:AgentView,options?:{applicationId?:string;params?:URLSearchParams;owner?:StudioPageId})=>{
    const current=readStudioLocation(currentPathname(),window.location.search);
    const id=options?.applicationId??applicationId;
    const params=options?.params??(
      current.navigationPage === 'P04' && (next === 'applications' || next === 'create')
        ? applicationDirectoryParams()
        : new URLSearchParams(applicationViews.includes(next)&&current.route==='agent'?window.location.search:'')
    );
    if(applicationViews.includes(next)&&id)params.set('application',id);
    if(['orchestration','member','tests','releases'].includes(next)){
      // Keep only the same application's personal debug session while editing its draft.
      if(params.has('deployment') || id!==applicationId || next==='tests' || next==='releases') params.delete('session');
      for(const key of ['deployment','release','run'])params.delete(key);
    }
    const owner=options?.owner??current.navigationPage;
    setLocalView(next);setActionError('');
    if(onViewChange)onViewChange(next,params,owner);else commitStudioLocation(agentHref(next,params,owner));
  };
  useEffect(()=>{registerNavigation?.(navigate);return()=>registerNavigation?.(null);});
  const client=useQueryClient();
  const [applicationId,setApplicationId]=useState<string|null>(()=>currentSearchParams().get('application')),[selectedKey,setSelectedKey]=useState<string>();
  const [createForm, setCreateForm] = useState<{ value: AgentCreateValue; initial: AgentCreateValue }>();
  const [actionError,setActionError]=useState(''),[saving,setSaving]=useState(false),[draft,setDraft]=useState<AgentDraftDefinition|null>(null),[savedDraft,setSavedDraft]=useState<AgentDraftDefinition|null>(null),[revision,setRevision]=useState(0),[conversationDraft,setConversationDraft]=useState('');
  const [validationTarget, setValidationTarget] = useState<{tab:ConfigTab; fieldId?:string}>();
  const [releaseTab, setReleaseTab] = useState<ReleaseTab>('publish');
  useEffect(() => {
    setValidationTarget(undefined);
    setReleaseTab('publish');
  }, [applicationId]);
  const [applicationName,setApplicationName]=useState('');
  const [versionsOpen,setVersionsOpen]=useState(false),[externalOpen,setExternalOpen]=useState(false),[inspectorOpen,setInspectorOpen]=useState(()=>navigationPage!=='P01' && typeof window!=='undefined' && window.innerWidth>820),[debugConfirm,setDebugConfirm]=useState(false),[notice,setNotice]=useState(''),[canvasMode,setCanvasMode]=useState<'graph'|'list'>('graph');
  useEffect(()=>{
    if (!window.matchMedia) return;
    const narrow=window.matchMedia('(max-width: 820px)');
    const adapt=()=>setInspectorOpen(navigationPage!=='P01' && !narrow.matches);
    adapt();
    narrow.addEventListener('change',adapt);
    return ()=>narrow.removeEventListener('change',adapt);
  },[navigationPage]);
  const [externalLeave,setExternalLeave]=useState<(()=>void)|null>(null);
  const createKey=useRef(clientUuid());const createRequest=useRef('');
  const resourceQuery=useQuery({queryKey:['agent-resources'],queryFn:async()=>(await api<{items:{id:string;versionId:string;name:string}[]}>('/agent-resources')).items,enabled:active&&!!applicationId&&(view==='preview'||view==='releases')});
  const detail=useQuery({queryKey:['agent-application',applicationId],queryFn:()=>api<AgentApplicationDetail>(`/agent-applications/${applicationId}`),enabled:active&&!!applicationId,retry:false,refetchOnWindowFocus:view==='conversation'&&navigationPage!=='P01'});
  const editing=view==='orchestration'||view==='member';
  const preview=view==='preview'||view==='releases';
  const deployments=useQuery({queryKey:['deployments'],queryFn:({signal})=>api<Deployment[]>('/deployments',{signal}),
    enabled:active&&(view==='create'||(!!applicationId&&(editing||preview)))});
  const runtimeCatalog=useQuery({queryKey:['agent-runtimes'],queryFn:({signal})=>fetchAgentRuntimes(signal),enabled:active&&(view==='create'||(!!applicationId&&(editing||view==='conversation'))),staleTime:15000});
  const catalog = runtimeCatalog.data ?? {payload:FALLBACK_RUNTIMES, connected:false};
  const isolation = catalog.connected ? isolationPolicy(catalog.payload) : undefined;
  const creating = active && view === 'create';
  const actor = client.getQueryData<Actor>(['actor']);
  const [connection, setConnection] = useState<Connection>();
  const draftKey = connectionKey(actor);
  const closeExternal = () => {
    setConnection(undefined);
    setExternalOpen(false);
    if (view === 'external') performNavigation('applications');
  };
  const savedExternal = () => {
    // An edit can change both page membership and sort order. Refresh only the active page.
    void client.cancelQueries({queryKey:draftKey});
    void client.invalidateQueries({queryKey:draftKey});
    setNotice('连接草稿已保存，可在「外部接入」中查看。');
    closeExternal();
  };
  useEffect(() => {
    if (!active) {
      setConnection(undefined);
      setExternalOpen(false);
    }
  }, [active]);
  const preference = useQuery({ ...modelDefaultQuery(actor), enabled: creating && !!actor });
  const preferred = preference.isSuccess && !preference.isFetching
    ? selectedModel(preference.data)?.id : undefined;
  const initial = blankApplication(preferred && deployments.data?.some(
    item => item.id === preferred && item.config.capabilities.operations.includes('chat')
  ) ? preferred : null, isolation);
  // Freeze both the first edit and its starting value, including an explicit model clear.
  const entered = createForm?.value;
  const createValue = entered && isolation === 'execution' && !entered.definition.execution?.modelRoles
    ? {...entered,definition:{...entered.definition, execution:{
        ...initial.definition.execution!,...entered.definition.execution,modelRoles:{decisionType:'llm' as const},
      }}}
    : entered ?? initial;
  const setCreateValue = (value: AgentCreateValue) => setCreateForm(
    value === emptyCreateValue ? undefined : { value, initial: createForm?.initial ?? initial }
  );
  const createDirty = !!createForm && JSON.stringify(createForm.value) !== JSON.stringify(createForm.initial);
  useEffect(() => {
    if (!creating && !createDirty) setCreateForm(undefined);
  }, [creating, createDirty]);
  const dirty=(view==='create'&&createDirty)||JSON.stringify(draft)!==JSON.stringify(savedDraft)||(draft?.kind==='multi'&&applicationName!==(detail.data?.application.name??''));
  const deploymentId=currentSearchParams().get('deployment');
  const releaseId=deploymentId ? currentSearchParams().get('release') : null;
  const fromGallery=navigationPage==='P01';
  const invalidGallery=fromGallery && (!applicationId || !deploymentId?.trim());
  const [historyOpen,setHistoryOpen]=useState(false);
  const draftGeneration=useRef(0);
  const changeConversation=(value:string)=>{draftGeneration.current++;setConversationDraft(value);};
  useEffect(()=>{
    changeConversation('');
    setHistoryOpen(false);
  },[applicationId,actor?.userId,actor?.workspaceId,deploymentId,releaseId]);
  const debug=useAgentDebug(applicationId,revision,deploymentId,{
    draftVersionId: detail.data?.application.id === applicationId && detail.data.draft.revision === revision
      ? detail.data.draft.versionId : undefined,
    scopedSessions:view==='conversation'||!!deploymentId,releaseId,
    inspectEvents:inspectorOpen || view==='trace' || view==='context',
    enabled:active&&!invalidGallery&&(view==='conversation'||view==='trace'||view==='context'),
  });
  const sessionId = debug.sessionId;
  const sessionRunner = useQuery({
    queryKey: ['agent-session-runner', actor?.workspaceId, actor?.userId, applicationId, sessionId],
    enabled: active && !invalidGallery && view === 'conversation' && isolation === 'execution' && !!sessionId
      && debug.runs.some(item => item.sessionId === sessionId),
    queryFn: ({signal}) => readExecutionRunner(sessionId!, signal), retry: false, staleTime: 15000,
  });
  // Don't infer the runner of a saved session or a release from the current editable draft.
  const runner: SessionRunner | undefined = isolation !== 'execution' ? undefined
    : sessionId ? sessionRunner.data ?? 'unconfirmed' : undefined;
  // Legacy session IDs belong to the retired service. Never submit them to the gateway.
  const startOnGateway = runner === 'managed';
  const personalDebug = active && view === 'conversation' && navigationPage !== 'P01' && !deploymentId
    && !!actor?.workspaceId && !!actor.userId && revision > 0;
  const allowTools = canRequestSessionTools(isolation, runner);
  const files = useSessionFiles(active && !invalidGallery && applicationId && view === 'conversation' && allowTools
    ? JSON.stringify([actor?.workspaceId,actor?.userId,actor?.role,applicationId,revision,deploymentId,releaseId,debug.sessionId]) : null,
    false, false, deploymentId);
  const scriptControl = useAgentPython({
    actor, applicationId, revision, sessionId: startOnGateway ? undefined : debug.sessionId, startsNewSession: startOnGateway || !!debug.continuationNotice,
    personalDebug: personalDebug && (allowTools || runner === 'unconfirmed'),
    checkingSession: runner === 'unconfirmed',
  });
  const galleryChat = active && view === 'conversation'
    && !!deploymentId && !!actor?.workspaceId && !!actor.userId;
  const historyAvailable = (personalDebug || galleryChat) && !!applicationId;
  useEffect(()=>{
    if(historyAvailable && debug.run?.id) void client.invalidateQueries({queryKey:['agent-debug-sessions',applicationId]});
  },[applicationId,historyAvailable,debug.run?.id,debug.run?.status,client]);
  const resetComposer=()=>{files.clear();scriptControl?.reset();changeConversation('');};
  const sessionHistory = historyAvailable ? {open:historyOpen, toggle:()=>{
    if(window.innerWidth<=820) setInspectorOpen(false);
    setHistoryOpen(value=>!value);
  }} : undefined;
  const galleryHeader = fromGallery && !!sessionHistory && !invalidGallery && detail.isSuccess;
  const newSession = () => {
    debug.newSession();
    resetComposer();
    if (window.innerWidth<=1280) setHistoryOpen(false);
  };
  const sendConversation=async()=>{
    const sent=conversationDraft;
    const generation=++draftGeneration.current;
    setConversationDraft('');
    const accepted=await debug.send(sent,files.payload,scriptControl?.mode,scriptControl?.bindFirstSession,
      files.files.length ? files.clearSubmitted : undefined, startOnGateway);
    // Never restore a potentially accepted submission or overwrite a later edit.
    if(accepted===false && generation===draftGeneration.current) setConversationDraft(sent);
  };
  const debugDisabledReason=deploymentId?undefined:dirty?'请先保存当前配置，再发送新的运行。':!savedDraft?.members.every(member=>member.deploymentId)?'请先为每个成员选择模型并保存配置。':undefined;
  const dirtyRef=useRef(dirty);dirtyRef.current=dirty;
  useEffect(()=>{
    const synchronizeApplication=()=>{
      const currentLoc=readStudioLocation(currentPathname(),window.location.search);
      if(currentLoc.route!=='agent')return;
      const params=currentSearchParams();
      const incoming=params.get('application');
      if(!incoming||incoming===applicationId)return;
      if(dirtyRef.current){setPendingApplication(incoming);setPendingNavigation(currentLoc.agentView as AgentView);const previous=new URLSearchParams();if(applicationId)previous.set('application',applicationId);commitStudioLocation(agentHref(view,previous,navigationPage),true);return;}
      const cached=client.getQueryData<AgentApplicationDetail>(['agent-application',incoming]);
      setApplicationId(incoming);setApplicationName(cached?.application.name??'');setDraft(cached?.draft.definition??null);setSavedDraft(cached?.draft.definition??null);setRevision(cached?.draft.revision??0);setSelectedKey(cached?.draft.definition.members[0]?.key);if(cached)onApplicationChange?.(cached.application.name,cached.application.id);
    };
    synchronizeApplication();
    return subscribeLocationChange(synchronizeApplication);
  },[applicationId,client,dirty,onApplicationChange,view,navigationPage]);
  useEffect(()=>{if(detail.data){if(!dirtyRef.current){setApplicationName(detail.data.application.name);setDraft(detail.data.draft.definition);setSavedDraft(detail.data.draft.definition);setRevision(detail.data.draft.revision);}setSelectedKey(current=>current??detail.data.draft.definition.members[0]?.key);onApplicationChange?.(detail.data.application.name,detail.data.application.id);}},[detail.data,onApplicationChange]);
  useEffect(()=>{if(!dirty)return;const prevent=(event:BeforeUnloadEvent)=>{event.preventDefault();};window.addEventListener('beforeunload',prevent);return()=>window.removeEventListener('beforeunload',prevent);},[dirty]);
  const openApplication=(id:string,discard=false)=>{if(dirty&&!discard){setPendingApplication(id);return;}if(discard){dirtyRef.current=false;setPendingApplication(null);setPendingNavigation(null);}const cached=client.getQueryData<AgentApplicationDetail>(['agent-application',id]);setApplicationId(id);setApplicationName(cached?.application.name??'');setDraft(cached?.draft.definition??null);setSavedDraft(cached?.draft.definition??null);setRevision(cached?.draft.revision??0);setSelectedKey(cached?.draft.definition.members[0]?.key);if(cached)onApplicationChange?.(cached.application.name,cached.application.id);performNavigation('preview',{applicationId:id,params:applicationDirectoryParams(),owner:'P04'});};
  const submitCreate = async(value:AgentCreateValue) => {
    if (saving) return;
    const body = createRequestBody(value);
    if (createRequest.current && createRequest.current !== body) createKey.current = clientUuid();
    createRequest.current = body;
    setSaving(true);
    setActionError('');
    try {
      const result = await api<AgentApplicationDetail>('/agent-applications', {
        method:'POST', headers:{'Idempotency-Key':createKey.current}, body,
      });
      client.setQueryData(['agent-application',result.application.id],result);
      await client.invalidateQueries({queryKey:['agent-applications']});
      setCreateValue(emptyCreateValue);
      createKey.current = clientUuid();
      createRequest.current = '';
      openApplication(result.application.id,true);
    } catch (error) {
      setActionError(executionErrorText(error));
    } finally { setSaving(false); }
  };
  const saveDraft=async(_continueToRelease=false):Promise<number|null>=>{
    if(!draft||!applicationId||saving)return null;
    const value = executionFromDefinition(draft);
    const contextError = runtimeSettingError(value, existingContextScope(draft, isolation));
    if (contextError) {setValidationTarget({tab:'config'});setActionError(contextError);return null;}
    const policyError=executionError(value, {existing:true}) ||
      modelRoleError(value.modelRoles,deployments.data && roleChoices(chatDeployments(deployments.data,draft.runtime,isolation)));
    if(policyError){setActionError(policyError);return null;}
    const definition=draft.execution?.modelRoles
      ? {...draft,execution:{...draft.execution,modelRoles:value.modelRoles}}
      : draft;
    const validation=patchAgentDraftSchema.safeParse({definition,...(draft.kind==='multi'?{applicationName}:{})});
    if(!validation.success){
      const issue=validation.error.issues[0];
      const index = issue.path[1] === 'members' && typeof issue.path[2] === 'number' ? issue.path[2] : undefined;
      const member = index === undefined ? undefined : draft.members[index];
      if (member) setSelectedKey(member.key);
      const field = String(index === undefined ? issue.path.at(-1) : issue.path[3]);
      const fields:Record<string,[ConfigTab,string,string?]> = {
        applicationName: ['config','请填写应用名称。','agent-application-name'],
        name: ['config','请填写成员名称。','member-name'],
        role: ['advanced','请填写职责，最多 80 个字符。','member-role'],
        systemPrompt: ['config',`请检查系统提示词，最多 ${AGENT_SYSTEM_PROMPT_LIMIT} 个字符。`,'member-prompt'],
        deploymentId: ['config','请重新选择可用的模型连接。'],
        executionPolicy: ['advanced','请检查上下文阈值、轮次和超时设置。'],
        parameterSettings: ['advanced','请检查模型参数，或恢复默认设置。'],
        contextPolicy: ['advanced','历史上下文配置无效，请检查该配置的原始版本。'],
        skillVersionIds: ['skill','请检查已绑定的技能版本。'],
        mcpConnectionIds: ['mcp','请检查 MCP 连接与工具授权。'],
        knowledgeBindings: ['knowledge','请检查已挂载的知识库版本。'],
      };
      const [tab, message, fieldId] = fields[field] ?? ['config','配置无效，请检查成员信息与执行限制。'];
      setValidationTarget({tab,fieldId});
      setActionError((member ? `第 ${Number(index)+1} 位成员 · ` : '') + message);
      return null;
    }
    setSaving(true);setActionError('');
    try{
      const result=await api<AgentApplicationDetail>(`/agent-applications/${applicationId}/draft`,{method:'PATCH',headers:{'If-Match':String(revision)},body:JSON.stringify(validation.data)});
      setApplicationName(result.application.name);setDraft(result.draft.definition);setSavedDraft(result.draft.definition);setRevision(result.draft.revision);dirtyRef.current=false;
      client.setQueryData(['agent-application',applicationId],result);
      onApplicationChange?.(result.application.name,result.application.id);
      await client.invalidateQueries({queryKey:['agent-applications']});
      setValidationTarget(undefined);
      setNotice('已保存');
      return result.draft.revision;
    } catch (error) {
      const problem = parameterIssue(error);
      if (problem) {
        const member = problem.memberIndex === undefined
          ? draft.members.length === 1 ? draft.members[0] : undefined
          : draft.members[problem.memberIndex];
        if (member) setSelectedKey(member.key);
        setValidationTarget(problem.prompt ? {tab:'config',fieldId:'member-prompt'} : {tab:'advanced'});
        const prefix = member ? `成员「${member.name}」` : '成员';
        setActionError(problem.prompt ? problem.reason :
          `${prefix}的「${problem.label}」设置无效，${problem.reason}。请在高级设置中修改该项或恢复默认，也可以切换模型。`);
      } else setActionError(executionErrorText(error));
      return null;
    } finally {setSaving(false);}
  };
  const changeDraft=(next:AgentDraftDefinition)=>{
    if(draft?.kind==='single'&&next.kind==='multi')setApplicationName('');
    setValidationTarget(undefined);
    setActionError('');
    setDraft(next);
  };
  const enterDebug=()=>performNavigation('conversation');
  const requestDebug=()=>{if(dirtyRef.current)setDebugConfirm(true);else enterDebug();};
  useEffect(()=>{if(!notice)return;const timer=setTimeout(()=>setNotice(''),2500);return()=>clearTimeout(timer);},[notice]);
  useEffect(()=>{
    const guard=(event:Event)=>{const e=event as CustomEvent<{href:string;proceed:()=>void}>;if(!dirtyRef.current)return;const next=readStudioLocation(e.detail.href);const id=new URLSearchParams(e.detail.href.split('?')[1]??'').get('application');if(next.route==='agent'&&id===applicationId&&['orchestration','member'].includes(next.agentView))return;e.preventDefault();setExternalLeave(()=>e.detail.proceed);};
    window.addEventListener('studio:before-navigate',guard);return()=>window.removeEventListener('studio:before-navigate',guard);
  },[applicationId]);
  const actions:FeatureAction[]=[];
  if(view==='applications'||view==='external')actions.push({label:'接入外部 Agent',onClick:()=>setExternalOpen(true),icon:<Link2/>},{label:'创建应用',onClick:()=>navigate('create'),kind:'primary',icon:<Plus/>});
  const inside=applicationViews.includes(view);
  const displayName=editing&&draft?.kind==='single'?draft.members[0]?.name??applicationName:applicationName||detail.data?.application.name||'智能体';
  const appIcon=draft?.kind==='single'?draft.members[0]?.icon:draft?.icon??detail.data?.application.icon;
  const nameField = draft && <ApplicationNameFields name={applicationName} definition={draft} onChange={changeDraft}
    onName={name=>{setApplicationName(name);setActionError('');}}/>;
  const deleteApplication=async(id:string)=>{
    await api(`/agent-applications/${encodeURIComponent(id)}`,{method:'DELETE'});
    client.removeQueries({queryKey:['agent-application',id]});
    if(applicationId===id){setApplicationId(null);setApplicationName('');setDraft(null);setSavedDraft(null);setRevision(0);setSelectedKey(undefined);}
    await Promise.all([
      client.invalidateQueries({queryKey:['agent-applications']}),
      client.invalidateQueries({queryKey:['studio-gallery']}),
      client.invalidateQueries({queryKey:['studio-overview']}),
    ]);
    setNotice('已删除智能体');
  };
  let content:React.ReactNode;
  if(view==='applications'||view==='external')content=<AgentApplicationList key={JSON.stringify([actor?.userId, actor?.workspaceId])} active={active} actor={actor} onNavigate={params=>performNavigation(view,{params})} onEditConnection={item=>{setConnection(item);setExternalOpen(true);}} onCreate={()=>navigate('create')} actions={actions.map(action=><Button key={action.label} variant={action.kind==='primary'?'default':'outline'} onClick={action.onClick}>{action.icon}{action.label}</Button>)} onOpen={openApplication} onDelete={deleteApplication}/>;
  else if(view==='create')content=<AgentApplicationCreate value={createValue} submitting={saving} error={actionError}
    deployments={deployments.data??[]} deploymentsLoading={deployments.isPending} reloadDeployments={()=>void deployments.refetch()}
    deploymentsError={deployments.error?errorText(deployments.error):undefined} isolation={isolation}
    runtimeLoading={runtimeCatalog.isPending} runtimeCatalog={catalog}
    onChange={value=>{setActionError('');setCreateValue(value);}} onSubmit={value=>void submitCreate(value)}
    onCancel={()=>navigate('applications')}/>;
  else if(invalidGallery)content=<AgentDataState state="error" title="体验链接不完整"
    description="请返回 Agent 广场，重新选择已发布的智能体。" action={{label:'返回广场',onClick:()=>onBackToModule?.()}}/>;
  else if(inside&&!applicationId)content=<AgentDataState state="empty" title="先选择一个应用" description="请从列表选择需要编排或调试的应用。" action={{label:'选择应用',onClick:()=>navigate('applications')}}/>;
  else if(inside&&detail.isPending)content=<AgentSkeleton rows={4}/>;
  else if(inside&&detail.isError)content=<StudioQueryError error={detail.error} retry={()=>detail.refetch()} />;
  else if((preview||editing)&&draft)content=null;
  else if(view==='conversation'||view==='mobile-preview')content=(
    <div className={`as-debug-layout${inspectorOpen?'':' as-debug-layout--collapsed'}`}>
      <div className="as-debug-main">
        {historyAvailable && historyOpen && <>
          <button className="as-debug-backdrop" type="button" aria-label="收起历史侧栏" onClick={()=>setHistoryOpen(false)}/>
          <div className="as-debug-history">
            <DebugSessionHistory key={applicationId} applicationId={applicationId} deploymentId={deploymentId} releaseId={releaseId} sessionId={debug.sessionId}
              disabled={debug.submitting || debug.submissionUnknown || debug.closingSandbox || debug.cancelPending}
              onSelect={(id,lastRunId)=>{
                if(id!==debug.sessionId){resetComposer();debug.selectSession(id,lastRunId);} else if(debug.loadError) debug.refresh();
                if(window.innerWidth<=1280)setHistoryOpen(false);
              }}
              onDeleted={id=>{if(id===debug.sessionId)resetComposer();debug.forgetSession(id);}}
              onClose={()=>setHistoryOpen(false)}/>
          </div>
        </>}
        <AgentConversationWorkspace execution={historyAvailable ? debug : undefined} runner={runner} hideModeSwitch
          history={sessionHistory} toolbarInHeader={galleryHeader}
          agentId={applicationId} agentName={displayName} agentGoal={detail.data?.application.goal} agentIcon={appIcon}
          runtime={draft?.runtime ?? 'agentscope'} experienceMode={fromGallery || !!deploymentId}
          state={debug.loading?'loading':debug.loadError?'error':debug.messages.length?'ready':'empty'}
          messages={debug.messages} run={debug.run} progress={debug.progress}
          toolReview={view==='conversation'?debug.toolReview:undefined} sessionId={debug.sessionId??'发送后创建'}
          mode={view==='mobile-preview'?'mobile':'web'} draft={conversationDraft} files={files} scriptControl={scriptControl}
          disabled={Boolean(debugDisabledReason)||debug.submissionUnknown||debug.sessionBusy||debug.loading||Boolean(debug.loadError)}
          disabledReason={debugDisabledReason??debug.continuationNotice} submitting={debug.submitting} cancelPending={debug.cancelPending}
          connectionNotice={debug.reconnecting?'事件连接已断开，正在重新读取持久状态。运行不会因此停止。':undefined}
          error={debug.loadError?conversationLoadError(debug.loadError):debug.error} onModeChange={()=>undefined}
          onDraftChange={changeConversation} onSend={()=>void sendConversation()}
          onSendText={text=>{void debug.send(text,undefined,scriptControl?.mode,scriptControl?.bindFirstSession,undefined,startOnGateway);}}
          onCancel={()=>void debug.cancel()} onRefresh={debug.refresh}
          onNewSession={newSession}
          onReconcile={debug.submissionUnknown?()=>void debug.reconcileSubmission():undefined}/>
      </div>
      {inspectorOpen&&<DebugInspectorPanel runner={runner} run={debug.run} events={debug.events}
        sessionId={debug.sessionId} revision={revision} dirty={dirty} deploymentId={deploymentId}
        runtime={draft?.runtime ?? 'agentscope'} isolation={isolation} closingSandbox={debug.closingSandbox}
        sessionBusy={debug.sessionBusy} submissionUnknown={debug.submissionUnknown} submitting={debug.submitting}
        onRefresh={debug.refresh}
        onCloseSandbox={()=>void debug.closeSandboxSession().then(ok=>{if(ok){changeConversation('');setNotice('会话已关闭');}})}
        onClose={()=>setInspectorOpen(false)}/>}
    </div>
  );
  else if(view==='trace'||view==='context')content=<ExecutionEvidence mode={view} run={debug.run} runs={debug.runs} events={debug.events} loading={debug.loading||debug.eventsLoading} error={debug.eventsError?errorText(debug.eventsError):debug.loadError?errorText(debug.loadError):undefined} onSelectRun={debug.selectRun} onRefresh={debug.refresh} onContext={()=>navigate('context')}/>;
  else if(view==='releases'&&applicationId)content=null;

  else if(view==='tests'&&applicationId)content=<TestWorkspace applicationId={applicationId} onRun={(id,sessionId)=>{if(sessionId){commitStudioLocation('/observability/debug?'+new URLSearchParams({application:applicationId,run:id,session:sessionId}));return;}void api<{items:AgentRunView[]}>(`/agent-applications/${applicationId}/runs`).then(result=>{client.setQueryData(['agent-runs',applicationId],result.items);const run=result.items.find(item=>item.id===id);if(run){debug.selectRun(run);navigate('trace');}else setActionError('未在当前应用最近运行中找到该记录。');}).catch(error=>setActionError(executionErrorText(error)));}}/>;
  else if(view==='skills'||view==='mcp'||view==='memory')content=<RuntimeResources key={view} type={view==='skills'?'skill':view} applicationId={applicationId} definition={draft}/>;
  else content=<AgentSupportingWorkspace view={view} workspaceName={workspaceName} environment={environment} onNavigate={navigate}/>;
  if(!active)return null;
  const memberEditor=draft?<MemberConfiguration saveInHeader isolation={isolation} runtimeCatalog={catalog} applicationId={applicationId} definition={draft} publicationStatus={detail.data?.application.status} applicationNameField={nameField} selectedKey={selectedKey} deployments={deployments.data??[]} deploymentsError={deployments.error?errorText(deployments.error):undefined} deploymentsLoading={deployments.isPending} reloadDeployments={()=>void deployments.refetch()} onSelect={key=>{setSelectedKey(key);setValidationTarget(undefined);}} onChange={changeDraft} onSave={()=>void saveDraft()} saving={saving} dirty={dirty} validationTarget={validationTarget}/>:null;
  const headerSwitcher=!fromGallery?<nav className="as-mode-switcher" aria-label="工作区模式">
    <button type="button" aria-pressed={preview} onClick={()=>navigate('preview')}><GitBranch/>概览</button>
    <button type="button" aria-pressed={editing} onClick={()=>performNavigation('member')}><SlidersHorizontal/>编排</button>
    <button type="button" aria-pressed={view==='conversation'} onClick={requestDebug}><Play/>调试</button>
  </nav>:undefined;
  const closeRelease = (edit=false) => {
    setVersionsOpen(false);
    setReleaseTab('publish');
    if (edit) performNavigation('member');
    else if (view==='releases') performNavigation('preview');
  };
  const headerLeading=<>
    <Button variant="ghost" className="as-header-back" aria-label={fromGallery?'返回 Agent 广场':'返回'}
      onClick={()=>{if(fromGallery&&onBackToModule)onBackToModule();else navigate('applications');}}>
      <ArrowLeft/><span>{fromGallery?'返回 Agent 广场':'返回'}</span>
    </Button>
    {galleryHeader && sessionHistory && <HistoryButton {...sessionHistory}/>}
  </>;
  const headerActions=<>
    {galleryHeader && <NewSessionButton disabled={debug.submitting} onClick={newSession}/>}
    {(view==='conversation'||view==='mobile-preview')&&<Button variant="ghost" className="as-header-ghost" aria-label="执行详情" aria-pressed={inspectorOpen} onClick={()=>{if(window.innerWidth<=820)setHistoryOpen(false);setInspectorOpen(open=>!open);}}>{inspectorOpen?<PanelRightClose/>:<PanelRightOpen/>}<span>执行详情</span></Button>}
    {!fromGallery&&<Button variant="ghost" className="as-header-ghost" aria-label="版本与发布" title="版本与发布" onClick={()=>setVersionsOpen(true)}><Layers/><span>版本与发布</span></Button>}
    {(editing||dirty)&&<>
      <span className="as-header__divider" aria-hidden="true"/>
      <Button variant="default" className="as-header-primary" loading={saving} loadingLabel="保存中…" disabled={saving} onClick={()=>void saveDraft()}><Save/>保存</Button>
    </>}
  </>;
  const headerStatus=editing&&dirty
    ?<span className="as-header-pill as-header-pill--dirty">未保存</span>
    :fromGallery
      ?<><span className="as-header-pill as-header-pill--published">已发布</span>
          {galleryHeader && <SessionBadge sessionId={debug.sessionId}/>}</>
      :view==='conversation'
        ?<span className="as-header-pill">配置 {revision}{debug.run?' · '+runStatusPresentation[debug.run.status].label:''}</span>
        :detail.data?.application.status==='published'
          ?<span className="as-header-pill as-header-pill--published">已发布{detail.data.application.publishedVersion?` v${detail.data.application.publishedVersion}`:''}</span>
          :undefined;
  const body=<><div className="as-route-body">{actionError&&<div className="as-route-warning" role="alert">{actionError}</div>}
    {inside&&draft&&(preview||editing)&&<div className="as-editing-layout" hidden={!preview}>
      <div className="as-canvas-preserved"><AgentOrchestrationWorkspace deployments={deployments.data} resourceLabels={Object.fromEntries((resourceQuery.data??[]).flatMap(item=>[[item.id,item.name],[item.versionId,item.name]]))} compactToolbar mode={canvasMode} onModeChange={setCanvasMode} definition={savedDraft??undefined} templateKey={(savedDraft??draft).templateKey} state="ready" members={(savedDraft??draft).members.map(member=>({...member,modelLabel:deployments.data?.find(model=>model.id===member.deploymentId)?.name,skillCount:member.skillVersionIds.length,mcpCount:member.mcpConnectionIds.length}))} selectedMemberKey={selectedKey} onSelectMember={setSelectedKey}/></div>
    </div>}
    {editing&&draft&&<div className="as-member-page" inert={saving||undefined}>{memberEditor}</div>}
    <div className="as-route-content" hidden={!!draft&&(preview||editing)} inert={saving||undefined}>{content}</div>
  </div>{notice&&<div className="as-save-notice" role="status">{notice}</div>}</>;
  const discard=()=>{dirtyRef.current=false;setDraft(savedDraft);setApplicationName(detail.data?.application.name??'');setCreateValue(emptyCreateValue);};
  return <>{creating?content:inside?<AgentWorkspaceShell title={displayName} avatar={<AgentAvatar icon={appIcon}/>} leading={headerLeading} status={headerStatus} center={headerSwitcher} toolbar={headerActions}>{body}</AgentWorkspaceShell>:(view==='applications'||view==='external')?<section className="agent-studio-feature agent-applications-page"><div className="as-workspace"><main className="as-workspace__main">{body}</main></div></section>:['skills','mcp'].includes(view)?<section className="agent-studio-feature as-resources-page"><div className="as-workspace"><main className="as-workspace__main">{body}</main></div></section>:<AgentStudioFeature view={view} actions={actions} onNavigate={navigate}>{body}</AgentStudioFeature>}
    {active && (externalOpen || view === 'external') && (
      <ExternalAgentDialog draft={connection} onClose={closeExternal} onSaved={savedExternal}
        refreshList={() => void client.invalidateQueries({queryKey:draftKey})} />
    )}
    <Dialog open={versionsOpen || view === 'releases'} onOpenChange={open => { if(!open) closeRelease(); }}>
      <DialogContent className="agent-studio-feature as-version-modal" data-section={releaseTab}>
        <header>
          <DialogTitle><NameText name={displayName} focusable={false}/></DialogTitle>
          <nav aria-label="版本与发布">
            {releaseTabs.map(([key,label]) => (
              <button key={key} type="button" aria-current={key===releaseTab?'page':undefined}
                onClick={()=>setReleaseTab(key)}>{label}</button>
            ))}
          </nav>
          <Button size="icon" variant="ghost" aria-label="关闭版本与发布" onClick={()=>closeRelease()}><X/></Button>
        </header>
        <DialogDescription className="sr-only">发布智能体、查看开放接口、查询和对比历史版本</DialogDescription>
        {applicationId && <ReleaseWorkspace tab={releaseTab} applicationId={applicationId} revision={revision}
          dirty={dirty} savedDraft={savedDraft} applicationName={detail.data?.application.name??displayName}
          savedAt={detail.data?.draft.updatedAt} onEdit={()=>closeRelease(true)}/>}
      </DialogContent>
    </Dialog>
    <Dialog open={debugConfirm} onOpenChange={setDebugConfirm}><DialogContent><DialogTitle>保存修改后调试？</DialogTitle><DialogDescription>调试使用已保存的配置快照。保存后下一轮会使用最新配置，保留当前会话及历史记录。</DialogDescription>{actionError&&<p role="alert">{actionError}</p>}<div className="dialog-actions"><Button disabled={saving} onClick={()=>setDebugConfirm(false)}>取消</Button><Button variant="default" disabled={saving} onClick={()=>void saveDraft().then(value=>{if(value!==null){setDebugConfirm(false);enterDebug();}})}>{saving?'保存中…':'保存并调试'}</Button></div></DialogContent></Dialog>
    <Dialog open={pendingNavigation!==null||pendingApplication!==null||externalLeave!==null} onOpenChange={open=>{if(!open){setPendingNavigation(null);setPendingApplication(null);setExternalLeave(null);}}}><DialogContent><DialogTitle>放弃未保存的修改？</DialogTitle><DialogDescription>已保存配置和历史运行不会受到影响。</DialogDescription><div className="dialog-actions"><Button onClick={()=>{setPendingNavigation(null);setPendingApplication(null);setExternalLeave(null);}}>继续编辑</Button><Button variant="default" onClick={()=>{const next=pendingNavigation,id=pendingApplication,leave=externalLeave;discard();setPendingNavigation(null);setPendingApplication(null);setExternalLeave(null);if(id)openApplication(id,true);else if(next)performNavigation(next);leave?.();}}>放弃修改并离开</Button></div></DialogContent></Dialog>
  </>;
}
