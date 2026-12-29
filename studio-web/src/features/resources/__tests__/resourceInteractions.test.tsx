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
function data(config=configuration):McpWorkspaceDetail{return {workspace:{id,name:config.name,sourceType:config.sourceType,status:'draft',toolsEnabled:1,publishedVersion:null,createdAt:'2026-10-31T00:00:00Z',updatedAt:'2026-11-01T00:00:00Z',connection:{status:'connected',configurationDigest:digest,outdated:false}},draft:{revision:'2',configuration:config,configurationDigest:digest},catalog:{hash:'catalog',configurationDigest:digest,tools:[{name:'lookup',inputSchema:{type:'object',properties:{orderId:{type:'string'}},required:['orderId']}}]},publication:null,capabilities,limits};}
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
 const enterDebug=()=>flush(()=>button('进入调试').click());
 const returnToConfig=()=>flush(()=>button('返回配置').click());
 it('默认仅配置，切换调试保留参数，只有手动发送才会产生调用',async()=>{
  const fetch=apiFixture(async()=>Response.json({operationId:'op-1',state:'completed',tool:'lookup',
   configurationRevision:'2',configurationDigest:digest,outdated:false,result:{content:[]}}));
  const calls=()=>fetch.mock.calls.filter(([url])=>String(url).includes('/test-calls'));
  const posts=()=>calls().filter(([,init])=>init?.method==='POST');
  const orderInput=()=>host.querySelector<HTMLInputElement>('input[aria-label="$.orderId"]');
  vi.stubGlobal('fetch',fetch);
  await mount();
  expect(button('进入调试').disabled).toBe(false);
  expect(host.textContent).not.toContain('发送请求');
  expect(orderInput()).toBeNull();
  expect(calls()).toHaveLength(0);
  await enterDebug();
  expect(button('返回配置').closest('header')).not.toBeNull();
  expect(button('发送请求').disabled).toBe(false);
  await fill('$.orderId','A001');
  await flush();
  const beforeReturn=calls().length;
  await returnToConfig();
  expect(button('进入调试').disabled).toBe(false);
  const hiddenInput=orderInput();
  if(hiddenInput) expect(hiddenInput.closest('[hidden]')).not.toBeNull();
  await flush();
  expect(calls()).toHaveLength(beforeReturn);
  await enterDebug();
  expect(orderInput()?.value).toBe('A001');
  expect(posts()).toHaveLength(0);
  await flush(()=>button('发送请求').click());
  await flush();
  expect(posts()).toHaveLength(1);
  expect(JSON.parse(String(posts()[0][1]?.body))).toMatchObject({tool:'lookup',arguments:{orderId:'A001'}});
 });
 it('调试表单按实际输入提交参数，清空可选值时移除参数并清除局部错误',{timeout:15000},async()=>{
  const inputSchema={type:'object',required:['orderId'],properties:{
   orderId:{type:'string'},limit:{type:'integer',default:10},active:{type:'boolean'},note:{type:'string'},
   choice:{enum:[0,false,'']},ids:{type:'array',items:{type:'integer'}},options:{type:'object'},
   filter:{type:'object',required:['name'],properties:{name:{type:'string'}}},tags:{type:['array','null']},
  }};
  const requests:unknown[]=[];
  const fixture=apiFixture(async(_input,init)=>{
   requests.push(JSON.parse(String(init?.body)).arguments);
   return Response.json({operationId:'op-'+requests.length,state:'completed',tool:'lookup',
    configurationRevision:'2',configurationDigest:digest,outdated:false,result:{content:[]}});
  });
  vi.stubGlobal('fetch',(url:RequestInfo|URL,init?:RequestInit)=>String(url).endsWith('/'+id)
   ?Response.json({...data(),catalog:{hash:'catalog',configurationDigest:digest,tools:[{name:'lookup',inputSchema}]}})
   :fixture(url,init));
  const send=()=>flush(()=>button('发送请求').click());
  async function editJson(label:string,value:string){
   const editor=host.querySelector<HTMLTextAreaElement>(`textarea[aria-label="${label}"]`)!;
   await flush(()=>{
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(editor,value);
    editor.dispatchEvent(new Event('input',{bubbles:true}));
   });
  }
  async function choose(label:string,value:string){
   const trigger=host.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`)!;
   await flush(()=>trigger.click());
   const list=document.querySelector(`[role=listbox][aria-label="${label}选项"]`)!;
   const option=[...list.querySelectorAll<HTMLButtonElement>('[role=option]')].find(el=>el.textContent===value);
   await flush(()=>option!.click());
   // Radix restores focus asynchronously. Opening the next menu too soon closes it again.
   await vi.waitFor(()=>expect(document.activeElement).toBe(trigger));
  }
  await mount();
  await enterDebug();
  expect(host.querySelector('[aria-label^="包含 "]')).toBeNull();
  await flush(()=>host.querySelector<HTMLElement>('.mcp-debug-params details summary')!.click());
  await fill('$.orderId','A001');
  await send();
  expect(requests).toEqual([{orderId:'A001'}]);
  await fill('$.limit','0');
  await fill('$.note','备注');
  await fill('$.filter.name','客服');
  await choose('$.active','false');
  await choose('$.choice','0');
  await editJson('$.ids','[]');
  await editJson('$.options','{}');
  await editJson('$.tags','[');
  await send();
  expect(requests).toHaveLength(1);
  const nullable=host.querySelector<HTMLInputElement>('[aria-label="$.tags 设为 null"]')!;
  await flush(()=>nullable.click());
  await send();
  expect(requests[1]).toEqual({orderId:'A001',limit:0,note:'备注',active:false,choice:0,ids:[],options:{},filter:{name:'客服'},tags:null});
  await flush(()=>nullable.click());
  await choose('$.active','选择值');
  await choose('$.choice','选择值');
  await fill('$.limit','');
  await fill('$.note','');
  await fill('$.filter.name','');
  await editJson('$.ids','[');
  await editJson('$.ids','');
  await editJson('$.options','null');
  await editJson('$.options','');
  await fill('$.orderId','');
  await send();
  expect(requests).toHaveLength(2);
  expect(host.querySelector('[aria-label="$.orderId"]')?.getAttribute('aria-invalid')).toBe('true');
  await fill('$.orderId','A002');
  await send();
  expect(requests[2]).toEqual({orderId:'A002'});
 });
 it('saving a newly created draft retains the workspace and focused field, without opening Debug or publishing',async()=>{window.history.replaceState(null,'','/mcp?resource=new');const saved={name:'我的 MCP',sourceType:'remote_mcp',tools:[]} satisfies McpWorkspaceConfiguration;const fetch=apiFixture(async()=>new Response('{}'),saved);vi.stubGlobal('fetch',fetch);await mount();const input=await fill('MCP 名称','我的 MCP');input.focus();await flush(()=>button('保存草稿').click());await flush();expect(location.search).toContain('resource='+id);expect(host.querySelector('input[aria-label="MCP 名称"]')).toBe(input);expect(document.activeElement).toBe(input);expect(host.textContent).toContain('草稿已保存');expect(host.textContent).not.toContain('发送请求');expect(fetch.mock.calls.some(([url])=>String(url).includes('/test-calls'))).toBe(false);expect(fetch.mock.calls.filter(([,init])=>init?.method==='POST')).toHaveLength(1);expect(fetch.mock.calls.some(([url])=>String(url).includes('/publish'))).toBe(false);});
 it('a result-unknown response can only be reconciled by GET of the old operation',async()=>{let calls=0;const receipt:McpWorkspaceTestReceipt={operationId:'actual-operation',state:'completed',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false,result:{content:[{type:'text',text:'actual controlled result'}]}};const fetch=apiFixture(async(_input,init)=>{calls++;return new Response(JSON.stringify(init?.method==='POST'?{...receipt,error:'TOOL_RESULT_UNKNOWN',state:'unknown'}:receipt),{status:init?.method==='POST'?409:200,headers:{'Content-Type':'application/json'}});});vi.stubGlobal('fetch',fetch);await mount();await flush(()=>button('lookup已启用').click());await enterDebug();await fill('$.orderId','A001');await flush(()=>button('发送请求').click());await flush();expect(host.textContent).toContain('结果未知');expect(button('待核对原请求').disabled).toBe(true);await flush(()=>button('核对原请求').click());await flush();expect(calls).toBe(2);expect(fetch.mock.calls.filter(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')).toHaveLength(1);expect(fetch.mock.calls.some(([url,init])=>String(url).endsWith('/test-calls/actual-operation')&&!init?.method)).toBe(true);expect(host.textContent).toContain('actual controlled result');});
 it('a network timeout with no operationId is reconciled using the original key, never another POST',async()=>{const fetch=apiFixture(async(_input,init)=>{if(init?.method==='POST')throw new TypeError('network failed');return new Response(JSON.stringify({operationId:'actual-operation',state:'unknown',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false}));});vi.stubGlobal('fetch',fetch);await mount();await flush(()=>button('lookup已启用').click());await enterDebug();await fill('$.orderId','A001');await flush(()=>button('发送请求').click());await flush();const sent=fetch.mock.calls.find(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')!;const key=new Headers(sent[1]?.headers).get('Idempotency-Key');await flush(()=>button('按原请求编号核对').click());await flush();expect(fetch.mock.calls.filter(([url,init])=>String(url).includes('/test-calls')&&init?.method==='POST')).toHaveLength(1);expect(fetch.mock.calls.some(([url,init])=>new URL(String(url),'http://studio.test').searchParams.get('requestKey')===key&&!init?.method)).toBe(true);});
 it('auto-selects enabled tool, renders full title, and toggles enablement inline',async()=>{const longConfig:McpWorkspaceConfiguration={...configuration,name:'OpenStreetMap · 地图查询'};const fetch=apiFixture(async()=>new Response('{}'),longConfig);vi.stubGlobal('fetch',fetch);await mount();expect(host.querySelector('h1')?.textContent).toBe('OpenStreetMap · 地图查询');await enterDebug();expect(host.querySelector('input[aria-label="$.orderId"]')).toBeTruthy();await returnToConfig();const toggle=host.querySelector('input[role="switch"][aria-label="启用 lookup"]') as HTMLInputElement;expect(toggle.checked).toBe(true);await flush(()=>toggle.click());expect(toggle.checked).toBe(false);expect(button('保存草稿').disabled).toBe(false);});
 it('highlights invalid required inputs inline and allows retrying after an unknown/failed test call',async()=>{let posts=0;const fetch=apiFixture(async(_input,init)=>{if(init?.method==='POST'){posts++;if(posts===1)return new Response(JSON.stringify({error:'TOOL_RESULT_UNKNOWN',operationId:'op-1',state:'unknown'}),{status:409,headers:{'Content-Type':'application/json'}});return new Response(JSON.stringify({operationId:'op-2',state:'completed',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false,result:{content:[{type:'text',text:'recovered ok'}]}}),{headers:{'Content-Type':'application/json'}});}return new Response(JSON.stringify({operationId:'op-1',state:'unknown',tool:'lookup',configurationRevision:'2',configurationDigest:digest,outdated:false}),{headers:{'Content-Type':'application/json'}});});vi.stubGlobal('fetch',fetch);await mount();await enterDebug();await flush(()=>button('发送请求').click());const input=host.querySelector('input[aria-label="$.orderId"]') as HTMLInputElement;expect(input.getAttribute('aria-invalid')).toBe('true');expect(host.textContent).not.toContain('$.orderId：必填');await fill('$.orderId','A001');expect(input.getAttribute('aria-invalid')).toBeNull();await flush(()=>button('发送请求').click());await flush();expect(button('待核对原请求').disabled).toBe(true);expect(button('重新发起').disabled).toBe(false);await flush(()=>button('重新发起').click());expect(button('发送请求').disabled).toBe(false);await flush(()=>button('发送请求').click());await flush();expect(posts).toBe(2);expect(host.textContent).toContain('recovered ok');});
});

describe('Skill draft interaction state using controlled DOM fixtures',()=>{
 function dialogAction(text:string){
  const result=[...document.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')].find(node=>node.textContent?.trim()===text);
  if(!result)throw new Error('dialog button missing: '+text);
  return result;
 }
 async function renameSkill(name:string){
  const pencil=host.querySelector<HTMLButtonElement>('button[aria-label="修改 Skill 名称"]')!;
  await flush(()=>pencil.click());
  await fill('Skill 名称',name);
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
 it('keeps the read view compact and renames from the title without writing a published version',async()=>{
  const fetch=vi.fn(async(_input:RequestInfo|URL,init?:RequestInit)=>Response.json(
   init?.method==='PUT'?{id,draftRevision:'6'}:{...skill,status:'published',description:'生成验收用例'}));
  vi.stubGlobal('fetch',fetch);
  await openDetail();
  const detail=host.querySelector('.rw-skill-detail')!;
  for(const removed of ['运行设置','功能评测','导出 JSON','Skill 配置','Skill 名称','草稿与发布版本分别保存'])
   expect(detail.textContent).not.toContain(removed);
  expect(detail.querySelector('.rw-workspace-footer')).toBeNull();
  expect(detail.querySelector('.rw-editor-main')?.firstElementChild?.querySelector('textarea')).toMatchObject({value:'生成验收用例'});
  expect(detail.querySelector('.rw-resizer, [aria-label="调整文件栏宽度"]')).toBeNull();
  expect(detail.querySelector('.rw-file-header strong')?.textContent).toBe('SKILL.md');
  expect(button('导出 ZIP')).toBeTruthy();
  expect(button('版本记录')).toBeTruthy();
  const rename=detail.querySelector<HTMLButtonElement>('button[aria-label="修改 Skill 名称"]')!;
  expect(rename.nextElementSibling?.textContent).toBe('已发布 · v3');
  await flush(()=>rename.click());
  const name=detail.querySelector<HTMLInputElement>('.rw-skill-identity input')!;
  expect(document.activeElement).toBe(name);
  expect(name.value).toBe(skill.name);
  await fill('Skill 名称','验收清单');
  expect(button('导出 ZIP').disabled).toBe(true);
  expect(fetch.mock.calls.some(([,init])=>init?.method)).toBe(false);
  await flush(()=>button('保存').click());
  const writes=fetch.mock.calls.filter(([,init])=>init?.method);
  expect(writes).toHaveLength(1);
  expect(JSON.parse(String(writes[0][1]?.body))).toMatchObject({name:'验收清单',expectedRevision:'5'});
 });
 it('lets the owner type in the summary directly and save only to the draft',async()=>{
  const fetch=fixture();
  vi.stubGlobal('fetch',fetch);
  await openDetail();
  const input=host.querySelector<HTMLTextAreaElement>('.rw-skill-summary textarea[aria-label="摘要"]')!;
  expect(input).toMatchObject({readOnly:false,disabled:false});
  input.focus();
  await flush(()=>{
   Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(input,'可编辑的摘要');
   input.dispatchEvent(new Event('input',{bubbles:true}));
  });
  expect(document.activeElement).toBe(input);
  expect(host.querySelector('.rw-title-input')).toBeNull();
  expect(button('保存').disabled).toBe(false);
  expect(button('取消').disabled).toBe(false);
  expect(button('发布').disabled).toBe(true);
  expect(fetch.mock.calls.some(([,init])=>init?.method)).toBe(false);
  await flush(()=>button('保存').click());
  const writes=fetch.mock.calls.filter(([,init])=>init?.method);
  expect(writes).toHaveLength(1);
  expect(JSON.parse(String(writes[0][1]?.body))).toMatchObject({name:skill.name,description:'可编辑的摘要',expectedRevision:'5'});
  expect(button('编辑').disabled).toBe(false);
  expect(button('发布').disabled).toBe(false);
  expect(host.querySelector('.rw-skill-detail .rw-feedback')).toBeNull();
 });
 it('downloads a ZIP from the exact draft or historical export URL',async()=>{
  const fetch=vi.fn(async(input:RequestInfo|URL)=>{
   const path=String(input);
   if(path.endsWith('/versions'))return Response.json({items:[{version:2,versionId:'old',createdAt:'2026-11-01T00:00:00Z'}]});
   if(path.endsWith('/export'))return Response.json({...skill,format:'agent-studio-skill/1',
    name:path.endsWith('/versions/2/export')?'历史名称':'当前名称'});
   if(path.endsWith('/versions/2'))return Response.json({...skill,version:'2',readOnly:true});
   return Response.json(skill);
  });
  vi.stubGlobal('fetch',fetch);
  const downloads:string[]=[];
  const click=vi.spyOn(HTMLAnchorElement.prototype,'click').mockImplementation(function(this:HTMLAnchorElement){
   downloads.push(this.download);
  });
  const blobs:Blob[]=[];
  vi.stubGlobal('URL',class extends URL {
   static createObjectURL(blob:Blob){blobs.push(blob);return 'blob:skill-zip';}
   static revokeObjectURL(){}
  });
  try{
   await openDetail();
   await flush(()=>button('导出 ZIP').click());
   await act(async()=>{await vi.waitFor(()=>expect(downloads).toEqual(['当前名称.zip']));});
   await flush(()=>button('版本记录').click());
   await flush();
   await flush(()=>dialogAction('查看').click());
   await flush(()=>button('导出 ZIP').click());
   await act(async()=>{await vi.waitFor(()=>expect(downloads).toEqual(['当前名称.zip','历史名称.zip']));});
   expect(blobs.map(blob=>blob.type)).toEqual(['application/zip','application/zip']);
   expect(fetch.mock.calls.map(([url])=>String(url)).filter(url=>url.endsWith('/export')))
    .toEqual(['/api/skill-workspaces/'+id+'/export','/api/skill-workspaces/'+id+'/versions/2/export']);
  }finally{click.mockRestore();}
 });
 it('publishes a saved draft from the header and returns to the filtered list only on request',async()=>{
  const fetch=publicationFixture();
  await openDetail();
  expect(button('发布').closest('.rw-workspace-header')).toBeTruthy();
  expect(button('编辑').nextElementSibling).toBe(button('保存'));
  expect(button('保存').disabled).toBe(true);
  expect(button('保存').nextElementSibling).toBe(button('发布'));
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
  expect(button('取消').disabled).toBe(false);
  await renameSkill('继续修改');
  await flush(()=>button('保存').click());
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
  expect(host.querySelector('[aria-label="修改 Skill 名称"]')).toBeNull();
  expect(host.querySelector('textarea[aria-label="摘要"]')).toMatchObject({readOnly:true});
 });
 it('does not offer edit or publish without edit permission',async()=>{
  vi.stubGlobal('fetch',async()=>Response.json({...skill,canEdit:false}));
  await openDetail();
  expect(button('版本记录')).toBeTruthy();
  expect(()=>button('编辑')).toThrow('button missing');
  expect(host.querySelector('[aria-label="修改 Skill 名称"]')).toBeNull();
  expect(host.querySelector('textarea[aria-label="摘要"]')).toMatchObject({readOnly:true});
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
  await renameSkill('临时改名');
  await flush(()=>button('取消').click());
  await flush(()=>dialogAction('继续编辑').click());
  expect(host.querySelector('.rw-skill-identity h1')?.textContent).toBe('临时改名');
  expect(host.querySelector('input[aria-label="Skill 名称"]')).toBeNull();
  expect(button('保存').disabled).toBe(false);
  await flush(()=>button('取消').click());
  await flush(()=>dialogAction('放弃修改并离开').click());
  expect(host.querySelector('.rw-skill-identity h1')?.textContent).toBe(skill.name);
  expect(host.querySelector('input[aria-label="Skill 名称"]')).toBeNull();
  await flush(()=>button('编辑').click());
  await flush(()=>button('examples/a.json').click());
  expect(host.querySelector('textarea[aria-label="编辑 examples/a.json"]')).toMatchObject({value:'{"count":1}'});
  await flush(()=>button('取消').click());
  expect(document.querySelector('[role="dialog"]')).toBeNull();
  expect(button('编辑')).toBeTruthy();
  expect(fetch.mock.calls.some(([,i])=>i?.method)).toBe(false);
 });
 const skill:SkillWorkspaceDetail={id,name:'自己的技能',description:'',draftRevision:'5',basePublishedRevision:'3',publishedRevision:'3',contentDigest:digest,status:'modified',canEdit:true,limits:{maxFiles:128,maxFileBytes:1048576,maxTotalBytes:2097152,maxImportBytes:3200000},capabilities:{binaryUpload:true,zipImport:true,staticPython:'not_configured',scriptExecution:false,runtimeAttachments:false},files:[textFile('SKILL.md','# 用途'),textFile('examples/a.json','{"count":1}')]};
 function fixture(fail=false){let current=structuredClone(skill);return vi.fn(async(input:RequestInfo|URL,init?:RequestInit)=>{const url=new URL(String(input),'http://studio.test');let value:unknown;if(url.pathname==='/api/skill-workspaces')value={items:[],total:0,page:1,pageSize:12,limits:skill.limits,capabilities:skill.capabilities};else if(init?.method==='PUT'){if(fail)return new Response(JSON.stringify({code:'SKILL_DRAFT_VERSION_CONFLICT',message:'草稿已被其他人修改'}),{status:409});const doc=JSON.parse(init.body as string);current={...current,...doc,draftRevision:'6',contentDigest:'b'.repeat(64)};value={id,draftRevision:'6',contentDigest:current.contentDigest,status:'modified'};}else value=current;return new Response(JSON.stringify(value),{headers:{'Content-Type':'application/json'}});});}
 async function edit(){window.history.replaceState(null,'','/skills?resource='+id);await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));await flush();await flush(()=>button('编辑').click());await flush(()=>button('examples/a.json').click());await flush();const input=host.querySelector('textarea[aria-label="编辑 examples/a.json"]') as HTMLTextAreaElement;expect(input).toBeTruthy();await flush(()=>{Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(input,'{"count":0}');input.dispatchEvent(new Event('input',{bubbles:true}));});return input;}
 it('saving stays on the same selected file and does not publish a version',async()=>{const fetch=fixture();vi.stubGlobal('fetch',fetch);const input=await edit();await flush(()=>button('保存').click());await flush();expect(host.querySelector('textarea[aria-label="编辑 examples/a.json"]')).toBe(input);expect(input.value).toBe('{"count":0}');expect(`${location.pathname}${location.search}`).toBe('/skills?resource='+id);expect(host.textContent).toContain('草稿已保存');const writes=fetch.mock.calls.filter(([,init])=>init?.method==='PUT');expect(writes).toHaveLength(1);expect(JSON.parse(writes[0][1]!.body as string)).toMatchObject({expectedRevision:'5'});expect(fetch.mock.calls.some(([url])=>String(url).endsWith('/publish'))).toBe(false);});
 it('a save conflict retains the selected file and all input for correction',async()=>{vi.stubGlobal('fetch',fixture(true));const input=await edit();await flush(()=>button('保存').click());await flush();expect(host.querySelector('textarea[aria-label="编辑 examples/a.json"]')).toBe(input);expect(input.value).toBe('{"count":0}');expect(host.textContent).toContain('草稿已被其他人修改');expect(button('保存').disabled).toBe(false);expect(`${location.pathname}${location.search}`).toBe('/skills?resource='+id);});
 it('keeps editing actions in the header and blocks publishing even a clean draft during editing',async()=>{
  const fetch=fixture();
  vi.stubGlobal('fetch',fetch);
  await openDetail();
  const header=host.querySelector('.rw-workspace-header')!;
  const title=header.querySelector('h1');
  const save=button('保存'),publish=button('发布');
  expect(save.querySelector('svg')).toBeNull();
  expect(save.disabled).toBe(true);
  expect(host.querySelector('.rw-code-footer')?.textContent).toMatch(/^\d+ 行 · UTF-8$/);
  expect(button('发布').disabled).toBe(false);
  expect(host.querySelector('.rw-skill-limits')?.textContent).toContain('暂未提供');
  await flush(()=>button('examples/a.json').click());
  const editor=host.querySelector('[aria-label="编辑 examples/a.json"]');
  expect(editor).toBeTruthy();
  await flush(()=>button('编辑').click());
  expect(header.querySelector('h1')).toBe(title);
  expect(header.querySelector('.rw-title-input')).toBeNull();
  expect(button('取消').nextElementSibling).toBe(save);
  expect(save.nextElementSibling).toBe(publish);
  expect(header.querySelector('.rw-skill-actions')?.textContent).toBe('取消保存发布');
  expect(host.querySelector('.rw-code-footer')?.textContent).toMatch(/^\d+ 行 · UTF-8$/);
  expect(button('保存').classList.contains('primary')).toBe(true);
  expect(button('保存').disabled).toBe(true);
  expect(button('发布').disabled).toBe(true);
  expect(host.querySelector('.rw-workspace-footer, [aria-label="Skill 校验结果"]')).toBeNull();
  for(const name of ['校验','格式化'])expect(()=>button(name)).toThrow('button missing');
  await flush(()=>button('发布').click());
  expect(document.querySelector('[role="dialog"]')).toBeNull();
  await flush(()=>button('取消').click());
  expect(button('发布').disabled).toBe(false);
  expect(host.querySelector('[aria-label="编辑 examples/a.json"]')).toBe(editor);
  expect(fetch.mock.calls.some(([,init])=>init?.method)).toBe(false);
 });
 it('opens a plain SKILL.md for new Skills even when an old deep link specifies a kind',async()=>{
  const fetch=vi.fn(async()=>Response.json({items:[],status:'not_configured'}));
  vi.stubGlobal('fetch',fetch);
  window.history.replaceState(null,'','/skills?resource=new&kind=script');
  await flush(()=>root.render(createElement(QueryClientProvider,{client},createElement(SkillsPage))));
  await flush();await flush();
  expect(host.querySelector('[aria-label="当前 Skill 文件"]')?.textContent).toBe('SKILL.md');
  expect(host.querySelector('[aria-label="Python 版本"]')).toBeNull();
  expect(()=>button('运行设置')).toThrow('button missing');
  expect(host.querySelector('.rw-skill-identity input[aria-label="Skill 名称"]')).toBeTruthy();
  expect(fetch).not.toHaveBeenCalled();
 });
 const withFiles:SkillWorkspaceDetail={...skill,policyVersionId:'old-policy',entrypoint:'main.py',pythonTarget:'py311',
  files:[textFile('SKILL.md','说明'),textFile('main.py','pass'),textFile('helpers/total.py','print(1)')]};
 it('does not require an execution environment or script selection to publish',async()=>{
  const fetch=vi.fn(async(input:RequestInfo|URL)=>String(input).endsWith('/policies')
   ?Response.json({items:[],status:'not_configured'}):Response.json(withFiles));
  vi.stubGlobal('fetch',fetch);
  await openDetail();
  expect(fetch.mock.calls.some(([url])=>String(url).endsWith('/policies'))).toBe(false);
  expect(button('发布').disabled).toBe(false);
  expect(()=>button('运行设置')).toThrow('button missing');
  expect(document.body.textContent).not.toContain('old-policy');
  expect(fetch.mock.calls.some(([url])=>String(url).endsWith('/policies'))).toBe(false);
 });
 it('keeps legacy execution settings out of saved documents and handles publication errors',async()=>{
  let current=withFiles;
  const fetch=vi.fn(async(input:RequestInfo|URL,init?:RequestInit)=>{
   const path=new URL(String(input),'http://studio.test').pathname;
   if(init?.method==='PUT'){current={...current,...JSON.parse(String(init.body)),draftRevision:'6',contentDigest:'d'.repeat(64)};return Response.json({id,draftRevision:'6'});}
   if(path.endsWith('/publish'))return Response.json({message:'旧版处理提示',code:'SKILL_SCRIPT_NOT_APPROVED'},{status:403});
   return Response.json(current);
  });
  vi.stubGlobal('fetch',fetch);
  await openDetail();
  expect(button('发布').disabled).toBe(false);
  await flush(()=>button('编辑').click());
  await renameSkill('测试新名称');
  await flush(()=>button('保存').click());await flush();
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
