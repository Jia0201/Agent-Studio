import { expect, test, type Page } from '@playwright/test';
import { appId, modelId, uiFixture } from './ui-fixtures';

const sizes = [
  { width: 1920, height: 1080 }, { width: 1440, height: 900 }, { width: 390, height: 844 },
];
const longId = 'afterSalesTicketLookupWithMissingOrderReferenceAndStatusHistory';
const suiteName = '售后工单查询与状态跟踪 · ' + longId;
const skillName = '工单流转与异常处理 · ' + longId;
const skill = {
  id: 'skill-orders', revision: 3, name: skillName, description: '核对订单状态查询',
  skill: {
    name: 'order-tracking', description: '查询订单进度',
    skill_markdown: '# 查询进度\n确认订单号并查询。', files: [],
  },
  trigger_queries: [{ id: 'delivery', query: '订单发货了吗？', should_trigger: true }],
  benchmark_cases: [{
    id: 'missing', name: '缺失订单号', prompt: '订单呢？', expected_assertions: ['询问订单号'],
    forbidden_patterns: [], expected_files: [], rubrics: [],
  }],
};
const samples = {
  suites: [
    { id:'returns', version_id:'rev-1', revision:1, name:'退货流程', application_id:appId, cases:[] },
    { id:'orders', version_id:'rev-2', revision:2, name:suiteName, application_id:appId,
      cases:[{id:'order', name:'订单标识不完整', input:'查询工单 ' + longId, expected_text:'请提供有效的订单号。', rubrics:[]}] },
  ],
  'skills/suites': [skill],
  'skills/runs': [{
    id: 'run-orders', runner:'legacy_simulation', suite_id: skill.id, suite_revision:skill.revision, created_at:'2026-12-13T00:00:00Z', skill_name: skill.skill.name, release_gate:'pass', overall_score:0.96,
    audit: { grade:'A', passed:true, line_count:2, estimated_tokens:14, overall_score:0.96,
      checks:[{id:'metadata', title:'元数据完整性', status:'pass', score:1, detail:'检查通过'}] },
  }],
  templates: [
    { id:'tools', name:'工具轨迹检查', kind:'agent', tags:['工具调用', '轨迹校验'],
      source:'Studio', description:'检查多步骤任务中的工具调用顺序和必要参数。' },
    { id:'skill', name:'订单 Skill 触发准确率评估', kind:'skill', tags:['触发词', '边界场景'],
      source:'Studio', description:'组合正反样例，比较加载前后的表现。' },
    { id:'boundary', name:'跨区域售后异常定位 · ' + longId, kind:'agent', tags:['异常处理'],
      source:'Studio', description:'验证异常返回、缺失标识和越权访问场景。' },
  ],
  graders: [
    {type:'exact_match', tier:'code', source:'Studio', name:'精确匹配参考答案'},
    {type:'llm_rubric', tier:'model', source:'Studio', name:'使用评分细则判定回答质量'},
    {type:'skill_trigger', tier:'skill', source:'Studio', name:'检查触发准确率'},
  ],
};

async function setup(page: Page) {
  await uiFixture(page);
  const state = { populated:false, fail:false, writes:[] as string[] };
  await page.route(url => url.pathname.startsWith('/api/'), async route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/api/skill-workspaces') return route.fulfill({json:{items:[], total:0, page:1, pageSize:12}});
    if (path === '/api/model-default') return route.fulfill({json:{
      deploymentId:modelId, models:[{id:modelId, name:'订单质量检查', model:'test-model', runtimes:['agentscope']}],
    }});
    if (path === '/api/agent-applications/' + appId + '/versions') return route.fulfill({json:{items:[]}});
    if (!path.startsWith('/api/eval/v1/')) return route.fallback();
    if (route.request().method() !== 'GET') {
      state.writes.push(path);
      return route.fulfill({status:405, json:{}});
    }
    if (state.fail && path === '/api/eval/v1/suites') return route.fulfill({status:503, json:{code:'EVALUATION_UNAVAILABLE'}});
    const key = path.slice('/api/eval/v1/'.length) as keyof typeof samples;
    return route.fulfill({json:{items:state.populated ? samples[key] ?? [] : []}});
  });
  return state;
}

async function capture(page: Page, stage: string) {
  await page.evaluate(() => document.fonts.ready);
  const overflow = await page.evaluate(() => {
    const surface = document.querySelector('[role="dialog"]') ?? document.querySelector('section[aria-label="评测中心"]');
    const nodes = [document.documentElement, surface, ...surface?.querySelectorAll('main,aside,header') ?? []];
    return nodes.filter((node): node is Element => !!node && node.scrollWidth > node.clientWidth + 1)
      .map(node => [node.tagName, node.scrollWidth - node.clientWidth]);
  });
  expect.soft(overflow, stage + ' 横向超出可用宽度').toEqual([]);
  await page.screenshot({path:test.info().outputPath(stage + '.png'), animations:'disabled'});
}

