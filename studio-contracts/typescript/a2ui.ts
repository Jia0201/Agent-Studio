import { z } from 'zod';

export const A2UI_PROTOCOL_VERSION = '1.0' as const;
export const A2UI_V1_BASIC_CATALOG_ID =
  'https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json' as const;
export const A2UI_V09_BASIC_CATALOG_ID =
  'https://a2ui.org/specification/v0_9/catalogs/basic/catalog.json' as const;

export const A2UI_MAX_PAYLOAD_BYTES = 200_000;
export const A2UI_MAX_SURFACES = 8;
export const A2UI_MAX_COMPONENTS_PER_SURFACE = 120;
export const A2UI_REQUIRED_COMPONENTS = ['Card', 'Column', 'Row', 'Text'] as const;

export const A2UI_CARD_CATEGORIES = [
  'order',
  'approval',
  'analytics',
  'form',
  'general',
] as const;

export type A2uiCardCategory = (typeof A2UI_CARD_CATEGORIES)[number];

export const A2UI_CARD_CATEGORY_LABELS: Record<A2uiCardCategory, string> = {
  order: '订单交易',
  approval: '审批工单',
  analytics: '数据看板',
  form: '交互表单',
  general: '通用业务',
};

export interface A2uiCatalogEntry {
  name: string;
  category: 'layout' | 'content' | 'input';
  label: string;
  summary: string;
}

/** Official A2UI v1.0 Basic Catalog components supported by @a2ui/react + @a2ui/web_core. */
export const A2UI_BASIC_CATALOG_ENTRIES: readonly A2uiCatalogEntry[] = [
  { name: 'Card', category: 'layout', label: '卡片容器', summary: '承载单子节点的卡片容器（常包裹 Column / Row）' },
  { name: 'Column', category: 'layout', label: '纵向布局', summary: '垂直排列子节点列表或数据模板列表' },
  { name: 'Row', category: 'layout', label: '横向布局', summary: '水平排列子节点，支持 justify / align 分布' },
  { name: 'List', category: 'layout', label: '列表容器', summary: '纵向或横向列表，支持绑定数组模板渲染' },
  { name: 'Tabs', category: 'layout', label: '标签页', summary: '多面板切换视图，适合对比与分组详情' },
  { name: 'Modal', category: 'layout', label: '弹窗', summary: '由触发器组件打开的局部详情或二次确认弹层' },
  { name: 'Divider', category: 'layout', label: '分割线', summary: '水平或垂直视觉分隔线' },
  { name: 'Text', category: 'content', label: '文本', summary: '支持字面量、@path 绑定、函数表达式与轻量 Markdown' },
  { name: 'Image', category: 'content', label: '图片', summary: '展示安全图片链接，支持 icon / avatar / header 等变体' },
  { name: 'Icon', category: 'content', label: '图标', summary: '内置标准语义图标（check / shoppingCart / search 等）' },
  { name: 'Video', category: 'content', label: '视频', summary: '展示安全视频媒体资源' },
  { name: 'AudioPlayer', category: 'content', label: '音频', summary: '展示安全音频播放器' },
  { name: 'Button', category: 'input', label: '操作按钮', summary: '触发 action.event 回传 Agent，支持 default / primary / borderless' },
  { name: 'TextField', category: 'input', label: '输入框', summary: '支持双向 @path 绑定的单行/多行/数字/密码输入' },
  { name: 'CheckBox', category: 'input', label: '复选框', summary: '布尔开关项，支持双向绑定与校验' },
  { name: 'ChoicePicker', category: 'input', label: '选项选择器', summary: '单选或多选（checkbox / chips 形态）' },
  { name: 'Slider', category: 'input', label: '滑块', summary: '数值范围选择滑块' },
  { name: 'DateTimeInput', category: 'input', label: '日期时间', summary: 'ISO 8601 日期/时间选择器' },
] as const;

