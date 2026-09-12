import { useCallback, useEffect, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider, useQuery, useQueryClient } from '@tanstack/react-query';
import { Eye, EyeOff, RefreshCw } from 'lucide-react';
import { useForm } from 'react-hook-form';
import { Button, ErrorMessage, Field, Input } from '../../../packages/ui/index';
import { api, errorText, post, type Actor, type Credential, type Deployment, type Provider } from './api';
import { Workbench } from './workbench';
import { UserMenu } from './UserMenu';
import { PromptTemplates } from './PromptTemplates';
import { Sidebar } from './Sidebar';
import { Configuration } from './configuration';
import { Records } from './records';
import { useRuns } from './use-runs';
import type { Operation, RunView, Submit } from '../../../packages/contracts/index';
import './styles.css';
import { ENABLE_VECTOR } from './features';
import { WorkbenchTopbar } from './WorkbenchTopbar';
import type { Route } from './routes';

const allRoutes: { id: Route; label: string }[] = [{ id:'chat',label:'语言模型' },{ id:'text',label:'视觉模型' },{ id:'image',label:'图像编辑' },{ id:'audio',label:'音频编辑' },{ id:'video',label:'视频编辑' },{ id:'prompts',label:'提示词' },{ id:'models',label:'模型配置' },{ id:'history',label:'历史记录' },{ id:'usage',label:'统计' },{ id:'agent',label:'Agent Studio' },{ id:'vector',label:'向量' }];
const routes = allRoutes.filter(route => ENABLE_VECTOR || route.id !== 'vector');
const initialRoute = (): Route => routes.find(route => route.id === (location.hash.slice(1).replace(/^\//,'') || location.pathname.slice(1)))?.id ?? 'chat';
const operationRoute = (operation: Operation): Route => operation === 'chat' ? 'chat' : operation === 'tts' || operation === 'asr' ? 'audio' : operation === 'embedding' || operation === 'rerank' ? 'vector' : operation === 'video' ? 'video' : 'image';
const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, refetchOnWindowFocus: false, staleTime: 10000 } } });

function Login({ onLogin }: { onLogin: () => void }) {
  const [challenge, setChallenge] = useState<{ challengeId: string; image: string }>();
  const [visible, setVisible] = useState(false);
  const [error, setError] = useState('');
  const [refreshing, setRefreshing] = useState(false);
  const { register, handleSubmit, setValue, formState: { isSubmitting } } = useForm<{ phone: string; password: string; captcha: string }>();
  const refresh = useCallback(async () => { setRefreshing(true); setChallenge(undefined); setValue('captcha', ''); try { setChallenge(await api('/auth/captcha')); } catch (err) { setError(errorText(err)); } finally { setRefreshing(false); } }, [setValue]);
  useEffect(() => { void refresh(); }, [refresh]);
  return <main className="login-page"><a className="login-brand" href="#chat">AI Studio<span>模型实验工作台</span></a><form className="login-form" onSubmit={handleSubmit(async values => { setError(''); try { await post('/auth/login/password', { ...values, challengeId: challenge?.challengeId }); setValue('password', ''); onLogin(); } catch (err) { setError(errorText(err)); await refresh(); } })}>
    <div className="login-heading"><div><h1>登录 AI Studio</h1><p className="subtitle">连接模型，验证想法。</p></div><div className="login-symbol" aria-hidden="true">∴</div></div>
    <div className="stack"><Field label="手机号"><div className="phone-input"><span>+86</span><Input aria-label="手机号" type="tel" inputMode="tel" autoComplete="username" placeholder="请输入手机号" required pattern="1[0-9]{10}" {...register('phone')} /></div></Field>
    <Field label="密码"><div className="password-input"><Input aria-label="密码" type={visible ? 'text' : 'password'} autoComplete="current-password" placeholder="请输入密码" required {...register('password')} /><Button variant="ghost" size="icon" aria-label={visible ? '隐藏密码' : '显示密码'} onClick={() => setVisible(value => !value)}>{visible ? <EyeOff /> : <Eye />}</Button></div></Field>
    <Field label="图形验证码" hint="不区分大小写，有效期 2 分钟。"><div className="captcha-row"><Input aria-label="图形验证码" autoComplete="off" placeholder="输入验证码" maxLength={8} required {...register('captcha')} /><button type="button" className="captcha" aria-label="刷新验证码" disabled={refreshing} onClick={() => void refresh()}>{challenge ? <img src={challenge.image} alt="图形验证码图片" /> : <RefreshCw className={refreshing ? 'spin' : ''} />}</button></div></Field>
    <Button variant="ghost" className="refresh-link" disabled={refreshing} onClick={() => void refresh()}>看不清，换一张</Button><ErrorMessage message={error} /><Button variant="default" type="submit" disabled={isSubmitting || !challenge}>{isSubmitting ? '正在登录…' : '登录'}</Button><p className="hint center">仅限已开通的工作空间成员使用</p></div>
  </form><p className="login-footer">AI Studio V1 · 厂商 API 模型实验平台</p></main>;
}

