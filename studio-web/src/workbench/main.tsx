import { ObservationWorkspace } from './features/studio/ObservationWorkspace';
import { OfficialDebug } from './features/studio/OfficialDebug';
import { useCallback, useEffect, useRef, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from '@tanstack/react-query';
import { Eye, EyeOff, RefreshCw } from 'lucide-react';
import { useForm } from 'react-hook-form';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, Field, Input } from '../workbench-ui/index';
import { api, ApiError, errorText, type Actor, type Credential, type Deployment, type Provider } from './api';
import { Workbench } from './workbench';
import { PromptTemplates } from './PromptTemplates';
import {homeList} from './features/studio/mobileHomeQueries';
import {skillsQuery,mcpQuery} from './features/studio/resource-workspace/directoryQueries';
import {restoreWorkbench,seedEntry,warmAfterLogin,type Entry} from './features/studio/resourceEntry';
import { AgentSidebar, StudioBrandMark } from './AgentSidebar';
import { Configuration } from './configuration';
import { Records } from './records';
import { useRuns } from './use-runs';
import type { Operation, RunView, Submit } from '@agent-studio/contracts/legacy/index';
import './styles.css';
import { ENABLE_VECTOR } from './features';
import { AgentStudioRoute } from './features/agents';
import type { AgentView } from './features/agents/types';
import { HOME_HREF, agentHref, modelHref, readStudioLocation, studioPages, studioHref, commitStudioLocation, STUDIO_LOCATION_CHANGE, type Route, type StudioPageId } from './routes';
import { StudioHeader, useNarrowViewport } from './features/studio/StudioHeader';
import { StudioPages } from './features/studio/StudioPages';
import { readAppearancePreferences, type AppearancePreferences } from './features/studio/StudioSettings';
import './features/studio/studio.css';
import './layout-v2.css';
import './interactions.css';
import './ui-polish.css';

const initialLocation = () => readStudioLocation(location.hash,location.pathname,ENABLE_VECTOR);
const operationRoute = (operation: Operation): Route => operation === 'chat' ? 'chat' : operation === 'tts' || operation === 'asr' ? 'audio' : operation === 'embedding' || operation === 'rerank' ? 'vector' : operation === 'video' ? 'video' : 'image';
const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, refetchOnWindowFocus: false, staleTime: 10000 } } });

function Login({ onLogin }: { onLogin: (actor?: Actor,entry?:Entry) => void }) {
  const [challenge, setChallenge] = useState<{ challengeId: string; image: string }>();
  const [visible, setVisible] = useState(false);
  const [error, setError] = useState('');
  const [refreshing, setRefreshing] = useState(false);
  const { register, handleSubmit, setValue, formState: { isSubmitting } } = useForm<{ phone: string; password: string; captcha: string }>();
  const refresh = useCallback(async ({ preserveError = false } = {}) => { if (!preserveError) setError(''); setRefreshing(true); setChallenge(undefined); setValue('captcha', ''); try { setChallenge(await api('/auth/captcha')); } catch (err) { setError(errorText(err)); } finally { setRefreshing(false); } }, [setValue]);
  useEffect(() => { document.title='AgentStudio · 智能体工作台'; void refresh(); }, [refresh]);
  return <main className="login-page"><a className="login-brand" href={HOME_HREF}><StudioBrandMark /><strong>AgentStudio</strong><span>智能体工作台</span></a><form className="login-form" onSubmit={handleSubmit(async values => { setError(''); try { const result = await api<{actor?:Actor;entry?:Entry}>('/auth/login/password',{method:'POST',headers:{'X-Studio-Resource-Entry':'1'},body:JSON.stringify({...values,challengeId:challenge?.challengeId})}); setValue('password', ''); onLogin(result.actor,result.entry); } catch (err) { setError(errorText(err)); await refresh({ preserveError: true }); } })}>
    <div className="login-heading"><div className="login-symbol" aria-hidden="true"><StudioBrandMark /></div><div className="login-heading-copy"><h1>登录 AgentStudio</h1><p className="subtitle">构建智能体，验证想法。</p></div></div>
    <div className="stack"><Field label="手机号"><div className="phone-input"><span>+86</span><Input aria-label="手机号" type="tel" inputMode="tel" autoComplete="username" placeholder="请输入手机号" required pattern="1[0-9]{10}" {...register('phone')} /></div></Field>
    <Field label="密码"><div className="password-input"><Input aria-label="密码" type={visible ? 'text' : 'password'} autoComplete="current-password" placeholder="请输入密码" required {...register('password')} /><Button variant="ghost" size="icon" aria-label={visible ? '隐藏密码' : '显示密码'} onClick={() => setVisible(value => !value)}>{visible ? <EyeOff /> : <Eye />}</Button></div></Field>
    <Field label="图形验证码" hint="不区分大小写，有效期 2 分钟。"><div className="captcha-row"><Input aria-label="图形验证码" autoComplete="off" placeholder="输入验证码" maxLength={8} required {...register('captcha')} /><button type="button" className="captcha" aria-label="刷新验证码" disabled={refreshing} onClick={() => void refresh()}>{challenge ? <img src={challenge.image} alt="图形验证码图片" /> : <RefreshCw className={refreshing ? 'spin' : ''} />}</button></div></Field>
    <Button variant="ghost" className="refresh-link" disabled={refreshing} onClick={() => void refresh()}>看不清，换一张</Button><ErrorMessage message={error} /><Button loading={isSubmitting} loadingLabel="正在登录…" variant="default" type="submit" disabled={isSubmitting || !challenge}>{isSubmitting ? '正在登录…' : '登录'}</Button></div>
  </form><p className="login-footer">AgentStudio · 智能体工作台</p></main>;
}

