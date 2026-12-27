// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { EvalCenterWorkspace } from '../EvalCenterWorkspace';
import { TestWorkspace } from '@/features/agents/components/TestWorkspace';

const app = 'app-1';
const suite = {
  id: 'suite-1', version_id: 'rev-1', revision: 1, name: '订单样例', application_id: app, description: '订单状态',
  default_graders: [
    {name:'工具调用',type:'tool_assertions',threshold:0.9,weight:2},
    {name:'自定义预算',type:'efficiency_budget',threshold:1,params:{max_latency_ms:8000,max_tokens:400}},
  ],
  cases: [{
    id:'lookup', name:'查询订单', input:'查订单', expected_text:'发货', must_call:['find'], must_not_call:[],
    expected_trajectory:[{name:'find',args_subset:{status:'sent'}}], trajectory_match_mode:'EXACT',
    expected_outcome:{},rubrics:['回答清晰'],graders:[{name:'检查结果',type:'contains',threshold:1}],
  }],
};
const other = {...suite, id:'suite-2', version_id:'rev-2', name:'新建样例'};
const experiment = {
  id:'exp-1', name:'订单实验', application_id:app, suite_id:suite.id, suite_version_id:suite.version_id,
  suite_name:suite.name, candidate_version_id:'candidate', trials:2, status:'completed',created_at:'2026-12-10T01:00:00Z',
  summary:{total_cases:1,total_trials:2,candidate_passed_cases:0,candidate_flaky_cases:1,candidate_failed_cases:0,
    candidate_pass_rate:0.5,candidate_pass_at_k:1,candidate_pass_power_k:0.25,candidate_avg_score:0.5,total_cost_usd:0,avg_latency_ms:30},
  case_stats:[{case_id:'lookup',case_name:'查询订单',version_label:'candidate',trials:2,
    pass_rate:0.5,pass_power_k:{'2':0.25},avg_score:0.5,status:'flaky',failures:['未发货']}],
  trial_results:[0,1].map(trial_index=>({trial_index,case_id:'lookup',case_name:'查询订单',version_label:'candidate',
    passed:trial_index===1,grader_results:[],transcript:{output_text:'候选输出'+trial_index,tool_calls:[]}})),
};
const writes: Array<{path:string; body:Record<string, unknown>; headers:Headers}> = [];
let host:HTMLDivElement, root:Root, client:QueryClient;
let suites: Array<typeof suite>;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({defaultOptions:{queries:{retry:false}}});
  client.setQueryData(['actor'],{userId:'reviewer-42',workspaceId:'space',tenantId:'tenant',role:'member'});
  writes.length = 0;
  suites = [suite,other];
  vi.stubGlobal('fetch',vi.fn(async (input:RequestInfo|URL,init:RequestInit={})=>{
    const path = String(input).split('?')[0];
    if (init.method && init.method !== 'GET') {
      const body = JSON.parse(String(init.body));
      writes.push({path,body,headers:new Headers(init.headers)});
      return Response.json(path.endsWith('/experiments') ? experiment : {...suite,...body});
    }
    if (path==='/api/agent-applications') return Response.json({items:[{id:app,name:'订单助手'}]});
    if (path.endsWith('/versions')) return Response.json({items:[{id:'v1',version:1}]});
    if (path.endsWith('/suites')) return Response.json({items:suites});
    if (path.endsWith('/experiments')) return Response.json({items:[experiment]});
    if (path.endsWith('/reviews')) return Response.json({items:[],calibration:{count:0,exact_agreement:null,cohens_kappa:null}});
    return Response.json({items:[]});
  }));
});
afterEach(async ()=>{
  await act(async ()=>root.unmount());
  host.remove();
  client.clear();
  window.history.replaceState(null,'','/');
  vi.unstubAllGlobals();
});
async function flush(work?:()=>void) {
  await act(async ()=>{work?.(); await new Promise(resolve=>setTimeout(resolve,10));});
}
async function mount(single=false) {
  await flush(()=>root.render(<QueryClientProvider client={client}>
    {single ? <TestWorkspace applicationId={app} onRun={vi.fn()} /> : <EvalCenterWorkspace onHref={vi.fn()}/>}
  </QueryClientProvider>));
  await flush();
}
async function click(label:string) {
  const node = [...document.querySelectorAll('button')].find(el=>el.textContent?.trim().startsWith(label));
  if (!node) throw new Error('未找到按钮 '+label);
  await flush(()=>node.click());
}