function Studio({ actor, logout }: { actor: Actor; logout: () => void }) {
  const client = useQueryClient();
  const [route, setRoute] = useState<Route>(initialRoute);
  const [sidebarOpen,setSidebarOpen]=useState(()=>{const saved=localStorage.getItem('studio:sidebar-open');return saved===null?!matchMedia('(max-width:840px)').matches:saved==='true';});
  const [notice, setNotice] = useState('');
  const [restore, setRestore] = useState<{ conversationId: string; runs: RunView[]; nonce: number }>();
  const [replay, setReplay] = useState<{ snapshot: Submit; nonce: number }>();
  const [inspect, setInspect] = useState<{ run: RunView; attemptId?: string; nonce: number }>();
  const { runs, upsert, reconnecting } = useRuns();
  const providers = useQuery({ queryKey: ['providers'], queryFn: () => api<Provider[]>('/providers') });
  const credentials = useQuery({ queryKey: ['credentials'], queryFn: () => api<Credential[]>('/credentials') });
  const deployments = useQuery({ queryKey: ['deployments'], queryFn: () => api<Deployment[]>('/deployments') });
  const navigate = useCallback((next: Route) => { if(next==='vector'&&!ENABLE_VECTOR)next='chat'; location.hash = next; setRoute(next); if(matchMedia('(max-width:840px)').matches)setSidebarOpen(false); }, []);
  useEffect(() => { const listener = () => setRoute(initialRoute()); window.addEventListener('hashchange', listener); return () => window.removeEventListener('hashchange', listener); }, []);
  useEffect(() => { if (!ENABLE_VECTOR && location.hash.replace(/^#\/?/, '') === 'vector') history.replaceState(null, '', '/#chat'); }, []);
  useEffect(()=>{localStorage.setItem('studio:sidebar-open',String(sidebarOpen));},[sidebarOpen]);
  useEffect(() => { if (!notice) return; const timeout = setTimeout(() => setNotice(''), 5000); return () => clearTimeout(timeout); }, [notice]);
  const refresh = async () => { await Promise.all(['providers','credentials','deployments'].map(key => client.invalidateQueries({ queryKey:[key] }))); };
  const working = ['chat','text','image','audio','video','vector'].includes(route);
  const environment=actor.environment==='test'?'测试环境':actor.environment==='production'?'正式环境':'开发环境';
  const topbar={sidebarOpen,openSidebar:()=>setSidebarOpen(true),environment,mockEnabled:actor.mockEnabled};
  return <div className={`shell ${sidebarOpen?'sidebar-open':'sidebar-closed'}`}><Sidebar route={route} routes={routes} navigate={navigate} close={()=>setSidebarOpen(false)} userMenu={<UserMenu compact logout={logout}/>}/>
    <div className="workspace"><div className="page-viewport"><div className="workbench-host" hidden={!working}><Workbench route={working ? route : 'chat'} visible={working} isAdmin={actor.role==='admin'} sidebarOpen={sidebarOpen} onOpenSidebar={()=>setSidebarOpen(true)} environment={environment} role={actor.role==='admin'?'管理员':'成员'} mockEnabled={actor.mockEnabled} deployments={deployments.data ?? []} credentials={credentials.data ?? []} providers={providers.data ?? []} runs={runs} upsert={upsert} reconnecting={reconnecting} notify={setNotice} restore={restore} replay={replay} inspect={inspect} onConfigure={() => navigate('models')} /></div>
    {route === 'prompts' && <PromptTemplates actor={actor} topbar={topbar}/>}
    {route === 'models' && <Configuration topbar={topbar} actor={actor} providers={providers.data ?? []} credentials={credentials.data ?? []} deployments={deployments.data ?? []} refresh={refresh} notify={setNotice} />}
    {(route === 'history' || route === 'usage') && <Records topbar={topbar} route={route} providers={providers.data ?? []} credentials={credentials.data ?? []} deployments={deployments.data ?? []} notify={setNotice} onRestore={(id, loaded) => { upsert(loaded); setRestore({ conversationId:id, runs:loaded, nonce:Date.now() }); navigate('chat'); }} onReplay={snapshot => { setReplay({ snapshot, nonce:Date.now() }); navigate(snapshot.operation === 'chat' ? 'text' : snapshot.operation === 'tts' || snapshot.operation === 'asr' ? 'audio' : snapshot.operation === 'embedding' || snapshot.operation === 'rerank' ? 'vector' : snapshot.operation === 'video' ? 'video' : 'image'); }} onInspect={(run, attemptId) => { upsert([run]); setInspect({ run, attemptId, nonce:Date.now() }); navigate(ENABLE_VECTOR||!['embedding','rerank'].includes(run.snapshot.operation)?operationRoute(run.snapshot.operation):'text'); }} />}
    {route === 'agent' && <section className="simple-page"><WorkbenchTopbar {...topbar} modes={<div className="topbar-label">Agent Studio <span className="badge">预览</span></div>}/><div className="empty-state"><p>Agent Studio 将在后续版本开放。</p></div></section>}
    </div>{(providers.error || credentials.error || deployments.error) && <div className="connection-error" role="alert">配置加载失败：{errorText(providers.error ?? credentials.error ?? deployments.error)} <Button variant="ghost" onClick={() => void refresh()}>重新加载</Button></div>}</div>{notice && <div className="toast" role="status">{notice}</div>}</div>;
}

function App() {
  const actor = useQuery({ queryKey:['actor'], queryFn:() => api<Actor>('/auth/me') });
  const client = useQueryClient();
  const endSession = useCallback(() => { void client.cancelQueries(); client.setQueryData(['actor'], null); history.replaceState(null,'','/#chat'); client.removeQueries({ predicate: query => query.queryKey[0] !== 'actor' }); }, [client]);
  useEffect(() => { window.addEventListener('studio:session-expired', endSession); return () => window.removeEventListener('studio:session-expired', endSession); }, [endSession]);
  if (actor.isPending) return <div className="boot-state" role="status">正在连接工作空间…</div>;
  if (!actor.data) return <Login onLogin={() => { void client.invalidateQueries({ queryKey:['actor'] }); }} />;
  return <Studio actor={actor.data} logout={endSession} />;
}

declare global { interface Window { __aiStudioRoot?:Root } }
const root=window.__aiStudioRoot??createRoot(document.getElementById('root')!);
window.__aiStudioRoot=root;
root.render(<QueryClientProvider client={queryClient}><App /></QueryClientProvider>);
