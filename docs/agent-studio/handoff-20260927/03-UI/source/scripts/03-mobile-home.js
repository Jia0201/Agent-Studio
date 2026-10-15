
/*
 * Mobile AI-home correction + task-first workbench revision.
 * Keeps all original routes and business actions. No external requests.
 * Mobile styles are reference patterns, not official clients or model integrations.
 */
const MOBILE_STYLES = Object.freeze([
 {id:'chatgpt',name:'ChatGPT 风格',pattern:'极简对话',avatar:false,questions:false,tools:false},
 {id:'doubao',name:'豆包风格',pattern:'头像与快捷提问',avatar:true,questions:true,tools:false},
 {id:'gemini',name:'Gemini 风格',pattern:'留白与轻量输入',avatar:true,questions:false,tools:false},
 {id:'qwen',name:'千问风格',pattern:'快捷能力与对话',avatar:true,questions:true,tools:true},
 {id:'deepseek',name:'DeepSeek 风格',pattern:'聚焦提问',avatar:true,questions:false,tools:true}
]);
const mobileStyle = id => MOBILE_STYLES.find(s=>s.id===id)||MOBILE_STYLES[0];
function normalizeMobileHome(source){
 const e=clone(source||defaultExperience());
 if(!e.mobileSchema){
  Object.assign(e,{mobileSchema:1,mobileStyle:'chatgpt',mobileTemplateId:'mobile-chatgpt',inputHint:'输入消息',showAvatar:false,showQuestions:false,showShortcuts:e.template==='服务入口',showHistory:false,showTools:false,showAttachment:true,showVoice:false,h5Id:''});
  if(e.description==='查询订单、核对物流，获得有依据的服务答复。')e.description='';
 }
 e.mobileStyle=MOBILE_STYLES.some(s=>s.id===e.mobileStyle)?e.mobileStyle:'chatgpt';
 e.title=e.title??activeApp().name;e.welcome=e.welcome??'有什么可以帮您？';e.description=e.description??'';
 e.heroVisible=e.heroVisible!==false;e.inputHint=e.inputHint??'输入消息';
 e.modules=e.modules||clone(MODULE_DEFAULTS);e.sections=e.sections||[];
 e.question=e.question??'';e.questions=e.questions||[e.question].filter(Boolean);
 e.visibility=e.visibility||'全部成员';e.card=e.card||'物流信息卡';e.revision=e.revision||1;
 return e;
}
const ensureBeforeMobile=ensureDesignData;
ensureDesignData=function(){
 ensureBeforeMobile();
 if(S.mobileLastApp&&S.mobileLastApp!==S.activeApp){clearMobileSession();S.phoneSource='draft';}
 S.mobileLastApp=S.activeApp;
 S.data.experience=normalizeMobileHome(S.data.experience);
 S.data.mobileTemplates ||= MOBILE_STYLES.map(s=>({id:'mobile-'+s.id,name:s.name,builtin:true,style:s.id,pattern:s.pattern}));
 S.data.mobileHomeByApp ||= {};
 S.data.mobileHomeByApp[S.activeApp] ||= {current:null,releases:[]};
};
ensureDesignData();
S.committed=clone(S.data);
Object.assign(S,{phoneSource:'draft',phoneSession:null,phoneMessages:[],phoneRun:null,phoneVersion:null,phoneDraft:'',experienceTab:'首页',mobileTemplateQuery:'',mobilePreviewMode:'首页'});
pageInfo.P18=['AI 对话首页配置','建设'];
for(const [,items] of navGroups){const item=items.find(x=>x[0]==='P18');if(item)item[2]='AI 对话首页';}
function mobileReleaseRecord(){return S.data.mobileHomeByApp[S.activeApp];}
function savedMobileHome(){return normalizeMobileHome(S.committed.experience);}
function mobileHomeSource(){
 if(S.phoneSession)return {home:S.phoneSession.home,version:S.phoneSession.homeVersion,source:S.phoneSession.source};
 if(S.phoneSource==='published'){
  const record=mobileReleaseRecord(),r=record.releases.find(r=>r.id===record.current);
  if(r)return {home:clone(r.snapshot),version:r.id,source:'published'};
  const legacy=S.data.releaseHistory.find(r=>r.version===S.data.release)?.snapshot?.experience;
  return legacy?{home:normalizeMobileHome(legacy),version:S.data.release+' / exp-'+legacy.revision,source:'published'}:null;
 }
 const home=savedMobileHome();return {home,version:'exp-'+home.revision,source:'draft'};
}
function templateHome(t){
 const e=normalizeMobileHome(t.config||S.data.experience),s=mobileStyle(t.style);
 if(t.builtin)Object.assign(e,{mobileStyle:s.id,showAvatar:s.avatar,showQuestions:s.questions,showShortcuts:false,showHistory:false,showTools:s.tools,showVoice:false,showAttachment:true});
 e.mobileTemplateId=t.id;return e;
}
function mobileStatusBar(){return `<div class="phone-status"><strong>9:41</strong><span class="island" aria-hidden="true"></span><span class="phone-status-icons" aria-hidden="true">▂▅▇ ▰</span></div>`;}
function mobileUIIcon(name,label,live,action='mobile-unavailable',extra=''){
 return live?ib(name,action,label,extra):`<span class="icon-button" aria-hidden="true">${icon(name)}</span>`;
}
function mobileQuestion(q,live){return live?btn(esc(q),'phone-example',{data:`data-input="${esc(q)}"`,icon:'arrow'}):`<button tabindex="-1" type="button">${esc(q)}${icon('arrow')}</button>`;}
function mobileComposer(e,live){
 const style=e.mobileStyle,showTools=e.showTools&&(style==='deepseek'||style==='qwen');
 return `<${live?'form':'div'} class="phone-compose" ${live?'data-form="phone"':''}><div class="mobile-composer"><input ${live?'data-compose="phone"':'readonly tabindex="-1"'} aria-label="${live?'手机体验消息':'手机输入区预览'}" placeholder="${esc(e.inputHint)}" value="${esc(live?S.phoneDraft:'')}"><div class="mobile-composer-row">${e.showAttachment?`<span class="mobile-plus">${mobileUIIcon('plus','添加附件',live,'mobile-attachment')}</span>`:''}${showTools?`<button type="button" class="mobile-composer-chip" ${live?'disabled title="当前连接未验证"':'tabindex="-1"'}>${style==='deepseek'?'深度思考':'深度研究'}</button>${style==='deepseek'?`<button type="button" class="mobile-composer-chip" ${live?'disabled title="当前连接未验证"':'tabindex="-1"'}>联网搜索</button>`:''}`:''}${e.showVoice?mobileUIIcon('mic','语音输入',live,'mobile-voice'):''}<button ${live?'type="submit"':'type="button" tabindex="-1"'} class="mobile-send" aria-label="发送手机体验消息" ${live&&!S.phoneDraft.trim()?'disabled':''}>${icon('up')}</button></div></div><div class="phone-homebar" aria-hidden="true"></div></${live?'form':'div'}>`;
}
function mobileHistory(live){
 const messages=live?S.phoneMessages:[];
 return `<div class="mobile-history"><span class="mobile-history-title">会话记录</span>${messages.length?messages.slice(-3).map(m=>mobileQuestion(m.text,live)).join(''):'<span class="compact-inline-note">暂无会话记录</span>'}</div>`;
}
function renderMobileHome(source,{live=false,mode='首页',mini=false}={}){
 const e=normalizeMobileHome(source),style=e.mobileStyle,isHome=mode==='首页',qs=(e.questions||[]).filter(Boolean),mods=e.modules.filter(m=>m.enabled);
 const avatar=style==='doubao'?`<span>${esc((e.title||'助').slice(0,1))}</span>`:icon(style==='gemini'?'spark':style==='deepseek'?'chat':style==='qwen'?'layers':'network');
 let content='';
 if(isHome){
  if(e.heroVisible||e.showAvatar)content+=`<div class="mobile-greeting">${e.showAvatar?`<span class="mobile-avatar">${avatar}</span>`:''}${e.heroVisible?`<h2>${esc(e.welcome)}</h2>${e.description?`<p>${esc(e.description)}</p>`:''}`:''}</div>`;
  const blocks={shortcuts:e.showShortcuts?`<div class="mobile-shortcuts">${mods.map(m=>live?btn(`${resourceIcon(m.icon,m.tint)}<span>${esc(m.name)}</span>`,'phone-example',{data:`data-input="${esc(m.input||m.name)}"`}):`<button type="button" tabindex="-1">${resourceIcon(m.icon,m.tint)}<span>${esc(m.name)}</span></button>`).join('')}</div>`:'',questions:e.showQuestions&&qs.length?`<div class="mobile-questions">${qs.map(q=>mobileQuestion(q,live)).join('')}</div>`:'',recent:e.showHistory?mobileHistory(live):''};
  const ordered=[...new Set([...(e.sections||[]).map(s=>s.id),'shortcuts','questions','recent'])];content+=ordered.map(k=>blocks[k]||'').join('');
  const h=e.h5Id&&S.data.homePresets.find(h=>h.id===e.h5Id);if(h)content+=`<div class="mobile-home-link">${live?btn(esc(h.name),'mobile-open-h5',{cls:'text-button',icon:'arrowup',data:`data-id="${h.id}"`}):`<button type="button" tabindex="-1">${esc(h.name)}${icon('arrowup')}</button>`}</div>`;
 }else{
  const messages=live?S.phoneMessages:[];
  content=messages.length?messages.map(m=>`<article class="message-turn"><div class="user-message"><div class="user-bubble">${esc(m.text)}</div></div>${assistantHead('S',e.title)}<div class="message-content">${formatText(m.answer)}</div>${m.card?businessCard(e.card):''}</article>`).join(''):'<div class="conversation-empty"><h2 style="font-size:15px">暂无消息</h2></div>';
 }
 return `<div class="phone-screen mobile-ai-screen" data-mobile-style="${style}" data-mobile-background="${esc(e.background||'纯白')}" data-mobile-mode="${isHome?'home':'conversation'}">${mobileStatusBar()}<div class="mobile-ai-nav">${mobileUIIcon('menu','会话记录',live,'mobile-history')}<div class="mobile-nav-name"><strong>${esc(e.title)}</strong>${style==='chatgpt'?icon('chevron'):''}</div>${mobileUIIcon('plus','新建会话',live,'new-phone-session')}</div><div class="mobile-ai-stage phone-messages ${isHome?'is-home':''}" ${live?'tabindex="0" aria-label="手机体验消息内容"':''}>${content}</div>${mobileComposer(e,live)}</div>`;
}
phonePreview=function(config){return renderMobileHome(config);};
phoneContent=function(preview=false){return preview?renderMobileHome(S.data.experience):phoneScreenContent();};
phoneScreenContent=function(){const src=mobileHomeSource();return src?renderMobileHome(src.home,{live:true,mode:S.experienceTab}):`<div class="phone-screen mobile-ai-screen">${mobileStatusBar()}${empty('首页未发布','',goBtn('配置首页','P18','primary'),'phone')}</div>`;};
// Old entry point now intentionally renders mobile content only.
desktopHomePreview=function(e=S.data.experience){return `<div class="phone-shell iphone17-shell">${renderMobileHome(e)}</div>`;};
function mobileEditorPreview(){return `<aside class="mobile-preview"><header class="mobile-preview-toolbar"><strong>手机预览</strong>${badge('当前草稿')}${ib('expand','full-home-preview','放大手机预览')}</header><div class="mobile-preview-stage"><div class="phone-shell iphone17-shell" id="live-home-preview">${renderMobileHome(S.data.experience)}</div></div><div class="mobile-preview-footer"><span>智能体验 · AI 对话首页</span><span>exp-${S.data.experience.revision}</span></div></aside>`;}
function mobileSwitch(key,value,label){return `<div class="switch-row"><span>${esc(label)}</span>${switchControl(key,value,label)}</div>`;}
function mobileTemplateCard(t){const e=templateHome(t),selected=S.data.experience.mobileTemplateId===t.id;return `<article class="mobile-template ${selected?'selected-template':''}" data-mobile-template-row data-name="${esc(t.name)}"><div class="template-thumb" role="button" tabindex="0" data-action="mobile-template-preview" data-id="${t.id}" aria-label="预览 ${esc(t.name)}"><span class="mobile-thumb-shell" aria-hidden="true">${renderMobileHome(e,{mini:true})}</span></div><div class="template-meta"><div class="row between"><h3>${esc(t.name)}</h3>${badge(t.builtin?'参考模板':'我的模板')}</div><div class="template-type">${esc(t.pattern||mobileStyle(t.style).pattern)}</div><div class="template-controls">${btn('预览','mobile-template-preview',{data:`data-id="${t.id}"`})}${btn(selected?'已选用':'使用模板','mobile-template-apply',{cls:selected?'':'primary',data:`data-id="${t.id}"`})}${!t.builtin?ib('edit','mobile-template-rename','重命名模板',`data-id="${t.id}"`):''}</div></div></article>`;}
function homeVersionTable(){
 const r=mobileReleaseRecord();return table(['首页版本','模板风格','来源草稿','状态','发布时间','操作'],r.releases.slice().reverse().map(v=>[esc(v.id),esc(mobileStyle(v.snapshot.mobileStyle).name),'exp-'+v.snapshot.revision,badge(v.id===r.current?'当前发布':'历史版本',v.id===r.current?'ok':''),esc(v.date),`<div class="row">${btn('预览','mobile-version-preview',{cls:'text-button',data:`data-id="${v.id}"`})}${v.id!==r.current?btn('回滚','mobile-version-rollback',{cls:'text-button',data:`data-id="${v.id}"`}):''}</div>`]));
}
V.P18=function(){
 const e=S.data.experience,head=heading('AI 对话首页配置',`<span data-design-dirty>${badge(S.dirty?'未保存修改':'已保存草稿',S.dirty?'warn':'')}</span>`+btn('保存草稿','save-experience')+btn('体验草稿','mobile-experience-draft',{icon:'phone'})+btn('发布首页','mobile-home-publish',{cls:'primary',icon:'arrowup'}));
 const scope=`<div class="mobile-scope"><span class="scope-label">配置应用</span>${choice('mobile-config-app',S.activeApp,S.data.apps.map(a=>({value:a.id,label:a.name})),{label:'配置应用'})}<span class="source-pill">智能体验 / 手机对话首页</span><span class="grow"></span>${S.homeTab==='页面布局'?btn('另存为模板','mobile-template-save',{cls:'ghost',icon:'copy'}):''}</div>`;
 const nav=tabs([{value:'页面布局',label:'页面配置'},'首页模板','H5 页面','版本记录'],S.homeTab,'design-home-tab');
 if(S.homeTab==='首页模板')return head+scope+nav+`<div class="mobile-template-query">${search('搜索首页模板…',S.mobileTemplateQuery,'mobile-templates')}<span class="grow"></span>${btn('另存为模板','mobile-template-save',{icon:'plus'})}</div><div class="mobile-template-grid" id="mobile-templates-list">${S.data.mobileTemplates.map(mobileTemplateCard).join('')}</div><div id="mobile-template-empty" hidden>${empty('没有匹配的模板','调整搜索关键词。','','search')}</div>`;
 if(S.homeTab==='H5 页面')return head+scope+nav+`<div class="toolbar">${search('搜索 H5 页面…',S.query.P18||'')}<span class="grow"></span>${btn('新增 H5 页面','new-home-link',{cls:'primary',icon:'plus'})}</div>`+table(['页面名称','地址 / 路由','配置状态','连接健康','首页入口','操作'],S.data.homePresets.map(h=>[nameCell(h.name,'','globe'),`<span class="mono">${esc(h.h5)}</span>`,badge(h.h5==='未连接'?'待配置':'已配置'),status('未验证'),badge(e.h5Id===h.id?'已选用':'未选用',e.h5Id===h.id?'blue':''),`<div class="row">${btn('编辑','open-home-link',{cls:'text-button',data:`data-id="${h.id}"`})}${btn(e.h5Id===h.id?'移除入口':'设为入口','mobile-bind-h5',{cls:'text-button',data:`data-id="${h.id}"`,disabled:h.h5==='未连接'})}</div>`]))+listFooter(S.data.homePresets.length);
 if(S.homeTab==='版本记录')return head+scope+nav+(mobileReleaseRecord().releases.length?homeVersionTable():empty('暂无独立首页版本','当前仍可使用应用发布快照；发布首页后在此保留独立版本。',btn('发布首页','mobile-home-publish',{cls:'primary'}),'git'));
 return head+scope+nav+`<div class="mobile-editor"><section class="mobile-form-stack" aria-label="手机首页配置表单"><section class="edit-section"><h3>模板与名称</h3><div class="form-columns">${fieldHtml('首页模板',choice('mobile-template',e.mobileTemplateId,S.data.mobileTemplates.map(t=>({value:t.id,label:t.name})),{label:'首页模板'}))}${field('应用显示名称','experience-title',e.title,{domain:'experience',required:true,attrs:'maxlength="64"'})}</div>${field('输入框占位文字','mobile-input-hint',e.inputHint,{attrs:'maxlength="80"'})}<div class="inline-field" style="margin-bottom:0"><span class="label">背景样式</span><div class="radio-choices">${['纯白','轻浅'].map(v=>btn(esc(v),'home-background',{cls:e.background===v?'radio-choice active':'radio-choice',data:`data-value="${v}" aria-pressed="${e.background===v}"`})).join('')}</div></div></section>
 <section class="edit-section"><div class="row between" style="margin-bottom:12px"><h3 style="margin:0">首屏内容</h3>${switchControl('heroVisible',e.heroVisible,'显示首屏文字')}</div>${field('首屏文字','mobile-welcome',e.welcome,{attrs:'maxlength="64"'})}${field('补充文字（选填）','mobile-description',e.description,{attrs:'maxlength="120"'})}${mobileSwitch('showAvatar',e.showAvatar,'显示应用图标')}${mobileSwitch('showQuestions',e.showQuestions,'显示快捷提问')}${e.showQuestions?field('快捷提问（每行一条）','mobile-questions',(e.questions||[]).join('\n'),{area:true,rows:3}):''}</section>
 <section class="edit-section"><h3>输入与会话</h3><div class="form-columns"><div>${mobileSwitch('showAttachment',e.showAttachment,'显示附件入口')}${mobileSwitch('showVoice',e.showVoice,'显示语音入口')}</div><div>${mobileSwitch('showTools',e.showTools,'显示模板能力控件')}${mobileSwitch('showHistory',e.showHistory,'显示会话记录')}</div></div><span class="field-help">控件显示不等于模型已支持该能力。</span></section>
 <section class="edit-section"><div class="row between" style="margin-bottom:12px"><h3 style="margin:0">快捷服务入口</h3>${switchControl('showShortcuts',e.showShortcuts,'显示快捷服务入口')}</div>${e.showShortcuts?`<div id="home-module-list">${e.modules.map(moduleRow).join('')}</div>${btn('添加入口','add-home-module',{cls:'add-module',icon:'plus'})}`:''}</section>
 <section class="edit-section"><h3>内容顺序与访问范围</h3>${e.sections.map(s=>`<div class="order-row">${icon(s.id==='shortcuts'?'grid':s.id==='questions'?'chat':'clock')}<span>${s.id==='questions'?'快捷提问':s.id==='recent'?'会话记录':'快捷服务入口'}</span>${ib('upsmall','move-section','上移内容',`data-id="${s.id}"`)}</div>`).join('')}<div class="rule"></div>${fieldHtml('可见范围',choice('design-visibility',e.visibility,['全部成员','空间编辑者','空间使用者'],{label:'首页可见范围'}))}${fieldHtml('H5 入口',choice('mobile-h5',e.h5Id||'',[{value:'',label:'不显示'},...S.data.homePresets.filter(h=>h.h5!=='未连接').map(h=>({value:h.id,label:h.name}))],{label:'首页 H5 入口'}))}${fieldHtml('结果卡片',choice('card-template',e.card,S.data.cards.map(c=>c.preview),{label:'默认结果卡片'}))}${goBtn('管理卡片','P25','text-button','arrow')}</section></section>${mobileEditorPreview()}</div>`;
};
V.P17=function(){
 const src=mobileHomeSource(),source=src?.source||S.phoneSource;
 return heading('智能体验',goBtn('AI 对话首页','P18','','panel')+goBtn('卡片配置','P25','ghost','grid')+btn(S.experiencePlaying?'停止回放':'回放示例',S.experiencePlaying?'stop-experience':'play-experience',{cls:'primary',icon:S.experiencePlaying?'stop':'play'}))+`<div class="mobile-scope phone-source-controls"><span class="scope-label">应用</span>${choice('design-experience-app',S.activeApp,S.data.apps.map(a=>({value:a.id,label:a.name})),{label:'选择体验应用'})}<span class="scope-label">首页版本</span>${choice('mobile-phone-source',source,[{value:'draft',label:'已保存草稿'},{value:'published',label:'已发布首页'}],{label:'手机首页配置来源'})}${badge(src?.version||'未发布',source==='published'&&src?'ok':'')}${src?`<span class="source-pill">${esc(mobileStyle(src.home.mobileStyle).name)}</span>`:''}<span class="grow"></span>${S.phoneSession?badge('当前会话已固定版本'):''}${btn('新建会话','new-phone-session',{cls:'ghost',icon:'plus'})}</div><div class="experience-runtime"><section class="experience-phone-stage"><div class="device-label"><strong>手机体验</strong>${segment(['首页','对话'],S.experienceTab,'experience-tab')}</div><div class="phone-shell iphone17-shell">${phoneScreenContent()}</div></section><section class="inspector-panel"><header class="inspector-tabs">${tabs(['执行链路','思考过程','调用工具','对话日志'],S.inspectorTab,'design-inspector-tab')}${ib('download','export-phone-run','导出当前记录')}</header><div class="inspector-body">${S.experiencePlaying?'<div class="run-processing" role="status"><span class="spinner"></span>正在回放示例…</div>':''}${inspectorContent()}</div></section></div>`;
};
// A working home page, not a hero / promotional dashboard. All rows use existing app records.
V.P00=()=>heading('首页',btn('创建应用','create-app',{cls:'primary',icon:'plus'}))+`<div class="toolbar">${search('搜索应用名称或业务目标…',S.query.P00||'')}${choice('filter-status',S.filters['P00-status']||'全部状态',['全部状态','已发布','草稿'],{label:'应用状态'})}<span class="grow"></span>${goBtn('模板中心','P26','ghost','layers')}${goBtn('AI 对话首页','P18','ghost','phone')}${goBtn('卡片配置','P25','ghost','grid')}${goBtn('运行记录','P20','ghost','activity')}</div><section class="workspace-table">${table(['应用','成员结构','当前版本','状态','最近更新','操作'],S.data.apps.map(a=>({attrs:`data-status="${a.status}"`,cells:[nameCell(a.name,a.goal,a.icon,'edit-app',`data-id="${a.id}"`),esc(a.kind),esc(a.version||'未发布'),badge(a.status,a.version?'ok':''),esc(a.updated),`<div class="row">${btn('编辑','edit-app',{cls:'text-button',data:`data-id="${a.id}"`})}${btn('体验','open-app',{cls:'text-button',data:`data-id="${a.id}"`})}${ib('more','app-menu','更多操作',`data-id="${a.id}"`)}</div>`]})))}</section>${listFooter(S.data.apps.length)}`;
function bindPhoneSession(){
 if(S.phoneSession)return true;const src=mobileHomeSource();if(!src)return false;
 const appConfig=src.source==='published'?(S.data.releaseHistory.find(r=>r.version===S.data.release)?.snapshot||{members:[],allowTargets:[]}):clone(S.committed);
 S.phoneSession={home:clone(src.home),homeVersion:src.version,source:src.source,appId:S.activeApp,appVersion:src.source==='published'?S.data.release:'d'+S.committed.revision,appSnapshot:clone(appConfig)};
 S.phoneVersion=S.phoneSession.appVersion;return true;
}
sendPhone=function(text=S.phoneDraft){
 text=String(text).trim();if(!text||S.experiencePlaying)return;
 if(!bindPhoneSession())return notify('请先发布对话首页，或选择已保存草稿。');
 const r=S.activeApp==='after-sales'?configuredRule(text,S.phoneSession.appSnapshot):{targets:[],answer:'当前应用未接入模型与业务工具。输入已保留，未生成业务结果。',card:false};
 const run=makeLocalRun(text,r,S.phoneVersion);run.homeVersion=S.phoneSession.homeVersion;run.homeStyle=S.phoneSession.home.mobileStyle;
 S.phoneRun=clone(run);S.run=clone(run);S.localRuns||=[];S.localRuns.push(run);S.phoneMessages.push({text,answer:r.answer,card:r.card});S.phoneDraft='';S.experienceTab='对话';S.inspectorTab='执行链路';render();$('.phone-messages')?.scrollTo(0,999999);$('[data-compose="phone"]')?.focus();announce('本地回放完成，执行记录已更新。');
};
function clearMobileSession(){clearTimeout(S.experienceTimer);S.experiencePlaying=false;S.phoneMessages=[];S.phoneDraft='';S.phoneVersion=null;S.phoneRun=null;S.phoneSession=null;S.experienceTab='首页';}
function mobilePreviewDialog(title,e,footer=''){
 openModal(title,`<div class="mobile-preview-stage"><div class="phone-shell iphone17-shell">${renderMobileHome(e)}</div></div>`,footer||btn('关闭','close-modal'),'mobile-preview');$('#modal').classList.add('mobile-preview-modal');
}
function useMobileTemplate(id){
 const t=S.data.mobileTemplates.find(t=>t.id===id);if(!t)return;
 const e=templateHome(t);e.revision=S.data.experience.revision;S.data.experience=e;dirty('experience');S.homeTab='页面布局';closeModal(true);render();announce('模板已应用到手机首页草稿。');
}
const chooseBeforeMobile=getChoiceValue;
getChoiceValue=function(key,value){
 if(key==='mobile-template'){useMobileTemplate(value);return;}
 if(key==='mobile-config-app'){switchApplication(value,'P18');return;}
 if(key==='mobile-phone-source'){
  if(S.phoneSource===value)return;
  if(S.phoneSession||S.phoneMessages.length||S.phoneDraft){S.pendingMobileSource=value;openModal('切换首页版本',note('切换将开始新会话，当前对话不会继续追加消息。','warn'),btn('继续当前会话','close-modal')+btn('切换并新建会话','mobile-source-confirm',{cls:'primary'}),'mobile-source');}
  else{clearMobileSession();S.phoneSource=value;render();}return;
 }
 if(key==='mobile-h5'){S.data.experience.h5Id=value;dirty('experience');updateLivePreview();return;}
 chooseBeforeMobile(key,value);
};
const switchApplicationBeforeMobile=switchApplication;
switchApplication=function(id,target='P05'){
 if(id!==S.activeApp){const prior=S.activeApp;switchApplicationBeforeMobile(id,target);if(S.activeApp!==prior){clearMobileSession();S.phoneSource='draft';ensureDesignData();S.committed=clone(S.data);render();}}
 else switchApplicationBeforeMobile(id,target);
};
const actualNavigateBeforeMobile=actualNavigate;
actualNavigate=function(p){actualNavigateBeforeMobile(p);filterMobileTemplates();};
function filterMobileTemplates(){
 const q=(S.mobileTemplateQuery||'').trim().toLowerCase();let n=0;$$('[data-mobile-template-row]').forEach(el=>{el.hidden=!!q&&!el.dataset.name.toLowerCase().includes(q);if(!el.hidden)n++;});const x=$('#mobile-template-empty');if(x)x.hidden=n>0;
}
updateLivePreview=function(){
 const el=$('#live-home-preview');if(el)el.innerHTML=renderMobileHome(S.data.experience);
 const ce=$('#live-card-preview');if(ce){const c=selectedCard();ce.innerHTML=resultCard(c.preview,c.tone,c);}
 const ds=$('[data-design-dirty]');if(ds)ds.innerHTML=badge(S.dirty?'未保存修改':'已保存草稿',S.dirty?'warn':'');
};
const designSwitchBeforeMobile=ACTIONS['design-switch'];
ACTIONS['design-switch']=el=>{designSwitchBeforeMobile(el);if(['showQuestions','showShortcuts'].includes(el.dataset.key)){render();$(`[data-action="design-switch"][data-key="${el.dataset.key}"]`)?.focus();}};
Object.assign(ACTIONS,{
 'mobile-template-apply':el=>useMobileTemplate(el.dataset.id),
 'apply-home-preset':el=>{const t=S.data.mobileTemplates.find(t=>t.id===el.dataset.id);if(t)useMobileTemplate(t.id);},
 'mobile-template-preview':el=>{const t=S.data.mobileTemplates.find(t=>t.id===el.dataset.id);if(!t)return;mobilePreviewDialog(t.name,templateHome(t),btn('关闭','close-modal')+btn('使用模板','mobile-template-apply',{cls:'primary',data:`data-id="${t.id}"`}));},
 'preview-home-config':el=>{const t=S.data.mobileTemplates.find(t=>t.id===el.dataset.id);if(t)ACTIONS['mobile-template-preview'](el);else{const h=S.data.homePresets.find(h=>h.id===el.dataset.id);if(h)ACTIONS['open-home-link'](el);}},
 'full-home-preview':()=>mobilePreviewDialog('手机首页 · 当前草稿',S.data.experience),
 'mobile-template-save':()=>openModal('另存为首页模板',field('模板名称','mobile-template-name','',{required:true,attrs:'maxlength="64"'})+facts([['来源',esc(mobileStyle(S.data.experience.mobileStyle).name)],['包含内容','手机布局、首屏文字与输入区配置']]),btn('取消','close-modal')+btn('保存模板','mobile-template-save-confirm',{cls:'primary'}),'mobile-template-save'),
 'mobile-template-save-confirm':()=>{
  if(!validate([['mobile-template-name','模板名称']],[['mobile-template-name',v=>v.trim().length<=64,'模板名称不能超过 64 个字符。']]))return;
  const name=val('mobile-template-name').trim();if(S.data.mobileTemplates.some(t=>t.name===name)){fieldError('mobile-template-name','已有同名模板。');return;}
  const t={id:'mobile-custom-'+Date.now(),name,builtin:false,style:S.data.experience.mobileStyle,config:clone(S.data.experience),pattern:mobileStyle(S.data.experience.mobileStyle).pattern};
  S.data.mobileTemplates.push(t);S.committed.mobileTemplates=clone(S.data.mobileTemplates);persistMobileTemplates();closeModal(true);S.homeTab='首页模板';render();notify('已另存为首页模板；当前配置的保存状态不变。');
 },
 'mobile-template-rename':el=>{const t=S.data.mobileTemplates.find(t=>t.id===el.dataset.id);if(!t||t.builtin)return;S.editMobileTemplate=t.id;openModal('重命名模板',field('模板名称','mobile-template-name',t.name,{required:true,attrs:'maxlength="64"'}),btn('取消','close-modal')+btn('保存名称','mobile-template-rename-confirm',{cls:'primary'}),'mobile-template-rename');},
 'mobile-template-rename-confirm':()=>{if(!validate([['mobile-template-name','模板名称']],[['mobile-template-name',v=>v.trim().length<=64,'名称不能超过 64 个字符。']]))return;const name=val('mobile-template-name').trim(),t=S.data.mobileTemplates.find(t=>t.id===S.editMobileTemplate);if(S.data.mobileTemplates.some(x=>x.id!==t.id&&x.name===name)){fieldError('mobile-template-name','已有同名模板。');return;}t.name=name;S.committed.mobileTemplates=clone(S.data.mobileTemplates);persistMobileTemplates();closeModal(true);render();},
 'mobile-source-confirm':()=>{clearMobileSession();S.phoneSource=S.pendingMobileSource;closeModal(true);render();},
 'mobile-experience-draft':()=>{
  const next=()=>{if(S.phoneSession||S.phoneMessages.length||S.phoneDraft){openModal('预览已保存首页',note('将使用已保存草稿开始新会话。当前体验对话会被清空。','warn'),btn('取消','close-modal')+btn('新建草稿体验','mobile-start-draft-confirm',{cls:'primary'}),'mobile-preview-draft');}
   else ACTIONS['mobile-start-draft-confirm']();};guardNavigation('P17',next);
 },
 'mobile-start-draft-confirm':()=>{clearMobileSession();S.phoneSource='draft';closeModal(true);actualNavigate('P17');},
 'mobile-home-publish':()=>{
  if(S.dirty)return notify('请先保存草稿，再发布首页。');
  const e=savedMobileHome();if(!e.title.trim())return notify('应用显示名称不能为空。');
  S.nextMobileVersion='home-v'+(mobileReleaseRecord().releases.length+1);
  openModal('发布 AI 对话首页',facts([['应用',esc(activeApp().name)],['首页模板',esc(mobileStyle(e.mobileStyle).name)],['来源草稿','exp-'+e.revision],['新版本',S.nextMobileVersion],['生效范围','智能体验中的新会话']])+`<div class="rule"></div>${note('已开始的会话继续使用原首页快照。发布仅更新此原型的本地版本。','warn')}`,btn('取消','close-modal')+btn('确认发布','mobile-home-publish-confirm',{cls:'primary'}),'mobile-home-publish');
 },
 'mobile-home-publish-confirm':()=>{
  if(S.dirty)return notify('存在未保存修改，请重新保存并确认发布。');const r=mobileReleaseRecord(),e=savedMobileHome();
  r.releases.push({id:S.nextMobileVersion,snapshot:clone(e),date:timeLocal(),demo:true});r.current=S.nextMobileVersion;commit();closeModal(true);render();notify('对话首页已本地发布，新会话可选择该版本。');
 },
 'mobile-version-preview':el=>{const r=mobileReleaseRecord().releases.find(r=>r.id===el.dataset.id);if(r)mobilePreviewDialog(r.id+' · 只读快照',r.snapshot);},
 'mobile-version-rollback':el=>{S.pendingMobileVersion=el.dataset.id;openModal('回滚对话首页',facts([['当前版本',mobileReleaseRecord().current],['目标版本',S.pendingMobileVersion],['生效范围','后续新建会话']])+`<div class="rule"></div>${note('回滚不覆盖草稿，不改变已有会话。','warn')}`,btn('取消','close-modal')+btn('确认回滚','mobile-version-rollback-confirm',{cls:'primary'}),'mobile-home-rollback');},
 'mobile-version-rollback-confirm':()=>{mobileReleaseRecord().current=S.pendingMobileVersion;commit();closeModal(true);render();notify('已回滚本地首页发布入口。');},
 'mobile-bind-h5':el=>{S.data.experience.h5Id=S.data.experience.h5Id===el.dataset.id?'':el.dataset.id;dirty('experience');render();},
 'mobile-open-h5':el=>{const h=S.data.homePresets.find(h=>h.id===el.dataset.id);if(h)openModal(h.name,facts([['地址',esc(h.h5)],['连接状态','未验证']])+note('当前演示不请求或打开外部页面。'),btn('关闭','close-modal'),'mobile-h5');},
 'mobile-history':()=>openModal('当前会话',S.phoneMessages.length?table(['消息','首页版本'],S.phoneMessages.map(m=>[esc(m.text),esc(S.phoneSession?.homeVersion||'未固定')])):empty('暂无消息','','','chat'),btn('关闭','close-modal'),'mobile-history'),
 'mobile-attachment':()=>openModal('附件',note('当前未接入附件服务。'),btn('关闭','close-modal'),'mobile-unavailable'),
 'mobile-voice':()=>openModal('语音输入',note('当前未接入语音服务，不申请麦克风权限。'),btn('关闭','close-modal'),'mobile-unavailable'),
 'new-phone-session':()=>{if(S.phoneMessages.length||S.phoneDraft)openModal('新建会话',note('将清空当前体验对话，使用所选来源的最新首页配置。','warn'),btn('取消','close-modal')+btn('新建会话','confirm-new-phone',{cls:'primary'}),'new-phone');else{clearMobileSession();render();}},
 'confirm-new-phone':()=>{clearMobileSession();closeModal(true);render();},
 'play-experience':()=>{
  if(S.experiencePlaying)return;if(S.activeApp!=='after-sales')return notify('当前应用没有业务示例，请配置模型与工具。');
  // Use the same saved / pinned permissions as manual input, not a different fixture session.
  if(!bindPhoneSession())return notify('请先选择可用的首页版本。');S.experiencePlaying=true;S.inspectorTab='执行链路';render();
  S.experienceTimer=setTimeout(()=>{S.experiencePlaying=false;sendPhone(FIXTURES.run.input);},500);
 },
 'export-phone-run':()=>{if(!S.phoneRun)return notify('当前没有体验记录。');downloadFile('experience-run.json',JSON.stringify({demo:true,run:S.phoneRun,homeVersion:S.phoneSession?.homeVersion,homeStyle:S.phoneSession?.home.mobileStyle,messages:S.phoneMessages},null,2),'application/json;charset=utf-8');}
});
function persistMobileTemplates(){
 // Saving a reusable template must not accidentally persist other unsaved app edits.
 try{localStorage.setItem(STORAGE_KEY,JSON.stringify({schema:1,data:S.committed}));S.storageAvailable=true;}catch{S.storageAvailable=false;}
}
document.addEventListener('input',e=>{
 const el=e.target,k=el.dataset.bind;
 if(el.dataset.search==='mobile-templates'){S.mobileTemplateQuery=el.value;filterMobileTemplates();return;}
 const map={'mobile-input-hint':'inputHint','mobile-welcome':'welcome','mobile-description':'description'};
 if(map[k]){S.data.experience[map[k]]=el.value;dirty('experience');updateLivePreview();}
 if(k==='mobile-questions'){S.data.experience.questions=el.value.split('\n').map(q=>q.trim()).filter(Boolean).slice(0,6);S.data.experience.question=S.data.experience.questions[0]||'';dirty('experience');updateLivePreview();}
});
/* Keep business debugging, field explanations and safeguards. Strip presentation copy and
 * move implementation-only explanations behind a single compact demo disclosure. */