// Keep a visited editor mounted so navigation preserves its unsaved work.
function useVisited(active: boolean) {
  const [visited, setVisited] = useState(active);
  useEffect(() => { if (active) setVisited(true); }, [active]);
  return active || visited;
}

function Studio({ actor, logout, justEntered = false }: { actor: Actor; logout: () => void; justEntered?: boolean }) {
  const client = useQueryClient();
  const [routeLocation, setRouteLocation] = useState(initialLocation);
  const acceptedLocation=useRef(routeLocation.href);
  const {route,page,navigationPage}=routeLocation;
  const agentView=routeLocation.agentView as AgentView;
  const [currentApplication, setCurrentApplication] = useState<{name:string;id:string}|null>(null);
  const onApplicationChange=useCallback((name:string,id:string)=>setCurrentApplication({name,id}),[]);
  const agentNavigation = useRef<((view:AgentView)=>void)|null>(null);
  const registerAgentNavigation = useCallback((handler:((view:AgentView)=>void)|null) => { agentNavigation.current=handler; }, []);
  const narrow=useNarrowViewport();
  const [sidebarOpen,setSidebarOpen]=useState(()=>{const saved=localStorage.getItem('studio:sidebar-open');return saved===null?!matchMedia('(max-width:820px)').matches:saved==='true'&&!matchMedia('(max-width:820px)').matches;});
  const [preferences,setPreferences]=useState(readAppearancePreferences);
  useEffect(()=>{document.documentElement.dataset.studioMotion=preferences.motion?'on':'off';return()=>{delete document.documentElement.dataset.studioMotion;};},[preferences.motion]);
  const changePreferences=(value:AppearancePreferences)=>{setPreferences(value);localStorage.setItem('studio:appearance',JSON.stringify(value));};
  const [notice, setNotice] = useState('');
  const [restore, setRestore] = useState<{ conversationId: string; runs: RunView[]; nonce: number }>();
  const [replay, setReplay] = useState<{ snapshot: Submit; nonce: number }>();
  const [inspect, setInspect] = useState<{ run: RunView; attemptId?: string; nonce: number }>();
  const { runs, upsert, reconnecting } = useRuns();
  const working = ['chat','text','image','audio','video','vector'].includes(route);
  const showModelWorkbench = useVisited(working);
  const showAgentWorkbench = useVisited(route === 'agent');
  const needsModelSettings = working || route === 'models';
  const needsModelFilters = route === 'studio' && page === 'P20' && routeLocation.observationTab === 'usage';
  const providers = useQuery({ queryKey: ['providers'], enabled: needsModelSettings || needsModelFilters, queryFn: () => api<Provider[]>('/providers') });
  const credentials = useQuery({ queryKey: ['credentials'], enabled: needsModelSettings, queryFn: () => api<Credential[]>('/credentials') });
  const deployments = useQuery({ queryKey: ['deployments'], enabled: needsModelSettings || needsModelFilters, queryFn: () => api<Deployment[]>('/deployments') });
  const navigateHref = useCallback((href:string) => {
    const proceed=()=>{const next=readStudioLocation(href,location.pathname,ENABLE_VECTOR);
      commitStudioLocation(next.href);setRouteLocation(next);
      if(matchMedia('(max-width:820px)').matches)setSidebarOpen(false);
    };
    const event=new CustomEvent('studio:before-navigate',{cancelable:true,detail:{href,proceed}});
    if(window.dispatchEvent(event))proceed();
  },[]);
  const navigate = useCallback((next: Route) => navigateHref(modelHref(next==='vector'&&!ENABLE_VECTOR?'chat':next)),[navigateHref]);
  const navigateAgent = useCallback((view:AgentView,params?:URLSearchParams,owner?:StudioPageId) => {
    navigateHref(agentHref(view,params,owner));
  },[navigateHref]);
  const navigatePage=useCallback((target:StudioPageId)=>{
    const item=studioPages.find(candidate=>candidate.id===target);
    if(!item)return;
    const next=readStudioLocation(item.href,'/',ENABLE_VECTOR);
    if(next.route==='agent'&&agentNavigation.current){agentNavigation.current(next.agentView as AgentView);return;}
    navigateHref(item.href);
  },[navigateHref]);
  useEffect(() => {
    const listener=(event?:Event)=>{
      const next=initialLocation();
      const accept=()=>{acceptedLocation.current=next.href;if(next.canonicalHash)history.replaceState(null,'',next.canonicalHash);setRouteLocation(next);};
      // Hash links and browser Back do not pass through navigateHref.
      if(event?.type==='hashchange'&&next.href!==acceptedLocation.current){
        const proceed=()=>{commitStudioLocation(next.href,true);accept();};
        const guard=new CustomEvent('studio:before-navigate',{cancelable:true,detail:{href:next.href,proceed}});
        if(!window.dispatchEvent(guard)){history.pushState(null,'',acceptedLocation.current);return;}
      }
      accept();
    };
    listener();window.addEventListener('hashchange',listener);window.addEventListener(STUDIO_LOCATION_CHANGE,listener);return()=>{window.removeEventListener('hashchange',listener);window.removeEventListener(STUDIO_LOCATION_CHANGE,listener);};
  }, []);
  useEffect(()=>{document.title=`${routeLocation.label} · AgentStudio`;},[routeLocation.label]);
  useEffect(()=>{if(!narrow)localStorage.setItem('studio:sidebar-open',String(sidebarOpen));},[sidebarOpen,narrow]);
  useEffect(()=>{if(narrow)setSidebarOpen(false);},[narrow]);
  useEffect(() => { if (!notice) return; const timeout = setTimeout(() => setNotice(''), 5000); return () => clearTimeout(timeout); }, [notice]);
  const refresh = async () => { await Promise.all(['providers','credentials','deployments'].map(key => client.invalidateQueries({ queryKey:[key] }))); };
  const lastModelRoute=useRef<Route>('chat');if(working)lastModelRoute.current=route as Route;
  const environment=actor.environment==='test'?'测试环境':actor.environment==='production'?'正式环境':'开发环境';
  // 统一顶栏只显示空间和账户；隐藏环境徽标不改变服务端执行模式。
  const topbar={sidebarOpen:true,openSidebar:()=>setSidebarOpen(true),environment:'',mockEnabled:false};
  const prefetchDirectory=(target:StudioPageId)=>{
    if(target==='P13')void client.prefetchQuery(skillsQuery(client));
    if(target==='P15')void client.prefetchQuery(mcpQuery(client));
    if(target==='P18')void client.prefetchQuery(homeList(client));
  };
  const sidebar=<AgentSidebar onDirectoryIntent={prefetchDirectory} page={navigationPage} onNavigate={navigatePage} close={()=>setSidebarOpen(false)} expanded={sidebarOpen} applicationName={currentApplication?.name} applicationHref={currentApplication?agentHref('preview',{application:currentApplication.id}):undefined} onCurrentApplication={()=>agentNavigation.current?.('preview')}/>;
  return <div className={`studio-shell ${sidebarOpen?'studio-sidebar-open':'studio-sidebar-collapsed'} studio-density-${preferences.density} ${preferences.motion?'':'studio-reduced-motion'} ${justEntered?'studio-shell--entering':''}`}>
    {narrow?<Dialog open={sidebarOpen} onOpenChange={setSidebarOpen}><DialogContent className="studio-mobile-sidebar" onOpenAutoFocus={event=>{event.preventDefault();document.querySelector<HTMLAnchorElement>('.studio-mobile-sidebar .studio-sidebar-brand>a')?.focus();}}><DialogTitle className="sr-only">工作台导航</DialogTitle><DialogDescription className="sr-only">选择页面后关闭侧边栏；不会停止正在运行的任务。</DialogDescription>{sidebar}</DialogContent></Dialog>:sidebar}
    <div className="studio-workspace"><StudioHeader actor={actor} page={page} routeLocation={routeLocation} sidebarOpen={sidebarOpen} toggleSidebar={()=>setSidebarOpen(value=>!value)} logout={logout} onNavigate={navigatePage} onHref={navigateHref}/>
      <div className="studio-page-viewport">
        {showModelWorkbench && <div className="studio-model-host" hidden={!working}><div className="workbench-host"><Workbench modalities={<nav className="studio-modality-tabs" aria-label="模型实验类型">{([['chat','语言'],['text','视觉'],['image','图像'],['audio','音频'],['video','视频']] as const).map(([id,label])=><button type="button" key={id} aria-current={route===id?'page':undefined} onClick={()=>navigate(id)}>{label}</button>)}</nav>} route={lastModelRoute.current} visible={working} isAdmin={actor.role==='admin'} sidebarOpen environment="" onOpenSidebar={()=>setSidebarOpen(true)} role={actor.role==='admin'?'管理员':'成员'} mockEnabled={false} deployments={deployments.data ?? []} credentials={credentials.data ?? []} providers={providers.data ?? []} runs={runs} upsert={upsert} reconnecting={reconnecting} notify={setNotice} restore={restore} replay={replay} inspect={inspect} onConfigure={() => navigate('models')} /></div></div>}
        {(route === 'prompts'||route==='models') && <section className="studio-legacy-resource-host"><div>{route==='prompts'?<PromptTemplates actor={actor} topbar={topbar}/>:<Configuration topbar={topbar} actor={actor} providers={providers.data ?? []} credentials={credentials.data ?? []} deployments={deployments.data ?? []} refresh={refresh} notify={setNotice} />}</div></section>}
        <ObservationWorkspace active={route==='studio'&&page==='P20'} location={routeLocation} onHref={navigateHref} records={(recordRoute,options)=><Records {...options} topbar={topbar} route={recordRoute} providers={providers.data ?? []} credentials={credentials.data ?? []} deployments={deployments.data ?? []} notify={setNotice} onRestore={(id, loaded) => { upsert(loaded); setRestore({ conversationId:id, runs:loaded, nonce:Date.now() }); navigate('chat'); }} onReplay={snapshot => { setReplay({ snapshot, nonce:Date.now() }); navigate(snapshot.operation === 'chat' ? 'text' : snapshot.operation === 'tts' || snapshot.operation === 'asr' ? 'audio' : snapshot.operation === 'embedding' || snapshot.operation === 'rerank' ? 'vector' : snapshot.operation === 'video' ? 'video' : 'image'); }} onInspect={(run, attemptId) => { upsert([run]); setInspect({ run, attemptId, nonce:Date.now() }); navigate(ENABLE_VECTOR||!['embedding','rerank'].includes(run.snapshot.operation)?operationRoute(run.snapshot.operation):'text'); }}/>}/>
        <StudioPages page={page} active={route==='studio'&&page!=='P20'} deployments={deployments.data??[]} onNavigate={navigatePage} onHref={navigateHref} preferences={preferences} onPreferences={changePreferences}/>
        {showAgentWorkbench && <div className="agent-workbench-host" hidden={route !== 'agent'}><AgentStudioRoute active={route==='agent'} sidebarOpen openSidebar={() => setSidebarOpen(true)} view={agentView} navigationPage={navigationPage} onBackToModule={()=>navigateHref(studioHref(navigationPage))} onViewChange={navigateAgent} workspaceName={actor.workspaceName} environment={environment} onApplicationChange={onApplicationChange} registerNavigation={registerAgentNavigation}/></div>}
      </div>{(providers.error || credentials.error || deployments.error) && <div className="connection-error" role="alert">配置加载失败：{errorText(providers.error ?? credentials.error ?? deployments.error)} <Button variant="ghost" onClick={() => void refresh()}>重新加载</Button></div>}
    </div>{notice && <div className="toast" role="status">{notice}</div>}
  </div>;
}
function App() {
  const client = useQueryClient();
  const actor = useQuery({queryKey:['actor'],queryFn:({signal})=>restoreWorkbench(client,signal)});
  const [entering, setEntering] = useState<{ workspaceName?: string; fading?: boolean } | null>(null);
  const [justEntered, setJustEntered] = useState(false);
  const enterTimers = useRef<number[]>([]);
  const clearEnterTimers = useCallback(() => { enterTimers.current.forEach(id => window.clearTimeout(id)); enterTimers.current = []; }, []);
  useEffect(() => clearEnterTimers, [clearEnterTimers]);
  const endSession = useCallback(() => { clearEnterTimers(); setEntering(null); setJustEntered(false); void client.cancelQueries(); client.setQueryData(['actor'], null); history.replaceState(null,'',HOME_HREF); client.removeQueries({ predicate: query => query.queryKey[0] !== 'actor' }); }, [clearEnterTimers, client]);
  useEffect(() => { window.addEventListener('studio:session-expired', endSession); return () => window.removeEventListener('studio:session-expired', endSession); }, [endSession]);
  const handleLogin = useCallback((authenticated?: Actor, entry?: Entry) => {
    history.replaceState(null, '', HOME_HREF);
    const commit = () => {
      if (authenticated) {
        if (entry && entry.actor.userId === authenticated.userId && entry.actor.workspaceId === authenticated.workspaceId) seedEntry(client, entry);
        client.setQueryData(['actor'], authenticated);
        if (!entry) warmAfterLogin(client, authenticated);
      } else {
        void client.invalidateQueries({ queryKey: ['actor'] });
      }
    };
    const reduced = typeof matchMedia !== 'undefined' && matchMedia('(prefers-reduced-motion: reduce)').matches;
    if (reduced) { commit(); return; }
    if (authenticated) {
      if (entry && entry.actor.userId === authenticated.userId && entry.actor.workspaceId === authenticated.workspaceId) seedEntry(client, entry);
      else warmAfterLogin(client, authenticated);
    }
    clearEnterTimers();
    setEntering({ workspaceName: authenticated?.workspaceName });
    enterTimers.current.push(
      window.setTimeout(() => setEntering(current => current ? { ...current, fading: true } : null), 620),
      window.setTimeout(() => { setJustEntered(true); setEntering(null); commit(); }, 820),
      window.setTimeout(() => setJustEntered(false), 1400),
    );
  }, [clearEnterTimers, client]);
  if (entering) return <main className={`login-entering ${entering.fading ? 'is-fading' : ''}`} role="status" aria-busy="true"><div className="login-entering-card"><div className="login-entering-mark" aria-hidden="true"><StudioBrandMark /></div><strong>正在进入工作台</strong><span>{entering.workspaceName || 'AgentStudio'}</span><div className="login-entering-bar"><i /></div></div></main>;
  if (actor.isPending) return <div className="boot-state" role="status" aria-busy="true">正在验证登录状态…</div>;
  if(actor.isError&&!(actor.error instanceof ApiError&&actor.error.status===401))return <main className="boot-state auth-error"><ErrorMessage message={'登录状态验证失败：'+errorText(actor.error)}/><Button loading={actor.isFetching} loadingLabel="验证中…" onClick={()=>void actor.refetch()}>重新验证</Button></main>;
  if (!actor.data) return <Login onLogin={handleLogin} />;
  return <Studio key={`${actor.data.userId}:${actor.data.workspaceId}`} actor={actor.data} logout={endSession} justEntered={justEntered} />;
}

declare global { interface Window { __aiStudioRoot?:Root } }
const root=window.__aiStudioRoot??createRoot(document.getElementById('root')!);
window.__aiStudioRoot=root;
root.render(<QueryClientProvider client={queryClient}><App /></QueryClientProvider>);
