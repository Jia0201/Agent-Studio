import { test, expect } from '@playwright/test';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import { uiFixture, appId, modelId } from './ui-fixtures';

const candidate = 'ffffffff-ffff-4fff-8fff-ffffffffffff';
const sample = {input:'订单未找到时如何处理？',expected_text:'提示未找到订单，建议核对订单号。',rubrics:['不能声称订单已发货']};
const expanded = {input:'顾客没有提供订单号怎么办？',expected_text:'请先提供订单号。',rubrics:['说明需要订单号']};
const doc = '# 订单查询\n找不到订单时提示核对订单号。缺少订单号时先向顾客询问。';

test('用需求文档创建种子、扩写、确认，提交机评并复核指定用例', async ({page}) => {
  test.setTimeout(100_000);
  const dir = resolve('../output/judge-check/browser');
  await mkdir(dir, {recursive:true});
  const problems:string[] = [];
  page.on('pageerror', err => problems.push(err.name));
  await uiFixture(page);
  let suite: {id:string;version_id:string;cases:{id:string;name:string}[]} | undefined;
  let report: Record<string,unknown> | undefined;
  let approved=false, requestId='', jobReads=0;
  const writes: string[] = [];
  const reviews: Record<string,unknown>[] = [];
  await page.route('**/api/**', async route=>{
    const req=route.request(), path=new URL(req.url()).pathname;
    const reply=(json:unknown,status=200)=>route.fulfill({json,status});
    if (path==='/api/model-default') return reply({deploymentId:modelId,models:[
      {id:modelId,name:'订单质量检查',model:'test-model',runtimes:['agentscope']},
      {id:candidate,name:'其他底座模型',model:'test-model',runtimes:['pi']},
    ]});
    if (path==='/api/agent-applications/'+appId+'/versions') return reply({items:[{id:'release',applicationVersionId:candidate,version:2}]});
    if (!path.startsWith('/api/eval/v1/')) return route.fallback();
    const endpoint=path.slice('/api/eval/v1/'.length);
    if (req.method()==='GET') {
      if (endpoint==='suites') return reply({items:suite ? [suite]:[]});
      if (endpoint==='experiments') return reply({items:report ? [report]:[]});
      if (endpoint==='reviews') return reply({items:reviews,calibration:{count:reviews.length,exact_agreement:reviews.length?1:null}});
      if (endpoint==='approvals/rev-1') return reply({approved});
      if (requestId && endpoint==='jobs/'+requestId && suite) {
        jobReads++;
        if (jobReads===1) return reply({status:'running',request_id:requestId});
        const created='2026-12-10T01:00:00Z';
        report={id:'exp-1',name:'订单查询 · 版本 2',application_id:appId,suite_id:suite.id,suite_version_id:suite.version_id,
          suite_name:'订单查询回归',candidate_version_id:candidate,runner:'studio_platform',judge_deployment_id:modelId,
          trials:1,status:'completed',created_at:created,completed_at:created,
          summary:{total_trials:2,candidate_pass_rate:0.5,candidate_passed_cases:1,candidate_flaky_cases:0,candidate_failed_cases:1,
            candidate_pass_at_k:0.5,candidate_pass_power_k:0.5,candidate_avg_score:0.73,avg_latency_ms:260,total_cost_usd:0},
          case_stats:suite.cases.map((c,i)=>({case_id:c.id,case_name:c.name,version_label:'candidate',trials:1,
            pass_rate:i?0:1,pass_power_k:{1:i?0:1},avg_score:i?0.5:0.96,status:i?'failed':'passed',failures:i?['未提示用户输入订单号']:[]})),
          trial_results:suite.cases.map((c,i)=>({case_id:c.id,case_name:c.name,trial_index:0,version_label:'candidate',passed:!i,
            judge_run_id:'judge-'+i,transcript:{output_text:i?'请再试一次。':'未找到该订单，请核对订单号。',tool_calls:[]},
            grader_results:[{grader_name:'评测助手',grader_type:'llm_rubric',tier:'model',judge_mode:'evaluation_agent',threshold:.7,
              score:i?.50:.96,meaningful:true,needs_review:!!i,passed:!i,label:i?'review_required':'good_case',
              explanation:i?'缺少订单号，应先询问订单号。':'明确说明未找到订单并提示核对。'}]})),
        };
        return reply({status:'completed',request_id:requestId,experiment:report});
      }
      return reply({code:'UNEXPECTED'},404);
    }
    writes.push(endpoint);
    const input=req.postDataJSON(), key=req.headers()['idempotency-key'];
    expect(req.headers()['x-studio-request']).toBe('1');
    expect(key).toBeTruthy();
    if (endpoint==='generations') {
      expect(input.count).toBe(1);
      expect(input.materials[0].content).toContain('提示核对订单号');
      expect(input.deployment_id).toBe(modelId);
      if (input.stage==='expand') {
        expect(input.confirmed_seeds).toBe(true);
        expect(input.seeds).toEqual([sample]);
      }
      return reply({items:[input.stage==='seed'?sample:expanded],run_id:'run-'+input.stage});
    }
    if (endpoint==='suites') {
      expect(input.cases).toHaveLength(2);
      expect(input.evaluation_plan.seeds).toHaveLength(1);
      expect(input.application_id).toBe(appId);
      suite={...input,id:'suite-1',version_id:'rev-1',revision:1};
      return reply(suite,201);
    }
    if (endpoint==='approvals') {
      expect(input).toEqual({suite_id:'suite-1',suite_version_id:'rev-1'});
      approved=true;
      return reply({approved});
    }
    if (endpoint==='jobs') {
      expect(approved).toBe(true);
      expect(input).toEqual({suite_id:'suite-1',suite_version_id:'rev-1',candidate_version_id:candidate,
        judge_deployment_id:modelId,trials:1,confirmed_run_count:2});
      requestId=key;
      return reply({status:'running',request_id:requestId},202);
    }
    if (endpoint==='reviews') {
      expect(input).toMatchObject({experiment_id:'exp-1',case_id:suite?.cases[1].id,trial_index:0,passed:false});
      expect(input.reviewer).toBeUndefined();
      reviews.push({...input,id:'review-1',reviewer:'member'});
      return reply(reviews[0],201);
    }
    return reply({code:'UNEXPECTED'},400);
  });

  const button = (name:string) => page.getByRole('button',{name,exact:true});
  async function check(stage:string) {
    for (const [width,height] of [[1920,1080],[390,844],[1440,900]]) {
      await page.setViewportSize({width,height});
      await page.evaluate(()=>document.fonts.ready);
      await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth-innerWidth)).toBeLessThanOrEqual(1);
      const region = page.locator('[role=dialog],.evalc-workpage').first();
      const content = await region.isVisible() ? region : page.locator('.evalc-stage');
      await expect.poll(()=>content.evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1);
      if (stage === '09-feedback') {
        await page.getByText(/人工复核 · 未通过/).evaluate(el => el.scrollIntoView({block:'center',behavior:'instant'}));
        await expect(button('人工不通过')).toBeInViewport();
      } else if (stage === '08-report') {
        const report = width < 680 ? page.locator('.evalc-cases') : page.getByRole('region',{name:'评测实验质量门禁指标'});
        await report.evaluate(el => el.scrollIntoView({block:'start',behavior:'instant'}));
        await expect(button(expanded.input+' · 待人工复核')).toBeInViewport();
      }
      await page.screenshot({path:dir+'/'+stage+'-'+width+'.png',animations:'disabled'});
    }
  }
  await page.goto('/evaluations');
  await expect(button('生成评测集')).toBeEnabled({timeout:25000});
  await check('01-empty');
  await button('生成评测集').click();
  await page.getByLabel('评测集名称',{exact:true}).fill('订单查询回归');
  await page.getByLabel('业务场景',{exact:true}).fill('订单状态查询与异常反馈');
  await page.getByLabel('评分标准',{exact:true}).fill('依照订单查询接口的约定回复，并给出可用的下一步建议。');
  await page.getByLabel('种子数量',{exact:true}).fill('1');
  await page.getByLabel('选择参考文档').setInputFiles({name:'订单查询.md',mimeType:'text/markdown',buffer:Buffer.from(doc)});
  await expect(button('移除 订单查询.md')).toBeVisible();
  await check('02-material');
  await button('生成种子问题').click();
  await expect(page.getByLabel('种子 1 问题',{exact:true})).toHaveValue(sample.input);
  await page.getByLabel('扩写数量',{exact:true}).fill('1');
  await check('03-seed');
  await button('扩写测试集').click();
  await expect(page.getByLabel('用例 1 问题',{exact:true})).toHaveValue(expanded.input);
  await check('04-expanded');
  await button('人工确认').click();
  await expect(button('确认并生效')).toBeVisible();
  await check('05-review');
  expect(writes).toEqual(['generations','generations']);
  await button('确认并生效').click();
  await expect(button('运行评测')).toBeEnabled();
  await button('评测助手模型').click();
  await expect(page.getByRole('option',{name:/其他底座模型/})).toHaveCount(0);
  await page.keyboard.press('Escape');
  await check('06-ready');
  await button('运行评测').click();
  await expect(page.getByText(/智能体执行 2 次/)).toBeVisible();
  await check('07-confirm');
  expect(writes).toEqual(['generations','generations','suites','approvals']);
  await button('确认运行').click();
  await expect(page.getByText('明确说明未找到订单并提示核对。')).toBeVisible({timeout:15000});
  await expect(page.getByRole('columnheader',{name:'评测助手判定'})).toBeVisible();
  await expect(page.getByRole('columnheader',{name:'综合状态'})).toBeVisible();
  await expect(button(sample.input+' · 优质回答')).toBeVisible();
  await expect(button(expanded.input+' · 待人工复核')).toBeVisible();
  await check('08-report');
  await button(expanded.input+' · 待人工复核').click();
  await expect(page.getByText('缺少订单号，应先询问订单号。')).toBeVisible();
  await page.getByLabel('人工校准评语').fill('缺少订单号时应主动询问。');
  await button('人工不通过').click();
  await expect(page.getByText(/人工复核 · 未通过/)).toBeVisible();
  await expect(button(expanded.input+' · 待人工复核')).toContainText('已复核');
  await check('09-feedback');
  expect(writes).toEqual(['generations','generations','suites','approvals','jobs','reviews']);
  expect(problems).toEqual([]);
});

