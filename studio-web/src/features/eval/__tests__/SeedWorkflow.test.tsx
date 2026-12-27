// @vitest-environment jsdom
import {File as NodeFile} from 'node:buffer';
import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import type {EvalSuiteRecord} from '@/features/agents/eval/client';
import {SeedWorkflow} from '../SeedWorkflow';

const model = 'aaaaaaaa-aaaa-4aaa-aaaa-aaaaaaaaaaaa';
const sample = {input:'订单不存在怎么办？',expected_text:'返回 404',rubrics:['不要虚构状态']};
const existing: EvalSuiteRecord = {
  id:'suite-a', version_id:'ver-a', revision:3, name:'订单', description:'订单说明', application_id:'app',
  created_at:'',updated_at:'',default_graders:[{name:'安全', type:'safety_guardrail', threshold:1}],
  cases:[{...sample, id:'item-a',name:'缺失订单',must_call:['findOrder'],must_not_call:[],expected_outcome:{},
    expected_trajectory:[],trajectory_match_mode:'IN_ORDER', source_trace_id:'trace-a'}],
};

let host: HTMLDivElement, root: Root, client: QueryClient;
const onSaved = vi.fn();
const writes: {url:string,headers:Headers,body:Record<string, unknown>}[] = [];
let badResponse = false, rejectApproval = false, lostGeneration = false;
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  vi.stubGlobal('File',NodeFile);
  writes.length=0;
  onSaved.mockReset();
  badResponse=rejectApproval=lostGeneration=false;
  host=document.createElement('div');
  document.body.append(host);
  root=createRoot(host);
  client=new QueryClient({defaultOptions:{queries:{retry:false}}});
  client.setQueryData(['actor'],{workspaceId:'space',userId:'user'});
  vi.stubGlobal('fetch',vi.fn(async (path:RequestInfo|URL,init:RequestInit={})=>{
    const url=String(path);
    if (url==='/api/model-default') return Response.json({deploymentId:model,models:[{id:model,name:'创建模型',model:'chat'}]});
    if (url==='/api/eval/v1/approvals/ver-new') return Response.json({approved:false});
    const body=JSON.parse(String(init.body));
    writes.push({url,headers:new Headers(init.headers),body});
    if (url==='/api/eval/v1/generations' && lostGeneration) throw new TypeError('connection interrupted');
    if (url==='/api/eval/v1/generations') return Response.json({run_id:'run-'+body.stage,
      items: badResponse ? [{...sample, input:''}] : body.stage==='seed' ? [sample] : [
        body.seeds[0], {input:'空订单号呢？',expected_text:'',rubrics:['给出参数示例']},
      ]});
    if (url==='/api/eval/v1/approvals') return rejectApproval ? new Response('',{status:504}) : Response.json({approved:true});
    return Response.json({...existing,...body,version_id:'ver-new'});
  }));
});
afterEach(async ()=>{
  await act(async ()=>root.unmount());
  host.remove();client.clear();vi.unstubAllGlobals();
});
async function flush(action?:()=>void) {
  await act(async ()=>{action?.();await new Promise(resolve=>setTimeout(resolve,14));});
}
async function mount(suite?:EvalSuiteRecord) {
  await flush(()=>root.render(<QueryClientProvider client={client}>
    <SeedWorkflow applicationId="app" applicationName="订单助手" suite={suite} onSaved={onSaved} onClose={vi.fn()}/>
  </QueryClientProvider>));
  await flush();
  await fill('业务场景','订单查询');
  await fill('评分标准','按接口文档回答');
  await fill('种子数量','1');
}
async function click(label:string) {
  const button = [...document.querySelectorAll('button')].find(b=>b.textContent?.trim()===label || b.getAttribute('aria-label')===label);
  if (!button || button.disabled) throw Error('无可用按钮 '+label);
  await flush(()=>button.click());
}
async function fill(label:string,value:string) {
  const el=document.querySelector<HTMLInputElement|HTMLTextAreaElement>('[aria-label="'+label+'"]')!;
  await flush(()=>{
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el),'value')!.set!.call(el,value);
    el.dispatchEvent(new Event('input',{bubbles:true}));
  });
}

