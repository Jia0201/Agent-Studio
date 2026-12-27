import {
  a2uiCardDesignSchema, a2uiCardGuideSchema, parseA2uiMessages,
  type A2uiCardDesign, type A2uiCardGuide, type A2uiDemoPreset, type A2uiEnvelope,
} from '@agent-studio/contracts/a2ui';
import { studioVisualSchema } from '@agent-studio/contracts/a2ui-visual';
import { validateA2uiPreview } from '@/shared/ui/A2uiMessage';
import { ApiError, errorText } from '@/shared/api/client';
import { chatModelErrors } from '@/shared/api/modelDefault';

export function initialCard(preset?: A2uiDemoPreset): A2uiCardGuide {
  return {
    name: preset?.title ?? '',
    category: preset?.category ?? 'general',
    description: preset?.description ?? '',
    sampleData: preset?.sampleData ?? {},
    a2uiJsonl: preset?.jsonl ?? '',
  };
}

export function parseCardImport(raw: unknown, allowed: string[]): A2uiCardGuide {
  const parsed = a2uiCardGuideSchema.safeParse(raw);
  if (!parsed.success) throw new Error('卡片格式不正确，请选择卡片库导出的 JSON 文件。');
  const preview = draftPreview(parsed.data.a2uiJsonl, {}, allowed);
  if (preview.error) throw new Error(preview.error);
  if (preview.blocked) throw new Error('卡片包含当前空间尚未开放的组件。');
  return parsed.data;
}

