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
const otherModel = '10000000-0000-4000-9000-000000000005';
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
let preference: 'auto'|'step'|'smart';
let partial: SkillDocument | undefined;
let candidate: SkillDocument;
let interrupt = '', fail = '', ask = false, invalid = false;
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
  preference = 'smart';
  partial = undefined;
  current = structuredClone(source);
  candidate = structuredClone(doc);
  writes.length = reads.length = 0;
  interrupt = fail = '';
  ask = invalid = streaming = false;
  stream = undefined;
  window.history.replaceState(null,'','/skills');
  const receipts = new Map<string,unknown>();
  vi.stubGlobal('fetch',vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const url = new URL(String(input),'https://fixture.test').pathname;
    if (url === generate || url.startsWith('/api/skill-builder/requests/')) {
      expect(new Headers(init.headers).has('X-Studio-Skill-Trace')).toBe(false);
    }
    if (!init.method || init.method === 'GET') {
      reads.push(String(input));
      if (url === skills) return json({items:[current],total:1,limits:current.limits});
      if (url === skills + '/' + id) return json(current);
      if (url === '/api/agent-builder/sessions') return json({preference,models:[
        {id:model, name:'测试模型',model:'chat'}, {id:otherModel,name:'备用模型',model:'backup'},
      ],defaultDeploymentId:model});
      const key = url.split('/').at(-1)!;
      return receipts.has(key) ? json(receipts.get(key)) : Response.json({code:'SKILL_RECEIPT_MISSING'}, {status:404});
    }
    const key = new Headers(init.headers).get('Idempotency-Key') ?? '';
    const body = JSON.parse(String(init.body));
    writes.push({url,method:init.method,body,key});
    if (fail === url) return Response.json({code:'SKILL_DRAFT_VERSION_CONFLICT'}, {status:409});
    let result: unknown;
    if (url === generate && streaming) {
      expect(new Headers(init.headers).get('Accept')).toBe('text/event-stream');
      return new Response(new ReadableStream<Uint8Array>({start(c){stream=c;}}),{headers:{'Content-Type':'text/event-stream'}});
    }
    if (url === generate) {
      const records = fixture.stream.records.filter(r => r.step !== 'write_text')
        .map(r=>body.conversationId && r.step==='sandbox_closed' ? {...r,step:'session_retained'} : r);
      const receipt = {...fixture.stream, tools:[], records,
        requestKey:key, mode:body.mode, reply:ask ? '请补充金额范围' : '已补充金额检查'};
      if (ask) result = {...receipt,state:'answered'};
      else if (body.mode === 'step' || (body.mode === 'smart' && partial))
        result = {...receipt,state:'pending',pendingDocument:candidate,document:partial};
      else result = {...receipt,state:'applied',document:candidate};
    }
    else if (url === '/api/skill-builder/requests/' + key + '/decision') {
      const {pendingDocument,...prior} = receipts.get(key) as SkillBuilderReply;
      result = body.action === 'approve' ? {...prior,state:'approved',document:pendingDocument} :
        {...prior,state:'rejected'};
    }
    else if (url === skills || url === skills + '/' + id) result = current = {...current,...body,draftRevision:'1',contentDigest:'b'.repeat(64),status:'modified'};
    else if (url.endsWith('/validate')) return json({valid:!invalid,contentDigest:current.contentDigest,runtimeVerified:false,
      issues:invalid ? [{path:'main.py',line:1,rule:'F821',severity:'error',message:'未定义变量'}] : []});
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
  vi.useRealTimers();
  host.remove();
  client.clear();
  vi.unstubAllGlobals();
});
async function flush(action?:()=>void) {
  await act(async () => {action?.(); await new Promise(resolve => setTimeout(resolve,20));});
}
async function mount(list = false, workspaceId?: string) {
  if (workspaceId) client.setQueryData(['actor'], {userId:'tester', workspaceId});
  await flush(() => root.render(<QueryClientProvider client={client}>
    {list ? <SkillsPage/> : <SkillBuilderPage key={workspaceId} onHref={navigate}/>}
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
  await flush(() => host.querySelector<HTMLButtonElement>('.sb-picker-results .studio-resource-row')!.click());
}
async function create() {
  await fill('按物料创建');
  await click('发送要求');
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
  preference = 'auto';
  candidate = {...doc,
    files:[...doc.files,textFile('main.py','print(STUDIO_INPUT.get("total"))')]};
}
describe('Skill assistant', () => {
  it('快捷需求只发送一次完整话术，保留未发送草稿', async () => {
    await mount();
    await existing();
    await fill('下一轮再补充');
    const shortcut = button('优化流程');
    await flush(() => { shortcut.click(); shortcut.click(); });
    expect(writes).toHaveLength(1);
    expect(writes[0]).toMatchObject({url:generate,body:{
      input:'梳理当前执行流程，合并重复步骤，补充必要的判断条件和失败处理，保留原有业务规则。',
      materials:[],deploymentId:model,
    }});
    expect(host.querySelector<HTMLTextAreaElement>('textarea[aria-label="Skill 需求"]')?.value).toBe('下一轮再补充');
  });
  it('智能创建从首页式输入区开始，创建和优化共用不带前缀的修改方式', async () => {
    await mount();
    expect(host.querySelector('.sb-start h1')?.textContent).toBe('Skill 创建助手');
    expect(host.querySelector('.sb-start .creation-bear[data-home] > svg')).toBeTruthy();
    expect(host.querySelector('.sb-start .ab-hero > p')?.textContent).toContain('通过对话优化已有 Skill');
    expect(host.querySelector('.sb-formats')?.textContent).toContain('DOCX');
    expect(host.querySelector('.sb-start textarea[aria-label="Skill 需求"]')).toBe(document.activeElement);
    expect(host.querySelector('.sb-grid')).toBeNull();
    expect(host.querySelector('.sb-output [aria-busy="true"]')).toBeNull();
    expect(host.textContent).not.toContain('返回 Skills');
    expect(reads.some(url => url.startsWith(skills + '?'))).toBe(true);
    expect(button('修改方式，智能确认').textContent).toBe('智能确认');
    expect(host.textContent).not.toContain('所选模型');
    expect(host.querySelector('.sb-engine')).toBeNull();
    expect(button('创建助手模型').textContent).toContain('测试模型');
    expect(button('创建助手模型').textContent).not.toContain('AgentScope');
    await existing();
    expect(button('修改方式，智能确认').textContent).toBe('智能确认');
    expect(host.querySelector('.sb-chat .ab-assistant')).toBeNull();
    expect(host.querySelector('.sb-messages p')).toBeNull();
    expect(button('优化流程')).toBeTruthy();
    expect(host.querySelector('.sb-chat .sb-engine')).toBeNull();
    expect(host.textContent).not.toContain('所选模型');
    expect(host.querySelector('.ab-records')).toBeNull();
    expect(writes).toEqual([]);
  });

  it('逐步确认只提交决定，断线后只查询原回执，确认后仍须手动保存', async () => {
    await mount();
    await click('修改方式，智能确认');
    const options = Array.from(document.querySelectorAll<HTMLButtonElement>('.ab-mode-list button'));
    expect(document.querySelector('.ab-mode-list > strong, .ab-mode-list > p')).toBeNull();
    expect(options.every(el => el.querySelector('small')?.textContent)).toBe(true);
    expect(options.map(el => el.querySelector('span')?.firstChild?.textContent))
      .toEqual(['自动修改','智能确认','逐步确认']);
    await flush(() => options[2].click());
    await create();
    expect(writes[0].body.mode).toBe('step');
    expect(button('修改方式，逐步确认').disabled).toBe(true);
    expect(host.textContent).toContain('待确认修改');
    expect(host.textContent).not.toContain('确认保存草稿');
    expect(host.textContent).not.toContain('沙箱验证');
    const key = writes[0].key;
    interrupt = '/api/skill-builder/requests/' + key + '/decision';
    await click('确认修改');
    expect(writes[1]).toEqual({url:interrupt,method:'POST',body:{action:'approve'},key});
    expect(button('拒绝').disabled).toBe(true);
    await click('核对结果');
    expect(reads.some(path => path.endsWith('/requests/' + key))).toBe(true);
    expect(button('确认保存草稿').disabled).toBe(false);
    expect(writes).toHaveLength(2);
    await fill('继续修改');
    await click('发送要求');
    expect(writes[2].body).toMatchObject({mode:'step',draft:doc});
    await click('拒绝');
    expect(button('确认保存草稿').disabled).toBe(false);
  });

  it('智能确认只保留本轮自动应用的部分，拒绝的脚本不会进入下一轮', async () => {
    scriptDoc();
    preference = 'smart';
    partial = doc;
    await mount();
    await existing();
    await fill('增加金额检查');
    await click('发送要求');
    expect(writes[0].body.mode).toBe('smart');
    expect(host.textContent).toContain('main.py');
    expect(button('发送要求').disabled).toBe(true);
    await click('拒绝');
    expect(writes[1].body).toEqual({action:'reject'});
    expect(host.textContent).not.toContain('main.py');
    expect(host.textContent).toContain('已拒绝待确认的修改');
    expect(button('确认保存草稿').disabled).toBe(false);
    await click('修改方式，智能确认');
    await flush(() => document.querySelector<HTMLButtonElement>('.ab-mode-list button')!.click());
    await fill('只补充说明');
    await click('发送要求');
    expect(writes[2].body).toMatchObject({mode:'auto',draft:doc,conversationId:writes[0].body.conversationId});
    expect(writes[2].body).not.toHaveProperty('history');
    expect(button('确认保存草稿').disabled).toBe(false);
    expect(writes).toHaveLength(3);
  });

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
    expect(host.querySelector('.ab-records')?.textContent).toContain('模型调用');
    expect(host.querySelector('.ab-records [role=status]')).toBeNull();
    expect(host.textContent).toContain('本轮未应用修改');
    expect(host.textContent).not.toContain('未确认的回复');
    expect(host.querySelector('.sb-live-preview')).toBeNull();
    expect(button('发送要求').disabled).toBe(false);
    expect(writes).toHaveLength(1);
  });
  it('优化已有 Skill 时，执行进度不会生成助手发言，收到回复后才展示正文', async () => {
    await mount();
    await existing();
    streaming = true;
    await fill('金额为空时怎么处理？');
    await click('发送要求');
    const records = fixture.stream.records!.filter(record => record.step !== 'write_text');
    const replyIndex = records.findIndex(record => record.step === 'reply');
    await flush(() => records.slice(0,replyIndex).forEach(record => pushEvent({type:'progress',record})));
    expect(host.querySelector('.ab-records [role=status]')?.textContent).toBe('等待模型回复');
    expect(host.querySelector('.sb-messages p:not([role=status])')).toBeNull();
    const reply = '金额为空时，当前规则会要求补充金额。';
    await flush(() => pushEvent({type:'delta',text:reply}));
    expect(host.querySelector('.ab-reply-stream')?.textContent).toBe(reply);
    await flush(() => {
      records.slice(replyIndex).forEach(record => pushEvent({type:'progress',record}));
      pushEvent({type:'done',result:{...fixture.stream,requestKey:writes[0].key,mode:'smart',state:'answered',reply,records,tools:[]}});
      stream!.close();
    });
    expect(host.querySelector('.ab-reply-stream')).toBeNull();
    expect(Array.from(host.querySelectorAll('.sb-messages .markdown-message'), el => el.textContent)).toEqual([reply]);
    expect(writes).toHaveLength(1);
  });
  it.each(['delta','final','reduced'])('分批展示已收到的文字，回执延续同一条消息，尊重减少动态效果设置（%s）', async source => {
    await mount();
    streaming = true;
    await create();
    vi.stubGlobal('matchMedia', () => ({matches:source === 'reduced'}));
    vi.useFakeTimers({toFake:['performance','requestAnimationFrame','cancelAnimationFrame']});
    const first = '👩‍💻校验订单金额和数量';
    const reply = first + '，并补充缺失字段的处理规则。';
    const text = () => host.querySelector('.ab-reply-stream')?.textContent;
    await flush(() => {
      pushUntilReply();
      if (source !== 'final') pushEvent({type:'delta', text:first});
    });
    if (source === 'delta') {
      expect(text()).toBe('👩‍💻');
      await act(() => vi.advanceTimersByTimeAsync(64));
      expect(text()).toBe('👩‍💻校验订');
    } else if (source === 'reduced') expect(text()).toBe(first);
    else expect(text()).toBeUndefined();
    const prefix = text();
    await flush(() => {
      const records = fixture.stream.records!;
      records.slice(records.findIndex(r => r.step === 'reply')).forEach(record => pushEvent({type:'progress',record}));
      pushEvent({type:'done',result:{...fixture.stream,requestKey:writes[0].key,mode:'smart',state:'answered',reply}});
      stream!.close();
    });
    if (source !== 'reduced') {
      expect(text()?.startsWith(prefix ?? '👩‍💻')).toBe(true);
      expect(text()).not.toBe(reply);
      expect(host.querySelector('.markdown-message')).toBeNull();
      await act(() => vi.advanceTimersByTimeAsync(500));
    }
    expect(text()).toBeUndefined();
    expect(host.querySelector('.markdown-message')?.textContent).toBe(reply);
  });
  it('切换空间时中止旧请求，迟到的助手文字和回执不会出现在新空间', async () => {
    await mount(false,'first');
    streaming = true;
    await create();
    await flush(pushUntilReply);
    const signal = vi.mocked(fetch).mock.calls.find(([url]) => url === generate)?.[1]?.signal;
    expect(signal?.aborted).toBe(false);
    await mount(false,'second');
    expect(signal?.aborted).toBe(true);
    await fill('新空间的需求');
    await flush(() => {
      const reply = '旧空间的助手回复';
      pushEvent({type:'delta',text:reply});
      const records = fixture.stream.records!;
      records.slice(records.findIndex(r => r.step === 'reply')).forEach(record => pushEvent({type:'progress',record}));
      pushEvent({type:'done',result:{...fixture.stream,requestKey:writes[0].key,mode:'smart',state:'answered',reply}});
      stream!.close();
    });
    expect(host.querySelector('.sb-chat')).toBeNull();
    expect(host.querySelector('.sb-start')).toBeTruthy();
    expect(host.querySelector('textarea')?.value).toBe('新空间的需求');
    expect(writes).toHaveLength(1);
  });
  it('displays live records and split UTF-8 in the current conversation until a matching final receipt',async () => {
    await mount();streaming = true;await create();
    expect(host.querySelector('.sb-chat')).toBeTruthy();
    expect(host.querySelector('.sb-start')).toBeNull();
    expect(host.querySelector('.sb-user')?.textContent).toBe('按物料创建');
    expect(host.querySelector('.sb-chat header')?.textContent).toContain('创建助手 · 测试模型');
    expect(host.querySelector('.sb-chat .ab-assistant .studio-brand-mark')).toBeTruthy();
    expect(host.querySelector('.sb-chat .ab-assistant')?.textContent).toContain('Skill 创建助手');
    expect(host.querySelector('.sb-chat .sb-engine')).toBeNull();
    expect(host.textContent).not.toContain('所选模型');
    expect(host.querySelector('.ab-records')).toBeNull();
    expect(host.textContent).not.toContain('已受理需求');
    expect(host.textContent).not.toContain('确认保存草稿');
    const [accepted,...rest] = fixture.stream.records!;
    const records = [accepted,{step:'context',at:accepted.at,materials:0,files:0},...rest];
    const replyIndex = records.findIndex(r=>r.step==='reply');
    await flush(()=>records.slice(0,2).forEach(record=>pushEvent({type:'progress',record})));
    expect(host.querySelector('.sb-messages [role=status]')?.textContent).toBe('等待执行');
    expect(host.querySelector('.sb-messages p:not([role=status])')).toBeNull();
    expect(host.querySelector('.sb-messages')?.textContent).not.toMatch(/受理需求|整理上下文|已建立创建助手会话|模型思考/);
    expect(host.textContent).not.toContain('已调用模型');
    const modelEnd = records.findIndex(r => r.step === 'model') + 1;
    const agentSteps = [
      {step:'agent',seq:'1',kind:'model_start',at:accepted.at,iteration:1},
      {step:'agent',seq:'2',kind:'model_end',at:accepted.at},
      {step:'agent',seq:'3',kind:'tool_start',at:accepted.at,tool:'studio_write_text'},
      {step:'agent',seq:'4',kind:'tool_end',at:accepted.at,tool:'studio_write_text'},
      {step:'agent',seq:'5',kind:'model_start',at:accepted.at,iteration:2},
    ];
    await flush(()=>{
      records.slice(2,modelEnd).forEach(record=>pushEvent({type:'progress',record}));
      pushEvent({type:'progress',record:agentSteps[0]});
    });
    const status = () => host.querySelector('.ab-records [role=status]')?.textContent;
    expect(status()).toBe('正在思考');
    await flush(()=>agentSteps.slice(1,3).forEach(record=>pushEvent({type:'progress',record})));
    expect(status()).toBe('正在调用工具 · 写入文件');
    await flush(()=>agentSteps.slice(3).forEach(record=>pushEvent({type:'progress',record})));
    expect(status()).toBe('第 2 轮循环 · 正在思考');
    expect(Array.from(host.querySelectorAll('.ab-records li > span'), el=>el.textContent)).toEqual([
      '模型思考','调用工具 · 写入文件','收到工具结果 · 写入文件','第 2 轮循环 · 模型思考',
    ]);
    await flush(()=> {
      for(const record of records.slice(modelEnd,replyIndex)) pushEvent({type:'progress',record});
      pushEvent({type:'delta',text:'正在整理'});
    });
    expect(host.querySelector('.ab-reply-stream')?.textContent).toBe('正在整理');
    expect(status()).toBe('正在接收回复');
    expect(host.textContent).not.toContain('确认保存草稿');
    await flush(()=> {
      pushEvent({type:'delta',text:'订单'});
      for(const record of records.slice(replyIndex)) pushEvent({type:'progress',record});
      pushEvent({type:'done',result:{requestKey:writes[0].key,mode:'smart',state:'applied',reply:'正在整理订单',document:doc,records,
        runner:'harness',environment:'execution',scripts:[],tools:['studio_write_text'],runId:id,agentSteps,
        generatedFiles:[{id:model,name:'报告.md',size:5,sha256:'d'.repeat(64)}]}});
    });
    expect(host.textContent).toContain('正在整理订单');
    expect(host.querySelector('.ab-records[open]')).toBeNull();
    expect(host.querySelector('.ab-records summary')?.textContent).toBe('执行步骤 · 5');
    expect(host.querySelector('.ab-records')?.textContent).not.toMatch(/已提交运行请求|AgentScope Harness|仅执行时隔离/);
    expect(host.querySelector('.ab-records')?.textContent).toContain('收到回复');
    expect(host.querySelector('.ab-records')?.textContent).not.toContain('studio_write_text');
    expect(host.querySelector('.sb-summary')?.textContent).toContain('名称 → 订单检查');
    expect(host.querySelector('.sb-produced')?.textContent).toContain('SKILL.md');
    expect(button('下载生成文件 报告.md')).toBeTruthy();
    expect(button('确认保存草稿').disabled).toBe(false);
    streaming=false;
    await fill('继续修改');await click('发送要求');
    expect(writes[1].body.conversationId).toBe(writes[0].body.conversationId);
    expect(writes[1].body).not.toHaveProperty('history');
    expect(writes.every(w=>w.url===generate)).toBe(true);
  });
  it('renders growing files as read-only text and drops them when the verified receipt only asks a question',async () => {
    await mount(); streaming = true; await create();
    const [name,first,last] = fixture.previewPatches;
    const live = () => host.querySelector('.sb-live-preview');
    await flush(()=>{pushUntilReply(); pushPreview(name); pushPreview(first);});
    expect(host.querySelector('.sb-messages .sb-file-progress')?.textContent).toContain('正在起草 SKILL.md');
    expect(live()?.textContent).toContain('时间提取');
    expect(live()?.querySelector('pre')?.textContent).toBe('# 时间');
    expect(live()?.textContent).toContain('接收中');
    await flush(()=>pushPreview(last));
    expect(host.querySelector('.sb-messages .sb-file-progress')?.textContent).toContain('已接收预览 SKILL.md');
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
      pushEvent({type:'done',result:{...fixture.stream,requestKey:writes[0].key,mode:'smart',state:'answered',reply:'请补充时区'}});
    });
    expect(live()).toBeNull();
    expect(host.querySelector('.sb-file-progress')).toBeNull();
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
  it('直接预览含脚本的 Skill，保存时检查文件，发布前不派发沙箱请求', async () => {
    scriptDoc();await mount();await create();
    expect(host.querySelector('.sb-output .ab-editor-head strong')?.textContent).toBe('文件预览');
    expect(host.textContent).not.toContain('沙箱验证');
    expect(reads.some(url=>url.endsWith('/policies'))).toBe(false);
    expect(writes.map(w => w.url)).toEqual([generate]);
    await click('确认保存草稿');
    expect(writes[1].body).toEqual(candidate);
    expect(button('发布新版本').disabled).toBe(false);
    await click('发布新版本');await click('确认发布');
    expect(writes.map(w=>w.url)).toEqual([generate,skills,skills+'/'+id+'/validate',skills+'/'+id+'/publish']);
  });
  it('保存后文件检查未通过时可展开问题并请助手修复，不捎带输入框中的草稿', async () => {
    scriptDoc();
    invalid = true;
    await mount(); await create(); await click('确认保存草稿');
    expect(button('发布新版本').disabled).toBe(true);
    await flush(() => host.querySelector<HTMLElement>('.sb-checks summary')!.click());
    expect(host.querySelector('.sb-checks[open]')?.textContent).toContain('未定义变量');
    await fill('留给下一轮');
    await click('请助手修复');
    expect(writes.map(w => w.url)).toEqual([generate,skills,skills+'/'+id+'/validate',generate]);
    expect(writes[3].body.input).toBe('请修复以下检查问题，保留原有业务规则。\nmain.py 第1行 未定义变量');
    expect(host.querySelector<HTMLTextAreaElement>('textarea[aria-label="Skill 需求"]')?.value).toBe('留给下一轮');
  });
  it('旧草稿仍可预览文件且不会读取试跑配置', async () => {
    scriptDoc();
    current={...current,...candidate,policyVersionId:'old-policy',draftRevision:'4'};
    await mount();await existing();await flush();
    expect(host.textContent).not.toContain('old-policy');
    expect(host.textContent).not.toContain('沙箱验证');
    expect(reads.some(url=>url.endsWith('/policies'))).toBe(false);
    expect(writes).toHaveLength(0);
  });
  it('leaves intelligent creation in the sidebar and omits the standalone refresh', async () => {
    await mount(true);
    expect(host.querySelector('[aria-label="刷新 Skills"]')).toBeNull();
    expect(host.querySelector('.skill-directory-actions')?.textContent).not.toContain('智能创建');
  });
  it('opens a new runtime conversation on model changes and on confirmed new chats',async () => {
    await mount();
    await create();
    await act(async()=>button('创建助手模型').click());
    const options = document.querySelectorAll<HTMLElement>('[role="listbox"][aria-label="创建助手模型选项"] [role="option"]');
    await act(async()=>[...options].find(option=>option.textContent?.includes('备用模型'))!.click());
    await fill('仅改说明');
    await click('发送要求');
    expect(writes[1].body).toMatchObject({deploymentId:otherModel,draft:doc});
    expect(writes[1].body).not.toHaveProperty('history');
    await click('新对话');
    await click('确认离开');
    await flush();
    expect(host.querySelector('.sb-start h1')?.textContent).toBe('Skill 创建助手');
    await create();
    expect(writes[2].body).not.toHaveProperty('draft');
    expect(new Set(writes.map(w=>w.body.conversationId)).size).toBe(3);
  });
  it('uses extracted text and a stable conversation without replaying turns, then waits for save and publication',async () => {
    await mount();
    const upload = host.querySelector('input[type=file]')!;
    Object.defineProperty(upload,'files',{value:[new File(['金额,规则\n0,通过'], '规则.csv')]});
    await flush(() => upload.dispatchEvent(new Event('change',{bubbles:true})));
    expect(button('发送要求').disabled).toBe(false);
    expect(button('审核报销单').disabled).toBe(true);
    expect(writes).toHaveLength(0);
    ask = true;
    await create();
    expect(writes[0].body.materials).toEqual([{name:'规则.csv',content:'金额,规则\n0,通过'}]);
    expect(host.textContent).toContain('请补充金额范围');
    ask = false;
    await fill('拒绝负数');
    await click('发送要求');
    const conversation = writes[0].body.conversationId;
    expect(conversation).toMatch(/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/);
    expect(writes[1].body.conversationId).toBe(conversation);
    expect(writes[1].body.materials).toEqual([]);
    expect(host.querySelector('.sb-user')?.textContent).toContain('规则.csv');
    expect(writes[1].key).not.toBe(writes[0].key);
    expect(writes[0].key).not.toBe(conversation);
    expect(reads.filter(url=>url.startsWith('/api/agent-builder/sessions'))).toEqual(['/api/agent-builder/sessions?includeHistory=false']);
    await fill('再加一个示例');
    await click('发送要求');
    expect(writes[2].body.draft).toEqual(doc);
    expect(writes[2].body.conversationId).toBe(conversation);
    expect(writes.every(w=>!('history' in w.body))).toBe(true);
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
    await mount(); await existing(); await click('优化流程');
    expect(writes[0].body.input).toBe('梳理当前执行流程，合并重复步骤，补充必要的判断条件和失败处理，保留原有业务规则。');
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
});
