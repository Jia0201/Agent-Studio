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
 it('a result-unknown response can only be reconciled by GET of the old operation',async()=>{let calls=0;const receipt:McpWorkspaceTestReceipt={operationId:'actual-operation',state:'completed',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false,result:{content:[{type:'text',text:'actual controlled result'}]}};const fetch=apiFixture(async(_input,init)=>{calls++;return new Response(JSON.stringify(init?.method==='POST'?{...receipt,error:'TOOL_RESULT_UNKNOWN',state:'unknown'}:receipt),{status:init?.method==='POST'?409:200,headers:{'Content-Type':'application/json'}});});vi.stubGlobal('fetch',fetch);await mount();await flush(()=>button('lookup已启用').click());await fill('$.orderId','A001');await flush(()=>button('发送请求').click());await flush();expect(host.textContent).toContain('结果未知');expect(button('待核对原请求').disabled).toBe(true);await flush(()=>button('核对原请求').click());await flush();expect(calls).toBe(2);expect(fetch.mock.calls.filter(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')).toHaveLength(1);expect(fetch.mock.calls.some(([url,init])=>String(url).endsWith('/test-calls/actual-operation')&&!init?.method)).toBe(true);expect(host.textContent).toContain('actual controlled result');});
 it('a network timeout with no operationId is reconciled using the original key, never another POST',async()=>{const fetch=apiFixture(async(_input,init)=>{if(init?.method==='POST')throw new TypeError('network failed');return new Response(JSON.stringify({operationId:'actual-operation',state:'unknown',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false}));});vi.stubGlobal('fetch',fetch);await mount();await flush(()=>button('lookup已启用').click());await fill('$.orderId','A001');await flush(()=>button('发送请求').click());await flush();const sent=fetch.mock.calls.find(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')!;const key=new Headers(sent[1]?.headers).get('Idempotency-Key');await flush(()=>button('按原请求编号核对').click());await flush();expect(fetch.mock.calls.filter(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')).toHaveLength(1);expect(fetch.mock.calls.some(([url,init])=>new URL(String(url),'http://studio.test').searchParams.get('requestKey')===key&&!init?.method)).toBe(true);});
 it('auto-selects enabled tool, renders full title, and toggles enablement inline',async()=>{const longConfig:McpWorkspaceConfiguration={...configuration,name:'OpenStreetMap · 地图查询'};const fetch=apiFixture(async()=>new Response('{}'),longConfig);vi.stubGlobal('fetch',fetch);await mount();expect(host.querySelector('h1')?.textContent).toBe('OpenStreetMap · 地图查询');expect(host.querySelector('input[aria-label="$.orderId"]')).toBeTruthy();const toggle=host.querySelector('input[role="switch"][aria-label="启用 lookup"]') as HTMLInputElement;expect(toggle.checked).toBe(true);await flush(()=>toggle.click());expect(toggle.checked).toBe(false);expect(button('保存草稿').disabled).toBe(false);});
 it('highlights invalid required inputs inline and allows retrying after an unknown/failed test call',async()=>{let posts=0;const fetch=apiFixture(async(_input,init)=>{if(init?.method==='POST'){posts++;if(posts===1)return new Response(JSON.stringify({error:'TOOL_RESULT_UNKNOWN',operationId:'op-1',state:'unknown'}),{status:409,headers:{'Content-Type':'application/json'}});return new Response(JSON.stringify({operationId:'op-2',state:'completed',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false,result:{content:[{type:'text',text:'recovered ok'}]}}),{headers:{'Content-Type':'application/json'}});}return new Response(JSON.stringify({operationId:'op-1',state:'unknown',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false}),{headers:{'Content-Type':'application/json'}});});vi.stubGlobal('fetch',fetch);await mount();await flush(()=>button('发送请求').click());const input=host.querySelector('input[aria-label="$.orderId"]') as HTMLInputElement;expect(input.getAttribute('aria-invalid')).toBe('true');expect(host.textContent).not.toContain('$.orderId：必填');await fill('$.orderId','A001');expect(input.getAttribute('aria-invalid')).toBeNull();await flush(()=>button('发送请求').click());await flush();expect(button('待核对原请求').disabled).toBe(true);expect(button('重新发起').disabled).toBe(false);await flush(()=>button('重新发起').click());expect(button('发送请求').disabled).toBe(false);await flush(()=>button('发送请求').click());await flush();expect(posts).toBe(2);expect(host.textContent).toContain('recovered ok');});
});

describe('Skill draft interaction state using controlled DOM fixtures',()=>{
 function dialogAction(text:string){
  const result=[...document.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')].find(node=>node.textContent?.trim()===text);
  if(!result)throw new Error('dialog button missing: '+text);
  return result;
 }
 async function openDetail(){
  window.history.replaceState(null,'','/skills?search=demo&page=2&resource='+id);
  await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));
  await flush();
 }
 function publicationFixture(outcome:'success'|'unknown'|'mismatched'='success'){
  const published={id,versionId:'11111111-1111-4111-8111-111111111112',draftRevision:'6',contentDigest:digest,
   version:'4',status:'published'} as const;
  let committed=false;
  const fetch=vi.fn(async(input:RequestInfo|URL,init?:RequestInit)=>{
   const url=new URL(String(input),'http://studio.test');
   if(url.pathname.endsWith('/publish')){
    committed=true;
    if(outcome==='unknown')throw new TypeError('network failed');
    return Response.json(outcome==='mismatched'?{...published,id:'another-skill'}:published);
   }
   if(url.pathname.includes('/requests/'))return Response.json(published);
   if(url.pathname==='/api/skill-workspaces')return Response.json({items:[],total:0,limits:skill.limits});
   if(url.pathname.endsWith('/versions'))return Response.json({items:[]});
   if(init?.method==='PUT')return Response.json({id,draftRevision:'7'});
   if(committed)return Response.json({message:'读取失败'},{status:503});
   return Response.json(skill);
  });
  vi.stubGlobal('fetch',fetch);
  return fetch;
 }
 it('publishes a saved draft from the header and returns to the filtered list only on request',async()=>{
  const fetch=publicationFixture();
  await openDetail();
  expect(button('发布').closest('.rw-workspace-header')).toBeTruthy();
  expect(button('发布').nextElementSibling).toBe(button('编辑'));
  await flush(()=>button('发布').click());
  expect(fetch.mock.calls.some(([,i])=>i?.method==='POST')).toBe(false);
  await flush(()=>dialogAction('确认发布').click());
  const posts=fetch.mock.calls.filter(([,i])=>i?.method==='POST');
  expect(posts).toHaveLength(1);
  expect(JSON.parse(String(posts[0][1]!.body))).toEqual({expectedRevision:'5',contentDigest:digest});
  expect(document.querySelector('[role="dialog"]')?.textContent).toContain('发布成功');
  expect(document.querySelector('[role="dialog"]')?.textContent).toContain('v4');
  expect(host.querySelector('.rw-skill-detail .rw-status')?.textContent).toContain('已发布');
  expect(button('发布').disabled).toBe(true);
  await flush(()=>dialogAction('返回 Skills 首页').click());
  expect(location.pathname+location.search).toBe('/skills?search=demo&page=2');
  expect(document.querySelector('[role="dialog"]')).toBeNull();
 });
 it('continues editing the confirmed new revision and never replays a timed-out publication',async()=>{
  const fetch=publicationFixture('unknown');
  await openDetail();
  await flush(()=>button('编辑').click());
  await flush(()=>button('发布').click());
  await flush(()=>dialogAction('确认发布').click());
  expect(document.body.textContent).not.toContain('发布成功');
  const post=fetch.mock.calls.find(([,i])=>i?.method==='POST')!;
  const key=new Headers(post[1]?.headers).get('Idempotency-Key');
  await flush(()=>dialogAction('核对原发布').click());
  expect(fetch.mock.calls.some(([url,i])=>String(url)==='/api/skill-workspaces/requests/'+key+'?action=publish&id='+id&&!i?.method)).toBe(true);
  expect(fetch.mock.calls.filter(([,i])=>i?.method==='POST')).toHaveLength(1);
  await flush(()=>dialogAction('继续编辑').click());
  expect(button('发布').disabled).toBe(true);
  expect(button('取消编辑').disabled).toBe(false);
  await fill('Skill 名称','继续修改');
  await flush(()=>button('保存草稿').click());
  const put=fetch.mock.calls.find(([,i])=>i?.method==='PUT');
  expect(JSON.parse(String(put?.[1]?.body)).expectedRevision).toBe('6');
 });
 it('keeps history and read-only resources outside the publishing flow',async()=>{
  const old={...skill,readOnly:true,version:'2',versionId:'old'};
  const fetch=vi.fn(async(input:RequestInfo|URL)=>{
   if(String(input).endsWith('/versions'))return Response.json({items:[{version:2,versionId:'old',createdAt:'2026-11-01T00:00:00Z'}]});
   if(String(input).endsWith('/versions/2'))return Response.json(old);
   return Response.json(skill);
  });
  vi.stubGlobal('fetch',fetch);
  await openDetail();
  await flush(()=>button('版本记录').click());
  await flush();
  await flush(()=>dialogAction('查看').click());
  expect(host.querySelector('.rw-skill-detail .rw-status')?.textContent).toContain('历史版本 v2');
  expect(()=>button('发布')).toThrow('button missing');
  expect(button('基于此版本编辑')).toBeTruthy();
 });
 it('does not offer edit or publish without edit permission',async()=>{
  vi.stubGlobal('fetch',async()=>Response.json({...skill,canEdit:false}));
  await openDetail();
  expect(button('版本记录')).toBeTruthy();
  expect(()=>button('编辑')).toThrow('button missing');
  expect(()=>button('发布')).toThrow('button missing');
 });
 it('does not show success for a mismatched publication receipt',async()=>{
  publicationFixture('mismatched');
  await openDetail();
  await flush(()=>button('发布').click());
  await flush(()=>dialogAction('确认发布').click());
  expect(document.body.textContent).not.toContain('发布成功');
  expect(dialogAction('核对原发布')).toBeTruthy();
 });
 it('cancel restores the saved document, with a discard choice only for unsaved edits',async()=>{
  const fetch=fixture();
  vi.stubGlobal('fetch',fetch);
  await edit();
  await fill('Skill 名称','临时改名');
  await flush(()=>button('取消编辑').click());
  await flush(()=>dialogAction('继续编辑').click());
  expect(host.querySelector('input[aria-label="Skill 名称"]')).toMatchObject({value:'临时改名'});
  await flush(()=>button('取消编辑').click());
  await flush(()=>dialogAction('放弃修改并离开').click());
  expect(host.querySelector('input[aria-label="Skill 名称"]')).toMatchObject({disabled:true,value:skill.name});
  await flush(()=>button('编辑').click());
  await flush(()=>button('examples/a.json').click());
  expect(host.querySelector('textarea[aria-label="编辑 examples/a.json"]')).toMatchObject({value:'{"count":1}'});
  await flush(()=>button('取消编辑').click());
  expect(document.querySelector('[role="dialog"]')).toBeNull();
  expect(button('编辑')).toBeTruthy();
  expect(fetch.mock.calls.some(([,i])=>i?.method)).toBe(false);
 });
 const skill:SkillWorkspaceDetail={id,name:'自己的技能',description:'',draftRevision:'5',basePublishedRevision:'3',publishedRevision:'3',contentDigest:digest,status:'modified',canEdit:true,limits:{maxFiles:128,maxFileBytes:1048576,maxTotalBytes:2097152,maxImportBytes:3200000},capabilities:{binaryUpload:true,zipImport:true,staticPython:'not_configured',scriptExecution:false,runtimeAttachments:false},files:[textFile('SKILL.md','# 用途'),textFile('examples/a.json','{"count":1}')]};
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
 it('opens a plain SKILL.md for new Skills even when an old deep link specifies a kind',async()=>{
  const fetch=vi.fn(async()=>Response.json({items:[],status:'not_configured'}));
  vi.stubGlobal('fetch',fetch);
  window.history.replaceState(null,'','/skills?resource=new&kind=script');
  await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));
  await flush();await flush();
  expect(host.querySelector('[aria-label="当前 Skill 文件"]')?.textContent).toBe('SKILL.md');
  expect(host.querySelector('[aria-label="Python 版本"]')).toBeNull();
  await flush(()=>button('运行设置').click());
  expect(document.body.textContent).toContain('当前没有可试跑的 Python 文件');
  expect(fetch).not.toHaveBeenCalled();
 });
 const withFiles={...skill,policyVersionId:'old-policy',entrypoint:'main.py',pythonTarget:'py311',
  files:[textFile('SKILL.md','说明'),textFile('main.py','pass'),textFile('helpers/total.py','print(1)')]};
 it('does not require an execution environment or script selection to publish',async()=>{
  const fetch=vi.fn(async(input:RequestInfo|URL)=>String(input).endsWith('/policies')
   ?Response.json({items:[],status:'not_configured'}):Response.json(withFiles));
  vi.stubGlobal('fetch',fetch);
  await openDetail();
  expect(fetch.mock.calls.some(([url])=>String(url).endsWith('/policies'))).toBe(false);
  expect(button('发布').disabled).toBe(false);
  await flush(()=>button('运行设置').click());await flush();
  expect(document.body.textContent).toContain('当前空间没有可用的执行环境');
  expect(document.body.textContent).not.toContain('old-policy');
  expect(dialogAction('在沙箱运行').disabled).toBe(true);
  await flush(()=>dialogAction('完成').click());
  expect(button('发布').disabled).toBe(false);
 });
 it('uses only explicit selections for a manual trial and keeps them out of the saved document',async()=>{
  const hash='c'.repeat(64);
  let current=withFiles;
  const fetch=vi.fn(async(input:RequestInfo|URL,init?:RequestInit)=>{
   const path=new URL(String(input),'http://studio.test').pathname;
   if(path.endsWith('/policies'))return Response.json({items:[{id:'policy',name:'隔离环境',timeoutSeconds:10,draftExecution:true}],status:'configured'});
   if(path.endsWith('/sandbox-preview/validate'))return Response.json({valid:true,issues:[],contentDigest:digest,packageHash:hash});
   if(path.endsWith('/sandbox-preview'))return Response.json({status:'succeeded',contentDigest:digest,packageHash:hash,operationId:new Headers(init?.headers).get('Idempotency-Key'),output:'1'});
   if(init?.method==='PUT'){current={...current,...JSON.parse(String(init.body)),draftRevision:'6',contentDigest:'d'.repeat(64)};return Response.json({id,draftRevision:'6'});}
   if(path.endsWith('/publish'))return Response.json({message:'旧版处理提示',code:'SKILL_SCRIPT_NOT_APPROVED'},{status:403});
   return Response.json(current);
  });
  vi.stubGlobal('fetch',fetch);
  await openDetail();
  await flush(()=>button('运行设置').click());await flush();
  const selector=(label:string)=>document.querySelector<HTMLButtonElement>('[role="dialog"] button[aria-label="'+label+'"]')!;
  async function choose(label:string,value:string){
   await flush(()=>selector(label).click());
   const option=[...document.querySelectorAll<HTMLButtonElement>('[role="option"]')].find(el=>el.textContent?.includes(value));
   await flush(()=>option!.click());
  }
  expect(selector('试跑脚本').textContent).toContain('选择 Python 文件');
  expect(selector('执行环境').textContent).toContain('选择执行环境');
  expect(selector('Python 版本').textContent).toContain('默认 Python 3.12');
  expect(dialogAction('在沙箱运行').disabled).toBe(true);
  await choose('试跑脚本','helpers/total.py');
  expect(dialogAction('在沙箱运行').disabled).toBe(true);
  await choose('执行环境','隔离环境');
  await choose('Python 版本','Python 3.13');
  await flush(()=>dialogAction('在沙箱运行').click());
  expect(document.body.textContent).toContain('沙箱运行成功');
  const trial=fetch.mock.calls.find(([url])=>String(url).endsWith('/sandbox-preview'));
  expect(JSON.parse(String(trial?.[1]?.body))).toEqual({document:{name:skill.name,description:skill.description,files:withFiles.files,
   entrypoint:'helpers/total.py',policyVersionId:'policy',pythonTarget:'py313'},input:{}});
  await flush(()=>dialogAction('完成').click());
  expect(button('发布').disabled).toBe(false);
  await flush(()=>button('编辑').click());
  await fill('Skill 名称','测试新名称');
  await flush(()=>button('保存草稿').click());await flush();
  const saved=fetch.mock.calls.find(([,init])=>init?.method==='PUT');
  expect(JSON.parse(String(saved?.[1]?.body))).toEqual({name:'测试新名称',description:skill.description,files:withFiles.files,expectedRevision:'5'});
  expect(button('发布').disabled).toBe(false);
  await flush(()=>button('发布').click());
  expect(fetch.mock.calls.some(([url])=>String(url).endsWith('/publish'))).toBe(false);
  await flush(()=>dialogAction('确认发布').click());
  const publication=fetch.mock.calls.find(([url])=>String(url).endsWith('/publish'));
  expect(JSON.parse(String(publication?.[1]?.body))).toEqual({expectedRevision:'6',contentDigest:'d'.repeat(64)});
  expect(document.body.textContent).toContain('选择当前空间的有效执行环境');
  expect(document.body.textContent).not.toContain('旧版处理提示');
  expect(document.body.textContent).not.toContain('SKILL_SCRIPT_NOT_APPROVED');
 });
});