export const A2UI_DYNAMIC_CARD_PROMPT = `
[A2UI 动态交互卡片能力已启用]
当回复包含结构化业务数据（如订单详情、查询列表、统计摘要、多方案对比）或需要用户点击按钮/填写表单进行下一步操作时，请优先使用官方 A2UI v1.0 协议动态拼装交互卡片；普通闲聊或纯文字解释保持常规 Markdown 回复即可。
严禁编造数据，卡片内容必须来自真实上下文或工具/MCP 返回结果。

输出格式：
- 可以在自然语言说明后附加一个 \`\`\`a2ui 代码块，代码块内使用 JSONL（每行一条 JSON 消息）或 JSON 数组。
- 每张卡片通过 3 类消息组成：
  1. {"version":"1.0","createSurface":{"surfaceId":"<唯一ID>","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"}}
  2. {"version":"1.0","updateComponents":{"surfaceId":"<唯一ID>","components":[...]}}
     - 必须包含 id 为 "root" 的根组件（推荐 Card 包裹 Column）。
     - 组件扁平平铺，容器通过 id 引用子组件（Card 用 child，Column/Row/List 用 children 数组或 {"componentId":"...","path":"/items"} 模板）。
     - 可用官方基础组件：Card、Column、Row、List、Tabs、Modal、Divider、Text(text, variant: "body"|"caption")、Image(url, description, variant)、Icon(name)、Button(child, variant: "primary"|"default"|"borderless", action)、TextField(label, value, placeholder, variant)、CheckBox(label, value)、ChoicePicker(label, variant, options, value, displayStyle)、Slider(label, min, max, value)、DateTimeInput(value, enableDate, enableTime)。
     - 动态绑定使用 {"@path":"/字段路径"}；交互按钮使用 {"event":{"name":"action_name","userMessage":"给用户看的动作说明","context":{"key":{"@path":"/字段"}}}}。
  3. {"version":"1.0","updateDataModel":{"surfaceId":"<唯一ID>","path":"/","value":{...真实业务数据...}}}
`.trim();

export type A2uiEnvelope = Record<string, unknown>;

export type A2uiReplySegment =
  | { kind: 'markdown'; text: string }
  | { kind: 'a2ui'; messages: A2uiEnvelope[]; raw: string; pending?: boolean };

export interface A2uiParsedContent {
  segments: A2uiReplySegment[];
  hasA2ui: boolean;
}

export const a2uiUserActionSchema = z.object({
  name: z.string().trim().min(1).max(120),
  surfaceId: z.string().trim().min(1).max(120),
  sourceComponentId: z.string().trim().max(120).optional(),
  userMessage: z.string().trim().max(2000).optional(),
  context: z.record(z.string(), z.unknown()).optional(),
});

export type A2uiUserAction = z.infer<typeof a2uiUserActionSchema>;

const allBasicComponentNames = A2UI_BASIC_CATALOG_ENTRIES.map((item) => item.name);

