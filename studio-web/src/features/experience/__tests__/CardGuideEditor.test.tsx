// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import {
  A2UI_DEMO_PRESETS, DEFAULT_A2UI_WORKSPACE_SETTINGS as theme,
  type A2uiCardGuide, type A2uiGenerateCardRequest,
} from '@agent-studio/contracts/a2ui';
import type { Actor } from '@/shared/api/client';
import type { generateA2uiCard, readA2uiCardGeneration } from '@/shared/api/a2uiApi';
import { CardGuideEditor } from '../CardGuideEditor';
import { initialCard } from '../cardDraft';
import { readSheet } from '../ManualCard';

const actor: Actor = {
  workspaceId: 'space', userId: 'member', role: 'member', workspaceName: '测试空间',
  environment: 'test', mockEnabled: false,
};
const deploymentId = '11111111-1111-4111-8111-111111111111';
const design = { primaryColor: '#087963', accentColor: '#7fb85c', layout: 'split', leftPercent: 60 };
const source = A2UI_DEMO_PRESETS[0].jsonl.replace('"layout":"split","leftPercent":60', JSON.stringify(design).slice(1, -1));
const save = vi.fn(async (_doc: A2uiCardGuide, _revision?: number) => true);
const navigate = vi.fn();
let host: HTMLElement, root: Root, client: QueryClient;
let requests: { body: A2uiGenerateCardRequest; key: string | null }[];
let lookups: RequestInit[];
let replies: Response[];
const candidate = (a2uiJsonl: string) => Response.json({
  a2uiJsonl, allowedComponents: theme.allowedComponents,
} satisfies Awaited<ReturnType<typeof generateA2uiCard>>);

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  if (!CSSStyleSheet.prototype.replaceSync) CSSStyleSheet.prototype.replaceSync = () => {};
  host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
  requests = [];
  lookups = [];
  replies = [];
  vi.clearAllMocks();
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  vi.unstubAllGlobals();
});

async function open(initial = initialCard(), revision?: number, withModel = true) {
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    if (url === '/api/model-default') return Response.json({
      deploymentId: withModel ? deploymentId : null,
      models: withModel ? [{ id: deploymentId, name: '测试模型', model: 'test' }] : [],
    });
    if (url !== '/api/studio/a2ui/cards/generate') throw new Error(url);
    if (init.method === 'GET') {
      lookups.push(init);
      return replies.shift() ?? Response.error();
    }
    if (init.method !== 'POST') throw new Error(url);
    requests.push({ body: JSON.parse(String(init.body)), key: new Headers(init.headers).get('Idempotency-Key') });
    return replies.shift() ?? Response.error();
  });
  await act(async () => root.render(
    <QueryClientProvider client={client}>
      <CardGuideEditor key={revision ?? 'new'} actor={actor} initial={initial} revision={revision}
        theme={theme} onSave={save} onHref={navigate} busy={false} error="" />
    </QueryClientProvider>
  ));
  await act(async () => { await new Promise(resolve => setTimeout(resolve, 10)); });
}

function button(name: string) {
  const target = [...host.querySelectorAll('button')].find(el =>
    el.getAttribute('aria-label') === name || el.textContent?.trim() === name);
  if (!target) throw new Error('找不到按钮 ' + name);
  return target;
}
const click = (name: string) => act(async () => button(name).click());
const field = (name: string) => host.querySelector<HTMLTextAreaElement>(`textarea[aria-label="${name}"]`)!;
const fill = (name: string, value: string) => act(async () => {
  const input = field(name);
  Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!.call(input, value);
  input.dispatchEvent(new Event('input', { bubbles: true }));
});
const jsonl = () => field('A2UI JSONL 编辑器').value;

