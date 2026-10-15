
/* Agent Studio / focused UI update.
 * All added records are deterministic UI fixtures. They never call external services.
 * Existing configuration, publication and mobile-home template workflows are preserved.
 */
const MOCK_AGENTS = [
 {id:'after-sales',name:'售后服务助手',category:'客户服务',icon:'network',kind:'自主团队',model:'DeepSeek',version:'v1.2'},
 {id:'service-desk',name:'服务工单助手',category:'客户服务',icon:'chat',kind:'自主团队',model:'Qwen',version:'v1.1'},
 {id:'document',name:'文档问答助手',category:'知识问答',icon:'file',kind:'单 Agent',model:'Qwen',version:'v1.0'},
 {id:'policy-search',name:'制度检索助手',category:'知识问答',icon:'book',kind:'单 Agent',model:'DeepSeek',version:'v1.3'},
 {id:'review',name:'材料校验流程',category:'业务流程',icon:'checkfile',kind:'单 Agent',model:'GLM',version:'d1'},
 {id:'ticket-routing',name:'工单分派流程',category:'业务流程',icon:'git',kind:'自主团队',model:'Qwen',version:'v2.0'}
];
const MOCK_CATEGORIES=['客户服务','知识问答','业务流程'];
const MOCK_REFERENCE_TIME = new Date('2026-09-26T16:00:00+08:00').getTime();
const MOCK_STATES=['已完成','运行中','失败','等待确认','已取消'];
const MOCK_UI={schema:1,mock:true,agents:MOCK_AGENTS,sessions:[],runs:[],modelCalls:[],logs:[]};
function mockTime(offset){return new Date(MOCK_REFERENCE_TIME-offset*60000+8*3600000).toISOString().slice(0,19).replace('T',' ');}
function mockStatus(label){return badge(label,label==='已完成'||label==='成功'?'ok':label==='失败'||label==='ERROR'?'error':label==='等待确认'||label==='WARN'?'warn':label==='运行中'?'blue':'');}
function mockNumber(v){return Number(v||0).toLocaleString('en-US');}
function mockDuration(v){return v==null?'—':v<1?Math.round(v*1000)+' ms':v.toFixed(2)+' s';}
function agentDefinition(id){return MOCK_AGENTS.find(a=>a.id===id)||{id,name:S.data.apps.find(a=>a.id===id)?.name||'自定义 Agent',category:'其他',model:'示例模型',version:'d1'};}
function mockTask(agent,index){
 const kinds={
  '客户服务':[
   ['订单 B 物流查询','订单 B 物流停了，帮我看看。','订单 B 正在运输，最新轨迹为到达杭州转运中心。已核对订单与运单信息，暂未发现异常标记。','lookup_order','lookup_status'],
   ['订单 A 签收查询','订单 A 到了吗？','订单 A 已签收，签收时间为 09-26 10:32。','lookup_order','lookup_status'],
   ['售后进度查询','查询售后单 SH-1024 的处理进度。','售后单 SH-1024 已进入人工复核，下一步为材料确认。','lookup_service_ticket','lookup_ticket_events'],
   ['退换货规则查询','这个订单可以换货吗？','示例规则要求先核对订单状态与商品条件；当前记录满足发起换货咨询的条件，尚未提交换货申请。','lookup_order','search_service_rules']
  ],
  '知识问答':[
   ['差旅制度查询','出差住宿标准在哪里查？','已找到《差旅管理制度》第 3.2 节，住宿标准按城市等级与职级区分。请以返回的制度片段为准。','search_documents','read_document'],
   ['报销材料查询','报销需要哪些材料？','匹配到报销材料清单：审批单、合规票据与行程记录。已返回对应文档来源。','search_documents','read_document'],
   ['接口文档查询','查询订单接口的必填字段。','示例接口文档中，order_id 和 tenant_id 为必填字段。','search_documents','read_document'],
   ['制度版本核对','核对当前休假制度的版本。','当前检索到的有效版本为 policy-v3，发布日期为 09-20。历史版本未参与本次答复。','search_documents','read_document']
  ],
  '业务流程':[
   ['申请材料校验','核对申请单 SQ-20260926 的必填材料。','已核对 8 项材料：7 项通过，1 项待补充。缺少授权证明，流程停留在补充材料环节。','read_application','validate_materials'],
   ['工单分类分派','将工单 GD-1028 按业务类型分类。','示例工单已识别为售后咨询，建议分派到客户服务组，等待确认。','read_ticket','match_routing_rule'],
   ['字段格式校验','检查表单里的日期和证件字段。','日期字段格式校验通过，证件字段存在 1 项缺失，已返回字段级提示。','read_application','validate_materials'],
   ['审批状态核对','查看申请单 SQ-20260925 的审批状态。','申请单处于部门复核环节。此操作仅查询状态，没有提交或变更审批。','read_application','lookup_workflow_status']
  ]
 };
 return (kinds[agent.category]||kinds['客户服务'])[index%4];
}
function createMockRun(agent,opts={}){
 const {id='mock-live-'+Date.now().toString(36),sessionId='mock-live-session',index=0,round=1,state='已完成',date=mockTime(index*4),userInput}=opts;
 const task=mockTask(agent,index),input=userInput||task[1];
 const durations=[.36+(index%3)*.02,.72+(index%4)*.04,.94+(index%5)*.03,.47+(index%3)*.04];
 const total=+durations.reduce((a,b)=>a+b,0).toFixed(2), starts=[0,durations[0],durations[0]+durations[1],durations[0]+durations[1]+durations[2]];
 const tokenA={input:820+index*13%370,output:136+index*7%80},tokenB={input:1120+index*17%610,output:246+index*11%140};
 let output=task[2];
 if(state==='失败')output='工具请求超时，暂时未获得结果。已保留本轮输入，可查看错误详情后重新查询。';
 if(state==='运行中')output='正在查询相关数据…';
 if(state==='等待确认')output='已整理查询结果，下一步需要人工确认。当前没有执行后续操作。';
 if(state==='已取消')output='本轮运行已取消，未继续执行后续节点。';
 const serviceOutput=agent.category==='客户服务'?{order_id:input.includes('订单 A')?'A':'B',status:input.includes('订单 A')?'已签收':'运输中',tracking_id:'MOCK-SF-20260926',source:'订单服务 · Mock'}:agent.category==='知识问答'?{document_id:'DOC-2026-026',title:task[0],version:'v3',score:.92,source:'企业知识库 · Mock'}:{application_id:'SQ-20260926',checked:8,passed:7,missing:['授权证明'],source:'材料校验服务 · Mock'};
 const detailOutput=agent.category==='客户服务'?{tracking_id:'MOCK-SF-20260926',latest_event:'到达杭州转运中心',updated_at:'2026-09-26 14:08:16',exception:false,source:'物流服务 · Mock'}:agent.category==='知识问答'?{document_id:'DOC-2026-026',section:'3.2',content:task[2],source:'文档服务 · Mock'}:{application_id:'SQ-20260926',result:'待补充',items:[{name:'基本信息',status:'通过'},{name:'授权证明',status:'缺失'}],source:'规则引擎 · Mock'};
 const specs=[
  {name:'识别任务',type:'模型调用',model:agent.model,summary:'识别输入对象与查询类型，生成受控工具参数。',input:{message:input},output:{intent:task[0],confidence:.96},tokens:tokenA},
  {name:task[3],type:'工具调用',summary:agent.category==='知识问答'?'检索授权范围内的相关文档。':agent.category==='业务流程'?'读取业务单据与待校验字段。':'查询当前用户授权范围内的订单信息。',input:agent.category==='知识问答'?{query:input,top_k:5}:{id:serviceOutput.order_id||serviceOutput.application_id},output:serviceOutput},
  {name:task[4],type:'工具调用',summary:agent.category==='知识问答'?'读取命中片段并核对文档版本。':agent.category==='业务流程'?'执行必填项与业务规则校验。':'核对物流轨迹与最新状态。',input:agent.category==='知识问答'?{document_id:'DOC-2026-026'}:agent.category==='业务流程'?{application_id:'SQ-20260926'}:{tracking_id:'MOCK-SF-20260926'},output:detailOutput},
  {name:'生成答复',type:'模型调用',model:agent.model,summary:'根据本轮工具结果整理答复与数据来源。',input:{message:input,evidence:[serviceOutput,detailOutput]},output:{answer:output},tokens:tokenB}
 ];
 let elapsed=total;
 if(state==='运行中')elapsed=+(starts[2]+durations[2]*.5).toFixed(2);
 if(state==='失败')elapsed=+(starts[2]+durations[2]).toFixed(2);
 if(state==='已取消')elapsed=+starts[2].toFixed(2);
 const nodes=[{id:id+'-root',parent:null,name:agent.name,type:'Agent 调用',depth:0,start:0,duration:elapsed,model:null,status:state,summary:task[0],input:{message:input},output:{answer:output}}];
 specs.forEach((n,i)=>{
  let status='已完成';if(state==='运行中')status=i<2?'已完成':i===2?'运行中':'待执行';if(state==='失败')status=i<2?'已完成':i===2?'失败':'已跳过';if(state==='已取消')status=i<2?'已完成':'已取消';
  const active=!['待执行','已跳过','已取消'].includes(status);
  const dt=status==='运行中'?+(durations[i]*.5).toFixed(2):active?+durations[i].toFixed(2):0;
  nodes.push({...n,id:id+'-n'+(i+1),parent:id+'-root',depth:1,start:+starts[i].toFixed(2),duration:dt,status,tokens:active&&n.tokens?n.tokens:null,output:status==='失败'?{error:{code:'UPSTREAM_TIMEOUT',message:'上游查询服务超时',retryable:true},mock:true}:!active||status==='运行中'?null:n.output});
 });
 if(state==='等待确认')nodes.push({id:id+'-approval',parent:id+'-root',name:'人工确认',type:'审批节点',depth:1,start:total,duration:0,status:'等待确认',summary:'等待确认后继续处理；当前未执行写操作。',input:{action:'核对业务结果'},output:null});
 const inputTokens=nodes.reduce((sum,n)=>sum+(n.tokens?.input||0),0),outputTokens=nodes.reduce((sum,n)=>sum+(n.tokens?.output||0),0);
 return {mock:true,id,sessionId,appId:agent.id,app:agent.name,category:agent.category,version:agent.version,environment:'UI Mock',status:state,duration:elapsed,input,output,date,source:'UI Mock',round,nodes,steps:nodes.slice(1).map(n=>({name:n.name,detail:n.summary})),inputTokens,outputTokens,tokens:inputTokens+outputTokens,modelCalls:nodes.filter(n=>n.type==='模型调用'&&n.tokens).length,toolCalls:nodes.filter(n=>n.type==='工具调用'&&!['待执行','已跳过','已取消'].includes(n.status)).length,card:agent.id==='after-sales'&&index%4===0&&state==='已完成',taskTitle:task[0]};
}
MOCK_AGENTS.forEach((a,ai)=>{
 for(let si=0;si<8;si++){
  const id='mock-session-'+String(ai+1).padStart(2,'0')+'-'+String(si+1).padStart(2,'0');
  const count=si===0?12:3+(si%2),title=mockTask(a,si)[0],user='user-demo-'+(1001+ai*10+si);
  const session={mock:true,id,agentId:a.id,category:a.category,title:si<4?title:title+' · 复核',user,version:a.version,updated:mockTime(ai*34+(si===7?12000:si*900)),status:si===1?'运行中':si===2?'失败':si===3?'等待确认':si===5?'已取消':'已完成',runIds:[]};
  for(let ri=0;ri<count;ri++){
   const rid='mock-run-'+String(ai+1).padStart(2,'0')+String(si+1).padStart(2,'0')+'-'+String(ri+1).padStart(2,'0');
   const state=ri===count-1?session.status:(ri===2&&si===0?'失败':'已完成');
   const run=createMockRun(a,{id:rid,sessionId:id,index:si+(ri%4),round:ri+1,state,date:mockTime(ai*34+(si===7?12000:si*900)+(count-ri-1)*3)});
   session.runIds.push(rid);MOCK_UI.runs.push(run);
  }
  MOCK_UI.sessions.push(session);
 }
});
function indexMockRun(r){
 r.nodes.filter(n=>n.type==='模型调用'&&n.tokens).forEach((n,i)=>MOCK_UI.modelCalls.push({id:'call-'+n.id,mock:true,runId:r.id,sessionId:r.sessionId,appId:r.appId,app:r.app,category:r.category,date:r.date,model:n.model,modality:'文本',status:n.status,duration:n.duration,inputTokens:n.tokens.input,outputTokens:n.tokens.output,total:n.tokens.input+n.tokens.output,nodeId:n.id,request:{mock:true,model:n.model,parameters:{temperature:.2},messages:[{role:'system',content:'根据授权资源完成查询，保留结果来源。'},{role:'user',content:r.input}],context:n.input},response:{mock:true,status:n.status,output:n.output,usage:{input_tokens:n.tokens.input,output_tokens:n.tokens.output}}}));
 [{level:'INFO',component:'API',message:'接收会话请求'},{level:r.status==='失败'?'ERROR':r.status==='等待确认'?'WARN':'INFO',component:'Agent Runtime',message:r.status==='失败'?'工具调用超时 · UPSTREAM_TIMEOUT':r.status==='等待确认'?'运行进入人工确认环节':r.status==='运行中'?'工具请求处理中':r.status==='已取消'?'运行已由用户取消':'运行结果已写入会话记录'}].forEach((l,i)=>MOCK_UI.logs.push({...l,id:'log-'+r.id+'-'+i,runId:r.id,sessionId:r.sessionId,appId:r.appId,app:r.app,category:r.category,date:r.date,detail:{mock:true,trace_id:r.id,session_id:r.sessionId,event:l.message},mock:true}));
}
MOCK_UI.runs.forEach(indexMockRun);
/* Add only agents needed by this mock browser; do not change existing app configurations. */
MOCK_AGENTS.forEach(a=>{if(!S.data.apps.some(x=>x.id===a.id))S.data.apps.push({id:a.id,name:a.name,category:a.category,goal:a.category==='客户服务'?'查询工单与客户服务处理记录。':a.category==='知识问答'?'检索授权制度文档并返回引用来源。':'核对业务字段与流程处理状态。',kind:a.kind,mode:'自主 ReAct',members:a.kind==='自主团队'?3:1,version:a.version,draft:1,status:'已发布',icon:a.icon,updated:'2026-09-26 14:00',mock:true});});
S.committed.apps=clone(S.data.apps);
S.pagers={};S.mockPhoneInitialized={};S.mockScenario='已完成';S.mockLocalSeq=0;
S.observe={category:'客户服务',agent:'after-sales',session:'mock-session-01-01',sessionQuery:'',query:'',status:'全部状态',range:'全部时间',level:'全部级别',model:'全部模型',detailTab:'运行记录',modelTab:'对话记录',statsTab:'按模型'};
function observeAgents(){return MOCK_AGENTS.filter(a=>S.observe.category==='全部分类'||a.category===S.observe.category);}
function observeSessions(){const o=S.observe;return MOCK_UI.sessions.filter(s=>(o.category==='全部分类'||s.category===o.category)&&(o.agent==='all'||s.agentId===o.agent));}
function observeRuns({useSession=false}={}){
 const o=S.observe,clock=MOCK_REFERENCE_TIME,limit=o.range==='最近24小时'?86400000:o.range==='最近7天'?7*86400000:Infinity;
 return [...new Map([...MOCK_UI.runs,...(S.localRuns||[]).filter(r=>r.mock)].map(r=>[r.id,r])).values()].filter(r=>(o.category==='全部分类'||r.category===o.category)&&(o.agent==='all'||r.appId===o.agent)&&(!useSession||o.session==='all'||r.sessionId===o.session)&&(o.status==='全部状态'||r.status===o.status)&&(limit===Infinity||clock-new Date(r.date.replace(' ','T')+'+08:00').getTime()<=limit)&&(!o.query||(r.id+' '+r.sessionId+' '+r.input+' '+r.app+' '+r.output).toLowerCase().includes(o.query.toLowerCase()))).sort((a,b)=>b.date.localeCompare(a.date)||b.round-a.round);
}
function currentObservedSession(){return MOCK_UI.sessions.find(s=>s.id===S.observe.session);}
function resetObserveScope(){const agents=observeAgents();if(!agents.some(a=>a.id===S.observe.agent))S.observe.agent=agents[0]?.id||'all';S.observe.sessionQuery='';S.observe.query='';S.observe.session=observeSessions()[0]?.id||'all';S.pagers={};}
/* Shared pagination. State is isolated by page and subview; filtered totals are real fixture counts. */
function pagerState(key,size=10){return S.pagers[key]||=( {page:1,size,signature:null,total:0,totalPages:1} );}
function paginationMarkup(key,total,opts={}){
 const p=pagerState(key,opts.size||10),pages=Math.max(1,Math.ceil(total/p.size));p.total=total;p.totalPages=pages;p.page=Math.max(1,Math.min(p.page,pages));
 const start=total?(p.page-1)*p.size+1:0,end=Math.min(total,p.page*p.size),compact=opts.compact||false;
 const pageNums=pages<=6?Array.from({length:pages},(_,i)=>i+1):[1,...(p.page>3?['…']:[]),...[p.page-1,p.page,p.page+1].filter(n=>n>1&&n<pages),...(p.page<pages-2?['…']:[]),pages];
 const pg=(label,num,disabled=false,aria='')=>btn(label,'ui-page',{cls:'pager-button'+(num===p.page?' current':''),disabled,data:`data-pager="${key}" data-number="${num}" ${num===p.page?'aria-current="page"':''}`,aria});
 if(compact)return `<div class="pagination compact-pagination" data-pager-bar="${key}" aria-label="会话分页"><span>${start}–${end} / ${total}</span><div class="pager-controls">${pg(icon('back'),p.page-1,p.page===1,'上一页会话')}<span>${p.page} / ${pages}</span>${pg(icon('arrow'),p.page+1,p.page===pages,'下一页会话')}</div></div>`;
 const sizes=[...new Set([opts.size||10,5,10,20,50])].sort((a,b)=>a-b);
 return `<nav class="pagination" data-pager-bar="${key}" aria-label="列表分页"><div class="pager-total">共 <strong>${mockNumber(total)}</strong> 条 <span class="pager-range">${start}–${end}</span></div><div class="pager-controls"><label class="pager-size-label"><span class="sr-only">每页条数</span><select data-page-size="${key}" aria-label="每页条数">${sizes.map(n=>`<option value="${n}" ${n===p.size?'selected':''}>${n} 条 / 页</option>`).join('')}</select></label>${pg(icon('back'),p.page-1,p.page===1,'上一页')}${pageNums.map(n=>n==='…'?'<span class="pager-ellipsis">…</span>':pg(String(n),n)).join('')}${pg(icon('arrow'),p.page+1,p.page===pages,'下一页')}<label class="pager-jump-label">前往 <input type="number" min="1" max="${pages}" value="${p.page}" data-page-jump="${key}" aria-label="跳转页码"> 页</label>${btn('跳转','ui-page-jump',{cls:'pager-jump-button',data:`data-pager="${key}"`})}</div><span class="pager-error" data-pager-error="${key}" hidden></span></nav>`;
}
function pagingSpec(){
 const p=S.page;if(S.statePreview||p==='P20')return null;
 if(['P00','P01','P04','P13','P15','P19','P23','P25','P26'].includes(p))return {key:p+(p==='P19'?'-'+S.modelManageTab:''),size:['P01','P25','P26'].includes(p)||(p==='P04'&&S.view==='cards')?6:10};
 if(p==='P10'&&S.memoryTab==='长期记忆')return {key:'P10-memories',size:5};
 if(p==='P11'&&S.activeApp==='after-sales')return {key:'P11-'+S.activeApp,size:10};
 if(p==='P12')return {key:'P12-'+S.activeApp,size:10};
 if(p==='P18'&&['首页模板','H5 页面','版本记录'].includes(S.homeTab))return {key:'P18-'+S.homeTab,size:S.homeTab==='首页模板'?6:10,mobile:S.homeTab==='首页模板'};
 return null;
}
function applyPagedList(){
 const spec=pagingSpec();if(!spec)return;
 const root=$('#main'),area=spec.mobile?$('#mobile-templates-list',root):$('[data-list]',root)||$('.table-wrap',root);if(!area)return;
 const rows=$$(spec.mobile?'[data-mobile-template-row]':'[data-row]',area);if(!rows.length)return;
 const q=(spec.mobile?S.mobileTemplateQuery:S.query[S.page]||'').trim().toLowerCase();
 const f=Object.entries(S.filters).filter(([k])=>k.startsWith(S.page+'-'));
 const sig=JSON.stringify([q,f,S.page==='P26'?S.templateCategory:'']);
 const p=pagerState(spec.key,spec.size);if(p.signature!==sig){p.page=1;p.signature=sig;}
 const filtered=rows.filter(row=>{
  let match=!q||(spec.mobile?row.dataset.name:row.textContent).toLowerCase().includes(q);
  for(const [key,val] of f){const k=key.slice(S.page.length+1);if(val&&!val.startsWith('全部')&&row.dataset[k])match=match&&row.dataset[k]===val;}
  if(S.page==='P26'&&S.templateCategory!=='全部')match=match&&row.dataset.category===S.templateCategory;
  return match;
 });
 p.page=Math.max(1,Math.min(p.page,Math.max(1,Math.ceil(filtered.length/p.size))));
 const visible=new Set(filtered.slice((p.page-1)*p.size,p.page*p.size));rows.forEach(row=>row.hidden=!visible.has(row));
 let host=$('[data-ui-pagination-host]',root);if(!host){host=document.createElement('div');host.dataset.uiPaginationHost='';const footer=$('.data-footer',root);if(footer){footer.replaceWith(host);}else area.insertAdjacentElement('afterend',host);}
 host.innerHTML=paginationMarkup(spec.key,filtered.length,{size:spec.size});
 const emptyElement=spec.mobile?$('#mobile-template-empty'): $('[data-filter-empty]',root);if(emptyElement)emptyElement.hidden=filtered.length>0;
 root.querySelectorAll('.data-footer').forEach(el=>{if(el.textContent.includes('全部已显示'))el.remove();});
}
const filtersBeforePagination=applyFilters;
applyFilters=function(){if(pagingSpec())applyPagedList();else if(S.page!=='P20')filtersBeforePagination();};
filterMobileTemplates=function(){if(S.page==='P18'&&S.homeTab==='首页模板')applyPagedList();};
filterDesignTemplates=function(){if(S.page==='P26')applyPagedList();};
function pagedTable(key,headers,rows,size=10,cls=''){
 const p=pagerState(key,size);p.page=Math.min(p.page,Math.max(1,Math.ceil(rows.length/p.size)));
 const page=rows.slice((p.page-1)*p.size,p.page*p.size);
 return `<section class="paged-table" data-table-key="${key}">${table(headers,page,cls)}${!rows.length?'<div class="inline-empty">没有符合筛选条件的记录</div>':''}${paginationMarkup(key,rows.length,{size})}</section>`;
}
function mockNodeSummary(run){return `<div class="run-metrics"><div class="run-metric"><div><label>${run.status==='运行中'?'已用时':'总耗时'}</label><b>${mockDuration(run.duration)}</b></div></div><div class="run-metric"><div><label>模型调用</label><b>${run.modelCalls}</b></div></div><div class="run-metric"><div><label>工具调用</label><b>${run.toolCalls}</b></div></div><div class="run-metric"><div><label>Token</label><b>${mockNumber(run.tokens)}</b></div></div></div>`;}
function renderMockTimeline(run){return `<div class="mock-timeline">${run.nodes.slice(1).map((n,i)=>`<details class="timeline-row" ${i===0||i===2||n.status==='失败'?'open':''}><summary><span class="step-number ${n.status==='失败'?'step-error':n.status==='运行中'?'step-running':''}">${i+1}</span><span>${esc(n.name)}</span><time>+${n.start.toFixed(2)} s</time>${mockStatus(n.status)}<span class="step-duration">${n.duration?mockDuration(n.duration):'—'}</span>${icon('chevron')}</summary><div class="timeline-content"><div class="node-description">${esc(n.summary)}</div>${n.type==='工具调用'?`<div class="io-label">${n.status==='失败'?'错误结果':'返回结果'}</div><pre>${esc(JSON.stringify(n.output||{status:n.status},null,2))}</pre>`:n.type==='模型调用'&&n.output?`<div class="node-result">${esc(n.output.answer||n.output.intent||'')}</div>`:''}</div></details>`).join('')}</div>`;}
const inspectorPreviousMock=inspectorContent;
inspectorContent=function(){
 const r=S.phoneRun;if(!r?.mock)return inspectorPreviousMock();
 const meta=`<div class="mock-run-meta"><span class="mono">${esc(r.id)}</span><span class="grow"></span>${mockStatus(r.status)}${badge('Mock')}</div>`;
 if(S.inspectorTab==='执行链路')return meta+mockNodeSummary(r)+renderMockTimeline(r);
 if(S.inspectorTab==='思考过程')return meta+`<div class="inspector-caption">执行摘要 · Mock</div><div class="reason-list">${r.nodes.slice(1).filter(n=>n.type!=='工具调用').map(n=>`<article class="reason-item"><div class="row between"><h4>${esc(n.name)}</h4>${mockStatus(n.status)}</div><p>${esc(n.summary)}</p>${n.output?`<pre class="code-plain">${esc(JSON.stringify(n.output,null,2))}</pre>`:''}</article>`).join('')}</div>`;
 if(S.inspectorTab==='调用工具')return meta+`<div class="tool-list">${r.nodes.filter(n=>n.type==='工具调用').map(n=>`<article class="tool-item"><div class="row between"><h4>${esc(n.name)}</h4>${mockStatus(n.status)}</div><div class="tool-meta-line"><span>只读</span><span>${mockDuration(n.duration)}</span><span class="mono">${esc(n.id)}</span></div><div class="io-grid"><div><span class="subtle-label">输入参数</span><pre class="code-plain">${esc(JSON.stringify(n.input,null,2))}</pre></div><div><span class="subtle-label">${n.status==='失败'?'错误':'返回结果'}</span><pre class="code-plain">${esc(JSON.stringify(n.output||{status:n.status},null,2))}</pre></div></div></article>`).join('')}</div>`;
 return meta+`<div class="mock-chat-log">${S.phoneMessages.map((m,i)=>`<article class="conversation-turn"><div class="turn-caption">第 ${i+1} 轮 <span>${esc(m.date||r.date)}</span></div><div class="log-message"><span class="log-role">用户</span><p>${esc(m.text)}</p></div><div class="log-message"><span class="log-role">Agent</span><div class="message-content">${formatText(m.answer)}</div></div></article>`).join('')}</div>`;
};
function setMockPhoneScenario(state='已完成',opts={}){
 if(!bindPhoneSession())return false;
 const a=agentDefinition(S.activeApp),index=opts.index||0;
 if(!opts.append||!S.mockSessionId)S.mockSessionId='mock-phone-session-'+a.id+'-'+(++S.mockLocalSeq);
 const rid=opts.id||'mock-experience-'+a.id+'-'+(++S.mockLocalSeq);
 const r=createMockRun(a,{id:rid,sessionId:S.mockSessionId,index,round:opts.append?S.phoneMessages.length+1:1,state,userInput:opts.input,date:mockTime(0)});
 r.homeVersion=S.phoneSession.homeVersion;r.homeStyle=S.phoneSession.home.mobileStyle;r.version=S.phoneVersion;
 const m={mock:true,text:r.input,answer:r.output,card:r.card,date:r.date,runId:r.id,appVersion:r.version};
 if(opts.append)S.phoneMessages.push(m);else S.phoneMessages=[m];
 S.mockScenario=state;S.mockPhoneInitialized[S.activeApp]=true;S.phoneRun=r;S.run=clone(r);S.trace=r.nodes[1]?.id||r.nodes[0].id;S.phoneDraft='';S.experienceTab='对话';S.inspectorTab='执行链路';
 let ms=MOCK_UI.sessions.find(s=>s.id===r.sessionId);if(!ms){ms={id:r.sessionId,agentId:a.id,category:a.category,title:'手机体验 · '+r.taskTitle,user:'user-demo-preview',version:r.version,updated:r.date,status:r.status,runIds:[],mock:true};MOCK_UI.sessions.unshift(ms);}
 ms.updated=r.date;ms.status=r.status;ms.runIds.push(r.id);MOCK_UI.runs.push(clone(r));indexMockRun(r);
 S.localRuns||=[];const previous=S.localRuns.findIndex(x=>x.id===r.id);if(previous>=0)S.localRuns[previous]=clone(r);else S.localRuns.push(clone(r));return true;
}
const experienceViewBeforeMock=V.P17;
V.P17=function(){
 if(!S.mockPhoneInitialized[S.activeApp]&&!S.phoneMessages.length){S.mockPhoneInitialized[S.activeApp]=true;setMockPhoneScenario('已完成');}
 const src=mobileHomeSource();return `<div class="experience-controls"><div class="experience-selection"><span class="scope-label">应用</span>${choice('design-experience-app',S.activeApp,S.data.apps.map(a=>({value:a.id,label:a.name})),{label:'选择体验应用'})}<span class="scope-label">首页版本</span>${choice('mobile-phone-source',src?.source||S.phoneSource,[{value:'draft',label:'已保存草稿'},{value:'published',label:'已发布首页'}],{label:'手机首页配置来源'})}${badge(src?.version||'未发布')}</div><div class="experience-actions">${goBtn('AI 对话首页','P18','ghost','panel')}${goBtn('卡片配置','P25','ghost','grid')}${btn('观测记录','mock-open-observe',{cls:'ghost',icon:'activity'})}</div></div><div class="experience-secondary"><span class="scope-label">场景</span>${choice('mock-phone-state',S.mockScenario,[{value:'已完成',label:'查询完成'},{value:'运行中',label:'运行中'},{value:'失败',label:'工具调用失败'},{value:'等待确认',label:'等待人工确认'},{value:'已取消',label:'运行已取消'}],{label:'Mock 场景'})}${badge('Mock 数据')}<span class="source-pill">${esc(mobileStyle(src?.home.mobileStyle).name)}</span><span class="grow"></span>${btn(S.experiencePlaying?'停止回放':'重新回放',S.experiencePlaying?'stop-experience':'play-experience',{icon:S.experiencePlaying?'stop':'play'})}${btn('新建会话','new-phone-session',{cls:'ghost',icon:'plus'})}</div><div class="experience-runtime"><section class="experience-phone-stage"><div class="device-label"><strong>手机体验</strong>${segment(['首页','对话'],S.experienceTab,'experience-tab')}</div><div class="phone-shell iphone17-shell">${phoneScreenContent()}</div></section><section class="inspector-panel"><header class="inspector-tabs">${tabs(['执行链路','思考过程','调用工具','对话日志'],S.inspectorTab,'design-inspector-tab')}${ib('download','export-phone-run','导出当前 Mock 记录')}</header><div class="inspector-body">${S.experiencePlaying?'<div class="run-processing" role="status"><span class="spinner"></span>正在回放 Mock…</div>':''}${inspectorContent()}</div></section></div>`;
};
const sendPhoneBeforeMock=sendPhone;
sendPhone=function(text=S.phoneDraft){text=String(text).trim();if(!text||S.experiencePlaying)return;const idx=/签收|订单\s*A/i.test(text)?1:/售后单|报销|字段/.test(text)?2:0;if(setMockPhoneScenario('已完成',{input:text,index:idx,append:true})){render();$('.phone-messages')?.scrollTo(0,999999);$('[data-compose="phone"]')?.focus();announce('Mock 对话与执行记录已更新。');}};
const clearPhoneBeforeMock=clearMobileSession;
clearMobileSession=function(){clearPhoneBeforeMock();S.mockSessionId='mock-new-session-'+(++S.mockLocalSeq);if(S.page==='P17')S.mockPhoneInitialized[S.activeApp]=true;else delete S.mockPhoneInitialized[S.activeApp];};
// An explicit template preview is not a default empty entry into the experience page.
ACTIONS['mobile-start-draft-confirm']=()=>{clearMobileSession();S.mockPhoneInitialized[S.activeApp]=true;S.phoneSource='draft';closeModal(true);actualNavigate('P17');};
/* Observe centre: category -> Agent -> session -> execution. Selection never modifies an app draft. */
function observeFilters(){const o=S.observe;return `<div class="observe-filters"><div class="filter-field"><span>Agent 分类</span>${choice('observe-category',o.category,['全部分类',...MOCK_CATEGORIES],{label:'Agent 分类'})}</div><div class="filter-field"><span>Agent</span>${choice('observe-agent',o.agent,[{value:'all',label:'全部 Agent'},...observeAgents().map(a=>({value:a.id,label:a.name}))],{label:'选择 Agent'})}</div><div class="filter-field"><span>时间</span>${choice('observe-range',o.range,['全部时间','最近24小时','最近7天'],{label:'观测时间范围'})}</div><div class="filter-field"><span>状态</span>${choice('observe-status',o.status,['全部状态',...MOCK_STATES],{label:'运行状态'})}</div><span class="grow"></span>${btn('重置筛选','observe-reset',{cls:'ghost',icon:'refresh'})}</div>`;}
function observeSessionList(){
 const o=S.observe,q=o.sessionQuery.toLowerCase().trim(),all=observeSessions(),items=all.filter(s=>(s.title+' '+s.id+' '+s.user).toLowerCase().includes(q));
 const key='observe-sessions',p=pagerState(key,6),sig=[o.category,o.agent,q].join('|');if(p.signature!==sig){p.page=1;p.signature=sig;}p.page=Math.min(p.page,Math.max(1,Math.ceil(items.length/p.size)));
 return `<aside class="session-browser" aria-label="Agent 下的会话"><header class="session-browser-head"><strong>会话</strong><span>${all.length}</span></header><div class="session-search">${search('搜索会话、用户…',o.sessionQuery,'observe-session')}</div><button class="all-sessions ${o.session==='all'?'active':''}" data-action="observe-session" data-id="all">${icon('list')}全部会话<span>${all.length}</span></button><div class="session-list">${items.slice((p.page-1)*p.size,p.page*p.size).map(s=>`<button class="session-item ${o.session===s.id?'selected':''}" data-action="observe-session" data-id="${s.id}" aria-pressed="${o.session===s.id}"><div class="session-title">${icon('chat')}<strong>${esc(s.title)}</strong><i class="session-state state-${s.status==='失败'?'error':s.status==='运行中'?'running':s.status==='等待确认'?'waiting':'done'}" aria-label="${s.status}"></i></div><span class="session-id mono">${s.id}</span><div class="session-row-meta"><span>${s.runIds.length} 轮</span><time>${s.updated.slice(5,16)}</time></div></button>`).join('')||'<div class="inline-empty">没有匹配的会话</div>'}</div>${paginationMarkup(key,items.length,{size:6,compact:true})}</aside>`;
}
function runRows(runs){return runs.map(r=>({attrs:`data-status="${r.status}"`,cells:[`<button class="table-link mono" data-action="mock-run-detail" data-id="${r.id}">${esc(r.id)}</button><span class="subtext run-input">${esc(r.input)}</span>`,r.round?String(r.round):'—',mockStatus(r.status),mockDuration(r.duration),mockNumber(r.tokens),r.date.slice(5,19),btn('详情','mock-run-detail',{cls:'text-button',data:`data-id="${r.id}"`})]}));}
function sessionDetail(){
 const o=S.observe,s=currentObservedSession(),runs=observeRuns({useSession:true});
 const meta=s?`<div class="session-info"><div><strong>${esc(s.title)}</strong><span class="session-meta-line"><span class="mono">${s.id}</span><span>${s.user}</span><span>${s.version}</span></span></div><span class="grow"></span>${mockStatus(s.status)}${badge('Mock')}</div>`:`<div class="session-info"><strong>全部会话</strong><span class="muted small">${observeSessions().length} 个会话</span><span class="grow"></span>${badge('Mock')}</div>`;
 const tabsUI=segment(['运行记录','会话消息'],o.detailTab,'observe-detail-tab');
 let body='';
 if(o.detailTab==='会话消息'){
  const rows=runs.slice().sort((a,b)=>a.round-b.round),key='observe-messages',p=pagerState(key,5);p.page=Math.min(p.page,Math.max(1,Math.ceil(rows.length/p.size)));
  body=`<div class="session-transcript">${rows.slice((p.page-1)*p.size,p.page*p.size).map(r=>`<article class="conversation-turn"><div class="turn-caption">第 ${r.round} 轮 <span>${r.date}</span>${mockStatus(r.status)}</div><div class="log-message"><span class="log-role">用户</span><p>${esc(r.input)}</p></div><div class="log-message"><span class="log-role">Agent</span><p>${esc(r.output)}</p></div>${btn('查看本轮链路','mock-trace',{cls:'text-button',icon:'activity',data:`data-id="${r.id}"`})}</article>`).join('')||'<div class="inline-empty">没有符合筛选条件的消息</div>'}</div>${paginationMarkup(key,rows.length,{size:5})}`;
 }else body=pagedTable('observe-runs',['运行 / 输入','轮次','状态','耗时','Token','时间','操作'],runRows(runs),10,'observe-run-table');
 return `<section class="session-detail">${meta}<div class="session-detail-toolbar">${tabsUI}<span class="grow"></span>${search('搜索运行或输入…',o.query,'observe-records')}</div><div id="observe-run-content">${body}</div></section>`;
}
function observedModelCalls(){const ids=new Set(observeRuns().map(r=>r.id));return MOCK_UI.modelCalls.filter(c=>ids.has(c.runId)&&(S.observe.model==='全部模型'||c.model===S.observe.model));}
function observationModelView(){
 const o=S.observe,calls=observedModelCalls(),t=o.modelTab;let headers,rows;
 if(t==='实验快照'){headers=['调用 ID','模型','温度','上下文条数','固定版本','状态','操作'];rows=calls.map(c=>[c.id,esc(c.model),'0.2','2',agentDefinition(c.appId).version,mockStatus(c.status),btn('查看快照','mock-call-detail',{cls:'text-button',data:`data-id="${c.id}"`})]);}
 else if(t==='请求日志'){headers=['请求 ID','Agent','调用时间','状态','耗时','操作'];rows=calls.map(c=>[`<span class="mono">${c.id}</span>`,c.app,c.date,mockStatus(c.status),mockDuration(c.duration),btn('请求 / 响应','mock-call-detail',{cls:'text-button',data:`data-id="${c.id}"`})]);}
 else {headers=['模型 / 调用','Agent','状态','输入 Token','输出 Token','耗时','时间','操作'];rows=calls.map(c=>[`${esc(c.model)}<span class="subtext mono">${c.id}</span>`,c.app,mockStatus(c.status),mockNumber(c.inputTokens),mockNumber(c.outputTokens),mockDuration(c.duration),c.date.slice(5,19),btn('详情','mock-call-detail',{cls:'text-button',data:`data-id="${c.id}"`})]);}
 return `<div class="observe-sub-toolbar">${segment(['对话记录','实验快照','请求日志'],t,'observe-model-tab')}<span class="grow"></span>${choice('observe-model',o.model,['全部模型','DeepSeek','Qwen','GLM'],{label:'筛选模型'})}</div>${pagedTable('observe-model-'+t,headers,rows,10)}`;
}
function observationLogView(){
 const ids=new Set(observeRuns().map(r=>r.id)),o=S.observe,logs=MOCK_UI.logs.filter(l=>ids.has(l.runId)&&(o.level==='全部级别'||l.level===o.level));
 return `<div class="observe-sub-toolbar">${choice('observe-log-level',o.level,['全部级别','INFO','WARN','ERROR'],{label:'日志级别'})}<span class="muted small">${logs.length} 条记录</span></div>${pagedTable('observe-system-logs',['时间','级别','服务','日志内容','关联运行','操作'],logs.map(l=>[l.date,mockStatus(l.level),l.component,esc(l.message),`<button class="table-link mono" data-action="mock-run-detail" data-id="${l.runId}">${l.runId}</button>`,btn('详情','mock-log-detail',{cls:'text-button',data:`data-id="${l.id}"`})]),10)}`;
}
function observationStatsView(){
 const runs=observeRuns(),calls=observedModelCalls(),done=runs.filter(r=>r.status==='已完成'),failed=runs.filter(r=>r.status==='失败'),durations=done.map(r=>r.duration).sort((a,b)=>a-b),avg=durations.length?durations.reduce((a,b)=>a+b,0)/durations.length:0,p95=durations[Math.max(0,Math.ceil(durations.length*.95)-1)]||0;
 const totalTokens=calls.reduce((sum,c)=>sum+c.total,0),type=S.observe.statsTab,keys=type==='按 Agent'?[...new Set(calls.map(c=>c.app))]:type==='按模态'?['文本']:[...new Set(calls.map(c=>c.model))];
 let rows,headers;if(type==='请求明细'){headers=['请求','Agent','模型','输入 Token','输出 Token','总 Token','操作'];rows=calls.map(c=>[c.id,c.app,c.model,mockNumber(c.inputTokens),mockNumber(c.outputTokens),mockNumber(c.total),btn('详情','mock-call-detail',{cls:'text-button',data:`data-id="${c.id}"`})]);}
 else{headers=[type==='按 Agent'?'Agent':type==='按模态'?'模态':'模型','请求数','输入 Token','输出 Token','合计 Token','Token 占比'];rows=keys.map(k=>{const cs=calls.filter(c=>(type==='按 Agent'?c.app:type==='按模态'?c.modality:c.model)===k),it=cs.reduce((s,c)=>s+c.inputTokens,0),ot=cs.reduce((s,c)=>s+c.outputTokens,0),ratio=totalTokens?(it+ot)/totalTokens*100:0;return [esc(k),mockNumber(cs.length),mockNumber(it),mockNumber(ot),mockNumber(it+ot),`<div class="usage-share"><span class="usage-track"><i style="width:${ratio}%"></i></span><span>${ratio.toFixed(1)}%</span></div>`];});}
 return `<div class="observation-summary"><div><span>运行次数</span><strong>${runs.length}</strong></div><div><span>已完成 / 失败</span><strong>${done.length}<small> / ${failed.length}</small></strong></div><div><span>完成请求均耗时</span><strong>${mockDuration(avg)}</strong></div><div><span>P95 耗时</span><strong>${mockDuration(p95)}</strong></div><div><span>模型 Token</span><strong>${mockNumber(totalTokens)}</strong></div></div><div class="observe-sub-toolbar">${segment(['按模型','按 Agent','按模态','请求明细'],type,'observe-stats-tab')}<span class="grow"></span>${badge('Mock 统计')}</div>${pagedTable('observe-stats-'+type,headers,rows,10)}`;
}
V.P20=function(){return `<div class="observe-header">${tabs(['Agent 运行','模型调用','系统日志','统计'],S.recordTab,'record-tab','inline')}<span class="grow"></span>${badge('Mock 数据')}${btn('导出筛选结果','export-observe-mock',{icon:'download'})}</div>${observeFilters()}${S.recordTab==='Agent 运行'?`<div class="observe-workspace">${observeSessionList()}${sessionDetail()}</div>`:S.recordTab==='模型调用'?observationModelView():S.recordTab==='系统日志'?observationLogView():observationStatsView()}`;};
/* Expanded trace/context for any mock record, rather than unrelated fixed JSON. */
function findMockRun(id){return MOCK_UI.runs.find(r=>r.id===id)||(S.localRuns||[]).find(r=>r.id===id&&r.mock);}
const originalTraceViewMock=V.P08,originalContextViewMock=V.P09;
V.P08=function(){
 const r=S.run;if(!r?.mock)return originalTraceViewMock();const n=r.nodes.find(n=>n.id===S.trace)||r.nodes[1]||r.nodes[0];S.trace=n.id;
 const max=Math.max(r.duration,...r.nodes.map(n=>n.start+n.duration),.1),axis=Array.from({length:5},(_,i)=>`<span>${(max*i/4).toFixed(1)} s</span>`).join('');
 return `<div class="toolbar">${goBtn('返回观测中心','P20','ghost','back')}<span class="mono">${esc(r.id)}</span>${badge(r.app)}${mockStatus(r.status)}${badge('Mock')}<span class="grow"></span>${goBtn('上下文检查','P09','','code')}${btn('导出链路','export-mock-trace',{icon:'download'})}</div>${mockNodeSummary(r)}<div class="trace-layout"><section><div class="trace-table"><div class="trace-table-head"><div>调用实例</div><div class="time-axis">${axis}</div></div>${r.nodes.map(x=>`<button class="trace-row ${n.id===x.id?'selected':''}" data-action="select-trace" data-id="${x.id}" aria-pressed="${n.id===x.id}"><span class="trace-tree-label" style="--depth:${x.depth}">${icon(x.type==='工具调用'?'plug':x.type==='模型调用'?'model':'network')}<span><strong>${esc(x.name)}</strong><small>${esc(x.type)} · ${x.status}</small></span></span><span class="trace-time-cell"><span class="trace-bar-track"><span class="trace-bar ${x.type==='工具调用'?'tool':''} ${x.status==='失败'?'failed-bar':''}" style="--start:${Math.min(x.start/max*100,99)}%;--duration:${Math.max(.3,x.duration/max*100)}%"></span></span></span></button>`).join('')}</div><div class="trace-bottom"><h3>本轮输入</h3><p>${esc(r.input)}</p></div><div class="trace-bottom"><h3>答复</h3><p>${esc(r.output)}</p></div></section><aside class="trace-detail"><div class="detail-type">${esc(n.type)}</div><h3>${esc(n.name)}</h3>${tabs(['概览','输入 / 输出'],S.traceTab,'trace-tab','slim')}${S.traceTab==='概览'?facts([['状态',mockStatus(n.status)],['耗时',mockDuration(n.duration)],['模型',esc(n.model||'—')],['Token',n.tokens?mockNumber(n.tokens.input+n.tokens.output):'—'],['数据来源','UI Mock']])+`<div class="rule"></div><p class="small">${esc(n.summary)}</p>`:`<span class="subtle-label">输入</span><pre class="code-plain">${esc(JSON.stringify(n.input||{message:r.input},null,2))}</pre><div class="rule"></div><span class="subtle-label">输出</span><pre class="code-plain">${esc(JSON.stringify(n.output||{status:n.status},null,2))}</pre>`}<div class="evidence-actions">${goBtn('检查上下文','P09','','code')}</div></aside></div>`;
};
V.P09=function(){
 const r=S.run;if(!r?.mock)return originalContextViewMock();const options=r.nodes.filter(n=>n.type==='模型调用');let n=options.find(n=>n.id===S.trace)||options[0];if(!n)return originalContextViewMock();S.trace=n.id;
 const request={mock:true,run_id:r.id,session_id:r.sessionId,invocation_id:n.id,model:n.model,parameters:{temperature:.2},messages:[{role:'system',content:'根据授权数据回答，保留来源；没有结果时说明状态。'},{role:'user',content:r.input}],context:n.input};
 let body;if(S.contextTab==='消息来源')body=table(['顺序','来源','作用范围','内容'],[['1','系统提示词','Agent','运行版本中的配置'],['2','用户输入','当前会话',esc(r.input)],['3','工具结果','当前运行',esc(r.nodes.filter(n=>n.type==='工具调用').map(n=>n.name).join('、'))]]);
 else if(S.contextTab==='压缩差异')body=panel('上下文状态',facts([['是否压缩','本条 Mock 未发生压缩'],['输入 Token',mockNumber(n.tokens?.input)],['原始消息条数','2'] ]));
 else if(S.contextTab==='资源注入')body=table(['资源','类型','固定版本','本次状态'],r.nodes.filter(n=>n.type==='工具调用').map(n=>[esc(n.name),'工具','v1',mockStatus(n.status)]));
 else body=`<div class="evidence-layout">${codeBlock(request,'request.mock.json')}${panel('调用信息',facts([['模型',esc(n.model)],['输入 Token',mockNumber(n.tokens?.input)],['输出 Token',mockNumber(n.tokens?.output)],['固定版本',esc(r.version)],['状态',mockStatus(n.status)],['来源','UI Mock']]))}</div>`;
 return `<div class="toolbar">${goBtn('返回调用链路','P08','ghost','back')}${choice('context-call',n.id,options.map(n=>({value:n.id,label:n.name})),{label:'模型调用实例'})}<span class="mono muted">${r.id}</span><span class="grow"></span>${badge('Mock')}${btn('导出请求','export-mock-context',{icon:'download'})}</div>${tabs(['最终请求','消息来源','压缩差异','资源注入'],S.contextTab,'context-tab')}${body}`;
};
function showMockRunDetail(id,tab='概览'){
 const r=findMockRun(id);if(!r)return notify('没有找到对应的 Mock 运行。');S.mockDetailId=id;S.mockDetailTab=tab;
 const header=`<div class="detail-run-context"><div class="row">${badge(r.app)}${mockStatus(r.status)}${badge('Mock')}</div><span class="mono">${r.id}</span><span class="muted small">${r.sessionId} · 第 ${r.round} 轮</span></div>`;
 const nav=segment(['概览','输入 / 输出','执行节点'],tab,'mock-detail-tab');
 let body;if(tab==='执行节点')body=mockNodeSummary(r)+renderMockTimeline(r);else if(tab==='输入 / 输出')body=`<span class="subtle-label">用户输入</span><pre class="code-plain">${esc(r.input)}</pre><div class="rule"></div><span class="subtle-label">Agent 答复</span><pre class="code-plain">${esc(r.output)}</pre>`;
 else body=facts([['Agent 分类',esc(r.category)],['固定版本',esc(r.version)],['开始时间',r.date],['耗时',mockDuration(r.duration)],['模型调用',String(r.modelCalls)],['工具调用',String(r.toolCalls)],['输入 / 输出 Token',mockNumber(r.inputTokens)+' / '+mockNumber(r.outputTokens)]])+`<div class="rule"></div><span class="subtle-label">用户输入</span><p>${esc(r.input)}</p><div class="rule"></div><span class="subtle-label">答复</span><p>${esc(r.output)}</p>`;
 openModal('运行详情',header+`<div class="detail-tabs">${nav}</div>`+body,btn('关闭','close-modal')+btn('打开调用链路','mock-trace',{cls:'primary',icon:'activity',data:`data-id="${r.id}"`}), 'mock-run-detail',true);
 $('#modal').classList.add('mock-detail-dialog');
}
function refreshObserveInput(el,fn){const selector=el.dataset.search;const pos=el.selectionStart;fn();render();const next=$(`[data-search="${selector}"]`);next?.focus({preventScroll:true});try{next?.setSelectionRange(pos,pos);}catch{}}
function resetObservePages(){Object.keys(S.pagers).filter(k=>k.startsWith('observe-')).forEach(k=>delete S.pagers[k]);}
const chooseBeforeMock=getChoiceValue;
getChoiceValue=function(k,v){
 const map={'observe-category':'category','observe-agent':'agent','observe-range':'range','observe-status':'status','observe-log-level':'level','observe-model':'model'};
 if(map[k]){S.observe[map[k]]=v;resetObservePages();if(k==='observe-category')resetObserveScope();if(k==='observe-agent'){S.observe.sessionQuery='';S.observe.session=observeSessions()[0]?.id||'all';}render();return;}
 if(k==='mock-phone-state'){if(S.phoneDraft.trim()){S.pendingMockState=v;openModal('切换 Mock 场景',note('切换将替换当前示例对话。未发送的输入会被清空。','warn'),btn('取消','close-modal')+btn('切换场景','mock-state-confirm',{cls:'primary'}),'mock-switch');}else{setMockPhoneScenario(v);render();}return;}
 if(k==='design-experience-app'){
  guardNavigation('P17',()=>{switchApplication(v,'P17');if(S.activeApp===v){setMockPhoneScenario('已完成');render();}});return;
 }
 chooseBeforeMock(k,v);
};
const tabBeforeMock=ACTIONS.tab;
ACTIONS.tab=el=>{if(el.dataset.key==='record-tab'){S.recordTab=el.dataset.value;S.observe.query='';resetObservePages();render();}else tabBeforeMock(el);};
const segmentBeforeMock=ACTIONS.segment;
ACTIONS.segment=el=>{
 const k=el.dataset.key,v=el.dataset.value;
 const map={'observe-detail-tab':'detailTab','observe-model-tab':'modelTab','observe-stats-tab':'statsTab'};
 if(map[k]){S.observe[map[k]]=v;resetObservePages();render();return;}
 if(k==='mock-detail-tab'){showMockRunDetail(S.mockDetailId,v);return;}
 segmentBeforeMock(el);
};
Object.assign(ACTIONS,{
 'ui-page':el=>{const p=pagerState(el.dataset.pager);p.page=Math.max(1,Math.min(Number(el.dataset.number)||1,p.totalPages));if(S.page==='P20')render();else applyPagedList();const bar=$(`[data-pager-bar="${CSS.escape(el.dataset.pager)}"]`);const current=$('[aria-current="page"]',bar||document);current?.focus({preventScroll:true});announce('已切换到第 '+p.page+' 页。');},
 'ui-page-jump':el=>{const key=el.dataset.pager,input=$(`[data-page-jump="${CSS.escape(key)}"]`),p=pagerState(key),n=Number(input?.value);if(!Number.isInteger(n)||n<1||n>p.totalPages){input?.setAttribute('aria-invalid','true');const error=$(`[data-pager-error="${CSS.escape(key)}"]`);if(error){error.hidden=false;error.textContent='请输入 1–'+p.totalPages+' 之间的整数页码';}input?.focus();return;}p.page=n;if(S.page==='P20')render();else applyPagedList();announce('已跳转到第 '+n+' 页。');},
 'observe-session':el=>{S.observe.session=el.dataset.id;S.observe.query='';delete S.pagers['observe-runs'];delete S.pagers['observe-messages'];render();},
 'observe-reset':()=>{Object.assign(S.observe,{category:'全部分类',agent:'all',session:'all',sessionQuery:'',query:'',status:'全部状态',range:'全部时间',level:'全部级别',model:'全部模型'});resetObservePages();render();},
 'mock-run-detail':el=>showMockRunDetail(el.dataset.id),
 'mock-trace':el=>{const r=findMockRun(el.dataset.id);if(!r)return;S.run=clone(r);S.trace=r.nodes[1]?.id||r.nodes[0].id;S.traceTab='概览';closeModal(true);navigate('P08');},
 'mock-call-detail':el=>{const c=MOCK_UI.modelCalls.find(c=>c.id===el.dataset.id);if(!c)return;openModal('模型调用详情',`<div class="row">${badge(c.model)}${mockStatus(c.status)}${badge('Mock')}</div><div class="rule"></div>${facts([['调用 ID',`<span class="mono">${c.id}</span>`],['Agent',c.app],['输入 / 输出 Token',mockNumber(c.inputTokens)+' / '+mockNumber(c.outputTokens)],['耗时',mockDuration(c.duration)]])}<div class="rule"></div><span class="subtle-label">请求</span><pre class="code-plain">${esc(JSON.stringify(c.request,null,2))}</pre><div class="rule"></div><span class="subtle-label">响应</span><pre class="code-plain">${esc(JSON.stringify(c.response,null,2))}</pre>`,btn('关闭','close-modal')+btn('关联运行','mock-run-detail',{data:`data-id="${c.runId}"`,cls:'primary'}),'mock-call',true);},
 'mock-log-detail':el=>{const l=MOCK_UI.logs.find(l=>l.id===el.dataset.id);if(!l)return;openModal('日志详情',facts([['时间',l.date],['级别',mockStatus(l.level)],['服务',l.component],['日志',esc(l.message)]])+`<div class="rule"></div><pre class="code-plain">${esc(JSON.stringify(l.detail,null,2))}</pre>`,btn('关闭','close-modal')+btn('关联运行','mock-run-detail',{data:`data-id="${l.runId}"`,cls:'primary'}),'mock-log');},
 'mock-state-confirm':()=>{const state=S.pendingMockState;closeModal(true);setMockPhoneScenario(state);render();},
 'play-experience':()=>{if(S.experiencePlaying)return;S.experiencePlaying=true;render();S.experienceTimer=setTimeout(()=>{S.experiencePlaying=false;setMockPhoneScenario(S.mockScenario);render();announce('Mock 示例回放完成。');},500);},
 'mock-open-observe':()=>{const a=agentDefinition(S.activeApp);Object.assign(S.observe,{category:MOCK_CATEGORIES.includes(a.category)?a.category:'全部分类',agent:MOCK_AGENTS.some(x=>x.id===a.id)?a.id:'all',session:MOCK_UI.sessions.some(s=>s.id===S.phoneRun?.sessionId)?S.phoneRun.sessionId:'all',status:'全部状态',query:'',sessionQuery:''});S.recordTab='Agent 运行';resetObservePages();navigate('P20');},
 'export-observe-mock':()=>{let records;if(S.recordTab==='Agent 运行')records=observeRuns({useSession:true});else if(S.recordTab==='模型调用'||S.recordTab==='统计')records=observedModelCalls();else{const ids=new Set(observeRuns().map(r=>r.id));records=MOCK_UI.logs.filter(l=>ids.has(l.runId)&&(S.observe.level==='全部级别'||l.level===S.observe.level));}downloadFile('agent-studio-observation-mock.json',JSON.stringify({mock:true,dataset:S.recordTab,filters:S.observe,total:records.length,records},null,2),'application/json;charset=utf-8');},
 'export-mock-trace':()=>downloadFile('trace-mock.json',JSON.stringify({mock:true,run:S.run},null,2),'application/json;charset=utf-8'),
 'export-mock-context':()=>{const n=S.run.nodes.find(n=>n.id===S.trace);downloadFile('context-mock.json',JSON.stringify({mock:true,run_id:S.run.id,node:n},null,2),'application/json;charset=utf-8');}
});
document.addEventListener('change',e=>{const el=e.target,key=el.dataset.pageSize;if(!key)return;const n=Number(el.value);if(![5,6,10,20,50].includes(n))return;const p=pagerState(key);p.size=n;p.page=1;if(S.page==='P20')render();else applyPagedList();announce('每页显示 '+n+' 条。');});
document.addEventListener('keydown',e=>{if(e.key==='Enter'&&e.target.dataset.pageJump){e.preventDefault();ACTIONS['ui-page-jump']({dataset:{pager:e.target.dataset.pageJump}});}});
document.addEventListener('input',e=>{const el=e.target;if(el.dataset.search==='observe-session'){refreshObserveInput(el,()=>{S.observe.sessionQuery=el.value;delete S.pagers['observe-sessions'];});}else if(el.dataset.search==='observe-records'){refreshObserveInput(el,()=>{S.observe.query=el.value;delete S.pagers['observe-runs'];delete S.pagers['observe-messages'];});}});
/* Delete duplicate page headings and their vacant containers; retain controls and breadcrumbs. */
function compactPageChrome(){
 const root=$('#main');root.setAttribute('aria-label',pageInfo[S.page]?.[0]||'工作区');
 $$('.page-head',root).forEach(head=>{
  $$('h1,.page-description',head).forEach(el=>el.remove());
  $$('.page-title-copy',head).forEach(el=>{if(!el.textContent.trim()&&!el.querySelector('button,input,select'))el.remove();});
  if(head.classList.contains('app-heading'))$$('.head-title>.resource-icon',head).forEach(el=>el.remove());
  $$('.head-title,.head-actions,.model-top-controls',head).forEach(el=>{if(!el.textContent.trim()&&!el.querySelector('button,input,select,.segment,.badge,.status'))el.remove();});
  if(!head.textContent.trim()&&!head.querySelector('button,input,select')){head.remove();return;}
  head.classList.add('page-action-strip');
  const next=head.nextElementSibling;
  if(!head.querySelector('.model-top-controls')&&next&&next.matches('.toolbar,.mobile-scope')){
   const controls=document.createElement('div');controls.className='inline-page-actions';
   while(head.firstChild){const child=head.firstChild;if(child.nodeType===1&&child.matches('.head-title,.head-actions')){while(child.firstChild)controls.appendChild(child.firstChild);child.remove();}else controls.appendChild(child);}
   next.appendChild(controls);head.remove();
  }
 });
 // Keep the object identity in navigation after removing its former big heading.
 if(['P05','P06','P07','P11','P12'].includes(S.page)){$('#breadcrumbs').insertAdjacentHTML('beforeend',`<span class="crumb-slash">/</span><span class="crumb-object">${esc(activeApp().name)}</span>`);}
 if(S.page==='P14')$('#breadcrumbs').insertAdjacentHTML('beforeend',`<span class="crumb-slash">/</span><span class="crumb-object">${esc(activeSkill().name)}</span>`);
 if(S.page==='P27')$('#breadcrumbs').insertAdjacentHTML('beforeend',`<span class="crumb-slash">/</span><span class="crumb-object">${esc(selectedCard().name)}</span>`);
}
const renderBeforeMock=render;
render=function(){renderBeforeMock();compactPageChrome();applyPagedList();};
ACTIONS['demo-details']=()=>openModal('UI Mock 环境',`<div class="demo-details">${facts([['数据来源','预置 Mock + 当前浏览器编辑'],['观测数据','Agent、会话、运行、模型调用与日志'],['外部请求','无'],['首页配置对象','智能体验中的手机 AI 对话首页']])}<p>时间、Token、执行状态均为界面展示用的模拟数据，不代表真实服务调用。手机首页模板及原有草稿、发布、回滚交互保持不变。</p></div>`,btn('交互状态示例','design-states',{cls:'ghost'})+btn('关闭','close-modal'),'demo-details');
const mockEnvironment=$('.demo-environment');if(mockEnvironment){mockEnvironment.innerHTML='<i aria-hidden="true"></i>Mock';mockEnvironment.setAttribute('aria-label','UI Mock 环境与数据说明');}