export const a2uiWorkspaceSettingsSchema = z
  .object({
    primaryColor: z
      .string()
      .trim()
      .regex(/^#[0-9a-fA-F]{6}$/, '主题主色需为 6 位十六进制色值（如 #2563eb）')
      .default('#2563eb'),
    borderRadius: z.enum(['sm', 'md', 'lg']).default('md'),
    density: z.enum(['comfortable', 'compact']).default('comfortable'),
    allowedComponents: z
      .array(z.string().refine((name) => allBasicComponentNames.includes(name), '未知的基础组件'))
      .min(A2UI_REQUIRED_COMPONENTS.length)
      .max(allBasicComponentNames.length)
      .refine(
        (list) => A2UI_REQUIRED_COMPONENTS.every((required) => list.includes(required)),
        '必须保留 Card、Column、Row、Text 四个核心基础组件'
      )
      .default([...allBasicComponentNames]),
  })
  .strict();

export type A2uiWorkspaceSettings = z.infer<typeof a2uiWorkspaceSettingsSchema>;

export const DEFAULT_A2UI_WORKSPACE_SETTINGS: A2uiWorkspaceSettings = {
  primaryColor: '#2563eb',
  borderRadius: 'md',
  density: 'comfortable',
  allowedComponents: [...allBasicComponentNames],
};

export const a2uiCardGuideSchema = z
  .object({
    name: z.string().trim().min(1, '请填写卡片范例名称').max(64, '名称不能超过 64 个字符'),
    category: z.enum(A2UI_CARD_CATEGORIES).default('general'),
    description: z
      .string()
      .trim()
      .min(1, '请填写给智能体参考的适用场景说明')
      .max(500, '说明不能超过 500 个字符'),
    sampleData: z
      .record(z.string(), z.unknown())
      .refine((value) => JSON.stringify(value).length <= 32768, '业务样例 JSON 最多 32KB')
      .default({}),
    a2uiJsonl: z.string().trim().min(1, 'A2UI 范例内容不能为空').max(65536, 'A2UI 范例最多 64KB'),
  })
  .strict();

export type A2uiCardGuide = z.infer<typeof a2uiCardGuideSchema>;

export interface A2uiCardGuideRecord {
  id: string;
  revision: number;
  versionId: string;
  document: A2uiCardGuide;
  createdAt: string;
  updatedAt: string;
}

export interface A2uiWorkspaceSettingsRecord {
  revision: number;
  settings: A2uiWorkspaceSettings;
  updatedAt: string | null;
}

export const a2uiGenerateCardRequestSchema = z
  .object({
    deploymentId: z.uuid(),
    name: z.string().trim().max(64).optional(),
    category: z.enum(A2UI_CARD_CATEGORIES).optional(),
    scenario: z.string().trim().min(1, '请描述业务场景和期望的交互按钮').max(1500),
    sampleData: z
      .record(z.string(), z.unknown())
      .refine((value) => JSON.stringify(value).length <= 32768, '业务样例 JSON 最多 32KB'),
  })
  .strict();

export type A2uiGenerateCardRequest = z.infer<typeof a2uiGenerateCardRequestSchema>;

const RADIUS_MAP: Record<A2uiWorkspaceSettings['borderRadius'], string> = {
  sm: '8px',
  md: '12px',
  lg: '16px',
};

export function a2uiThemeCssVars(
  settings: Partial<A2uiWorkspaceSettings> | null | undefined
): Record<string, string> {
  const color =
    settings?.primaryColor && /^#[0-9a-fA-F]{6}$/.test(settings.primaryColor)
      ? settings.primaryColor
      : DEFAULT_A2UI_WORKSPACE_SETTINGS.primaryColor;
  const radius = RADIUS_MAP[settings?.borderRadius ?? 'md'] ?? '12px';
  const compact = settings?.density === 'compact';
  return {
    '--a2ui-color-primary': color,
    '--a2ui-border-radius': radius,
    '--a2ui-spacing-m': compact ? '6px' : '10px',
    '--a2ui-spacing-l': compact ? '10px' : '16px',
  };
}

const FORBIDDEN_KEYS = new Set(['__proto__', 'prototype', 'constructor']);
const UNSAFE_URL_SCHEME = /^\s*(?:javascript|vbscript|data\s*:\s*text\/html)/i;
const MESSAGE_KEYS = [
  'createSurface',
  'updateComponents',
  'updateDataModel',
  'deleteSurface',
  'beginRendering',
  'surfaceUpdate',
  'dataModelUpdate',
] as const;

function sanitizeNode(value: unknown, depth = 0): { ok: boolean; value: unknown } {
  if (depth > 32) return { ok: false, value: null };
  if (value === null || typeof value === 'string' || typeof value === 'boolean') {
    return { ok: true, value };
  }
  if (typeof value === 'number') {
    return Number.isFinite(value) ? { ok: true, value } : { ok: false, value: null };
  }
  if (Array.isArray(value)) {
    const out: unknown[] = [];
    for (const item of value) {
      const next = sanitizeNode(item, depth + 1);
      if (!next.ok) return next;
      out.push(next.value);
    }
    return { ok: true, value: out };
  }
  if (typeof value === 'object') {
    const out: Record<string, unknown> = {};
    for (const [key, entry] of Object.entries(value as Record<string, unknown>)) {
      if (FORBIDDEN_KEYS.has(key)) return { ok: false, value: null };
      if ((key === 'url' || key === 'href') && typeof entry === 'string' && UNSAFE_URL_SCHEME.test(entry)) {
        return { ok: false, value: null };
      }
      if ((key === 'path' || key === '@path') && typeof entry === 'string') {
        const segments = entry.split('/').filter(Boolean);
        if (segments.some((segment) => FORBIDDEN_KEYS.has(segment))) {
          return { ok: false, value: null };
        }
      }
      const next = sanitizeNode(entry, depth + 1);
      if (!next.ok) return next;
      out[key] = next.value;
    }
    return { ok: true, value: out };
  }
  return { ok: false, value: null };
}

function normalizeMessage(raw: unknown): A2uiEnvelope | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const sanitized = sanitizeNode(raw);
  if (!sanitized.ok || !sanitized.value || typeof sanitized.value !== 'object') return null;
  const record = sanitized.value as Record<string, unknown>;

  const hasKnownKey = MESSAGE_KEYS.some((key) => key in record && record[key] && typeof record[key] === 'object');
  if (!hasKnownKey) return null;

  const isLegacyV08 = 'beginRendering' in record || 'surfaceUpdate' in record || 'dataModelUpdate' in record;
  if (!isLegacyV08) {
    const rawVersion = typeof record.version === 'string' ? record.version.trim() : '';
    if (!rawVersion || rawVersion === 'v1.0' || rawVersion === '1.0') {
      record.version = A2UI_PROTOCOL_VERSION;
    } else if (rawVersion === '0.9') {
      record.version = 'v0.9';
    }
  }

  if (record.createSurface && typeof record.createSurface === 'object' && !Array.isArray(record.createSurface)) {
    const createSurface = record.createSurface as Record<string, unknown>;
    const catalogId = typeof createSurface.catalogId === 'string' ? createSurface.catalogId.trim() : '';
    if (!catalogId || catalogId === 'basic' || catalogId === 'basic_catalog' || catalogId === 'standard') {
      createSurface.catalogId =
        record.version === 'v0.9' ? A2UI_V09_BASIC_CATALOG_ID : A2UI_V1_BASIC_CATALOG_ID;
    }
  }

  if (record.updateComponents && typeof record.updateComponents === 'object' && !Array.isArray(record.updateComponents)) {
    const update = record.updateComponents as Record<string, unknown>;
    if (!Array.isArray(update.components) || update.components.length > A2UI_MAX_COMPONENTS_PER_SURFACE) {
      return null;
    }
  }

  return record;
}

