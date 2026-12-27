// Development-only component preview. No application login, remote API, or real writes.
import { useState } from 'react';
import { createRoot } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { PanelLeft, Settings, House } from 'lucide-react';
import { AgentSidebar } from '@/layout/AgentSidebar';
import { useNarrowViewport } from '@/layout/StudioHeader';
import { propose, startSession, resolveTurn } from './fixture';
import type { Command, Mode, Session } from '@/features/studio/builder/session';
import { AgentApplicationCreate, blankApplication, type AgentCreateValue } from '@/features/agents/components/ApplicationCreate';
import { initialExecution, withExecution } from '@/features/agents/creation/execution';
import type { Deployment } from '@/shared/api/client';
import { FALLBACK_RUNTIMES } from '@/shared/api/runtimeApi';
import { StudioHome } from '@/features/studio/StudioHome';
import { StudioSettings } from '@/features/settings/StudioSettings';
import type { RuntimeResource } from '@/features/agents/components/ResourceBinding';
import { Button } from '@/shared/ui';
import '@/entries/workbench/styles';
import '@/features/agents/styles/agents.css';

const client = new QueryClient({ defaultOptions: { queries: { retry:false, staleTime:Infinity } } });
client.setQueryData(['actor'], { userId:'preview-builder', workspaceId:'example' });
const resources = [['skill','客服回答规范'], ['skill','订单信息提取'], ['mcp','订单查询'], ['mcp','物流查询'], ['memory','服务偏好']]
  .map(([type,name],i) => ({ type:type as RuntimeResource['type'],name,id:'resource-'+i,versionId:'revision-'+i,currentRevision:1 }));
const templates = [
  ['customer_service','售后服务助手','查询订单进度，回答退换货和售后政策问题。'],
  ['knowledge','企业知识问答','根据内部资料回答员工问题，并列出信息来源。'],
  ['business','经营数据分析','对比业务指标，提炼变化趋势和异常原因。'],
  ['general','会议纪要助手','从会议记录中提取结论、行动项和负责人。'],
].map(([category,name,description],i) => ({ id:String(i),versionId:'v1', document:{ category,name,description,goal:description,definition:{members:[{}]} } }));
const models = ['Qwen','DeepSeek'].map((name,i) => ({id:String(i),name,config:{model:i?'deepseek-chat':'qwen-plus',capabilities:{operations:['chat']}}}));
const preview = new URLSearchParams(location.search);
const example = startSession('smart', '创建一个支持订单和物流查询的客服 Agent，回答时说明信息来源。');
example.draft.deploymentId = models[0].id;
example.draft.skillVersionIds = [resources[0].versionId];
const team = {
  ...initialExecution(), mode: 'plan', collaboration:'teams',
  members: [
    { id:'product', name:'产品经理', role:'梳理业务需求与验收标准', deploymentId:'0' },
    { id:'architect', name:'架构师', role:'设计接口与数据结构', deploymentId:'1' },
    { id:'qa', name:'测试工程师', role:'评审方案并编写用例', deploymentId:'0' },
  ],
} as const;
const isolation = preview.get('isolation') === 'execution' ? 'execution' : 'off';
const initial = blankApplication(null, isolation);
const project: AgentCreateValue = {
  name:'研发项目组', goal:'完成订单管理系统的设计与开发',
  definition:withExecution({
    kind:'multi', templateKey:'supervisor', runtime:'agentscope',
    members:[{ ...initial.definition.members[0], name:'项目负责人', deploymentId:'1',
      systemPrompt:'你是项目负责人。根据用户需求拆分任务，让相关成员讨论并交叉审核。汇总交付成果，标出尚待确认的事项。' },
      ...team.members.map(member=>({key:'member_'+member.id,name:member.name,role:member.role,systemPrompt:member.role,
        deploymentId:member.deploymentId,skillVersionIds:[],mcpConnectionIds:[]}))],
  },{...team, members:[...team.members]}),
};
const request = startSession('smart', '创建一个研发项目组，使用计划执行和 AI Teams，动态调整计划，共享进度并互审。');
request.draft.deploymentId = '1';
request.draft.execution = { ...request.draft.execution!, members:[...team.members] };
const initialSession = preview.get('view') === 'plan' ? request : preview.get('view') === 'builder'
  ? propose(example, '关联订单查询和物流查询', resources) : undefined;