it('点选快捷修改直接发送一次完整指令，不夹带草稿或覆盖输入', async () => {
  replies.push(Response.json({reply: '已收到'}));
  await open(initialCard(A2UI_DEMO_PRESETS[0]), 1);
  expect(host.querySelector('[aria-label="业务分类"]')).toBeNull();
  const draft = '暂不发送 {"count":7}';
  await fill('修改要求', draft);
  const shortcut = button('突出关键数据');
  await act(async () => { shortcut.click(); shortcut.click(); });
  expect(requests).toHaveLength(1);
  expect(requests[0].body.instruction).toBe('放大核心数字，次要信息使用浅色小字，保留原有交互。');
  expect(JSON.stringify(requests[0].body)).not.toContain('暂不发送');
  expect(field('修改要求').value).toBe(draft);
});

it('新建快捷话术回执未知时只核对原请求，不重发也不丢失草稿', async () => {
  replies.push(Response.json({code: 'BUILDER_DELIVERY_RESULT_UNKNOWN'}, {status: 503}), candidate(source));
  await open();
  await fill('卡片需求', '待完成的需求');
  await click('制作数据周报');
  expect(requests[0].body.scenario).toContain('近七天营收');
  await click('核对生成结果');
  expect(requests).toHaveLength(1);
  expect(lookups).toHaveLength(1);
  expect(new Headers(lookups[0].headers).get('Idempotency-Key')).toBe(requests[0].key);
  expect(field('修改要求').value).toBe('待完成的需求');
});

it('追问沿用本次样例和用户目标，不创建版本。只展示回执中的真实执行步骤', async () => {
  const reply = '顾客查进度还是员工审批？';
  const at = '2026-12-26T02:10:12Z';
  replies.push(Response.json({ reply, agentSteps: [
    {step:'agent', seq:'2', at, kind:'model_start'},
    {step:'agent', seq:'4', at, kind:'tool_start', tool:'load_skill_through_path'},
    {step:'agent', seq:'5', at, kind:'tool_end', tool:'load_skill_through_path'},
    {step:'agent', seq:'6', at, kind:'model_start', iteration:2},
  ] } satisfies Awaited<ReturnType<typeof generateA2uiCard>>), candidate(source), Response.json({reply:'你希望保留原按钮吗？'}));
  await open();
  await fill('卡片需求', '设计订单卡 {"count":4}');
  await click('发送消息');
  const log = host.querySelector('[role="log"]')!;
  expect(log.textContent).toContain(reply);
  expect(log.textContent).toContain('调用工具 · 加载 Skill');
  expect(log.textContent).toContain('第 2 轮循环');
  expect(log.querySelector('details')?.open).toBe(false);
  expect(log.querySelector('.cd-version')).toBeNull();
  expect(jsonl()).toBe('');
  await fill('卡片需求', '顾客查进度');
  await click('发送消息');
  const id = requests[0].body.conversationId;
  expect(id).toMatch(/^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i);
  expect(requests[1].body.conversationId).toBe(id);
  expect(requests[1].key).not.toBe(requests[0].key);
  expect(requests[1].body.scenario).toBe('顾客查进度');
  expect(JSON.stringify(requests[1].body)).not.toContain(reply);
  expect(requests[1].body.sampleData).toEqual({count:4});
  expect(jsonl()).toBe(source);
  await fill('修改要求', '改底部操作');
  await click('发送消息');
  expect(requests[2].body).toMatchObject({conversationId:id, currentJsonl:source, instruction:'改底部操作'});
  expect(log.textContent).toContain('你希望保留原按钮吗？');
  expect(log.querySelectorAll('details')).toHaveLength(1);
  expect(log.querySelectorAll('.cd-version')).toHaveLength(1);
  expect(log.querySelector('.cd-version')?.textContent).toContain('第 1 版');
  expect(jsonl()).toBe(source);
  await click('创建卡片');
  expect(save.mock.calls[0][0].description).toEqual('设计订单卡');
  expect(JSON.stringify(save.mock.calls[0])).not.toContain(reply);
  expect(save.mock.calls[0][0]).not.toHaveProperty('conversationId');
});

