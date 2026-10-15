import { z } from 'zod';
import { agentDraftDefinitionSchema } from './applications';

// 路径仅允许自有 JSON 属性，不提供表达式、函数或原型链访问。
export const cardDataPathSchema = z.string().min(1).max(160).regex(/^[a-zA-Z_][a-zA-Z0-9_]*(?:\.(?:[a-zA-Z_][a-zA-Z0-9_]*|\d+))*$/).refine(value => !value.split('.').some(key => ['__proto__', 'prototype', 'constructor'].includes(key)), '不允许访问对象原型');
export const resultCardSchema = z.object({
  cardId: z.string().trim().min(1).max(120).optional(),
  kind: z.literal('result_card'), name: z.string().trim().min(1).max(64), description: z.string().max(500),
  type: z.enum(['fields', 'list', 'timeline']), tone: z.enum(['neutral', 'green', 'blue', 'orange']),
  fields: z.array(z.object({ label: z.string().trim().min(1).max(64), path: cardDataPathSchema }).strict()).min(1).max(30),
  sampleData: z.record(z.string(), z.json()).refine(value => JSON.stringify(value).length <= 32768, '预览数据最多 32KB'),
}).strict();
export const mobileHomeSchema = z.object({
  kind: z.literal('mobile_home'), name: z.string().trim().min(1).max(64), applicationId: z.uuid().nullable().default(null),
  style: z.enum(['chatgpt', 'doubao', 'gemini', 'qwen', 'deepseek']),
  title: z.string().max(64), description: z.string().max(120), inputPlaceholder: z.string().max(80),
  questions: z.array(z.string().trim().min(1).max(200)).max(6), showHistory: z.boolean(),
  // 未实现的上传/语音不会通过视觉开关伪装为可用能力。
  showAttachments: z.literal(false), showVoice: z.literal(false),
  // 兼容读取旧版本；新页面不再编辑或使用首页卡片关联。
  cardVersionIds: z.array(z.uuid()).max(8).default([]),
}).strict();
export const applicationTemplateSchema = z.object({
  kind: z.literal('application_template'), name: z.string().trim().min(1).max(120),
  description: z.string().max(500), goal: z.string().trim().min(1).max(500), category: z.enum(['customer_service', 'knowledge', 'business', 'general']),
  definition: agentDraftDefinitionSchema,
}).strict();
export const designDocumentSchema = z.discriminatedUnion('kind', [resultCardSchema, mobileHomeSchema, applicationTemplateSchema]);
export const designDocumentKindSchema = z.enum(['result_card', 'mobile_home', 'application_template']);
export type DesignDocument = z.infer<typeof designDocumentSchema>;
export type ResultCard = z.infer<typeof resultCardSchema>;
export function readCardField(data: unknown, path: string): string {
  if (!cardDataPathSchema.safeParse(path).success) return '未提供';
  let value = data;
  for (const key of path.split('.')) {
    if (value === null || typeof value !== 'object' || !Object.hasOwn(value, key)) return '未提供';
    value = (value as Record<string, unknown>)[key];
  }
  return value === null || value === undefined ? '未提供' : typeof value === 'object' ? JSON.stringify(value) : String(value);
}
export function detachedTemplateDraft(document: z.infer<typeof applicationTemplateSchema>) {
  return agentDraftDefinitionSchema.parse({ ...document.definition, members: document.definition.members.map(member => ({ ...member, icon: member.icon?.kind==='builtin'?member.icon:undefined, deploymentId: null, skillVersionIds: [], mcpConnectionIds: [], memoryResourceIds: [], memoryWrite: 'off', parameterSettings: {}, toolIds: [] })) });
}
