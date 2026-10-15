
/* Agent Studio complete UI. Extends the supplied offline prototype; no backend calls.
   Original page IDs and domain data are preserved; P24 remains removed from navigation.
   Sample content is explicitly labeled. Missing usage/health values are never invented. */
const PAGE_DESCRIPTIONS={
 P01:'发现并使用当前项目中已发布的应用。',P02:'查看应用能力、访问范围与固定发布版本。',
 P03:'选择模型、调整参数，在同一工作区比较回答。',P04:'创建和管理 Agent 应用，配置成员协作与运行方式。',
 P05:'定义可委派关系；实际执行路径由每次运行决定。',P06:'编辑成员职责、提示词、模型参数与授权资源。',
 P07:'在测试会话中验证应用行为，并检查每一步调用。',P08:'沿实际调用树查看动作、时间与输入输出。',
 P09:'检查这一次模型调用实际提供的请求结构与消息来源。',P10:'按作用范围管理记忆，并保留独立的修订版本。',
 P11:'验证业务用例中的必要调用、禁止调用与返回行为。',P12:'管理不可变发布快照；新会话使用当前发布入口。',
 P13:'集中管理可复用的指令、业务规则与输出约定。',P14:'编辑 SKILL.md，预览内容并保存新的资源版本。',
 P15:'管理源数据连接、工具目录与独立的连接健康状态。',P16:'校验工具参数，查看 Schema 与脱敏响应示例。',
 P17:'左侧体验应用，右侧查看执行链路、动作摘要和工具结果。',P18:'配置用户首页的内容、入口与展示方式，实时查看效果。',
 P19:'管理厂商连接、模型目录与受限凭据引用。',P20:'在同一处查看应用运行、模型调用和可核对的记录。',
 P21:'接入已有 Agent 服务，保留输入、输出与观测边界。',P22:'连接已有知识服务，统一管理检索入口与访问范围。',
 P23:'管理项目空间与角色边界；所有记录均为本地示例。',P25:'管理业务结果卡片，预览、编辑、保存版本与发布。',
 P26:'从已有业务结构出发，创建适合当前项目的应用。',P27:'配置卡片字段与表现，确认预览后再发布版本。',P28:'调整此工作台的显示偏好与本地数据设置。'
};
ICONS.home='<path d="m3 10 9-7 9 7v10H3V10Z"/><path d="M9 20v-7h6v7"/>';
ICONS.bell='<path d="M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4"/>';
ICONS.settings='<path d="m10 3-.8 2.4-2.5 1.4-2.5-.5L2 10l1.8 1.9v2.8L2 16.6l2.2 3.7 2.5-.5 2.5 1.4L10 23h4l.8-1.8 2.5-1.4 2.5.5 2.2-3.7-1.8-1.9v-2.8L22 10l-2.2-3.7-2.5.5-2.5-1.4L14 3h-4Z" transform="translate(1 0) scale(.91)"/><circle cx="12" cy="12" r="3"/>';
ICONS.monitor='<rect x="2" y="3" width="20" height="14" rx="2"/><path d="M8 21h8M12 17v4"/>';
ICONS.mic='<rect x="9" y="2" width="6" height="13" rx="3"/><path d="M5 10v2a7 7 0 0 0 14 0v-2M12 19v3M8 22h8"/>';
ICONS.spark='<path d="m12 2 2.6 7.4L22 12l-7.4 2.6L12 22l-2.6-7.4L2 12l7.4-2.6L12 2Z"/>';
ICONS.chart='<path d="M5 20V11M12 20V4M19 20V8" stroke-width="2.6"/>';
ICONS.upsmall='<path d="m7 14 5-5 5 5"/>';
const BRAND_MARK='<span class="brand-mark" aria-hidden="true"><svg viewBox="0 0 28 28"><g fill="currentColor"><rect x="3" y="3" width="12" height="7" rx="3.5" transform="rotate(42 9 6.5)"/><rect x="17" y="3" width="7" height="12" rx="3.5" transform="rotate(42 20.5 9)"/><rect x="13" y="18" width="12" height="7" rx="3.5" transform="rotate(42 19 21.5)"/><rect x="4" y="13" width="7" height="12" rx="3.5" transform="rotate(42 7.5 19)"/></g></svg></span>';
pageInfo.P00=['首页','工作台'];pageInfo.P26=['模板中心','建设'];pageInfo.P27=['卡片编辑','建设'];pageInfo.P28=['系统设置','管理'];
delete pageInfo.P24;delete V.P24;
navGroups.splice(0,navGroups.length,
 ['', [['P00','home','首页']]],
 ['体验',[['P01','grid','Agent 广场'],['P03','chat','模型广场'],['P17','phone','智能体验']]],
 ['建设',[['P04','network','Agent 操场'],['P26','layers','模板中心'],['P18','panel','首页配置'],['P25','grid','卡片配置']]],
 ['资源',[['P13','skill','Skills'],['P15','plug','MCP 管理'],['P19','model','模型管理'],['P10','memory','记忆'],['P22','book','知识服务']]],
 ['观测与管理',[['P20','activity','观测中心'],['P23','users','租户与空间'],['P28','settings','系统设置']]]);
