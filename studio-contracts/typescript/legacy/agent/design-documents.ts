import { z } from 'zod';
import { agentDraftDefinitionSchema } from './applications';

export const mobileHomeSchema = z.object({
  kind: z.literal('mobile_home'), name: z.string().trim().min(1).max(64), applicationId: z.uuid().nullable().default(null),
  iconAssetId: z.uuid().optional(),
  style: z.enum(['chatgpt', 'doubao', 'gemini', 'qwen', 'deepseek']),
  title: z.string().max(64), description: z.string().max(120), inputPlaceholder: z.string().max(80),
  questions: z.array(z.string().trim().min(1).max(200)).max(6), showHistory: z.boolean(),
  // 旧首页的附件字段固定为 false，显式开关从 inputsVersion 1 起生效。
  inputsVersion: z.literal(1).optional(), showAttachments: z.boolean(), showVoice: z.literal(false),
  // 兼容读取旧版本；新页面不再编辑或使用首页卡片关联。
  cardVersionIds: z.array(z.uuid()).max(8).default([]),
}).strict();
export const applicationTemplateSchema = z.object({
  kind: z.literal('application_template'), name: z.string().trim().min(1).max(120),
  description: z.string().max(500), goal: z.string().trim().min(1).max(500), category: z.enum(['customer_service', 'knowledge', 'business', 'general']),
  definition: agentDraftDefinitionSchema,
}).strict();
export const designDocumentSchema = z.discriminatedUnion('kind', [mobileHomeSchema, applicationTemplateSchema]);
export const designDocumentKindSchema = z.enum(['mobile_home', 'application_template']);
export type DesignDocument = z.infer<typeof designDocumentSchema>;
export function detachedTemplateDraft(document: z.infer<typeof applicationTemplateSchema>) {
  return agentDraftDefinitionSchema.parse({ ...document.definition, members: document.definition.members.map(member => ({ ...member, icon: member.icon?.kind==='builtin'?member.icon:undefined, deploymentId: null, skillVersionIds: [], mcpConnectionIds: [], customToolVersionIds: [], memoryResourceIds: [], memoryWrite: 'off', parameterSettings: {}, toolIds: [] })) });
}
