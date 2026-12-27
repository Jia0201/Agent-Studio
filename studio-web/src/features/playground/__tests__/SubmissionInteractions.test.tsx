// @vitest-environment jsdom
// Deferred controlled responses; no model, runtime, database, or external service is contacted.
import {act,createElement,useState} from 'react';
import {createRoot,type Root} from 'react-dom/client';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {afterEach,beforeEach,describe,expect,it,vi} from 'vitest';
import type {RunView} from '@agent-studio/contracts/legacy/index';
import type {AgentRunView} from '@agent-studio/contracts/legacy/agent/executions';
import {Workbench} from '@/features/playground/Workbench';
import {useAgentDebug} from '@/features/agents/hooks/useAgentDebug';
import {AgentConversationWorkspace} from '@/features/agents/components/ConversationWorkspace';
import {clearSubmittedDraft} from '@/shared/ui/SubmissionFeedback';
import {useSessionFiles} from '@/shared/ui/SessionFiles';
import type {Deployment,Provider,Credential} from '@/shared/api/client';
import {serviceUnavailable} from '@/shared/api/errorMessage';

vi.mock('@/features/playground/DebugPanel',()=>({DebugPanel:()=>null}));
const appId='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',versionId='ffffffff-ffff-4fff-8fff-ffffffffffff',sessionId='dddddddd-dddd-4ddd-8ddd-dddddddddddd',modelId='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const deployment={id:modelId,name:'受控模型',providerId:'provider',credentialId:'credential',version:1,config:{name:'受控模型',providerId:'provider',credentialId:'credential',endpointConfig:{},model:'controlled',capabilities:{operations:['chat'],parameters:[],vision:false,cancel:true},parameters:{}}} as Deployment;
const providers:Provider[]=[{id:'provider',name:'受控厂商',protocol:'openai',baseUrl:'https://not-contacted.example.test'}];
const credentials:Credential[]=[{id:'credential',providerId:'provider',alias:'受控引用',mask:'test',enabled:true,revoked:false}];
function deferred<T>(){let resolve!:(value:T)=>void,reject!:(cause:unknown)=>void;const promise=new Promise<T>((yes,no)=>{resolve=yes;reject=no;});return {promise,resolve,reject};}
const json=(body:unknown,status=200)=>new Response(JSON.stringify(body),{status,headers:{'Content-Type':'application/json'}});
let root:Root,host:HTMLDivElement,client:QueryClient;
beforeEach(()=>{
 vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
 vi.stubGlobal('ResizeObserver',class{observe(){}unobserve(){}disconnect(){}});
 vi.stubGlobal('requestAnimationFrame',(fn:FrameRequestCallback)=>setTimeout(()=>fn(0),0));
 vi.stubGlobal('cancelAnimationFrame',clearTimeout);
 window.history.replaceState(null,'','/playground/chat');
 host=document.createElement('div');document.body.append(host);root=createRoot(host);
 client=new QueryClient({defaultOptions:{queries:{retry:false,gcTime:0,refetchOnWindowFocus:false}}});
});
afterEach(async()=>{await act(async()=>root.unmount());client.clear();host.remove();vi.unstubAllGlobals();});
async function flush(action?:()=>void){await act(async()=>{action?.();await new Promise(resolve=>setTimeout(resolve,15));});}
async function fill(value:string,label='输入内容'){const input=host.querySelector(`textarea[aria-label="${label}"]`) as HTMLTextAreaElement;await flush(()=>{Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(input,value);input.dispatchEvent(new Event('input',{bubbles:true}));});return input;}
function button(label:string){const found=[...host.querySelectorAll('button')].find(node=>node.getAttribute('aria-label')===label||node.textContent===label);if(!found)throw new Error('Missing button: '+label);return found;}
function ModelHarness(){const [runs,setRuns]=useState<RunView[]>([]);return createElement(Workbench,{route:'chat',visible:true,isAdmin:false,sidebarOpen:true,onOpenSidebar:()=>{},environment:'',role:'成员',mockEnabled:false,deployments:[deployment],providers,credentials,runs,upsert:incoming=>setRuns(current=>[...current.filter(item=>!incoming.some(next=>next.id===item.id)),...incoming]),reconnecting:[],notify:()=>{},onConfigure:()=>{}});}
function modelRun(input:Record<string,any>):RunView{return {id:'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee',side:'A',status:'succeeded',conversationId:sessionId,turnId:'turn',branchId:null,snapshot:{...input,operation:'chat',deploymentId:modelId,capabilities:deployment.config.capabilities,parameters:{}},attemptId:'attempt',text:'受控响应',result:null,error:null,usage:null,createdAt:'2026-11-07T00:00:00Z'} as RunView;}
async function mount(node:React.ReactNode){await flush(()=>root.render(createElement(QueryClientProvider,{client},node)));await flush();}

