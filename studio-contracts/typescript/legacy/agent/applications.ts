import { z } from 'zod';
import { agentExecutionSchema, agentCreationExecutionSchema } from './strategy';
export { agentExecutionSchema, agentCreationExecutionSchema } from './strategy';
import { parameterSettingsSchema } from '../index';

// 草稿编辑合同；不代表草稿已编译、模型已验证或资源可执行。
export const AGENT_APPLICATION_SCHEMA_VERSION = 'agent-contract/0.1.0' as const;
export const AGENT_SYSTEM_PROMPT_LIMIT = 32768;
export const agentApplicationNameSchema = z.string().trim().min(1, '请填写应用名称').max(80, '应用名称不能超过 80 个字符');
export const AGENT_BUILTIN_ICONS = [
  'bot', 'headset', 'sparkles', 'briefcase', 'book', 'code', 'heart', 'globe',
  'chart', 'database', 'spreadsheet', 'calculator', 'search', 'microscope', 'graduation', 'languages',
  'pen', 'palette', 'camera', 'music', 'video', 'newspaper', 'megaphone', 'shopping',
  'calendar', 'checklist', 'mail', 'messages', 'users', 'workflow', 'terminal', 'shield',
] as const;
export const agentIconSchema = z.discriminatedUnion('kind', [
  z.object({ kind: z.literal('builtin'), name: z.enum(AGENT_BUILTIN_ICONS) }).strict(),
  z.object({ kind: z.literal('upload'), assetId: z.uuid() }).strict(),
]);
export type AgentIcon = z.infer<typeof agentIconSchema>;
export const agentApplicationSourceSchema = z.enum(['native', 'imported', 'external']);
export const agentTemplateKeySchema = z.enum(['single', 'sequential', 'parallel', 'supervisor']);
export const agentContextPolicySchema = z.object({
  triggerRatio: z.number().gt(0).max(.9), reserveRatio: z.number().gt(0).lt(.9), toolResultLimit: z.number().int().min(1).max(1_000_000),
}).strict().refine(value => value.reserveRatio < value.triggerRatio, { message: '保留比例必须小于压缩触发比例' });
export const agentDraftMemberSchema = z.object({
  key: z.string().regex(/^[a-zA-Z][a-zA-Z0-9_-]{0,79}$/),
  name: z.string().trim().min(1).max(80),
  icon: agentIconSchema.optional(),
  role: z.string().trim().min(1).max(80),
  systemPrompt: z.string().max(50_000),
  deploymentId: z.uuid().nullable(),
  skillVersionIds: z.array(z.uuid()).max(32),
  mcpConnectionIds: z.array(z.uuid()).max(32),
  customToolVersionIds: z.array(z.uuid()).max(32).optional(),
  knowledgeBindings: z.array(z.object({ id: z.uuid(), revision: z.string().regex(/^[1-9][0-9]{0,18}$/) }).strict()).max(8).optional(),
  toolIds: z.array(z.literal('application_context')).max(1).optional(),
  memoryResourceIds: z.array(z.uuid()).max(8).optional(),
  memoryWrite: z.enum(['off', 'append_reply']).optional(),
  a2uiEnabled: z.boolean().optional(),
  a2uiCardIds: z.array(z.uuid()).max(12).optional(),
  maxInputTokens: z.number().int().min(1).max(2147483647).optional(),
  parameterSettings: parameterSettingsSchema.optional(),
  contextPolicy: agentContextPolicySchema.optional(),
  allowTargets: z.array(z.string().regex(/^[a-zA-Z][a-zA-Z0-9_-]{0,79}$/)).max(31).optional(),
  executionPolicy: z.object({ maxTurns: z.number().int().min(1).max(100), timeoutSeconds: z.number().int().min(1).max(3600) }).strict().optional(),
}).strict();
const compatibleTemplate = (value: { kind: 'single' | 'multi'; templateKey: string }) =>
  (value.kind === 'single') === (value.templateKey === 'single');
