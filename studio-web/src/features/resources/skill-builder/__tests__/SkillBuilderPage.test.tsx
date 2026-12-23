// @vitest-environment jsdom
import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {File as NodeFile} from 'node:buffer';
import {readFileSync} from 'node:fs';
import type {SkillBuilderReply, SkillDocument, SkillPreviewPatch, SkillWorkspaceDetail} from '@agent-studio/contracts/skill-workspace';
import {SkillsPage} from '../../SkillsPage';
import {textFile} from '../../lib/skillFiles';
import SkillBuilderPage from '../SkillBuilderPage';

const fixture: {stream:SkillBuilderReply; previewPatches:SkillPreviewPatch[]; invalidPatches:unknown[]} =
  JSON.parse(readFileSync('../studio-contracts/fixtures/skill-builder.json','utf8'));
const id = '10000000-0000-4000-9000-000000000002';
const model = '10000000-0000-4000-9000-000000000001';
const doc: SkillDocument = {name:'订单检查', description:'检查金额', files:[textFile('SKILL.md', '# 校验\n检查金额')]};
const source: SkillWorkspaceDetail = {...doc, id, draftRevision:'0', publishedRevision:'2', basePublishedRevision:'2',
  contentDigest:'a'.repeat(64), status:'published', canEdit:true, files:[textFile('SKILL.md', '# 校验\n读取金额')],
  limits:{maxFiles:128, maxFileBytes:1048576,maxTotalBytes:2097152,maxImportBytes:3200000},
  capabilities:{binaryUpload:true,zipImport:true,scriptExecution:true,staticPython:'configured',runtimeAttachments:true}};