it('切换评测集和历史实验时联动用例、报告和复核目标', async ()=>{
  await mount();
  expect(host.textContent).toContain('候选输出0');
  await choose('评测集','新建样例 · v1 · 1 条');
  expect(host.textContent).not.toContain('候选输出0');
  expect(host.querySelector('a[download]')).toBeNull();
  expect(host.querySelector('.evalc-preview')).toBeNull();
  await choose('评测集','订单样例 · v1 · 1 条');
  expect(host.textContent).toContain('候选输出0');
  expect(host.querySelector('button[aria-label="评测记录"]')?.textContent).toContain('订单实验');
});

it('还原同版本自动截短的题目，单一判定保留一致率并解释 κ 不可用', async ()=>{
  const prefix = '物流'.repeat(24);
  const input = prefix + '需要提供验证码吗？';
  const item = {...suite.cases[0],name:prefix,input};
  suites = [{...suite,cases:[item]}];
  const report = {...experiment,
    case_stats:experiment.case_stats.map(stat=>({...stat,case_name:prefix})),
    trial_results:experiment.trial_results.map(t=>({...t,case_name:prefix})),
  };
  const original = fetch;
  vi.stubGlobal('fetch',vi.fn(async (url:RequestInfo|URL,init?:RequestInit)=>{
    const path = String(url).split('?')[0];
    if (path.endsWith('/experiments')) return Response.json({items:[report]});
    if (path.endsWith('/reviews')) return Response.json({items:[],calibration:{count:2,exact_agreement:1,cohens_kappa:null}});
    return original(url,init);
  }));
  await mount();
  await flush();
  expect(host.querySelector('tbody .evalc-case-title')?.textContent).toBe(input);
  expect(host.querySelector('.evalc-detail-card h2')?.textContent).toBe(input);
  const calibration = host.querySelector('.evalc-metric-card:last-child')?.textContent;
  expect(calibration).toContain('100%');
  expect(calibration).toContain('判定只有一类，无法计算 κ');
});

it('在报告中保留作者自定义的用例名，未复核时不显示单一判定提示', async ()=>{
  await mount();
  expect(host.querySelector('.evalc-detail-card h2')?.textContent).toBe('查询订单');
  expect(host.textContent).not.toContain('判定只有一类');
});

it.each([false,true])('不展示另一版本或其他评测集的报告，单智能体 %s',async single=>{
  suites=[{...suite,version_id:'new',revision:2}];
  await mount(single);
  expect(host.textContent).not.toContain('候选输出0');
  expect(vi.mocked(fetch).mock.calls.some(([url])=>String(url).includes('/reviews'))).toBe(false);
});

it.each([false,true])('使用服务端数值键显示稳定率，按实际轮次复核，单智能体 %s',async single=>{
  await mount(single);
  expect(host.querySelector('tbody')?.textContent).toContain('25%');
  await click('第 2 轮');
  expect(host.textContent).toContain('候选输出1');
  await click('人工通过');
  expect(writes).toHaveLength(1);
  expect(writes[0].body).toMatchObject({experiment_id:'exp-1',case_id:'lookup',trial_index:1,passed:true});
  expect(writes[0].body.reviewer).not.toBe('studio-operator');
});

it.each([false,true])('编辑保留默认与用例评分器、工具参数和修订号，单智能体 %s',async single=>{
  await mount(single);
  await click('编辑用例');
  await click('保存评测集');
  expect(writes).toHaveLength(1);
  expect(writes[0].headers.get('If-Match')).toBe('1');
  expect(writes[0].body.default_graders).toEqual(suite.default_graders);
  expect(writes[0].body.cases).toEqual(suite.cases);
});

const version = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const deployment = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const otherVersion = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';