function enforceSurfaceLimits(messages: A2uiEnvelope[]): A2uiEnvelope[] {
  const surfaces = new Set<string>();
  const componentCounts = new Map<string, number>();
  const accepted: A2uiEnvelope[] = [];

  for (const msg of messages) {
    const envelope =
      (msg.createSurface as Record<string, unknown> | undefined) ??
      (msg.updateComponents as Record<string, unknown> | undefined) ??
      (msg.updateDataModel as Record<string, unknown> | undefined) ??
      (msg.deleteSurface as Record<string, unknown> | undefined) ??
      (msg.beginRendering as Record<string, unknown> | undefined) ??
      (msg.surfaceUpdate as Record<string, unknown> | undefined) ??
      (msg.dataModelUpdate as Record<string, unknown> | undefined);

    const surfaceId = typeof envelope?.surfaceId === 'string' ? envelope.surfaceId : '';
    if (surfaceId) {
      if (!surfaces.has(surfaceId) && surfaces.size >= A2UI_MAX_SURFACES) continue;
      surfaces.add(surfaceId);
    }

    if (msg.updateComponents && typeof msg.updateComponents === 'object') {
      const comps = (msg.updateComponents as Record<string, unknown>).components;
      if (Array.isArray(comps)) {
        const nextCount = (componentCounts.get(surfaceId) ?? 0) + comps.length;
        if (nextCount > A2UI_MAX_COMPONENTS_PER_SURFACE) continue;
        componentCounts.set(surfaceId, nextCount);
      }
    }
    accepted.push(msg);
  }
  return accepted;
}

/**
 * Parses an A2UI payload in JSON array, single JSON object, `{ messages: [...] }`, or JSONL format.
 */
