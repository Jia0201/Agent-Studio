// @vitest-environment jsdom
import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {afterEach,beforeEach,expect,it,vi} from 'vitest';
import {AgentSidebar} from '@/layout/AgentSidebar';
import {EvalCenterWorkspace} from '../EvalCenterWorkspace';

let client:QueryClient, host:HTMLDivElement, root:Root;
const settle=async(fn?:()=>void)=>{
  await act(async()=>{fn?.();await new Promise(resolve=>setTimeout(resolve,10));});
  await act(async()=>{await new Promise(resolve=>setTimeout(resolve,10));});
};
beforeEach(()=>{
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  client=new QueryClient({defaultOptions:{queries:{retry:false}}});
  client.setQueryData(['actor'],{tenantId:'tenant',workspaceId:'space',userId:'member',role:'member'});
  host=document.createElement('div');
  document.body.append(host);
  root=createRoot(host);
});
afterEach(async()=>{
  await act(async()=>root.unmount());host.remove();client.clear();
  window.history.replaceState(null,'','/');vi.unstubAllGlobals();
});
async function mount(path:string){
  history.replaceState(null,'',path);
  await settle(()=>root.render(<QueryClientProvider client={client}><EvalCenterWorkspace onHref={vi.fn()}/></QueryClientProvider>));
}
const click=async(text:string)=>{
  const button=[...host.querySelectorAll('button')].find(n=>(n.getAttribute('aria-label')||n.textContent?.trim())===text);
  expect(button?.disabled,text).toBe(false);
  await settle(()=>button?.click());
};
it('侧栏只保留三个二级入口，当前子页高亮',async()=>{
  await settle(()=>root.render(<AgentSidebar page="evaluation-datasets" expanded onNavigate={vi.fn()} close={vi.fn()}/>));
  const menu=host.querySelector('button[aria-label="评测中心"]')!.parentElement!;
  expect([...menu.querySelectorAll('a')].map(a=>[a.textContent,a.getAttribute('href')])).toEqual([
    ['评测','/evaluations'],['评测集','/evaluations/datasets'],['模板与评分器','/evaluations/templates'],
  ]);
  expect(menu.querySelector('a[aria-current=page]')?.textContent).toBe('评测集');
});
it('从评测集返回时，智能体分页直接定位到所选对象',async()=>{
  const apps=Array.from({length:22},(_,i)=>({id:'app-'+i,name:'智能体 '+i}));
  vi.stubGlobal('fetch',vi.fn(async(url:string)=>Response.json({items:url.endsWith('/agent-applications')?apps:[]})));
  await mount('/evaluations?agent=app-21');
  expect(host.querySelector('aside button[aria-pressed=true]')?.textContent).toContain('智能体 21');
  expect(host.querySelector('aside button[title="智能体 0"]')).toBeNull();
});
it('万条用例只渲染当前页且能搜索末条；只使用当前版本的结果',async()=>{
  const suite={id:'suite',name:'工单',version_id:'v2',application_id:'app',revision:2,
    cases:Array.from({length:10000},(_,i)=>({id:'q'+i,input:'查询工单'+i,expected_text:'已完成'}))};
  const scope={suite_id:'suite',application_id:'app',suite_version_id:'v2'};
  const report={...scope,id:'latest',created_at:'2026-12-26T00:00:00Z',
    parts:Array.from({length:100},(_,i)=>({id:'part-'+i,offset:i*100,count:100,passed:100}))};
  const reads:string[]=[];
  vi.stubGlobal('fetch',vi.fn(async(url:string)=>{
    if (url.includes('/experiments/part-')) {
      const id=url.split('/').pop()!;
      reads.push(id);
      return Response.json({...scope,id,trial_results:[{case_id:id==='part-99'?'q9999':'q0',trial_index:0,
        version_label:'candidate',transcript:{output_text:'本轮结果 '+id}}]});
    }
    return Response.json({items:url.endsWith('suites')?[suite]:
      url.endsWith('experiments')?[{...scope,id:'old',suite_version_id:'v1',
        trial_results:[{case_id:'q0',version_label:'candidate',transcript:{output_text:'旧版结果'}}]},report]:[{id:'app',name:'工单助手'}]});
  }));
  await mount('/evaluations/datasets?suite=suite');
  expect(host.querySelectorAll('tbody tr')).toHaveLength(12);
  await settle();
  expect(host.textContent).not.toContain('旧版结果');
  expect(host.textContent).toContain('本轮结果 part-0');
  const field=host.querySelector('input[aria-label="搜索用例"]')!;
  await settle(()=>{
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(field,'工单9999');
    field.dispatchEvent(new Event('input',{bubbles:true}));
  });
  expect(host.querySelectorAll('tbody tr')).toHaveLength(1);
  expect(host.querySelector('tbody')?.textContent).toContain('查询工单9999');
  await settle();
  expect(host.textContent).toContain('本轮结果 part-99');
  expect(reads).toEqual(['part-0','part-99']);
});
it.each(['knowledge','skill'])('%s 仅确认后发送一次任务并按版本读取结果',async kind=>{
  const writes:unknown[]=[];
  const suite={id:'s1',name:'查询',revision:1,version_id:'version-1',application_id:'knowledge:kb',
    cases:[{id:'q1',input:'查进度',expected_text:'已发货'}],skill:{name:'查订单',skill_id:'sk',published_version:'1',content_digest:'a'.repeat(64)},
    trigger_queries:[],benchmark_cases:[{id:'q1',name:'查询物流',prompt:'{}',expected_assertions:['完成'],expected_files:[],rubrics:[],forbidden_patterns:[]}]};
  vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL,init:RequestInit={})=>{
    const path=String(input);
    if(init.method==='POST') {
      const request_id=new Headers(init.headers).get('Idempotency-Key');
      writes.push([path,JSON.parse(String(init.body))]);
      return Response.json({request_id,status:'completed',experiment:{id:'r',suite_id:'s1',kind,revision:1,
        created_at:'2026-12-20T13:00:00Z',summary:{total_cases:1,candidate_passed_cases:1},
        results:[{case_id:'q1',passed:true,operation_id:'op-test',output:'脚本已完成',rank:2,document_id:'doc-test'}]}});
    }
    return Response.json({items:path.endsWith('/knowledge-bases')?[{id:'kb',name:'售后手册'}]:path.endsWith('suites')?[suite]:[]});
  }));
  await mount('/evaluations/datasets?kind='+kind+'&suite=s1');
  await click(kind==='skill'?'运行沙箱脚本':'运行检索评测');
  expect(writes).toHaveLength(0);
  await click('确认执行 1 条');
  expect(writes).toEqual([['/api/eval/v1/checks/jobs',{suite_id:'s1',kind,revision:1,confirmed_run_count:1}]]);
  expect(host.querySelector('tbody')?.textContent).toContain(kind==='skill'?'脚本已完成':'doc-test');
});
it('模板页默认选定目标，创建成功后直接打开对应评测集',async()=>{
  const writes:string[]=[];
  const suite={id:'created',application_id:'a1',version_id:'rev',revision:1,name:'工单回归',cases:[{id:'q',input:'查询售后'}]};
  vi.stubGlobal('fetch',vi.fn(async(input:RequestInfo|URL,init:RequestInit={})=>{
    const path=String(input);
    if(init.method==='POST'){writes.push(path);return Response.json({kind:'agent',suite});}
    return Response.json({items:path.endsWith('agent-applications')?[{id:'a1',name:'工单助手'}]:
      path.endsWith('templates')?[{id:'orders',kind:'agent',name:'工单',tags:[]}]:path.endsWith('suites')?[suite]:[]});
  }));
  await mount('/evaluations/templates');
  await click('一键生成并打开');
  expect(writes).toHaveLength(1);
  expect(writes[0]).toContain('application_id=a1');
  expect(location.pathname).toBe('/evaluations/datasets');
  expect(host.querySelector('tbody')?.textContent).toContain('查询售后');
});

