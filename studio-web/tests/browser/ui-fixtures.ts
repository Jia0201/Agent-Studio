import type {Page} from '@playwright/test';
export const appId='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',modelId='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',homeId='cccccccc-cccc-4ccc-8ccc-cccccccccccc',sessionId='dddddddd-dddd-4ddd-8ddd-dddddddddddd',runId='eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee';
export const longName='企业售后服务协作团队👩🏽‍💻特别长的完整名称';
export async function uiFixture(page:Page){
 const control={failSave:false,status:'succeeded',bootstrapFailure:false,h5Delay:0,savedBodies:[] as unknown[],previewAccessCount:0};
 let revision=1;
 let definition={kind:'multi',templateKey:'supervisor',icon:{kind:'builtin',name:'bot'},members:[{key:'coordinator',name:'主智能体完整名称👩🏽‍💻协作中心',role:'coordinator',systemPrompt:'识别用户需求，仅在需要时委派给授权成员，汇总真实结果。',deploymentId:modelId,skillVersionIds:[],mcpConnectionIds:[],memoryResourceIds:['99999999-9999-4999-8999-999999999999'],allowTargets:['support','orders'],executionPolicy:{maxTurns:20,timeoutSeconds:300}},{key:'support',name:'客户服务智能体🧑‍💻完整名称',role:'worker',systemPrompt:'回答售后政策问题。',deploymentId:modelId,skillVersionIds:[],mcpConnectionIds:[],memoryResourceIds:[]},{key:'orders',name:'订单查询处理智能体完整名称',role:'worker',systemPrompt:'查询订单状态，不编造工具结果。',deploymentId:modelId,skillVersionIds:[],mcpConnectionIds:[],memoryResourceIds:[]}]};
 let run:any=null;
 const detail=()=>({application:{id:appId,name:longName,goal:'处理售后咨询与订单查询',source:'platform',kind:'multi',status:'pending_publish',currentDraftRevision:revision,memberCount:3,updatedAt:'2026-11-01T08:00:00Z'},draft:{id:'draft',applicationId:appId,revision,definition,updatedAt:'2026-11-01T08:00:00Z'}});
 const model={id:modelId,name:'受控模型配置很长的完整名称',providerId:'provider',credentialId:'credential',version:1,config:{name:'受控语言模型',model:'controlled-chat',providerId:'provider',credentialId:'credential',capabilities:{operations:['chat'],parameters:['temperature'],vision:true,cancel:true},parameters:{temperature:0}}};
 await page.route(url => url.pathname.startsWith('/api/'),async route=>{
  const req=route.request(),url=new URL(req.url()),p=url.pathname.slice(4),method=req.method(),json=(value:unknown,status=200)=>route.fulfill({json:value,status});
  if(p==='/auth/me')return json({userId:'user',workspaceId:'workspace',workspaceName:'页面验收空间',tenantId:'tenant',role:'admin',environment:'test',mockEnabled:false});
  if(p==='/me')return json({id:'user',displayName:'页面验收用户',phone:'19900000001',avatar:null,role:'admin',workspace:{id:'workspace',name:'页面验收空间'}});
  if(p==='/me/contexts')return json({platformAdmin:false,currentWorkspaceId:'workspace',items:[{workspaceId:'workspace',workspaceName:'页面验收空间',workspaceRole:'admin',tenantId:'tenant',tenantName:'验收租户',tenantRole:'admin'}]});
  if(p==='/providers')return json([{id:'provider',name:'受控测试厂商',protocol:'openai',baseUrl:'https://controlled.example.test/v1'}]);
  if(p==='/credentials')return json([{id:'credential',providerId:'provider',alias:'受控凭据',enabled:true,revoked:false,mask:'•••• test'}]);
  if(p==='/deployments')return json([model,{...model,id:'model-b',name:'受控第二模型'}]);
  if(p.endsWith('/parameter-settings'))return json({definitions:[{key:'temperature',label:'温度',support:'supported',type:'number',min:0,max:2,step:.1,definitionVersion:1,platformDefaultMode:'provider-default'}],personalDefaults:{},resolvedParameters:{},omittedParameters:['temperature'],parameterDefinitionVersion:1});
  if(p==='/agent-resources')return json({items:[]});
  if(p==='/agent-applications'){
   if(method==='POST')return json(detail(),201);
   if(!url.searchParams.has('page'))return json({items:[detail().application],nextCursor:null});
   const page=Number(url.searchParams.get('page')), pageSize=Number(url.searchParams.get('pageSize'));
   return json({items:page===1?[detail().application]:[],nextCursor:null,page,pageSize,total:1});
  }
  if(p===`/agent-applications/${appId}`)return json(detail());
  if(p===`/agent-applications/${appId}/draft`){const input=req.postDataJSON();control.savedBodies.push(input);if(control.failSave)return json({code:'REVISION_CONFLICT',message:'配置保存失败，请保留当前输入。'},409);definition=input.definition;revision++;return json(detail());}
  if(p===`/agent-applications/${appId}/compile`)return json({versionId:'ffffffff-ffff-4fff-8fff-ffffffffffff',warnings:[]});
  if(p===`/agent-applications/${appId}/runs`)return json({items:run?[{...run,status:control.status}]:[]});
  if(p==='/agent-runs'&&method==='POST'){const body=req.postDataJSON();run={id:runId,applicationId:appId,applicationVersionId:'ffffffff-ffff-4fff-8fff-ffffffffffff',sessionId,status:control.status,input:body.input,result:control.status==='succeeded'?{text:'已完成本次查询。'}:null,errorCode:control.status==='failed'?'CONTROLLED_MODEL_ERROR':null,safeMessage:control.status==='failed'?'受控接口返回错误，请修改输入后继续。':null,lastSequence:'2',createdAt:'2026-11-01T08:00:00Z',completedAt:control.status==='running'?null:'2026-11-01T08:00:02Z',engine:'agentscope-service-java-2.0.5'};return json({run},202);}
  if(p===`/agent-runs/${runId}`)return json({run:{...run,status:control.status}});
  if(p===`/agent-runs/${runId}/events`)return json({items:[],nextCursor:null,run:{...run,status:control.status}});
  if(p===`/agent-applications/${appId}/versions`)return json({items:[{id:'v1',version:2,releaseId:'r1',createdAt:'2026-11-01T08:00:00Z',definition},{id:'v0',version:1,releaseId:'r0',createdAt:'2026-10-31T08:00:00Z',definition}]});
  if(p===`/agent-applications/${appId}/releases`)return json({items:[{id:'r1',applicationVersionId:'v1',version:2,createdAt:'2026-11-01T08:00:00Z'},{id:'r0',applicationVersionId:'v0',version:1,createdAt:'2026-10-31T08:00:00Z'}],deployment:{id:'published',revision:1,releaseId:'r1',previousReleaseId:'r0',publishedVersion:2,configurationRevision:1},channels:{web:true,mobile:false,external:false}});
  if(p.endsWith('/publish'))return json({release:{version:2}});
  if(p.includes('/rollback'))return json({ok:true});
  if(p==='/studio/overview' && new URL(route.request().url()).searchParams.get('section')==='totals')return json({applications:{total:1,draft:1,published:0},cards:{total:0,published:0}});
  if(p==='/studio/overview')return json({applications:{total:1,draft:1,published:0},resources:{skill:0,mcp:0,memory:1},templates:[],recentRuns:[{id:runId,applicationId:appId,applicationName:longName,sessionId,status:'succeeded',input:'查询订单配送情况',createdAt:'2026-11-01T08:00:00Z',completedAt:'2026-11-01T08:00:02Z'}]});
  if(p==='/studio/gallery')return json({items:[{id:appId,name:longName}],nextCursor:null});
  if(p==='/studio/design-documents' && url.searchParams.get('kind')==='application_template')return json({items:[]});
  if(p==='/studio/design-documents')return json({items:[{id:homeId,publishedVersionId:'home-v1',document:{name:'售后服务首页',applicationId:appId}}]});
  if(p==='/mobile/preview-access'){control.previewAccessCount++;return control.bootstrapFailure?json({code:'MOBILE_PREVIEW_DENIED',message:'H5 服务连接失败，请重新连接。'},503):json({accessToken:'a'.repeat(64),presentation:{homeId,document:{}},expiresAt:'2099-01-01T00:00:00Z'});}
  if(p==='/runs')return json([]);
  if(p==='/conversations')return json([{id:'conversation',title:'模型记录回归对话',updatedAt:'2026-11-01T08:00:00Z',createdAt:'2026-11-01T08:00:00Z',turns:1}]);
  if(p==='/experiments')return json([]);
  if(p==='/usage')return json({records:[],series:[],limit:10000,summary:{inputTokens:null,outputTokens:null,totalTokens:null,images:null,audioSeconds:null,videoSeconds:null,cacheTokens:null,requests:0,successes:0,unknown:0,missingByField:{inputTokens:0,outputTokens:0,totalTokens:0}}});
  return json({code:'UI_FIXTURE_UNHANDLED',message:'本次页面测试未提供此接口：'+p},404);
 });
 await page.route('**/v2/**',route=>route.fulfill({json:{session:{id:sessionId,agentId:appId},configuration:{revision:'1',definition:{name:longName,members:[]}},runtimeEvents:[{id:'s',seq:'1',type:'session.run_started',occurredAt:'2026-11-01T08:00:00Z',payload:{run_id:runId}},{id:'u',seq:'2',type:'user.message',payload:{text:'查询订单配送情况'}},{id:'o',seq:'3',type:'agent.message',payload:{text:'配送中'}},{id:'e',seq:'4',type:'session.status_idle',occurredAt:'2026-11-01T08:00:02Z'}],officialEvents:[]}}));
 await page.route('http://127.0.0.1:5199/**',route=>route.fulfill({contentType:'text/html',body:`<!doctype html><html><meta charset="utf-8"><style>html,body{margin:0;height:100%;font:16px sans-serif}main{height:100%;display:flex;flex-direction:column}header{padding:20px;border-bottom:1px solid #eee}.body{flex:1;min-height:0;overflow:auto;padding:20px}footer{padding:18px;border-top:1px solid #eee}button,input{font:inherit;padding:8px}</style><main><header>受控 H5 首页</header><div class="body"><h2>售后服务</h2><p>这是独立 H5 协议的受控页面验收内容。</p><button id="chat">开始聊天</button></div><footer><input aria-label="H5 消息" placeholder="发送消息"><button id="send">发送</button></footer></main><script>const nonce=crypto.randomUUID();const origin=new URLSearchParams(location.search).get('parentOrigin');const host=parent===window?opener:parent;setTimeout(()=>host.postMessage({type:'agent-studio.h5.ready',protocolVersion:1,nonce},origin),${control.h5Delay});addEventListener('message',e=>{if(e.origin!==origin||e.source!==host||e.data.nonce!==nonce)return;host.postMessage({type:'agent-studio.h5.connected',protocolVersion:1,nonce},origin)});document.querySelector('#chat').onclick=()=>document.querySelector('.body').innerHTML='<h2>H5 对话</h2><p>你好，请问有什么可以帮你？</p>';document.querySelector('#send').onclick=()=>document.querySelector('.body').innerHTML+='<article>订单状态卡片 · 配送中</article>';</script></html>`}));
 return control;
}