test('系统设置仅向平台管理员展示已有入口及两个评测助手', async ({page}) => {
  const dir = resolve('../output/judge-check/browser');
  await mkdir(dir, {recursive:true});
  await uiFixture(page);
  let admin = false, reads = 0;
  await page.route('**/api/me/contexts', route => route.fulfill({json:{
    platformAdmin:admin, currentWorkspaceId:'workspace', items:[{
      workspaceId:'workspace',workspaceName:'页面验收空间',workspaceRole:'admin',
      tenantId:'tenant',tenantName:'验收租户',tenantRole:'admin',
    }],
  }}));
  await page.route('**/api/agent-builder/builtin', route => {
    reads++;
    const agents = [
      ['agent-builder','Agent 创建助手'], ['skill-builder','Skill 创建助手'],
      ['a2ui-builder','卡片设计助手'], ['evaluation-seed','种子问题生成助手'], ['evaluation','评测助手'],
    ].map(([id,name])=>({id,name,systemPrompt:name+'的系统提示词',version:'1.0',tools:[],engine:'AgentScope'}));
    return route.fulfill({json:{...agents[0],agents,models:[],sandboxMode:'execution',activity:[]}});
  });
  await page.goto('/settings?tab=builtin-agents');
  const tab = page.getByRole('button',{name:'内置智能体',exact:true});
  await expect(page.getByRole('heading',{name:'个人资料'})).toBeVisible({timeout:15000});
  await expect(tab).toHaveCount(0);
  expect(reads).toBe(0);
  admin = true;
  await page.reload();
  await expect(tab).toHaveAttribute('aria-pressed','true');
  const panel = page.getByRole('region',{name:'内置智能体'});
  await expect(panel.getByRole('article',{name:'种子问题生成助手'})).toBeVisible();
  const judge = panel.getByRole('article',{name:'评测助手',exact:true});
  await expect(judge).toBeVisible();
  for (const [width,height] of [[1920,1080],[390,844],[1440,900]]) {
    await page.setViewportSize({width,height});
    await judge.scrollIntoViewIfNeeded();
    await expect.poll(()=>panel.evaluate(el=>el.scrollWidth-el.clientWidth)).toBeLessThanOrEqual(1);
    await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth-innerWidth)).toBeLessThanOrEqual(1);
    await page.screenshot({path:dir+'/10-builtin-'+width+'.png',animations:'disabled'});
  }
  await expect(panel.getByText('会话权限', {exact:true})).toHaveCount(0);
  await expect(panel.getByText('当前空间可用的模型', {exact:true})).toHaveCount(0);
  await judge.getByText('系统提示词与工具').click();
  await expect(judge.getByText('评测助手的系统提示词')).toBeVisible();
  await expect(panel.getByRole('textbox')).toHaveCount(0);
});