it.each([true,false])('已发布 Skill 只向挂载版本派发，功能用例需要机评模型（含功能用例 %s）',async tasks=>{
  const app='30000000-0000-4000-8000-000000000001';
  const version='30000000-0000-4000-8000-000000000002';
  const skill='30000000-0000-4000-8000-000000000003';
  const judge='30000000-0000-4000-8000-000000000004';
  const suite={id:'s1',name:'物流触发',revision:2,skill:{name:'订单检查',skill_id:skill,published_version:'1',content_digest:'b'.repeat(64)},
    trigger_queries:[{id:'t1',query:'请查询物流',should_trigger:true}],
    benchmark_cases:tasks?[{id:'q1',prompt:'包裹在哪',expected_assertions:['已签收'],rubrics:[],expected_files:[],forbidden_patterns:[]}]:[]};
  const writes:unknown[]=[];
  const reads:string[]=[];
  vi.stubGlobal('fetch',vi.fn(async(url:string,init:RequestInit={})=>{
    if(init.method==='POST'){
      const req=JSON.parse(String(init.body));
      writes.push([url,req]);
      const request_id=new Headers(init.headers).get('Idempotency-Key');
      const item={run_id:'target-run',activation:'loaded',passed:true,latency_ms:23,output:'网关返回的摘要'};
      return Response.json({request_id,status:'completed',experiment:{...req,id:'check-run',runner:'skill_agent',
        skill_id:skill,published_version:'1',created_at:'2026-12-20T13:00:00Z',
        summary:{total_cases:tasks?2:1,candidate_passed_cases:1,review_cases:0,baseline_cases:0,triggers:{attempts:1,unknown:0,f1:1,precision:1,recall:1}},
        results:[{case_id:'t1',type:'trigger',passed:true,attempts:[{candidate:item}]}]}});
    }
    reads.push(url);
    if(url.endsWith('model-default'))return Response.json({deploymentId:judge,models:[{id:judge,name:'评测助手',model:'m'}]});
    if(url.includes('skill-workspaces'))return Response.json({items:[],page:1,total:0,pageSize:12});
    const items=url.endsWith('skills/suites')?[suite]:
      url.endsWith('agent-applications')?[{id:app,publishedVersion:2,name:'客服'}]:
      url.endsWith('/versions')?[{id:version,version:2,definition:{members:[{skills:[{id:skill,revision:'1'}]}]}}]:[];
    return Response.json({items});
  }));
  await mount('/evaluations?mode=skills');
  await settle();await settle();
  expect(host.textContent).not.toContain('Skill 发布门禁');
  await click('运行 Skill 评测');
  expect(writes).toEqual([]);
  await click(tasks?'确认执行 2 次':'确认执行 1 次');
  expect(writes).toEqual([['/api/eval/v1/checks/jobs',{kind:'skill_agent',suite_id:'s1',revision:2,trials:1,
    threshold:0.7,application_id:app,candidate_version_id:version,confirmed_run_count:tasks?2:1,
    ...(tasks?{judge_deployment_id:judge}:{})}]]);
  expect(reads.some(u=>u.includes('/model-default'))).toBe(tasks);
  expect(host.textContent).toContain('网关返回的摘要');
  expect(host.textContent).toContain('已触发');
  expect(host.textContent).toContain('触发 F1 100.0%');
  expect(host.textContent).not.toContain(' NaN');
});