const renderMobileBeforeMockCard=renderMobileHome;
renderMobileHome=function(source,options={}){
 const html=renderMobileBeforeMockCard(source,options);
 if(!options.live||options.mode==='首页'||!S.phoneMessages.some(m=>m.mock&&m.card))return html;
 const t=document.createElement('template');t.innerHTML=html;
 t.content.querySelectorAll('.message-turn').forEach((turn,i)=>{
  const msg=S.phoneMessages[i];if(!msg?.mock||!msg.card)return;
  const run=findMockRun(msg.runId);if(!run)return;
  const tool=run.nodes.find(n=>n.type==='工具调用'&&n.name==='lookup_status');const order=run.nodes.find(n=>n.name==='lookup_order');
  const record=tool?.output||{},info=order?.output||{};
  const result=turn.querySelector('.business-result');if(!result)return;
  const kind=source.card||'物流信息卡',isOrder=kind.includes('订单'),isList=kind.includes('列表');
  const state=info.status||'运输中',title=isList?'查询结果':isOrder?'订单 '+(info.order_id||'B'):'订单 '+(info.order_id||'B')+' · 物流信息';
  const body=isOrder?`<div class="result-facts"><div><label>订单号</label><strong>${esc(info.order_id||'B')}</strong></div><div><label>状态</label><strong>${esc(state)}</strong></div><div><label>数据来源</label><strong>${esc(info.source||'订单服务 · Mock')}</strong></div><div><label>更新时间</label><strong>${esc(record.updated_at||'')}</strong></div></div>`:isList?`<div class="result-list-row">${icon('package')}<strong>订单 ${esc(info.order_id||'B')}</strong><span>${esc(state)}</span></div><div class="result-list-row">${icon('truck')}<strong>物流</strong><span>${esc(record.latest_event||'')}</span></div>`:`<div class="logistics-steps"><div class="logistics-step"><strong>已核对订单信息</strong><small>${esc(info.source||'订单服务 · Mock')}</small></div><div class="logistics-step"><strong>${esc(record.latest_event||'到达转运中心')}</strong><small>${esc(record.updated_at||'')}</small></div></div>`;
  result.innerHTML=`<div class="result-header">${resourceIcon(isOrder?'package':isList?'list':'truck','green')}<div><div class="result-title">${esc(title)}</div><div class="result-subtitle">${esc(record.tracking_id||'')}</div></div>${badge(state,'ok')}</div><div class="result-body">${body}</div><div class="result-footer">${esc(record.source||'物流服务 · Mock')}</div>`;
 });
 return t.innerHTML;
};

// Preserve design-review routes while defaulting the experience page to a populated state.
DESIGN_VIEWS['experience-run']=()=>setMockPhoneScenario('已完成');
DESIGN_VIEWS['experience-tools']=()=>{setMockPhoneScenario('已完成');S.inspectorTab='调用工具';};
DESIGN_VIEWS['experience-reason']=()=>{setMockPhoneScenario('已完成');S.inspectorTab='思考过程';};
DESIGN_VIEWS['experience-logs']=()=>{setMockPhoneScenario('已完成');S.inspectorTab='对话日志';};
DESIGN_VIEWS['experience-error']=()=>setMockPhoneScenario('失败');
DESIGN_VIEWS['experience-running']=()=>setMockPhoneScenario('运行中');
DESIGN_VIEWS['observations-models']=()=>{S.recordTab='模型调用';};
DESIGN_VIEWS['observations-logs']=()=>{S.recordTab='系统日志';};
DESIGN_VIEWS['observations-stats']=()=>{S.recordTab='统计';};
render();
if(INITIAL_DESIGN_VIEW&&DESIGN_VIEWS[INITIAL_DESIGN_VIEW])applyDesignView(INITIAL_DESIGN_VIEW);

