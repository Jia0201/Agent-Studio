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
     - 组件 id 仅使用英文字母、数字和下划线，不能以数字开头。保留范例的 createSurface.metadata.extensions.studioCard 配色和分栏子组件 weight。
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
    name: z.string().trim().min(1, '请填写卡片名称').max(64, '名称不能超过 64 个字符'),
    category: z.enum(A2UI_CARD_CATEGORIES).default('general'),
    description: z
      .string()
      .trim()
      .min(1, '请填写给智能体参考的适用场景说明')
      .max(500, '说明不能超过 500 个字符'),
    sampleData: z
      .record(z.string(), z.unknown())
      .refine((value) => new TextEncoder().encode(JSON.stringify(value)).length <= 32768, '业务样例 JSON 最多 32KB')
      .default({}),
    a2uiJsonl: z.string().trim().min(1, '请先选择模板或填写卡片内容').max(65536, 'A2UI 范例最多 64KB'),
  })
  .strict();

export type A2uiCardGuide = z.infer<typeof a2uiCardGuideSchema>;

export type A2uiCardStatus = 'draft' | 'published' | 'modified';

export interface A2uiCardListParams {
  search: string;
  category: A2uiCardCategory | 'all';
  status: A2uiCardStatus | 'all';
  page: number;
  pageSize: number;
}

export interface A2uiCardPage {
  items: A2uiCardGuideRecord[];
  total: number;
  page: number;
  pageSize: number;
}

