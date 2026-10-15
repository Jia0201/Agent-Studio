import { z } from 'zod';
import { frozenAgentModelSchema, frozenAgentSnapshotSchema } from './executions';

/** 仅限带运行授权的内部传输；禁止将动态 apiKey 保存进数据库快照。 */
export const authorizedAgentModelSchema = frozenAgentModelSchema.extend({ apiKey: z.string().min(1) });
export const authorizedAgentSnapshotSchema = frozenAgentSnapshotSchema.extend({
  snapshotHash: z.string().regex(/^[a-f0-9]{64}$/),
  members: frozenAgentSnapshotSchema.shape.members.element.extend({ model: authorizedAgentModelSchema }).array().min(1).max(32),
});
export type AuthorizedAgentSnapshot = z.infer<typeof authorizedAgentSnapshotSchema>;