let host: HTMLDivElement, root: Root, client: QueryClient;
const navigate = vi.fn();
const writes: {url:string; method:string; body:any; key:string}[] = [];
const reads: string[] = [];
let current: SkillWorkspaceDetail;
let candidate: SkillDocument;
let interrupt = '', fail = '', ask = false, scratch = false, invalid = false, configured = true;
let stream: ReadableStreamDefaultController<Uint8Array> | undefined, streaming = false;
const skills = '/api/skill-workspaces', generate = '/api/skill-builder/generate';
const json = (value:unknown) => Response.json(value);

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  vi.stubGlobal('File', NodeFile);
  vi.stubGlobal('ResizeObserver', class {observe() {} unobserve() {} disconnect() {}});
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({defaultOptions:{queries:{retry:false, gcTime:0}}});
  navigate.mockReset();
  current = structuredClone(source);
  candidate = structuredClone(doc);
  writes.length = reads.length = 0;
  interrupt = fail = '';
  ask = scratch = invalid = streaming = false;
  configured = true; stream = undefined;
  window.history.replaceState(null,'','/skills');
  const receipts = new Map<string,unknown>();
  vi.stubGlobal('fetch',vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const url = new URL(String(input),'https://fixture.test').pathname;
    if (!init.method || init.method === 'GET') {
      reads.push(String(input));
      if (url === skills) return json({items:[current],total:1,limits:current.limits});
      if (url === skills + '/' + id) return json(current);
      if (url === '/api/agent-builder/sessions') return json({models:[{id:model, name:'测试模型',model:'chat'}],defaultDeploymentId:model});
      if (url === '/api/agent-sandbox/policies') return json(configured
        ? {status:'configured',items:[{id:'policy',name:'隔离环境',timeoutSeconds:20,draftExecution:scratch}]}
        : {status:'not_configured',items:[]});
      const key = url.split('/').at(-1)!;
      return receipts.has(key) ? json(receipts.get(key)) : Response.json({code:'SKILL_RECEIPT_MISSING'}, {status:404});
    }
    const key = new Headers(init.headers).get('Idempotency-Key') ?? '';
    const body = JSON.parse(String(init.body));
    writes.push({url,method:init.method,body,key});
    if (fail === url && url.endsWith('/sandbox-preview')) return Response.json({error:'SKILL_PREVIEW_SCRIPT_FAILED'}, {status:422});
    if (fail === url) return Response.json({code:'SKILL_DRAFT_VERSION_CONFLICT'}, {status:409});
    let result: unknown;
    if (url === generate && streaming) {
      expect(new Headers(init.headers).get('Accept')).toBe('text/event-stream');
      return new Response(new ReadableStream<Uint8Array>({start(c){stream=c;}}),{headers:{'Content-Type':'text/event-stream'}});
    }
    if (url.endsWith('sandbox-preview/validate')) return json({valid:!invalid, contentDigest:'d'.repeat(64),
      packageHash:'c'.repeat(64),issues:invalid ? [{path:'main.py',line:1,rule:'F821',severity:'error',message:'未定义变量'}] : []});
    if (url.endsWith('/sandbox-preview')) result = {status:'succeeded',operationId:key,
      packageHash:'c'.repeat(64),contentDigest:'d'.repeat(64),output:'当前结果 ' + body.input.total};
    else if (url === generate) result = ask ? {requestKey:key,reply:'请补充金额范围'} : {requestKey:key,reply:'已补充金额检查',document:candidate};
    else if (url === skills || url === skills + '/' + id) result = current = {...current,...body,draftRevision:'1',contentDigest:'b'.repeat(64),status:'modified'};
    else if (url.endsWith('/validate')) return json({valid:true,issues:[],contentDigest:current.contentDigest,runtimeVerified:false});
    else if (url.endsWith('/publish')) {
      current = {...current, draftRevision:'2',publishedRevision:'3',status:'published'};
      result = {...current, version:'3',versionId:'v3'};
    }
    else throw Error('unexpected test request');
    receipts.set(key,result);
    if (url === interrupt) throw new TypeError('network failed');
    return json(result);
  }));
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  vi.unstubAllGlobals();
});
async function flush(action?:()=>void) {
  await act(async () => {action?.(); await new Promise(resolve => setTimeout(resolve,20));});
}
async function mount(list = false) {
  await flush(() => root.render(<QueryClientProvider client={client}>
    {list ? <SkillsPage/> : <SkillBuilderPage onHref={navigate}/>}
  </QueryClientProvider>));
  await flush();
}
function button(label:string) {
  const result = Array.from(document.querySelectorAll('button')).find(el => (el.getAttribute('aria-label') ?? el.textContent?.trim()) === label);
  if (!result) throw new Error('missing button ' + label);
  return result;
}
async function click(label:string) {await flush(() => button(label).click());}
async function fill(value:string,label = 'Skill 需求') {
  const textarea = host.querySelector('textarea[aria-label="' + label + '"]')!;
  await flush(() => {
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(textarea,value);
    textarea.dispatchEvent(new Event('input',{bubbles:true}));
  });
}
async function existing() {
  await click('优化已有 Skill');
  await flush();
  await flush(() => host.querySelector<HTMLButtonElement>('.sb-picker>div button')!.click());
}
async function create() {
  await fill('按物料创建');
  await click('一键创建 Skill');
}
function pushEvent(frame: unknown) {
  const bytes = new TextEncoder().encode('data: ' + JSON.stringify(frame) + '\r\n\r\n');
  for (let i=0;i<bytes.length;i+=2) stream!.enqueue(bytes.slice(i,i+2));
}
function pushPreview(patch:unknown) {pushEvent({type:'preview',patch});}
function pushUntilReply() {
  for (const record of fixture.stream.records!) {
    if (record.step==='reply') break;
    pushEvent({type:'progress',record});
  }
}
function scriptDoc() {
  candidate = {...doc,
    files:[...doc.files,textFile('main.py','print(STUDIO_INPUT.get("total"))')]};
}
async function chooseTrial() {
  await flush();
  for (const [label,choice] of [['试跑脚本','main.py'],['执行环境','隔离环境']]) {
    expect(button('在沙箱运行').disabled).toBe(true);
    expect(button(label).disabled).toBe(false);
    await act(async()=>button(label).click());
    const options = document.querySelectorAll<HTMLElement>('[role="listbox"][aria-label="'+label+'选项"] [role="option"]');
    const option = [...options].find(node=>node.textContent?.includes(choice));
    expect(option, '未找到选项 ' + choice).toBeDefined();
    await act(async()=>option!.click());
    await flush();
  }
  expect(button('在沙箱运行').disabled).toBe(false);
}
describe('Skill assistant', () => {
  it('优化已有 Skill 请求默认首页，短列表也保留独立的底部分页栏', async () => {
    await mount();
    await click('优化已有 Skill');
    await flush();
    const request = reads.find(url => url.startsWith(skills + '?'));
    expect(request).toBeDefined();
    const params = new URL(request!, 'https://fixture.test').searchParams;
    expect(params.has('type')).toBe(false);
    expect(params.get('page')).toBe('1');
    expect(params.get('pageSize')).toBe('12');
    const pager = host.querySelector('.sb-picker-results + .directory-pagination');
    expect(pager?.textContent).toContain('共 1 项');
    expect(button('已有 Skill下一页').disabled).toBe(true);
  });

  it('keeps observed steps after a confirmed failure but drops partial files and text',async () => {
    await mount();streaming = true;await create();
    await flush(() => {
      pushUntilReply();
      pushEvent({type:'delta',text:'未确认的回复'});
      pushPreview(fixture.previewPatches[1]);
      pushEvent({type:'error',status:502,error:'BUILDER_SANDBOX_EXECUTION_FAILED'});
      stream!.close();
    });
    expect(host.querySelector('.ab-records')?.textContent).toContain('已受理需求');
    expect(host.textContent).toContain('本轮未应用修改');
    expect(host.textContent).not.toContain('未确认的回复');
    expect(host.querySelector('.sb-live-preview')).toBeNull();
    expect(button('发送要求').disabled).toBe(false);
    expect(writes).toHaveLength(1);
  });
  it('switches immediately, displays live records and split UTF-8 until a matching final receipt',async () => {
    await mount();streaming = true;await create();
    expect(host.querySelector('.sb-chat')).toBeTruthy();
    expect(host.querySelector('.sb-start')).toBeNull();
    expect(host.querySelector('.sb-user')?.textContent).toBe('按物料创建');
    expect(host.querySelector('.sb-chat header')?.textContent).toContain('创建助手 · 测试模型');
    expect(host.querySelector('.sb-chat .ab-assistant .studio-brand-mark')).toBeTruthy();
    expect(host.querySelector('.ab-records')).toBeNull();
    expect(host.textContent).not.toContain('已受理需求');
    expect(host.textContent).not.toContain('确认保存草稿');
    const [accepted,...rest] = fixture.stream.records!;
    const records = [accepted,{step:'context',at:accepted.at,materials:0,files:0},...rest];
    const replyIndex = records.findIndex(r=>r.step==='reply');
    await flush(()=>records.slice(0,2).forEach(record=>pushEvent({type:'progress',record})));
    expect(host.querySelector('.ab-records[open]')?.textContent).toContain('物料 0 份 · 文件 0 个');
    expect(host.textContent).toContain('收到，我会先核对需求和物料。');
    expect(host.textContent).not.toContain('已调用模型');
    await flush(()=> {
      for(const record of records.slice(2,replyIndex)) pushEvent({type:'progress',record});
      pushEvent({type:'delta',text:'正在整理'});
    });
    expect(host.textContent).toContain('正在整理');
    expect(host.textContent).toContain('已调用文本写入工具');
    expect(host.textContent).not.toContain('确认保存草稿');
    await flush(()=> {
      pushEvent({type:'delta',text:'订单'});
      for(const record of records.slice(replyIndex)) pushEvent({type:'progress',record});
      pushEvent({type:'done',result:{requestKey:writes[0].key,reply:'正在整理订单',document:doc,records,
        runner:'harness',environment:'execution',tools:['studio_write_text'],runId:id,
        generatedFiles:[{id:model,name:'报告.md',size:5,sha256:'d'.repeat(64)}]}});
    });
    expect(host.textContent).toContain('正在整理订单');
    expect(host.querySelector('.ab-records[open]')).toBeNull();
    expect(host.querySelector('.ab-records footer')?.textContent).toContain('studio_write_text');
    expect(host.querySelector('.sb-summary')?.textContent).toContain('名称 → 订单检查');
    expect(host.querySelector('.sb-produced')?.textContent).toContain('SKILL.md');
    expect(button('下载生成文件 报告.md')).toBeTruthy();
    expect(button('确认保存草稿').disabled).toBe(false);
    streaming=false;
    await fill('继续修改');await click('发送要求');
    expect(writes[1].body.history).toEqual([{input:'按物料创建',reply:'正在整理订单'}]);
    expect(writes.every(w=>w.url===generate)).toBe(true);
  });
  it('renders growing files as read-only text and drops them when the verified receipt only asks a question',async () => {
    await mount(); streaming = true; await create();
    const [name,first,last] = fixture.previewPatches;
    const live = () => host.querySelector('.sb-live-preview');
    await flush(()=>{pushUntilReply(); pushPreview(name); pushPreview(first);});
    expect(live()?.textContent).toContain('时间提取');
    expect(live()?.querySelector('pre')?.textContent).toBe('# 时间');
    expect(live()?.textContent).toContain('接收中');
    await flush(()=>pushPreview(last));
    expect(live()?.querySelector('pre')?.textContent).toBe('# 时间提取');
    expect(live()?.textContent).toContain('内容已接收');
    const text = '<strong>纯文本</strong>';
    await flush(()=>pushPreview({path:'examples/input.txt',text,complete:true}));
    expect(live()?.querySelector('pre')?.textContent).toBe(text);
    expect(live()?.querySelector('pre strong')).toBeNull();
    expect(live()?.querySelector('textarea,input,[contenteditable=true],a[download]')).toBeNull();
    expect(host.querySelector('[aria-label^="下载"]')).toBeNull();
    expect(host.textContent).not.toContain('确认保存草稿');
    expect(button('发送要求').disabled).toBe(true);
    await flush(()=>{
      const records = fixture.stream.records!;
      for (const record of records.slice(records.findIndex(r=>r.step==='reply'))) pushEvent({type:'progress',record});
      pushEvent({type:'done',result:{...fixture.stream,requestKey:writes[0].key,reply:'请补充时区'}});
    });
    expect(live()).toBeNull();
    expect(host.querySelector('.skill-preview,.sb-summary')).toBeNull();
    expect(host.textContent).toContain('请补充时区');
    expect(writes.map(w=>w.url)).toEqual([generate]);
  });
  it('keeps the last verified files when switching panes or receiving a malformed patch',async () => {
    await mount(); await create(); streaming=true;
    await fill('提取时间'); await click('发送要求');
    await flush(()=>{pushUntilReply(); fixture.previewPatches.forEach(pushPreview);});
    expect(host.querySelector('.sb-live-preview pre')?.textContent).toBe('# 时间提取');
    await click('原文件');
    expect(host.querySelector('.sb-live-preview')).toBeNull();
    expect(host.querySelector('.skill-preview pre')?.textContent).toBe('# 校验\n检查金额');
    await click('确认保存草稿');
    expect(writes.map(w=>w.url)).toEqual([generate,generate]);
    await click('实时预览');
    expect(host.querySelector('.sb-live-preview pre')?.textContent).toBe('# 时间提取');
    await flush(()=>pushPreview(fixture.invalidPatches[0]));
    expect(host.querySelector('.sb-live-preview')).toBeNull();
    expect(host.querySelector('.skill-preview pre')?.textContent).toBe('# 校验\n检查金额');
    expect(button('确认保存草稿').disabled).toBe(true);
    expect(button('核对结果').disabled).toBe(false);
    expect(writes.map(w=>w.url)).toEqual([generate,generate]);
  });
  it('summarises only fields and files that actually changed in each turn',async () => {
    await mount(); await create(); scriptDoc();
    await fill('增加校验脚本'); await click('发送要求');
    const latest = () => [...host.querySelectorAll('.sb-summary')].at(-1)!;
    expect(latest().textContent).not.toContain('类型 →');
    expect(latest().textContent).not.toContain('入口 →');
    expect(latest().textContent).not.toContain('名称 →');
    expect(latest().querySelector('.sb-produced')?.textContent).toBe('新增 main.py');
    candidate={...candidate,description:'检查订单金额'};
    await fill('更新摘要'); await click('发送要求');
    expect(latest().textContent).toContain('更新摘要');
    expect(latest().querySelector('.sb-produced')).toBeNull();
    candidate={...candidate,files:[doc.files[0],textFile('main.py','print(2)')]};
    await fill('更新脚本'); await click('发送要求');
    expect(latest().querySelector('.sb-produced')?.textContent).toBe('修改 main.py');
    expect(latest().textContent).not.toContain('更新摘要');
    expect(writes.every(w=>w.url===generate)).toBe(true);
  });
  it('preserves the last preview on a truncated stream and only looks up that request',async () => {
    await mount();await create();streaming=true;
    await fill('继续修改');await click('发送要求');
    await flush(()=>stream!.close());
    expect(button('确认保存草稿').disabled).toBe(true);
    await click('核对结果');
    expect(writes).toHaveLength(2);
    expect(reads.at(-1)).toBe('/api/skill-builder/requests/'+writes[1].key);
    expect(button('发送要求').disabled).toBe(true);
    expect(host.querySelector('.skill-preview')).toBeTruthy();
  });
  it('requires explicit choices even with only one environment and one file',async () => {
    scratch=true;scriptDoc();
    await mount();await create();await flush();await click('沙箱验证');
    expect(writes.map(w=>w.url)).toEqual([generate]);
    await chooseTrial();
    await click('在沙箱运行');
    expect(writes.map(w=>w.url)).toEqual([generate,skills+'/sandbox-preview/validate',skills+'/sandbox-preview']);
    expect(writes[1].body.document.policyVersionId).toBe('policy');
    expect(writes[2].body.document.policyVersionId).toBe('policy');
  });
  it('does not switch an existing script to a new environment when the saved one was removed',async () => {
    scratch=true;scriptDoc();current={...current,...candidate,policyVersionId:'old-policy',draftRevision:'4'};
    await mount();await existing();await flush();await click('沙箱验证');
    expect(host.textContent).not.toContain('old-policy');
    expect(button('在沙箱运行').disabled).toBe(true);
    expect(writes).toHaveLength(0);
  });
  it('allows repeated scratch runs before saving and reconciles a missing response without a second run',async () => {
    scratch=true;scriptDoc();await mount();await create();await flush();
    await click('沙箱验证');
    await chooseTrial();
    await fill('{"total":2}','沙箱输入');await click('在沙箱运行');
    expect(host.textContent).toContain('当前结果 2');
    await fill('{"total":3}','沙箱输入');interrupt=skills+'/sandbox-preview';
    await click('在沙箱运行');await click('核对结果');
    expect(host.textContent).toContain('当前结果 3');
    expect(writes.map(w=>w.url)).toEqual([generate,interrupt+'/validate',interrupt,interrupt]);
    expect(writes[2].body.document).toEqual({...candidate,policyVersionId:'policy',entrypoint:'main.py'});
    expect(writes[2].key).not.toBe(writes[3].key);
    expect(button('确认保存草稿').disabled).toBe(false);
  });
  it('allows editing and a new explicit attempt after a confirmed script failure',async () => {
    scratch=true;scriptDoc();await mount();await create();await flush();await click('沙箱验证');
    await chooseTrial();
    fail=skills+'/sandbox-preview';await click('在沙箱运行');
    expect(host.textContent).toContain('脚本运行失败');
    expect(host.textContent).not.toContain('核对结果');
    fail='';await fill('{"total":4}','沙箱输入');await click('在沙箱运行');
    expect(host.textContent).toContain('当前结果 4');
    expect(writes[2].key).not.toBe(writes[3].key);
  });
  it('checks the new script after an edit without saving or asking for a new approval',async () => {
    scratch=true;scriptDoc();await mount();await create();await flush();
    await click('沙箱验证');await chooseTrial();await click('在沙箱运行');
    candidate={...candidate,files:[doc.files[0],textFile('main.py','print(STUDIO_INPUT.get("total",0) * 2)')]};
    await fill('金额乘二');await click('发送要求');
    await click('沙箱验证');await flush();
    expect(button('在沙箱运行').disabled).toBe(false);
    await click('在沙箱运行');
    const preview=skills+'/sandbox-preview';
    expect(writes.map(w=>w.url)).toEqual([generate,preview+'/validate',preview,generate,preview+'/validate',preview]);
    expect(writes[5].body.document).toEqual({...candidate,policyVersionId:'policy',entrypoint:'main.py'});
    expect(writes[5].body.document.files).not.toEqual(writes[2].body.document.files);
  });
  it('checks, saves and publishes documents with scripts even if there is no sandbox', async () => {
    configured=false;scriptDoc();await mount();await create();
    expect(reads.some(url=>url.endsWith('/policies'))).toBe(false);
    await click('沙箱验证');await flush();await click('检查文件');
    expect(writes[1]).toMatchObject({url:skills+'/sandbox-preview/validate',body:{document:candidate}});
    expect(host.textContent).toContain('静态检查通过');
    await click('确认保存草稿');
    expect(writes[2].body).toEqual(candidate);
    expect(button('发布新版本').disabled).toBe(false);
    await click('发布新版本');await click('确认发布');
    expect(writes.map(w=>w.url)).toEqual([generate,skills+'/sandbox-preview/validate',skills,skills+'/'+id+'/validate',skills+'/'+id+'/publish']);
  });
  it('blocks dispatch on invalid files and explains an unconfigured sandbox',async () => {
    configured=false;scriptDoc();await mount();await create();await flush();await click('沙箱验证');
    await flush();
    expect(host.textContent).toContain('当前空间没有可用的执行环境');
    expect(button('在沙箱运行').disabled).toBe(true);
    configured=true;scratch=true;invalid=true;await click('刷新环境');await chooseTrial();
    await click('在沙箱运行');
    expect(host.textContent).toContain('未定义变量');
    expect(writes.map(w=>w.url)).toEqual([generate,skills+'/sandbox-preview/validate']);
  });
  it('puts intelligent creation to the left of refresh and opens a separate route', async () => {
    await mount(true);
    expect(button('智能创建').nextElementSibling).toBe(button('刷新 Skills'));
    await click('智能创建');
    expect(location.pathname).toBe('/skills/builder');
  });
  it('uses extracted text and recent turns, then waits for independent save and publication confirmations',async () => {
    await mount();
    const upload = host.querySelector('input[type=file]')!;
    Object.defineProperty(upload,'files',{value:[new File(['金额,规则\n0,通过'], '规则.csv')]});
    await flush(() => upload.dispatchEvent(new Event('change',{bubbles:true})));
    ask = true;
    await create();
    expect(writes[0].body.materials).toEqual([{name:'规则.csv',content:'金额,规则\n0,通过'}]);
    expect(host.textContent).toContain('请补充金额范围');
    ask = scratch = invalid = streaming = false;
  configured = true; stream = undefined;
    await fill('拒绝负数');
    await click('发送要求');
    expect(writes[1].body.history).toEqual([{input:'按物料创建',reply:'请补充金额范围'}]);
    await fill('再加一个示例');
    await click('发送要求');
    expect(writes[2].body.draft).toEqual(doc);
    expect(writes.every(w => w.url === generate)).toBe(true);
    await click('确认保存草稿');
    expect(writes[3]).toMatchObject({method:'POST',url:skills,body:doc});
    await click('发布新版本');
    expect(writes.some(w => w.url.endsWith('/publish'))).toBe(false);
    await click('确认发布');
    expect(writes.at(-1)?.body).toEqual({expectedRevision:'1',contentDigest:'b'.repeat(64)});
    expect(host.textContent).toContain('已发布 v3');
    await click('功能评测 · v3');
    expect(navigate).toHaveBeenCalledWith('/evaluations?mode=skills&skillId=' + id + '&skillVersion=3&skillDigest=' + current.contentDigest);
  });
  it('shows a diff, pins the published base on PUT and retains the preview after conflict',async () => {
    await mount(); await existing(); await click('优化流程'); await click('发送要求');
    expect(writes[0].body.source).toEqual({id,contentDigest:source.contentDigest});
    expect(host.querySelector('del')?.textContent).toContain('读取金额');
    expect(host.querySelector('ins')?.textContent).toContain('检查金额');
    fail = skills + '/' + id;
    await click('确认保存草稿');
    expect(writes[1]).toMatchObject({method:'PUT',url:fail,body:{expectedRevision:'0',basePublishedRevision:'2'}});
    expect(host.textContent).toContain('草稿已在其他地方修改');
    expect(host.querySelector('ins')).toBeTruthy();
    expect(writes).toHaveLength(2);
  });
  it('recovers lost generation, creation and publication receipts with GET only',async () => {
    await mount(); interrupt = generate; await create();
    expect(button('发送要求').disabled).toBe(true);
    await click('核对结果');
    interrupt = skills;
    await click('确认保存草稿');
    await click('核对结果');
    interrupt = skills + '/' + id + '/publish';
    await click('发布新版本'); await click('确认发布'); await click('核对结果');
    expect(writes.filter(w => !w.url.endsWith('/validate'))).toHaveLength(3);
    expect(reads).toContain('/api/skill-builder/requests/' + writes[0].key);
    expect(reads).toContain(skills + '/requests/' + writes[1].key + '?action=create');
    expect(reads).toContain(skills + '/requests/' + writes.at(-1)?.key + '?action=publish&id=' + id);
    expect(host.textContent).toContain('已发布 v3');
  });
  it('validates JSON and reconciles a manual preview for a saved Skill without redispatch',async () => {
    scratch = true;
    current = {...current,
      files:[textFile('SKILL.md','例子\n```json\n{"total":0}\n```'),textFile('main.py','print(1)')],packageHash:'e'.repeat(64),draftRevision:'4'};
    await mount(); await existing(); await flush(); await click('沙箱验证');
    await chooseTrial();
    await fill('[]','沙箱输入');await click('在沙箱运行');
    expect(writes).toHaveLength(0);
    await click('填入文档示例');
    expect(writes).toHaveLength(0);
    interrupt = skills + '/sandbox-preview';
    await click('在沙箱运行');
    expect(writes[1].body).toMatchObject({document:{entrypoint:'main.py',policyVersionId:'policy'},input:{total:0}});
    expect(button('在沙箱运行').disabled).toBe(true);
    await click('核对结果');
    expect(reads).toContain(interrupt + '/' + writes[1].key);
    expect(writes).toHaveLength(2);
    expect(host.textContent).toContain('当前结果 0');
    await click('将结果填入对话');
    expect(host.querySelector<HTMLTextAreaElement>('textarea[aria-label="Skill 需求"]')!.value).toContain('当前结果 0');
    expect(writes).toHaveLength(2);
    await fill('{}','沙箱输入');
    expect(host.textContent).not.toContain('沙箱运行成功');
  });
});