const TEMPLATES=[
 {id:'after-sales',name:'售后服务助手',desc:'订单与物流按需协作，保留查询来源。',icon:'chat',tint:'green',tags:['客服','成员协作'],kind:'自主团队',goal:FIXTURES.apps[0].goal},
 {id:'document',name:'文档问答助手',desc:'基于授权文档回答问题，并附来源。',icon:'file',tint:'purple',tags:['知识','问答'],kind:'单 Agent',goal:FIXTURES.apps[1].goal},
 {id:'review',name:'材料校验流程',desc:'核对字段与材料，展示明确的校验结果。',icon:'checkfile',tint:'orange',tags:['业务','校验'],kind:'单 Agent',goal:FIXTURES.apps[2].goal},
 {id:'blank',name:'空白助手',desc:'从一个明确的目标开始配置应用。',icon:'code',tint:'blue',tags:['自定义','起步'],kind:'单 Agent',goal:''}
];
const MODULE_DEFAULTS=[
 {id:'orders',name:'订单查询',desc:'查询当前用户授权的订单',icon:'package',tint:'green',enabled:true},
 {id:'logistics',name:'物流进度',desc:'核对运单轨迹与数据来源',icon:'truck',tint:'purple',enabled:true},
 {id:'questions',name:'售后问答',desc:'根据业务规则解答服务问题',icon:'chat',tint:'orange',enabled:true},
 {id:'guide',name:'服务指南',desc:'查看常用服务和操作说明',icon:'book',tint:'blue',enabled:true}
];
function ensureDesignData(){
 const d=S.data;
 d.cards ||= clone(CARD_TEMPLATES).map(c=>({...c,draft:1,tone:c.id==='tpl-logistics'?'green':c.id==='tpl-order'?'blue':'neutral',mappings:c.fields.map((f,i)=>({label:f,path:['order_id','status','updated_at','tracking_id','source'][i]||'source'})),snapshots:[]}));
 d.homePresets ||= clone(HOME_CONFIGS);
 Object.assign(d.experience,{description:d.experience.description??'查询订单、核对物流，获得有依据的服务答复。',welcome:d.experience.welcome??'有什么可以帮您？',heroVisible:d.experience.heroVisible??true,background:d.experience.background??'轻浅',modules:d.experience.modules??clone(MODULE_DEFAULTS),sections:d.experience.sections??[{id:'shortcuts',name:'快捷服务入口',enabled:true},{id:'questions',name:'推荐问题',enabled:true},{id:'recent',name:'最近使用',enabled:true}],visibility:d.experience.visibility??'全部成员',guide:d.experience.guide??true});
 d.uiSettings ||= {density:'舒适',motion:true,projectName:'零售服务项目',name:'项目建设者',notifications:true};
}
ensureDesignData();S.committed=clone(S.data);
Object.assign(S,{homeTab:'页面布局',previewDevice:'桌面端',inspectorTab:'执行链路',selectedCard:'tpl-logistics',templateCategory:'全部',settingsTab:'基本设置',homeQuickInput:'',phoneRun:clone(FIXTURES.run),phoneMessages:[{text:FIXTURES.run.input,answer:ruleFor(FIXTURES.run.input).answer,card:true}],phoneVersion:S.data.release});
if(pageInfo[location.hash.slice(1)])S.page=location.hash.slice(1);else S.page='P00';
function selectedCard(){return S.data.cards.find(c=>c.id===S.selectedCard)||S.data.cards[0];}
function tintForApp(a){return a.id==='after-sales'?'green':a.id==='document'?'purple':a.id==='review'?'orange':'blue';}
function resourceIcon(name,tint='neutral',cls=''){return `<span class="resource-icon tint-${tint} ${cls}">${icon(name)}</span>`;}
function switchControl(key,value,label){return `<button type="button" class="switch" role="switch" aria-checked="${!!value}" aria-label="${esc(label)}" data-action="design-switch" data-key="${esc(key)}"></button>`;}
function sectionHeading(title,sub='',action=''){return `<div class="section-heading"><div><h2>${title}</h2>${sub?`<p>${sub}</p>`:''}</div>${action}</div>`;}
function timeLocal(){return new Date().toLocaleString('zh-CN',{hour12:false});}
const oldRenderNav=renderNav;
renderNav=function(){
 let p=S.page;if(p==='P02')p='P01';if(['P05','P06','P07','P11','P12','P21'].includes(p))p='P04';if(['P08','P09'].includes(p))p='P20';if(p==='P14')p='P13';if(p==='P16')p='P15';if(p==='P27')p='P25';
 $('#navigation').innerHTML=navGroups.map(([g,items])=>`<div class="nav-group">${g?`<div class="nav-label">${g}</div>`:''}${items.map(([id,ic,l])=>`<a href="#${id}" class="nav-link ${p===id?'active':''}" ${p===id?'aria-current="page"':''} title="${l}">${icon(ic)}<span>${l}</span>${id==='P04'?`<span class="nav-end">${S.data.apps.length}</span>`:''}</a>`).join('')}</div>`).join('');
};
const oldRender=render;
render=function(){
 ensureDesignData();oldRender();
 document.body.classList.toggle('compact-density',S.data.uiSettings.density==='紧凑');
 document.body.classList.toggle('no-motion',!S.data.uiSettings.motion);
 document.body.dataset.route=S.page;
 if(S.page==='P00')$('#main').classList.add('dashboard-page');

 $('.workspace-text strong').textContent=S.data.uiSettings.projectName;
 const statusEl=$('[data-design-dirty]');if(statusEl)statusEl.innerHTML=S.dirty?badge('有未保存修改','warn'):badge('已保存草稿');
 const recent=$('.recent-table');if(recent)$$('.name-cell .resource-icon',recent).forEach((el,i)=>el.classList.add('tint-'+['green','orange','purple'][i%3]));
};
const originalSaveAll=saveAll;
saveAll=function(){
 if(S.dirtyDomains.has('cards')){
  S.data.cards.forEach(c=>{const old=S.committed.cards?.find(o=>o.id===c.id);if(old&&JSON.stringify(old)!==JSON.stringify(c)){c.draft=(old.draft||1)+1;c.updated=timeLocal();c.status=c.publishedVersion?'有新草稿':'草稿';}});
 }
 originalSaveAll();
};
const originalSaveDraft=saveDraft;
saveDraft=function(show=true){
 if(S.dirtyDomains.has('experience')&&(!S.data.experience.title?.trim()||S.data.experience.title.length>64)){
  if($('#modal').open)closeModal(true);S.page='P18';S.homeTab='页面布局';render();fieldError('experience-title','请输入 1–64 个字符的首页标题。');notify('首页标题需要修正，当前内容已保留。');return false;
 }
 if(S.dirtyDomains.has('cards')&&S.data.cards.some(c=>!c.name.trim()||c.name.length>64)){
  if($('#modal').open)closeModal(true);S.page='P27';render();notify('卡片名称必须为 1–64 个字符。');return false;
 }
 return originalSaveDraft(show);
};
/* Shared app cards and application sub-navigation */
appCard=function(a,action='edit-app'){
 const col=tintForApp(a);
 return `<article class="app-card" data-row data-kind="${esc(a.kind)}" data-status="${esc(a.status)}"><div class="card-top">${resourceIcon(a.icon==='network'?'chat':a.icon||'network',col)}${badge(a.version?'已发布':'草稿',a.version?'ok':'')}</div><h2>${esc(a.name)}</h2><p>${esc(a.goal)}</p><div class="card-tags"><span>${esc(a.kind)}</span><span>·</span><span>${esc(a.mode)}</span><span>· ${a.members} 个成员</span></div><div class="card-bottom"><span>${a.version?esc(a.version):'未发布'}${action==='edit-app'?` <span class="muted">/ 草稿 d${a.draft}</span>`:''}</span>${btn(action==='open-app'?'打开应用':'编辑应用',action,{icon:'arrow',data:`data-id="${a.id}"`})}</div></article>`;
};
appHeader=function(current){return `<header class="page-head app-heading"><div class="head-title">${resourceIcon('network',tintForApp(activeApp()))}<div class="page-title-copy"><h1>${esc(activeApp().name)}</h1></div></div><div class="head-actions">${draftStatus()}${btn('保存草稿','save-draft',{icon:'check',cls:current==='成员'?'primary':''})}${current!=='调试'?goBtn('运行调试','P07',current==='成员'?'':'primary','play'):''}</div></header><nav class="tabs app-nav" aria-label="应用内导航">${[['P05','协作关系'],['P06','成员配置'],['P07','运行调试'],['P11','测试与对比'],['P12','版本与发布']].map(([p,l])=>`<a href="#${p}" class="${S.page===p?'active':''}" ${S.page===p?'aria-current="page"':''}>${l}</a>`).join('')}</nav>`;};
function tinyTemplate(t){return `<article class="small-template"><div class="small-template-top">${resourceIcon(t.icon,t.tint)}<h3>${esc(t.name)}</h3></div><p>${esc(t.desc)}</p><div class="mini-tags">${t.tags.map(x=>`<span>${x}</span>`).join('')}</div>${btn(t.id==='blank'?'创建应用':'使用模板','use-design-template',{data:`data-id="${t.id}"`})}</article>`;}
function chatPreview(){return `<div class="mini-chat"><div class="mini-chat-head">${resourceIcon('chat','green')}<strong>售后服务助手</strong>${badge('已发布','ok')}</div><div class="mini-chat-body"><div class="mini-bubble">您好，有什么可以帮您？</div><div class="mini-questions"><span>订单查询</span><span>物流进度</span><span>服务说明</span></div><div class="mini-chat-compose"><span>输入您的问题…</span>${icon('arrow')}</div></div></div>`;}
V.P00=()=>{
 const d=S.data,apps=d.apps,published=apps.filter(a=>a.version).length;
 const quick=[
  ['首页配置','配置用户首页内容与布局','panel','P18',[[d.homePresets.length,'首页模板'],[d.experience.revision,'草稿版本'],[d.homePresets.filter(p=>p.h5&&p.h5!=='未连接').length,'H5 配置']]],
  ['卡片配置','管理各类业务结果卡片','grid','P25',[[d.cards.length,'卡片模板'],[d.cards.filter(c=>c.status==='已发布').length,'已发布'],[d.cards.filter(c=>c.status!=='已发布').length,'待完善']]],
  ['Agent 操场','构建、配置与调试应用','play','P04',[[apps.length,'我的应用'],[published,'已发布','text-green'],[apps.length-published,'草稿']]],
  ['运行观测','查看执行结果与调用记录','activity','P20',[[(S.localRuns?.length||0)+3,'示例记录'],[2,'工具调用'],['—','真实用量']]]
 ];
 return `<section class="dashboard-hero"><div class="hero-soft-light"></div><h1>从一个想法，构建你的专属 Agent</h1><p>连接模型、知识与工具，让业务想法成为可运行的应用。</p><form class="hero-prompt" data-form="quick-create">${ib('plus','create-app','新建应用')}<input aria-label="描述应用需求" placeholder="例如：创建一个售后咨询助手，查询订单和物流" value="${esc(S.homeQuickInput)}" data-quick-input>${ib('sliders','open-quick-options','选择创建方式')}<button type="submit" class="primary" aria-label="从需求创建草稿">${icon('arrow')}</button></form><div class="hero-suggestions">${[['售后服务助手','after-sales'],['文档问答助手','document'],['材料校验流程','review'],['从空白开始','blank']].map(([n,id])=>btn(n,'use-design-template',{data:`data-id="${id}"`})).join('')}</div><div class="hero-objects" aria-hidden="true"><i></i><i></i><i>${icon('spark')}</i></div></section>
 <section class="quick-grid">${quick.map(([title,desc,ic,p,stats])=>`<article class="quick-card"><button class="quick-card-head" data-action="go" data-page="${p}">${resourceIcon(ic)}<span><strong>${title}</strong><small>${desc}</small></span>${icon('chevron')}</button><div class="quick-stats">${stats.map(([num,l,c=''])=>`<div><b class="${c}">${num}</b><span>${l}</span></div>`).join('')}</div></article>`).join('')}</section>
 <section class="home-middle"><div>${sectionHeading('精选模板','从业务结构出发，快速开始配置。',goBtn('查看全部','P26','text-button','arrow'))}<div class="small-template-grid">${TEMPLATES.map(tinyTemplate).join('')}</div></div><aside class="featured-preview">${sectionHeading('模板预览','',goBtn('开始体验','P17','text-button','arrow'))}${chatPreview()}</aside></section>
 <section class="recent-table">${sectionHeading('最近的 Agent','继续完善或使用你的应用。',goBtn('查看全部','P04','text-button','arrow'))}${table(['名称','类型','状态','更新时间','操作'],apps.slice(0,4).map(a=>[nameCell(a.name,a.goal,a.icon,'edit-app',`data-id="${a.id}"`),esc(a.kind),badge(a.status,a.version?'ok':''),esc(a.updated.split(' ').slice(-1)[0]),ib('more','app-menu','应用操作',`data-id="${a.id}"`)]))}</section><div class="home-footer">当前项目 · ${esc(d.uiSettings.projectName)}　/　示例数据，未连接真实服务</div>`;
};
V.P26=()=>heading('模板中心',btn('从空白创建','create-app',{cls:'primary',icon:'plus'}))+`<div class="toolbar">${search('搜索模板名称、用途…',S.query.P26||'')}${segment(['全部','客服','知识','业务'],S.templateCategory,'design-template-category')}<span class="grow"></span><span class="small muted">应用模板 · ${TEMPLATES.length} 个</span></div><div class="card-grid" data-list>${TEMPLATES.map(t=>`<article class="app-card" data-row data-category="${t.tags[0]}"><div class="card-top">${resourceIcon(t.icon,t.tint)}${badge(t.kind)}</div><h2>${t.name}</h2><p>${t.desc}</p><div class="card-tags">${t.tags.map(x=>badge(x)).join('')}</div><div class="card-bottom"><span>本地配置模板</span><div class="row">${btn('预览','template-details',{data:`data-id="${t.id}"`,cls:'text-button'})}${btn('使用模板','use-design-template',{data:`data-id="${t.id}"`,cls:'text-button',icon:'arrow'})}</div></div></article>`).join('')}</div>${listFooter(TEMPLATES.length)}`;
/* Concrete result-card content derived from the supplied order fixtures. */
function resultCard(type='物流信息卡',tone='green',config=null){
 const name=config?.name||type;
 const header=type.includes('订单')?{icon:'package',title:'订单 B',sub:'订单查询结果',state:'运输中'}:type.includes('列表')?{icon:'list',title:'查询结果',sub:'相关业务信息',state:'2 条结果'}:{icon:'truck',title:'订单 B · 物流信息',sub:'运单 DEMO-B',state:'运输中'};
 let body='';
 if(type.includes('列表'))body=`<div class="result-list-row">${icon('package')}<strong>订单 B</strong><span>运输中</span></div><div class="result-list-row">${icon('truck')}<strong>运单 DEMO-B</strong><span>到达转运中心</span></div>`;
 else if(type.includes('订单'))body=`<div class="result-facts"><div><label>订单号</label><strong>B</strong></div><div><label>订单状态</label><strong>运输中</strong></div><div><label>数据来源</label><strong>订单系统 · 示例</strong></div><div><label>更新时间</label><strong>未提供</strong></div></div>`;
 else body=`<div class="logistics-steps"><div class="logistics-step"><strong>已获取订单信息</strong><small>订单系统 · 示例数据</small></div><div class="logistics-step"><strong>到达转运中心</strong><small>最新已提供轨迹 · 时间未提供</small></div></div>`;
 if(config?.mappings?.length){body+=`<div class="result-facts" style="margin-top:13px">${config.mappings.slice(0,4).map(m=>`<div><label>${esc(m.label)}</label><strong>${esc(({order_id:'B',status:'运输中',tracking_id:'DEMO-B',source:'本地示例',updated_at:'未提供'})[m.path]||'待映射')}</strong></div>`).join('')}</div>`;}
 return `<section class="business-result" aria-label="${esc(name)}预览"><div class="result-header">${resourceIcon(header.icon,tone)}<div><div class="result-title">${config?esc(config.name):header.title}</div><div class="result-subtitle">${header.sub}</div></div>${badge(header.state,tone==='green'?'ok':tone==='blue'?'blue':'')}</div><div class="result-body">${body}</div><div class="result-footer">来源：本地固定示例　·　不代表实时状态</div></section>`;
}
businessCard=function(kind='物流信息卡'){return `<div style="margin:13px 0">${resultCard(kind,kind.includes('订单')?'blue':kind.includes('列表')?'neutral':'green')}</div>`;};
/* Home-page editor and H5 registry. */
function desktopHomePreview(e=S.data.experience){
 const mods=(e.modules||MODULE_DEFAULTS).filter(m=>m.enabled);
 return `<div class="desktop-home-preview"><div class="preview-brand">${BRAND_MARK}${esc(e.title||'智能服务')}<span class="avatar">S</span></div>${e.heroVisible!==false?`<div class="preview-hero" style="${e.background==='纯白'?'background:#fff':''}"><h2>${esc(e.welcome||'有什么可以帮您？')}</h2><p>${esc(e.description||'')}</p><div class="preview-prompt">${icon('plus')}<span>输入您的问题，开始一次对话</span><span class="arrow-round">${icon('arrow')}</span></div></div>`:''}
 ${(e.sections||[]).filter(s=>s.enabled).map(s=>s.id==='shortcuts'?`<div class="preview-services">${mods.map(m=>`<div class="preview-service">${resourceIcon(m.icon,m.tint)}<strong>${esc(m.name)}</strong><small>${esc(m.desc)}</small></div>`).join('')}</div>`:s.id==='questions'?`<div class="preview-subheading">推荐问题</div>${[e.question||'订单 B 物流停了，帮我看看。','订单 A 到了吗？'].map((q,i)=>`<div class="preview-list-card">${resourceIcon(i?'truck':'chat',i?'blue':'green')}<div><strong>${esc(q)}</strong><small>从一个具体问题开始</small></div>${icon('arrow')}</div>`).join('')}`:`<div class="preview-subheading">最近使用</div><table class="preview-mini-table"><thead><tr><th>服务</th><th>数据来源</th><th>状态</th></tr></thead><tbody><tr><td>订单 B 查询</td><td>订单系统 · 示例</td><td>${badge('已完成','ok')}</td></tr><tr><td>物流进度核对</td><td>物流服务 · 示例</td><td>${badge('示例记录')}</td></tr></tbody></table>`).join('')}</div>`;
}
function editorPreview(){return `<aside class="editor-preview-wrap ${S.previewDevice==='手机端'?'compact-preview':''}"><div class="preview-window-top"><i></i><i></i><i></i></div><div class="preview-tools"><strong>页面预览</strong>${segment([{value:'桌面端',label:'桌面端',icon:'monitor'},{value:'手机端',label:'手机端',icon:'phone'}],S.previewDevice,'design-preview-device')}</div><div id="live-home-preview">${desktopHomePreview()}</div><div class="preview-caption">草稿实时预览 · 保存不自动替换发布入口</div></aside>`;}
function moduleRow(m,index){return `<div class="module-row" draggable="true" data-module-id="${m.id}" aria-label="快捷入口 ${esc(m.name)}"><span class="drag-handle" aria-hidden="true">⠿</span>${resourceIcon(m.icon,m.tint)}<div class="module-copy"><strong>${esc(m.name)}</strong><small>${esc(m.desc)}</small></div>${ib('upsmall','move-module','上移 '+m.name,`data-id="${m.id}" data-dir="-1"`)}${ib('chevron','move-module','下移 '+m.name,`data-id="${m.id}" data-dir="1"`)}${switchControl('module:'+m.id,m.enabled,'显示 '+m.name)}${ib('more','edit-home-module','编辑 '+m.name,`data-id="${m.id}"`)}</div>`;}
V.P18=()=>{
 const e=S.data.experience;
 const head=heading('首页配置',`<span data-design-dirty>${S.dirty?badge('有未保存修改','warn'):badge('草稿 d'+e.revision)}</span>`+btn('预览','full-home-preview',{icon:'eye'})+btn('保存草稿','save-experience')+goBtn('版本与发布','P12','primary','arrowup'));
 const nav=tabs(['页面布局','首页模板','H5 页面'],S.homeTab,'design-home-tab');
 if(S.homeTab==='首页模板')return head+nav+`<div class="preset-grid">${S.data.homePresets.map(h=>`<article class="preset-card"><div class="preset-art">${desktopHomePreview({...e,title:h.title,welcome:h.layout==='服务入口'?'选择需要的服务':'有什么可以帮您？',question:h.question})}</div><div class="preset-info"><div class="row between"><h3>${esc(h.name)}</h3>${badge(h.layout)}</div><p>${esc(h.desc)}</p><div class="row">${btn('预览','preview-home-config',{icon:'eye',data:`data-id="${h.id}"`})}${btn('应用到草稿','apply-home-preset',{data:`data-id="${h.id}"`})}${btn('连接 H5','open-home-link',{cls:'text-button',data:`data-id="${h.id}"`})}</div></div></article>`).join('')}</div>`;
 if(S.homeTab==='H5 页面')return head+nav+`<div class="toolbar"><span class="small muted">外部页面仅保存配置，不在原型中发起网络请求。</span><span class="grow"></span>${btn('新增 H5 页面','new-home-link',{cls:'primary',icon:'plus'})}</div>`+table(['页面名称','类型','地址 / 路由','配置状态','操作'],S.data.homePresets.map(h=>[nameCell(h.name,h.title,'globe'),h.layout,`<span class="mono">${esc(h.h5)}</span>`,badge(h.h5==='未连接'?'待配置':'已配置',h.h5==='未连接'?'':'blue'),btn('编辑连接','open-home-link',{cls:'text-button',data:`data-id="${h.id}"`})]))+`<div class="editor-note">已配置地址不代表连接健康；当前未请求远端 H5。</div>`;
 return head+nav+`<div class="home-editor-layout"><section class="editor-form-stack">
 <div class="edit-section"><h3>1. 欢迎区域</h3><p>设置首页顶部的欢迎内容，让用户直接开始任务。</p><div class="inline-field"><span class="label">显示欢迎区</span>${switchControl('heroVisible',e.heroVisible,'显示欢迎区域')}</div>
 <div class="inline-field"><label class="label" for="f-experience-title">首页标题</label><div><input id="f-experience-title" data-bind="experience-title" data-domain="experience" value="${esc(e.title)}" maxlength="64" aria-describedby="f-experience-title-error"><span id="f-experience-title-error" class="field-error" hidden></span></div></div>
 <div class="inline-field"><label class="label" for="home-welcome">欢迎语</label><input id="home-welcome" data-design-home="welcome" value="${esc(e.welcome)}" maxlength="64"></div>
 <div class="inline-field"><label class="label" for="home-desc">说明</label><input id="home-desc" data-design-home="description" value="${esc(e.description)}" maxlength="120"></div>
 <div class="inline-field" style="margin-bottom:0"><span class="label">背景样式</span><div class="radio-choices">${['纯白','轻浅'].map(v=>`<button class="radio-choice ${e.background===v?'active':''}" data-action="home-background" data-value="${v}" aria-pressed="${e.background===v}"><span class="radio-ring"></span>${v}</button>`).join('')}</div></div></div>
 <div class="edit-section"><h3>2. 快捷服务入口</h3><p>调整顺序与展示状态；拖动或使用上下移按钮。</p><div id="home-module-list">${e.modules.map(moduleRow).join('')}</div><div style="margin-top:10px">${btn('添加服务入口','add-home-module',{cls:'add-module',icon:'plus'})}</div></div>
 <div class="editor-bottom-grid"><div class="edit-section"><h3>3. 页面模块顺序</h3><p>关闭的模块不会出现在预览中。</p>${e.sections.map(s=>`<div class="order-row">${icon(s.id==='shortcuts'?'grid':s.id==='questions'?'chat':'clock')}<span>${s.name}</span>${switchControl('section:'+s.id,s.enabled,'显示 '+s.name)}${ib('upsmall','move-section','上移 '+s.name,`data-id="${s.id}"`)}</div>`).join('')}</div>
 <div class="edit-section"><h3>4. 展示规则</h3><p>设置首页的可见范围与引导信息。</p>${fieldHtml('可见范围',choice('design-visibility',e.visibility,['全部成员','空间编辑者','空间使用者'],{label:'首页可见范围'}))}<div class="row between" style="font-size:12px"><span>新用户引导</span>${switchControl('guide',e.guide,'显示新用户引导')}</div></div></div>
 <div class="edit-section"><h3>5. 推荐问题与结果卡片</h3><p>推荐问题使用业务措辞，卡片引用保持独立。</p>${field('快捷问题','experience-question',e.question,{domain:'experience',area:true,rows:2})}${fieldHtml('默认结果卡片',choice('card-template',e.card,S.data.cards.map(c=>c.preview),{label:'默认结果卡片'}))}<div class="row between"><span class="small muted">当前草稿 exp-${e.revision}</span>${goBtn('管理卡片模板','P25','text-button','arrow')}</div></div>
 </section>${editorPreview()}</div>`;
};
V.P25=()=>heading('卡片配置',btn('新建卡片','new-design-card',{cls:'primary',icon:'plus'}))+`<div class="toolbar">${search('搜索卡片名称、展示字段…',S.query.P25||'')}${choice('filter-status',S.filters['P25-status']||'全部状态',['全部状态','已发布','待发布','草稿','有新草稿'],{label:'卡片状态'})}<span class="grow"></span><span class="small muted">${S.data.cards.length} 个模板 · 点击预览查看细节</span></div><section class="card-library" data-list>${S.data.cards.map(c=>`<article class="library-card" data-row data-status="${esc(c.status)}"><button class="library-card-art" data-action="preview-card-template" data-id="${c.id}" aria-label="预览 ${esc(c.name)}">${resultCard(c.preview,c.tone)}</button><div class="library-card-info"><div class="row between"><h3>${esc(c.name)}</h3>${badge(c.status,c.status==='已发布'?'ok':c.status==='待发布'?'warn':'')}</div><p>${esc(c.desc)}</p><div class="library-card-meta">${badge(c.kind)}<span class="small muted">${esc(c.version)}</span></div><div class="template-fields">${c.fields.map(f=>`<span>${esc(f)}</span>`).join('')}</div><div class="library-card-actions">${btn('编辑','edit-design-card',{cls:'text-button',icon:'edit',data:`data-id="${c.id}"`})}${btn('版本管理','card-version-history',{cls:'text-button',icon:'git',data:`data-id="${c.id}"`})}${btn('发布','publish-card-template',{cls:'text-button',icon:'arrowup',data:`data-id="${c.id}"`})}${ib('eye','preview-card-template','预览 '+c.name,`data-id="${c.id}"`)}</div></div></article>`).join('')}</section>${listFooter(S.data.cards.length)}`;
V.P27=()=>{
 const c=selectedCard();return `<a class="section-back" href="#P25">${icon('back')}返回卡片配置</a>`+heading(c.name,`<span data-design-dirty>${badge('草稿 d'+c.draft)}</span>`+btn('版本管理','card-version-history',{icon:'git',data:`data-id="${c.id}"`})+btn('保存草稿','save-design-card',{cls:'primary',icon:'check'}))+`<div class="home-editor-layout"><section class="editor-form-stack"><div class="edit-section"><h3>基本信息</h3><p>名称用于管理界面，不改变业务数据来源。</p><label class="field"><span class="field-label">卡片名称</span><input data-card-key="name" value="${esc(c.name)}" maxlength="64"></label><label class="field"><span class="field-label">用途说明</span><textarea data-card-key="desc" rows="3">${esc(c.desc)}</textarea></label>${fieldHtml('结构类型',choice('design-card-kind',c.preview,['物流信息卡','订单信息卡','列表卡'],{label:'卡片结构类型'}))}</div><div class="edit-section"><h3>字段映射</h3><p>左侧为展示标签，右侧为数据字段；缺失值展示“未提供”。</p><div class="field-map-row"><span class="small muted">展示标签</span><span class="small muted">字段路径</span><span></span></div>${c.mappings.map((m,i)=>`<div class="field-map-row"><input aria-label="字段 ${i+1} 标签" data-map-index="${i}" data-map-key="label" value="${esc(m.label)}"><input aria-label="字段 ${i+1} 路径" class="mono" data-map-index="${i}" data-map-key="path" value="${esc(m.path)}">${ib('trash','remove-card-field','移除字段 '+m.label,`data-index="${i}"`)}</div>`).join('')}${btn('添加字段','add-card-field',{cls:'ghost',icon:'plus'})}</div><div class="edit-section"><h3>预览色彩</h3><p>仅影响卡片内容，不改变管理工作台的颜色。</p><div class="radio-choices">${[['neutral','中性'],['green','绿色'],['blue','蓝色'],['orange','橙色']].map(([v,l])=>`<button class="radio-choice ${c.tone===v?'active':''}" data-action="card-tone" data-value="${v}"><span class="radio-ring"></span>${l}</button>`).join('')}</div></div></section><aside class="editor-preview-wrap"><div class="preview-window-top"><i></i><i></i><i></i></div><div class="preview-tools"><strong>卡片预览</strong><span class="grow"></span>${badge('固定示例数据')}</div><div id="live-card-preview" style="padding:35px;min-height:420px;display:flex;align-items:center;justify-content:center">${resultCard(c.preview,c.tone,c)}</div><div class="preview-caption">仅预览字段表现，不发送业务请求</div></aside></div>`;
};
/* Phone and trace share the same run, eliminating mismatched inspector data. */
function phoneScreenContent(){
 const fixed=S.data.releaseHistory.find(r=>r.version===(S.phoneVersion||S.data.release))?.snapshot?.experience;const e={...defaultExperience(),description:'查询订单、核对物流，获得有依据的服务答复。',welcome:'有什么可以帮您？',modules:clone(MODULE_DEFAULTS),...(fixed||{})};const initial=S.experienceTab==='首页';
 return `<div class="phone-screen"><div class="phone-status"><strong>9:41</strong><span class="island"></span><span class="phone-status-icons" aria-hidden="true">▂▅▇ ▰</span></div><div class="phone-nav">${icon('back')}<div class="phone-nav-title"><strong>${esc(e.title||activeApp().name)}</strong><small>随时为您提供有依据的服务</small></div>${icon('more')}</div><div class="phone-messages" tabindex="0" aria-label="手机体验消息">
 ${initial?`<h2 style="font-size:18px;margin:20px 0 9px">${esc(e.welcome)}</h2><p style="font-size:11px;color:#8795a7">${esc(e.description)}</p><div class="preview-services" style="grid-template-columns:1fr 1fr;margin-top:22px">${e.modules.filter(m=>m.enabled).map(m=>`<button class="preview-service" data-action="phone-example" data-input="${m.id==='orders'?'订单 A 到了吗？':'订单 B 物流停了，帮我看看。'}" style="text-align:left;box-shadow:none;display:block">${resourceIcon(m.icon,m.tint)}<strong>${esc(m.name)}</strong></button>`).join('')}</div>`:`<div class="phone-assistant-greeting"><span class="phone-bot-icon">${icon('network')}</span><div class="phone-greeting-bubble">您好，我是售后服务助手。<br>可以帮您查询订单、核对物流。<br>有什么可以帮您？</div></div>${S.phoneMessages.map(m=>`<article class="message-turn"><div class="user-message"><div class="user-bubble">${esc(m.text)}</div></div>${assistantHead('S',activeApp().name)}<div class="message-content">${formatText(m.answer)}</div>${m.card?businessCard(e.card):''}</article>`).join('')}`}
 <div class="phone-quick-questions">${['订单 A 到了吗？','查订单 B 物流'].map((q,i)=>btn(q,'phone-example',{data:`data-input="${i?'订单 B 物流停了，帮我看看。':q}"`})).join('')}</div></div><form class="phone-compose" data-form="phone"><div class="phone-input"><input data-compose="phone" aria-label="手机体验消息" placeholder="输入您的问题…" value="${esc(S.phoneDraft)}"><button class="primary" type="submit" aria-label="发送手机体验消息" ${!S.phoneDraft.trim()?'disabled':''}>${icon('up')}</button></div><div class="phone-homebar"></div></form></div>`;
}
phoneContent=function(preview=false){return preview?phonePreview(S.data.experience):phoneScreenContent();};
function inspectorMetrics(run){const metrics=run?[
 ['clock','blue','总耗时',run.duration!=null?run.duration.toFixed(1)+' <small>s</small>':'— <small>未采集</small>'],
 ['network','blue','执行步骤',run.nodes.length],['layers','green','工具调用',run.nodes.filter(n=>n.type==='工具调用').length],['file','purple','Token 用量','— <small>未采集</small>']
 ]:[['clock','blue','总耗时','—'],['network','blue','执行步骤','—'],['layers','green','工具调用','—'],['file','purple','Token 用量','—']];
 return `<div class="run-metrics">${metrics.map(([ic,t,l,n])=>`<div class="run-metric">${resourceIcon(ic,t)}<div><label>${l}</label><b>${n}</b></div></div>`).join('')}</div>`;
}
function inspectorTimeline(run){
 return run.nodes.map((n,i)=>`<details class="timeline-row" ${i<4?'open':''}><summary><span class="step-number">${i+1}</span><span>${esc(n.name)}</span><time>${n.start!=null?'+'+n.start.toFixed(2)+' s':''}</time>${badge('已完成','ok')}<span class="step-duration">${n.duration!=null?Math.round(n.duration*1000)+' ms':'未采集'}</span>${icon('chevron')}</summary><div class="timeline-content">${esc(n.summary)}${n.type==='工具调用'?`<pre>${esc(JSON.stringify({tool:n.name,input:n.name==='lookup_order'?{orderId:'B'}:{trackingId:'DEMO-B'},mode:'read_only',demo:true},null,2))}</pre>`:''}</div></details>`).join('')+`<p class="timeline-footnote">${run.source} · ${run.duration!==null?'时长来自原型示例，不代表真实服务性能。':'未采集服务端时间，不使用动画时长替代。'}</p>`;
}
function inspectorContent(){
 const run=S.phoneRun;if(!run)return empty('等待一次运行','发送业务问题，或回放已提供的示例记录。','','activity');
 if(S.inspectorTab==='执行链路')return inspectorMetrics(run)+inspectorTimeline(run);
 if(S.inspectorTab==='思考过程')return `<div class="note" style="margin-bottom:16px">${icon('info')}<div>这里展示已记录的动作摘要，不是模型内部思维链。</div></div><div class="reason-list">${run.nodes.filter(n=>n.type!=='工具调用').map(n=>`<article class="reason-item"><div class="row between"><h4>${esc(n.name)}</h4>${badge(n.type)}</div><p>${esc(n.summary)}</p></article>`).join('')}</div>`;
 if(S.inspectorTab==='调用工具'){
  const ts=run.nodes.filter(n=>n.type==='工具调用');if(!ts.length)return empty('没有已采集的工具调用','本轮只有本地规则动作，不能用其他运行的数据补齐。','','plug');
  return `<div class="tool-list">${ts.map(n=>{const m=run.id===FIXTURES.run.id?FIXTURES.request.messages.find(m=>m.role==='tool'&&m.name===n.name):null;return `<article class="tool-item"><div class="row between"><h4>${esc(n.name)}</h4>${badge('只读','ok')}</div><p>${esc(n.summary)}</p><div class="rule"></div>${facts([['调用实例',`<span class="mono">${esc(n.id)}</span>`],['执行状态',status('示例完成','ok')],['服务端耗时',n.duration!=null?Math.round(n.duration*1000)+' ms':'未采集']])}${m?`<pre class="code-plain" style="margin-top:15px">${esc(JSON.stringify(m.content,null,2))}</pre>`:''}</article>`;}).join('')}</div>`;
 }
 return `<div class="stack">${S.phoneMessages.map((m,i)=>panel('第 '+(i+1)+' 轮 · 固定版本 '+esc(S.phoneVersion||S.data.release),`<span class="subtle-label">用户输入</span><p style="font-size:12px">${esc(m.text)}</p><div class="rule"></div><span class="subtle-label">本地示例答复</span><div class="message-content">${formatText(m.answer)}</div>`)).join('')}</div>`;
}
V.P17=()=>heading('智能体验',choice('design-experience-app',S.activeApp,S.data.apps.map(a=>({value:a.id,label:a.name})),{label:'选择体验应用'})+badge(S.phoneVersion||S.data.release,'ok')+btn(S.experiencePlaying?'停止回放':'运行体验',S.experiencePlaying?'stop-experience':'play-experience',{cls:'primary',icon:S.experiencePlaying?'stop':'play'}))+`<div class="experience-runtime"><section class="experience-phone-stage"><div class="device-label"><strong>iPhone 17 Pro Max · 外观示意</strong>${segment(['首页','对话'],S.experienceTab,'experience-tab')}</div><div class="phone-shell iphone17-shell">${phoneScreenContent()}</div><div class="device-footer">手机体验 · 本地示例　${btn('新建会话','new-phone-session',{cls:'text-button',icon:'plus'})}</div></section><section class="inspector-panel"><header class="inspector-tabs">${tabs(['执行链路','思考过程','调用工具','对话日志'],S.inspectorTab,'design-inspector-tab')}${ib('download','export-phone-run','导出当前示例记录')}</header><div class="inspector-body">${S.experiencePlaying?`<div class="run-processing" role="status"><span class="spinner"></span>正在回放示例动作…</div>`:''}${inspectorContent()}</div></section></div>`;
sendPhone=function(text=S.phoneDraft){
 text=String(text).trim();if(!text)return;
 S.phoneVersion||=S.data.release;const fixed=S.data.releaseHistory.find(r=>r.version===S.phoneVersion)?.snapshot;
 const r=S.activeApp==='after-sales'?configuredRule(text,fixed||{members:[],allowTargets:[]}):{targets:[],answer:'当前应用未接入模型与业务工具。输入已保留，没有生成真实业务结果。',card:false};
 const run=makeLocalRun(text,r,S.phoneVersion);S.phoneRun=clone(run);S.run=clone(run);S.localRuns||=[];S.localRuns.push(run);S.phoneMessages.push({text,answer:r.answer,card:r.card});S.phoneDraft='';S.experienceTab='对话';S.inspectorTab='执行链路';render();$('.phone-messages')?.scrollTo(0,999999);$('[data-compose="phone"]')?.focus();announce('手机体验本地回放完成，右侧链路已同步。');
};
/* Settings are prototype settings, not ChatGPT account settings. */
V.P28=()=>{
 const u=S.data.uiSettings;let content='';
 if(S.settingsTab==='基本设置')content=`<section class="settings-section"><h2>项目显示</h2><p>这些设置仅保存在当前浏览器，不修改线上项目。</p><label class="settings-row"><div><strong>项目名称</strong><p>在顶部工作空间入口中显示。</p></div><input data-setting="projectName" value="${esc(u.projectName)}" maxlength="64"></label><label class="settings-row"><div><strong>显示名称</strong><p>用于本地身份展示。</p></div><input data-setting="name" value="${esc(u.name)}" maxlength="32"></label></section><section class="settings-section"><h2>通知</h2><p>控制本地示例通知的显示，不发送系统通知。</p><div class="settings-row"><div><strong>显示通知标记</strong><p>在顶部通知图标中显示状态点。</p></div>${switchControl('setting:notifications',u.notifications,'显示通知标记')}</div></section>${btn('保存设置','save-ui-settings',{cls:'primary',icon:'check'})}`;
 else if(S.settingsTab==='显示与动效')content=`<section class="settings-section"><h2>界面外观</h2><p>保持白色画布，以明暗和边缘区分操作层次。</p><div class="appearance-options"><button class="appearance-option selected" aria-pressed="true" data-action="white-theme"><span class="appearance-mini"></span><small>浅色 · 当前设计</small></button><div class="appearance-option"><span class="appearance-mini" style="filter:grayscale(1);opacity:.5"></span><small class="muted">深色 · 未提供</small></div><div class="appearance-option"><span class="appearance-mini" style="opacity:.4"></span><small class="muted">跟随系统 · 未提供</small></div></div></section><section class="settings-section"><div class="settings-row"><div><strong>信息密度</strong><p>改变表格行高和列表留白。</p></div>${choice('design-density',u.density,['舒适','紧凑'],{label:'信息密度'})}</div><div class="settings-row"><div><strong>界面动效</strong><p>控制菜单、弹窗与按钮的短过渡。</p></div>${switchControl('setting:motion',u.motion,'启用界面动效')}</div><p class="settings-status">浏览器的“减少动态效果”偏好始终优先。</p></section>${btn('保存设置','save-ui-settings',{cls:'primary',icon:'check'})}`;
 else content=`<section class="settings-section"><h2>本地数据</h2><p>应用草稿、卡片与显示偏好保存在浏览器 localStorage 中。</p><div class="settings-row"><div><strong>导出原型配置</strong><p>包含本地草稿，不包含真实 API Key。</p></div>${btn('导出 JSON','export-design-data',{icon:'download'})}</div><div class="settings-row"><div><strong>重置本地示例</strong><p>清除当前原型的草稿和设置，恢复初始数据。</p></div>${btn('重置数据','confirm-reset-design',{cls:'danger-button',icon:'refresh'})}</div></section><section class="settings-section"><h2>原型范围</h2><p>用于查看页面布局和本地交互，不是已接入服务的生产系统。</p>${facts([['业务页面',Object.keys(pageInfo).length+' 个'],['模型 / 工具调用','未接入'],['凭据','仅允许别名'],['工作区存储','当前浏览器'],['页面实现','HTML / CSS / JavaScript']])}</section>${btn('查看交互状态','design-states',{icon:'eye'})}`;
 return heading('系统设置')+`<div class="settings-layout"><nav class="settings-nav" aria-label="设置分类">${['基本设置','显示与动效','本地数据'].map(l=>btn(l,'settings-tab',{cls:S.settingsTab===l?'active':'',data:`data-value="${l}"`})).join('')}</nav><section>${content}</section></div>`;
};
/* Wire new controls to real local state instead of decorative buttons. */
const oldActionTab=ACTIONS.tab,oldActionSegment=ACTIONS.segment,oldChoiceValue=getChoiceValue;
ACTIONS.tab=el=>{const k=el.dataset.key;if(k==='design-home-tab'){S.homeTab=el.dataset.value;render();}else if(k==='design-inspector-tab'){S.inspectorTab=el.dataset.value;render();}else oldActionTab(el);};
ACTIONS.segment=el=>{const k=el.dataset.key;if(k==='design-preview-device'){S.previewDevice=el.dataset.value;render();}else if(k==='design-template-category'){S.templateCategory=el.dataset.value;render();filterDesignTemplates();}else oldActionSegment(el);};
getChoiceValue=function(k,v){
 if(k==='design-visibility'){S.data.experience.visibility=v;dirty('experience');render();return;}
 if(k==='design-density'){S.data.uiSettings.density=v;dirty('settings');render();return;}
 if(k==='design-card-kind'){selectedCard().preview=v;selectedCard().kind=v==='列表卡'?'列表卡':'查询结果卡';dirty('cards');render();return;}
 if(k==='design-experience-app'){guardNavigation('P17',()=>{switchApplication(v,'P17');S.phoneRun=null;S.phoneMessages=[];render();});return;}
 oldChoiceValue(k,v);if(k==='home-template'||k==='card-template')updateLivePreview();
};
function filterDesignTemplates(){if(S.page!=='P26')return;const q=(S.query.P26||'').toLowerCase();let count=0;$$('[data-category]',$('#main')).forEach(el=>{const match=(S.templateCategory==='全部'||el.dataset.category===S.templateCategory)&&(!q||el.textContent.toLowerCase().includes(q));el.hidden=!match;if(match)count++;});const ct=$('[data-count]');if(ct)ct.textContent=`共 ${count} 项 · 本地模板`;$('[data-filter-empty]')?.toggleAttribute('hidden',count>0);}
const oldApplyFilters=applyFilters;applyFilters=function(){oldApplyFilters();filterDesignTemplates();};
function updateLivePreview(){const el=$('#live-home-preview');if(el)el.innerHTML=desktopHomePreview();const ce=$('#live-card-preview');if(ce){const c=selectedCard();ce.innerHTML=resultCard(c.preview,c.tone,c);}const ds=$('[data-design-dirty]');if(ds)ds.innerHTML=S.dirty?badge('有未保存修改','warn'):badge('已保存草稿');}
Object.assign(ACTIONS,{
 'app-menu':el=>{const a=S.data.apps.find(x=>x.id===el.dataset.id);openModal(a.name,facts([['类型',esc(a.kind)],['状态',badge(a.status,a.version?'ok':'')],['当前版本',esc(a.version||'未发布')]]),btn('关闭','close-modal')+btn('编辑应用','edit-app',{cls:'primary',icon:'edit',data:`data-id="${a.id}"`})+btn('应用详情','open-app',{data:`data-id="${a.id}"`}),'app-menu');},
 'open-quick-options':()=>openModal('选择开始方式',`<div class="stack">${TEMPLATES.map(t=>`<button class="provider-option" data-action="use-design-template" data-id="${t.id}">${resourceIcon(t.icon,t.tint)}<span class="provider-name">${t.name}<small class="muted" style="display:block;font-size:11px">${t.desc}</small></span>${icon('arrow')}</button>`).join('')}</div>`,btn('关闭','close-modal'),'start'),
 'use-design-template':el=>{const t=TEMPLATES.find(t=>t.id===el.dataset.id)||TEMPLATES[3];ACTIONS['create-app']();S.form['new-kind']=t.kind;const name=$('[data-bind="new-name"]'),goal=$('[data-bind="new-goal"]');name.value=t.id==='blank'?'':t.name+' · 副本';goal.value=t.goal;S.form['new-name']=name.value;S.form['new-goal']=goal.value;const trigger=$('[data-key="new-kind"][data-action="select"]');if(trigger)trigger.querySelector('span').textContent=t.kind;S.modal.dirty=false;name.focus();},
 'template-details':el=>{const t=TEMPLATES.find(t=>t.id===el.dataset.id);openModal(t.name,`<div class="row" style="margin-bottom:20px">${resourceIcon(t.icon,t.tint)}<div><h3>${t.name}</h3><p class="small muted">${t.desc}</p></div></div>`+facts([['成员结构',esc(t.kind)],['创建结果','本地应用草稿'],['模型 / 工具','需要另行配置并验证']])+`<div class="rule"></div><p class="small muted">${esc(t.goal||'自行填写明确的业务目标，从空白应用开始。')}</p>`,btn('关闭','close-modal')+btn('使用模板','use-design-template',{cls:'primary',data:`data-id="${t.id}"`}),'template-details');},
 'design-switch':el=>{const key=el.dataset.key,newValue=el.getAttribute('aria-checked')!=='true';if(key.startsWith('module:'))S.data.experience.modules.find(m=>m.id===key.slice(7)).enabled=newValue;else if(key.startsWith('section:'))S.data.experience.sections.find(m=>m.id===key.slice(8)).enabled=newValue;else if(key.startsWith('setting:')){S.data.uiSettings[key.slice(8)]=newValue;dirty('settings');el.setAttribute('aria-checked',newValue);document.body.classList.toggle('no-motion',!S.data.uiSettings.motion);$('.notification-dot')?.toggleAttribute('hidden',!S.data.uiSettings.notifications);return;}else S.data.experience[key]=newValue;dirty('experience');el.setAttribute('aria-checked',newValue);updateLivePreview();},
 'home-background':el=>{S.data.experience.background=el.dataset.value;dirty('experience');render();},
 'move-module':el=>{const arr=S.data.experience.modules,i=arr.findIndex(m=>m.id===el.dataset.id),j=i+Number(el.dataset.dir);if(j<0||j>=arr.length)return;[arr[i],arr[j]]=[arr[j],arr[i]];dirty('experience');render();$(`[data-action="move-module"][data-id="${el.dataset.id}"][data-dir="${el.dataset.dir}"]`)?.focus();},
 'move-section':el=>{const arr=S.data.experience.sections,i=arr.findIndex(m=>m.id===el.dataset.id);if(i===0)return;[arr[i],arr[i-1]]=[arr[i-1],arr[i]];dirty('experience');render();},
 'edit-home-module':el=>{const m=S.data.experience.modules.find(x=>x.id===el.dataset.id);S.editModule=m.id;openModal('编辑服务入口',field('入口名称','home-module-name',m.name,{required:true})+field('入口说明','home-module-desc',m.desc,{required:true}),btn('取消','close-modal')+btn('应用到草稿','save-home-module',{cls:'primary'}),'home-module');},
 'add-home-module':()=>{if(S.data.experience.modules.length>=6)return notify('当前布局最多显示 6 个快捷入口。');S.editModule=null;openModal('添加服务入口',field('入口名称','home-module-name','',{required:true})+field('入口说明','home-module-desc','',{required:true}),btn('取消','close-modal')+btn('添加到草稿','save-home-module',{cls:'primary'}),'home-module');},
 'save-home-module':()=>{if(!validate([['home-module-name','入口名称'],['home-module-desc','入口说明']]))return;let m=S.data.experience.modules.find(m=>m.id===S.editModule);if(!m){m={id:'local-module-'+Date.now(),icon:'grid',tint:'neutral',enabled:true};S.data.experience.modules.push(m);}m.name=val('home-module-name').trim();m.desc=val('home-module-desc').trim();dirty('experience');closeModal(true);render();},
 'full-home-preview':()=>openModal('首页草稿预览',desktopHomePreview(),btn('关闭','close-modal')+btn('保存草稿','save-experience',{cls:'primary'}),'home-preview',true),
 'preview-home-config':el=>{const h=S.data.homePresets.find(h=>h.id===el.dataset.id);openModal(h.name,desktopHomePreview({...S.data.experience,title:h.title,question:h.question}),btn('关闭','close-modal')+btn('应用到草稿','apply-home-preset',{cls:'primary',data:`data-id="${h.id}"`}),'home-preview',true);},
 'apply-home-preset':el=>{const h=S.data.homePresets.find(h=>h.id===el.dataset.id);S.data.experience.title=h.title;S.data.experience.template=h.layout;S.data.experience.question=h.question;if(h.layout==='服务入口')S.data.experience.welcome='选择需要的服务';else S.data.experience.welcome='有什么可以帮您？';dirty('experience');S.homeTab='页面布局';closeModal(true);render();notify('模板已应用到首页草稿，尚未保存或发布。');},
 'save-experience':()=>{if(!S.dirtyDomains.has('experience'))return notify('没有待保存的首页修改。');if(!saveDraft(false))return;if($('#modal').open)closeModal(true);render();notify('首页草稿已保存，发布入口保持不变。');},
 'open-home-link':el=>{const h=S.data.homePresets.find(x=>x.id===el.dataset.id);S.editH5=h.id;openModal('编辑 H5 连接',field('页面名称','h5-name',h.name,{required:true})+field('地址或路由','h5-url',h.h5==='未连接'?'':h.h5,{required:true,placeholder:'/h5/service-home 或 https://example.invalid/page'})+note('只保存地址，不嵌入或请求远端页面。配置状态与连接健康相互独立。'),btn('取消','close-modal')+btn('保存连接配置','save-home-link',{cls:'primary'}),'h5');},
 'new-home-link':()=>{S.editH5=null;openModal('新增 H5 页面',field('页面名称','h5-name','',{required:true})+field('地址或路由','h5-url','',{required:true,placeholder:'/h5/service-home 或 https://example.invalid/page'})+note('只保存配置，不向外部页面发送请求。'),btn('取消','close-modal')+btn('保存连接配置','save-home-link',{cls:'primary'}),'h5');},
 'save-home-link':()=>{if(!validate([['h5-name','页面名称'],['h5-url','地址或路由']],[['h5-url',v=>/^\/(?!\/)[\w\-/.?=&%#]*$/.test(v)||urlValid(v),'请输入项目内路由或有效 HTTP / HTTPS 地址。']]))return;let h=S.data.homePresets.find(h=>h.id===S.editH5);if(!h){h={id:'h5-'+Date.now(),layout:'外部 H5',entry:'连接 H5',title:val('h5-name'),question:'',desc:'用户配置的外部页面入口。'};S.data.homePresets.push(h);}h.name=val('h5-name').trim();h.h5=val('h5-url').trim();h.status='已配置';dirty('experience');closeModal(true);render();notify('H5 地址已写入草稿；请保存首页草稿，连接健康未验证。');},
 'edit-design-card':el=>{S.selectedCard=el.dataset.id;navigate('P27');},
 'new-design-card':()=>openModal('新建卡片模板',field('卡片名称','new-card-name','',{required:true})+field('用途说明','new-card-desc','',{required:true,area:true,rows:3}),btn('取消','close-modal')+btn('创建模板','create-design-card',{cls:'primary'}),'new-card'),
 'create-design-card':()=>{if(!validate([['new-card-name','卡片名称'],['new-card-desc','用途说明']]))return;const id='tpl-'+Date.now();S.data.cards.push({id,name:val('new-card-name').trim(),desc:val('new-card-desc').trim(),kind:'查询结果卡',preview:'订单信息卡',tone:'neutral',fields:['订单号','状态'],mappings:[{label:'订单号',path:'order_id'},{label:'状态',path:'status'}],version:'card-v0.1',draft:1,status:'草稿',history:[],snapshots:[]});S.selectedCard=id;commit();closeModal(true);actualNavigate('P27');notify('已创建本地卡片模板。');},
 'card-tone':el=>{selectedCard().tone=el.dataset.value;dirty('cards');render();},
 'add-card-field':()=>{selectedCard().mappings.push({label:'新字段',path:'source'});dirty('cards');render();},
 'remove-card-field':el=>{selectedCard().mappings.splice(Number(el.dataset.index),1);dirty('cards');render();},
 'save-design-card':()=>{const c=selectedCard();if(!c.name.trim()||c.name.length>64)return notify('卡片名称必须为 1–64 个字符。');c.fields=c.mappings.map(m=>m.label);if(!S.dirtyDomains.has('cards'))return notify('没有待保存的卡片修改。');saveAll();render();notify('卡片草稿已保存，已发布快照不变。');},
 'save-card-library':()=>{if(S.dirtyDomains.has('cards'))saveAll();render();notify('本地卡片配置已保存。');},
 'preview-card-template':el=>{const c=S.data.cards.find(c=>c.id===el.dataset.id);openModal('卡片预览 · '+c.name,`<div class="split-layout"><section style="padding:16px;background:#f7f9fc;border-radius:12px">${resultCard(c.preview,c.tone,c)}</section><aside>${facts([['卡片类型',esc(c.kind)],['模板版本',esc(c.version)],['状态',badge(c.status,c.status==='已发布'?'ok':'')],['草稿版本','d'+c.draft],['数据来源','本地固定示例']])}<div class="rule"></div><div class="template-fields">${c.fields.map(f=>`<span>${esc(f)}</span>`).join('')}</div></aside></div>`,btn('关闭','close-modal')+btn('编辑卡片','edit-design-card',{data:`data-id="${c.id}"`})+btn('发布卡片','publish-card-template',{cls:'primary',data:`data-id="${c.id}"`}),'card-preview',true);},
 'card-version-history':el=>{const c=S.data.cards.find(c=>c.id===el.dataset.id)||selectedCard();openModal('版本管理 · '+c.name,`<div class="row" style="margin-bottom:18px">${badge('当前 '+c.version,c.status==='已发布'?'ok':'')}<span class="small muted">草稿 d${c.draft}</span></div>`+table(['版本','状态','更新时间'],c.history.length?c.history:[['尚未发布','草稿','当前本地会话']],'small-table')+`<div style="margin-top:16px">${note('原始历史记录为示例。此版本中的新发布会保留本地只读快照。')}</div>`,btn('关闭','close-modal')+btn('发布当前草稿','publish-card-template',{cls:'primary',data:`data-id="${c.id}"`}),'card-history',true);},
 'publish-card-template':el=>{const c=S.data.cards.find(c=>c.id===el.dataset.id)||selectedCard();if(S.dirty)return notify('请先保存草稿修改，再发布卡片。');S.pendingCard=c.id;openModal('发布卡片',facts([['卡片名称',esc(c.name)],['来源草稿','d'+c.draft],['影响范围','后续本地预览与新建配置'],['线上服务','不会改变']])+`<div class="rule"></div>${note('将保存一份本地只读快照，并标记当前卡片为已发布。','warn')}`,btn('取消','close-modal')+btn('确认本地发布','confirm-card-publish',{cls:'primary'}),'publish-card');},
 'confirm-card-publish':()=>{const c=S.data.cards.find(c=>c.id===S.pendingCard);const snapshot=clone(c);delete snapshot.snapshots;c.snapshots||=[];c.snapshots.push(snapshot);const old=parseInt(c.version.match(/\.(\d+)$/)?.[1]||'0',10);const major=c.version.match(/v(\d+)/)?.[1]||'1';c.version='card-v'+major+'.'+(old+1);c.publishedVersion=c.version;c.status='已发布';c.history.unshift([c.version,'当前发布',timeLocal()]);c.history.slice(1).forEach(h=>{if(h[1]==='当前发布')h[1]='历史版本';});commit();closeModal(true);render();notify('卡片已本地发布，发布快照已保留。');},
 'play-experience':()=>{if(S.experiencePlaying)return;if(S.activeApp!=='after-sales')return notify('当前应用没有业务回放示例，请先接入并验证真实服务。');S.experiencePlaying=true;S.inspectorTab='执行链路';render();S.experienceTimer=setTimeout(()=>{S.experiencePlaying=false;S.phoneRun=clone(FIXTURES.run);S.run=clone(FIXTURES.run);S.phoneMessages=[{text:FIXTURES.run.input,answer:ruleFor(FIXTURES.run.input).answer,card:true}];S.phoneVersion=S.data.release;S.experienceTab='对话';render();announce('本地示例回放完成。');},950);},
 'stop-experience':()=>{clearTimeout(S.experienceTimer);S.experiencePlaying=false;render();notify('回放已停止，原有记录保留。');},
 'export-phone-run':()=>{if(!S.phoneRun)return notify('当前没有可导出的体验记录。');downloadFile('experience-run-example.json',JSON.stringify({demo:true,run:S.phoneRun,messages:S.phoneMessages},null,2),'application/json;charset=utf-8');},
 'confirm-new-phone':()=>{S.phoneMessages=[];S.phoneDraft='';S.phoneVersion=null;S.phoneRun=null;closeModal(true);render();},
 'phone-example':el=>{if(S.page!=='P17'){notify('这里只展示编辑预览，不发起对话。');return;}sendPhone(el.dataset.input);},
 'notifications':()=>openModal('通知',`<div class="notification-item">${resourceIcon('git','green')}<div><strong>售后服务助手 · v1.2</strong><p>示例发布入口已配置，可查看固定版本体验。</p><small>来源：原型内置记录</small></div></div><div class="notification-item">${resourceIcon('plug','orange')}<div><strong>模型与工具连接尚未验证</strong><p>当前是离线原型，未发送任何模型或业务请求。</p><small>本地状态</small></div></div><div class="notification-item">${resourceIcon('file','blue')}<div><strong>页面设计已统一</strong><p>全部页面采用同一套白底、边界、弹层与语义状态。</p><small>界面提示</small></div></div>`,btn('关闭','close-modal'),'notifications'),
 'account':()=>openModal('当前身份',facts([['显示名称',esc(S.data.uiSettings.name)],['项目空间',esc(S.data.uiSettings.projectName)],['角色','空间编辑者'],['身份来源','本地原型示例']]),btn('关闭','close-modal')+goBtn('打开设置','P28','primary'),'account'),
 'settings-tab':el=>{S.settingsTab=el.dataset.value;render();},
 'save-ui-settings':()=>{if(!S.data.uiSettings.projectName.trim()||!S.data.uiSettings.name.trim())return notify('项目名称和显示名称不能为空。');saveAll();render();notify('工作台显示设置已保存到此浏览器。');},
 'white-theme':()=>notify('当前采用已确认的浅色设计；没有切换全站强调色。'),
 'export-design-data':()=>downloadFile('agent-studio-local-config.json',JSON.stringify({demo:true,schema:1,data:S.data},null,2),'application/json;charset=utf-8'),
 'confirm-reset-design':()=>openModal('重置本地原型数据',note('将清除本版本在浏览器中的全部草稿、卡片修改与显示设置。不会影响原始 HTML 或线上系统。','warn'),btn('保留数据','close-modal')+btn('确认重置','reset-design-data',{cls:'danger-button'}),'reset-design'),
 'reset-design-data':()=>{try{localStorage.removeItem(STORAGE_KEY);}catch{}S.dirty=false;S.modelDraft='';S.agentDraft='';S.phoneDraft='';location.reload();},
 'design-states':()=>openModal('交互状态预览',`<p class="small muted">检查空数据、加载中、访问受限和未确认结果等界面。</p><div class="state-picker">${[['loading','加载中'],['empty','空数据'],['nomatch','无匹配'],['error','加载失败'],['forbidden','没有权限'],['unknown','结果未确认'],['conflict','草稿冲突'],['expired','记录过期'],['redacted','已脱敏'],['unsupported','未支持']].map(([v,l])=>btn(l,'preview-state',{data:`data-state="${v}"`})).join('')}</div>`,btn('关闭','close-modal'),'design-states')
});
/* DOM setup */
$('.brand').setAttribute('href','#P00');$('.brand').setAttribute('aria-label','Agent Studio 首页');$('.brand').innerHTML=BRAND_MARK+'<span class="brand-text">Agent Studio</span>';
$('.topbar-left').insertAdjacentHTML('beforeend',`<button class="command-trigger" data-action="command" aria-label="搜索页面与资源">${icon('search')}<span>搜索 Agent、页面、资源…</span><kbd>⌘ K</kbd></button>`);
const originalCommand=$('.topbar-right .command-trigger');if(originalCommand)originalCommand.remove();
$('.topbar-right').insertAdjacentHTML('afterbegin',`<button class="icon-button notification-button" data-action="notifications" aria-label="通知">${icon('bell')}<span class="notification-dot" ${S.data.uiSettings.notifications?'':'hidden'}></span></button><span class="header-divider"></span>`);
$('.topbar-right').insertAdjacentHTML('beforeend',`<button class="icon-button header-account" data-action="account" aria-label="当前身份"><span class="avatar">S</span></button>`);

$('.sidebar-bottom .user-profile .user-text').innerHTML='<strong>项目建设者</strong><span>空间编辑者</span>';
$('.sidebar-bottom .avatar').textContent='S';
/* Preserve native input paths; new field handlers do not force a full re-render. */
document.addEventListener('input',e=>{
 const el=e.target;
 if(el.hasAttribute('data-quick-input')){S.homeQuickInput=el.value;return;}
 if(el.dataset.designHome){S.data.experience[el.dataset.designHome]=el.value;dirty('experience');updateLivePreview();return;}
 if(el.dataset.domain==='experience'){updateLivePreview();return;}
 if(el.dataset.cardKey){selectedCard()[el.dataset.cardKey]=el.value;dirty('cards');updateLivePreview();return;}
 if(el.hasAttribute('data-map-index')){selectedCard().mappings[+el.dataset.mapIndex][el.dataset.mapKey]=el.value;selectedCard().fields=selectedCard().mappings.map(m=>m.label);dirty('cards');updateLivePreview();return;}
 if(el.dataset.setting){S.data.uiSettings[el.dataset.setting]=el.value;dirty('settings');return;}
});
document.addEventListener('submit',e=>{
 if(e.target.dataset.form!=='quick-create')return;e.preventDefault();const q=S.homeQuickInput.trim();ACTIONS['create-app']();if(q){const goal=$('[data-bind="new-goal"]');goal.value=q;S.form['new-goal']=q;S.modal.dirty=false;}S.homeQuickInput='';
});
let draggedModule=null;
document.addEventListener('dragstart',e=>{const row=e.target.closest('[data-module-id]');if(!row)return;draggedModule=row.dataset.moduleId;row.classList.add('dragging');e.dataTransfer.effectAllowed='move';e.dataTransfer.setData('text/plain',draggedModule);});
document.addEventListener('dragover',e=>{const row=e.target.closest('[data-module-id]');if(!row||!draggedModule)return;e.preventDefault();$$('.drag-over').forEach(el=>el.classList.remove('drag-over'));row.classList.add('drag-over');});
document.addEventListener('drop',e=>{const row=e.target.closest('[data-module-id]');if(!row||!draggedModule)return;e.preventDefault();const arr=S.data.experience.modules,from=arr.findIndex(m=>m.id===draggedModule),to=arr.findIndex(m=>m.id===row.dataset.moduleId);if(from>=0&&to>=0&&from!==to){const [m]=arr.splice(from,1);arr.splice(to,0,m);dirty('experience');render();}draggedModule=null;$$('.drag-over,.dragging').forEach(el=>{el.classList.remove('drag-over','dragging');});});
document.addEventListener('dragend',()=>{draggedModule=null;$$('.drag-over,.dragging').forEach(el=>el.classList.remove('drag-over','dragging'));});
/* Click outside an ordinary dialog closes it; unsaved form guard still applies. */
$('#modal').addEventListener('click',e=>{if(e.target!==$('#modal'))return;const r=e.target.getBoundingClientRect();if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)closeModal();});
/* Make transitions respect OS and product preferences. */
const originalActualNavigate=actualNavigate;
actualNavigate=function(p){if(S.experiencePlaying&&p!=='P17'){clearTimeout(S.experienceTimer);S.experiencePlaying=false;}originalActualNavigate(p);if(S.data.uiSettings.motion&&!matchMedia('(prefers-reduced-motion: reduce)').matches)$('#main').animate([{opacity:.45},{opacity:1}],{duration:130,easing:'ease-out'});};
/* Set a stable initial state. */
S.committed=clone(S.data);
render();

ACTIONS.command=()=>{
 const sections=[
  ['页面',Object.entries(pageInfo).map(([id,[name,group]])=>btn(esc(name)+`<span class="muted">${group}</span>`,'go',{icon:id==='P00'?'home':id==='P03'?'chat':'file',data:`data-page="${id}" data-command-row`}))],
  ['应用',S.data.apps.map(a=>btn(esc(a.name)+`<span class="muted">${esc(a.kind)}</span>`,'edit-app',{icon:a.icon,data:`data-id="${a.id}" data-command-row`}))],
  ['Skills',S.data.skills.map(sk=>btn(esc(sk.name)+`<span class="muted">v${sk.version}</span>`,'open-skill',{icon:'skill',data:`data-id="${sk.id}" data-command-row`}))],
  ['MCP 连接',S.data.connections.map(c=>btn(esc(c.name)+`<span class="muted">${esc(c.transport)}</span>`,'open-mcp',{icon:'plug',data:`data-id="${c.id}" data-command-row`}))]
 ];
 openModal('搜索页面与资源',search('搜索 Agent、页面、Skill 或连接…','','command')+`<div class="command-results">${sections.map(([g,items])=>`<div class="command-section"><div class="command-section-label">${g}</div>${items.join('')}</div>`).join('')}</div>`,btn('关闭','close-modal'),'command');
};
ACTIONS['version-diff']=()=>{
 const fixed=S.data.releaseHistory.find(r=>r.version===S.data.release)?.snapshot;
 if(!fixed)return openModal('版本差异',note('当前版本没有可比较的完整快照，不能推测历史字段。'),btn('关闭','close-modal'),'version-diff');
 const rows=[];
 for(const m of S.data.members){const old=fixed.members?.find(x=>x.id===m.id);for(const [key,l] of [['name','名称'],['role','职责'],['prompt','系统提示词'],['model','模型'],['tools','授权工具'],['skills','Skills']]){const before=old?old[key]:'未包含此成员',after=m[key];const a=Array.isArray(before)?before.join('\n'):String(before??'未提供'),b=Array.isArray(after)?after.join('\n'):String(after??'未提供');if(a!==b)rows.push([esc(m.name+' · '+l),esc(a),`<span class="changed">${esc(b)}</span>`]);}}
 for(const old of fixed.members||[])if(!S.data.members.some(m=>m.id===old.id))rows.push([esc(old.name),esc('原版本包含此成员'),'成员已移除']);
 for(const [key,l] of [['title','首页标题'],['question','推荐问题'],['template','首页模板'],['card','默认卡片']]){const a=String(fixed.experience?.[key]??'未提供'),b=String(S.data.experience[key]??'未提供');if(a!==b)rows.push([l,esc(a),`<span class="changed">${esc(b)}</span>`]);}
 openModal('版本差异 · '+S.data.release+' → 草稿 d'+S.data.revision,`<div class="row" style="margin-bottom:17px">${badge('历史快照 · 只读')}${badge('当前草稿')}${badge(rows.length+' 处差异',rows.length?'warn':'')}</div>`+(rows.length?table(['配置项','发布快照','当前草稿'],rows):empty('没有检测到字段差异','当前成员配置与首页基础字段和发布快照一致。','','circlecheck')),btn('关闭','close-modal'),'version-diff',true);
};
const DESIGN_VIEWS={
 'model-dual':()=>{loadModelExample();S.debug=false;},
 'model-debug':()=>{loadModelExample();},
 'model-vision':()=>{S.modelMode='视觉';},
 'model-image':()=>{S.modelMode='图像';},
 'model-audio':()=>{S.modelMode='音频';},
 'model-video':()=>{S.modelMode='视频';},
 'apps-list':()=>{S.view='table';},
 'members-list':()=>{S.graphMode='list';},
 'agent-conversation':()=>{sendAgent(FIXTURES.run.input);},
 'trace-io':()=>{S.traceTab='输入 / 输出';},
 'context-sources':()=>{S.contextTab='消息来源';},
 'context-compression':()=>{S.contextTab='压缩差异';},
 'context-resources':()=>{S.contextTab='资源注入';},
 'memory-history':()=>{S.memoryTab='会话历史';},
 'memory-checkpoint':()=>{S.memoryTab='Agent 检查点';},
 'test-results':()=>{ACTIONS['run-tests']();},
 'skill-preview':()=>{S.skillMode='预览';},
 'tool-response':()=>{S.toolValidated=true;S.toolResult=true;},
 'experience-home':()=>{S.experienceTab='首页';},
 'experience-reason':()=>{S.inspectorTab='思考过程';},
 'experience-tools':()=>{S.inspectorTab='调用工具';},
 'experience-logs':()=>{S.inspectorTab='对话日志';},
 'homepage-presets':()=>{S.homeTab='首页模板';},
 'homepage-h5':()=>{S.homeTab='H5 页面';},
 'homepage-mobile':()=>{S.previewDevice='手机端';},
 'models-catalog':()=>{S.modelManageTab='模型配置';},
 'models-credentials':()=>{S.modelManageTab='凭据';},
 'observations-models':()=>{loadModelExample();S.debug=false;S.page='P20';S.recordTab='模型调用';},
 'observations-system':()=>{S.recordTab='系统日志';},
 'observations-statistics':()=>{S.recordTab='统计';},
 'knowledge-configured':()=>{S.data.knowledge ||= {name:'知识检索服务 · 配置示例',url:'https://example.invalid/retrieval'};},
 'settings-appearance':()=>{S.settingsTab='显示与动效';},
 'settings-local':()=>{S.settingsTab='本地数据';},
 'modal-create-app':()=>ACTIONS['create-app'](),
 'modal-search':()=>ACTIONS.command(),
 'modal-notifications':()=>ACTIONS.notifications(),
 'modal-mcp':()=>ACTIONS['new-mcp'](),
 'modal-providers':()=>ACTIONS['public-providers'](),
 'modal-skill':()=>ACTIONS['new-skill'](),
 'modal-card-preview':()=>ACTIONS['preview-card-template']({dataset:{id:'tpl-logistics'}}),
 'modal-card-history':()=>ACTIONS['card-version-history']({dataset:{id:'tpl-logistics'}}),
 'modal-publish':()=>{ACTIONS['run-tests']();ACTIONS.publish();},
 'modal-unsaved':()=>{S.data.members[1].role+=' · 本地修改';dirty('app');navigate('P13');}
};
for(const state of ['loading','empty','nomatch','error','forbidden','unknown','conflict','expired','redacted','unsupported'])DESIGN_VIEWS['state-'+state]=()=>{S.statePreview=state;};
function applyDesignView(key){if(!DESIGN_VIEWS[key])return false;DESIGN_VIEWS[key]();if(!key.startsWith('modal-'))render();return true;}
const INITIAL_DESIGN_VIEW=new URLSearchParams(location.search).get('view');
/* Apply the selected gallery view after the mobile revision loads. */

