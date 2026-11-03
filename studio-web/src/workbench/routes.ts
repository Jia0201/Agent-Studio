export type Route = 'chat' | 'prompts' | 'text' | 'image' | 'audio' | 'video' | 'vector' | 'models' | 'history' | 'usage' | 'agent';

export type AppRoute = Route | 'studio' | 'debug';
export type StudioPageId = 'P00' | 'P01' | 'P02' | 'P03' | 'P04' | 'P05' | 'P06' | 'P07' | 'P08' | 'P09' | 'P10' | 'P11' | 'P12' | 'P13' | 'P14' | 'P15' | 'P16' | 'P17' | 'P18' | 'P19' | 'P20' | 'P21' | 'P22' | 'P23' | 'P25' | 'P26' | 'P27' | 'P28' | 'prompts';
export type StudioPage = { id: StudioPageId; label: string; group: string; href: string; navigation?: boolean; parent?: StudioPageId; route?: AppRoute; agentView?: string };
export type ObservationTab='agents'|'debug'|'models'|'usage';
export type StudioLocation = { route: AppRoute; page: StudioPageId; navigationPage: StudioPageId; label: string; group: string; href: string; agentView: string; observationTab?:ObservationTab; canonicalHash?: string };

// 页面身份与兼容地址集中维护；不在导航中保存模型能力或业务配置。
export const studioPages: StudioPage[] = [
  { id:'P00',label:'首页',group:'工作台',href:'#/home',navigation:true },
  { id:'P01',label:'Agent 广场',group:'体验',href:'#/explore/agents',navigation:true },
  { id:'P03',label:'模型广场',group:'体验',href:'#/playground/chat',route:'chat',navigation:true },
  { id:'P17',label:'智能体验',group:'体验',href:'#/experience',navigation:true },
  { id:'P04',label:'Agent 操场',group:'建设',href:'#/agents',route:'agent',agentView:'applications',navigation:true },
  { id:'P26',label:'模板中心',group:'建设',href:'#/templates',navigation:true },
  { id:'P18',label:'AI 对话首页',group:'建设',href:'#/mobile-home',navigation:true },
  { id:'P25',label:'卡片配置',group:'建设',href:'#/cards',navigation:true },
  { id:'P13',label:'Skills',group:'资源',href:'#/skills',route:'agent',agentView:'skills',navigation:true },
  { id:'P15',label:'MCP 管理',group:'资源',href:'#/mcp',route:'agent',agentView:'mcp',navigation:true },
  { id:'prompts',label:'提示词模板',group:'资源',href:'#/prompts',route:'prompts',navigation:true },
  { id:'P19',label:'模型管理',group:'资源',href:'#/models',route:'models',navigation:true },
  { id:'P10',label:'记忆',group:'资源',href:'#/memory',parent:'P04' },
  { id:'P22',label:'知识服务',group:'资源',href:'#/knowledge',navigation:true },
  { id:'P20',label:'观测中心',group:'观测与管理',href:'#/observability',navigation:true },
  { id:'P23',label:'租户与空间',group:'观测与管理',href:'#/spaces',navigation:true },
  { id:'P28',label:'系统设置',group:'观测与管理',href:'#/settings',navigation:true },
  { id:'P02',label:'应用详情',group:'体验',href:'#/explore/agents/detail',parent:'P01' },
  { id:'P05',label:'Agent 协作',group:'建设',href:'#/agents/orchestration',route:'agent',agentView:'orchestration',parent:'P04' },
  { id:'P06',label:'成员配置',group:'建设',href:'#/agents/members',route:'agent',agentView:'member',parent:'P04' },
  { id:'P07',label:'对话调试',group:'建设',href:'#/agents/debug',route:'agent',agentView:'conversation',parent:'P04' },
  { id:'P08',label:'运行记录',group:'建设',href:'#/agents/trace',route:'agent',agentView:'trace',parent:'P04' },
  { id:'P09',label:'上下文检查',group:'建设',href:'#/agents/context',route:'agent',agentView:'context',parent:'P04' },
  { id:'P11',label:'测试对比',group:'建设',href:'#/agents/tests',route:'agent',agentView:'tests',parent:'P04' },
  { id:'P12',label:'版本',group:'建设',href:'#/agents/releases',route:'agent',agentView:'releases',parent:'P04' },
  { id:'P14',label:'Skill 包编辑',group:'资源',href:'#/skills/edit',route:'agent',agentView:'skills',parent:'P13' },
  { id:'P16',label:'MCP 工具',group:'资源',href:'#/mcp/tools',route:'agent',agentView:'mcp',parent:'P15' },
  { id:'P21',label:'外部 Agent',group:'建设',href:'#/agents/external',route:'agent',agentView:'external',parent:'P04' },
  { id:'P27',label:'结果卡片编辑',group:'建设',href:'#/cards/edit',parent:'P25' },
];