describe('model submission feedback before admission',()=>{
 it('快捷问题直接发送一次，保留原草稿和提交期间的新编辑',async()=>{
  const answer=deferred<Response>();
  const fetch=vi.fn(async(url:RequestInfo|URL,init?:RequestInit)=>{
   if(url==='/api/asset-sessions')return json({id:sessionId});
   if(url==='/api/runs')return answer.promise;
   throw new Error('Unexpected controlled request '+url);
  });
  vi.stubGlobal('fetch',fetch);
  await mount(createElement(ModelHarness));
  const input=await fill('保留这条草稿');
  const prompt='写一条统计近 7 天活跃用户的 SQL';
  const shortcut=button(prompt);
  await flush(()=>{shortcut.click();shortcut.click();});
  expect(input.value).toBe('保留这条草稿');
  expect(host.querySelector('.user-message')?.textContent).toBe(prompt);
  const requests=fetch.mock.calls.filter(([url])=>url==='/api/runs');
  expect(requests).toHaveLength(1);
  const submitted=JSON.parse(String(requests[0][1]?.body));
  expect(submitted).toMatchObject({mode:'conversation',operation:'chat',input:prompt,attachments:[]});
  await fill('继续编辑');
  await flush(()=>answer.resolve(json([modelRun(submitted)])));
  expect(input.value).toBe('继续编辑');
 });
 it('shows the message before asset/session and Run responses, locks a same-frame double click, then replaces it without clearing the next draft',async()=>{
  const asset=deferred<Response>(),run=deferred<Response>();let sent:Record<string,any>={};
  const fetch=vi.fn((url:RequestInfo|URL,init?:RequestInit)=>{if(String(url)==='/api/asset-sessions')return asset.promise;if(String(url)==='/api/runs'){sent=JSON.parse(init!.body as string);return run.promise;}throw new Error('Unexpected controlled request '+url);});vi.stubGlobal('fetch',fetch);
  await mount(createElement(ModelHarness));await fill('第一条消息');await flush(()=>{button('发送').click();button('发送').click();});
  expect(host.querySelector('.user-message')?.textContent).toBe('第一条消息');
  expect(host.querySelector('.pending-user-turn .sr-only [role="status"]')?.textContent).toContain('正在准备请求');
  expect(fetch).toHaveBeenCalledTimes(1);
  await flush(()=>asset.resolve(json({id:sessionId})));
  expect(host.querySelector('.user-message')?.textContent).toBe('第一条消息');
  expect(host.querySelector('.pending-user-turn .sr-only [role="status"]')?.textContent).toContain('正在发送');
  expect(fetch.mock.calls.filter(([url])=>String(url)==='/api/runs')).toHaveLength(1);
  expect(sent.parameterBase).toBe('provider-default');
  expect(sent.variants[0]).toMatchObject({parameters:{},parameterSettings:{}});
  const input=await fill('下一条未发送内容');await flush(()=>run.resolve(json([modelRun(sent)])));await flush();
  expect(input.value).toBe('下一条未发送内容');expect(host.querySelectorAll('.user-message')).toHaveLength(1);expect(host.querySelectorAll('[data-client-message-id]')).toHaveLength(0);
 });
 it('keeps an unknown submission visible and refuses a second POST with a new key',async()=>{
  const fetch=vi.fn(async(url:RequestInfo|URL)=>{if(String(url)==='/api/asset-sessions')return json({id:sessionId});if(String(url)==='/api/runs')throw new TypeError('network failed');throw new Error('Unexpected controlled request');});vi.stubGlobal('fetch',fetch);
  await mount(createElement(ModelHarness));await fill('不可自动重放');await flush(()=>button('发送').click());await flush();
  expect(host.querySelector('.chat-send-failure')).toBeNull();
  expect(host.querySelector('.chat-stage > .form-error')).toBeNull();
  expect(host.querySelector('.user-message .submission-notice')?.getAttribute('data-state')).toBe('unknown');await fill('下一条');expect(button('发送').disabled).toBe(true);await flush(()=>button('发送').click());expect(fetch.mock.calls.filter(([url])=>String(url)==='/api/runs')).toHaveLength(1);
 });
 it('只在对话区居中显示一次失败，重试发送原始内容且保留新草稿',async()=>{
  const run=deferred<Response>(), retry=deferred<Response>();
  const requests:Record<string,any>[]=[];
  vi.stubGlobal('fetch',async(url:RequestInfo|URL,init?:RequestInit)=>{
    if(String(url)==='/api/asset-sessions')return json({id:sessionId});
    requests.push(JSON.parse(String(init?.body)));
    return requests.length===1?run.promise:retry.promise;
  });
  await mount(createElement(ModelHarness));
  await fill('被拒绝的输入');
  await flush(()=>button('发送').click());
  const input=await fill('保留我的新草稿');
  await flush(()=>run.resolve(json({code:'INVALID_PARAMETERS',message:'参数无效'},400)));
  expect(input.value).toBe('保留我的新草稿');
  expect(host.querySelector('.chat-stage > .chat-send-failure [role="alert"]')?.textContent).toBe('发送失败');
  expect(host.querySelector('.user-message')?.textContent).toBe('被拒绝的输入');
  expect(host.querySelector('.chat-stage > .form-error')).toBeNull();
  expect(host.textContent).not.toContain('参数无效');
  const action=button('重试');
  await flush(()=>{action.click();action.click();});
  expect(requests).toHaveLength(2);
  expect(requests[1]).toEqual(requests[0]);
  expect(host.querySelectorAll('.user-message')).toHaveLength(1);
  await flush(()=>retry.resolve(json([modelRun(requests[1])])));
  expect(host.querySelector('.chat-send-failure')).toBeNull();
  expect(host.querySelector('.pending-user-turn')).toBeNull();
  expect(host.querySelectorAll('.user-message')).toHaveLength(1);
  expect(input.value).toBe('保留我的新草稿');
  expect(button('发送').disabled).toBe(false);
 });
 it('双模型创建会话失败共享重试入口，恢复原稿，重新发送时清除失败状态',async()=>{
  const requests:Record<string,any>[]=[];
  let sessions=0;
  vi.stubGlobal('fetch',async(url:RequestInfo|URL,init?:RequestInit)=>{
    if(String(url)==='/api/asset-sessions')return ++sessions===1?json({},503):json({id:sessionId});
    requests.push(JSON.parse(String(init?.body)));
    return json([modelRun(requests[0])]);
  });
  await mount(createElement(ModelHarness));
  await flush(()=>button('双模型').click());
  const input=await fill('共同输入');
  await flush(()=>button('发送').click());
  expect(input.value).toBe('共同输入');
  expect(host.querySelectorAll('.chat-send-failure button')).toHaveLength(1);
  expect(host.querySelectorAll('.user-message .submission-notice, .chat-stage > .form-error')).toHaveLength(0);
  expect(host.textContent).not.toContain('服务暂时不可用');
  await flush(()=>button('重试').click());
  expect(sessions).toBe(2);
  expect(requests).toHaveLength(1);
  expect(requests[0].variants).toHaveLength(2);
  expect(input.value).toBe('');
  expect(host.querySelector('.chat-send-failure')).toBeNull();
 });
 it('修改草稿后主动发送使用新内容，旧失败不会留在消息列表',async()=>{
  const requests:Record<string,any>[]=[];
  vi.stubGlobal('fetch',async(url:RequestInfo|URL,init?:RequestInit)=>{
    if(String(url)==='/api/asset-sessions')return json({id:sessionId});
    requests.push(JSON.parse(String(init?.body)));
    return requests.length===1?json({},400):json([modelRun(requests[1])]);
  });
  await mount(createElement(ModelHarness));
  await fill('第一版');
  await flush(()=>button('发送').click());
  await fill('更正后');
  await flush(()=>button('发送').click());
  expect(requests[1].input).toBe('更正后');
  expect(requests[1].idempotencyKey).not.toBe(requests[0].idempotencyKey);
  expect(host.querySelector('.chat-send-failure')).toBeNull();
  expect(host.querySelectorAll('.user-message')).toHaveLength(1);
  expect(host.querySelector('.user-message')?.textContent).toBe('更正后');
 });
 it('shows one pending turn per visible model branch without duplicating submission',async()=>{
  const asset=deferred<Response>();const fetch=vi.fn(()=>asset.promise);vi.stubGlobal('fetch',fetch);await mount(createElement(ModelHarness));await flush(()=>button('双模型').click());await fill('共同输入');await flush(()=>button('发送').click());
  expect([...host.querySelectorAll('.user-message')].map(node=>node.textContent)).toEqual(['共同输入','共同输入']);
  expect(fetch).toHaveBeenCalledTimes(1);
 });
 it('keeps identical text from separate turns while replacing the new pending bubble exactly once',async()=>{
  const next=deferred<Response>();
  const submissions:Record<string,any>[]=[];
  vi.stubGlobal('fetch',async(url:RequestInfo|URL,init?:RequestInit)=>{
    if(String(url)==='/api/asset-sessions')return json({id:sessionId});
    if(String(url)!=='/api/runs')throw new Error('Unexpected controlled request');
    submissions.push(JSON.parse(String(init?.body)));
    return submissions.length===1?json([modelRun(submissions[0])]):next.promise;
  });
  await mount(createElement(ModelHarness));
  expect(host.querySelector('.floating-composer [aria-label="添加附件"]')).toBeTruthy();
  expect(host.querySelector('.floating-composer [aria-label="选择提示词"]')).toBeNull();
  const messages=()=>[...host.querySelectorAll('.user-message')].map(node=>node.textContent);
  await fill('你好');await flush(()=>button('发送').click());
  expect(messages()).toEqual(['你好']);
  expect(host.querySelector('.floating-composer [aria-label="选择提示词"]')).toBeNull();
  await fill('你好');await flush(()=>button('发送').click());
  expect(messages()).toEqual(['你好','你好']);
  expect(host.querySelectorAll('.pending-user-turn')).toHaveLength(1);
  expect(submissions).toHaveLength(2);
  expect(submissions[1].idempotencyKey).not.toBe(submissions[0].idempotencyKey);
  await flush(()=>next.resolve(json([{...modelRun(submissions[1]),id:'run-2',turnId:'turn-2'}])));
  expect(messages()).toEqual(['你好','你好']);
  expect(host.querySelector('.pending-user-turn')).toBeNull();
  expect(host.querySelector('.submission-notice')).toBeNull();
 });
});