it('多轮调整和恢复旧版沿用同一业务会话，不重放对话。重新打开时换用新会话', async () => {
  await open();
  for (const prompt of ['做一张订单卡', '金额改为墨绿色', '加大标题']) {
    replies.push(candidate(source));
    await fill(requests.length ? '修改要求' : '卡片需求', prompt);
    await click('发送消息');
  }
  expect(requests.at(-1)?.body.scenario).toBe('做一张订单卡');
  expect(requests.at(-1)?.body.scenario).not.toContain('金额改为墨绿色');
  await click('恢复第 1 版');
  replies.push(candidate(source));
  await fill('修改要求', '改成蓝色');
  await click('发送消息');
  expect(requests.at(-1)?.body.scenario).toBe('做一张订单卡');
  const first = requests[0].body.conversationId;
  expect(first).toBeTruthy();
  expect(requests.every(item => item.body.conversationId === first)).toBe(true);
  expect(new Set(requests.map(item => item.key)).size).toBe(requests.length);
  await open(initialCard(), 2);
  replies.push(candidate(source));
  await fill('卡片需求', '设计一张会员卡');
  await click('发送消息');
  expect(requests.at(-1)?.body.conversationId).toBeTruthy();
  expect(requests.at(-1)?.body.conversationId).not.toBe(first);
});

it('不接收越界的工具记录，不把同时携带回复和卡片的结果套用到预览', async () => {
  replies.push(Response.json({a2uiJsonl:source, agentSteps:[
    {step:'agent', seq:'2', at:'2026-12-26T02:10:12Z', kind:'tool_start', tool:'studio_write_text'},
  ]}), Response.json({a2uiJsonl:source, reply:'需要补充什么？'}));
  await open();
  await fill('卡片需求', '设计一张收据');
  await click('发送消息');
  expect(jsonl()).toBe('');
  expect(host.textContent).toContain('执行步骤无效');
  await click('发送消息');
  expect(jsonl()).toBe('');
  expect(host.textContent).toContain('对话内容无效');
  expect(field('卡片需求').value).toBe('设计一张收据');
});

it('卡片回执的组件列表无效时保留原稿和用户输入', async () => {
  replies.push(Response.json({a2uiJsonl:source, allowedComponents:[42]}));
  await open();
  await fill('卡片需求', '设计一张收据');
  await click('发送消息');
  expect(host.textContent).toContain('卡片内容无效');
  expect(jsonl()).toBe('');
  expect(field('卡片需求').value).toBe('设计一张收据');
});

it('从空白需求生成、按原稿调整、保留失败前的草稿，撤回后由用户明确保存', async () => {
  const scenario = '展示订单状态和金额';
  const instruction = '把物流按钮改为查看进度';
  const updated = source.replace('查看实时物流', '查看进度');
  replies.push(candidate(source), candidate(source.replace('"card_body"', '"missing"')), candidate(updated));
  await open();
  expect(jsonl()).toBe('');
  expect(field('业务样例 JSON').value).toBe('');
  expect(button('创建卡片').disabled).toBe(true);
  expect(button('发送消息').disabled).toBe(true);
  expect(requests).toHaveLength(0);
  await fill('卡片需求', scenario);
  await click('松绿');
  await click('双栏');
  await click('6∶4');
  await click('发送消息');
  expect(requests[0].body).toEqual({ deploymentId, conversationId: expect.any(String), scenario, category: 'general', design });
  expect(jsonl()).toBe(source);
  await fill('修改要求', instruction);
  await click('发送消息');
  expect(requests[1].body).toMatchObject({ currentJsonl: source, instruction, scenario });
  expect(host.textContent).toContain('已保留原稿');
  expect(jsonl()).toBe(source);
  expect(field('修改要求').value).toBe(instruction);
  await click('发送消息');
  expect(jsonl()).toBe(updated);
  await click('撤回生成');
  expect(jsonl()).toBe(source);
  expect(save).not.toHaveBeenCalled();
  await click('创建卡片');
  expect(save).toHaveBeenCalledWith(expect.objectContaining({ name: scenario, a2uiJsonl: source, sampleData: {} }), undefined);
  expect(navigate).toHaveBeenCalledWith('/cards');
});

