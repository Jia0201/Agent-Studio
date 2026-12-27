import { z } from 'zod';
import { sessionFileInputShape } from './sandbox';
import { mobileHomeSchema } from './design-documents';
import type { AgentRunView } from './executions';
export { attachmentsVisible } from '../../h5-control';

export type MobileHome = z.infer<typeof mobileHomeSchema>;
export const mobilePresentationSchema = z.object({
  homeId: z.uuid(), versionId: z.uuid(), revision: z.number().int().positive(),
  applicationId: z.uuid().nullable().optional(), deploymentId: z.uuid().nullable(), document: mobileHomeSchema,
  cards: z.array(z.record(z.string(), z.unknown())).max(8).default([]),
}).strict();
export type MobilePresentation = z.infer<typeof mobilePresentationSchema>;
export const mobileRunInputSchema = z.object({ ...sessionFileInputShape, input: z.string().trim().min(1).max(50000), sessionId: z.uuid().optional(), applicationId: z.uuid().optional() }).strict().refine(value=>!value.sessionId||!value.applicationId,{message:'已有会话不能切换智能体',path:['applicationId']});
export type MobileRunInput = z.infer<typeof mobileRunInputSchema>;
export type MobileRunResponse = { run: AgentRunView; presentation: MobilePresentation; accepted?: boolean; sessionId?: string } | { accepted: true; sessionId: string; run: null; presentation: MobilePresentation };
export type MobileSessionSummary = { sessionId: string; homeVersionId: string; createdAt: string };

/** 仅解析完整 JSON 对象；不运行模板或代码，不从示例数据补齐缺失结果。 */
export function mobileResultData(result: { text: string } | null): unknown {
  if (!result || result.text.length > 1_000_000) return result;
  try { const parsed: unknown = JSON.parse(result.text); return parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : result; } catch { return result; }
}

/** 会话入口固定于首次提交；不会把首页更新解释为修改旧会话。 */
export const mobileBindingSchema = z.object({
  kind: z.literal('mobile-home-session'), homeId: z.uuid(), homeVersionId: z.uuid(),
  deploymentId: z.uuid(), requestHash: z.string(), idempotencyKey: z.string(),
  sessionId: z.uuid().nullable(), firstRunId: z.uuid().nullable(),
}).strict();
export type MobileBinding = z.infer<typeof mobileBindingSchema> & { id: string };