const runtimeSchema = z.enum(['agentscope', 'pi', 'google-adk']);
const receipt = z.object({
  tool: z.string().min(1).max(128).regex(/\S/),
  pointer: z.string().regex(/^(\/[a-zA-Z0-9_.-]{1,64}){1,8}$/),
  equals: z.union([z.boolean(), z.number().int(), z.string().min(1).max(128).regex(/\S/)]),
}).strict();
export const completionPolicySchema = z.object({
  files: z.array(z.string().min(1).max(256).regex(/\S/).refine(name =>
    !name.includes('/') && !name.includes('\\') &&
    [...name].every(c => c.charCodeAt(0) >= 32 && c.charCodeAt(0) !== 127))).min(1).max(8).optional(),
  members: z.array(z.string().regex(/^[A-Za-z0-9_-]{1,64}$/)).min(1).max(16).optional(),
  receipts: z.array(receipt).min(1).max(16).optional(),
  requirePlanCompletion: z.literal(true).optional(),
}).strict().refine(policy => {
  const encoded = JSON.stringify(policy);
  return encoded !== '{}' && encoded.length <= 8192
    && [policy.files, policy.members, policy.receipts?.map(item => item.tool)]
      .every(items => !items || new Set(items).size === items.length);
}, {message:'请核对验收条件，文件、成员和回执工具不能重复。'});
export const createAgentApplicationSchema = z.object({
  runtime: runtimeSchema.optional(),
  completionPolicy: completionPolicySchema.optional(),
  execution: agentCreationExecutionSchema.optional(),
  name: agentApplicationNameSchema,
  goal: z.string().trim().max(500).default(''),
  deploymentId: z.uuid().nullable().optional(),
  systemPrompt: z.string().max(AGENT_SYSTEM_PROMPT_LIMIT).optional(),
  kind: z.enum(['single', 'multi']),
  templateKey: agentTemplateKeySchema,
}).strict().refine(compatibleTemplate, { path: ['templateKey'], message: '单 Agent 与多 Agent 的模板类型不匹配' });
const editableDraftDefinition = z.object({
  runtime: runtimeSchema.optional(),
  completionPolicy: completionPolicySchema.nullish(),
  execution: agentExecutionSchema.optional(),
  sandbox: z.object({
    languages: z.array(z.enum(['python', 'node', 'java', 'shell'])).max(4)
      .refine(items => new Set(items).size === items.length),
    mode: z.enum(['auto', 'confirm', 'full', 'disabled']),
    workspace: z.boolean(), read: z.boolean(), write: z.boolean(), skills: z.boolean(),
  }).strict().optional(),
  icon: agentIconSchema.optional(),
  kind: z.enum(['single', 'multi']),
  templateKey: agentTemplateKeySchema,
  members: z.array(agentDraftMemberSchema).min(1).max(32),
}).strict().superRefine((value, context) => {
  const policy = value.completionPolicy;
  if (policy) {
    const lead = value.members[0];
    if (policy.members?.some(key => !lead?.allowTargets?.includes(key) ||
          !value.members.slice(1).some(member => member.key === key)))
      context.addIssue({code:'custom', path:['completionPolicy','members'], message:'验收成员须为主智能体可委派的成员。'});
    if (policy.receipts && !lead?.mcpConnectionIds.length && !lead?.customToolVersionIds?.length)
      context.addIssue({code:'custom', path:['completionPolicy','receipts'], message:'请为主智能体绑定验收工具。'});
    if (policy.requirePlanCompletion && (value.runtime === 'google-adk' || value.execution?.mode !== 'plan'))
      context.addIssue({code:'custom', path:['completionPolicy','requirePlanCompletion'], message:'当前底座或执行模式不支持计划验收。'});
  }
  if (!compatibleTemplate(value)) context.addIssue({ code: 'custom', path: ['templateKey'], message: '模板类型不匹配' });
  if (value.kind === 'single' && value.members.length !== 1) context.addIssue({ code: 'custom', path: ['members'], message: '单 Agent 只允许一个成员' });
  if (new Set(value.members.map(member => member.key)).size !== value.members.length) context.addIssue({ code: 'custom', path: ['members'], message: '成员标识不能重复' });
  for (const [index, member] of value.members.entries()) {
    const pins = member.knowledgeBindings ?? [];
    if ((index !== 0 && pins.length) || new Set(pins.map(pin => pin.id)).size !== pins.length)
      context.addIssue({ code: 'custom', path: ['members', index, 'knowledgeBindings'], message: '仅入口成员可以绑定知识库，不能重复绑定' });
    const targets = member.allowTargets ?? [];
    if (new Set(targets).size !== targets.length) context.addIssue({ code: 'custom', path: ['members', index, 'allowTargets'], message: '委派目标不能重复' });
    for (const target of targets) {
      if (target === member.key || !value.members.some(item => item.key === target)) context.addIssue({ code: 'custom', path: ['members', index, 'allowTargets'], message: '委派目标必须是其他已存在成员' });
    }
    if (targets.length && (value.templateKey !== 'supervisor' || index !== 0)) context.addIssue({ code: 'custom', path: ['members', index, 'allowTargets'], message: '仅主从模板的入口成员可以授权直接子成员' });
    if (member.parameterSettings?.system) context.addIssue({ code: 'custom', path: ['members', index, 'parameterSettings', 'system'], message: '系统提示词使用成员独立字段，不能重复配置' });
    for (const field of ['skillVersionIds', 'mcpConnectionIds', 'customToolVersionIds'] as const) {
      const ids = member[field] ?? [];
      if (new Set(ids).size !== ids.length) context.addIssue({ code: 'custom', path: ['members', index, field], message: '资源引用不能重复' });
    }
  }
});
// The PATCH operation alone can request removal. Responses and new definitions never carry null.
export const agentDraftDefinitionSchema = editableDraftDefinition.safeExtend({
  completionPolicy: completionPolicySchema.optional(),
});
const draftWriteSchema = z.object({
  definition: editableDraftDefinition,
}).strict().superRefine(({definition},context) => {
  // Allow historical definitions to be displayed, but enforce the current limit before saving.
  definition.members.forEach((member,index) => {
    if (member.systemPrompt.length > AGENT_SYSTEM_PROMPT_LIMIT)
      context.addIssue({code:'custom',path:['definition','members',index,'systemPrompt'],message:`系统提示词最多 ${AGENT_SYSTEM_PROMPT_LIMIT} 个字符。`});
  });
});
export const patchAgentDraftSchema = draftWriteSchema.safeExtend({
  // 多智能体单独命名；旧客户端不传时保留已有名称。单智能体以成员名称为准。
  applicationName: agentApplicationNameSchema.optional(),
});
export const createAgentFromDraftSchema = draftWriteSchema.safeExtend({
  definition: agentDraftDefinitionSchema,
  name: agentApplicationNameSchema,
  goal: z.string().trim().max(500).default(''),
});
export type CreateAgentFromDraft = z.infer<typeof createAgentFromDraftSchema>;
export const agentApplicationListQuerySchema = z.object({
  search: z.string().trim().max(120).optional(),
  source: agentApplicationSourceSchema.optional(),
  cursor: z.string().max(2000).optional(),
  limit: z.coerce.number().int().min(1).max(100).default(30),
}).strict();
export type CreateAgentApplication = z.infer<typeof createAgentApplicationSchema>;
export type AgentApplicationListQuery = z.infer<typeof agentApplicationListQuerySchema>;
export type AgentDraftDefinition = z.infer<typeof agentDraftDefinitionSchema>;
export type AgentApplicationSummary = {
  icon?: AgentIcon;
  id: string; name: string; goal: string;
  source: z.infer<typeof agentApplicationSourceSchema>;
  kind: 'single' | 'multi'; templateKey: z.infer<typeof agentTemplateKeySchema>;
  memberCount: number; currentDraftRevision: number; latestVersion: number | null;
  /** Public release number; internal edit revisions are concurrency tokens only. */
  publishedVersion?: number | null;
  createdAt: string; updatedAt: string; status: 'draft' | 'pending_publish' | 'published' | 'archived';
};
export type AgentApplicationDetail = {
  application: AgentApplicationSummary;
  draft: {
    applicationId: string; revision: number; versionId?: string;
    schemaVersion: typeof AGENT_APPLICATION_SCHEMA_VERSION;
    definition: AgentDraftDefinition; definitionHash: string; updatedAt: string;
  };
};
export type AgentApplicationList = { items: AgentApplicationSummary[]; nextCursor: string | null };

export type AgentApplicationPage = AgentApplicationList & {
  page: number;
  pageSize: number;
  total: number;
  nextCursor: null;
};