it('手动修改配色和双栏比例，保存的设计与实际列宽在重新编辑时一致', async () => {
  await open(initialCard(A2UI_DEMO_PRESETS[0]), 3);
  await click('松绿');
  await click('3∶7');
  await click('保存草稿');
  const [saved, revision] = save.mock.calls[0];
  expect(revision).toBe(3);
  const [create, update] = saved.a2uiJsonl.split('\n').map(line => JSON.parse(line));
  expect(create.createSurface.metadata.extensions.studioCard).toEqual({ ...design, visual: 'delivery', leftPercent: 30 });
  expect(update.updateComponents.components).toEqual(expect.arrayContaining([
    expect.objectContaining({ id: 'amount_col', weight: 30 }),
    expect.objectContaining({ id: 'eta_col', weight: 70 }),
  ]));
  await open(saved, 4);
  for (const name of ['松绿', '双栏', '3∶7']) expect(button(name).getAttribute('aria-pressed')).toBe('true');
  expect(host.querySelector<HTMLElement>('.a2ui-surface-host')?.style.getPropertyValue('--a2ui-color-primary')).toBe(design.primaryColor);
  expect(requests).toHaveLength(0);
});

it('无模型可从范例手动设计，样例 JSON 错误会阻止保存', async () => {
  await open(initialCard(), undefined, false);
  expect(host.textContent).toContain('暂时没有可用的对话模型');
  expect(button('发送消息').disabled).toBe(true);
  await open(initialCard(A2UI_DEMO_PRESETS[1]), 2, false);
  await fill('业务样例 JSON', '{');
  expect(host.textContent).toContain('JSON 格式有误');
  expect(button('保存草稿').disabled).toBe(true);
  await fill('业务样例 JSON', '{"amount":0}');
  await click('保存草稿');
  expect(save).toHaveBeenCalledWith(expect.objectContaining({ sampleData: { amount: 0 } }), 2);
  expect(requests).toHaveLength(0);
});

it('设计技能不可用时给出明确错误，保留原稿和手动编辑入口', async () => {
  replies.push(candidate(source), Response.json({code: 'BUILDER_SKILLS_UNAVAILABLE'}, {status: 503}));
  await open();
  await fill('卡片需求', '查看订单状态');
  await click('发送消息');
  const previous = jsonl();
  expect(previous).not.toBe('');
  await fill('修改要求', '改为蓝色');
  await click('发送消息');
  expect(host.textContent).toContain('内置技能不完整');
  expect(host.textContent).not.toContain('核对生成结果');
  expect(jsonl()).toBe(previous);
  await click('关闭提示');
  expect(host.querySelector('.cd-feedback')).toBeNull();
  expect(field('修改要求').value).toBe('改为蓝色');
  expect(jsonl()).toBe(previous);
  expect(host.querySelector('.cd-config')).not.toBeNull();
  expect(requests).toHaveLength(2);
});

it.each([
  [409, { error: 'BUILDER_DELIVERY_RESULT_UNKNOWN' }],
  [503, { code: 'BUILDER_DELIVERY_RESULT_UNKNOWN' }],
] as const)('结果未知（HTTP %i）时仅允许用相同输入与幂等键手动核对', async (status, body) => {
  replies.push(Response.json(body, { status }), candidate(source));
  await open();
  await fill('卡片需求', '物流');
  await click('发送消息');
  expect(host.textContent).toContain('结果尚未确认');
  await fill('卡片需求', '新要求');
  await click('核对生成结果');
  expect(requests).toHaveLength(1);
  await fill('卡片需求', '物流');
  await click('核对生成结果');
  expect(requests[0].key).toBeTruthy();
  expect(requests).toHaveLength(1);
  expect(lookups).toHaveLength(1);
  expect(new Headers(lookups[0].headers).get('Idempotency-Key')).toBe(requests[0].key);
  expect(lookups[0].body).toBeUndefined();
  expect(jsonl()).toBe(source);
});

