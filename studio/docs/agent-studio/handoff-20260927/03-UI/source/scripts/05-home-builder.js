
/* Homepage restoration + conversational creation, layered over Agent-Studio-Mock-Updated.
 * All generation is a deterministic UI mock. No model/MCP/network requests are made.
 * Draft isolation: the current application's configuration is untouched until an explicit save.
 * Editing a shared Skill creates an agent-specific copy, never overwrites another Agent's Skill.
 */
const HB_CACHE_KEY = 'agent-studio-home-builder-draft-20260927';
const hbUid = prefix => prefix+'-'+Date.now().toString(36)+'-'+Math.random().toString(36).slice(2,7);
const HB = {
 mode:'home',ready:false,generating:false,phase:0,input:'',chatInput:'',attachments:[],messages:[],
 config:{name:'',goal:'',model:FIXTURES.models[0],prompt:'',skills:[],tools:[]},
 stagedSkills:[],dirty:false,savedAppId:null,appRevision:null,activeTab:'overview',mobilePane:'chat',
 picker:null,editSkillId:null,lastChange:null,generationToken:0,visiblePrompt:'',createdAt:null
};
try{
 const cached=JSON.parse(localStorage.getItem(HB_CACHE_KEY)||'null');
 if(cached?.schema===1&&cached.config&&Array.isArray(cached.messages)&&cached.ready){
  Object.assign(HB,cached,{mode:'home',generating:false,picker:null,generationToken:0});
  HB.visiblePrompt=HB.config.prompt;HB.phase=4;
  if(HB.savedAppId&&!S.data.apps.some(a=>a.id===HB.savedAppId)){HB.savedAppId=null;HB.appRevision=null;HB.dirty=true;}
 }
}catch{}
function hbCache(){
 const {picker,editSkillId,generationToken,...value}=HB;
 try{localStorage.setItem(HB_CACHE_KEY,JSON.stringify({...value,schema:1,mode:'home',generating:false}));return true;}catch{return false;}
}
function hbMarkDirty(){HB.dirty=true;HB.lastChange=null;hbUpdateChrome();hbCache();}
function hbSkill(id){return HB.stagedSkills.find(s=>s.id===id)||S.data.skills.find(s=>s.id===id);}
function hbSelectedSkills(){return HB.config.skills.map(hbSkill).filter(Boolean);}
function hbConnections(){return S.data.connections.map(c=>({...c,selectedTools:c.tools.filter(t=>HB.config.tools.includes(c.id+':'+t.name))})).filter(c=>c.selectedTools.length);}
function hbStatus(){return HB.generating?badge('生成中 · Mock'):badge(HB.dirty?'未保存修改':HB.savedAppId?'草稿已保存':'配置草稿',HB.dirty?'warn':'');}
function hbUpdateChrome(){
 $$('[data-hb-status]').forEach(el=>el.innerHTML=hbStatus());
 $$('[data-hb-name-label]').forEach(el=>el.textContent=HB.config.name||'新建 Agent');
 $$('[data-hb-save]').forEach(el=>{el.disabled=HB.generating;el.textContent=HB.savedAppId?'保存修改':'保存 Agent';});
 const n=$('[data-hb-prompt-count]');if(n)n.textContent=HB.config.prompt.length.toLocaleString()+' 字符';
}
function hbTemplateCard(t){return `<article class="hb-template-card"><div class="hb-template-top">${resourceIcon(t.icon,t.tint)}<h3>${esc(t.name)}</h3></div><p>${esc(t.desc)}</p><div class="mini-tags">${t.tags.map(tag=>`<span>${esc(tag)}</span>`).join('')}</div>${btn('使用模板','hb-template',{data:`data-id="${t.id}"`})}</article>`;}
const HB_HOME_TEMPLATES=[
 {id:'customer',name:'智能客服助手',desc:'关联业务知识与查询工具，处理客户咨询。',icon:'chat',tint:'green',tags:['客服','知识问答'],request:'创建一个智能客服助手，查询订单和物流，依据业务资料解答客户问题。'},
 {id:'writing',name:'内容创作助手',desc:'根据内容要求生成文案，保持品牌表达一致。',icon:'file',tint:'purple',tags:['内容','营销'],request:'创建一个内容创作助手，根据产品资料生成营销文案，不能编造产品信息。'},
 {id:'analysis',name:'数据分析助手',desc:'查询授权业务数据，整理分析结果与来源。',icon:'chart',tint:'orange',tags:['数据','分析'],request:'创建一个数据分析助手，查询授权业务数据，整理分析结果并标注数据来源。'},
 {id:'developer',name:'开发助手',desc:'解释代码和错误，按项目规范提供修改建议。',icon:'code',tint:'blue',tags:['开发','效率'],request:'创建一个开发助手，解释代码和错误，按照项目规范给出修改建议。'}
];
function hbRecentRuns(){
 const rows=[...MOCK_UI.runs];
 if(S.phoneRun?.mock&&!rows.some(r=>r.id===S.phoneRun.id))rows.push(S.phoneRun);
 return rows.sort((a,b)=>String(b.date).localeCompare(String(a.date))||b.round-a.round);
}
function hbHome(){
 const d=S.data,apps=d.apps,published=apps.filter(a=>a.version).length,runs=hbRecentRuns();
 const quick=[
  ['AI 对话首页','配置手机端首页与布局','panel','P18',[[d.mobileTemplates.length,'首页模板'],[d.experience.revision,'草稿版本'],[d.homePresets.filter(h=>h.h5&&h.h5!=='未连接').length,'H5 配置']]],
  ['卡片配置','管理业务结果卡片','grid','P25',[[d.cards.length,'卡片模板'],[d.cards.filter(c=>c.status==='已发布').length,'已发布'],[d.cards.filter(c=>c.status!=='已发布').length,'草稿']]],
  ['Agent 操场','配置与调试 Agent','play','P04',[[apps.length,'我的 Agent'],[published,'已发布','text-green'],[apps.length-published,'草稿']]],
  ['运行观测','查看运行与会话记录','activity','P20',[[runs.length,'运行记录'],[MOCK_UI.sessions.length,'会话'],[runs.filter(r=>r.status==='失败').length,'失败','text-orange']]]
 ];
 return `<div class="hb-dashboard"><section class="hb-hero" aria-label="从需求创建 Agent"><h1>从一个想法，构建你的专属 Agent</h1><p>描述你的需求，生成 Agent 提示词与资源配置。</p><form class="hb-start-form" data-form="hb-initial">${ib('plus','hb-attach','添加需求文档')}<textarea rows="1" data-hb-input="initial" aria-label="描述 Agent 创建需求" placeholder="例如：帮我创建一个客服 Agent，查询订单和物流">${esc(HB.input)}</textarea><button type="submit" class="primary hb-submit" aria-label="发送需求并展开创建工作区" ${!HB.input.trim()?'disabled':''}>${icon('arrow')}</button></form><div class="hb-seeds">${btn('创建一个客服 Agent','hb-seed',{data:'data-seed="customer"'})}${btn('生成营销内容工作流','hb-seed',{data:'data-seed="writing"'})}${btn('分析我的业务数据','hb-seed',{data:'data-seed="analysis"'})}${goBtn('从模板创建应用','P26')}</div>${HB.attachments.length?`<div class="hb-attachment-strip">${HB.attachments.map((a,i)=>btn(esc(a.name)+' ×','hb-remove-attachment',{cls:'ghost',data:`data-index="${i}"`,title:'移除需求文档'})).join('')}</div>`:''}${HB.ready?`<div class="hb-resume"><span>${esc(HB.config.name)} · ${HB.dirty?'未保存草稿':'已保存草稿'}</span>${btn('继续创建','hb-resume',{cls:'text-button',icon:'arrow'})}</div>`:''}<div class="hero-objects" aria-hidden="true"><i></i><i></i><i>${icon('spark')}</i></div></section>
 <section class="quick-grid" aria-label="管理入口">${quick.map(([title,desc,ic,page,stats])=>`<article class="quick-card"><button class="quick-card-head" type="button" data-action="go" data-page="${page}">${resourceIcon(ic)}<span><strong>${title}</strong><small>${desc}</small></span>${icon('chevron')}</button><div class="quick-stats">${stats.map(([num,label,col=''])=>`<div><b class="${col}">${num}</b><span>${label}</span></div>`).join('')}</div></article>`).join('')}</section>
 <section class="hb-template-section"><div class="hb-section-head"><h2>精选模板</h2>${goBtn('查看全部','P26','text-button','arrow')}</div><div class="hb-template-grid">${HB_HOME_TEMPLATES.map(hbTemplateCard).join('')}</div></section>
 <section class="hb-recent" aria-label="最近的执行记录"><div class="hb-section-head"><div class="hb-recent-title"><h2>最近的执行记录</h2>${badge('Mock')}</div>${btn('查看全部','hb-observe-all',{cls:'text-button',icon:'arrow'})}</div>${table(['执行任务','Agent','状态','执行时间','耗时','操作'],runs.map(r=>({attrs:`data-id="${esc(r.id)}"`,cells:[`<div class="hb-run-name">${resourceIcon(agentDefinition(r.appId).icon||'activity',r.category==='客户服务'?'green':r.category==='知识问答'?'purple':'orange')}${btn(esc(r.taskTitle),'mock-run-detail',{cls:'table-link',data:`data-id="${esc(r.id)}"`})}</div>`,`<span class="hb-recent-app">${esc(r.app)}</span>`,mockStatus(r.status),`<span class="mono">${esc(r.date.slice(5))}</span>`,mockDuration(r.duration),`<div class="hb-row-actions">${btn('详情','mock-run-detail',{cls:'text-button',data:`data-id="${esc(r.id)}"`})}${btn('链路','mock-trace',{cls:'text-button',data:`data-id="${esc(r.id)}"`})}</div>`]})))}${listFooter(runs.length)}</section></div>`;
}
function hbProgress(){const names=['整理需求','生成 Agent 提示词','匹配 Skills','关联 MCP 工具'];return `<div class="hb-progress">${names.map((s,i)=>`<div class="${i<HB.phase?'done':i===HB.phase?'current':''}"><span class="progress-icon">${i<HB.phase?icon('check'):i===HB.phase?'<span class="hb-loading-dot"></span>':icon('minus')}</span>${s}</div>`).join('')}</div>`;}
function hbMessages(){return HB.messages.map((m,i)=>m.role==='user'?`<article class="hb-message hb-user"><div>${esc(m.text)}</div></article>`:`<article class="hb-message hb-assistant"><div class="hb-assistant-head">${BRAND_MARK}<span>创建助手</span>${badge('Mock')}</div><div class="hb-assistant-text">${esc(m.text)}</div>${m.changes?.length?`<div class="hb-change-list">${m.changes.map(x=>`<div>${icon('check')}<span>${esc(x)}</span></div>`).join('')}</div>`:''}${m.pending?hbProgress():''}${HB.lastChange&&i===HB.messages.length-1?`<div class="hb-message-action">${btn('撤销本轮修改','hb-undo',{cls:'ghost',icon:'back'})}</div>`:''}</article>`).join('');}
function hbEditorTabs(){return `<div class="hb-editor-tabs" role="tablist" aria-label="Agent 配置区域">${[['overview','Agent 配置',''],['skills','Skills',HB.config.skills.length],['mcp','MCP',hbConnections().length]].map(([id,label,n])=>btn(label+(n!==''?` <span>${n}</span>`:''),'hb-tab',{cls:'hb-editor-tab'+(HB.activeTab===id?' active':''),data:`data-tab="${id}" role="tab" aria-selected="${HB.activeTab===id}" tabindex="${HB.activeTab===id?0:-1}" aria-controls="hb-editor-body"`})).join('')}</div>`;}
function hbOverview(){return `${HB.generating?`<div class="hb-generation-banner">${icon('clock')}<span>正在生成配置建议 · Mock</span></div>`:''}<div class="hb-basic"><label><span class="hb-field-label">Agent 名称</span><input data-hb-field="name" aria-label="Agent 名称" maxlength="64" value="${esc(HB.config.name)}" ${HB.generating?'readonly':''}><span class="field-error" data-hb-error="name" hidden></span></label><label><span class="hb-field-label">模型连接</span><select aria-label="创建 Agent 的模型连接" data-hb-field="model" ${HB.generating?'disabled':''}>${FIXTURES.models.map(m=>`<option value="${esc(m)}" ${m===HB.config.model?'selected':''}>${esc(m)}</option>`).join('')}</select></label></div>
 <div class="hb-prompt-wrap"><div class="hb-block-title">${icon('file')}<strong>系统提示词</strong><small>可直接编辑</small>${btn('复制','hb-copy-prompt',{cls:'ghost',icon:'copy'})}</div><textarea class="hb-prompt-editor" data-hb-field="prompt" aria-label="Agent 系统提示词" spellcheck="false" ${HB.generating?'readonly':''}>${esc(HB.generating?HB.visiblePrompt:HB.config.prompt)}</textarea><span class="field-error" data-hb-error="prompt" hidden></span><div class="hb-prompt-meta"><span>本地配置草稿</span><span data-hb-prompt-count>${HB.config.prompt.length} 字符</span></div></div>
 <div class="hb-resource-columns"><section class="hb-resource-summary"><div class="hb-resource-summary-head">${icon('skill')}<strong>Skills</strong><span class="hb-resource-count">${HB.config.skills.length} 已关联</span>${btn('关联','hb-link-skills',{cls:'ghost',icon:'plus',disabled:HB.generating})}</div>${hbSelectedSkills().map(sk=>`<div class="hb-linked-row"><span title="${esc(sk.name)}">${esc(sk.name)}</span><span class="hb-version">v${sk.version}</span>${btn('编辑','hb-edit-skill',{cls:'ghost',data:`data-id="${esc(sk.id)}"`,disabled:HB.generating})}</div>`).join('')||'<div class="hb-resource-empty">尚未关联 Skill</div>'}${btn('新增 Skill','hb-new-skill',{cls:'ghost hb-add-inline',icon:'plus',disabled:HB.generating})}</section><section class="hb-resource-summary"><div class="hb-resource-summary-head">${icon('plug')}<strong>MCP</strong><span class="hb-resource-count">${HB.config.tools.length} 个工具</span>${btn('关联','hb-link-mcp',{cls:'ghost',icon:'plus',disabled:HB.generating})}</div>${hbConnections().map(c=>`<div class="hb-linked-row"><span>${esc(c.name)}</span><span class="hb-version">${c.selectedTools.length} 工具</span>${btn('查看','hb-tab',{cls:'ghost',data:'data-tab="mcp"',disabled:HB.generating})}</div>`).join('')||'<div class="hb-resource-empty">尚未关联 MCP</div>'}<div class="hb-resource-empty" style="padding-bottom:0">只关联所选工具，不执行调用</div></section></div>`;}