it('本地提取接口文档，使用人工修正的种子扩写，去重后仅在人确认时保存和生效',async ()=>{
  await mount();
  const input = document.querySelector<HTMLInputElement>('input[type=file]')!;
  await flush(()=>{
    Object.defineProperty(input,'files',{value:[new File(['GET /orders'],'接口.md')]});
    input.dispatchEvent(new Event('change',{bubbles:true}));
  });
  expect(writes).toHaveLength(0);
  await click('生成种子问题');
  expect(writes[0].body).toMatchObject({stage:'seed',deployment_id:model,scenario:'订单查询',
    criteria:'按接口文档回答',materials:[{name:'接口.md',content:'GET /orders'}]});
  expect(writes[0].body).not.toHaveProperty('confirmed_seeds');
  await fill('种子 1 参考答案','订单未找到');
  await fill('扩写数量','1');
  expect(document.querySelector('[aria-current="step"]')?.textContent).toContain('种子集');
  expect(document.querySelector<HTMLTextAreaElement>('[aria-label="种子 1 参考答案"]')?.value).toBe('订单未找到');
  expect(writes).toHaveLength(1);
  await fill('扩写数量','2');
  await click('扩写测试集');
  expect(writes[1].body).toMatchObject({stage:'expand',confirmed_seeds:true,seeds:[{...sample,expected_text:'订单未找到'}]});
  expect(writes[0].body.conversation_id).toMatch(/^[0-9a-f-]{36}$/);
  expect(writes[1].body.conversation_id).toBe(writes[0].body.conversation_id);
  expect(writes[1].headers.get('Idempotency-Key')).not.toBe(writes[0].headers.get('Idempotency-Key'));
  await click('人工确认');
  expect(writes).toHaveLength(2);
  expect(document.body.textContent).toContain('空订单号呢？');
  const history = document.querySelector('[aria-label="生成助手执行记录"]')!;
  expect(history.textContent).toContain('run-seed');
  expect(history.textContent).toContain('run-expand');
  expect(history.textContent).toContain('已确认种子 1 条');
  expect(history.textContent).toContain('跳过重复 1 条');
  expect(history.textContent).not.toContain('GET /orders');
  await click('确认并生效');
  expect(writes.map(w=>w.url)).toEqual(['/api/eval/v1/generations','/api/eval/v1/generations','/api/eval/v1/suites','/api/eval/v1/approvals']);
  expect(writes[2].body).toMatchObject({application_id:'app',evaluation_plan:{scenario:'订单查询',seeds:[{...sample,expected_text:'订单未找到'}]}});
  expect(writes[2].body.cases).toHaveLength(2);
  expect(JSON.stringify(writes[2].body)).not.toContain('GET /orders');
  expect(writes[2].body).toMatchObject({cases:[{tags:expect.arrayContaining(['generation:run-seed'])},{tags:expect.arrayContaining(['generation:run-expand'])}]});
  expect(writes[2].body).not.toHaveProperty('conversation_id');
  expect(writes[3].body).toEqual({suite_id:'suite-a',suite_version_id:'ver-new'});
  for (const write of writes) {
    expect(write.headers.get('Idempotency-Key')).toBeTruthy();
    expect(write.headers.get('X-Studio-Request')).toBe('1');
  }
  expect(onSaved).toHaveBeenCalledWith(expect.objectContaining({version_id:'ver-new'}));
});

it('重新打开编制向导后不复用前一轮业务会话',async ()=>{
  await mount();
  await click('生成种子问题');
  await flush(()=>root.render(null));
  await mount();
  await click('生成种子问题');
  expect(writes).toHaveLength(2);
  expect(writes[1].body.conversation_id).not.toBe(writes[0].body.conversation_id);
});

it('新建时只有种子不能进入确认，补充独立测试用例后可以继续',async ()=>{
  await mount();
  await click('生成种子问题');
  await click('查看测试集');
  await click('人工确认');
  expect(document.querySelector('[role=alert]')?.textContent).toContain('独立的测试用例');
  expect(writes).toHaveLength(1);
  await click('添加用例');
  await fill('用例 1 问题','没有订单号呢？');
  await fill('用例 1 参考答案','请提供订单号');
  await click('人工确认');
  await click('确认并生效');
  expect(onSaved).toHaveBeenCalledOnce();
});

it('已有测试集可手动选种子并保留原断言，审批结果未知时只核对同一版本',async ()=>{
  await mount(existing);
  await click('选择已有用例');
  await click('选为种子 1');
  await click('查看测试集');
  await click('人工确认');
  rejectApproval=true;
  await click('确认并生效');
  expect(onSaved).not.toHaveBeenCalled();
  expect(writes[0].headers.get('If-Match')).toBe('3');
  expect(writes[0].body.cases).toEqual(existing.cases);
  expect(writes[0].body.default_graders).toEqual(existing.default_graders);
  expect(writes).toHaveLength(2);
  rejectApproval=false;
  await click('确认并生效');
  expect(writes).toHaveLength(3);
  expect(writes[2].body).toEqual(writes[1].body);
  expect(writes[2].headers.get('Idempotency-Key')).toEqual(writes[1].headers.get('Idempotency-Key'));
  expect(onSaved).toHaveBeenCalledOnce();
});