it('只读核对也能返回追问和实际执行步骤，不重发或变更卡片版本', async () => {
  const reply = '保留原标题吗？';
  replies.push(Response.json({code: 'BUILDER_DELIVERY_RESULT_UNKNOWN'}, {status: 409}), Response.json({
    reply, agentSteps: [
      {step:'agent', seq:'1', at:'2026-12-26T02:10:12Z', kind:'tool_start', tool:'load_skill_through_path'},
    ],
  } satisfies Awaited<ReturnType<typeof readA2uiCardGeneration>>));
  await open(initialCard(A2UI_DEMO_PRESETS[0]), 1);
  const previous = jsonl();
  await fill('修改要求', '调整标题');
  await click('发送消息');
  await click('核对生成结果');
  expect(requests).toHaveLength(1);
  expect(lookups).toHaveLength(1);
  expect(new Headers(lookups[0].headers).get('Idempotency-Key')).toBe(requests[0].key);
  expect(lookups[0].body).toBeUndefined();
  const log = host.querySelector('[role="log"]')!;
  expect(log.textContent).toContain(reply);
  expect(log.textContent).toContain('调用工具 · 加载 Skill');
  expect(log.querySelector('.cd-version')).toBeNull();
  expect(jsonl()).toBe(previous);
});

it('样式选择会发送给设计助手，且编辑卡头后保留原始进度和业务数据', async () => {
  await open(initialCard(A2UI_DEMO_PRESETS[0]), 1);
  await click('聚焦');
  await click('松绿');
  expect(host.querySelector('.sv-hero')?.getAttribute('data-visual')).toBe('spotlight');
  const input = host.querySelector<HTMLInputElement>('input[aria-label="重点内容"]')!;
  await act(async () => {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, '商品配送中');
    input.dispatchEvent(new Event('input', { bubbles: true }));
  });
  expect(host.querySelector('.sv-value')?.textContent).toBe('商品配送中');
  await click('配送');
  expect(host.querySelector('[aria-current="step"]')?.textContent).toContain('运输中');
  await click('跟随空间');
  replies.push(candidate(A2UI_DEMO_PRESETS[0].jsonl));
  await click('发送消息');
  const { body } = requests[0];
  expect(body.design).toEqual({visual:'delivery'});
  expect(body.currentJsonl).toContain('商品配送中');
  expect(body.currentJsonl).toContain('ORD-20261215-8842');
  expect(body.currentJsonl).not.toContain('#087963');
});

const typeInput = (label: string, value: string) => act(async () => {
  const input = host.querySelector<HTMLInputElement>(`input[aria-label="${label}"]`)!;
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
  input.dispatchEvent(new Event('input', { bubbles: true }));
});

it('按任意整数调节分栏并搭配区块渐变，保存后继续编辑仍可单独重置', async () => {
  await open(initialCard(A2UI_DEMO_PRESETS[0]), 2, false);
  await typeInput('自定义左栏占比', '37');
  await typeInput('背景色值', '#F7F1EB');
  await typeInput('渐变终点色值', '#FFDDCF');
  await typeInput('渐变角度', '158');
  await typeInput('圆角', '28');
  await click('保存草稿');
  const [saved] = save.mock.calls[0];
  const [create, update] = saved.a2uiJsonl.split('\n').map(line => JSON.parse(line));
  expect(create.createSurface.metadata.extensions.studioCard).toMatchObject({
    leftPercent: 37, styles: {root: {background: '#F7F1EB', gradientTo: '#FFDDCF', angle: 158, radius: 28}},
  });
  expect(update.updateComponents.components).toEqual(expect.arrayContaining([
    expect.objectContaining({weight: 37}), expect.objectContaining({weight: 63}),
  ]));
  await open(saved, 3, false);
  await click('重置区块');
  expect(jsonl()).not.toContain('#FFDDCF');
  expect(jsonl()).toContain('"leftPercent":37');
  expect(requests).toHaveLength(0);
});

it('手改后的样式进入原稿，继续要求助手替换样式时不会锁死区块', async () => {
  await open(initialCard(A2UI_DEMO_PRESETS[0]), 4);
  await typeInput('背景色值', '#FEF2B1');
  const revised = jsonl().replace('#FEF2B1', '#C6F4E3');
  replies.push(candidate(revised));
  await fill('修改要求', '把黄底改成薄荷绿');
  await click('发送消息');
  expect(requests[0].body.currentJsonl).toContain('#FEF2B1');
  expect(requests[0].body.design?.styles).toBeUndefined();
  expect(jsonl()).toContain('#C6F4E3');
});