function AgentHarness(){const debug=useAgentDebug(appId,1,null);const [draft,setDraft]=useState('');return createElement(AgentConversationWorkspace,{state:debug.loading?'loading':debug.messages.length?'ready':'empty',messages:debug.messages,run:debug.run,sessionId:debug.sessionId??'',mode:'web',draft,submitting:debug.submitting,disabled:debug.sessionBusy||debug.submissionUnknown,onModeChange:()=>{},onDraftChange:setDraft,onSend:()=>{const sent=draft;void debug.send(sent).then(accepted=>{if(accepted)setDraft(current=>clearSubmittedDraft(current,sent));});},onRefresh:debug.refresh,onCancel:()=>void debug.cancel(),onReconcile:debug.submissionUnknown?()=>void debug.reconcileSubmission():undefined,error:debug.error});}
const agentRun:AgentRunView={id:'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee',sessionId,applicationVersionId:versionId,status:'succeeded',input:'Agent 输入',result:{text:'受控结果'},errorCode:null,safeMessage:null,lastSequence:'12',startSequence:'11',createdAt:'2026-11-07T00:00:00Z',engine:'controlled-direct-run'};
function agentFixture(){const compile=deferred<Response>(),submit=deferred<Response>();let items:AgentRunView[]=[];const fetch=vi.fn((url:RequestInfo|URL,init?:RequestInit)=>{const path=String(url);if(path.endsWith('/compile'))return compile.promise;if(path==='/api/agent-runs'&&init?.method==='POST')return submit.promise;if(path.includes('/events'))return Promise.resolve(json({items:[],nextCursor:null,run:items[0]??agentRun}));if(path.startsWith('/api/agent-runs/'))return Promise.resolve(json({run:items[0]??agentRun}));if(path.endsWith('/runs')||path.endsWith('/runs?sessionId='+sessionId))return Promise.resolve(json({items}));throw new Error('Unexpected controlled request '+path);});vi.stubGlobal('fetch',fetch);return {compile,submit,fetch,setRuns:(next:AgentRunView[])=>{items=next;}};}
function submittedAgentKey(f:ReturnType<typeof agentFixture>){const call=f.fetch.mock.calls.find(([url,init])=>String(url)==='/api/agent-runs'&&init?.method==='POST');return new Headers(call?.[1]?.headers).get('Idempotency-Key')!;}
async function mountAgent(){history.replaceState(null,'','/agents/debug?'+new URLSearchParams({application:appId,session:'new'}));await mount(createElement(AgentHarness));}
describe('Agent feedback and safe reconciliation',()=>{
 const scopedPath='/api/agent-applications/'+appId+'/runs?sessionId='+sessionId;
 const inputEvent={inputEventSeq:'9007199254740993',inputEventId:'input-a'};
 const admitted={...agentRun,...inputEvent,engine:'agentscope-service-java-2.0.5'};
 const previous={...admitted,id:'earlier',inputEventSeq:'2',hasActions:false,createdAt:'2026-11-06T00:00:00Z'};
 let debug:ReturnType<typeof useAgentDebug>;
 let files:ReturnType<typeof useSessionFiles>;
 function ScopedConversation({inspectEvents=false,uploads=false}:{inspectEvents?:boolean;uploads?:boolean}) {
  debug=useAgentDebug(appId,1,null,{scopedSessions:true,inspectEvents});
  files=useSessionFiles(uploads?'current-session':null);
  return null;
 }
 function openSession(){
  history.replaceState(null,'','/agents/debug?'+new URLSearchParams({application:appId,session:sessionId}));
 }
 it.each(['ok','other app','wrong origin','missing run'])('loads only the verified session for a run-only debug link (%s)',async(reason)=>{
  history.replaceState(null,'','/agents/debug?'+new URLSearchParams({application:appId,run:admitted.id}));
  const locator='/api/agent-runs/'+admitted.id;
  const fetch=vi.fn(async(url:RequestInfo|URL)=>{
   if(url===locator)return json({run:{...admitted,agentId:reason==='other app'?modelId:appId}});
   if(url===scopedPath){
    if(reason==='wrong origin')return json({code:'SESSION_NOT_FOUND'},404);
    return json({items:reason==='missing run'?[previous]:[previous,{...admitted,agentId:appId,hasActions:false}]});
   }
   throw new Error('Unexpected request '+url);
  });
  vi.stubGlobal('fetch',fetch);
  await mount(<ScopedConversation/>);
  expect(fetch.mock.calls.map(([url])=>url)).toEqual(reason==='other app'?[locator]:[locator,scopedPath]);
  if(reason==='ok'){
   expect(debug.sessionId).toBe(sessionId);
   expect(debug.run?.id).toBe(admitted.id);
   expect(debug.runs).toHaveLength(2);
  }else{
   expect(debug.loadError).toBeTruthy();
   expect(debug.run).toBeUndefined();
   expect(debug.messages).toEqual([]);
  }
 });
 it('keeps a confirmed ticket pending on a failed run lookup and clears only the sent attachment once reconciled',async()=>{
  openSession();
  let key='',statusReads=0,reads=0;
  const fetch=vi.fn(async(url:RequestInfo|URL,init?:RequestInit)=>{
   const path=String(url);
   if(path==='/api/agent-session-files')return json({enabled:true,scriptFiles:false});
   if(path.endsWith('/compile'))return json({versionId,sourceDraftRevision:1});
   if(path==='/api/agent-runs'){
    key=new Headers(init?.headers).get('Idempotency-Key')!;
    return json({state:'submitting',sessionId,requestKey:key,applicationVersionId:versionId,run:null},202);
   }
   if(path.startsWith('/api/agent-sessions/'+sessionId+'/submission?')){
    if(++statusReads===1)throw new TypeError('status response lost');
    return json({requestKey:key,sessionId,accepted:true,receipt:{...inputEvent,studio:{requestKey:key}}});
   }
   if(path===scopedPath){
    if(!key)return json({items:[previous]});
    if(++reads===1)return json({code:'RUN_LOOKUP_FAILED'},422);
    return json({items:[previous,{...admitted,hasActions:false}]});
   }
   throw new Error('Unexpected request '+path);
  });
  vi.stubGlobal('fetch',fetch);
  await mount(<ScopedConversation uploads/>);
  const file=Object.assign(new File(['abc'],'sample.txt'),{arrayBuffer:async()=>new Uint8Array([97,98,99]).buffer});
  await act(async()=>{await files.replace([file]);});
  expect(files.payload.attachments?.[0].name).toBe('sample.txt');
  await act(async()=>{await debug.send(admitted.input,files.payload,undefined,undefined,files.clearSubmitted);});
  expect(debug.submissionUnknown).toBe(true);
  await act(async()=>{expect(await debug.reconcileSubmission()).toBe(false);});
  expect(debug.submissionUnknown).toBe(true);
  expect(files.files).toHaveLength(1);
  await act(async()=>{expect(await debug.send('不得再次发送')).toBe(false);});
  await act(async()=>{expect(await debug.reconcileSubmission()).toBe(true);});
  await flush();
  expect(debug.submissionUnknown).toBe(false);
  expect(debug.run?.id).toBe(admitted.id);
  expect(files.payload.attachments).toBeUndefined();
  expect(fetch.mock.calls.filter(([url])=>url==='/api/agent-runs')).toHaveLength(1);
  expect(statusReads).toBe(2);
 });
 it.each([
  ['CHAT_PREPARATION_FAILED','会话准备失败'],
  ['MODEL_DEPLOYMENT_UNAVAILABLE','模型连接已失效'],
  ['MODEL_CREDENTIAL_UNAVAILABLE','模型凭据已失效'],
 ])('treats explicit ticket rejection %s as unsent and retires the old failure on retry',async(code,reason)=>{
  openSession();
  let key='',posts=0;
  vi.stubGlobal('fetch',vi.fn(async(url:RequestInfo|URL,init?:RequestInit)=>{
   const path=String(url);
   if(path.endsWith('/compile'))return json({versionId,sourceDraftRevision:1});
   if(path===scopedPath)return json({items:posts<2?[previous]:[previous,{...admitted,hasActions:false}]});
   if(path==='/api/agent-runs'){
    posts++;
    key=new Headers(init?.headers).get('Idempotency-Key')!;
    return json({state:'submitting',sessionId,requestKey:key,applicationVersionId:versionId,run:null},202);
   }
   if(path.startsWith('/api/agent-sessions/'+sessionId+'/submission?'))return json(posts===1
    ? {state:'rejected',sessionId,requestKey:key,code}
    : {sessionId,requestKey:key,accepted:true,receipt:{...inputEvent,studio:{requestKey:key}}});
   throw new Error('Unexpected request '+path);
  }));
  await mount(<ScopedConversation/>);
  await act(async()=>{expect(await debug.send('第一次')).toBe(false);});
  expect(debug.submissionUnknown).toBe(false);
  expect(debug.error).toContain(reason);
  expect(debug.error).not.toContain(code);
  expect(posts).toBe(1);
  expect(debug.messages.at(-1)?.deliveryState).toBe('failed');
  await act(async()=>{expect(await debug.send(admitted.input)).toBe(true);});
  await flush();
  expect(debug.messages.some(m=>m.deliveryState==='failed')).toBe(false);
  expect(debug.messages.at(-1)?.content).toBe('受控结果');
  expect(posts).toBe(2);
 });
 it('loads a completed plain turn’s events on opening the inspector without fetching a second detail',async()=>{
  openSession();
  let eventReads=0;
  const fetch=vi.fn(async(url:RequestInfo|URL)=>{
   const path=String(url);
   if(path===scopedPath)return json({items:[previous]});
   if(path.includes('/events?')){
    eventReads++;
    return json({run:previous,items:[{runId:previous.id,eventSequence:'1',eventType:'run.started',payload:{}}],nextCursor:'12'});
   }
   throw new Error('Unexpected request '+path);
  });
  vi.stubGlobal('fetch',fetch);
  await mount(<ScopedConversation/>);
  expect(eventReads).toBe(0);
  expect(debug.messages.at(-1)?.content).toBe('受控结果');
  await mount(<ScopedConversation inspectEvents/>);
  expect(eventReads).toBe(1);
  expect(debug.events).toHaveLength(1);
  expect(fetch.mock.calls.some(([url])=>String(url).includes('/agent-runs/earlier?'))).toBe(false);
 });
 it('keeps the visible native prefix through a transient miss at the same cursor but drops it on a tool event',async()=>{
  openSession();
  const running={...admitted,status:'running' as const,result:null};
  const preview={runId:running.id,replyId:'reply',eventId:'preview',text:'第一段'};
  const pages=[
   {run:running,items:[],nextCursor:'12',replyPreview:preview},
   {run:running,items:[],nextCursor:'12'},
   {run:running,items:[],nextCursor:'12',replyPreview:{...preview,text:'第一段，第二段'}},
   {run:{...running,lastSequence:'13'},items:[{runId:running.id,eventSequence:'13',eventType:'tool.call',payload:{toolName:'lookup'}}],nextCursor:'13'},
  ];
  vi.stubGlobal('fetch',vi.fn(async(url:RequestInfo|URL)=>{
   if(String(url)===scopedPath)return json({items:[running]});
   if(String(url).includes('/events?'))return json(pages.shift());
   throw new Error('Unexpected request '+url);
  }));
  await mount(<ScopedConversation/>);await flush();
  const refreshEvents=()=>act(async()=>{await client.refetchQueries({queryKey:['agent-events',running.id]});});
  expect(debug.messages.at(-1)?.content).toBe('第一段');
  await refreshEvents();
  expect(debug.messages.at(-1)?.content).toBe('第一段');
  await refreshEvents();
  expect(debug.messages.at(-1)?.content).toBe('第一段，第二段');
  await refreshEvents();
  expect(debug.messages.at(-1)?.role).toBe('user');
 });
 it('replaces minimal previews, respects revoked visibility, and starts at zero after a cursor mismatch',async()=>{
  openSession();
  const running={...admitted,status:'running' as const,result:null};
  const preview={runId:running.id,replyId:'reply',eventId:'preview',text:'第一段'};
  const same={unchanged:true,sessionId,runId:running.id,items:[],nextCursor:'12'};
  const first={runId:running.id,eventSequence:'1',eventType:'run.started',payload:{}};
  const pages=[
   {run:running,items:[first],nextCursor:'12',replyPreview:preview},
   {...same,replyPreview:{...preview,text:'第一段，第二段'}},
   same,
   {run:running,items:[],nextCursor:'12',replyAllowed:false,replyPreview:preview},
   {...same,nextCursor:'99'},
   {run:{...admitted,lastSequence:'13'},items:[first],nextCursor:'13'},
  ];
  const requests:(string|null)[][]=[];
  vi.stubGlobal('fetch',vi.fn(async(url:RequestInfo|URL,init?:RequestInit)=>{
   if(String(url)===scopedPath)return json({items:[running]});
   if(String(url).includes('/events?')){
    requests.push([new URL(String(url),location.origin).searchParams.get('after'),new Headers(init?.headers).get('Prefer')]);
    return json(pages.shift());
   }
   throw new Error('Unexpected request '+url);
  }));
  await mount(<ScopedConversation/>);await flush();
  const refresh=async()=>{
   await act(async()=>{await client.refetchQueries({queryKey:['agent-events',running.id]});});
   await flush();
  };
  expect(debug.messages.at(-1)?.content).toBe('第一段');
  await refresh();
  expect(debug.messages.at(-1)?.content).toBe('第一段，第二段');
  expect(debug.events).toEqual([first]);
  await refresh();
  expect(debug.messages.at(-1)?.content).toBe('第一段，第二段');
  await refresh();
  expect(debug.messages.at(-1)?.role).toBe('user');
  await refresh();
  expect(debug.eventsError).toBeInstanceOf(Error);
  await refresh();
  expect(debug.eventsError).toBeNull();
  expect(debug.messages.at(-1)?.content).toBe('受控结果');
  expect(debug.events).toEqual([first]);
  expect(requests).toEqual([['0',null],...Array(4).fill(['12','return=minimal']),['0',null]]);
 });
 async function startAccepted(){
  const f=agentFixture();f.compile.resolve(json({versionId,version:1,sourceDraftRevision:1}));
  await mountAgent();await fill('Agent 输入','给 Agent 发送消息');await flush(()=>button('发送消息').click());
  return {f,receipt:{...inputEvent,studio:{requestKey:submittedAgentKey(f)}}};
 }
 it('accepts a Run in the POST only when persisted receipt and submitted version agree',async()=>{
  const {f,receipt}=await startAccepted();
  f.setRuns([admitted]);await flush(()=>f.submit.resolve(json({accepted:true,sessionId,receipt,run:admitted})));await flush();
  expect(host.querySelector('.as-conversation')?.getAttribute('data-run-id')).toBe(admitted.id);
  expect(host.querySelectorAll('.as-message--user')).toHaveLength(1);
  expect(host.querySelector('.submission-notice')).toBeNull();
  expect(f.fetch.mock.calls.some(([url])=>url===scopedPath)).toBe(false);
 });
 it('follows the admitted input on one stream, preserving later typing without polling or another POST',async()=>{
  const streams:TestFeed[]=[];
  class TestFeed extends EventTarget{
   close=vi.fn();
   constructor(readonly url:string){super();streams.push(this);}
   send(run:AgentRunView){this.dispatchEvent(new MessageEvent('agent.turn',{data:JSON.stringify({run})}));}
  }
  vi.stubGlobal('EventSource',TestFeed);
  const {f,receipt}=await startAccepted();
  f.setRuns([{...admitted,id:'unrelated',inputEventSeq:'9007199254740992',result:{text:'其他客户端'}}]);
  await flush(()=>f.submit.resolve(json({accepted:true,sessionId,receipt:{...receipt,runId:admitted.id},run:null})));
  expect(host.querySelector('.as-message--user .submission-notice')).toBeNull();
  expect(host.querySelector('.as-message--assistant')?.textContent).toContain('正在思考');
  expect(host.textContent).not.toContain('其他客户端');
  expect(streams).toHaveLength(1);
  expect(streams[0].url).toBe('/api/agent-runs/'+admitted.id+'/stream?'+new URLSearchParams({sessionId,inputEventSeq:receipt.inputEventSeq,after:'0'}));
  const input=await fill('下一条草稿','给 Agent 发送消息');
  f.setRuns([admitted]);
  await flush(()=>streams[0].send(admitted));await flush();
  expect(streams[0].close).toHaveBeenCalled();
  expect(input.value).toBe('下一条草稿');
  expect(host.querySelector('.as-conversation')?.getAttribute('data-run-id')).toBe(admitted.id);
  expect(host.textContent).toContain('受控结果');
  expect(host.querySelector('.submission-notice')).toBeNull();
  expect(f.fetch.mock.calls.filter(([url])=>url===scopedPath)).toHaveLength(0);
  expect(f.fetch.mock.calls.filter(([url,init])=>url==='/api/agent-runs'&&init?.method==='POST')).toHaveLength(1);
 });
 it('reads once on ambiguous matches and allows exact manual reconciliation later',async()=>{
  const {f,receipt}=await startAccepted();
  f.setRuns([admitted,{...admitted,id:'duplicate'}]);
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']});
  try{
    await act(async()=>{f.submit.resolve(json({accepted:true,sessionId,receipt,run:null}));});
    await act(async()=>{await vi.advanceTimersByTimeAsync(20000);});
    expect(host.querySelector('.submission-notice')?.getAttribute('data-state')).toBe('unknown');
    expect(host.querySelector('.as-conversation')?.getAttribute('data-run-id')).toBeNull();
    expect(f.fetch.mock.calls.filter(([url])=>url===scopedPath)).toHaveLength(1);
    expect(f.fetch.mock.calls.some(([url])=>String(url).includes('checkStart='))).toBe(false);
  }finally{vi.useRealTimers();}
  f.setRuns([admitted]);
  await flush(()=>button('核对本次提交').click());await flush();
  expect(host.querySelector('.as-conversation')?.getAttribute('data-run-id')).toBe(admitted.id);
  expect(f.fetch.mock.calls.filter(([url])=>url===scopedPath)).toHaveLength(2);
  expect(f.fetch.mock.calls.filter(([url,init])=>url==='/api/agent-runs'&&init?.method==='POST')).toHaveLength(1);
 });
 it('checks a missing start once without polling and resolves an admitted failure with one standard alert',async()=>{
  const {f,receipt:original}=await startAccepted();
  const receipt={...original,inputEventId:'evt_'+'1'.repeat(32)};
  const requestKey=receipt.studio.requestKey;
  const checkPath='/api/agent-sessions/'+sessionId+'/submission?requestKey='+requestKey+'&checkStart=true';
  const fallback=f.fetch.getMockImplementation()!;
  f.fetch.mockImplementation((url,init)=>url===checkPath
   ? Promise.resolve(json({accepted:true,state:'failed_before_start',applicationVersionId:versionId,requestKey,sessionId,receipt,run:null}))
   : fallback(url,init));
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']});
  try{
   await act(async()=>{f.submit.resolve(json({accepted:true,sessionId,receipt,run:null}));});
   await act(async()=>{await vi.advanceTimersByTimeAsync(20000);});
   expect(f.fetch.mock.calls.filter(([url])=>url===scopedPath)).toHaveLength(1);
   expect(f.fetch.mock.calls.filter(([url])=>url===checkPath)).toHaveLength(1);
   expect(host.querySelectorAll('.form-error--service[role="alert"]')).toHaveLength(1);
   expect(host.textContent?.split(serviceUnavailable)).toHaveLength(2);
   expect(host.querySelector('.as-message--user')?.textContent).toBe('Agent 输入');
   expect(host.querySelector('.submission-notice, .as-message--assistant')).toBeNull();
   expect(host.textContent).not.toContain('核对本次提交');
  }finally{vi.useRealTimers();}
  await fill('新的问题','给 Agent 发送消息');
  expect(button('发送消息').disabled).toBe(false);
  expect(f.fetch.mock.calls.filter(([url,init])=>url==='/api/agent-runs'&&init?.method==='POST')).toHaveLength(1);
 });
 it('checks the original plaza ticket read-only and rejects incomplete, conflicting or cancelled evidence',async()=>{
  function Plaza({enabled=true}:{enabled?:boolean}){
   debug=useAgentDebug(appId,1,modelId,{enabled,scopedSessions:true,releaseId:'release'});
   return null;
  }
  let requestKey='',statusReads=0,checks=0;
  const receipt=()=>({...inputEvent,inputEventId:'evt_'+'2'.repeat(32),studio:{requestKey}});
  const failed=()=>({state:'failed_before_start',accepted:true,sessionId,applicationVersionId:versionId,requestKey,receipt:receipt(),run:null});
  let evidence:()=>Promise<Response>=async()=>json(failed());
  const fetch=vi.fn(async(url:RequestInfo|URL,init?:RequestInit)=>{
   if(url==='/api/agent-deployments/'+modelId+'/runs'){
    requestKey=new Headers(init?.headers).get('Idempotency-Key')!;
    return json({state:'submitting',sessionId,applicationVersionId:versionId,requestKey,run:null},202);
   }
   const path='/api/agent-sessions/'+sessionId+'/submission?requestKey='+requestKey+'&deploymentId='+modelId;
   if(url===path){
    if(++statusReads===1)throw new TypeError('admission response lost');
    return json({accepted:true,sessionId,requestKey,receipt:receipt(),run:null});
   }
   if(url===scopedPath+'&deploymentId='+modelId)return json({items:[]});
   if(url===path+'&checkStart=true'){checks++;return evidence();}
   throw new Error('Unexpected request '+url);
  });
  vi.stubGlobal('fetch',fetch);
  await mount(<Plaza/>);
  const confirmed=vi.fn();
  await act(async()=>{await debug.send('原消息',{},undefined,undefined,confirmed);});
  expect(debug.submissionUnknown).toBe(true);
  const variants=[
   {state:undefined},{accepted:false},{run:admitted},{run:undefined},{sessionId:modelId},
   {applicationVersionId:undefined},{applicationVersionId:modelId},{requestKey:'another'},
   {receipt:{...receipt(),studio:{requestKey:'another'}}},{receipt:{...receipt(),inputEventId:undefined}},
   {receipt:{...receipt(),inputEventId:'evt_'+'3'.repeat(32)}},{receipt:{...receipt(),inputEventSeq:'2'}},
  ];
  for(const patch of variants){
   evidence=async()=>json({...failed(),...patch});
   await act(async()=>{await debug.reconcileSubmission();});
   expect(debug.submissionUnknown).toBe(true);
   expect(debug.error).toBe('');
   expect(confirmed).not.toHaveBeenCalled();
  }
  expect(checks).toBe(variants.length);
  const stale=deferred<Response>();
  evidence=()=>stale.promise;
  await act(async()=>{void debug.reconcileSubmission();});
  const signal=fetch.mock.calls.at(-1)?.[1]?.signal;
  await mount(<Plaza enabled={false}/>);
  expect(signal?.aborted).toBe(true);
  await act(async()=>{stale.resolve(json(failed()));});
  await mount(<Plaza/>);
  expect(debug.submissionUnknown).toBe(true);
  expect(confirmed).not.toHaveBeenCalled();
  evidence=async()=>json(failed());
  await act(async()=>{await debug.reconcileSubmission();});
  expect(debug.submissionUnknown).toBe(false);
  expect(debug.error).toBe(serviceUnavailable);
  expect(debug.messages.at(-1)?.content).toBe('原消息');
  expect(confirmed).toHaveBeenCalledTimes(1);
  expect(statusReads).toBe(2);
  expect(fetch.mock.calls.filter(([,init])=>init?.method==='POST')).toHaveLength(1);
 });
 it('refuses a matching Run with a receipt issued for a different request',async()=>{
  const {f,receipt}=await startAccepted();f.setRuns([admitted]);
  await flush(()=>f.submit.resolve(json({accepted:true,sessionId,receipt:{...receipt,studio:{requestKey:'unrelated'}},run:admitted})));await flush();
  expect(host.querySelector('.submission-notice')?.getAttribute('data-state')).toBe('unknown');
  expect(host.querySelector('.as-conversation')?.getAttribute('data-run-id')).toBeNull();
  expect(f.fetch.mock.calls.some(([url])=>url===scopedPath)).toBe(false);
 });
 it('cross-client interleaving: a single later Run from client B cannot confirm client A submission',async()=>{
  const f=agentFixture();f.compile.resolve(json({versionId,version:1,sourceDraftRevision:1}));await mountAgent();await fill('Agent 输入','给 Agent 发送消息');await flush(()=>button('发送消息').click());
  await flush(()=>f.submit.resolve(json({run:null,accepted:true,sessionId,receipt:{studio:{requestKey:submittedAgentKey(f),beforeSequence:'10'}}})));await flush();
  // B uses the same session, version and even input. Its only Run starts after A's watermark.
  const other={...agentRun,id:'cccccccc-cccc-4ccc-8ccc-cccccccccccc',status:'succeeded' as const,result:{text:'客户端 B 的结果'},engine:'agentscope-service-java-2.0.4'};
  f.setRuns([other]);
  await act(async()=>{await client.invalidateQueries({queryKey:['agent-runs',appId]});});
  await flush();
  expect(client.getQueryData(['agent-runs',appId])).toEqual([other]);
  expect(host.querySelector('.submission-notice')).not.toBeNull();expect(host.textContent).not.toContain(submittedAgentKey(f));expect(host.querySelectorAll('.submission-notice')).toHaveLength(1);expect(host.querySelector('.as-conversation')?.getAttribute('data-run-id')).toBeNull();expect(host.textContent).not.toContain('客户端 B 的结果');expect(host.querySelector('[aria-label="请求取消运行"]')).toBeNull();
  await flush(()=>button('核对本次提交').click());await flush();expect(host.querySelector('.submission-notice')).not.toBeNull();expect(f.fetch.mock.calls.filter(([url,init])=>String(url)==='/api/agent-runs'&&init?.method==='POST')).toHaveLength(1);
 });
 it('cross-client interleaving: an accepted response with a server-projected candidate still cannot prove ownership',async()=>{
  const f=agentFixture();f.compile.resolve(json({versionId,version:1,sourceDraftRevision:1}));await mountAgent();await fill('Agent 输入','给 Agent 发送消息');await flush(()=>button('发送消息').click());
  const other={...agentRun,id:'cccccccc-cccc-4ccc-8ccc-cccccccccccc',status:'running' as const,result:null,engine:'agentscope-service-java-2.0.4'};f.setRuns([other]);
  await flush(()=>f.submit.resolve(json({run:other,accepted:true,sessionId,receipt:{studio:{requestKey:submittedAgentKey(f),beforeSequence:'10'}}})));await flush();
  expect(host.querySelector('.submission-notice')).not.toBeNull();expect(host.textContent).not.toContain(submittedAgentKey(f));expect(host.querySelectorAll('.submission-notice')).toHaveLength(1);expect(host.querySelector('.as-conversation')?.getAttribute('data-run-id')).toBeNull();expect(host.querySelector('[aria-label="请求取消运行"]')).toBeNull();expect(f.fetch.mock.calls.filter(([url,init])=>String(url)==='/api/agent-runs'&&init?.method==='POST')).toHaveLength(1);
 });
 it('does not fetch or open a stream for an inactive Agent workspace, including a cached active Run',async()=>{
  const fetch=vi.fn(),stream=vi.fn();vi.stubGlobal('fetch',fetch);vi.stubGlobal('EventSource',stream);const active={...agentRun,status:'running' as const,engine:undefined};client.setQueryData(['agent-runs',appId],[active]);client.setQueryData(['agent-run',active.id],active);history.replaceState(null,'','/agents/preview?'+new URLSearchParams({application:appId,session:sessionId,run:active.id}));
  function Inactive(){useAgentDebug(appId,1,null,{enabled:false});return null;}await mount(createElement(Inactive));expect(fetch).not.toHaveBeenCalled();expect(stream).not.toHaveBeenCalled();
 });
 it('keeps multiple session candidates separate from the pending submission',async()=>{
  const f=agentFixture();f.compile.resolve(json({versionId,version:1,sourceDraftRevision:1}));await mountAgent();await fill('Agent 输入','给 Agent 发送消息');await flush(()=>button('发送消息').click());await flush(()=>f.submit.resolve(json({run:null,accepted:true,sessionId,receipt:{studio:{beforeSequence:'10'}}})));f.setRuns([agentRun,{...agentRun,id:'other',startSequence:'20'}]);await flush(()=>button('核对本次提交').click());await flush();expect(host.querySelector('.submission-notice')).not.toBeNull();expect(host.querySelector('.as-conversation')?.getAttribute('data-run-id')).toBeNull();
 });
 it('renders input while compile is unresolved, then replaces it with the authoritative direct Run and preserves new typing',async()=>{
  const f=agentFixture();await mountAgent();await fill('Agent 输入','给 Agent 发送消息');await flush(()=>button('发送消息').click());
  expect(host.querySelector('.as-message--user')?.textContent).toBe('Agent 输入');
  expect(host.querySelector('.as-message--assistant')?.textContent).toContain('正在思考');
  expect(f.fetch.mock.calls.filter(([url])=>String(url)==='/api/agent-runs')).toHaveLength(0);
  await flush(()=>f.compile.resolve(json({versionId,version:1,sourceDraftRevision:1})));const input=await fill('新的 Agent 草稿','给 Agent 发送消息');f.setRuns([agentRun]);await flush(()=>f.submit.resolve(json({run:agentRun})));await flush();
  expect(input.value).toBe('新的 Agent 草稿');expect(host.querySelectorAll('.as-message--user')).toHaveLength(1);expect(host.querySelector('.submission-notice')).toBeNull();
 });
 it('keeps an accepted input unconfirmed when no authoritative Run mapping is available',async()=>{
  const f=agentFixture();f.compile.resolve(json({versionId,version:1,sourceDraftRevision:1}));await mountAgent();await fill('Agent 输入','给 Agent 发送消息');await flush(()=>button('发送消息').click());await flush(()=>f.submit.resolve(json({run:null,accepted:true,sessionId,receipt:{studio:{beforeSequence:'10'}}})));await flush();
  expect(host.querySelectorAll('.as-message--user')).toHaveLength(1);expect(host.textContent).toContain('请求已接收');expect(host.querySelector('.submission-notice')?.getAttribute('data-state')).toBe('unknown');expect(button('发送消息').disabled).toBe(true);
 });
 it('reconciliation reads only and never repeats an unknown POST',async()=>{
  const f=agentFixture();f.compile.resolve(json({versionId,version:1,sourceDraftRevision:1}));await mountAgent();await fill('Agent 输入','给 Agent 发送消息');await flush(()=>button('发送消息').click());await flush(()=>f.submit.reject(new TypeError('response lost')));await flush();expect(host.textContent).toContain('提交结果未知');await flush(()=>button('核对本次提交').click());await flush();expect(f.fetch.mock.calls.filter(([url,init])=>String(url)==='/api/agent-runs'&&init?.method==='POST')).toHaveLength(1);expect(host.textContent).toContain('尚无法确认原提交');
 });
 it('blocks duplicate sends within one event turn and reuses the immutable compiled version for this revision',async()=>{
  const f=agentFixture();f.compile.resolve(json({versionId,version:1,sourceDraftRevision:1}));await mountAgent();await fill('Agent 输入','给 Agent 发送消息');await flush(()=>{button('发送消息').click();button('发送消息').click();});f.setRuns([agentRun]);await flush(()=>f.submit.resolve(json({run:agentRun})));await flush();await fill('第二轮','给 Agent 发送消息');await flush(()=>button('发送消息').click());await flush();expect(f.fetch.mock.calls.filter(([url])=>String(url).endsWith('/compile'))).toHaveLength(1);expect(f.fetch.mock.calls.filter(([url,init])=>String(url)==='/api/agent-runs'&&init?.method==='POST')).toHaveLength(2);
 });
});

