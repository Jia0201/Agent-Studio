import {createElement} from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {afterEach,describe,expect,it,vi} from 'vitest';
import type {McpJson,McpSchema,McpWorkspaceDetail} from '@agent-studio/contracts/mcp/workspace';
import {ApiError} from '@/shared/api/client';
import {skillErrorText,soleDraftPolicy} from '@/features/resources/lib/skillExecution';
import {SchemaDefinition,SchemaForm} from '@/features/resources/SchemaForm';
import {McpWorkspaceView} from '@/features/resources/McpWorkspaceView';
import {ResourceDirectory} from '@/features/resources/ResourceDirectory';
import {bytesToBase64,draftDocument,fileBytes,filePathConflict,readText,textFile,validFilePath} from '@/features/resources/lib/skillFiles';
import {validateArguments} from '@/features/resources/lib/schemaValues';
import * as mcp from '@/features/resources/api/mcpApi';
import * as skills from '@/features/resources/api/skillApi';
const noop=()=>undefined;
afterEach(()=>vi.unstubAllGlobals());
describe('Skill sandbox selection and actionable errors',()=>{
 it('requires an explicit draft capability and a single choice',()=>{
  const policy={id:'one',name:'默认沙箱',timeoutSeconds:20};
  expect(soleDraftPolicy([])).toBeUndefined();
  expect(soleDraftPolicy([policy])).toBeUndefined();
  expect(soleDraftPolicy([{...policy,draftExecution:true},{...policy,id:'two'}])).toBeUndefined();
  expect(soleDraftPolicy([{...policy,draftExecution:true}])).toBe('one');
 });
 it.each([
  ['SKILL_DRAFT_EXECUTION_NOT_AUTHORIZED','选择支持草稿调试的环境'],
  ['SANDBOX_POLICY_NOT_APPROVED','当前空间的有效执行环境'],
  ['SANDBOX_RUNTIME_NOT_AVAILABLE','可以先保存草稿'],
  ['SKILL_DRAFT_HASH_MISMATCH','重新读取当前草稿'],
  ['SKILL_RESOURCE_HASH_MISMATCH','核对当前版本和原请求结果'],
  ['SKILL_VALIDATION_FAILED','点击「校验」'],
  ['SKILL_DRAFT_VERSION_CONFLICT','保留本次修改'],
 ])('explains %s without exposing stale server instructions',(code,action)=>{
  const message=skillErrorText(new ApiError('旧版处理提示',409,code));
  expect(message).toContain(action);
  expect(message).not.toContain(code);
  expect(message).not.toContain('旧版处理提示');
 });
 it('preserves real access denials',()=>{
  expect(skillErrorText(new ApiError('无权访问当前空间',403,'FORBIDDEN'))).toBe('无权访问当前空间');
 });
});
describe('Skill files remain immutable in old versions; editing is text-only',()=>{
 it('UTF-8 survives Base64 roundtrip including emoji',()=>{const file=textFile('SKILL.md','说明\n🙂 0 false');expect(readText(file)).toBe('说明\n🙂 0 false');expect(file.sha256).toBeUndefined();});
 it('binary bytes are preserved and never decoded as text',()=>{const raw=new Uint8Array([0,255,160,42]);const file={path:'examples/sample.bin',contentBase64:bytesToBase64(raw)};expect(readText(file)).toBeNull();expect(fileBytes(file)).toEqual(raw);});
 it('a malformed UTF-8 text file remains a download, not corrupted editor content',()=>{expect(readText({path:'examples/broken.md',contentBase64:bytesToBase64(new Uint8Array([255]))})).toBeNull();});
 it.each(['/etc/passwd','../file','a/../b','a//b','.env','a/.private','a\\b','C:file','a/./b'])('rejects invalid file path %s',path=>expect(validFilePath(path)).toBe(false));
 it('validates directory/file collisions and rename exclusions',()=>{const files=[textFile('SKILL.md',''),textFile('examples/a.json','{}')];expect(filePathConflict('examples',files)).toBe(true);expect(filePathConflict('examples/a.json',files,'examples/a.json')).toBe(false);expect(validFilePath('examples/中文🙂.json')).toBe(true);});
 it('draft save removes old file hashes after edits and retains fixed execution configuration',()=>{const doc=draftDocument({name:'原名',description:'',skillType:'script',policyVersionId:'fixed-policy',pythonTarget:'py311',entrypoint:'main.py',files:[{...textFile('main.py','print(0)'),sha256:'old',size:8}]});expect(doc.files[0]).not.toHaveProperty('sha256');expect(doc.policyVersionId).toBe('fixed-policy');expect(doc.entrypoint).toBe('main.py');});
});
describe('MCP argument presence and upstream schemas',()=>{
 const schema:McpSchema={type:'object',properties:{count:{type:'number'},ok:{type:'boolean'},text:{type:'string'},nested:{type:'object',properties:{ids:{type:'array',items:{type:'integer'}}},required:['ids']}},required:['count','ok','text','nested']};
 it('does not drop 0, false, an explicit empty string, or nested arrays',()=>{expect(validateArguments(schema,{count:0,ok:false,text:'',nested:{ids:[0,1]}})).toEqual([]);});
 it('required and nullable have distinct meanings',()=>{const nullable:McpSchema={type:'object',properties:{remark:{type:['string','null']}},required:['remark']};expect(validateArguments(nullable,{})).toEqual(['$.remark：必填']);expect(validateArguments(nullable,{remark:null})).toEqual([]);expect(validateArguments(schema,{count:null,ok:false,text:'',nested:{ids:[]}})).toContain('$.count：不允许 null');});
 it('reports nested type failures without coercing them',()=>{expect(validateArguments(schema,{count:0,ok:false,text:'',nested:{ids:['0']}})).toContain('$.nested.ids[0]：应为 integer');});
 it('a declared default is not inserted into the request',()=>{const values={};validateArguments({type:'object',properties:{count:{type:'number',default:5}}},values);expect(values).toEqual({});});
 it('read-only upstream schema offers no required/type/delete controls',()=>{const html=renderToStaticMarkup(createElement(SchemaDefinition,{schema,readOnly:true,onChange:noop}));expect(html).toContain('必填');expect(html).not.toContain('aria-label="count 必填"');expect(html).not.toContain('删除参数');expect(html.toLowerCase()).toContain('readonly');});
 it('form renders actual zero/false and keeps optional disclosure separate',()=>{const html=renderToStaticMarkup(createElement(SchemaForm,{schema:{...schema,properties:{...(schema.properties as Record<string,McpJson>),optional:{type:'string'}}},value:{count:0,ok:false,text:'',nested:{ids:[]}},onChange:noop,onInvalid:noop}));expect(html).toContain('value="0"');expect(html).toContain('false');expect(html).toContain('可选参数');expect(html).toContain('$.nested');});
});
describe('management adapters use the published contracts, not browser-only simulations',()=>{
 const intercept=(body:unknown={},status=200)=>{const fetch=vi.fn(async(_input:RequestInfo|URL,_init?:RequestInit)=>new Response(JSON.stringify(body),{status,headers:{'Content-Type':'application/json'}}));vi.stubGlobal('fetch',fetch);return fetch;};
 it('MCP list uses complete server-side filters and pagination, with no all sentinel sent to server',async()=>{const fetch=intercept();await mcp.listMcp('订单','all','all',3,12);const path=String(fetch.mock.calls[0][0]);expect(path).toContain('/api/studio/mcp-workspaces?');const q=new URL(path,'https://studio.test').searchParams;expect(q.get('sourceType')).toBe('');expect(q.get('status')).toBe('');expect(q.get('page')).toBe('3');expect(q.get('search')).toBe('订单');});
 it('MCP saves a fixed string revision using If-Match and a caller-owned idempotency key',async()=>{const fetch=intercept();await mcp.saveMcp('id',{name:'目录',sourceType:'remote_mcp',tools:[]},'9007199254740993','same-key');const init=fetch.mock.calls[0][1] as RequestInit;expect(init.method).toBe('PATCH');expect(new Headers(init.headers).get('If-Match')).toBe('9007199254740993');expect(new Headers(init.headers).get('Idempotency-Key')).toBe('same-key');});
 it('tool tests preserve meaningful falsy inputs',async()=>{const fetch=intercept();await mcp.testMcp('id','1','lookup',{n:0,ok:false,text:''},'key');const body=JSON.parse((fetch.mock.calls[0][1] as RequestInit).body as string);expect(body.arguments).toEqual({n:0,ok:false,text:''});expect(body.expectedRevision).toBe('1');});
 it('unknown tests are reconciled with a GET of the original key, without dispatch',async()=>{const fetch=intercept({operationId:'op',state:'unknown'});await mcp.reconcileTest('id','original-key');expect(fetch).toHaveBeenCalledTimes(1);expect(String(fetch.mock.calls[0][0])).toContain('requestKey=original-key');expect((fetch.mock.calls[0][1] as RequestInit)?.method).toBeUndefined();});
 it('unknown result keeps operationId on the error for a read-only follow-up',async()=>{intercept({error:'TOOL_RESULT_UNKNOWN',operationId:'old-operation',state:'unknown'},409);try{await mcp.testMcp('id','1','lookup',{},'key');throw new Error('must fail');}catch(cause){expect(cause).toBeInstanceOf(ApiError);expect((cause as ApiError).details?.operationId).toBe('old-operation');expect((cause as ApiError).code).toBe('TOOL_RESULT_UNKNOWN');}});
 it('first edit of an old published Skill carries both draft and base published revisions',async()=>{const fetch=intercept();await skills.saveSkill('id',{name:'old',description:'',skillType:'instruction',files:[]},'0','key','9007199254740993');expect(JSON.parse((fetch.mock.calls[0][1] as RequestInit).body as string)).toMatchObject({expectedRevision:'0',basePublishedRevision:'9007199254740993'});});
 it('Skill draft saves and publication use different endpoints and payloads',async()=>{const fetch=intercept();await skills.saveSkill('id',{name:'draft',description:'',skillType:'script',files:[]},'7','save-key');await skills.publishSkill('id','8','fixed-digest','publish-key');expect(fetch.mock.calls[0][0]).toBe('/api/skill-workspaces/id');expect((fetch.mock.calls[0][1] as RequestInit).method).toBe('PUT');expect(fetch.mock.calls[1][0]).toBe('/api/skill-workspaces/id/publish');expect(JSON.parse((fetch.mock.calls[1][1] as RequestInit).body as string)).toEqual({expectedRevision:'8',contentDigest:'fixed-digest'});});
 it('MCP export uses server-generated credential-free templates',async()=>{const fetch=intercept();await mcp.exportMcp('id');expect(fetch.mock.calls[0][0]).toBe('/api/studio/mcp-workspaces/id/export');});
});
describe('SSR structure only; these assertions are not browser visual acceptance',()=>{
 it('directory has one toolbar, no title row, and real source-provided counts',()=>{const html=renderToStaticMarkup(createElement(ResourceDirectory,{label:'Skills',items:[{id:'one',name:'真实名称',status:'草稿',subtitle:'指令型',icon:null}],total:25,page:2,pageSize:12,search:'',onSearch:noop,onPage:noop,onPageSize:noop,onOpen:noop,loading:false,onRetry:noop,actions:createElement('button',{},'新建 Skill')}));expect(html.match(/rw-toolbar/g)).toHaveLength(1);expect(html).not.toContain('<h1');expect(html).toContain('共 25 项');expect(html).toContain('真实名称');expect(html).not.toContain('保存状态不代表');});
 it('remote tools retain upstream schemas and do not claim an untested tool is healthy',()=>{const detail={workspace:{id:'id',name:'订单',sourceType:'remote_mcp',status:'draft',publishedVersion:null,toolsEnabled:1,updatedAt:'2026-11-01T00:00:00Z',connection:{status:'not_checked',outdated:false,configurationDigest:'fixed'}},draft:{revision:'1',configuration:{name:'订单',sourceType:'remote_mcp',tools:[{name:'lookup',enabled:true}]},configurationDigest:'fixed'},catalog:{hash:'catalog',configurationDigest:'fixed',tools:[{name:'lookup',inputSchema:{type:'object',properties:{id:{type:'string'}},required:['id']}}]},publication:null,capabilities:{create:true,edit:true,test:true,discover:true,publish:true,saveExample:true,generateOutput:true,applyOutput:true},limits:{maxTools:32,maxMappings:64,maxArgumentsBytes:65536,maxExampleBytes:65536}} satisfies McpWorkspaceDetail;const html=renderToStaticMarkup(createElement(McpWorkspaceView,{configuration:detail.draft.configuration,detail,catalog:detail.catalog,selected:'lookup',onSelect:noop,onBack:noop,onSave:noop,onChange:noop,onDiscover:noop,onTest:noop,onExample:noop,onGenerate:noop,onCandidateApply:noop,onCandidateClose:noop,onVersions:noop,onExport:noop,onPublish:noop,busy:false,dirty:false,unknown:false,unknownTest:false,error:'',message:'',receipt:null,history:[],onReadOperation:noop,candidate:null,onEdit:noop,credentials:[],onInvalidConfiguration:noop}));expect(html).toContain('MCP 配置与调试');expect(html).toContain('上游定义只读');expect(html).toContain('未检测');expect(html).not.toContain('所有工具正常');expect(html).not.toContain('取消必填');});
});