it('无模型可从空白定义字段、排序、调整样式、保存并重新编辑草稿', async () => {
  await open(initialCard(), undefined, false);
  await typeInput('卡片名称', '区域对比');
  await typeInput('显示名称1', '杭州');
  await typeInput('显示名称2', '上海');
  await typeInput('示例值1', '120');
  await typeInput('示例值2', '165');
  expect(host.querySelector('[aria-label="字段名1"]')).toBeNull();
  await click('字段名');
  await typeInput('字段名1', 'city');
  await typeInput('字段名2', 'city');
  await click('创建卡片');
  expect(save).not.toHaveBeenCalled();
  expect(host.textContent).toContain('字段名不能重复');
  await typeInput('字段名1', 'hangzhou');
  await typeInput('字段名2', 'shanghai');
  await click('添加字段');
  await click('移除字段3');
  await click('上移字段2');
  await typeInput('操作按钮文字', '查看明细');
  await click('柱图');
  await click('双栏');
  await click('4∶6');
  await click('创建卡片');
  const [card] = save.mock.calls[0];
  expect(card.name).toBe('区域对比');
  expect(card.sampleData).toEqual({ shanghai: '165', hangzhou: '120' });
  expect(card.a2uiJsonl).toContain('"series":[165,120]');
  expect(card.a2uiJsonl).toContain('"weight":40');
  expect(readSheet(card.a2uiJsonl, card.name)?.rows[0].label).toBe('上海');
  await open(card, 1, false);
  expect(host.querySelector('.cd-config')).not.toBeNull();
  await typeInput('示例值1', '170');
  await click('保存草稿');
  expect(save.mock.calls[1][0].a2uiJsonl).toContain('"series":[170,120]');
  expect(requests).toHaveLength(0);
});

it('手动修改模板的数据对象保留动作和卡头，错误 JSON 不可保存', async () => {
  await open(initialCard(A2UI_DEMO_PRESETS[0]), 3, false);
  const old = field('卡片数据 JSON').value;
  await fill('卡片数据 JSON', '{');
  await click('保存草稿');
  expect(save).not.toHaveBeenCalled();
  await fill('卡片数据 JSON', old.replace('14:00', '18:00'));
  await click('保存草稿');
  expect(save.mock.calls[0][0].a2uiJsonl).toContain('18:00');
  expect(save.mock.calls[0][0].a2uiJsonl).toContain('track_shipment');
  expect(save.mock.calls[0][0].a2uiJsonl).toContain('studioVisual');
});

it('手动切换模板的图表和进度样式，直接改数据点、步骤与当前节点，不影响正文和动作', async () => {
  const template = initialCard(A2UI_DEMO_PRESETS[0]);
  await open(template, 3, false);
  await typeInput('步骤名称2', '已打包');
  await click('添加步骤');
  await click('移除步骤1');
  await click('柱图');
  await click('添加数据点');
  await typeInput('数据点名称1', '上午');
  await typeInput('图表数值1', '-25.5');
  await typeInput('数据点名称2', '下午');
  await typeInput('图表数值2', '128');
  await click('添加数据点');
  await click('移除数据点3');
  await click('保存草稿');
  const raw = save.mock.calls[0][0].a2uiJsonl;
  const messages = raw.split('\n').map(item => JSON.parse(item));
  expect(messages[2].updateDataModel.value.studioVisual).toMatchObject({
    captions: ['上午', '下午'], series: [-25.5, 128], activeStep: 1, steps: ['已打包', '运输中', '已签收', '步骤 5'],
  });
  expect(messages[1]).toEqual(JSON.parse(template.a2uiJsonl.split('\n')[1]));
  expect(requests).toHaveLength(0);
});