function wireMachine(options:{context?:boolean;approved?:boolean; noModel?:boolean; noVersion?:boolean; status?:'running'|'unknown'|'timeout'|'mismatch'|'failed'}={}) {
  let requestId = '';
  let done = false;
  const rows=options.context ? suite.cases.map(c=>({...c,context_queries:['上次退货','第二个订单']})) : suite.cases;
  const plan = {scenario:'订单查询',criteria:'按接口说明状态',threshold:0.7,seeds:rows};
  const report = {...experiment,runner:'studio_platform',judge_deployment_id:deployment,candidate_version_id:version,
    trial_results:experiment.trial_results.map(t=>({...t,judge_run_id:'judge-1',grader_results:[
      {grader_name:'助手',grader_type:'llm_rubric',judge_mode:'evaluation_agent',tier:'model',threshold:0.7,
        score:0.67,label:'review_required',needs_review:true,meaningful:true,passed:false,explanation:'订单状态需要复核'},
    ]})),
  };
  vi.stubGlobal('fetch',vi.fn(async (input:RequestInfo|URL,init:RequestInit={})=>{
    const path = String(input).split('?')[0];
    if (init.method === 'POST') {
      const headers = new Headers(init.headers);
      const body = JSON.parse(String(init.body));
      writes.push({path,body,headers});
      requestId = headers.get('Idempotency-Key') ?? '';
      if (path.endsWith('/experiments')) return Response.json({...experiment,runner:'local_simulator'});
      if (options.status === 'timeout') throw new TypeError('fetch failed');
      if (options.status === 'failed') return Response.json({status:'failed',request_id:requestId,code:'EVALUATION_TARGET_FAILED'});
      return Response.json({status:options.status==='unknown' ? 'unknown':'running',request_id:requestId},{status:202});
    }
    if (requestId && path.endsWith('/jobs/'+requestId)) {
      done = true;
      return Response.json({status:'completed',request_id:requestId,
        experiment:options.status==='mismatch' ? {...report,suite_version_id:'different'} : report});
    }
    if (path==='/api/agent-applications') return Response.json({items:[{id:app,name:'订单助手'}]});
    if (path.endsWith('/versions')) return Response.json({items:options.noVersion ? [] : [
      {id:'release-1',applicationVersionId:version,version:3},{id:otherVersion,version:1},
    ]});
    if (path.endsWith('/suites')) return Response.json({items:[{...suite,cases:rows,evaluation_plan:plan}]});
    if (path.endsWith('/experiments')) return Response.json({items:done ? [report]:[]});
    if (path.endsWith('/reviews')) return Response.json({items:[],calibration:{count:0}});
    if (path.endsWith('/model-default')) return Response.json({deploymentId:deployment,
      models:options.noModel ? []:[{id:deployment,model:'test-model',name:'机评模型'}]});
    if (path.endsWith('/approvals/rev-1')) return Response.json({approved:options.approved!==false});
    throw new Error('未声明请求 ' + path);
  }));
}
function runButton() {
  return [...host.querySelectorAll('button')].find(node => node.textContent?.trim()==='运行评测')!;
}
async function choose(label:string,option:string) {
  await flush(()=>host.querySelector<HTMLButtonElement>('button[aria-label="'+label+'"]')!.click());
  const item = [...document.querySelectorAll<HTMLButtonElement>('button[role=option]')]
    .find(el=>el.textContent?.trim()===option);
  if (!item) throw new Error('选项不存在 '+option);
  await flush(() => item.click());
  await flush();
}

it.each([{approved:false},{noModel:true},{noVersion:true}])('缺失机评前置条件时不派发 %o',async options=>{
  wireMachine(options);
  await mount();
  await flush();
  expect(runButton().disabled).toBe(true);
  expect(writes).toHaveLength(0);
});

