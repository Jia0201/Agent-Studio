// @vitest-environment jsdom
// Controlled DOM/API fixtures: these are interaction tests, not browser or backend acceptance.
import {act,createElement} from 'react';
import {createRoot,type Root} from 'react-dom/client';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {afterEach,beforeEach,describe,expect,it,vi} from 'vitest';
import type {McpWorkspaceConfiguration,McpWorkspaceDetail,McpWorkspaceTestReceipt} from '@agent-studio/contracts/mcp/workspace';
import {McpPage} from '@/features/resources/McpPage';
import {SkillsPage} from '@/features/resources/SkillsPage';
import {textFile} from '@/features/resources/lib/skillFiles';
import type {SkillWorkspaceDetail} from '@agent-studio/contracts/skill-workspace';
vi.mock('@/features/resources/CodeEditor',async()=>{const React=await import('react');return {CodeEditor:({path,value,onChange}:{path:string;value:string;onChange:(value:string)=>void})=>React.createElement('textarea',{'aria-label':`编辑 ${path}`,value,onChange:(e:React.ChangeEvent<HTMLTextAreaElement>)=>onChange(e.target.value)})};});
const id='11111111-1111-4111-8111-111111111111';
const digest='a'.repeat(64),capabilities={create:true,edit:true,discover:true,test:true,publish:true,saveExample:true,generateOutput:true,applyOutput:true},limits={maxTools:32,maxMappings:64,maxArgumentsBytes:65536,maxExampleBytes:65536};
const configuration:McpWorkspaceConfiguration={name:'订单服务',sourceType:'remote_mcp',connection:{url:'https://fixture.example.test/mcp',transport:'streamable-http'},tools:[{name:'lookup',enabled:true}]};
function data(config=configuration):McpWorkspaceDetail{return {workspace:{id,name:config.name,sourceType:config.sourceType,status:'draft',toolsEnabled:1,publishedVersion:null,updatedAt:'2026-11-01T00:00:00Z',connection:{status:'connected',configurationDigest:digest,outdated:false}},draft:{revision:'2',configuration:config,configurationDigest:digest},catalog:{hash:'catalog',configurationDigest:digest,tools:[{name:'lookup',inputSchema:{type:'object',properties:{orderId:{type:'string'}},required:['orderId']}}]},publication:null,capabilities,limits};}
let root:Root,client:QueryClient,host:HTMLDivElement;
beforeEach(()=>{vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);window.localStorage.clear();window.history.replaceState(null,'','/mcp?resource='+id);host=document.createElement('div');document.body.append(host);root=createRoot(host);client=new QueryClient({defaultOptions:{queries:{retry:false,gcTime:0}}});});
afterEach(async()=>{await act(async()=>root.unmount());client.clear();host.remove();vi.unstubAllGlobals();});
async function flush(action?:()=>void){await act(async()=>{action?.();await new Promise(resolve=>setTimeout(resolve,20));});}
function button(text:string){const result=[...host.querySelectorAll('button')].find(node=>node.textContent?.trim()===text);if(!result)throw new Error(`button missing: ${text}`);return result;}
async function fill(label:string,text:string){const input=host.querySelector(`input[aria-label="${label}"]`) as HTMLInputElement;if(!input)throw new Error('input missing '+label);await flush(()=>{Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(input,text);input.dispatchEvent(new Event('input',{bubbles:true}));});return input;}
function apiFixture(testResponse:(input:RequestInfo|URL,init?:RequestInit)=>Promise<Response>,saved=configuration){
 return vi.fn(async(input:RequestInfo|URL,init?:RequestInit)=>{const url=new URL(String(input),'http://studio.test');if(url.pathname.endsWith('/test-calls')&&init?.method==='POST')return testResponse(input,init);if(url.pathname.endsWith('/test-calls')&&url.searchParams.has('requestKey'))return testResponse(input,init);if(url.pathname.endsWith('/test-calls/actual-operation'))return testResponse(input,init);let value:unknown;if(url.pathname==='/api/studio/mcp-credentials')value={items:[],limit:100,truncated:false};else if(url.pathname==='/api/studio/mcp-workspaces'&&init?.method==='POST')value=data(JSON.parse(init.body as string));else if(url.pathname==='/api/studio/mcp-workspaces')value={items:[],page:1,pageSize:12,total:0,capabilities,limits};else if(url.pathname.endsWith('/test-calls'))value={items:[],nextCursor:'0'};else value=data(saved);return new Response(JSON.stringify(value),{headers:{'Content-Type':'application/json'}});});
}
async function mount(){await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(McpPage))));await flush();}
describe('MCP management interaction state using controlled DOM fixtures',()=>{
 it('saving a newly created draft retains the workspace and focused field, without opening Debug or publishing',async()=>{window.history.replaceState(null,'','/mcp?resource=new');const saved={name:'我的 MCP',sourceType:'remote_mcp',tools:[]} satisfies McpWorkspaceConfiguration;const fetch=apiFixture(async()=>new Response('{}'),saved);vi.stubGlobal('fetch',fetch);await mount();const input=await fill('MCP 名称','我的 MCP');input.focus();await flush(()=>button('保存草稿').click());await flush();expect(location.search).toContain('resource='+id);expect(host.querySelector('input[aria-label="MCP 名称"]')).toBe(input);expect(document.activeElement).toBe(input);expect(host.textContent).toContain('草稿已保存');expect(fetch.mock.calls.filter(([,init])=>init?.method==='POST')).toHaveLength(1);expect(fetch.mock.calls.some(([url])=>String(url).includes('/publish'))).toBe(false);});
 it('a result-unknown response can only be reconciled by GET of the old operation',async()=>{let calls=0;const receipt:McpWorkspaceTestReceipt={operationId:'actual-operation',state:'completed',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false,result:{content:[{type:'text',text:'actual controlled result'}]}};const fetch=apiFixture(async(_input,init)=>{calls++;return new Response(JSON.stringify(init?.method==='POST'?{...receipt,error:'TOOL_RESULT_UNKNOWN',state:'unknown'}:receipt),{status:init?.method==='POST'?409:200,headers:{'Content-Type':'application/json'}});});vi.stubGlobal('fetch',fetch);await mount();await flush(()=>button('lookup · 已启用').click());await fill('$.orderId','A001');await flush(()=>button('发送请求').click());await flush();expect(host.textContent).toContain('结果未知');expect(button('待核对原请求').disabled).toBe(true);await flush(()=>button('核对原请求').click());await flush();expect(calls).toBe(2);expect(fetch.mock.calls.filter(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')).toHaveLength(1);expect(fetch.mock.calls.some(([url,init])=>String(url).endsWith('/test-calls/actual-operation')&&!init?.method)).toBe(true);expect(host.textContent).toContain('actual controlled result');});
 it('a network timeout with no operationId is reconciled using the original key, never another POST',async()=>{const fetch=apiFixture(async(_input,init)=>{if(init?.method==='POST')throw new TypeError('network failed');return new Response(JSON.stringify({operationId:'actual-operation',state:'unknown',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false}));});vi.stubGlobal('fetch',fetch);await mount();await flush(()=>button('lookup · 已启用').click());await fill('$.orderId','A001');await flush(()=>button('发送请求').click());await flush();const sent=fetch.mock.calls.find(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')!;const key=new Headers(sent[1]?.headers).get('Idempotency-Key');await flush(()=>button('按原请求编号核对').click());await flush();expect(fetch.mock.calls.filter(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')).toHaveLength(1);expect(fetch.mock.calls.some(([url,init])=>new URL(String(url),'http://studio.test').searchParams.get('requestKey')===key&&!init?.method)).toBe(true);});
});

describe('Skill draft interaction state using controlled DOM fixtures',()=>{
 const skill:SkillWorkspaceDetail={id,name:'自己的技能',description:'',skillType:'instruction',draftRevision:'5',basePublishedRevision:'3',publishedRevision:'3',contentDigest:digest,status:'modified',canEdit:true,limits:{maxFiles:128,maxFileBytes:1048576,maxTotalBytes:2097152,maxImportBytes:3200000},capabilities:{binaryUpload:true,zipImport:true,staticPython:'not_configured',scriptExecution:false,runtimeAttachments:false},files:[textFile('SKILL.md','# 用途'),textFile('examples/a.json','{"count":1}')]};
 function fixture(fail=false){let current=structuredClone(skill);return vi.fn(async(input:RequestInfo|URL,init?:RequestInit)=>{const url=new URL(String(input),'http://studio.test');let value:unknown;if(url.pathname==='/api/skill-workspaces')value={items:[],total:0,page:1,pageSize:12,limits:skill.limits,capabilities:skill.capabilities};else if(init?.method==='PUT'){if(fail)return new Response(JSON.stringify({code:'SKILL_DRAFT_VERSION_CONFLICT',message:'草稿已被其他人修改'}),{status:409});const doc=JSON.parse(init.body as string);current={...current,...doc,draftRevision:'6',contentDigest:'b'.repeat(64)};value={id,draftRevision:'6',contentDigest:current.contentDigest,status:'modified'};}else value=current;return new Response(JSON.stringify(value),{headers:{'Content-Type':'application/json'}});});}
 async function edit(){window.history.replaceState(null,'','/skills?resource='+id);await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));await flush();await flush(()=>button('编辑').click());await flush(()=>button('examples/a.json').click());await flush();const input=host.querySelector('textarea[aria-label="编辑 examples/a.json"]') as HTMLTextAreaElement;expect(input).toBeTruthy();await flush(()=>{Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(input,'{"count":0}');input.dispatchEvent(new Event('input',{bubbles:true}));});return input;}
 it('saving stays on the same selected file and does not publish a version',async()=>{const fetch=fixture();vi.stubGlobal('fetch',fetch);const input=await edit();await flush(()=>button('保存草稿').click());await flush();expect(host.querySelector('textarea[aria-label="编辑 examples/a.json"]')).toBe(input);expect(input.value).toBe('{"count":0}');expect(`${location.pathname}${location.search}`).toBe('/skills?resource='+id);expect(host.textContent).toContain('草稿已保存');const writes=fetch.mock.calls.filter(([,init])=>init?.method==='PUT');expect(writes).toHaveLength(1);expect(JSON.parse(writes[0][1]!.body as string)).toMatchObject({expectedRevision:'5'});expect(fetch.mock.calls.some(([url])=>String(url).endsWith('/publish'))).toBe(false);});
 it('a save conflict retains the selected file and all input for correction',async()=>{vi.stubGlobal('fetch',fixture(true));const input=await edit();await flush(()=>button('保存草稿').click());await flush();expect(host.querySelector('textarea[aria-label="编辑 examples/a.json"]')).toBe(input);expect(input.value).toBe('{"count":0}');expect(host.textContent).toContain('草稿已被其他人修改');expect(button('保存草稿').disabled).toBe(false);expect(`${location.pathname}${location.search}`).toBe('/skills?resource='+id);});
 it('shows only requested validation results and saves the editable summary as description',async()=>{
  let current=structuredClone(skill);
  const submitted:unknown[]=[];
  const issues=[{path:'SKILL.md',line:1,column:1,rule:'MD009',message:'行尾有空白',severity:'warning'}];
  const fetch=vi.fn(async(input:RequestInfo|URL,init?:RequestInit)=>{
   if(String(input).endsWith('/validate'))return Response.json({valid:true,contentDigest:current.contentDigest,issues});
   if(init?.method==='PUT'){
    const body=JSON.parse(String(init.body));submitted.push(body);
    current={...current,...body,draftRevision:'6',contentDigest:'b'.repeat(64)};
    return Response.json({id,draftRevision:'6'});
   }
   return Response.json(current);
  });
  vi.stubGlobal('fetch',fetch);
  window.history.replaceState(null,'','/skills?resource='+id);
  await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));
  await flush();await flush(()=>button('编辑').click());
  const panel=()=>host.querySelector('[aria-label="Skill 校验结果"]');
  expect(panel()).toBeNull();
  expect(host.querySelector('.rw-skill-limits')?.textContent).toContain('暂未提供');
  await flush(()=>button('校验').click());
  expect(panel()?.textContent).toContain('校验通过');
  expect(panel()?.querySelectorAll('details')).toHaveLength(1);
  expect(panel()?.textContent).toContain('1 个警告');
  issues.length=0;
  await flush(()=>button('校验').click());
  expect(panel()?.querySelectorAll('details')).toHaveLength(0);
  expect(panel()?.textContent).toContain('未发现文件问题');
  const input=host.querySelector<HTMLTextAreaElement>('textarea[aria-label="摘要"]')!;
  await flush(()=>{Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(input,'新的用途说明');input.dispatchEvent(new Event('input',{bubbles:true}));});
  expect(panel()).toBeNull();
  await flush(()=>button('保存草稿').click());
  expect(submitted).toMatchObject([{description:'新的用途说明'}]);
  expect(panel()).toBeNull();
 });
 it.each([
  {enabled:true,expected:'默认禁网环境'},
  {enabled:false,expected:'选择执行环境'},
 ])('only preselects the sole environment for a new script if draft execution is enabled ($enabled)',async({enabled,expected})=>{
  const fetch=vi.fn(async(_input:RequestInfo|URL,_init?:RequestInit)=>Response.json({
   items:[{id:'default',name:'默认禁网环境',timeoutSeconds:20,draftExecution:enabled}],status:'configured',
  }));
  vi.stubGlobal('fetch',fetch);
  window.history.replaceState(null,'','/skills?resource=new&kind=script');
  await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));
  await flush();await flush();
  await flush(()=>button('运行设置').click());
  const selector=()=>document.querySelector<HTMLButtonElement>('[role="dialog"] button[aria-label="执行环境"]')!;
  expect(selector().textContent).toContain(expected);
  if(enabled){
   await flush(()=>selector().click());
   const clear=[...document.querySelectorAll<HTMLButtonElement>('[role="option"]')].find(el=>el.textContent?.includes('选择执行环境'));
   await flush(()=>clear!.click());
   expect(selector().textContent).toContain('选择执行环境');
  }
  expect(fetch.mock.calls.every(([,init])=>!init?.method||init.method==='GET')).toBe(true);
 });
 it('preserves a saved environment and gives actionable diagnostics if its version is no longer available',async()=>{
  const current={...skill,skillType:'script',policyVersionId:'old-policy',entrypoint:'main.py'};
  vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL)=>{
   if(String(input).endsWith('/agent-sandbox/policies'))return Response.json({items:[
    {id:'replacement',name:'新环境',timeoutSeconds:20,draftExecution:true}],status:'configured'});
   if(String(input).endsWith('/validate'))return Response.json({valid:false,contentDigest:current.contentDigest,
    issues:[{path:'main.py',line:1,column:1,severity:'error',rule:'SKILL_SCRIPT_NOT_APPROVED',message:'旧版处理提示'}]});
   return Response.json(current);
  }));
  window.history.replaceState(null,'','/skills?resource='+id);
  await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));
  await flush();await flush(()=>button('编辑').click());
  expect(host.textContent).toContain('原执行环境已不可用');
  expect(button('发布').disabled).toBe(true);
  await flush(()=>button('校验').click());
  const result=host.querySelector('[aria-label="Skill 校验结果"]')?.textContent;
  expect(result).toContain('选择当前空间的有效执行环境');
  expect(result).not.toContain('旧版处理提示');
  expect(result).not.toContain('SKILL_SCRIPT_NOT_APPROVED');
 });
 it('retains an unavailable policy and blocks publication when no sandbox environment is listed',async()=>{
  const current={...skill,skillType:'script',policyVersionId:'old-policy',entrypoint:'main.py'};
  const fetch=vi.fn(async(input:RequestInfo|URL)=>String(input).endsWith('/agent-sandbox/policies')
   ?Response.json({items:[],status:'not_configured',runtimeStatus:'not_verified'}):Response.json(current));
  vi.stubGlobal('fetch',fetch);
  window.history.replaceState(null,'','/skills?resource='+id);
  await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));
  await flush();
  await flush(()=>button('编辑').click());
  expect(host.querySelector('[aria-label="执行环境"]')).toBeNull();
  await flush(()=>button('运行设置').click());
  const selector=document.querySelector<HTMLButtonElement>('[role="dialog"] button[aria-label="执行环境"]');
  expect(selector?.disabled).toBe(true);
  expect(selector?.textContent).toContain('old-policy');
  expect(button('发布').disabled).toBe(true);
  expect(host.textContent).toContain('未配置脚本沙箱');
  expect(fetch.mock.calls.every(([url])=>!String(url).includes('/publish'))).toBe(true);
 });
 it('saves the selected sandbox policy and only publishes the saved revision after confirmation',async()=>{
  const policy='policy-1',hash='c'.repeat(64);
  let current={...skill,skillType:'script',entrypoint:'main.py',pythonTarget:'py311',packageHash:hash,files:[textFile('SKILL.md','说明'),textFile('main.py','pass')]};
  const fetch=vi.fn(async(input:RequestInfo|URL,init?:RequestInit)=>{
   const path=new URL(String(input),'http://studio.test').pathname;
   if(path==='/api/agent-sandbox/policies')return Response.json({items:[{id:policy,name:'受控 Python',timeoutSeconds:10,draftExecution:true}],status:'configured',runtimeStatus:'not_verified'});
   if(init?.method==='PUT'){current={...current,...JSON.parse(String(init.body)),draftRevision:'6',contentDigest:'d'.repeat(64)};return Response.json({id,draftRevision:'6'});}
   if(path.endsWith('/publish'))return Response.json({message:'旧版处理提示',code:'SKILL_SCRIPT_NOT_APPROVED'},{status:403});
   return Response.json(current);
  });
  vi.stubGlobal('fetch',fetch);
  window.history.replaceState(null,'','/skills?resource='+id);
  await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));
  await flush();
  await flush(()=>button('编辑').click());
  expect(host.querySelector('[aria-label="执行环境"]')).toBeNull();
  await flush(()=>button('运行设置').click());
  const selector=document.querySelector<HTMLButtonElement>('[role="dialog"] button[aria-label="执行环境"]');
  expect(selector).toBeTruthy();
  expect(button('发布').disabled).toBe(true);
  await flush(()=>selector!.click());
  const option=[...document.querySelectorAll<HTMLButtonElement>('[role="option"]')].find(el=>el.textContent?.includes('受控 Python'));
  expect(option).toBeTruthy();
  await flush(()=>option!.click());
  expect(document.querySelector<HTMLInputElement>('[role="dialog"] input[aria-label="packageHash"]')?.value).toBe('');
  expect(button('发布').disabled).toBe(true);
  const finishSettings=()=>[...document.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')].find(b=>b.textContent==='完成')!.click();
  await flush(finishSettings);
  await flush(()=>button('保存草稿').click());
  await flush();
  const request=fetch.mock.calls.find(([,init])=>init?.method==='PUT');
  const documentSent=JSON.parse(String(request?.[1]?.body));
  expect(documentSent.policyVersionId).toBe(policy);
  expect(documentSent).not.toHaveProperty('packageHash');
  await flush(()=>button('运行设置').click());
  expect(document.querySelector('[role="dialog"] input[aria-label="packageHash"]')).toMatchObject({readOnly:true,value:hash});
  await flush(finishSettings);
  expect(button('发布').disabled).toBe(false);
  await flush(()=>button('发布').click());
  expect(fetch.mock.calls.some(([url])=>String(url).endsWith('/publish'))).toBe(false);
  const confirm=[...document.querySelectorAll('button')].find(el=>el.textContent==='确认发布');
  await flush(()=>confirm!.click());
  const publication=fetch.mock.calls.find(([url])=>String(url).endsWith('/publish'));
  expect(JSON.parse(String(publication?.[1]?.body))).toEqual({expectedRevision:'6',contentDigest:'d'.repeat(64)});
  expect(document.body.textContent).toContain('选择当前空间的有效执行环境');
  expect(document.body.textContent).not.toContain('旧版处理提示');
  expect(document.body.textContent).not.toContain('SKILL_SCRIPT_NOT_APPROVED');
  expect(fetch.mock.calls.some(([url])=>String(url).includes('/execute'))).toBe(false);
 });
});