const sessions = new Map<string, Session>();
if (initialSession) sessions.set(initialSession.id, initialSession);
let preference: Mode = 'smart';
const platformAdmin = preview.get('role') !== 'member';
let compression = {enabled:true,revision:0};
const triggers = ['agentscope','google-adk','pi','agentscope'].map((runtime,i) => ({
  id:String(i),runtime,sessionId:'session-demo-'+i,runId:'run-demo-'+i,
  status:['running','succeeded','failed','cancelled'][i],
  triggeredAt:`2026-12-22T10:0${4-i}:01Z`,finishedAt:i ? `2026-12-22T10:0${4-i}:10Z` : null,
}));
const options = {
  models: models.map(m => ({id: m.id, name: m.name, model: m.config.model,
    runtimes:m.id === '0' ? ['agentscope'] : ['agentscope','pi','google-adk']})),
  defaultDeploymentId: models[0].id,
};
function builderSession(id: string, init?: RequestInit) {
  const saved = sessions.get(id);
  if (!init?.body) return Response.json(saved ?? {}, {status: saved ? 200 : 404});
  const body = JSON.parse(String(init.body)) as Command & { revision: number };
  const before = saved && 'draft' in body && body.draft ? { ...saved, draft: body.draft } : saved;
  let next: Session;
  if (body.action === 'start') {
    next = { ...startSession(body.mode, body.input, resources), id, builderDeploymentId: body.builderDeploymentId };
    next.draft.deploymentId = options.defaultDeploymentId;
    next.draft.runtime = 'agentscope';
    preference = body.mode;
  } else if (!before) return Response.json({}, {status: 404});
  else if (body.action === 'message') next = propose(before, body.input, resources);
  else if (body.action === 'mode') {
    next = { ...before, mode: body.mode };
    preference = body.mode;
  } else if (body.action === 'save') {
    next = { ...before, saved: before.draft, undo: undefined, application: { application: { id: 'demo' } } as Session['application'] };
  } else if (body.action === 'edit') next = { ...before, undo: undefined };
  else next = resolveTurn(before, body.action === 'approve' ? 'applied' : body.action === 'reject' ? 'rejected' : 'undone');
  if (body.action === 'start' || body.action === 'message') {
    const environment = {environment: isolation === 'execution' ? 'execution' : 'sandbox', runner: 'harness'};
    const records = ['accepted','runtime','submitted','model','reply','sandbox_closed','validated']
      .map((step,i) => ({step, at:new Date(Date.UTC(2026,11,15,1,2,3+i)).toISOString(),
        ...(step === 'runtime' ? environment : {})}));
    Object.assign(next.turns.at(-1)!, environment, {records});
  }
  next.revision = body.revision + 1;
  next.lastRequestKey = new Headers(init.headers).get('Idempotency-Key') ?? undefined;
  sessions.set(id, next);
  return Response.json(next);
}

window.fetch = async (url, init) => {
  const path = String(url).replace(/^\/api/, '');
  if (path === '/agent-runtime/api/v1/runtimes') return Response.json({
    ...FALLBACK_RUNTIMES, sessionIsolation:preview.get('isolation') ?? 'off',
    runtimes:FALLBACK_RUNTIMES.runtimes.map(runtime => ({...runtime,enabled:true,available:true,status:'ready'})),
  });
  if (path === '/agent-builder/builtin') return Response.json({
    name: '创建助手', version: '预览版', engine: '示例数据', systemPrompt: '协助整理用户的创建需求。',
    tools: ['更新示例草稿'], activity: [], ...options,
  });
  if (path === '/agent-builder/sessions') return Response.json({
    items: [...sessions.values()].reverse().map(s => ({
      id: s.id, revision: s.revision, mode: s.mode, name: s.draft.name, updatedAt: '2026-12-13T10:00:00Z',
    })), preference, ...options, sandboxMode:preview.get('isolation') === 'execution' ? 'execution' : undefined,
  });
  if (path.startsWith('/agent-builder/sessions/')) return builderSession(path.split('/').pop()!, init);
  if (path === '/me/contexts') return Response.json({platformAdmin,currentWorkspaceId:'example',items:[]});
  if (path === '/settings/hooks/context-compaction') {
    if (!platformAdmin) return Response.json({code:'PLATFORM_ADMIN_REQUIRED'},{status:403});
    if (init?.method === 'PUT') {
      const body = JSON.parse(String(init.body));
      if (body.revision !== compression.revision) return Response.json({code:'HOOK_REVISION_CONFLICT'},{status:409});
      compression = {enabled:body.enabled,revision:compression.revision+1};
    }
    return Response.json({...compression,records:triggers});
  }
  if (path === '/me') return Response.json({id:'preview-builder',displayName:'预览用户',phone:'',avatar:null,role:'member',workspace:{id:'example',name:'示例空间'}});
  if (path === '/agent-resources') return Response.json({ items: resources });
  if (path === '/deployments') return Response.json(models);
  if (path.includes('section=totals')) return Response.json({applications:{total:6,published:4,draft:2},cards:{total:3,published:2}});
  if (path.includes('section=activity')) return Response.json({ recentRuns:[
    { id:'run1',input:'查询退换货规则',applicationName:'售后服务助手',status:'succeeded',createdAt:'2026-12-13T03:26:00Z',durationMs:1250 },
    { id:'run2',input:'汇总本周销售数据',applicationName:'经营数据分析',status:'succeeded',createdAt:'2026-12-13T02:15:00Z',durationMs:2350 },
  ]});
  if (path.includes('mobile_home')) return Response.json({items:[{publishedVersionId:'1'},{publishedVersionId:null}]});
  if (path.includes('application_template')) return Response.json({items:templates});
  if (path.startsWith('/agent-applications') && init?.body) {
    const data = JSON.parse(String(init.body));
    return Response.json({application:{id:'demo'},draft:{revision:1,definition:data.definition ?? {members:[{}]}}});
  }
  return Response.json({message:'仅预览创建助手与内置智能体页面。'},{status:404});
};