function hbSkillsView(){return `<div class="hb-resource-toolbar"><strong>已关联 ${HB.config.skills.length} 个 Skills</strong>${btn('关联已有 Skill','hb-link-skills',{icon:'plus'})}${btn('新增 Skill','hb-new-skill',{cls:'primary',icon:'plus'})}</div><div class="hb-resource-list">${hbSelectedSkills().map(sk=>`<article class="hb-skill-card"><div class="hb-card-heading">${resourceIcon('skill','purple')}<div><strong>${esc(sk.name)}</strong><div class="hb-card-id">v${sk.version} · ${sk.hbLocal?'当前 Agent 副本':'资源库引用'}</div></div><div class="hb-card-actions">${btn('编辑','hb-edit-skill',{cls:'ghost',icon:'edit',data:`data-id="${esc(sk.id)}"`})}${ib('close','hb-unlink-skill','取消关联 '+sk.name,`data-id="${esc(sk.id)}"`)}</div></div><p>${esc(sk.desc)}</p><div class="hb-skill-excerpt">${esc(sk.text)}</div></article>`).join('')||`<div class="hb-empty-resource"><p>尚未关联 Skill</p>${btn('从资源库选择','hb-link-skills',{icon:'plus'})}</div>`}</div>`;}
function hbMcpView(){return `<div class="hb-resource-toolbar"><strong>${hbConnections().length} 个 MCP · ${HB.config.tools.length} 个授权工具</strong>${btn('关联 MCP','hb-link-mcp',{cls:'primary',icon:'plus'})}</div><div class="hb-resource-list">${hbConnections().map(c=>`<article class="hb-mcp-card"><div class="hb-card-heading">${resourceIcon('plug','blue')}<div><strong>${esc(c.name)}</strong><div class="hb-card-id">${esc(c.transport)} · ${esc(c.version)}</div></div><div class="hb-card-actions">${btn('调整工具','hb-link-mcp',{cls:'ghost',data:`data-connection="${c.id}"`})}${ib('close','hb-unlink-mcp','取消关联 '+c.name,`data-id="${c.id}"`)}</div></div><p><span class="mono">${esc(c.url)}</span></p>${badge(c.health||'未验证')}<div class="hb-mcp-tools">${c.selectedTools.map(t=>`<div class="hb-mcp-tool">${icon('check')}<span>${esc(t.name)}</span><small>${t.readOnly?'只读':'需确认'}</small></div>`).join('')}</div></article>`).join('')||`<div class="hb-empty-resource"><p>尚未关联 MCP，选择服务与需要的工具。</p>${btn('关联 MCP','hb-link-mcp',{icon:'plus'})}</div>`}</div>`;}
function hbWorkspace(){return `<section class="hb-workspace" aria-label="对话创建 Agent"><div class="hb-workspace-bar">${btn('返回首页','hb-home',{cls:'ghost hb-back',icon:'back'})}<span class="hb-workspace-label" data-hb-name-label>${esc(HB.config.name||'新建 Agent')}</span><span data-hb-status>${hbStatus()}</span><div class="hb-pane-mobile-tabs">${btn('沟通','hb-pane',{cls:HB.mobilePane==='chat'?'soft-button':'ghost',data:'data-pane="chat"'})}${btn('配置','hb-pane',{cls:HB.mobilePane==='config'?'soft-button':'ghost',data:'data-pane="config"'})}</div><div class="hb-toolbar-actions">${btn('新建','hb-new',{cls:'ghost',icon:'plus',disabled:HB.generating})}${btn(HB.savedAppId?'保存修改':'保存 Agent','hb-save',{cls:'primary',data:'data-hb-save',disabled:HB.generating})}${btn('打开操场','hb-open-agent',{icon:'arrowup',disabled:HB.generating})}</div></div>
 <div class="hb-split" data-mobile-pane="${HB.mobilePane}"><section class="hb-conversation" aria-label="需求沟通"><div class="hb-pane-header"><div class="hb-pane-title">${icon('chat')}<strong>需求沟通</strong></div><span>创建助手 · Mock</span></div><div class="hb-transcript" tabindex="0" aria-label="创建对话记录">${hbMessages()}</div><div class="hb-chat-footer"><form class="hb-chat-compose" data-form="hb-chat"><textarea data-hb-input="chat" aria-label="补充 Agent 创建要求" placeholder="继续补充要求，或直接编辑右侧配置…" rows="2" ${HB.generating?'disabled':''}>${esc(HB.chatInput)}</textarea><div class="hb-compose-bottom"><span>Enter 发送 · Shift + Enter 换行</span><button type="submit" class="primary hb-submit" aria-label="发送补充要求" ${!HB.chatInput.trim()||HB.generating?'disabled':''}>${icon('up')}</button></div></form><div class="hb-chat-footnote"><span>模拟生成 · 不调用模型</span><span>修改不会自动发布</span></div></div></section>
 <section class="hb-editor" aria-label="Agent 创建配置"><div class="hb-editor-top">${hbEditorTabs()}</div><div class="hb-editor-body" id="hb-editor-body" role="tabpanel" tabindex="0">${HB.activeTab==='skills'?hbSkillsView():HB.activeTab==='mcp'?hbMcpView():hbOverview()}</div><footer class="hb-editor-foot"><span>${HB.savedAppId?'已关联应用草稿 d'+HB.appRevision:'保存后加入 Agent 操场'}</span>${btn('导出配置','hb-export',{cls:'ghost',icon:'download',disabled:HB.generating})}</footer></section></div><span class="hb-sr-announcer" role="status" aria-live="polite" id="hb-announcer"></span></section>`;}