it.each([true,false])('上下文连续提问 %s，确认消息数与独立评测次数分开计算',async enabled=>{
  wireMachine({context:true,status:'unknown'});
  await mount();await flush();
  if(!enabled) await choose('上下文','只发最终问题');
  await choose('重复次数','2 轮');
  await click('运行评测');
  const turns=enabled?6:2;
  expect(document.querySelector('[role="dialog"]')?.textContent).toContain('智能体执行 '+turns+' 次，评测助手机评 2 次');
  await click('确认运行');
  expect(writes[0].body).toMatchObject({confirmed_run_count:2,confirmed_turn_count:turns,context_mode:enabled?'continue':'single'});
});

it('真实机评固定已确认版本、基线和模型，仅提交一次，轮询后显示评分理由',async()=>{
  wireMachine();
  await mount();
  await flush();
  await choose('基线版本','v1');
  await choose('重复次数','2 轮');
  expect(runButton().disabled,host.textContent ?? '').toBe(false);
  await click('运行评测');
  expect(document.querySelector('[role="dialog"]')?.textContent).toContain('智能体执行 4 次，评测助手机评 4 次');
  expect(writes).toHaveLength(0);
  await click('确认运行');
  await flush();
  expect(writes).toHaveLength(1);
  expect(writes[0].path).toBe('/api/eval/v1/jobs');
  expect(writes[0].body).toEqual({suite_id:'suite-1',suite_version_id:'rev-1',candidate_version_id:version,
    baseline_version_id:otherVersion,judge_deployment_id:deployment,trials:2,confirmed_run_count:4});
  expect(writes[0].headers.get('Idempotency-Key')).toMatch(/^[a-f\d-]{36}$/);
  expect(writes[0].headers.get('X-Studio-Request')).toBe('1');
  await act(async () => {
    await vi.waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([url]) =>
      String(url).startsWith('/api/eval/v1/jobs/'))).toBe(true), {timeout:4500});
  });
  await flush();
  expect(host.textContent).toContain('订单状态需要复核');
  expect(host.textContent).toContain('待人工复核');
  expect(host.textContent).toContain('judge-1');
});

it('执行服务失败时提示检查连接，不能冒充不合格回答或自动补发',async()=>{
  wireMachine({status:'failed'});
  await mount();
  await flush();
  await click('运行评测');
  await click('确认运行');
  await flush();
  expect(host.textContent).toContain('请先检查执行服务连接');
  expect(host.textContent).not.toContain('不合格回答');
  expect(writes).toHaveLength(1);
});

it.each(['unknown','timeout','mismatch'] as const)('未知提交或错误的报告不重复派发，通过原请求号查证 %s',async status=>{
  wireMachine({status});
  await mount(true);
  await flush();
  expect(runButton().disabled,host.textContent ?? '').toBe(false);
  await click('运行评测');
  await click('确认运行');
  await flush();
  expect(writes).toHaveLength(1);
  const id = writes[0].headers.get('Idempotency-Key')!;
  expect(host.textContent).toContain(id);
  expect(host.textContent).not.toContain('订单状态需要复核');
  expect(runButton().disabled).toBe(true);
  await click('核对状态');
  await flush();
  expect(writes).toHaveLength(1);
  expect(vi.mocked(fetch).mock.calls.some(([url])=>url==='/api/eval/v1/jobs/'+id)).toBe(true);
  if (status==='mismatch') expect(host.textContent).not.toContain('订单状态需要复核');
  else expect(host.textContent).toContain('订单状态需要复核');
});

it('切换到离线模拟时不提交模型或平台版本',async()=>{
  wireMachine({approved:false});
  await mount();
  await flush();
  await choose('评测执行器','离线模拟');
  await click('运行模拟');
  expect(writes).toHaveLength(1);
  expect(writes[0].path).toBe('/api/eval/v1/experiments');
  expect(writes[0].body).toMatchObject({candidate_target:{runner:'local_simulator'}});
  expect(writes[0].body).not.toHaveProperty('judge_deployment_id');
  expect(writes[0].body.candidate_version_id).not.toBe(version);
});