for (const viewport of sizes) {
  test.describe('评测中心 ' + viewport.width, () => {
    test.use({viewport});
    test.setTimeout(100_000);
    test('读取期间保留加载状态，失败后可重试并选择长名称用例', async ({page}) => {
      const state = await setup(page);
      state.fail = true;
      let release!: () => void;
      const wait = new Promise<void>(resolve => { release = resolve; });
      await page.route('**/api/eval/v1/suites', async route => {
        await wait;
        await route.fallback();
      }, {times:1});
      await page.goto('/evaluations');
      try {
        await expect(page.getByRole('status').filter({hasText:/正在读取目录/})).toBeVisible();
        await expect(page.getByText('暂无评测集')).toHaveCount(0);
        const actions = page.getByRole('region',{name:'创建评测集'});
        for (const name of ['生成评测集','新建评测集','从 Trace 挖掘']) {
          const entry = actions.getByRole('button',{name,exact:true});
          await expect(entry).toBeInViewport();
          const art = entry.locator('svg').first();
          await expect.poll(() => art.evaluate(el => el.getBoundingClientRect().height)).toBeGreaterThan(30);
        }
        await capture(page,'agent-loading');
      } finally {
        release();
      }
      const alert = page.getByRole('alert').filter({hasText:'服务暂时不可用'});
      await expect(alert).toBeVisible();
      await expect(page.getByText('暂无评测集')).toHaveCount(0);
      await capture(page,'agent-error');
      state.fail = false;
      state.populated = true;
      await expect(page.getByRole('button',{name:'刷新评测中心'})).toHaveCount(0);
      await page.getByRole('button',{name:'重新加载'}).click();
      await page.getByRole('button',{name:'评测集',exact:true}).click();
      await page.getByRole('option',{name:/售后工单查询与状态跟踪/}).click();
      await expect(alert).toHaveCount(0);
      await expect(page.getByText('当前版本暂无评测记录',{exact:true})).toBeVisible();
      await page.getByRole('button',{name:'查看评测集',exact:true}).click();
      await expect(page.getByRole('table',{name:'用例'}).getByText(/请提供有效的订单号/)).toBeVisible();
      await capture(page,'agent-dataset');
      expect(state.writes).toEqual([]);
    });

    test('Skills 和模板展示空态与长名称，保留历史体检和编辑入口', async ({page}) => {
      const state = await setup(page);
      await page.goto('/evaluations?mode=skills');
      await expect(page.getByText('暂无匹配的 Skill')).toBeVisible();
      await expect(page.getByRole('button',{name:'刷新评测中心'})).toHaveCount(0);
      await capture(page,'skill-empty');
      await page.goto('/evaluations/templates');
      await expect(page.getByText('当前暂无模板。')).toBeVisible();
      await expect(page.getByText('当前暂无评分器。')).toBeVisible();
      await capture(page,'template-empty');
      state.populated = true;
      await page.goto('/evaluations?mode=templates');
      await expect(page.getByText('工具轨迹检查',{exact:true})).toBeVisible();
      await expect(page.getByText('llm_rubric',{exact:true})).toBeVisible();
      await expect(page.getByRole('button',{name:/一键生成并打开/}).first()).toBeEnabled();
      await capture(page,'template-list');
      await page.getByText('llm_rubric',{exact:true}).scrollIntoViewIfNeeded();
      await expect(page.getByText('llm_rubric',{exact:true})).toBeInViewport();
      await capture(page,'graders');
      await page.goto('/evaluations?mode=skills');
      await expect(page.getByRole('button',{name:'Skill 评测集',exact:true})).toContainText('工单流转与异常处理');
      await expect(page.getByRole('button',{name:'静态体检'})).toBeVisible();
      await expect(page.getByRole('button',{name:'运行离线评测'})).toHaveCount(0);
      await expect(page.getByRole('button',{name:'从平台 Skills 导入评测'})).toBeVisible();
      await page.getByText('历史模拟，仅供参考',{exact:true}).click();
      await expect(page.getByText('元数据完整性')).toBeVisible();
      await capture(page,'skill-audit');
      await expect(page.getByRole('button',{name:'历史模拟记录'})).toBeVisible();
      await page.getByRole('button',{name:'编辑 Skill 与样例'}).click();
      await expect(page.getByRole('dialog')).toHaveCount(0);
      const dialog = page.locator('.evalc-skill-editor');
      await expect(dialog.getByLabel('评测集名称')).toHaveValue(skillName);
      await capture(page,'skill-editor');
      await dialog.getByRole('button',{name:'取消'}).click();
      await expect(dialog).toHaveCount(0);
      expect(state.writes).toEqual([]);
    });
  });
}