export function parseA2uiMessages(source: string): A2uiEnvelope[] {
  const trimmed = source.trim();
  if (!trimmed || trimmed.length > A2UI_MAX_PAYLOAD_BYTES) return [];

  // 1. Try single JSON document (object, array, or { messages: [...] })
  try {
    const parsed: unknown = JSON.parse(trimmed);
    const list = Array.isArray(parsed)
      ? parsed
      : parsed && typeof parsed === 'object' && Array.isArray((parsed as Record<string, unknown>).messages)
        ? ((parsed as Record<string, unknown>).messages as unknown[])
        : [parsed];
    const normalized = list.map(normalizeMessage).filter((item): item is A2uiEnvelope => item !== null);
    if (normalized.length > 0 && normalized.length === list.length) {
      return enforceSurfaceLimits(normalized);
    }
  } catch {
    // Fall through to JSONL parsing.
  }

  // 2. Try JSONL (one JSON message per non-empty line)
  const lines = trimmed
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean);
  if (!lines.length) return [];

  const collected: A2uiEnvelope[] = [];
  for (const line of lines) {
    try {
      const parsed: unknown = JSON.parse(line);
      const normalized = normalizeMessage(parsed);
      if (normalized) collected.push(normalized);
    } catch {
      // Ignore incomplete trailing line during streaming.
    }
  }
  return enforceSurfaceLimits(collected);
}

const CLOSED_FENCE_RE = /```(a2ui|json)\s*\r?\n([\s\S]*?)```/gi;
const OPEN_A2UI_FENCE_RE = /```a2ui\s*\r?\n([\s\S]*)$/i;

/**
 * Splits an assistant message into ordered Markdown and A2UI surface segments.
 * Supports mixed prose + ```a2ui (or ```json containing A2UI messages), standalone A2UI JSON/JSONL,
 * and progressive streaming when an ```a2ui fence is still open.
 */
export function parseA2uiContent(text: string): A2uiParsedContent {
  if (!text || text.length > A2UI_MAX_PAYLOAD_BYTES * 2) {
    return { segments: text ? [{ kind: 'markdown', text }] : [], hasA2ui: false };
  }

  // Case 1: Standalone A2UI JSON or JSONL without markdown fences.
  if (!text.includes('```')) {
    const trimmed = text.trim();
    if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
      const direct = parseA2uiMessages(trimmed);
      if (direct.length > 0) {
        return {
          segments: [{ kind: 'a2ui', messages: direct, raw: trimmed }],
          hasA2ui: true,
        };
      }
    }
    return { segments: [{ kind: 'markdown', text }], hasA2ui: false };
  }

  // Case 2: Mixed Markdown and fenced ```a2ui / ```json blocks.
  const segments: A2uiReplySegment[] = [];
  let cursor = 0;
  let hasA2ui = false;
  CLOSED_FENCE_RE.lastIndex = 0;

  let match: RegExpExecArray | null;
  while ((match = CLOSED_FENCE_RE.exec(text)) !== null) {
    const [full, lang, body] = match;
    const messages = parseA2uiMessages(body);
    if (messages.length > 0) {
      const before = text.slice(cursor, match.index);
      if (before.trim()) segments.push({ kind: 'markdown', text: before });
      segments.push({ kind: 'a2ui', messages, raw: body.trim() });
      hasA2ui = true;
      cursor = match.index + full.length;
    } else if (lang.toLowerCase() === 'a2ui') {
      // Malformed explicit a2ui fence: keep as markdown so user still sees safe fallback.
      const chunk = text.slice(cursor, match.index + full.length);
      if (chunk.trim()) segments.push({ kind: 'markdown', text: chunk });
      cursor = match.index + full.length;
    }
  }

  const tail = text.slice(cursor);
  const openMatch = OPEN_A2UI_FENCE_RE.exec(tail);
  if (openMatch) {
    const beforeOpen = tail.slice(0, openMatch.index);
    if (beforeOpen.trim()) segments.push({ kind: 'markdown', text: beforeOpen });
    const partialBody = openMatch[1];
    const partialMessages = parseA2uiMessages(partialBody);
    segments.push({
      kind: 'a2ui',
      messages: partialMessages,
      raw: partialBody.trim(),
      pending: true,
    });
    hasA2ui = true;
  } else if (tail.trim()) {
    segments.push({ kind: 'markdown', text: tail });
  }

  if (!segments.length && text) {
    segments.push({ kind: 'markdown', text });
  }

  return { segments, hasA2ui };
}