function object(value: unknown): value is A2uiEnvelope {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

export function parseSample(value: string) {
  try {
    const data: unknown = value.trim() ? JSON.parse(value) : {};
    if (!object(data)) return { error: '请填写 JSON 对象，或清空样例。' };
    if (new TextEncoder().encode(JSON.stringify(data)).length > 32768)
      return { error: '数据样例不能超过 32 KB。' };
    return { data, error: '' };
  } catch {
    return { error: '数据样例的 JSON 格式有误。' };
  }
}

function surfaceOf(messages: A2uiEnvelope[]) {
  const surface = messages.find(message => object(message.createSurface))?.createSurface;
  return object(surface) ? surface : undefined;
}

export function cardDesign(messages: A2uiEnvelope[]): A2uiCardDesign {
  const metadata = surfaceOf(messages)?.metadata;
  const extensions = object(metadata) && metadata.extensions;
  const design = object(extensions) && extensions.studioCard;
  return a2uiCardDesignSchema.safeParse(design).data ?? {};
}

export function cardComponents(messages: A2uiEnvelope[]) {
  const nodes = new Map<string, A2uiEnvelope>();
  const surface = surfaceOf(messages);
  for (const message of messages) {
    const update = message.updateComponents ?? message.createSurface;
    if (!object(update) || update.surfaceId !== surface?.surfaceId || !Array.isArray(update.components)) continue;
    for (const item of update.components) {
      if (object(item) && typeof item.id === 'string') nodes.set(item.id, item);
    }
  }
  return nodes;
}

// Change only the requested grouping or order. Component IDs, events and bindings stay intact.
export function arrangeCard(jsonl: string, id: string, change: 'Row' | 'Column' | string[]) {
  const messages = parseA2uiMessages(jsonl, { strict: true });
  const node = cardComponents(messages).get(id);
  if (!node || !Array.isArray(node.children) || !['Row', 'Column'].includes(String(node.component))) return jsonl;
  if (Array.isArray(change)) {
    if (JSON.stringify([...node.children].sort()) !== JSON.stringify([...change].sort())) return jsonl;
    node.children = change;
  } else node.component = change;
  return messages.map(m => JSON.stringify(m)).join('\n');
}

// Prefer weighted data columns over an unrelated heading, action row or other pair.
function dataColumns(nodes: Map<string, A2uiEnvelope>) {
  const pairs: A2uiEnvelope[][] = [];
  for (const node of nodes.values()) {
    if (node.component !== 'Row' || !Array.isArray(node.children) || node.children.length !== 2) continue;
    const pair = node.children.map(id => nodes.get(id));
    if (pair[0] !== pair[1] && pair.every((c): c is A2uiEnvelope =>
      !!c && c.component === 'Column' && (!Array.isArray(c.children) || c.children.length > 0))) pairs.push(pair);
  }
  return pairs.find(pair => pair.every(c => typeof c.weight === 'number')) ?? pairs[0];
}

function visualTarget(messages: A2uiEnvelope[]) {
  const surfaceId = surfaceOf(messages)?.surfaceId;
  for (const { updateDataModel: update } of [...messages].reverse()) {
    if (!object(update) || update.surfaceId !== surfaceId) continue;
    if (update.path === '/studioVisual') return { parent: update, key: 'value' };
    if ((!update.path || update.path === '/') && object(update.value)) return { parent: update.value, key: 'studioVisual' };
  }
}

export function editVisualData(jsonl: string, patch: A2uiEnvelope) {
  const messages = parseA2uiMessages(jsonl, { strict: true });
  const target = visualTarget(messages);
  if (!target) {
    const surfaceId = surfaceOf(messages)?.surfaceId;
    messages.push({ version: '1.0', updateDataModel: { surfaceId, path: '/studioVisual', value: patch } });
  } else {
    const old = target.parent[target.key];
    target.parent[target.key] = { ...(object(old) ? old : {}), ...patch };
  }
  return messages.map(message => JSON.stringify(message)).join('\n');
}

export function draftPreview(jsonl: string, changes: A2uiCardDesign, allowed: string[]) {
  const messages = parseA2uiMessages(jsonl, { strict: true });
  const original = cardDesign(messages);
  const design = { ...original, ...changes };
  if (design.layout !== 'split') delete design.leftPercent;
  const surface = surfaceOf(messages);
  const nodes = cardComponents(messages);
  const metadata = surface?.metadata;
  const extensions = object(metadata) && metadata.extensions;
  const stored = object(extensions) && extensions.studioCard;
  const invalidStyle = (object(stored) && 'styles' in stored && !a2uiCardDesignSchema.safeParse(stored).success) ||
    Object.keys(design.styles ?? {}).some(id => id !== 'hero' && !nodes.has(id));
  const pair = dataColumns(nodes);
  const needsLayout = Boolean(changes.layout && changes.layout !== original.layout &&
    !(changes.layout === 'split' && pair)) || Boolean(changes.leftPercent && !pair);
  const manual = Object.keys(changes).length > 0;
  if (manual && surface) {
    // Colour changes apply immediately. The assistant must build a missing layout first.
    const applied = { ...design, visual: design.visual ?? original.visual };
    if (needsLayout) {
      applied.layout = original.layout;
      applied.leftPercent = original.leftPercent;
    }
    const meta = object(surface.metadata) ? surface.metadata : {};
    const extensions = object(meta.extensions) ? meta.extensions : {};
    surface.metadata = { ...meta, extensions: { ...extensions, studioCard: applied } };
    if (pair && changes.leftPercent) {
      pair[0].weight = changes.leftPercent;
      pair[1].weight = 100 - changes.leftPercent;
    }
  }
  const content = manual && surface
    ? messages.map(message => JSON.stringify(message)).join('\n') : jsonl;
  const target = visualTarget(messages);
  const raw = target?.parent[target.key];
  const visual = design.visual && raw !== undefined ? studioVisualSchema.safeParse(raw) : undefined;
  const data = visual?.data;
  const visualHint = !design.visual || design.visual === 'plain' ? ''
    : !data ? '可填写卡头文案，或让助手按需求补充。'
    : (design.visual === 'trend' || design.visual === 'bars') && !data.series ? '请提供至少两组数据，或让助手补充图表数据。'
    : (design.visual === 'delivery' || design.visual === 'progress') && data.activeStep === undefined ? '请提供步骤和当前状态，或让助手补充进度数据。' : '';
  const error = invalidStyle ? '请检查区块样式的取值和对应组件。'
    : visual && !visual.success ? '请检查卡头文案、进度步骤或趋势数据。'
    : jsonl.trim() && !messages.length
    ? 'A2UI 内容不完整或含有无效指令，请检查每一行。'
    : messages.length ? validateA2uiPreview(messages) : '';
  const blocked = Array.from(nodes.values()).some(c => !allowed.includes(String(c.component)));
  return { messages, design, data, visualHint, content, needsLayout, error, blocked };
}

// Only the root data update is edited here. Other operations and the card header stay intact.
export function editBoundData(jsonl: string, text?: string) {
  const messages = parseA2uiMessages(jsonl, { strict: true });
  const surfaceId = surfaceOf(messages)?.surfaceId;
  const updates = messages.map(m => m.updateDataModel).filter(object).filter(u => u.surfaceId === surfaceId);
  const update = updates[0];
  if (updates.length !== 1 || (update.path && update.path !== '/') || !object(update.value)) return { jsonl };
  const { studioVisual, ...fields } = update.value;
  const display = text ?? JSON.stringify(fields, null, 2);
  if (text === undefined) return { jsonl, display };
  const parsed = parseSample(text);
  if (parsed.error || !parsed.data || Object.hasOwn(parsed.data, 'studioVisual'))
    return { jsonl, display, error: parsed.error || '请使用卡头文案编辑视觉区域。' };
  update.value = { ...parsed.data, studioVisual };
  return { jsonl: messages.map(m => JSON.stringify(m)).join('\n'), display };
}

const messages: Record<string, string> = {
  RESOURCE_VERSION_CONFLICT: '卡片已被更新，请核对最新修订后再操作。',
  RESOURCE_NOT_FOUND: '卡片不存在或没有权限执行此操作。',
  INVALID_CARD_QUERY: '请检查卡片名称、筛选条件和页码。',
  ...chatModelErrors,
  USE_CREDENTIAL_REFERENCE: '请移除数据或源码中的凭据字段，仅使用脱敏样例。',
  UNSAFE_A2UI_PATH: '请检查卡片的数据绑定路径。',
  UNSAFE_A2UI_URL: '卡片中存在不允许使用的地址。',
  BUILDER_MODEL_FAILED: '模型调用失败，请检查模型配置或切换模型。',
  INVALID_GENERATE_REQUEST: '请检查卡片描述、样例和设计要求。',
  SAMPLE_DATA_TOO_LARGE: '数据样例不能超过 32 KB。',
  INVALID_A2UI_DESIGN: '请检查配色、布局比例和卡头数据。',
  INVALID_A2UI_SPLIT: '没有生成可分栏的内容，请说明左右两栏各展示哪些数据。',
  INVALID_A2UI_JSONL: '卡片指令不完整，请检查 A2UI 源码或重新生成。',
  INVALID_A2UI_COMPONENT: '卡片包含不支持的组件或属性。',
  INVALID_A2UI_REFERENCE: '卡片组件引用有误，请检查子组件 ID。',
  MODEL_DID_NOT_RETURN_VALID_A2UI: '助手没有返回可用的卡片，请调整要求后重试。',
  A2UI_COMPONENT_NOT_ALLOWED: '卡片包含当前空间未启用的组件，请调整设计或组件白名单。',
  BUILDER_MODEL_UNAVAILABLE: '所选模型当前不可用，请切换模型。',
  BUILDER_RUNTIME_UNAVAILABLE: '卡片设计助手暂不可用，仍可手动编辑。',
  BUILDER_SKILLS_UNAVAILABLE: '卡片设计助手的内置技能不完整，请联系管理员。你仍可手动编辑。',
  BUILDER_SESSION_SANDBOX_UNAVAILABLE: '助手运行环境暂不可用，仍可手动编辑。',
  REVISION_CONFLICT: '卡片已被更新，请保留你的修改，刷新后再编辑。',
};

export function cardError(error: unknown) {
  return (error instanceof ApiError && error.code && messages[error.code]) || errorText(error);
}