const REMOVED_PAGE_NOTES={};
function cleanWorkbenchMarkup(html,page){
 const t=document.createElement('template');t.innerHTML=html;const root=t.content;
 const remember=el=>{const text=el.textContent.trim();if(text)(REMOVED_PAGE_NOTES[page]||=(new Set())).add(text);el.remove();};
 root.querySelectorAll('.page-description,.dashboard-hero,.quick-grid,.home-middle,.home-footer').forEach(el=>el.remove());
 root.querySelectorAll('.section-heading p').forEach(el=>el.remove());
 root.querySelectorAll('.edit-section>p,.settings-section>p').forEach(el=>remember(el));
 root.querySelectorAll('.note').forEach(el=>{
  if(el.classList.contains('warn')||el.classList.contains('error')||el.querySelector('input,button,textarea'))return;
  if(/本地|原型|示例|未接入|不代表|不发送|未调用|不提供伪|费用上限|保存只更新/.test(el.textContent))remember(el);
 });
 root.querySelectorAll('.editor-note,.timeline-footnote,.trace-note,.parameter-scope-note').forEach(el=>{
  if(/原型|示例|不等于|未向|未调用|未采集|不以界面|不执行脚本/.test(el.textContent))remember(el);
 });
 root.querySelectorAll('.toolbar>.badge').forEach(el=>{if(/不自动共享|与启用状态独立/.test(el.textContent))remember(el);});
 root.querySelectorAll('[data-action="design-states"],[data-action="skill-test-info"]').forEach(el=>remember(el));
 if(page==='P07')root.querySelectorAll('.panel').forEach(el=>{if(el.querySelector('.panel-head h3')?.textContent==='运行边界')remember(el);});
 if(page==='P28')root.querySelectorAll('.settings-section').forEach(el=>{if(el.querySelector('h2')?.textContent==='原型范围')remember(el);});
 if(page==='P27')root.querySelectorAll('.preview-caption').forEach(el=>remember(el));
 // Remove now-empty wrappers and orphan separators instead of leaving phantom space.
 for(let pass=0;pass<3;pass++)root.querySelectorAll('.resource-group,div[style*="margin-top"],.row,.toolbar,.stack').forEach(el=>{if(!el.textContent.trim()&&!el.querySelector('input,textarea,button,a,svg,[role="switch"],.phone-shell'))el.remove();});
 root.querySelectorAll('.rule').forEach(el=>{if(!el.previousElementSibling||!el.nextElementSibling||el.nextElementSibling.classList.contains('rule'))el.remove();});
 root.querySelectorAll('button').forEach(el=>{
  if(el.textContent.trim()==='调试'&&el.dataset.action==='debug')el.innerHTML=icon('sliders')+'运行参数';
  if(el.textContent.trim()==='查看边界')el.textContent='查看详情';
 });
 return t.innerHTML;
}
for(const key of Object.keys(V)){const original=V[key];V[key]=()=>cleanWorkbenchMarkup(original(),key);}
const renderBeforeClean=render;
render=function(){renderBeforeClean();filterMobileTemplates();const source=$('.prototype-label');if(source)source.remove();};
ACTIONS['demo-details']=()=>openModal('演示环境',`<div class="demo-details">${facts([['数据来源','原文件中的固定示例与当前本地编辑'],['模型与业务接口','未连接'],['保存位置',S.storageAvailable===false?'当前页面（浏览器存储受限）':'当前浏览器'],['首页配置对象','智能体验中的手机 AI 对话首页']])}<p>首页模板只参考布局风格，不是官方客户端，不代表切换模型、账号或接入第三方能力。保存草稿不会自动发布；新会话按所选来源固定快照。</p>${REMOVED_PAGE_NOTES[S.page]?.size?`<details><summary>当前页面的补充说明</summary><div class="demo-details">${[...REMOVED_PAGE_NOTES[S.page]].map(s=>`<p>${esc(s)}</p>`).join('')}</div></details>`:''}</div>`,btn('关闭','close-modal'),'demo-details');
// Non-business state demonstration remains available for QA, only inside disclosure.
const openDemoDetails=ACTIONS['demo-details'];ACTIONS['demo-details']=()=>{openDemoDetails();$('#modal-foot').insertAdjacentHTML('afterbegin',btn('交互状态示例','design-states',{cls:'ghost'}));};
$('.topbar-right').insertAdjacentHTML('afterbegin','<button class="demo-environment" data-action="demo-details" aria-label="演示环境与数据说明"><i aria-hidden="true"></i>演示</button>');
// Remove the unrelated design announcement from notifications.
const notificationsBeforeClean=ACTIONS.notifications;ACTIONS.notifications=()=>{notificationsBeforeClean();$$('.notification-item').forEach(el=>{if(el.querySelector('strong')?.textContent==='页面设计已统一')el.remove();});};
// Reflect scope in search labels and maintain semantic model snapshot debugging.
if(DESIGN_VIEWS){DESIGN_VIEWS['homepage-presets']=()=>{S.homeTab='首页模板';};DESIGN_VIEWS['homepage-mobile']=()=>{S.homeTab='页面布局';};DESIGN_VIEWS['experience-home']=()=>{S.experienceTab='首页';};}
S.committed=clone(S.data);render();

 document.addEventListener("keydown",e=>{if(e.target.matches(".template-thumb")&&["Enter"," "].includes(e.key)){e.preventDefault();ACTIONS["mobile-template-preview"](e.target);}});