/**
 * Formats a user interaction dispatched by an A2UI surface into a clean follow-up prompt
 * so any connected Agent/MCP runtime can act on it.
 */
export function formatA2uiUserAction(action: A2uiUserAction): string {
  const safeContext =
    action.context && Object.keys(action.context).length > 0
      ? sanitizeNode(action.context)
      : { ok: true, value: undefined };
  const contextText =
    safeContext.ok && safeContext.value && Object.keys(safeContext.value as Record<string, unknown>).length > 0
      ? JSON.stringify(safeContext.value)
      : '';

  if (action.userMessage?.trim()) {
    return contextText
      ? `${action.userMessage.trim()}\n\n[A2UI Action: ${action.name}] ${contextText}`
      : action.userMessage.trim();
  }
  return contextText
    ? `[A2UI Action: ${action.name}] ${contextText}`
    : `[A2UI Action: ${action.name}]`;
}

export interface A2uiDemoPreset {
  id: string;
  title: string;
  category: A2uiCardCategory;
  subtitle: string;
  description: string;
  sampleData: Record<string, unknown>;
  jsonl: string;
}

export const A2UI_DEMO_PRESETS: readonly A2uiDemoPreset[] = [
  {
    id: 'order-detail',
    title: '订单详情动态卡片',
    category: 'order',
    subtitle: 'MCP / HTTP 查单后动态拼装',
    description: '当用户查询订单状态、实付金额、预计送达时间或需要申请售后/查看物流时参考此卡片布局。',
    sampleData: {
      order: {
        id: 'ORD-20261215-8842',
        status: '运输中 · 顺丰速运',
        item: 'AI Studio 智能硬件开发套件 × 1',
        amount: 1299,
        currency: 'CNY',
        eta: '明天 14:00 前',
        carrier: 'SF-Express',
        address: '上海市浦东新区张江高科技园区科苑路 88 号',
      },
    },
    jsonl: [
      JSON.stringify({
        version: '1.0',
        createSurface: { surfaceId: 'order-card', catalogId: A2UI_V1_BASIC_CATALOG_ID },
      }),
      JSON.stringify({
        version: '1.0',
        updateComponents: {
          surfaceId: 'order-card',
          components: [
            { id: 'root', component: 'Card', child: 'card-body' },
            { id: 'card-body', component: 'Column', children: ['header-row', 'order-sub', 'div-1', 'meta-row', 'addr-text', 'div-2', 'actions-row'] },
            { id: 'header-row', component: 'Row', justify: 'spaceBetween', align: 'center', children: ['title', 'status'] },
            { id: 'title', component: 'Text', text: { '@path': '/order/title' } },
            { id: 'status', component: 'Text', text: { '@path': '/order/statusLabel' }, variant: 'caption' },
            { id: 'order-sub', component: 'Text', text: { '@path': '/order/subtitle' }, variant: 'caption' },
            { id: 'div-1', component: 'Divider' },
            { id: 'meta-row', component: 'Row', justify: 'spaceBetween', children: ['amount-col', 'eta-col'] },
            { id: 'amount-col', component: 'Column', children: ['amount-label', 'amount-val'] },
            { id: 'amount-label', component: 'Text', text: '实付金额', variant: 'caption' },
            { id: 'amount-val', component: 'Text', text: { '@path': '/order/amountText' } },
            { id: 'eta-col', component: 'Column', children: ['eta-label', 'eta-val'] },
            { id: 'eta-label', component: 'Text', text: '预计送达', variant: 'caption' },
            { id: 'eta-val', component: 'Text', text: { '@path': '/order/eta' } },
            { id: 'addr-text', component: 'Text', text: { '@path': '/order/address' }, variant: 'caption' },
            { id: 'div-2', component: 'Divider' },
            { id: 'actions-row', component: 'Row', justify: 'end', children: ['btn-refund', 'btn-track'] },
            { id: 'btn-refund-label', component: 'Text', text: '申请售后' },
            {
              id: 'btn-refund',
              component: 'Button',
              child: 'btn-refund-label',
              variant: 'default',
              action: {
                event: {
                  name: 'request_after_sale',
                  userMessage: '为该订单发起售后申请',
                  context: { orderId: { '@path': '/order/id' } },
                },
              },
            },
            { id: 'btn-track-label', component: 'Text', text: '查看实时物流' },
            {
              id: 'btn-track',
              component: 'Button',
              child: 'btn-track-label',
              variant: 'primary',
              action: {
                event: {
                  name: 'track_shipment',
                  userMessage: '查询该订单的最新物流轨迹',
                  context: { orderId: { '@path': '/order/id' }, carrier: { '@path': '/order/carrier' } },
                },
              },
            },
          ],
        },
      }),
      JSON.stringify({
        version: '1.0',
        updateDataModel: {
          surfaceId: 'order-card',
          path: '/',
          value: {
            order: {
              id: 'ORD-20261215-8842',
              title: '**订单 #ORD-20261215-8842**',
              statusLabel: '运输中 · 顺丰速运',
              subtitle: 'AI Studio 智能硬件开发套件 × 1',
              amountText: '**¥ 1,299.00**',
              eta: '明天 14:00 前',
              carrier: 'SF-Express',
              address: '收货地址：上海市浦东新区张江高科技园区科苑路 88 号',
            },
          },
        },
      }),
    ].join('\n'),
  },
  {
    id: 'approval-form',
    title: '交互式审批表单卡片',
    category: 'approval',
    subtitle: '双向数据绑定 + 提交回传',
    description: '当涉及工单退款审批、权限复核等需要用户选择处理结论并填写备注提交的场景时参考此卡片布局。',
    sampleData: {
      ticketId: 'TK-9041',
      refundAmount: 180,
      reason: '物流签收异常申请部分退款',
      defaultDecision: 'approve',
      notifyUser: true,
    },
    jsonl: [
      JSON.stringify({
        version: '1.0',
        createSurface: { surfaceId: 'approval-card', catalogId: A2UI_V1_BASIC_CATALOG_ID },
      }),
      JSON.stringify({
        version: '1.0',
        updateComponents: {
          surfaceId: 'approval-card',
          components: [
            { id: 'root', component: 'Card', child: 'form-col' },
            { id: 'form-col', component: 'Column', children: ['form-title', 'form-desc', 'priority-picker', 'comment-input', 'notify-check', 'submit-row'] },
            { id: 'form-title', component: 'Text', text: '**工单退款审批确认**' },
            { id: 'form-desc', component: 'Text', text: '客户申请部分退款 ¥ 180.00，请选择处理结论并填写备注。', variant: 'caption' },
            {
              id: 'priority-picker',
              component: 'ChoicePicker',
              label: '审批结论',
              variant: 'mutuallyExclusive',
              displayStyle: 'chips',
              options: [
                { label: '同意退款', value: 'approve' },
                { label: '转人工复核', value: 'escalate' },
                { label: '驳回申请', value: 'reject' },
              ],
              value: { '@path': '/form/decision' },
            },
            {
              id: 'comment-input',
              component: 'TextField',
              label: '审批备注',
              placeholder: '输入说明，提交后会回传给智能体…',
              variant: 'shortText',
              value: { '@path': '/form/comment' },
            },
            {
              id: 'notify-check',
              component: 'CheckBox',
              label: '处理完成后自动发送短信通知用户',
              value: { '@path': '/form/notifyUser' },
            },
            { id: 'submit-row', component: 'Row', justify: 'end', children: ['submit-btn'] },
            { id: 'submit-label', component: 'Text', text: '提交审批结果' },
            {
              id: 'submit-btn',
              component: 'Button',
              child: 'submit-label',
              variant: 'primary',
              action: {
                event: {
                  name: 'submit_refund_approval',
                  userMessage: '提交退款审批表单',
                  context: {
                    ticketId: 'TK-9041',
                    decision: { '@path': '/form/decision' },
                    comment: { '@path': '/form/comment' },
                    notifyUser: { '@path': '/form/notifyUser' },
                  },
                },
              },
            },
          ],
        },
      }),
      JSON.stringify({
        version: '1.0',
        updateDataModel: {
          surfaceId: 'approval-card',
          path: '/',
          value: {
            form: {
              decision: ['approve'],
              comment: '核验物流签收异常，同意原路退回',
              notifyUser: true,
            },
          },
        },
      }),
    ].join('\n'),
  },
  {
    id: 'multi-tab-report',
    title: '多视图数据分析卡片',
    category: 'analytics',
    subtitle: 'Tabs + List 数据模板',
    description: '当汇总多维经营指标、异常预警或对比报表时参考此卡片布局，使用 Tabs 分组展示并附带导出动作。',
    sampleData: {
      date: '2026-12-15',
      kpi: { orders: 1284, gmv: 428900, fulfillmentRate: '98.4%' },
      alerts: [
        { region: 'east-china', message: '华东仓 3 笔订单超时未揽收（> 12h）', count: 3 },
        { region: 'all', message: '售后待审工单 2 笔，建议今日内处理', count: 2 },
      ],
    },
    jsonl: [
      JSON.stringify({
        version: '1.0',
        createSurface: { surfaceId: 'metrics-card', catalogId: A2UI_V1_BASIC_CATALOG_ID },
      }),
      JSON.stringify({
        version: '1.0',
        updateComponents: {
          surfaceId: 'metrics-card',
          components: [
            { id: 'root', component: 'Card', child: 'report-col' },
            { id: 'report-col', component: 'Column', children: ['report-title', 'report-tabs'] },
            { id: 'report-title', component: 'Text', text: '**今日订单经营看板**' },
            {
              id: 'report-tabs',
              component: 'Tabs',
              tabs: [
                { title: '核心指标', child: 'kpi-row' },
                { title: '异常预警', child: 'alerts-col' },
              ],
            },
            { id: 'kpi-row', component: 'Row', justify: 'spaceBetween', children: ['kpi-1', 'kpi-2', 'kpi-3'] },
            { id: 'kpi-1', component: 'Column', children: ['kpi-1-l', 'kpi-1-v'] },
            { id: 'kpi-1-l', component: 'Text', text: '成交单量', variant: 'caption' },
            { id: 'kpi-1-v', component: 'Text', text: { '@path': '/kpi/orders' } },
            { id: 'kpi-2', component: 'Column', children: ['kpi-2-l', 'kpi-2-v'] },
            { id: 'kpi-2-l', component: 'Text', text: 'GMV', variant: 'caption' },
            { id: 'kpi-2-v', component: 'Text', text: { '@path': '/kpi/gmv' } },
            { id: 'kpi-3', component: 'Column', children: ['kpi-3-l', 'kpi-3-v'] },
            { id: 'kpi-3-l', component: 'Text', text: '履约及时率', variant: 'caption' },
            { id: 'kpi-3-v', component: 'Text', text: { '@path': '/kpi/fulfillment' } },
            { id: 'alerts-col', component: 'Column', children: ['alert-1', 'alert-2', 'export-btn'] },
            { id: 'alert-1', component: 'Text', text: '• 华东仓 3 笔订单超时未揽收（> 12h）' },
            { id: 'alert-2', component: 'Text', text: '• 售后待审工单 2 笔，建议今日内处理' },
            { id: 'export-label', component: 'Text', text: '导出异常订单明细' },
            {
              id: 'export-btn',
              component: 'Button',
              child: 'export-label',
              variant: 'default',
              action: {
                event: {
                  name: 'export_delayed_orders',
                  userMessage: '导出超时未揽收订单明细',
                  context: { region: 'east-china', count: 3 },
                },
              },
            },
          ],
        },
      }),
      JSON.stringify({
        version: '1.0',
        updateDataModel: {
          surfaceId: 'metrics-card',
          path: '/',
          value: {
            kpi: {
              orders: '**1,284 单**',
              gmv: '**¥ 428,900**',
              fulfillment: '**98.4%**',
            },
          },
        },
      }),
    ].join('\n'),
  },
];