it('用例目录区分综合状态与每轮助手判定，忽略基线，点击复核轮次定位对应输出', async () => {
  const original=vi.mocked(fetch).getMockImplementation()!;
  const results = ['good_case','review_required','not_meaningful','bad_case'].map((label,i) => ({
    ...experiment.trial_results[0],trial_index:i,judge_run_id:'judge-'+i,
    transcript:{run_id:'target-'+i, output_text:'第'+(i+1)+'轮候选回答',tool_calls:[]},
    grader_results:[{grader_name:'助手',grader_type:'llm_rubric',judge_mode:'evaluation_agent',tier:'model',
      threshold:0.7,score:i===0 ? 0.8 : 0.3,label,needs_review:i===1 || i===2,meaningful:i!==2,passed:i===0,explanation:'机评依据'}],
  }));
  const report={...experiment,runner:'studio_platform',trials:4,
    case_stats:[{...experiment.case_stats[0],trials:4,pass_power_k:{'4':0.1}}],
    trial_results:[{...results[3],version_label:'baseline',trial_index:0, judge_run_id:'baseline-judge',
      transcript:{run_id:'baseline-run',output_text:'基线回答',tool_calls:[
        {name:'lookup',arguments:{input:'private-argument'}},{name:'confirm',arguments:{}},
      ]}},...results]};
  vi.mocked(fetch).mockImplementation((url,init) => {
    if (String(url).includes('/v1/experiments')) return Promise.resolve(Response.json({items:[report]}));
    if (String(url).includes('/reviews') && init?.method === 'GET' && writes.length) {
      return Promise.resolve(Response.json({items:writes.map((w,i)=>({id:String(i),...w.body})),calibration:{count:writes.length}}));
    }
    return original(url,init);
  });
  await mount();
  const row=host.querySelector('tbody tr')!;
  expect(host.querySelector('thead')?.textContent).toContain('综合状态');
  expect(host.querySelector('thead')?.textContent).toContain('评测助手判定');
  expect(row.textContent).toContain('波动');
  const decisions = [...row.querySelectorAll<HTMLButtonElement>('button[aria-pressed]')];
  expect(decisions.map(b=>b.textContent)).toEqual([
    '第 1 轮 · 优质回答','第 2 轮 · 待人工复核','第 3 轮 · 无评测意义 · 待复核','第 4 轮 · 不合格回答',
  ]);
  const counts = host.querySelector('[aria-label="候选机评判定分布"]')!;
  expect([...counts.querySelectorAll('.obs-pill')].map(el=>el.textContent))
    .toEqual(['优质回答 1','不合格回答 1','建议人工复核 1','无评测意义 1']);
  const baseline = host.querySelector('[aria-label="基线执行记录"]')!;
  expect(baseline.textContent).toContain('baseline-run');
  expect(baseline.textContent).toContain('lookup → confirm');
  expect(baseline.textContent).toContain('baseline-judge');
  expect(host.textContent).not.toContain('private-argument');
  await flush(()=>decisions[1].click());
  expect(host.querySelector('[aria-label="基线执行记录"]')).toBeNull();
  expect(host.querySelector('[aria-label="候选执行记录"]')?.textContent).toContain('target-1');
  expect(host.querySelector('[aria-label="候选执行记录"]')?.textContent).toContain('judge-1');
  expect(host.textContent).toContain('第2轮候选回答');
  expect(decisions[1].getAttribute('aria-pressed')).toBe('true');
  await click('人工不通过');
  expect(writes[0].body).toMatchObject({case_id:'lookup',trial_index:1,passed:false});
  await flush();
  expect(decisions[1].getAttribute('aria-label')).toContain('建议人工复核 · 已复核');
  expect(host.querySelector('.evalc-detail-card')?.textContent).not.toContain('待人工复核');
  expect(decisions[2].textContent).toContain('待复核');
  await flush(()=>decisions[2].click());
  await click('人工不通过');
  await flush();
  expect(decisions[2].getAttribute('aria-label')).toContain('无评测意义 · 已复核');
  expect(host.querySelector('.evalc-detail-card')?.textContent).not.toContain('待复核');
  expect(counts.textContent).toContain('不合格回答 1');
});

it('离线实验不显示助手判定',async()=>{
  await mount();
  expect(host.querySelector('thead')?.textContent).not.toContain('评测助手判定');
});