export interface A2uiCardGuideRecord {
  status: A2uiCardStatus;
  canEdit: boolean;
  publishedRevision?: number | null;
  publishedVersionId?: string | null;
  publishedAt?: string | null;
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

const cardColor = z.string().regex(/^#[0-9a-fA-F]{6}$/, '请输入六位十六进制色值');
const styleTarget = z.string().regex(/^[a-zA-Z_][a-zA-Z0-9_]{0,63}$/)
  .refine(key => !['__proto__', 'constructor', 'prototype'].includes(key));
export const a2uiElementStyleSchema = z.object({
  background: cardColor.optional(),
  gradientTo: cardColor.optional(),
  color: cardColor.optional(),
  borderColor: cardColor.optional(),
  angle: z.int().min(0).max(360).optional(),
  radius: z.int().min(0).max(48).optional(),
  padding: z.int().min(0).max(48).optional(),
  gap: z.int().min(0).max(40).optional(),
  fontSize: z.int().min(10).max(64).optional(),
  fontWeight: z.literal([400, 500, 600, 700, 800]).optional(),
  align: z.enum(['left', 'center', 'right']).optional(),
  shadow: z.enum(['none', 'soft', 'raised']).optional(),
}).strict().refine(value => Object.values(value).some(v => v !== undefined));
export type A2uiElementStyle = z.infer<typeof a2uiElementStyleSchema>;

export const a2uiCardDesignSchema = z.object({
  primaryColor: cardColor.optional(),
  accentColor: cardColor.optional(),
  visual: z.enum(['delivery', 'receipt', 'trend', 'spotlight', 'plain', 'calendar', 'ticket', 'profile', 'progress', 'bars', 'notice']).optional(),
  layout: z.enum(['stack', 'split', 'metrics']).optional(),
  leftPercent: z.int().min(10).max(90).optional(),
  // Validate raw keys before z.record strips __proto__ from the parsed output.
  styles: z.unknown().refine(raw => !!raw && typeof raw === 'object' &&
    !Object.hasOwn(raw, '__proto__') && Object.keys(raw).length <= 64)
    .pipe(z.record(styleTarget, a2uiElementStyleSchema)).optional(),
}).strict().refine(value => value.leftPercent === undefined || value.layout === 'split',
  '只有双栏布局可以指定数据比例');

export type A2uiCardDesign = z.infer<typeof a2uiCardDesignSchema>;

export const a2uiGenerateCardRequestSchema = z
  .object({
    deploymentId: z.uuid(),
    conversationId: z.uuid().optional(),
    name: z.string().trim().max(64).optional(),
    category: z.enum(A2UI_CARD_CATEGORIES).optional(),
    scenario: z.string().trim().min(1, '请描述业务场景和期望的交互按钮').max(1500),
    referenceBrief: z.string().trim().min(1).max(3500).optional(),
    sampleData: z
      .record(z.string(), z.unknown())
      .refine((value) => new TextEncoder().encode(JSON.stringify(value)).length <= 32768, '业务样例 JSON 最多 32KB')
      .optional(),
    currentJsonl: z.string().trim().min(1).max(65536).optional(),
    instruction: z.string().trim().min(1).max(1500).optional(),
    design: a2uiCardDesignSchema.optional(),
  })
  .strict()
  .refine(value => !value.instruction || value.currentJsonl, '修改前请先生成或载入卡片');

export type A2uiGenerateCardRequest = z.infer<typeof a2uiGenerateCardRequestSchema>;

const RADIUS_MAP: Record<A2uiWorkspaceSettings['borderRadius'], string> = {
  sm: '8px',
  md: '12px',
  lg: '16px',
};

function onColor(hex: string) {
  const [r, g, b] = [1, 3, 5].map(start => {
    const c = parseInt(hex.slice(start, start + 2), 16) / 255;
    return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b > 0.179 ? '#000000' : '#ffffff';
}

// studioCard is a vendor extension. Only validated color tokens reach CSS.
export function a2uiThemeCssVars(
  settings: Partial<A2uiWorkspaceSettings> | null | undefined,
  design?: unknown
): Record<string, string> {
  const card = a2uiCardDesignSchema.safeParse(design).data;
  const color = card?.primaryColor ?? cardColor.safeParse(settings?.primaryColor).data
    ?? DEFAULT_A2UI_WORKSPACE_SETTINGS.primaryColor;
  const accent = card?.accentColor ?? color;
  const foreground = onColor(color);
  const radius = RADIUS_MAP[settings?.borderRadius ?? 'md'] ?? '12px';
  const compact = settings?.density === 'compact';
  return {
    '--a2ui-color-primary': color,
    '--a2ui-color-accent': accent,
    '--a2ui-color-on-primary': foreground,
    '--a2ui-color-primary-hover': `color-mix(in srgb, ${color} 90%, ${foreground === '#ffffff' ? 'black' : 'white'})`,
    '--a2ui-color-surface': '#ffffff',
    '--a2ui-color-on-surface': '#182233',
    '--a2ui-color-on-secondary': '#25334a',
    '--a2ui-color-secondary-hover': '#f1f4f8',
    '--a2ui-color-border': '#dce1ea',
    '--a2ui-icon-color': accent,
    '--a2ui-text-color-text': '#182233',
    '--a2ui-text-caption-color': '#596579',
    '--a2ui-tabs-header-color-active': foreground === '#ffffff' ? color : '#182233',
    '--a2ui-card-background': `linear-gradient(90deg, ${color}, ${accent}) top / 100% 3px no-repeat, linear-gradient(165deg, ${accent}0c, #ffffff 45%) #ffffff`,
    '--a2ui-card-padding': compact ? '14px' : '20px',
    '--a2ui-border-radius': radius,
    '--a2ui-spacing-m': compact ? '6px' : '10px',
    '--a2ui-spacing-l': compact ? '10px' : '16px',
  };
}

const FORBIDDEN_KEYS = new Set(['__proto__', 'prototype', 'constructor']);
const URL_KEYS = new Set(['url', 'href', 'posterUrl', 'iconUrl', 'src']);
const SAFE_DATA_IMAGE = /^data:image\/(?:png|jpeg|jpg|gif|webp);base64,[A-Za-z0-9+/=\s]+$/i;
const SAFE_EXTERNAL_URL = /^https?:\/\/[^\s/$.?#].[^\s]*$/i;
const SAFE_ANCHOR_URL = /^#[\w-]+$/;

/** Allow only safe http(s), raster data-image, or in-page anchor URLs; block control chars, script/SVG schemes, and internal /api paths. */
export function isSafeA2uiUrl(raw: string): boolean {
  for (let i = 0; i < raw.length; i++) {
    const code = raw.charCodeAt(i);
    if (code <= 31 || code === 127) return false;
  }
  const value = raw.trim();
  if (!value) return true;
  if (value.startsWith('//') || /^\/api(?:\/|$)/i.test(value)) return false;
  return SAFE_EXTERNAL_URL.test(value) || SAFE_DATA_IMAGE.test(value) || SAFE_ANCHOR_URL.test(value);
}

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
      if (URL_KEYS.has(key) && typeof entry === 'string' && !isSafeA2uiUrl(entry)) {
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

// Early Studio presets used kebab-case component IDs, rejected by the v1 renderer.
// Map references only. Never rewrite surface IDs, user data, paths or action names.
function repairLegacyIds(components: unknown[]) {
  const identifier = (value: unknown) =>
    typeof value === 'string' && value.includes('-') && /^[A-Za-z_][A-Za-z0-9_-]*$/.test(value)
      ? 'studioLegacy_' + value.replaceAll('_', '_u').replaceAll('-', '_h') : value;
  for (const item of components) {
    if (!item || typeof item !== 'object') continue;
    const node = item as A2uiEnvelope;
    for (const key of ['id', 'child', 'trigger', 'content']) {
      if (key in node) node[key] = identifier(node[key]);
    }
    if (Array.isArray(node.children)) node.children = node.children.map(identifier);
    else if (node.children && typeof node.children === 'object' && 'componentId' in node.children)
      node.children.componentId = identifier(node.children.componentId);
    if (Array.isArray(node.tabs)) {
      for (const tab of node.tabs) {
        if (tab && typeof tab === 'object' && 'child' in tab) tab.child = identifier(tab.child);
      }
    }
  }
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

  if (record.version === '1.0') {
    for (const body of [record.createSurface, record.updateComponents]) {
      if (body && typeof body === 'object' && 'components' in body && Array.isArray(body.components))
        repairLegacyIds(body.components);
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

    if (msg.updateComponents || msg.createSurface) {
      const comps = envelope?.components;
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
export function parseA2uiMessages(source: string, { strict = false } = {}): A2uiEnvelope[] {
  const checked = (list: A2uiEnvelope[]) => {
    const accepted = enforceSurfaceLimits(list);
    return strict && accepted.length !== list.length ? [] : accepted;
  };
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
      return checked(normalized);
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
      else if (strict) return [];
    } catch {
      // Only streaming callers tolerate an incomplete line.
      if (strict) return [];
    }
  }
  return checked(collected);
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

// Keep sample fields and @path bindings in sync. Each block starts with the node
// referenced by its parent, followed by its flat Basic Catalog descendants.
type PresetBinding = { '@path': string };
type PresetNode = { id: string; component: 'Text' | 'Row' | 'Column' | 'Button' | 'Divider' |
  'CheckBox' | 'ChoicePicker' | 'TextField' } & A2uiEnvelope;
type PresetBlock = [PresetNode, ...PresetNode[]];

function presetText(id: string, text: string | PresetBinding, variant: 'body' | 'caption' = 'body'): PresetBlock {
  return [{ id, component: 'Text', text, variant }];
}

function presetRow(id: string, ...blocks: PresetBlock[]): PresetBlock {
  return [
    { id, component: 'Row', justify: 'spaceBetween', align: 'center', children: blocks.map(([node]) => node.id) },
    ...blocks.flat(),
  ];
}

function presetMetric(id: string, label: string, value: PresetBinding, weight = 1): PresetBlock {
  return [
    { id, component: 'Column', weight, children: [id + '_label', id + '_value'] },
    ...presetText(id + '_label', label, 'caption'),
    ...presetText(id + '_value', value),
  ];
}

function presetButton(
  name: string, label: string, userMessage: string, context: Record<string, PresetBinding>,
  variant: 'primary' | 'default' = 'primary'
): PresetBlock {
  return [
    { id: name, component: 'Button', child: name + '_label', variant, weight: 1,
      action: { event: { name, userMessage, context } } },
    ...presetText(name + '_label', label),
  ];
}

function presetChoice(id: string, label: string, options: string[], value: PresetBinding): PresetBlock {
  return [{ id, component: 'ChoicePicker', variant: 'mutuallyExclusive', displayStyle: 'chips',
    label, options: options.map(item => ({ value: item, label: item })), value }];
}

function businessPreset<T extends Record<string, unknown>>({
  design, header, body, ...preset
}: Omit<A2uiDemoPreset, 'jsonl' | 'sampleData'> & {
  sampleData: T;
  design: A2uiCardDesign;
  header?: (data: T) => {
    label: string; value: string; detail: string;
    steps?: string[]; activeStep?: number; series?: number[]; captions?: string[];
  };
  body: (bind: (field: keyof T & string) => PresetBinding, data: T) => PresetBlock[];
}): A2uiDemoPreset {
  const surfaceId = preset.id;
  const blocks = body(field => ({ '@path': '/' + field }), preset.sampleData);
  const components = [
    { id: 'root', component: 'Card', child: 'body' },
    { id: 'body', component: 'Column', children: blocks.map(([node]) => node.id) },
    ...blocks.flat(),
  ];
  const value = { ...preset.sampleData, studioVisual: header?.(preset.sampleData) };
  const jsonl = [
    { createSurface: { surfaceId, catalogId: A2UI_V1_BASIC_CATALOG_ID, metadata: { extensions: { studioCard: design } } } },
    { updateComponents: { surfaceId, components } },
    { updateDataModel: { surfaceId, path: '/', value } },
  ].map(message => JSON.stringify({ version: A2UI_PROTOCOL_VERSION, ...message })).join('\n');
  return { ...preset, jsonl };
}

export const A2UI_DEMO_PRESETS: readonly A2uiDemoPreset[] = [
  {
    id: 'order-detail',
    title: '订单详情动态卡片',
    category: 'order',
    subtitle: 'MCP / HTTP 查单后动态拼装',
    description: '查询订单时展示实付金额、配送进度和预计送达时间，支持查看物流与申请售后。',
    sampleData: {
      order: {
        id: 'ORD-20261215-8842',
        status: '运输中 · 顺丰速运',
        latestEvent: '已离开杭州转运中心，发往上海',
        stages: ['已下单', '已发货', '运输中', '已签收'],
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
        createSurface: { surfaceId: 'order-card', catalogId: A2UI_V1_BASIC_CATALOG_ID, metadata: { extensions: { studioCard: { visual: 'delivery', layout: 'split', leftPercent: 60 } } } },
      }),
      JSON.stringify({
        version: '1.0',
        updateComponents: {
          surfaceId: 'order-card',
          components: [
            { id: 'root', component: 'Card', child: 'card_body' },
            { id: 'card_body', component: 'Column', children: ['meta_row', 'div_1', 'header_row', 'order_sub', 'addr_text', 'actions_row'] },
            { id: 'header_row', component: 'Row', justify: 'spaceBetween', align: 'center', children: ['title', 'status'] },
            { id: 'title', component: 'Text', text: { '@path': '/order/title' } },
            { id: 'status', component: 'Text', text: { '@path': '/order/statusLabel' }, variant: 'caption' },
            { id: 'order_sub', component: 'Text', text: { '@path': '/order/subtitle' }, variant: 'caption' },
            { id: 'div_1', component: 'Divider' },
            { id: 'meta_row', component: 'Row', justify: 'spaceBetween', children: ['amount_col', 'eta_col'] },
            { id: 'amount_col', component: 'Column', weight: 60, children: ['amount_label', 'amount_val'] },
            { id: 'amount_label', component: 'Text', text: '实付金额', variant: 'caption' },
            { id: 'amount_val', component: 'Text', text: { '@path': '/order/amountText' } },
            { id: 'eta_col', component: 'Column', weight: 40, children: ['eta_label', 'eta_val'] },
            { id: 'eta_label', component: 'Text', text: '预计送达', variant: 'caption' },
            { id: 'eta_val', component: 'Text', text: { '@path': '/order/eta' } },
            { id: 'addr_text', component: 'Text', text: { '@path': '/order/address' }, variant: 'caption' },
            { id: 'actions_row', component: 'Row', justify: 'end', children: ['btn_refund', 'btn_track'] },
            { id: 'btn_refund_label', component: 'Text', text: '申请售后' },
            {
              id: 'btn_refund',
              component: 'Button',
              child: 'btn_refund_label',
              variant: 'default',
              action: {
                event: {
                  name: 'request_after_sale',
                  userMessage: '为该订单发起售后申请',
                  context: { orderId: { '@path': '/order/id' } },
                },
              },
            },
            { id: 'btn_track_label', component: 'Text', text: '查看实时物流' },
            {
              id: 'btn_track',
              component: 'Button',
              child: 'btn_track_label',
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
            studioVisual: {
              label: '顺丰速运  ·  在途包裹', value: '包裹正在赶来', detail: '已离开杭州转运中心，发往上海',
              steps: ['已下单', '已发货', '运输中', '已签收'], activeStep: 2,
            },
            order: {
              id: 'ORD-20261215-8842',
              title: '**订单 ORD-20261215-8842**',
              statusLabel: '运输中',
              subtitle: 'AI Studio 智能硬件开发套件 × 1',
              amountText: '**¥ 1,299**',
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
    description: '审批退款申请时，选择处理结论，填写备注并确认是否通知用户。',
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
        createSurface: { surfaceId: 'approval-card', catalogId: A2UI_V1_BASIC_CATALOG_ID, metadata: { extensions: { studioCard: { visual: 'receipt', primaryColor: '#087963', accentColor: '#38b790', layout: 'stack' } } } },
      }),
      JSON.stringify({
        version: '1.0',
        updateComponents: {
          surfaceId: 'approval-card',
          components: [
            { id: 'root', component: 'Card', child: 'form_col' },
            { id: 'form_col', component: 'Column', children: ['priority_picker', 'comment_input', 'notify_check', 'submit_row'] },
            {
              id: 'priority_picker',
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
              id: 'comment_input',
              component: 'TextField',
              label: '审批备注',
              placeholder: '输入说明，提交后会回传给智能体…',
              variant: 'shortText',
              value: { '@path': '/form/comment' },
            },
            {
              id: 'notify_check',
              component: 'CheckBox',
              label: '处理完成后自动发送短信通知用户',
              value: { '@path': '/form/notifyUser' },
            },
            { id: 'submit_row', component: 'Row', children: ['submit_btn'] },
            { id: 'submit_label', component: 'Text', text: '提交审批结果' },
            {
              id: 'submit_btn', weight: 1,
              component: 'Button',
              child: 'submit_label',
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
            studioVisual: { label: '退款申请  ·  待审批', value: '¥ 180.00', detail: '物流签收异常  ·  工单 TK-9041' },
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
    description: '汇总订单量、成交额和履约率。可切换到异常预警，导出待处理的订单。',
    sampleData: {
      date: '2026-12-15',
      dailyGmv: [206100, 244500, 200000, 299800, 310200, 269000, 349700, 311500, 390200, 349500, 383900, 428900],
      kpi: { orders: 1284, gmv: 428900, average: 334.03, fulfillmentRate: '98.4%' },
      alerts: [
        { region: 'east-china', message: '华东仓 3 笔订单超时未揽收（> 12h）', count: 3 },
        { region: 'all', message: '售后待审工单 2 笔，建议今日内处理', count: 2 },
      ],
    },
    jsonl: [
      JSON.stringify({
        version: '1.0',
        createSurface: { surfaceId: 'metrics-card', catalogId: A2UI_V1_BASIC_CATALOG_ID, metadata: { extensions: { studioCard: { visual: 'trend', primaryColor: '#6745ac', accentColor: '#ea795d', layout: 'metrics' } } } },
      }),
      JSON.stringify({
        version: '1.0',
        updateComponents: {
          surfaceId: 'metrics-card',
          components: [
            { id: 'root', component: 'Card', child: 'report_col' },
            { id: 'report_col', component: 'Column', children: ['report_tabs'] },
            {
              id: 'report_tabs',
              component: 'Tabs',
              tabs: [
                { title: '核心指标', child: 'kpi_row' },
                { title: '异常预警', child: 'alerts_col' },
              ],
            },
            { id: 'kpi_row', component: 'Row', justify: 'spaceBetween', children: ['kpi_1', 'kpi_2', 'kpi_3'] },
            { id: 'kpi_1', component: 'Column', children: ['kpi_1_l', 'kpi_1_v'] },
            { id: 'kpi_1_l', component: 'Text', text: '成交单量', variant: 'caption' },
            { id: 'kpi_1_v', component: 'Text', text: { '@path': '/kpi/orders' } },
            { id: 'kpi_2', component: 'Column', children: ['kpi_2_l', 'kpi_2_v'] },
            { id: 'kpi_2_l', component: 'Text', text: '客单价', variant: 'caption' },
            { id: 'kpi_2_v', component: 'Text', text: { '@path': '/kpi/average' } },
            { id: 'kpi_3', component: 'Column', children: ['kpi_3_l', 'kpi_3_v'] },
            { id: 'kpi_3_l', component: 'Text', text: '履约及时率', variant: 'caption' },
            { id: 'kpi_3_v', component: 'Text', text: { '@path': '/kpi/fulfillment' } },
            { id: 'alerts_col', component: 'Column', children: ['alert_1', 'alert_2', 'export_btn'] },
            { id: 'alert_1', component: 'Text', text: '• 华东仓 3 笔订单超时未揽收（> 12h）' },
            { id: 'alert_2', component: 'Text', text: '• 售后待审工单 2 笔，建议今日内处理' },
            { id: 'export_label', component: 'Text', text: '导出异常订单明细' },
            {
              id: 'export_btn',
              component: 'Button',
              child: 'export_label',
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
            studioVisual: {
              label: '今日成交额  ·  元', value: '428,900', detail: '较昨日 +11.72%',
              series: [206100, 244500, 200000, 299800, 310200, 269000, 349700, 311500, 390200, 349500, 383900, 428900],
              captions: ['12/04', '12/05', '12/06', '12/07', '12/08', '12/09', '12/10', '12/11', '12/12', '12/13', '12/14', '12/15'],
            },
            kpi: {
              orders: '**1,284 单**',
              average: '**¥ 334.03**',
              fulfillment: '**98.4%**',
            },
          },
        },
      }),
    ].join('\n'),
  },
  businessPreset({
    id: 'meeting-invite', title: '日程邀约', category: 'general',
    subtitle: '会议邀请与提醒', description: '列出会议时间、地点与议题，参会人可以接受邀请、设置提醒或建议改期。',
    design: { visual: 'calendar', layout: 'stack', primaryColor: '#b94149', accentColor: '#fa9446' },
    sampleData: {
      meetingId: 'MTG-1222', topic: '产品评审会', date: '12 月 22 日 · 周二', time: '14:00 – 14:45 · 北京时间',
      room: '晴川会议室 · 3 楼', host: '陈欣发起', agenda: '评审移动端首页，确认首批上线范围。', remind: true,
    },
    header: d => ({ label: d.date, value: d.topic, detail: d.time }),
    body: bind => [
      presetRow('meeting', presetText('room', bind('room')), presetText('host', bind('host'), 'caption')),
      presetText('agenda', bind('agenda'), 'caption'),
      [{ id: 'reminder', component: 'CheckBox', label: '提前 15 分钟提醒我', value: bind('remind') }],
      presetRow('actions',
        presetButton('suggest_time', '建议改期', '请查找双方其他可用时段', { meetingId: bind('meetingId') }, 'default'),
        presetButton('accept_invite', '接受邀请', '确认参会并按选择设置提醒', { meetingId: bind('meetingId'), remind: bind('remind') })),
    ],
  }),
  businessPreset({
    id: 'event-ticket', title: '活动入场券', category: 'order',
    subtitle: '演出场次与座位', description: '购票后核对演出时间、场馆、座位与入场口，可查询交通路线和检票要求。',
    design: { visual: 'ticket', layout: 'split', leftPercent: 60, primaryColor: '#4336a1', accentColor: '#e35395' },
    sampleData: {
      ticketId: 'EVT-2612', event: '冬日爵士夜', session: '12 月 26 日 · 19:30', venue: '上海 · 星河剧场',
      seat: 'B 区 12 排 08 座', gate: '东门 2 号口', admission: '19:00 开始检票，请携带购票时使用的证件。',
    },
    header: d => ({ label: d.venue, value: d.event, detail: d.session }),
    body: bind => [
      presetRow('seating', presetMetric('seat', '座位', bind('seat'), 60), presetMetric('gate', '入场口', bind('gate'), 40)),
      [{ id: 'rule', component: 'Divider' }],
      presetText('admission', bind('admission'), 'caption'),
      presetRow('actions',
        presetButton('admission_policy', '检票须知', '查询本场演出的检票要求', { ticketId: bind('ticketId') }, 'default'),
        presetButton('venue_route', '怎么去', '查询到场馆入口的公共交通路线', { venue: bind('venue'), gate: bind('gate') })),
    ],
  }),
  businessPreset({
    id: 'customer-profile', title: '客户名片', category: 'general',
    subtitle: '客户档案与跟进', description: '查看客户所属公司、上次沟通记录和下次回访时间，也可以直接补充跟进备注。',
    design: { visual: 'profile', layout: 'stack', primaryColor: '#006675', accentColor: '#37b3bc' },
    sampleData: {
      customerId: 'CRM-0651', name: '林若舟', position: '桥岸科技 · 采购总监', segment: '重点客户 · 华东',
      lastVisit: '12 月 16 日沟通', summary: '已确认试用 30 个席位，等待分店名单。', nextVisit: '12 月 23 日', note: '',
    },
    header: d => ({ label: d.segment, value: d.name, detail: d.position }),
    body: bind => [
      presetText('last_visit', bind('lastVisit'), 'caption'),
      presetText('summary', bind('summary')),
      presetRow('schedule', presetText('next_label', '下次回访', 'caption'), presetText('next_date', bind('nextVisit'))),
      [{ id: 'note', component: 'TextField', label: '跟进备注', placeholder: '记录本次沟通要点', value: bind('note') }],
      presetRow('actions',
        presetButton('visit_history', '沟通历史', '查看该客户的历史沟通记录', { customerId: bind('customerId') }, 'default'),
        presetButton('add_note', '记录跟进', '添加这条客户跟进备注', { customerId: bind('customerId'), note: bind('note') })),
    ],
  }),
  businessPreset({
    id: 'project-progress', title: '项目进度', category: 'general',
    subtitle: '里程碑与待办', description: '标明当前阶段、计划上线时间和阻塞事项，一键调出项目待办或整理进展周报。',
    design: { visual: 'progress', layout: 'split', leftPercent: 50, primaryColor: '#166344', accentColor: '#8bbf4f' },
    sampleData: {
      projectId: 'PRJ-207', title: '门店小程序', stages: ['立项', '设计', '开发', '联调', '上线'], current: 3,
      completed: 21, total: 28, owner: '周予安', launch: '12 月 30 日', blocker: '会员积分接口待联调，影响 2 项测试。',
    },
    header: d => ({
      label: '项目里程碑', value: d.title, detail: '已完成 ' + d.completed + ' / ' + d.total + ' 项任务',
      steps: d.stages, activeStep: d.current,
    }),
    body: bind => [
      presetRow('plan', presetMetric('owner', '负责人', bind('owner'), 50), presetMetric('launch', '计划上线', bind('launch'), 50)),
      presetText('blocker', bind('blocker'), 'caption'),
      presetRow('actions',
        presetButton('project_digest', '整理周报', '根据项目记录整理本周进展和风险', { projectId: bind('projectId') }, 'default'),
        presetButton('project_tasks', '查看待办', '列出当前阶段待处理的任务', { projectId: bind('projectId'), stage: bind('current') })),
    ],
  }),
  businessPreset({
    id: 'regional-sales', title: '区域销量', category: 'analytics',
    subtitle: '区域对比与明细', description: '按区域对比销量，选择其中一个区域，继续查看各门店的销售明细。',
    design: { visual: 'bars', layout: 'metrics', primaryColor: '#3456bb', accentColor: '#10afb2' },
    sampleData: {
      period: '12 月 1 日至 15 日', total: '4,820 件', regions: ['华东', '华南', '华北', '西南', '华中'],
      units: [1480, 1130, 960, 740, 510], selected: ['华东'],
    },
    header: d => ({ label: '各区域销量合计', value: d.total, detail: d.period, series: d.units, captions: d.regions }),
    body: (bind, d) => [
      presetChoice('region', '查看哪个区域？', d.regions, bind('selected')),
      presetRow('actions', presetButton('store_sales', '查看门店销量', '按门店展示所选区域的销量',
        { period: bind('period'), region: bind('selected') })),
    ],
  }),
  businessPreset({
    id: 'incident-alert', title: '运维告警', category: 'approval',
    subtitle: '告警阈值与排查', description: '异常发生时对比实测值与告警阈值，按事件查询监控曲线或转交值班人员。',
    design: { visual: 'notice', layout: 'split', leftPercent: 50, primaryColor: '#b53223', accentColor: '#ef8617' },
    sampleData: {
      incidentId: 'INC-4026', level: 'P1 · 待处理', issue: '支付回调延迟', duration: '已持续 5 分钟',
      actual: '1,280 ms', threshold: '500 ms', scope: '影响华东区订单服务，部分订单状态更新延迟。',
    },
    header: d => ({ label: d.level, value: d.issue, detail: d.duration }),
    body: bind => [
      presetRow('values', presetMetric('actual', 'P95 延迟', bind('actual'), 50), presetMetric('limit', '告警阈值', bind('threshold'), 50)),
      presetText('scope', bind('scope'), 'caption'),
      presetRow('actions',
        presetButton('incident_chart', '监控曲线', '查看该告警最近一小时的监控曲线', { incidentId: bind('incidentId') }, 'default'),
        presetButton('assign_on_call', '转交值班', '将此告警转给当班工程师处理', { incidentId: bind('incidentId') })),
    ],
  }),
  businessPreset({
    id: 'member-benefits', title: '会员权益', category: 'general',
    subtitle: '积分余额与奖励', description: '展示会员等级、可用奖励和积分到期提醒，支持查看积分流水和领取权益。',
    design: { visual: 'spotlight', layout: 'metrics', primaryColor: '#644121', accentColor: '#efb64b' },
    sampleData: {
      membershipId: 'MBR-607', club: '山屿咖啡', tier: '金卡会员', expires: '有效至 2027 年 6 月',
      points: '1,860', vouchers: '3 张', drinks: '2 杯', reminder: '本月底有 200 积分到期，可兑换一份甜品。',
    },
    header: d => ({ label: d.club, value: d.tier, detail: d.expires }),
    body: bind => [
      presetRow('balance', presetMetric('points', '可用积分', bind('points')),
        presetMetric('coupons', '优惠券', bind('vouchers')), presetMetric('drinks', '赠饮', bind('drinks'))),
      [{ id: 'rule', component: 'Divider' }],
      presetText('reminder', bind('reminder'), 'caption'),
      presetRow('actions',
        presetButton('points_history', '积分明细', '查看本月积分收支明细', { membershipId: bind('membershipId') }, 'default'),
        presetButton('list_rewards', '可领权益', '列出当前可领取的会员权益及兑换条件', { membershipId: bind('membershipId') })),
    ],
  }),
  businessPreset({
    id: 'service-feedback', title: '服务评价', category: 'form',
    subtitle: '满意度与回访意愿', description: '服务结束后收集满意度和具体建议，由用户决定是否愿意接受回访。',
    design: { visual: 'plain', layout: 'stack', primaryColor: '#b02f6a', accentColor: '#f08fac' },
    sampleData: { caseId: 'CS-6728', topic: '配送咨询 · 工单 CS-6728', rating: [], comment: '', allowFollowUp: false },
    body: bind => [
      presetText('heading', '**本次服务体验如何？**'),
      presetText('topic', bind('topic'), 'caption'),
      presetChoice('rating', '满意度', ['满意', '一般', '不满意'], bind('rating')),
      [{ id: 'comment', component: 'TextField', variant: 'longText', label: '补充建议（选填）',
        placeholder: '哪些地方还可以改进？', value: bind('comment') }],
      [{ id: 'follow_up', component: 'CheckBox', label: '我愿意接受回访', value: bind('allowFollowUp') }],
      presetRow('actions', presetButton('submit_feedback', '提交评价', '提交本次服务评价', {
        caseId: bind('caseId'), rating: bind('rating'), comment: bind('comment'), allowFollowUp: bind('allowFollowUp'),
      })),
    ],
  }),
  businessPreset({
    id: 'weekly-expenses', title: '支出走势', category: 'analytics',
    subtitle: '每周预算与支出', description: '查看一周内每天的支出和剩余预算，按支出类别进一步查询账单。',
    design: { visual: 'trend', layout: 'metrics', primaryColor: '#005a62', accentColor: '#71d7ba' },
    sampleData: {
      week: '12 月 7 日至 13 日', total: '¥ 2,380', daily: [260, 320, 140, 490, 210, 580, 380],
      days: ['周一', '周二', '周三', '周四', '周五', '周六', '周日'],
      budget: '¥ 3,000', remaining: '¥ 620', average: '¥ 340',
    },
    header: d => ({ label: '本周支出 · 元', value: d.total, detail: d.week, series: d.daily, captions: d.days }),
    body: bind => [
      presetRow('budget', presetMetric('budget_total', '周预算', bind('budget')),
        presetMetric('budget_left', '剩余额度', bind('remaining')), presetMetric('average', '日均支出', bind('average'))),
      presetRow('actions', presetButton('expense_breakdown', '查看分类账单', '按支出类别汇总本周账单', { week: bind('week') })),
    ],
  }),
];
