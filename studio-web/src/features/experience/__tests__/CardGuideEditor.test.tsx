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
const candidate = (a2uiJsonl: string) => Response.json({ a2uiJsonl, allowedComponents: theme.allowedComponents });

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

it('从空白需求生成、按原稿调整、保留失败前的草稿，撤回后由用户明确保存', async () => {
  const scenario = '展示订单状态和金额';
  const instruction = '把物流按钮改为查看进度';
  const updated = source.replace('查看实时物流', '查看进度');
  replies.push(candidate(source), candidate(source.replace('"card_body"', '"missing"')), candidate(updated));
  await open();
  expect(jsonl()).toBe('');
  expect(field('业务样例 JSON').value).toBe('');
  expect(button('创建卡片').disabled).toBe(true);
  await click('一键生成卡片');
  expect(host.textContent).toContain('请描述卡片');
  expect(requests).toHaveLength(0);
  await fill('卡片需求', scenario);
  await click('松绿');
  await click('双栏');
  await click('6∶4');
  await click('一键生成卡片');
  expect(requests[0].body).toEqual({ deploymentId, scenario, category: 'general', design });
  expect(jsonl()).toBe(source);
  await fill('修改要求', instruction);
  await click('按要求调整');
  expect(requests[1].body).toMatchObject({ currentJsonl: source, instruction, scenario });
  expect(host.textContent).toContain('已保留原稿');
  expect(jsonl()).toBe(source);
  expect(field('修改要求').value).toBe(instruction);
  await click('按要求调整');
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
  expect(button('一键生成卡片').disabled).toBe(true);
  await open(initialCard(A2UI_DEMO_PRESETS[1]), 2, false);
  await fill('业务样例 JSON', '{');
  expect(host.textContent).toContain('JSON 格式有误');
  expect(button('保存草稿').disabled).toBe(true);
  await fill('业务样例 JSON', '{"amount":0}');
  await click('保存草稿');
  expect(save).toHaveBeenCalledWith(expect.objectContaining({ sampleData: { amount: 0 } }), 2);
  expect(requests).toHaveLength(0);
});

it('结果未知时仅允许用相同输入与幂等键手动核对', async () => {
  replies.push(Response.json({ code: 'BUILDER_DELIVERY_RESULT_UNKNOWN' }, { status: 503 }), candidate(source));
  await open();
  await fill('卡片需求', '物流');
  await click('一键生成卡片');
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
  await click('按要求调整');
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

it('无模型可从空白定义字段、排序、调整样式、保存并重新编辑草稿', async () => {
  await open(initialCard(), undefined, false);
  await click('手动编辑');
  await typeInput('卡片名称', '区域对比');
  await typeInput('显示名称1', '杭州');
  await typeInput('显示名称2', '上海');
  await typeInput('示例值1', '120');
  await typeInput('示例值2', '165');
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
  expect(button('手动编辑').getAttribute('aria-pressed')).toBe('true');
  await typeInput('示例值1', '170');
  await click('保存草稿');
  expect(save.mock.calls[1][0].a2uiJsonl).toContain('"series":[170,120]');
  expect(requests).toHaveLength(0);
});

it('手动修改模板的数据对象保留动作和卡头，错误 JSON 不可保存', async () => {
  await open(initialCard(A2UI_DEMO_PRESETS[0]), 3, false);
  await click('手动编辑');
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
  await click('手动编辑');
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