V.P00=()=>HB.mode==='build'&&HB.ready?hbWorkspace():hbHome();
const hbOldPagingSpec=pagingSpec;
pagingSpec=function(){if(S.page==='P00')return HB.mode==='home'?{key:'P00-home-runs',size:5}:null;return hbOldPagingSpec();};
const hbOldApplyFilters=applyFilters;
applyFilters=function(){if(S.page==='P00'&&HB.mode==='build')return;return hbOldApplyFilters();};
const hbOldRender=render;
let hbLastRoute=S.page;
render=function(){if(S.page==='P00'&&hbLastRoute!=='P00')HB.mode='home';hbLastRoute=S.page;hbOldRender();const main=$('#main');if(S.page==='P00'){main.classList.add(HB.mode==='build'?'hb-build-page':'hb-home-page');main.classList.remove('dashboard-page');if(HB.mode==='build'){
  $('#breadcrumbs').insertAdjacentHTML('beforeend','<span class="crumb-slash">/</span><span class="crumb-object">对话创建</span>');
  hbUpdateChrome();
 }} };
function hbDraw({focus=null,scroll=false}={}){
 if(S.page!=='P00')return;
 const transcript=$('.hb-transcript'),sy=transcript?.scrollTop||0;
 const editor=$('#hb-editor-body'),ey=editor?.scrollTop||0;
 render();
 const t=$('.hb-transcript');if(t)t.scrollTop=scroll?t.scrollHeight:sy;
 const ed=$('#hb-editor-body');if(ed)ed.scrollTop=ey;
 if(focus)$(focus)?.focus({preventScroll:true});
}
function hbRefreshEditor(){if(S.page!=='P00'||HB.mode!=='build')return;const ed=$('#hb-editor-body'),top=ed?.scrollTop||0;if(ed){ed.innerHTML=HB.activeTab==='skills'?hbSkillsView():HB.activeTab==='mcp'?hbMcpView():hbOverview();ed.scrollTop=top;}const tabs=$('.hb-editor-top');if(tabs)tabs.innerHTML=hbEditorTabs();hbUpdateChrome();}
function hbRefreshMessages(){const t=$('.hb-transcript');if(t){t.innerHTML=hbMessages();t.scrollTop=t.scrollHeight;}}
function hbAnnounce(s){const el=$('#hb-announcer');if(el)el.textContent=s;else announce(s);}
function hbScene(text){if(/代码|开发|编程|报错/.test(text))return 'developer';if(/文案|内容创作|营销|公众号/.test(text))return 'writing';if(/分析|数据报表|经营|统计/.test(text))return 'analysis';if(/文档|知识|制度|资料/.test(text)&&!(/客服|订单|物流/.test(text)))return 'knowledge';if(/材料|校验|审批/.test(text))return 'review';if(/客服|售后|订单|物流|咨询/.test(text))return 'customer';return 'general';}
function hbPlan(text){
 const scene=hbScene(text),names={customer:'售后咨询助手',writing:'内容创作助手',analysis:'业务数据分析助手',developer:'开发助手',knowledge:'文档问答助手',review:'材料校验助手',general:'业务助手'};
 const named=text.match(/(?:命名为|名称为|叫做)[「“"']?([^，。\n」”"']{1,30})/);
 const name=named?named[1].trim():names[scene];
 const roles={customer:'处理客户咨询，查询授权订单与物流信息',writing:'根据已提供资料撰写内容，遵守品牌表达与事实边界',analysis:'分析授权数据，区分数据事实与推断',developer:'理解代码与错误，遵守项目规范提供实现建议',knowledge:'检索授权文档，根据引用来源回答问题',review:'逐项检查材料与业务规则，明确标记缺失项',general:'根据用户目标与已授权资源完成业务任务'};
 let prompt=`## 角色\n你是${name}，负责${roles[scene]}。\n\n## 任务\n${text.trim()}\n\n## 执行规则\n1. 先确认任务对象、必要参数和授权范围，缺少信息时先追问。\n2. 仅使用已经关联的 Skills 与 MCP 工具，不假设不存在的能力。\n3. 基于已获得的数据和资料回答；工具失败时保留错误，不编造结果。\n4. 未经明确确认，不执行退款、删除、支付等有副作用的操作。\n\n## 输出要求\n先给出结果，再提供必要的依据；区分事实、建议和未确认的信息。`;
 if(HB.attachments.length)prompt+='\n\n## 补充资料\n'+HB.attachments.map(a=>'文件：'+a.name+'\n'+a.text).join('\n\n');
 const skills=(scene==='customer'?['order-service','reply-format']:['reply-format']).filter(id=>S.data.skills.some(s=>s.id===id));
 const tools=scene==='customer'?S.data.connections.flatMap(c=>c.tools.filter(t=>['lookup_order','lookup_status'].includes(t.name)).map(t=>c.id+':'+t.name)):[];
 return {name,goal:text,model:FIXTURES.models[0],prompt,skills,tools,scene};
}
function hbReduced(){return matchMedia('(prefers-reduced-motion: reduce)').matches||document.body.classList.contains('no-motion');}
function hbAnimate(rect,text){
 const split=$('.hb-split');if(!split||hbReduced())return;
 // Measure the final composer before temporarily expanding the conversation pane.
 const target=$('.hb-chat-compose'),end=target?.getBoundingClientRect();
 split.classList.add('hb-split-start');void split.offsetWidth;
 requestAnimationFrame(()=>requestAnimationFrame(()=>split.classList.remove('hb-split-start')));
 if(rect&&target&&end){
  target.style.opacity='0';
  const ghost=document.createElement('div');ghost.className='hb-start-form hb-ghost-composer';ghost.setAttribute('aria-hidden','true');ghost.inert=true;
  ghost.innerHTML=`${icon('plus')}<span style="flex:1;text-align:left;color:#74808e;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;font-size:13px">${esc(text)}</span><span class="arrow-round">${icon('arrow')}</span>`;
  Object.assign(ghost.style,{left:rect.left+'px',top:rect.top+'px',width:rect.width+'px',height:rect.height+'px'});document.body.append(ghost);
  ghost.animate([{left:rect.left+'px',top:rect.top+'px',width:rect.width+'px',height:rect.height+'px',borderRadius:'28px',opacity:1},{left:end.left+'px',top:end.top+'px',width:end.width+'px',height:end.height+'px',borderRadius:'14px',opacity:.2}],{duration:740,easing:'cubic-bezier(.22,.74,.22,1)',fill:'forwards'}).finished.finally(()=>{ghost.remove();if(target.isConnected)target.style.opacity='';});
 }
}
function hbStart(text,replace=false){
 text=String(text||'').trim();if(!text||HB.generating)return;
 if(text.length>5000){notify('需求内容最多 5000 个字符。');return;}
 if(HB.ready&&HB.dirty&&!replace){
  HB.pendingStart=text;
  openModal('开始新的创建',note('当前创建草稿尚未保存。开始新建会替换当前对话与草稿。','warn'),btn('继续当前草稿','close-modal')+btn('放弃并新建','hb-replace-start',{cls:'danger-button'}),'hb-new-confirm');return;
 }
 const rect=$('.hb-start-form')?.getBoundingClientRect();
 const cfg=hbPlan(text),token=HB.generationToken+1;
 Object.assign(HB,{mode:'build',ready:true,generating:true,phase:0,config:cfg,input:'',chatInput:'',stagedSkills:[],dirty:true,savedAppId:null,appRevision:null,activeTab:'overview',mobilePane:innerWidth<=820?'chat':'config',messages:[{role:'user',text},{role:'assistant',text:'正在整理需求并生成配置草稿。',pending:true}],generationToken:token,visiblePrompt:'',lastChange:null,createdAt:timeLocal()});
 render();hbAnimate(rect,text);window.scrollTo(0,0);
 const delay=hbReduced()?60:370;
 function phase(n){if(token!==HB.generationToken)return;HB.phase=n;hbRefreshMessages();hbUpdateChrome();}
 setTimeout(()=>{phase(1);const chars=cfg.prompt.length;let step=0;const count=hbReduced()?1:9;const timer=setInterval(()=>{if(token!==HB.generationToken){clearInterval(timer);return;}step++;HB.visiblePrompt=cfg.prompt.slice(0,Math.ceil(chars*step/count));const ed=$('[data-hb-field="prompt"]');if(ed&&HB.generating)ed.value=HB.visiblePrompt;if(step>=count)clearInterval(timer);},hbReduced()?10:70);},delay);
 setTimeout(()=>{phase(2);},delay+(hbReduced()?30:730));
 setTimeout(()=>{phase(3);},delay+(hbReduced()?60:1110));
 setTimeout(()=>{
  if(token!==HB.generationToken)return;
  HB.phase=4;HB.generating=false;HB.visiblePrompt=HB.config.prompt;
  HB.messages[1]={role:'assistant',text:`已生成「${cfg.name}」的配置草稿。可继续补充要求，也可以直接编辑右侧内容。`,changes:['Agent 名称与系统提示词已生成',`${cfg.skills.length} 个 Skills 已关联，可编辑或新增`,`${cfg.tools.length} 个 MCP 工具已关联，可调整授权`]};
  hbDraw({scroll:true,focus:'[data-hb-input="chat"]'});hbCache();hbAnnounce('配置草稿生成完成，可编辑提示词、Skills 与 MCP。');
 },delay+(hbReduced()?100:1510));
}
function hbFollowup(text){
 text=String(text||'').trim();if(!text||HB.generating)return;if(text.length>5000){notify('补充要求最多 5000 个字符。');return;}
 const before=clone({config:HB.config,stagedSkills:HB.stagedSkills});
 HB.messages.push({role:'user',text});HB.chatInput='';let changes=[];
 const rename=text.match(/(?:命名为|名称(?:改|修改)为|改名为|名字改成)[「“"']?([^，。\n」”"']{1,40})/);
 if(rename){HB.config.name=rename[1].trim();changes.push('Agent 名称已更新');}
 const remove=/取消|移除|去掉|解除|不要关联/.test(text);
 const requestedSkills=S.data.skills.filter(s=>text.toLowerCase().includes(s.name.toLowerCase()));
 if(requestedSkills.length&&/关联|添加|取消|移除|去掉/.test(text)){
  for(const sk of requestedSkills){HB.config.skills=remove?HB.config.skills.filter(id=>id!==sk.id):[...new Set([...HB.config.skills,sk.id])];}
  changes.push((remove?'已取消关联：':'已关联：')+requestedSkills.map(s=>s.name).join('、'));
 }
 const services=S.data.connections.filter(c=>text.toLowerCase().includes(c.name.toLowerCase()));
 if(services.length&&/关联|添加|取消|移除|去掉/.test(text)){
  const keys=services.flatMap(c=>c.tools.map(t=>c.id+':'+t.name));
  HB.config.tools=remove?HB.config.tools.filter(k=>!keys.includes(k)):[...new Set([...HB.config.tools,...keys])];
  changes.push((remove?'已取消 MCP：':'已关联 MCP：')+services.map(c=>c.name).join('、'));
 }
 if(!rename||(!requestedSkills.length&&!services.length)){
  HB.config.prompt+='\n\n## 补充要求\n'+text;
  changes.push('补充要求已追加到系统提示词，手工编辑内容保留');
 }
 HB.lastChange=before;HB.dirty=true;
 HB.messages.push({role:'assistant',text:'已更新当前配置草稿。请在右侧核对后保存。',changes});
 hbDraw({scroll:true,focus:'[data-hb-input="chat"]'});hbCache();hbAnnounce('补充要求已应用到草稿。');
}
function hbOpenSkills(){
 HB.picker={type:'skills',selected:new Set(HB.config.skills)};
 const all=[...S.data.skills,...HB.stagedSkills.filter(s=>!S.data.skills.some(x=>x.id===s.id))];
 const body=`<div class="hb-picker-search"><input data-hb-picker-search aria-label="搜索 Skills" placeholder="搜索名称或用途…"><span data-hb-selected-count>已选 ${HB.picker.selected.size} 项</span></div><div class="hb-picker-list">${all.map(sk=>`<label class="hb-picker-row" data-hb-filter-row><input type="checkbox" data-hb-resource="skills" value="${esc(sk.id)}" ${HB.picker.selected.has(sk.id)?'checked':''}><span><strong>${esc(sk.name)}</strong><small>${esc(sk.desc)}</small></span><span class="hb-picker-meta">v${sk.version} · ${sk.hbLocal?'当前草稿':'资源库'}</span></label>`).join('')}</div><div class="inline-empty" data-hb-picker-empty hidden>没有匹配的 Skills</div>`;
 openModal('关联 Skills',body,btn('取消','close-modal')+btn('确认关联','hb-apply-resources',{cls:'primary'}),'hb-picker',true);$('#modal').classList.add('hb-resource-dialog');
}
function hbOpenMcp(){
 HB.picker={type:'mcp',selected:new Set(HB.config.tools)};
 const body=`<div class="hb-picker-search"><input data-hb-picker-search aria-label="搜索 MCP 或工具" placeholder="搜索 MCP 服务或工具…"><span data-hb-selected-count>已选 ${HB.picker.selected.size} 项</span></div><div class="hb-picker-list">${S.data.connections.map(c=>`<section class="hb-picker-group" data-hb-filter-row><div class="hb-picker-group-head">${icon('plug')}<strong>${esc(c.name)}</strong>${badge(c.health||'未验证')}<small>${esc(c.transport)}</small></div>${c.tools.map(t=>`<label class="hb-picker-row"><input type="checkbox" data-hb-resource="mcp" value="${esc(c.id+':'+t.name)}" ${HB.picker.selected.has(c.id+':'+t.name)?'checked':''}><span><strong>${esc(t.name)}</strong><small>${esc(t.desc)}</small></span><span class="hb-picker-meta">${t.readOnly?'只读':'写操作 · 需确认'}</span></label>`).join('')||'<p class="small muted">工具目录尚未获取</p>'}</section>`).join('')}</div><div class="inline-empty" data-hb-picker-empty hidden>没有匹配的 MCP 工具</div>`;
 openModal('关联 MCP 与工具',body,btn('取消','close-modal')+btn('确认关联','hb-apply-resources',{cls:'primary'}),'hb-picker',true);$('#modal').classList.add('hb-resource-dialog');
}
function hbOpenSkillEditor(id=null){
 const sk=id?hbSkill(id):null;HB.editSkillId=id;HB.skillEditorMode='编辑';
 const body=`<div class="hb-skill-form"><div class="form-columns">${field('Skill 名称','hb-skill-name',sk?.name||'',{required:true,placeholder:'例如：service-answer-policy',help:'字母、数字、连字符或下划线，最多 64 个字符。'})}${field('用途','hb-skill-desc',sk?.desc||'',{required:true,placeholder:'描述此 Skill 的任务'})}</div><div class="hb-editor-mode">${btn('编辑','hb-skill-mode',{cls:'soft-button',data:'data-mode="编辑"'})}${btn('预览','hb-skill-mode',{cls:'ghost',data:'data-mode="预览"'})}</div><div data-hb-skill-edit>${field('SKILL.md','hb-skill-body',sk?.text||'# '+(sk?.name||'service-policy')+'\n\n## 任务\n\n## 执行规则\n\n## 输出要求\n',{required:true,area:true,rows:13,help:sk&&!sk.hbLocal?'修改保存为当前 Agent 的独立副本，不覆盖其他 Agent 的引用。':'保存到当前 Agent 草稿；保存 Agent 后写入资源库。'})}</div><article class="message-content" data-hb-skill-preview hidden></article></div>`;
 openModal(sk?'编辑 Skill':'新增 Skill',body,btn('取消','close-modal')+btn('保存到当前草稿','hb-save-skill',{cls:'primary'}),'hb-skill',true);$('#modal').classList.add('hb-skill-dialog');
}
function hbSaveSkill(){
 if(!validate([['hb-skill-name','Skill 名称'],['hb-skill-desc','用途'],['hb-skill-body','SKILL.md']],[['hb-skill-name',v=>/^[A-Za-z0-9_-]{1,64}$/.test(v),'名称仅允许字母、数字、下划线或连字符。'],['hb-skill-body',v=>new Blob([v]).size<=131072,'SKILL.md 最多 128 KB。']]))return;
 const old=HB.editSkillId?hbSkill(HB.editSkillId):null,name=val('hb-skill-name').trim();
 if(!old&&[...S.data.skills,...HB.stagedSkills].some(s=>s.name===name)){fieldError('hb-skill-name','同名 Skill 已存在，请更换名称或关联已有 Skill。');return;}
 let newName=name;
 if(old&&!old.hbLocal&&name===old.name)newName=(name.slice(0,56)+'-custom').slice(0,64);
 const occupied=[...S.data.skills,...HB.stagedSkills].filter(s=>s.id!==old?.id&&s.name===newName);
 if(occupied.length){fieldError('hb-skill-name','同名副本已存在，请使用不同的名称。');return;}
 const id=old?.hbLocal?old.id:hbUid('skill'),next={id,name:newName,desc:val('hb-skill-desc').trim(),text:val('hb-skill-body'),status:'启用',version:old?.hbLocal?old.version+(S.data.skills.some(s=>s.id===id)?1:0):1,updated:timeLocal(),hbLocal:true,sourceId:old?.sourceId||old?.id||null};
 HB.stagedSkills=HB.stagedSkills.filter(s=>s.id!==id);HB.stagedSkills.push(next);
 HB.config.skills=[...new Set(HB.config.skills.map(k=>k===HB.editSkillId?id:k).concat(id))];
 hbMarkDirty();closeModal(true);hbDraw();notify(old&&!old.hbLocal?'已生成当前 Agent 的 Skill 副本，原资源未修改。':'Skill 已保存到当前创建草稿。');
}
function hbValidate(){
 let first=null;
 $$('[data-hb-error]').forEach(el=>{el.hidden=true;el.textContent='';});$$('[data-hb-field]').forEach(el=>el.removeAttribute('aria-invalid'));
 for(const [key,msg] of [['name','请输入 1–64 个字符的 Agent 名称。'],['prompt','系统提示词不能为空。']]){
  if(!HB.config[key]?.trim()||(key==='name'&&HB.config.name.length>64)){
   if(HB.activeTab!=='overview'){HB.activeTab='overview';hbDraw();}
   const field=$(`[data-hb-field="${key}"]`),error=$(`[data-hb-error="${key}"]`);if(field)field.setAttribute('aria-invalid','true');if(error){error.hidden=false;error.textContent=msg;}first||=field;
  }
 }
 if(first){first.focus();return false;}return true;
}
function hbSave({silent=false,newCopy=false}={}){
 if(HB.generating||!hbValidate())return false;
 if(S.dirty){notify('其他页面存在未保存修改，请先处理后保存 Agent。');return false;}
 let existing=!newCopy&&HB.savedAppId?S.data.apps.find(a=>a.id===HB.savedAppId):null;
 const oldCfg=existing&&S.data.appConfigs?.[existing.id];
 const actualRevision=existing?.id===S.activeApp?S.data.revision:oldCfg?.revision;
 if(existing&&HB.appRevision!==null&&actualRevision!==HB.appRevision){
  openModal('Agent 配置已有更新',note('该 Agent 已在其他编辑区修改。当前创建草稿已保留，不会覆盖已有配置。','warn'),btn('继续编辑','close-modal')+btn('另存为新 Agent','hb-save-copy',{cls:'primary'}),'hb-conflict');return false;
 }
 if(existing&&!HB.dirty){if(!silent)notify('当前 Agent 草稿已保存。');return true;}
 const id=existing?.id||hbUid('agent'),revision=existing?(HB.appRevision||1)+1:1;
 const m=clone(FIXTURES.members[0]);Object.assign(m,{id:'coordinator',name:HB.config.name,role:HB.config.goal,goal:HB.config.goal,prompt:HB.config.prompt,model:HB.config.model,skills:clone(HB.config.skills),tools:clone(HB.config.tools),temperature:'0.2',topP:'',context:'最小必要上下文',memory:'成员私有',maxTurns:'8',timeout:'60'});
 const preserved=oldCfg?.experience||normalizeMobileHome({...defaultExperience(),title:HB.config.name,description:'',mobileStyle:'chatgpt',welcome:'有什么可以帮您？'});
 const cfg={...(oldCfg||{}),members:[m],allowTargets:[],revision,release:oldCfg?.release||'未发布',releaseHistory:oldCfg?.releaseHistory||[],experience:preserved};
 const app={...(existing||{}),id,name:HB.config.name,goal:HB.config.goal,kind:'单 Agent',mode:'自主 ReAct',members:1,version:existing?.version||null,draft:revision,status:existing?.version?'已发布':'草稿',icon:HB.config.scene==='developer'?'code':HB.config.scene==='analysis'?'activity':'chat',updated:timeLocal(),createdFrom:'home-builder'};
 // Commit resource copies and a new application record in one explicit local operation.
 for(const sk of HB.stagedSkills.filter(sk=>HB.config.skills.includes(sk.id))){
  const prev=S.data.skills.find(s=>s.id===sk.id);
  if(prev){if(prev.text!==sk.text||JSON.stringify(prev.files||[])!==JSON.stringify(sk.files||[])||JSON.stringify(prev.directories||[])!==JSON.stringify(sk.directories||[])){S.data.skillHistory[sk.id]||=[];S.data.skillHistory[sk.id].push(clone(prev));Object.assign(prev,clone(sk));}}
  else S.data.skills.push(clone(sk));
 }
 if(existing)Object.assign(existing,app);else S.data.apps.push(app);
 S.data.appConfigs||={};S.data.appConfigs[id]=clone(cfg);
 if(S.activeApp===id){Object.assign(S.data,clone(cfg));S.member='coordinator';}
 commit();
 Object.assign(HB,{savedAppId:id,appRevision:revision,dirty:false,lastChange:null});hbCache();hbDraw();
 if(!silent)notify(S.storageAvailable?'Agent 草稿已保存到此浏览器；未发布。':'Agent 草稿已保留在当前页面；浏览器存储受限，建议导出配置。');
 hbAnnounce('Agent 草稿已保存。');return true;
}
function hbGoHome(){if(HB.generating){HB.generationToken++;HB.generating=false;HB.visiblePrompt=HB.config.prompt;HB.phase=4;HB.messages=HB.messages.map(m=>m.pending?{role:'assistant',text:'已保留当前配置草稿。',changes:['可继续编辑提示词与资源关联']}:m);}HB.mode='home';hbCache();render();$('.hb-start-form textarea')?.focus({preventScroll:true});}
const hbOldNavigate=navigate;
navigate=function(page){if(page==='P00'&&S.page==='P00'&&HB.mode==='build'){hbGoHome();return;}return hbOldNavigate(page);};
const hbOldGuard=guardNavigation;
guardNavigation=function(target,callback){
 if(S.page==='P00'&&HB.mode==='build'&&HB.ready&&HB.dirty&&target!=='P00'){
  HB.pendingNav={target,callback};
  openModal('离开创建工作区',note('当前 Agent 尚未保存到操场。可以保留创建草稿后离开，或先保存 Agent。','warn'),btn('继续编辑','close-modal')+btn('保留草稿并离开','hb-nav-keep')+btn('保存并离开','hb-nav-save',{cls:'primary',disabled:HB.generating}),'hb-navigation');return;
 }
 return hbOldGuard(target,callback);
};
Object.assign(ACTIONS,{
 'hb-seed':el=>{const t=HB_HOME_TEMPLATES.find(t=>t.id===el.dataset.seed);if(t)hbStart(t.request);},
 'hb-template':el=>{const t=HB_HOME_TEMPLATES.find(t=>t.id===el.dataset.id);if(t)hbStart(t.request);},
 'hb-home':hbGoHome,
 'hb-resume':()=>{HB.mode='build';render();hbAnimate(null,'');$('.hb-transcript')?.scrollTo(0,999999);},
 'hb-replace-start':()=>{const text=HB.pendingStart;closeModal(true);hbStart(text,true);},
 'hb-new':()=>{if(HB.dirty)openModal('新建 Agent',note('新建会替换当前对话和未保存配置。','warn'),btn('取消','close-modal')+btn('放弃并新建','hb-reset',{cls:'danger-button'}),'hb-new');else ACTIONS['hb-reset']();},
 'hb-reset':()=>{closeModal(true);HB.generationToken++;Object.assign(HB,{mode:'home',ready:false,generating:false,input:'',chatInput:'',attachments:[],messages:[],dirty:false,savedAppId:null,appRevision:null,stagedSkills:[],lastChange:null});try{localStorage.removeItem(HB_CACHE_KEY);}catch{}render();$('.hb-start-form textarea')?.focus();},
 'hb-tab':el=>{if(HB.generating)return;HB.activeTab=el.dataset.tab;hbRefreshEditor();$(`[data-action="hb-tab"][data-tab="${HB.activeTab}"]`)?.focus({preventScroll:true});},
 'hb-pane':el=>{HB.mobilePane=el.dataset.pane;hbDraw();},
 'hb-link-skills':hbOpenSkills,'hb-link-mcp':hbOpenMcp,
 'hb-apply-resources':()=>{if(!HB.picker)return;HB.config[HB.picker.type==='skills'?'skills':'tools']=[...HB.picker.selected];HB.picker=null;hbMarkDirty();closeModal(true);hbDraw();hbAnnounce('关联资源已更新。');},
 'hb-new-skill':()=>hbOpenSkillEditor(),
 'hb-edit-skill':el=>hbOpenSkillEditor(el.dataset.id),
 'hb-save-skill':hbSaveSkill,
 'hb-skill-mode':el=>{const preview=el.dataset.mode==='预览';$('[data-hb-skill-preview]').innerHTML=formatText(val('hb-skill-body'));$('[data-hb-skill-edit]').hidden=preview;$('[data-hb-skill-preview]').hidden=!preview;$$('[data-action="hb-skill-mode"]').forEach(b=>b.className=b===el?'soft-button':'ghost');},
 'hb-unlink-skill':el=>{HB.config.skills=HB.config.skills.filter(id=>id!==el.dataset.id);hbMarkDirty();hbDraw();},
 'hb-unlink-mcp':el=>{HB.config.tools=HB.config.tools.filter(k=>!k.startsWith(el.dataset.id+':'));hbMarkDirty();hbDraw();},
 'hb-copy-prompt':()=>copyText(HB.config.prompt),
 'hb-save':()=>hbSave(),
 'hb-save-copy':()=>{closeModal(true);hbSave({newCopy:true});},
 'hb-open-agent':()=>{if(!hbSave({silent:true}))return;switchApplication(HB.savedAppId,'P06');},
 'hb-export':()=>downloadFile('agent-creation-draft.json',JSON.stringify({schema:1,mock:true,application_id:HB.savedAppId,revision:HB.appRevision,agent:HB.config,skills:hbSelectedSkills(),mcp:hbConnections().map(c=>({id:c.id,name:c.name,url:c.url,tools:c.selectedTools.map(t=>t.name),health:c.health})),conversation:HB.messages.filter(m=>!m.pending),published:false},null,2),'application/json;charset=utf-8'),
 'hb-undo':()=>{if(!HB.lastChange)return;const x=HB.lastChange;HB.config=clone(x.config);HB.stagedSkills=clone(x.stagedSkills);HB.lastChange=null;HB.dirty=true;HB.messages.push({role:'assistant',text:'已撤销上一轮自动配置修改，恢复到补充要求前的草稿。'});hbDraw({scroll:true});hbCache();},
 'hb-nav-keep':()=>{const p=HB.pendingNav;HB.pendingNav=null;closeModal(true);hbCache();hbOldGuard(p.target,p.callback);},
 'hb-nav-save':()=>{const p=HB.pendingNav;closeModal(true);if(hbSave({silent:true})){HB.pendingNav=null;hbOldGuard(p.target,p.callback);}},
 'hb-observe-all':()=>{S.recordTab='Agent 运行';Object.assign(S.observe,{category:'全部分类',agent:'all',session:'all',query:'',sessionQuery:'',status:'全部状态',range:'全部时间'});resetObservePages();navigate('P20');},
 'hb-attach':()=>{let input=$('#hb-attachment-input');if(!input){input=document.createElement('input');input.type='file';input.id='hb-attachment-input';input.accept='.txt,.md,.json';input.hidden=true;document.body.append(input);input.addEventListener('change',async()=>{const file=input.files?.[0];if(!file)return;if(file.size>131072){notify('需求文档最大为 128 KB。');input.value='';return;}const text=await file.text();HB.attachments.push({name:file.name,text});input.value='';hbCache();render();notify('文档已加入本地需求上下文，未上传。');});}input.click();},
 'hb-remove-attachment':el=>{HB.attachments.splice(Number(el.dataset.index),1);hbCache();render();}
});
document.addEventListener('input',e=>{
 const el=e.target,k=el.dataset.hbInput;
 if(k){if(k==='initial')HB.input=el.value;else HB.chatInput=el.value;const send=el.closest('form')?.querySelector('[type="submit"]');if(send)send.disabled=!el.value.trim()||HB.generating;return;}
 const f=el.dataset.hbField;if(f){HB.config[f]=el.value;el.removeAttribute('aria-invalid');const err=$(`[data-hb-error="${f}"]`);if(err)err.hidden=true;hbMarkDirty();return;}
 if(el.hasAttribute('data-hb-picker-search')){let count=0;$$('[data-hb-filter-row]',$('#modal')).forEach(row=>{row.hidden=!row.textContent.toLowerCase().includes(el.value.trim().toLowerCase());if(!row.hidden)count++;});const empty=$('[data-hb-picker-empty]');if(empty)empty.hidden=count>0;}
});
document.addEventListener('change',e=>{
 const el=e.target;if(el.dataset.hbField){HB.config[el.dataset.hbField]=el.value;hbMarkDirty();}
 if(el.dataset.hbResource&&HB.picker){if(el.checked)HB.picker.selected.add(el.value);else HB.picker.selected.delete(el.value);if(S.modal)S.modal.dirty=true;const count=$('[data-hb-selected-count]');if(count)count.textContent='已选 '+HB.picker.selected.size+' 项';}
});
document.addEventListener('submit',e=>{
 const kind=e.target.dataset.form;if(!['hb-initial','hb-chat'].includes(kind))return;e.preventDefault();
 if(kind==='hb-initial')hbStart(HB.input);else hbFollowup(HB.chatInput);
});
document.addEventListener('keydown',e=>{
 const el=e.target;
 if(el.dataset.hbInput&&e.key==='Enter'&&!e.shiftKey&&!e.isComposing){e.preventDefault();e.stopPropagation();if(el.dataset.hbInput==='initial')hbStart(HB.input);else hbFollowup(HB.chatInput);}
 if(el.classList.contains('hb-editor-tab')&&['ArrowLeft','ArrowRight','Home','End'].includes(e.key)){
  e.preventDefault();e.stopPropagation();const all=$$('.hb-editor-tab'),i=all.indexOf(el),idx=e.key==='Home'?0:e.key==='End'?all.length-1:(i+(e.key==='ArrowRight'?1:-1)+all.length)%all.length;all[idx]?.click();
 }
},true);
window.addEventListener('beforeunload',e=>{if(HB.ready&&HB.dirty){hbCache();e.preventDefault();e.returnValue='';}});
// Keep the existing 28 routes; an explicit homepage is the sole hero-title exception.
S.query.P00='';Object.keys(S.filters).filter(k=>k.startsWith('P00-')).forEach(k=>delete S.filters[k]);
render();