it('拒绝无效模型输出，不添加占位题、不保存测试集',async ()=>{
  await mount();
  badResponse=true;
  await click('生成种子问题');
  expect(document.querySelector('[role=alert]')?.textContent).toContain('生成结果');
  expect(writes).toHaveLength(1);
  expect(onSaved).not.toHaveBeenCalled();
});

it('连接中断时不自动重放，手动核对沿用生成请求号',async ()=>{
  await mount();
  lostGeneration=true;
  await click('生成种子问题');
  await flush();
  expect(document.querySelector('[role=alert]')?.textContent).toContain('生成结果未知');
  expect(writes).toHaveLength(1);
  lostGeneration=false;
  await click('生成种子问题');
  expect(writes).toHaveLength(2);
  expect(writes[1].headers.get('Idempotency-Key')).toEqual(writes[0].headers.get('Idempotency-Key'));
  expect(writes[1].body).toEqual(writes[0].body);
  expect(onSaved).not.toHaveBeenCalled();
});

it('确认未更改的评测集只提交原版本，不重复发布新版本',async ()=>{
  await mount({...existing,evaluation_plan:{scenario:'订单查询',criteria:'按接口文档回答',threshold:0.7,seeds:existing.cases}});
  await click('查看种子集');
  await click('查看测试集');
  await click('人工确认');
  await click('确认并生效');
  expect(writes).toHaveLength(1);
  expect(writes[0].url).toBe('/api/eval/v1/approvals');
  expect(writes[0].body).toEqual({suite_id:'suite-a',suite_version_id:'ver-a'});
});

it('保存后如用户已切换空间，不得继续提交确认',async ()=>{
  await mount(existing);
  await click('选择已有用例');
  await click('选为种子 1');
  await click('查看测试集');
  await click('人工确认');
  const submit = vi.fn(async (url:RequestInfo|URL,init?:RequestInit)=>{
    if (url==='/api/model-default') return Response.json({deploymentId:null,models:[]});
    client.setQueryData(['actor'],{workspaceId:'another-space',userId:'user'});
    return Response.json({...existing,...JSON.parse(String(init?.body)),version_id:'ver-new'});
  });
  vi.stubGlobal('fetch',submit);
  await click('确认并生效');
  expect(submit.mock.calls.map(([url])=>url).filter(url=>url!=='/api/model-default'))
    .toEqual(['/api/eval/v1/suites/suite-a']);
  expect(onSaved).not.toHaveBeenCalled();
});

it('已修改用例以当前版本为准，拒绝通过旧种子恢复被删除或改写的题目',async ()=>{
  const old = {...existing.cases[0],input:'改写前的问题'};
  await mount({...existing,evaluation_plan:{
    scenario:'订单查询',criteria:'按接口文档回答',threshold:0.7,seeds:[old,{...old,id:'deleted'}],
  }});
  await click('查看种子集');
  expect((document.querySelector('[aria-label="种子 1 问题"]') as HTMLTextAreaElement).value).toBe(sample.input);
  expect(document.querySelector('[aria-label="种子 2 问题"]')).toBeNull();
  await click('查看测试集');
  await click('人工确认');
  await click('确认并生效');
  expect(writes[0].body).toMatchObject({cases:existing.cases, evaluation_plan:{seeds:existing.cases}});
});

it('疑似含凭据的文档在浏览器内拦截，校对移除后才提交',async ()=>{
  await mount();
  const input = document.querySelector<HTMLInputElement>('input[type=file]')!;
  await flush(()=>{
    const text = 'Bearer ' + crypto.randomUUID();
    Object.defineProperty(input,'files',{value:[new File([text],'接口.txt')]});
    input.dispatchEvent(new Event('change',{bubbles:true}));
  });
  await click('生成种子问题');
  expect(document.querySelector('[role=alert]')?.textContent).toContain('移除敏感内容');
  expect(writes.length).toBe(0);
  await fill('文档文字 接口.txt','订单号');
  await click('生成种子问题');
  expect(writes[0].body.materials).toEqual([{name:'接口.txt',content:'订单号'}]);
});
