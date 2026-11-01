import { z } from 'zod';

// 已撤下功能的历史快照类型，仅供 model-task-schema 保留存量数据结构；不是可执行任务能力。
import { parameterSettingsSchema } from './index';

// 厂商离线任务独立于 Agent 的后台/流式调用，不复用媒体任务协议。
export const modelTaskProfileSchema = z.object({
  adapter: z.enum(['openai-batch', 'anthropic-batch', 'openai-background', 'glm-async', 'gemini-batch']),
  baseUrl: z.url().refine(value => { const u=new URL(value); return u.protocol==='https:'&&!u.username&&!u.password&&!u.search&&!u.hash; }),
  endpoint: z.enum(['/v1/chat/completions', '/v1/messages', '/v1/responses', '/async/chat/completions', ':batchGenerateContent']),
  sourceUrl: z.url(), revision: z.string().min(1).max(80),
}).strict().superRefine((value,ctx)=>{
  const allowed={'openai-batch':['/v1/chat/completions','/v1/responses'],'anthropic-batch':['/v1/messages'],'openai-background':['/v1/responses'],'glm-async':['/async/chat/completions'],'gemini-batch':[':batchGenerateContent']};
  if(!allowed[value.adapter].includes(value.endpoint))ctx.addIssue({code:'custom',message:'任务适配器与请求格式不匹配',path:['endpoint']});
});
export type ModelTaskProfile = z.infer<typeof modelTaskProfileSchema>;
export const modelTaskInputSchema = z.object({
  deploymentId: z.uuid(), profileId: z.uuid(), idempotencyKey: z.uuid(),
  confirmedBillable: z.literal(true),
  inputs: z.array(z.object({customId:z.string().regex(/^[a-zA-Z0-9_-]{1,64}$/),text:z.string().trim().min(1).max(16000)}).strict()).min(1).max(100)
    .refine(items=>new Set(items.map(item=>item.customId)).size===items.length,'请求标识不能重复'),
  parameterSettings: parameterSettingsSchema.default({}),
}).strict();
export type ModelTaskInput = z.infer<typeof modelTaskInputSchema>;
export type ModelTaskState = 'queued'|'submitting'|'submitted'|'running'|'cancelling'|'completed'|'failed'|'cancelled'|'expired'|'submit_unknown';
export type FrozenModelTask = {
  profile: ModelTaskProfile; model: string; deploymentVersion: number; publicModelVersionId: string;
  credentialId: string; credentialHash: string; parameters: Record<string, unknown>; system: string;
  inputs: ModelTaskInput['inputs'];
};