function Preview() {
  const [page, setPage] = useState(['builtin-agents','hooks'].includes(preview.get('tab') ?? '') ? 'P28' :
    ['create', 'team'].includes(preview.get('view') ?? '') ? 'P04' : 'P00');
  const [draft, setDraft] = useState<AgentCreateValue>(preview.get('view') === 'team' ? project :
    initial);
  const settings = page === 'P28';
  const [closed, setClosed] = useState(false);
  const [tip, setTip] = useState('');
  const narrow = useNarrowViewport();
  function go(page: string) {
    if (page === 'P00' || page === 'P28' || page === 'P04' || page.startsWith('/agents')) {
      const url = new URL(location.href);
      if (page === 'P28') url.searchParams.set('tab','builtin-agents');
      else url.searchParams.delete('tab');
      if (page === 'P04' || page.startsWith('/agents')) url.searchParams.set('view','create');
      else url.searchParams.delete('view');
      history.replaceState(null,'',url);
      setPage(page.startsWith('/agents') ? 'P04' : page); setTip('');
    } else setTip('本预览仅演示首页、对话创建、操场创建和系统设置。');
  }
  return <div className={'studio-shell ' + (closed ? 'studio-sidebar-collapsed' : 'studio-sidebar-open')}>
    {!narrow && <AgentSidebar page={page as 'P28'|'P04'|'P00'} expanded={!closed} onNavigate={go} close={() => setClosed(true)}/>}
    <div className="studio-workspace">
      <header className="studio-topbar">
        {!narrow && <Button variant="ghost" size="icon" aria-label="折叠侧栏" onClick={() => setClosed(v=>!v)}><PanelLeft/></Button>}
        <div className="studio-breadcrumb"><strong>工作台</strong><span>/</span>{settings?'系统设置':page==='P04'?'Agent 操场':'首页'}</div>
        <div className="studio-header-spacer"/>
        {narrow && <Button size="sm" variant="ghost" onClick={() => go(page === 'P04' ? 'P00' : 'P04')}>{page === 'P04' ? '首页' : '操场创建'}</Button>}
        <span style={{fontSize:12,color:'#6b7580'}}>交互预览 · 示例数据</span>
        <Button variant="ghost" size="icon" aria-label={settings?'查看首页':'查看内置智能体'} onClick={() => go(settings?'P00':'P28')}>
          {settings ? <House/> : <Settings/>}
        </Button>
      </header>
      {tip && <button style={{padding:8,background:'#fff6df'}} onClick={() => setTip('')}>{tip}　关闭</button>}
      <div className="studio-page-viewport">
        <div className="studio-home-host" hidden={page!=='P00'}>
          <StudioHome previewOnly={preview.get('view') !== 'workspace'} initialSession={initialSession} active={page==='P00'} deployments={[]} onNavigate={go} onHref={go}/>
        </div>
        {page === 'P04' && <div className="agent-workbench-host">
          <AgentApplicationCreate previewOnly value={draft} deployments={models as Deployment[]} isolation={isolation}
            onChange={setDraft} onSubmit={() => {}} onCancel={() => {setDraft(initial);go('P00');}}/>
        </div>}
        {settings && <StudioSettings/>}
      </div>
    </div>
  </div>;
}
createRoot(document.getElementById('root')!).render(<QueryClientProvider client={client}><MemoryRouter><Preview/></MemoryRouter></QueryClientProvider>);
