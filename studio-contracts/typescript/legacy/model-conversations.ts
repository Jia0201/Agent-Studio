import { z } from 'zod';

/** GET /api/conversations?page=1&pageSize=12[&search=...&from=...&to=...]. */
export const conversationPageSchema = z.object({
  page: z.int().min(1).max(100_000),
  pageSize: z.int().min(1).max(100),
  total: z.int().nonnegative(),
  items: z.array(z.object({id:z.string().min(1),title:z.string(),createdAt:z.iso.datetime()})),
}).refine(page => page.items.length <= page.pageSize && page.items.length <= page.total);
export type ConversationPage = z.infer<typeof conversationPageSchema>;