/* Historical demo replay remains separate from current-config local rule execution. */
ACTIONS['play-experience']=()=>{
 if(S.experiencePlaying)return;if(S.activeApp!=='after-sales')return notify('当前应用没有可回放的示例记录。');
 if(!bindPhoneSession())return notify('请先选择可用的首页版本。');
 S.experiencePlaying=true;S.inspectorTab='执行链路';render();
 S.experienceTimer=setTimeout(()=>{
  S.experiencePlaying=false;S.phoneRun=clone(FIXTURES.run);S.run=clone(FIXTURES.run);
  S.phoneMessages.push({text:FIXTURES.run.input,answer:ruleFor(FIXTURES.run.input).answer,card:true,appVersion:FIXTURES.run.version,replay:true});
  S.experienceTab='对话';render();announce('历史示例回放完成，未执行新的模型或工具调用。');
 },500);
};
const inspectorBeforeRevision=inspectorContent;
inspectorContent=function(){
 const run=S.phoneRun;
 if(S.inspectorTab==='对话日志'&&S.phoneMessages.length)return `<div class="stack">${S.phoneMessages.map((m,i)=>panel('第 '+(i+1)+' 轮',`<div class="row">${badge(m.replay?'历史示例回放':'本地规则回放')}${badge(m.appVersion||S.phoneVersion||S.data.release)}</div><div class="rule"></div><span class="subtle-label">用户输入</span><p>${esc(m.text)}</p><div class="rule"></div><span class="subtle-label">答复</span><div class="message-content">${formatText(m.answer)}</div>`)).join('')}</div>`;
 return (run?`<div class="phone-version-line" style="margin-bottom:14px">${badge(run.id===FIXTURES.run.id?'历史示例回放':'本地规则回放')}<span>${esc(run.id)} · ${esc(run.version)}</span></div>`:'')+inspectorBeforeRevision();
};
render();