it('三栏共享原稿，发送 JSON 对象后继续调整，能恢复之前的版本', async () => {
  const updated = source.replace('查看实时物流', '订单详情');
  replies.push(candidate(source), candidate(updated), candidate(source));
  await open();
  expect([...host.querySelectorAll('.cd-workspace > *')].map(node => node.getAttribute('aria-label')))
    .toEqual(['卡片设计助手', '实时预览', '卡片自定义配置']);
  expect(host.querySelector('.cd-method')).toBeNull();
  expect(host.textContent).not.toContain('交互记录');
  expect(host.textContent).not.toContain('Enter 发送');
  expect(host.querySelector('.cd-presets')?.hasAttribute('open')).toBe(false);
  await fill('卡片需求', '{"amount":0,"order":{"id":"123"}}');
  await click('发送消息');
  expect(requests[0].body.sampleData).toEqual({amount:0,order:{id:'123'}});
  expect(requests[0].body.scenario).not.toContain('123');
  expect(JSON.parse(field('业务样例 JSON').value)).toMatchObject({amount:0});
  await typeInput('重点内容', '订单在路上');
  await fill('修改要求', '改成订单详情');
  await click('发送消息');
  expect(requests[1].body.currentJsonl).toContain('订单在路上');
  expect(requests[1].body.sampleData).toEqual(requests[0].body.sampleData);
  expect(jsonl()).toContain('订单详情');
  expect(host.querySelector('[role="log"]')?.textContent).toContain('改成订单详情');
  await click('恢复第 1 版');
  expect(jsonl()).toBe(source);
  expect(requests).toHaveLength(2);
  await fill('修改要求', '换成浅蓝色');
  await click('发送消息');
  expect(requests[2].body.currentJsonl).toBe(source);
  expect(requests[2].body.scenario).not.toContain('改成订单详情');
});

it('消息可以包含需求和 JSON，语法错误时保留输入，不提交也不覆盖原稿', async () => {
  replies.push(candidate(source));
  await open();
  expect(host.querySelectorAll('.cd-assistant textarea')).toHaveLength(1);
  await fill('卡片需求', '展示本周订单\n{"count":');
  await click('发送消息');
  expect(requests).toHaveLength(0);
  expect(host.textContent).toContain('JSON 格式有误');
  expect(field('卡片需求').value).toBe('展示本周订单\n{"count":');
  await fill('卡片需求', '展示本周订单 {"count":100}');
  await act(async () => { field('卡片需求').dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', bubbles:true})); });
  expect(requests[0].body).toMatchObject({scenario:'展示本周订单',sampleData:{count:100}});
  expect(field('修改要求').value).toBe('');
  expect(host.querySelector('[role="log"]')?.textContent).toContain('展示本周订单');
});

it('在对话框中混排文字、数组或代码块，保留原文并按轮替换样例', async () => {
  replies.push(candidate(source), candidate(source));
  await open();
  const initial = '[{"label":"周一","count":1},{"label":"周二","count":0}]\n生成周报';
  await fill('卡片需求', initial);
  for (const options of [{isComposing:true}, {shiftKey:true}, {repeat:true}]) {
    await act(async () => {
      field('卡片需求').dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', bubbles:true, ...options}));
    });
  }
  expect(requests).toHaveLength(0);
  await click('发送消息');
  expect(host.querySelector('[role="log"]')?.textContent).toContain(initial);
  expect(requests[0].body).toMatchObject({scenario:'生成周报', sampleData:{
    items:[{label:'周一',count:1},{label:'周二',count:0}],
  }});
  await fill('修改要求', '换一组数据\n```json\n{"用户":{"积分":0,"标签":["新客"]}}\n```');
  await click('发送消息');
  expect(requests[1].body).toMatchObject({instruction:'换一组数据', currentJsonl:source,
    sampleData:{用户:{积分:0,标签:['新客']}}});
  expect(requests[1].body.sampleData).not.toHaveProperty('items');
  await click('创建卡片');
  const [doc] = save.mock.calls[0];
  expect(doc.sampleData).toEqual(requests[1].body.sampleData);
  expect(doc).not.toHaveProperty('context');
  expect(JSON.stringify(doc)).not.toContain('换一组数据');
});