const extraRoutes: StudioPage[] = [
  {id:'P05',label:'预览',group:'建设',href:'#/agents/overview',route:'agent',agentView:'preview',parent:'P04'},
  {id:'P20',label:'Debug',group:'观测与管理',href:'#/observability/debug',route:'debug'},
  {id:'P04',label:'创建应用',group:'建设',href:'#/agents/new',route:'agent',agentView:'create'},
  {id:'P17',label:'手机预览',group:'建设',href:'#/agents/preview',route:'agent',agentView:'mobile-preview',parent:'P04'},
  {id:'P08',label:'执行链路',group:'观测与管理',href:'#/observability/agents/trace',route:'agent',agentView:'trace',parent:'P20'},
  {id:'P09',label:'上下文检查',group:'观测与管理',href:'#/observability/agents/context',route:'agent',agentView:'context',parent:'P20'},
  {id:'P17',label:'发布体验',group:'体验',href:'#/explore/agents/preview',route:'agent',agentView:'mobile-preview',parent:'P01'},
  {id:'P07',label:'对话体验',group:'体验',href:'#/explore/agents/chat',route:'agent',agentView:'conversation',parent:'P01'},
  {id:'P08',label:'运行记录',group:'体验',href:'#/explore/agents/trace',route:'agent',agentView:'trace',parent:'P01'},
  {id:'P09',label:'上下文检查',group:'体验',href:'#/explore/agents/context',route:'agent',agentView:'context',parent:'P01'},
  ...([['text','视觉实验'],['image','图像实验'],['audio','音频实验'],['video','视频实验'],['vector','向量实验']] as const).map(([route,label])=>({id:'P03' as const,label,group:'体验',href:`#/playground/${route}`,route})),
  {id:'P20',label:'历史记录',group:'观测与管理',href:'#/observability/history',route:'history'},
  {id:'P20',label:'用量统计',group:'观测与管理',href:'#/observability/usage',route:'usage'},
];
const destinations = [...studioPages,...extraRoutes];
export const HOME_HREF = '#/home';
type RouteQuery = URLSearchParams | Record<string,string>;
function withQuery(href:string, query:RouteQuery = {}) {
  const params=new URLSearchParams(query);
  // view 是旧路由的页面选择器，新路由由路径表达，不能与路径冲突。
  params.delete('view');
  return `${href}${params.size?`?${params}`:''}`;
}
export function studioHref(page:StudioPageId, query?:RouteQuery) {
  return withQuery(studioPages.find(item=>item.id===page)!.href,query);
}
export function agentHref(view:string, query?:RouteQuery, navigationPage?:StudioPageId) {
  if(view==='mobile-preview')return withQuery('#/experience',query);
  const scoped=destinations.find(item=>item.agentView===view&&item.parent===navigationPage);
  if(scoped)return withQuery(scoped.href,query);
  if(view==='memory')return withQuery('#/memory',query);
  return withQuery(view==='settings'?studioHref('P28'):destinations.find(item=>item.agentView===view)?.href??studioHref('P04'),query);
}
export function modelHref(route:Route) {
  return destinations.find(item=>item.route===route)?.href??HOME_HREF;
}
export function readStudioLocation(hash: string, pathname = '/', vectorEnabled = false): StudioLocation {
  const [path, query = ''] = hash.replace(/^#\/?/,'').split('?');
  const key = (path || pathname.replace(/^\//,'')).replace(/\/+$/,'');
  const params = new URLSearchParams(query);
  let target = key==='agent'&&params.get('view')==='memory'?studioPages.find(item=>item.id==='P10'):key==='agent'
    ? destinations.find(item=>item.href===agentHref(params.get('view')??'applications'))
    : destinations.find(item=>item.href===`#/${key}`)||studioPages.find(item=>item.id===key)||destinations.find(item=>item.route===key);
  if(!target&&key==='history')target=destinations.find(item=>item.route==='history');if(!target&&key==='usage')target=destinations.find(item=>item.route==='usage');
  if(!target){target=studioPages[0];for(const name of [...params.keys()])params.delete(name);}
  if(target.route==='vector'&&!vectorEnabled)target=studioPages.find(item=>item.id==='P03')!;
  if(target.agentView==='mobile-preview') {const href=withQuery('#/experience',params);return {route:'studio',page:'P17',navigationPage:'P17',label:'智能体验',group:'体验',href,agentView:'applications',...(hash===href?{}:{canonicalHash:href})};}
  const observation=target.id==='P20'||target.parent==='P20';
  const observationTab:ObservationTab=target.route==='history'?'models':target.route==='usage'?'usage':target.route==='debug'||target.parent==='P20'?'debug':(['agents','debug','models','usage'].includes(params.get('tab')??'')?params.get('tab') as ObservationTab:'agents');
  const observationPath=observationTab==='debug'?'#/observability/debug':observationTab==='models'?'#/observability/history':observationTab==='usage'?'#/observability/usage':'#/observability';
  const href=withQuery(observation?observationPath:target.href,params);
  if(observation)return {route:'studio',page:'P20',navigationPage:'P20',label:'观测中心',group:'观测与管理',href,agentView:'applications',observationTab,...(hash===href?{}:{canonicalHash:href})};
  return {route:target.route??'studio',page:target.id,navigationPage:target.parent??target.id,label:target.label,group:target.group,href,agentView:target.agentView??'applications',...(hash===href?{}:{canonicalHash:href})};
}

export function activeStudioNavigation(page: StudioPageId): StudioPageId {
  return studioPages.find(item=>item.id===page)?.parent??page;
}

/** One URL commit per navigation. Replacements notify React just like hash navigation. */
export const STUDIO_LOCATION_CHANGE = 'studio:location-change';
export function commitStudioLocation(href:string, replace=false) {
  if(replace)window.history.replaceState(null,'',href);
  else if(window.location.hash!==href)window.location.hash=href;
  window.dispatchEvent(new Event(STUDIO_LOCATION_CHANGE));
}