/* Gallery-only state hooks. They never appear as business toolbar actions. */
function fixturePhoneView(tab='执行链路'){
 bindPhoneSession();S.phoneRun=clone(FIXTURES.run);S.run=clone(FIXTURES.run);
 S.phoneMessages=[{text:FIXTURES.run.input,answer:ruleFor(FIXTURES.run.input).answer,card:true,appVersion:FIXTURES.run.version,replay:true}];S.experienceTab='对话';S.inspectorTab=tab;
}
for(const s of MOBILE_STYLES){
 DESIGN_VIEWS['mobile-style-'+s.id]=()=>{S.data.experience=templateHome(S.data.mobileTemplates.find(t=>t.id==='mobile-'+s.id));S.homeTab='页面布局';dirty('experience');};
}
DESIGN_VIEWS['experience-reason']=()=>fixturePhoneView('思考过程');
DESIGN_VIEWS['experience-tools']=()=>fixturePhoneView('调用工具');
DESIGN_VIEWS['experience-logs']=()=>fixturePhoneView('对话日志');
DESIGN_VIEWS['experience-run']=()=>fixturePhoneView('执行链路');
DESIGN_VIEWS['mobile-version-history']=()=>{S.homeTab='版本记录';};
if(INITIAL_DESIGN_VIEW)applyDesignView(INITIAL_DESIGN_VIEW);

// Existing application publication still updates the mobile experience snapshot.
const publishApplicationBeforeMobile=ACTIONS['confirm-publish'];
ACTIONS['confirm-publish']=()=>{
 const before=S.data.release;publishApplicationBeforeMobile();if(S.data.release===before)return;
 const fixed=S.data.releaseHistory.find(r=>r.version===S.data.release)?.snapshot?.experience;
 if(fixed){const record=mobileReleaseRecord(),id='home-'+S.data.release;record.releases.push({id,snapshot:normalizeMobileHome(fixed),date:timeLocal(),demo:true,applicationRelease:S.data.release});record.current=id;commit();render();}
};
const rollbackApplicationBeforeMobile=ACTIONS['confirm-rollback'];
ACTIONS['confirm-rollback']=()=>{rollbackApplicationBeforeMobile();const record=mobileReleaseRecord();record.current=record.releases.find(r=>r.applicationRelease===S.data.release)?.id||null;commit();render();};
DESIGN_VIEWS['modal-mobile-publish']=()=>ACTIONS['mobile-home-publish']();
DESIGN_VIEWS['modal-mobile-template']=()=>ACTIONS['mobile-template-save']();