it('个人调试提交结果未知时，广场能开启独立会话，返回调试仍可核对且不会重发',async()=>{
 const fetch=vi.fn(async (url:RequestInfo|URL)=>{
  if(String(url).endsWith('/compile')) return json({versionId,version:1,sourceDraftRevision:1});
  if(String(url)==='/api/agent-runs') throw new TypeError('response lost');
  throw new Error('新会话不应请求历史记录');
 });
 vi.stubGlobal('fetch',fetch);
 function Entry({published}:{published:boolean}) {
  const debug=useAgentDebug(appId,1,published?'live':null,{scopedSessions:true});
  return <div>
   <button disabled={debug.submissionUnknown} onClick={()=>void debug.send('仅调试发送')}>提交</button>
   <button onClick={debug.newSession}>新会话</button>
   {debug.messages.map(item=><span key={item.id}>{item.content}</span>)}
  </div>;
 }
 await mount(<Entry published={false}/>);
 await flush(()=>button('提交').click());
 expect(button('提交').disabled).toBe(true);
 await mount(<Entry published/>);
 expect(button('提交').disabled).toBe(false);
 expect(host.textContent).not.toContain('仅调试发送');
 await flush(()=>button('新会话').click());
 await mount(<Entry published={false}/>);
 expect(button('提交').disabled).toBe(true);
 expect(host.textContent).toContain('仅调试发送');
 expect(fetch.mock.calls.map(([url])=>String(url))).toEqual(['/api/agent-applications/'+appId+'/compile','/api/agent-runs']);
});
